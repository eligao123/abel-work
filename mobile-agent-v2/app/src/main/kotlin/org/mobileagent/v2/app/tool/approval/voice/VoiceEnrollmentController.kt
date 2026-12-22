package org.mobileagent.v2.app.tool.approval.voice

import org.mobileagent.v2.app.EmergencyStopBus
import java.nio.CharBuffer
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Enrollment dependencies keep captured PCM and transcripts inside the local controller boundary. */
fun interface VoiceEnrollmentCapturePort {
    fun capture(prompt: CharArray, cancellation: ApprovalVoiceCancellation): EnrollmentCaptureResult
}

sealed class EnrollmentCaptureResult {
    class Captured(val pcm: ShortArray) : EnrollmentCaptureResult()
    enum class Failed { CANCELLED, PERMISSION_DENIED, MICROPHONE_BUSY, SYSTEM_MUTED, DEVICE_ERROR, NO_SPEECH, AUDIO_REJECTED }
    data class Rejected(val reason: Failed) : EnrollmentCaptureResult()
}

interface VoiceEnrollmentSpeakerPort {
    fun verifiedModel(): ApprovalVoiceSpeakerModel?
    fun extract(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): FloatArray?
}

fun interface VoiceEnrollmentTextPort {
    fun transcribe(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): CharArray?
}

data class VoiceEnrollmentProgress(
    val step: Int,
    val totalSteps: Int,
    val prompt: String,
    val phase: Phase,
    val reason: VoiceEnrollmentController.Result? = null,
) {
    enum class Phase { CAPTURING, CHECKING, RETRY, COMPLETE, FINISHED }

    override fun toString(): String = "VoiceEnrollmentProgress(step=$step, totalSteps=$totalSteps, phase=$phase, reason=$reason)"
}

