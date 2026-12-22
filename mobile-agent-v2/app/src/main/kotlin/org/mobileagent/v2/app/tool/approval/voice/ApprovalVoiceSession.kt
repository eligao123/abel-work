package org.mobileagent.v2.app.tool.approval.voice

import java.util.concurrent.atomic.AtomicBoolean

fun interface ApprovalVoiceSubscription {
    /** Implementations must release promptly and may be closed from any thread. */
    fun close()
}

interface ApprovalVoiceClock {
    fun nowNanos(): Long

    /** Runs the callback at or after the deadline on the same monotonic time base. */
    fun schedule(deadlineNanos: Long, onDeadline: () -> Unit): ApprovalVoiceSubscription
}

fun interface ApprovalVoiceRecordingPort {
    /** Reserves an exclusive input path. The host starts capture after displaying the challenge. */
    fun acquire(): ApprovalVoiceSubscription?
}

fun interface ApprovalVoiceCancellation {
    fun isCancelled(): Boolean
}

interface ApprovalVoiceAsrPort {
    fun isReady(): Boolean

    /** Read-only PCM. An adapter returning mutable text should clear its own copy after use. */
    fun transcribe(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): CharSequence?
}

data class ApprovalVoiceSpeakerModel(val identity: SpeakerModelIdentity, val embeddingDim: Int)

interface ApprovalVoiceSpeakerPort {
    fun verifiedModel(): ApprovalVoiceSpeakerModel?

    /** Reads PCM without mutation and transfers ownership of the returned embedding. */
    fun extract(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): FloatArray?
}

interface ApprovalVoiceTemplatePort {
    fun load(): SpeakerTemplate?

    /** Fast, in-memory snapshot of the currently usable template. */
    fun currentRevision(): Long?
}

data class ApprovalVoiceConfiguration(
    val enabled: Boolean,
    val revision: Long,
    val thresholdPolicy: SpeakerThresholdPolicy? = null,
    val profile: SpeakerThresholdProfile = SpeakerThresholdProfile.STANDARD,
)

interface ApprovalVoiceConfigurationPort {
    fun load(): ApprovalVoiceConfiguration?

    /** Fast snapshot. Change this revision before invalidating policy, models, or template. */
    fun currentRevision(): Long?
    fun observeChanges(onChange: () -> Unit): ApprovalVoiceSubscription
}

interface ApprovalVoiceEmergencyStop {
    /** Fast snapshot, null while stopped. Tokens identify generations by reference. */
    fun generation(): Any?
    fun observeChanges(onChange: () -> Unit): ApprovalVoiceSubscription
}

enum class ApprovalVoicePhase { NEW, PREPARING, LISTENING, VERIFYING, READY, AUTH_STARTED, REJECTED }

enum class ApprovalVoiceRejection {
    INVALID_REQUEST,
    CONFIGURATION_UNAVAILABLE,
    CONFIGURATION_CHANGED,
    TEMPLATE_UNAVAILABLE,
    TEMPLATE_CHANGED,
    MODEL_UNAVAILABLE,
    MODEL_MISMATCH,
    THRESHOLD_UNAVAILABLE,
    MICROPHONE_UNAVAILABLE,
    AUDIO_INVALID,
    INFERENCE_FAILED,
    CHALLENGE_UNAVAILABLE,
    ATTEMPTS_EXHAUSTED,
    TIMED_OUT,
    EMERGENCY_STOP,
    CANCELLED,
    HOST_DESTROYED,
    INTERRUPTED,
    DEPENDENCY_FAILURE,
}

enum class ApprovalVoiceCancelSource { USER, HOST, WORKER }

data class ApprovalVoiceStatus(val phase: ApprovalVoicePhase, val rejection: ApprovalVoiceRejection?)

/**
 * One request through the handoff to system authentication. Call start and submitRecording on
 * workers. Snapshot ports must be fast and must not invoke callbacks. A notification is a signal
 * to read the latest status and may be delivered on any of the calling threads.
 */
