package org.mobileagent.v2.app.care

import android.os.Handler
import org.mobileagent.v2.app.ElderCareConfirmation
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.MainActivity
import org.mobileagent.v2.app.RecentCareConfirmationCache
import org.mobileagent.v2.app.voice.plugins.AndroidSpeechRecognizerAsrBridge
import org.mobileagent.v2.app.voice.plugins.AndroidTextToSpeechBridge
import org.mobileagent.v2.app.voice.plugins.CascadeRecognition
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class CareConfirmationOutcome {
    ACCEPTED,
    REJECTED,
    TIMED_OUT,
    MODE_CHANGED,
    EMERGENCY_INVALIDATED,
    SILENCED,
    NO_PERMISSION,
}

internal object CareConfirmationPolicy {
    const val CONFIRM_TIMEOUT_MS = 30_000L
    const val QUICK_ACTION_TIMEOUT_MS = 30_000L
    const val TTS_TO_LISTEN_DELAY_MS = 250L
    const val LISTEN_RETRY_DELAY_MS = 300L
    const val MAX_CONFIRM_RETRIES = 2
    const val MAX_QUICK_RETRIES = 1
    val RETRYABLE_ASR_ERRORS = setOf("NO_SPEECH_DETECTED", "ASR_ERR_6", "ASR_ERR_7")

    fun isGenerationCurrent(startGeneration: Any?, currentGeneration: Any?): Boolean =
        startGeneration != null && startGeneration === currentGeneration

    fun isActive(
        elderCare: Boolean,
        startGeneration: Any?,
        currentGeneration: Any?,
        isCurrent: Boolean,
    ): Boolean = elderCare && isGenerationCurrent(startGeneration, currentGeneration) && isCurrent

    fun canRequestVoiceReply(enableVoiceReply: Boolean, hasRecordAudioPermission: Boolean): Boolean =
        enableVoiceReply && hasRecordAudioPermission

    fun acceptanceAllowed(played: Boolean, requireAudio: Boolean, active: Boolean): Boolean =
        active && (played || !requireAudio)

    fun retryableListenError(attempt: Int, error: String?, maxRetries: Int): Boolean =
        attempt < maxRetries && error != null && error in RETRYABLE_ASR_ERRORS

    fun timedOut(startedAtMs: Long, nowMs: Long): Boolean = nowMs - startedAtMs >= CONFIRM_TIMEOUT_MS

    fun canShowPrompt(active: Boolean, activityAvailable: Boolean, canShowCareConfirmation: Boolean): Boolean =
        active && activityAvailable && canShowCareConfirmation

    fun voicePermissionOutcome(hasRecordAudioPermission: Boolean): CareConfirmationOutcome? =
        if (hasRecordAudioPermission) null else CareConfirmationOutcome.NO_PERMISSION

    fun mutedOutcome(played: Boolean, requireAudio: Boolean): CareConfirmationOutcome? =
        if (!played && requireAudio) CareConfirmationOutcome.SILENCED else null

    fun outcomeForAnswer(
        accepted: Boolean,
        played: Boolean,
        requireAudio: Boolean,
        active: Boolean,
    ): CareConfirmationOutcome = when {
        !active -> CareConfirmationOutcome.EMERGENCY_INVALIDATED
        !accepted -> CareConfirmationOutcome.REJECTED
        acceptanceAllowed(played, requireAudio, active) -> CareConfirmationOutcome.ACCEPTED
        else -> CareConfirmationOutcome.REJECTED
    }

    fun outcomeForModeChange(): CareConfirmationOutcome = CareConfirmationOutcome.MODE_CHANGED
}