class VoiceEnrollmentController(
    private val capture: VoiceEnrollmentCapturePort,
    private val text: VoiceEnrollmentTextPort,
    private val speaker: VoiceEnrollmentSpeakerPort,
    private val templates: VoiceTemplateStore,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
) {
    private val lock = Any()
    private var active: Attempt? = null

    /** Reserve synchronously so a dialog can cancel its own attempt before the worker starts. */
    fun beginEnrollment(): Attempt? = synchronized(lock) {
        if (active != null) return@synchronized null
        val generation = emergencyStopBus.dispatchGeneration() ?: return@synchronized null
        Attempt(generation).also { active = it }
    }

    private enum class State { QUEUED, RUNNING, CANCELLING, FINISHED }

    inner class Attempt internal constructor(generation: Any) {
        private var state = State.QUEUED
        private val cancellation = ApprovalVoiceCancellation {
            Thread.currentThread().isInterrupted ||
                emergencyStopBus.dispatchGeneration() !== generation ||
                synchronized(lock) { state != State.RUNNING }
        }

        fun cancel() = synchronized(lock) {
            when (state) {
                State.QUEUED -> finish()
                State.RUNNING -> state = State.CANCELLING
                State.CANCELLING, State.FINISHED -> Unit
            }
        }

        private fun finish() {
            state = State.FINISHED
            if (active === this) active = null
        }

        fun run(onProgress: (VoiceEnrollmentProgress) -> Unit): Result = run(PROMPTS, onProgress)

        internal fun run(prompts: List<CharArray>, onProgress: (VoiceEnrollmentProgress) -> Unit): Result {
            synchronized(lock) {
                if (state != State.QUEUED) return Result.CANCELLED
                state = State.RUNNING
            }
            return try {
                enrollInternal(prompts.map { it.copyOf() }, cancellation, onProgress)
            } finally {
                synchronized(lock) { finish() }
            }
        }
    }

    fun enroll(): Result = enrollWithProgress {}

    fun enrollWithProgress(onProgress: (VoiceEnrollmentProgress) -> Unit): Result =
        beginEnrollment()?.run(onProgress) ?: unavailableResult()

    internal fun enroll(prompts: List<CharArray>): Result =
        beginEnrollment()?.run(prompts) {} ?: unavailableResult()

    private fun unavailableResult(): Result = if (emergencyStopBus.isKilled()) Result.CANCELLED else Result.BUSY

    private fun enrollInternal(
        prompts: List<CharArray>,
        cancellation: ApprovalVoiceCancellation,
        onProgress: (VoiceEnrollmentProgress) -> Unit,
    ): Result {
        val embeddings = ArrayList<FloatArray>(prompts.size)
        try {
            if (cancellation.isCancelled()) return Result.CANCELLED
            if (prompts.size != SpeakerTemplate.ENROLLMENT_SAMPLE_COUNT) return Result.INVALID_CONFIGURATION
            val verifiedModel = runCatching { speaker.verifiedModel() }.getOrNull()
            if (cancellation.isCancelled()) return Result.CANCELLED
            if (verifiedModel == null) return Result.MODEL_UNAVAILABLE
            prompts.forEachIndexed { index, prompt ->
                fun notify(phase: VoiceEnrollmentProgress.Phase, reason: Result? = null) {
                    runCatching {
                        onProgress(VoiceEnrollmentProgress(index + 1, prompts.size, prompt.concatToString(), phase, reason))
                    }
                }
                var lastFailure = Result.CAPTURE_FAILED
                for (attempt in 0 until MAX_ATTEMPTS_PER_PROMPT) {
                    if (cancellation.isCancelled()) return Result.CANCELLED
                    notify(VoiceEnrollmentProgress.Phase.CAPTURING, lastFailure.takeIf { attempt > 0 })
                    val promptForCapture = prompt.copyOf()
                    val captured = try {
                        runCatching { capture.capture(promptForCapture, cancellation) }.getOrNull()
                    } finally {
                        promptForCapture.fill('\u0000')
                    }
                    val sample = when (captured) {
                        is EnrollmentCaptureResult.Captured -> try {
                            if (cancellation.isCancelled()) return Result.CANCELLED
                            notify(VoiceEnrollmentProgress.Phase.CHECKING)
                            checkSample(prompt, captured.pcm, verifiedModel, cancellation)
                        } finally {
                            captured.pcm.fill(0)
                        }
                        else -> Sample.Rejected(when ((captured as? EnrollmentCaptureResult.Rejected)?.reason) {
                            EnrollmentCaptureResult.Failed.CANCELLED -> Result.CANCELLED
                            EnrollmentCaptureResult.Failed.NO_SPEECH -> Result.NO_SPEECH
                            EnrollmentCaptureResult.Failed.AUDIO_REJECTED -> Result.AUDIO_REJECTED
                            else -> Result.CAPTURE_FAILED
                        })
                    }
                    when (sample) {
                        is Sample.Accepted -> {
                            embeddings += sample.embedding
                            if (cancellation.isCancelled()) return Result.CANCELLED
                            notify(VoiceEnrollmentProgress.Phase.COMPLETE)
                            break
                        }
                        is Sample.Rejected -> {
                            if (sample.reason == Result.CANCELLED || cancellation.isCancelled()) return Result.CANCELLED
                            lastFailure = sample.reason
                            if (attempt + 1 < MAX_ATTEMPTS_PER_PROMPT && lastFailure != Result.CAPTURE_FAILED) {
                                notify(VoiceEnrollmentProgress.Phase.RETRY, lastFailure)
                            } else {
                                notify(VoiceEnrollmentProgress.Phase.FINISHED, lastFailure)
                                return lastFailure
                            }
                        }
                    }
                }
            }
            if (cancellation.isCancelled()) return Result.CANCELLED
            val current = runCatching { templates.load() }.getOrNull()
            val nextRevision = (current?.templateRevision ?: 0L) + 1L
            val template = SpeakerTemplate.enroll(nextRevision, verifiedModel.identity, embeddings)
                ?: return Result.SAMPLE_INCONSISTENT
            if (cancellation.isCancelled()) return Result.CANCELLED
            return if (runCatching { templates.replace(template) }.getOrDefault(false)) Result.SUCCESS else Result.PERSISTENCE_FAILED
        } finally {
            embeddings.forEach { it.fill(0f) }
            prompts.forEach { it.fill('\u0000') }
        }
    }

    private fun checkSample(
        prompt: CharArray,
        pcm: ShortArray,
        model: ApprovalVoiceSpeakerModel,
        cancellation: ApprovalVoiceCancellation,
    ): Sample {
        if (cancellation.isCancelled()) return Sample.Rejected(Result.CANCELLED)
        val transcript = runCatching { text.transcribe(pcm, cancellation) }.getOrNull()
            ?: return Sample.Rejected(Result.TEXT_REJECTED)
        try {
            if (cancellation.isCancelled()) return Sample.Rejected(Result.CANCELLED)
            if (!VoiceEnrollmentText.matches(CharBuffer.wrap(prompt), CharBuffer.wrap(transcript))) {
                return Sample.Rejected(Result.TEXT_REJECTED)
            }
        } finally {
            transcript.fill('\u0000')
        }
        val embedding = runCatching { speaker.extract(pcm, cancellation) }.getOrNull()
            ?: return Sample.Rejected(Result.EMBEDDING_FAILED)
        if (embedding.size != model.embeddingDim) {
            embedding.fill(0f)
            return Sample.Rejected(Result.SAMPLE_INCONSISTENT)
        }
        return Sample.Accepted(embedding)
    }

    private sealed interface Sample {
        class Accepted(val embedding: FloatArray) : Sample
        class Rejected(val reason: Result) : Sample
    }

    enum class Result {
        SUCCESS, CANCELLED, BUSY, MODEL_UNAVAILABLE, CAPTURE_FAILED, NO_SPEECH, AUDIO_REJECTED, TEXT_REJECTED,
        EMBEDDING_FAILED, SAMPLE_INCONSISTENT, PERSISTENCE_FAILED, INVALID_CONFIGURATION,
    }

    companion object {
        private val PROMPTS: List<CharArray> = listOf(
            "今天天气晴朗，确认我的声音。".toCharArray(),
            "清晨微风拂过，打开本机验证。".toCharArray(),
            "保持自然语速，记录我的声纹。".toCharArray(),
            "安全核验通过，完成本次注册。".toCharArray(),
        )
        private const val MAX_ATTEMPTS_PER_PROMPT: Int = 2
    }
}