class ApprovalVoiceSession(
    private val payloadSha256: String,
    private val expectedGeneration: Any,
    private val approvalDeadlineNanos: Long,
    private val clock: ApprovalVoiceClock,
    private val recording: ApprovalVoiceRecordingPort,
    private val asr: ApprovalVoiceAsrPort,
    private val speaker: ApprovalVoiceSpeakerPort,
    private val templates: ApprovalVoiceTemplatePort,
    private val configuration: ApprovalVoiceConfigurationPort,
    private val emergencyStop: ApprovalVoiceEmergencyStop,
    private val challenges: ApprovalVoiceChallengeGenerator = ApprovalVoiceChallengeGenerator(),
    private val onStateChanged: () -> Unit = {},
) {
    private data class Verification(val template: SpeakerTemplate, val threshold: Double)

    private class Resource(private val subscription: ApprovalVoiceSubscription) {
        private val closed = AtomicBoolean()

        fun close(): Boolean {
            if (!closed.compareAndSet(false, true)) return true
            return portValue {
                subscription.close()
                true
            } ?: false
        }
    }

    private enum class Verdict { PASSED, MISMATCH, INVALID_AUDIO, INFERENCE_FAILED, ABANDONED }

    private val lock = Any()
    private val resources = ArrayList<Resource>()
    private var phase = ApprovalVoicePhase.NEW
    private var rejection: ApprovalVoiceRejection? = null
    private var requestId: ApprovalVoiceRandomId? = null
    private var configRevision: Long? = null
    private var voiceGateEnabled: Boolean? = null
    private var verification: Verification? = null
    private var currentChallenge: ApprovalVoiceChallenge? = null
    private var capture: Resource? = null

    fun status(): ApprovalVoiceStatus = synchronized(lock) { ApprovalVoiceStatus(phase, rejection) }

    fun requestId(): ApprovalVoiceRandomId? = synchronized(lock) { requestId }

    fun requiresVoicePreflight(): Boolean? = synchronized(lock) { voiceGateEnabled }

    fun challenge(): ApprovalVoiceChallenge? = synchronized(lock) {
        currentChallenge.takeIf { phase == ApprovalVoicePhase.LISTENING }
    }

    fun challengeRemainingNanos(nowNanos: Long): Long? = synchronized(lock) {
        currentChallenge?.binding?.deadlineNanos?.minus(nowNanos)
    }

    fun currentChallengeAttemptIndex(): Int? = synchronized(lock) {
        currentChallenge?.binding?.attemptIndex
    }

    fun start() {
        synchronized(lock) {
            if (phase != ApprovalVoicePhase.NEW) return
            phase = ApprovalVoicePhase.PREPARING
        }
        notifyState()
        if (!payloadSha256.isVoiceSha256()) {
            reject(ApprovalVoiceRejection.INVALID_REQUEST)
            return
        }
        if (!ensureLive(ApprovalVoicePhase.PREPARING)) return
        if (!register(portValue { emergencyStop.observeChanges(::onEmergencyStateChanged) }) ||
            !register(portValue { configuration.observeChanges { reject(ApprovalVoiceRejection.CONFIGURATION_CHANGED) } }) ||
            !register(portValue { clock.schedule(approvalDeadlineNanos) { expire() } })
        ) return
        if (!ensureLive(ApprovalVoicePhase.PREPARING)) return

        val settings = portValue(configuration::load)
        if (settings == null || settings.revision < 0L) {
            reject(ApprovalVoiceRejection.CONFIGURATION_UNAVAILABLE)
            return
        }
        synchronized(lock) {
            if (phase != ApprovalVoicePhase.PREPARING) return
            configRevision = settings.revision
            voiceGateEnabled = settings.enabled
        }
        if (!ensureLive(ApprovalVoicePhase.PREPARING)) return
        if (!settings.enabled) {
            transition(ApprovalVoicePhase.PREPARING, ApprovalVoicePhase.READY)
            return
        }
        val prepared = prepareVerification(settings) ?: return
        if (!ensureLive(ApprovalVoicePhase.PREPARING)) return
        val id = portValue(challenges::newRequestId)
        if (id == null) {
            reject(ApprovalVoiceRejection.CHALLENGE_UNAVAILABLE)
            return
        }
        synchronized(lock) {
            if (phase != ApprovalVoicePhase.PREPARING) return
            verification = prepared
            requestId = id
        }
        beginAttempt(previous = null)
    }

    /**
     * A claimed recording is consumed and cleared even on failure. A stale or duplicate
     * submission leaves ownership with its caller. The two ports read the same buffer.
     */
    fun submitRecording(binding: ApprovalVoiceChallengeBinding, pcm: ShortArray): Boolean {
        val (claim, cleanup) = synchronized(lock) {
            val active = currentChallenge ?: return false
            if (phase != ApprovalVoicePhase.LISTENING || !active.binding.matches(binding)) return false
            val prepared = verification ?: return false
            val lease = capture ?: return false
            val reason = livenessFailureLocked()
            if (reason == null) {
                phase = ApprovalVoicePhase.VERIFYING
                Triple(active, prepared, lease) to null
            } else {
                null to endLocked(ApprovalVoicePhase.REJECTED, reason)
            }
        }
        if (cleanup != null) finishCleanup(cleanup)
        val (challenge, prepared, lease) = claim ?: return false
        val verdict = try {
            notifyState()
            val released = lease.close()
            if (!ensureLive(ApprovalVoicePhase.VERIFYING, binding)) return true
            if (!released) {
                reject(ApprovalVoiceRejection.MICROPHONE_UNAVAILABLE)
                return true
            }
            verify(challenge, prepared, pcm)
        } finally {
            pcm.fill(0)
        }
        finishAttempt(challenge, verdict)
        return true
    }

    fun recordingFailed(binding: ApprovalVoiceChallengeBinding) {
        reject(ApprovalVoiceRejection.MICROPHONE_UNAVAILABLE, ApprovalVoicePhase.LISTENING, binding)
    }

    fun cancel(source: ApprovalVoiceCancelSource = ApprovalVoiceCancelSource.USER) {
        reject(
            when (source) {
                ApprovalVoiceCancelSource.USER -> ApprovalVoiceRejection.CANCELLED
                ApprovalVoiceCancelSource.HOST -> ApprovalVoiceRejection.HOST_DESTROYED
                ApprovalVoiceCancelSource.WORKER -> ApprovalVoiceRejection.INTERRUPTED
            },
        )
    }

    fun revoke(reason: ApprovalVoiceRejection) {
        reject(reason)
    }

    /** Claim once, immediately before the host starts its own system authentication flow. */
    fun takeSystemAuthPermit(): Boolean {
        val (reason, cleanup) = synchronized(lock) {
            if (phase != ApprovalVoicePhase.READY) return false
            val reason = livenessFailureLocked()
            val next = if (reason == null) ApprovalVoicePhase.AUTH_STARTED else ApprovalVoicePhase.REJECTED
            reason to endLocked(next, reason)
        }
        finishCleanup(cleanup)
        return reason == null
    }

    private fun prepareVerification(settings: ApprovalVoiceConfiguration): Verification? {
        val template = portValue(templates::load)
        if (template == null) {
            reject(ApprovalVoiceRejection.TEMPLATE_UNAVAILABLE)
            return null
        }
        if (!ensureLive(ApprovalVoicePhase.PREPARING)) return null
        val model = portValue(speaker::verifiedModel)
        if (!ensureLive(ApprovalVoicePhase.PREPARING)) return null
        if (model == null || portValue(asr::isReady) != true) {
            reject(ApprovalVoiceRejection.MODEL_UNAVAILABLE)
            return null
        }
        if (model.identity != template.model || model.embeddingDim != template.embeddingDim) {
            reject(ApprovalVoiceRejection.MODEL_MISMATCH)
            return null
        }
        val threshold = settings.thresholdPolicy?.thresholdFor(model.identity, settings.profile)
        if (threshold == null) {
            reject(ApprovalVoiceRejection.THRESHOLD_UNAVAILABLE)
            return null
        }
        return Verification(template, threshold)
    }

    private fun beginAttempt(previous: ApprovalVoiceChallenge?) {
        if (!ensureLive(ApprovalVoicePhase.PREPARING)) return
        val subscription = portValue(recording::acquire)
        if (subscription == null) {
            reject(ApprovalVoiceRejection.MICROPHONE_UNAVAILABLE)
            return
        }
        val lease = Resource(subscription)
        if (!retain(lease) || !ensureLive(ApprovalVoicePhase.PREPARING)) return
        val (id, revision) = synchronized(lock) {
            if (phase != ApprovalVoicePhase.PREPARING) return
            val prepared = verification ?: return
            val id = requestId ?: return
            id to prepared.template.templateRevision
        }
        val issued = portValue {
            challenges.issue(
                id, payloadSha256, expectedGeneration, revision, if (previous == null) 0 else 1,
                clock.nowNanos(), approvalDeadlineNanos, previous,
            )
        }
        if (issued == null) {
            if (ensureLive(ApprovalVoicePhase.PREPARING)) reject(ApprovalVoiceRejection.CHALLENGE_UNAVAILABLE)
            return
        }
        synchronized(lock) {
            if (phase != ApprovalVoicePhase.PREPARING) return
            capture = lease
            currentChallenge = issued
        }
        val binding = issued.binding
        val timer = portValue { clock.schedule(binding.deadlineNanos) { expire(binding) } }
        if (!register(timer)) return
        transition(ApprovalVoicePhase.PREPARING, ApprovalVoicePhase.LISTENING)
    }

    private fun verify(challenge: ApprovalVoiceChallenge, prepared: Verification, pcm: ShortArray): Verdict {
        val binding = challenge.binding
        if (pcm.isEmpty() || pcm.size > MAX_RECORDING_SAMPLES || pcm.all { it == 0.toShort() }) {
            return Verdict.INVALID_AUDIO
        }
        val cancellation = ApprovalVoiceCancellation { !ensureLive(ApprovalVoicePhase.VERIFYING, binding) }
        if (cancellation.isCancelled()) return Verdict.ABANDONED
        val recognized = portValue {
            asr.transcribe(pcm, cancellation)?.let { ApprovalVoiceText.matches(challenge, it) }
        }
        if (cancellation.isCancelled()) return Verdict.ABANDONED
        if (recognized == null) return Verdict.INFERENCE_FAILED
        if (!recognized) return Verdict.MISMATCH
        val embedding = portValue { speaker.extract(pcm, cancellation) }
        try {
            if (cancellation.isCancelled()) return Verdict.ABANDONED
            if (embedding == null) return Verdict.INFERENCE_FAILED
            return when (prepared.template.evaluate(embedding, prepared.threshold)) {
                SpeakerMatch.MATCH -> Verdict.PASSED
                SpeakerMatch.MISMATCH -> Verdict.MISMATCH
                SpeakerMatch.INVALID -> Verdict.INFERENCE_FAILED
            }
        } finally {
            embedding?.fill(0f)
        }
    }

    private fun finishAttempt(challenge: ApprovalVoiceChallenge, verdict: Verdict) {
        if (!ensureLive(ApprovalVoicePhase.VERIFYING, challenge.binding)) return
        when (verdict) {
            Verdict.PASSED -> transition(ApprovalVoicePhase.VERIFYING, ApprovalVoicePhase.READY)
            Verdict.MISMATCH -> {
                if (challenge.binding.attemptIndex == 0) {
                    if (transition(ApprovalVoicePhase.VERIFYING, ApprovalVoicePhase.PREPARING)) beginAttempt(challenge)
                } else {
                    reject(ApprovalVoiceRejection.ATTEMPTS_EXHAUSTED)
                }
            }
            Verdict.INVALID_AUDIO -> reject(ApprovalVoiceRejection.AUDIO_INVALID)
            Verdict.INFERENCE_FAILED -> reject(ApprovalVoiceRejection.INFERENCE_FAILED)
            Verdict.ABANDONED -> Unit
        }
    }

    private fun transition(from: ApprovalVoicePhase, to: ApprovalVoicePhase): Boolean {
        val cleanup = synchronized(lock) {
            if (phase != from) return false
            val reason = livenessFailureLocked()
            if (reason != null) {
                endLocked(ApprovalVoicePhase.REJECTED, reason)
            } else {
                if (from == ApprovalVoicePhase.VERIFYING) {
                    currentChallenge = null
                    capture = null
                }
                phase = to
                null
            }
        }
        if (cleanup != null) finishCleanup(cleanup) else notifyState()
        return cleanup == null
    }

    private fun ensureLive(expected: ApprovalVoicePhase, binding: ApprovalVoiceChallengeBinding? = null): Boolean {
        val cleanup = synchronized(lock) {
            if (!matchesLocked(expected, binding)) return false
            val reason = livenessFailureLocked() ?: return true
            endLocked(ApprovalVoicePhase.REJECTED, reason)
        }
        finishCleanup(cleanup)
        return false
    }

    private fun livenessFailureLocked(): ApprovalVoiceRejection? {
        if (Thread.currentThread().isInterrupted) return ApprovalVoiceRejection.INTERRUPTED
        val now = portValue(clock::nowNanos) ?: return ApprovalVoiceRejection.DEPENDENCY_FAILURE
        val deadline = currentChallenge?.binding?.deadlineNanos ?: approvalDeadlineNanos
        if (deadline - now <= 0L || approvalDeadlineNanos - now <= 0L) return ApprovalVoiceRejection.TIMED_OUT
        if (portValue(emergencyStop::generation) !== expectedGeneration) return ApprovalVoiceRejection.EMERGENCY_STOP
        val revision = configRevision
        if (revision != null && portValue(configuration::currentRevision) != revision) {
            return ApprovalVoiceRejection.CONFIGURATION_CHANGED
        }
        val templateRevision = verification?.template?.templateRevision
        if (templateRevision != null && portValue(templates::currentRevision) != templateRevision) {
            return ApprovalVoiceRejection.TEMPLATE_CHANGED
        }
        return null
    }

    private fun onEmergencyStateChanged() {
        if (portValue(emergencyStop::generation) !== expectedGeneration) reject(ApprovalVoiceRejection.EMERGENCY_STOP)
    }

    private fun expire(binding: ApprovalVoiceChallengeBinding? = null) {
        reject(ApprovalVoiceRejection.TIMED_OUT, binding = binding)
    }

    private fun matchesLocked(expected: ApprovalVoicePhase?, binding: ApprovalVoiceChallengeBinding?): Boolean =
        (expected == null || phase == expected) && (binding == null || currentChallenge?.binding?.matches(binding) == true)

    private fun reject(
        reason: ApprovalVoiceRejection,
        expected: ApprovalVoicePhase? = null,
        binding: ApprovalVoiceChallengeBinding? = null,
    ) {
        val cleanup = synchronized(lock) {
            if (isTerminalLocked() || !matchesLocked(expected, binding)) return
            endLocked(ApprovalVoicePhase.REJECTED, reason)
        }
        finishCleanup(cleanup)
    }

    private fun isTerminalLocked(): Boolean =
        phase == ApprovalVoicePhase.REJECTED || phase == ApprovalVoicePhase.AUTH_STARTED

    private fun endLocked(next: ApprovalVoicePhase, reason: ApprovalVoiceRejection?): List<Resource> {
        phase = next
        rejection = reason
        currentChallenge = null
        verification = null
        capture = null
        val cleanup = resources.asReversed().toList()
        resources.clear()
        return cleanup
    }

    private fun register(subscription: ApprovalVoiceSubscription?): Boolean {
        if (subscription != null) return retain(Resource(subscription))
        reject(ApprovalVoiceRejection.DEPENDENCY_FAILURE)
        return false
    }

    private fun retain(resource: Resource): Boolean {
        synchronized(lock) {
            if (!isTerminalLocked()) {
                resources.add(resource)
                return true
            }
        }
        resource.close()
        return false
    }

    private fun finishCleanup(cleanup: List<Resource>) {
        cleanup.forEach { it.close() }
        notifyState()
    }

    private fun notifyState() {
        portValue(onStateChanged)
    }

    private companion object {
        const val MAX_RECORDING_SAMPLES: Int = 16_000 * 18
    }
}

private inline fun <T> portValue(call: () -> T): T? = try {
    call()
} catch (_: InterruptedException) {
    Thread.currentThread().interrupt()
    null
} catch (_: Exception) {
    null
} catch (_: LinkageError) {
    null
}