internal class CareConfirmationState(
    private val timeoutMs: Long = CareConfirmationPolicy.CONFIRM_TIMEOUT_MS,
) {
    private var startedAtMs: Long? = null
    var cancelled: Boolean = false
        private set
    var active: Boolean = true
        private set

    fun start(nowMs: Long) {
        if (startedAtMs == null) startedAtMs = nowMs
    }

    fun timedOut(nowMs: Long): Boolean = startedAtMs?.let { nowMs - it >= timeoutMs } == true

    fun cancelForModeChange() {
        cancelled = true
        active = false
    }

    fun invalidateForEmergency(startGeneration: Any?, currentGeneration: Any?) {
        if (!CareConfirmationPolicy.isGenerationCurrent(startGeneration, currentGeneration)) active = false
    }

    fun isActiveInMode(elderCare: Boolean, startGeneration: Any?, currentGeneration: Any?): Boolean =
        !cancelled && CareConfirmationPolicy.isActive(elderCare, startGeneration, currentGeneration, active)

    fun outcomeForAnswer(accepted: Boolean, played: Boolean, requireAudio: Boolean): CareConfirmationOutcome =
        CareConfirmationPolicy.outcomeForAnswer(accepted, played, requireAudio, active && !cancelled)
}

internal class ElderCareRuntimeCoordinator(
    private val handler: Handler,
    private val nowMs: () -> Long,
    private val isElderCare: () -> Boolean,
    private val activity: () -> MainActivity?,
    private val hasRecordAudioPermission: () -> Boolean,
    private val newTtsBridge: () -> AndroidTextToSpeechBridge,
    private val newAsrBridge: (Boolean, Boolean) -> AndroidSpeechRecognizerAsrBridge,
    private val approvalAudioHeld: () -> Boolean,
    private val stopChatReadAloud: () -> Unit,
    private val stopTaskProgressTts: () -> Unit,
    private val requiresAppControl: (String) -> Boolean,
    private val voiceActiveOrConnecting: () -> Boolean,
    private val runVoiceIo: (() -> Unit) -> Unit,
    private val stopVoiceSession: (String) -> Unit,
) {
    @Volatile
    var pendingCareConfirmation: ElderCareConfirmation? = null
        private set

    private val recentCareConfirmations = RecentCareConfirmationCache(nowMs = nowMs)

    private class CareQuickVoiceHandle(val cancel: () -> Unit)

    @Volatile
    private var activeCareQuickVoice: CareQuickVoiceHandle? = null

    fun isCareQuickActionVoiceActive(): Boolean = activeCareQuickVoice != null

    fun stopCareQuickActionVoice() {
        activeCareQuickVoice?.let { handle ->
            activeCareQuickVoice = null
            handle.cancel()
        }
    }

    fun recentCareConfirmationMatches(goal: String, generation: Any): Boolean =
        recentCareConfirmations.matches(goal, generation)

    fun onModeChanged() {
        pendingCareConfirmation?.cancel()
        recentCareConfirmations.clear()
        stopCareQuickActionVoice()
    }

    fun onEmergencyStop() {
        pendingCareConfirmation?.cancel()
        recentCareConfirmations.clear()
        stopCareQuickActionVoice()
    }

    fun confirmCareGoal(
        goal: String,
        isCurrent: () -> Boolean,
        requireAudio: Boolean = true,
        enableVoiceReply: Boolean = true,
    ): CompletableFuture<Boolean> {
        val review = ElderCareConfirmation.reviewText(goal) ?: return CompletableFuture.completedFuture(false)
        val result = CompletableFuture<Boolean>()
        val generation = EmergencyStopBus.GLOBAL.dispatchGeneration() ?: return CompletableFuture.completedFuture(false)
        val canVoiceReply = CareConfirmationPolicy.canRequestVoiceReply(enableVoiceReply, hasRecordAudioPermission())
        val active = {
            CareConfirmationPolicy.isActive(
                elderCare = isElderCare(),
                startGeneration = generation,
                currentGeneration = EmergencyStopBus.GLOBAL.dispatchGeneration(),
                isCurrent = isCurrent(),
            )
        }
        val confirmAsrActive = AtomicBoolean(false)
        val confirmAsrRef = AtomicReference<AndroidSpeechRecognizerAsrBridge?>(null)
        fun stopConfirmAsrIfActive() {
            if (confirmAsrActive.compareAndSet(true, false)) {
                runCatching { confirmAsrRef.get()?.stopListening() }
            }
        }
        val request = ElderCareConfirmation(review, CompletableFuture(), active) {
            stopConfirmAsrIfActive()
            result.complete(false)
        }
        handler.post {
            stopCareQuickActionVoice()
            val host = activity()
            if (!CareConfirmationPolicy.canShowPrompt(
                    active = active(),
                    activityAvailable = host != null,
                    canShowCareConfirmation = host?.canShowCareConfirmation() == true,
                ) || host == null
            ) {
                result.complete(false)
                return@post
            }
            pendingCareConfirmation?.cancel()
            pendingCareConfirmation = request
            host.renderCareConfirmation(
                request,
                if (canVoiceReply) "正在为您朗读，请稍候…" else "请在屏幕上点「对」或「不对」",
            )
            stopChatReadAloud()
            stopTaskProgressTts()
            val tts = newTtsBridge()
            val spoken = CompletableFuture<Boolean>()
            var pendingListenTask: Runnable? = null
            request.answer.whenComplete { accepted, _ ->
                stopConfirmAsrIfActive()
                if (accepted == true) {
                    spoken.thenAccept { played ->
                        stopConfirmAsrIfActive()
                        val outcome = CareConfirmationPolicy.outcomeForAnswer(
                            accepted = true,
                            played = played,
                            requireAudio = requireAudio,
                            active = active(),
                        )
                        if (outcome == CareConfirmationOutcome.ACCEPTED) {
                            recentCareConfirmations.record(review, generation)
                            result.complete(true)
                        } else {
                            result.complete(false)
                        }
                    }
                } else {
                    result.complete(false)
                }
            }
            val expire = Runnable {
                stopConfirmAsrIfActive()
                result.complete(false)
            }
            handler.postDelayed(expire, CareConfirmationPolicy.CONFIRM_TIMEOUT_MS)

            fun startConfirmVoiceListen(attempt: Int) {
                if (!active() || result.isDone || request.answer.isDone) return
                val bridge = confirmAsrRef.get() ?: newAsrBridge(true, false).also {
                    confirmAsrRef.set(it)
                }
                activity()?.renderCareConfirmation(
                    request,
                    if (attempt == 0) "正在听您确认：直接说「对」或「不对」"
                    else "没听清，请再说「对」或「不对」，也可点屏幕",
                )
                confirmAsrActive.set(true)
                val started = bridge.startListeningWithResult(
                    canListen = {
                        active() && !result.isDone && !request.answer.isDone && confirmAsrActive.get() &&
                            !approvalAudioHeld()
                    },
                    onPartial = {},
                    onFinal = { rec ->
                        confirmAsrActive.set(false)
                        if (!active() || result.isDone || request.answer.isDone) return@startListeningWithResult
                        when (ElderCareConfirmation.classifyVoiceAnswer(rec.text)) {
                            true -> request.respond(true)
                            false -> request.respond(false)
                            null -> if (attempt < CareConfirmationPolicy.MAX_CONFIRM_RETRIES) {
                                val retry = Runnable { startConfirmVoiceListen(attempt + 1) }
                                pendingListenTask = retry
                                handler.postDelayed(retry, CareConfirmationPolicy.LISTEN_RETRY_DELAY_MS)
                            } else {
                                activity()?.renderCareConfirmation(request, "没听清，请点屏幕「对」或「不对」")
                            }
                        }
                    },
                    onError = { err ->
                        confirmAsrActive.set(false)
                        if (!active() || result.isDone || request.answer.isDone) return@startListeningWithResult
                        if (CareConfirmationPolicy.retryableListenError(attempt, err, CareConfirmationPolicy.MAX_CONFIRM_RETRIES)) {
                            val retry = Runnable { startConfirmVoiceListen(attempt + 1) }
                            pendingListenTask = retry
                            handler.postDelayed(retry, CareConfirmationPolicy.LISTEN_RETRY_DELAY_MS)
                        } else {
                            activity()?.renderCareConfirmation(request, "请在屏幕上点「对」或「不对」")
                        }
                    },
                )
                if (!started) {
                    confirmAsrActive.set(false)
                    activity()?.renderCareConfirmation(request, "请在屏幕上点「对」或「不对」")
                }
            }

            result.whenComplete { _, _ ->
                stopConfirmAsrIfActive()
                handler.post {
                    handler.removeCallbacks(expire)
                    pendingListenTask?.let(handler::removeCallbacks)
                    pendingListenTask = null
                    tts.shutdown()
                    if (pendingCareConfirmation === request) {
                        pendingCareConfirmation = null
                        activity()?.renderCareConfirmation(null)
                    }
                }
            }
            tts.speakWithCompletion(
                ElderCareConfirmation.readback(review, voiceReplyEnabled = canVoiceReply),
                { active() && !result.isDone && !approvalAudioHeld() },
            ) { played ->
                spoken.complete(played)
                if (played && canVoiceReply && active() && !result.isDone && !request.answer.isDone) {
                    val listenTask = Runnable { startConfirmVoiceListen(0) }
                    pendingListenTask = listenTask
                    handler.postDelayed(listenTask, CareConfirmationPolicy.TTS_TO_LISTEN_DELAY_MS)
                }
            }
        }
        return result
    }

    fun confirmCareRecognition(result: CascadeRecognition, current: () -> Boolean): CompletableFuture<Boolean>? {
        val controlsApp = runCatching { requiresAppControl(result.text) }.getOrDefault(false)
        return if (ElderCareConfirmation.requiresRecognitionReview(result, controlsApp = controlsApp)) {
            confirmCareGoal(result.text, current, requireAudio = true, enableVoiceReply = true)
        } else null
    }

    fun startCareQuickActionVoice(
        title: String,
        question: String,
        isCurrent: () -> Boolean,
        onSwitchToText: () -> Unit,
        onAnswer: (String) -> Unit,
    ) {
        stopCareQuickActionVoice()
        val generation = EmergencyStopBus.GLOBAL.dispatchGeneration() ?: return
        if (CareConfirmationPolicy.voicePermissionOutcome(hasRecordAudioPermission()) != null) {
            handler.post { if (isCurrent()) onSwitchToText() }
            return
        }
        val active = {
            CareConfirmationPolicy.isActive(
                elderCare = isElderCare(),
                startGeneration = generation,
                currentGeneration = EmergencyStopBus.GLOBAL.dispatchGeneration(),
                isCurrent = isCurrent(),
            )
        }
        fun launch() {
            if (!active()) return
            pendingCareConfirmation?.cancel()
            stopChatReadAloud()
            stopTaskProgressTts()
            val cancelled = AtomicBoolean(false)
            val asrActive = AtomicBoolean(false)
            var asrBridge: AndroidSpeechRecognizerAsrBridge? = null
            var ttsBridge: AndroidTextToSpeechBridge? = null
            var pendingListenTask: Runnable? = null
            lateinit var expire: Runnable
            lateinit var handle: CareQuickVoiceHandle

            fun cleanup() {
                if (!cancelled.compareAndSet(false, true)) return
                if (activeCareQuickVoice === handle) activeCareQuickVoice = null
                if (asrActive.compareAndSet(true, false)) {
                    runCatching { asrBridge?.stopListening() }
                }
                handler.post {
                    handler.removeCallbacks(expire)
                    pendingListenTask?.let(handler::removeCallbacks)
                    pendingListenTask = null
                    ttsBridge?.shutdown()
                    activity()?.renderCareQuickActionPrompt(null, null, null, {}, {})
                }
            }

            handle = CareQuickVoiceHandle(::cleanup)
            activeCareQuickVoice = handle
            expire = Runnable { cleanup() }
            handler.postDelayed(expire, CareConfirmationPolicy.QUICK_ACTION_TIMEOUT_MS)

            val host = activity()
            if (host == null) {
                cleanup()
                return
            }
            host.renderCareQuickActionPrompt(
                title = title,
                question = question,
                status = "正在提问，请稍候…",
                onSwitchToText = {
                    cleanup()
                    onSwitchToText()
                },
                onCancel = ::cleanup,
            )

            fun startListen(attempt: Int) {
                if (cancelled.get() || !active()) {
                    cleanup()
                    return
                }
                val bridge = asrBridge ?: newAsrBridge(true, true).also {
                    asrBridge = it
                }
                activity()?.renderCareQuickActionPrompt(
                    title = title,
                    question = question,
                    status = if (attempt == 0) "正在听您说，请直接回答" else "没听清，请再说一遍，或点「改用打字」",
                    onSwitchToText = {
                        cleanup()
                        onSwitchToText()
                    },
                    onCancel = ::cleanup,
                )
                asrActive.set(true)
                val started = bridge.startListeningWithResult(
                    canListen = { !cancelled.get() && active() && asrActive.get() && !approvalAudioHeld() },
                    onPartial = {},
                    onFinal = { rec ->
                        asrActive.set(false)
                        if (cancelled.get() || !active()) return@startListeningWithResult
                        val detail = rec.text.trim()
                        if (detail.isEmpty()) {
                            if (attempt < CareConfirmationPolicy.MAX_QUICK_RETRIES) {
                                val retry = Runnable { startListen(attempt + 1) }
                                pendingListenTask = retry
                                handler.postDelayed(retry, CareConfirmationPolicy.LISTEN_RETRY_DELAY_MS)
                            } else {
                                activity()?.renderCareQuickActionPrompt(
                                    title = title,
                                    question = question,
                                    status = "没听清，可点「改用打字」或取消",
                                    onSwitchToText = {
                                        cleanup()
                                        onSwitchToText()
                                    },
                                    onCancel = ::cleanup,
                                )
                            }
                            return@startListeningWithResult
                        }
                        if (ElderCareConfirmation.isQuickActionCancel(detail)) {
                            cleanup()
                            return@startListeningWithResult
                        }
                        cleanup()
                        handler.post { if (active()) onAnswer(detail) }
                    },
                    onError = { err ->
                        asrActive.set(false)
                        if (cancelled.get() || !active()) return@startListeningWithResult
                        if (CareConfirmationPolicy.retryableListenError(attempt, err, CareConfirmationPolicy.MAX_QUICK_RETRIES)) {
                            val retry = Runnable { startListen(attempt + 1) }
                            pendingListenTask = retry
                            handler.postDelayed(retry, CareConfirmationPolicy.LISTEN_RETRY_DELAY_MS)
                        } else {
                            activity()?.renderCareQuickActionPrompt(
                                title = title,
                                question = question,
                                status = "没听清，可点「改用打字」或取消",
                                onSwitchToText = {
                                    cleanup()
                                    onSwitchToText()
                                },
                                onCancel = ::cleanup,
                            )
                        }
                    },
                )
                if (!started) {
                    asrActive.set(false)
                    activity()?.renderCareQuickActionPrompt(
                        title = title,
                        question = question,
                        status = "语音暂不可用，可点「改用打字」",
                        onSwitchToText = {
                            cleanup()
                            onSwitchToText()
                        },
                        onCancel = ::cleanup,
                    )
                }
            }

            val tts = newTtsBridge().also { ttsBridge = it }
            tts.speakWithCompletion(question, { !cancelled.get() && active() && !approvalAudioHeld() }) { played ->
                if (played && !cancelled.get() && active()) {
                    val listenTask = Runnable { startListen(0) }
                    pendingListenTask = listenTask
                    handler.postDelayed(listenTask, CareConfirmationPolicy.TTS_TO_LISTEN_DELAY_MS)
                } else {
                    cleanup()
                }
            }
        }

        if (voiceActiveOrConnecting()) {
            runVoiceIo {
                stopVoiceSession("care_quick_action")
                handler.post { launch() }
            }
        } else {
            handler.post { launch() }
        }
    }
}