/** Ignore ASR formatting only. All remaining code points must match the full enrollment prompt. */
internal object VoiceEnrollmentText {
    private const val MAX_TRANSCRIPT_LENGTH = 256

    fun matches(expected: CharSequence, transcript: CharSequence): Boolean {
        if (transcript.length > MAX_TRANSCRIPT_LENGTH || expected.length > MAX_TRANSCRIPT_LENGTH) return false
        val start = ApprovalVoiceText.contentStart(transcript) ?: return false
        val normalized = normalize(expected)
        return normalized.isNotEmpty() && normalized == normalize(transcript.subSequence(start, transcript.length))
    }

    private fun normalize(text: CharSequence): String {
        val folded = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        return buildString(folded.length) {
            var index = 0
            while (index < folded.length) {
                val codePoint = folded.codePointAt(index)
                val isPunctuation = when (Character.getType(codePoint)) {
                    Character.CONNECTOR_PUNCTUATION.toInt(), Character.DASH_PUNCTUATION.toInt(),
                    Character.START_PUNCTUATION.toInt(), Character.END_PUNCTUATION.toInt(),
                    Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt(),
                    Character.OTHER_PUNCTUATION.toInt() -> true
                    else -> false
                }
                if (!Character.isWhitespace(codePoint) && !Character.isSpaceChar(codePoint) && !isPunctuation) {
                    appendCodePoint(codePoint)
                }
                index += Character.charCount(codePoint)
            }
        }
    }
}

/** One process-wide lease excludes enrollment/approval capture from ordinary voice capture. */
class ApprovalAudioCaptureLease internal constructor(private val releaseAction: () -> Unit) : AutoCloseable {
    private val released: AtomicBoolean = AtomicBoolean(false)
    override fun close() {
        if (released.compareAndSet(false, true)) releaseAction()
    }
}

class ApprovalAudioCaptureLeaseCoordinator {
    private val lock: Any = Any()
    private var held: Boolean = false

    fun tryAcquire(): ApprovalAudioCaptureLease? = synchronized(lock) {
        if (held) return@synchronized null
        held = true
        ApprovalAudioCaptureLease { synchronized(lock) { held = false } }
    }

    fun isHeld(): Boolean = synchronized(lock) { held }

    companion object {
        val PROCESS: ApprovalAudioCaptureLeaseCoordinator = ApprovalAudioCaptureLeaseCoordinator()
    }
}
