package org.mobileagent.v2.app.voice

import org.mobileagent.v2.app.orchestration.conversationIdentity
import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.chat.VoiceCallRecord
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.ui.composer.VoiceAudioRmsMath
import org.mobileagent.v2.app.ui.composer.VoiceLevelDirection
import org.mobileagent.v2.app.ui.composer.VoiceLevelSignal
import org.mobileagent.v2.app.ui.composer.VoiceLevelThrottler
import org.mobileagent.v2.app.voice.plugins.CascadeVoicePlugin
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.voice.AudioFormatSpec
import org.mobileagent.v2.spi.voice.RealtimeVoiceEngine
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import org.mobileagent.v2.spi.voice.VoicePcmFrame
import org.mobileagent.v2.spi.voice.VoiceSessionEvent
import org.mobileagent.v2.spi.voice.VoiceSessionState
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Injectable foreground-service lifecycle hook (decouples pure-JVM tests from Android `Service`). */
interface VoiceForegroundHook {
    fun onSessionActive(engineLabel: String, statusText: String)

    /** Updates the notification for an already-promoted foreground session. */
    fun onSessionStatusChanged(engineLabel: String, statusText: String) = Unit

    fun onSessionStopped()

    companion object {
        val NO_OP: VoiceForegroundHook = object : VoiceForegroundHook {
            override fun onSessionActive(engineLabel: String, statusText: String) = Unit
            override fun onSessionStopped() = Unit
        }
    }
}

/** Immutable UI state snapshot projected by [VoiceSessionOrchestrator] to the chat voice bar. */
data class VoiceUiState(
    val state: VoiceSessionState = VoiceSessionState.IDLE,
    val isActive: Boolean = false,
    val isMuted: Boolean = false,
    val activeEngine: VoiceEngineKind? = null,
    val engineBadge: String = "未连接",
    val statusBadge: String = "待机",
    val noticeBanner: String = "",
    val transcriptLines: List<String> = emptyList(),
    val usageSummary: String = "",
    val chatSessionId: String? = null,
    val timelineMessages: List<ChatMessage> = emptyList(),
    val usage: TokenUsageSnapshot? = null,
)

/**
 * Unified 3-engine real-time voice orchestrator coordinating:
 * 1. User-configurable priority failover chain (default: `OPENAI_REALTIME_COMPAT -> GEMINI_LIVE -> CASCADE_FALLBACK`),
 *    skipping cloud engines with blank API keys and smoothly failing over on `429` / quota / auth / WS disconnect.
 * 2. Full-duplex audio I/O ([FullDuplexAudioIO]) + local VAD Barge-in (flushing playback within milliseconds and
 *    invoking `activeEngine.interrupt()`).
 * 3. Tool call dispatch strictly through [VoiceToolBridge] (zero L2 / taint bypass).
 * 4. Silence timeout watchdog (default 60s without speech auto-hangup to prevent accidental quota burn).
 * 5. Highest-priority [EmergencyStopBus] physical mic `stop()` + `release()` and playback kill.
 */
class VoiceSessionOrchestrator(
    private val audioIo: FullDuplexAudioIO,
    private val toolBridge: VoiceToolBridge,
    val ledger: VoiceSessionLedger,
    private val configStorage: VoiceConfigStorage,
    private val engineFactory: (VoiceEngineKind) -> RealtimeVoiceEngine,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val foregroundHook: VoiceForegroundHook = VoiceForegroundHook.NO_OP,
    private val vad: LocalEnergyVad = LocalEnergyVad(),
    private val toolExecutor: Executor = Executor { it.run() },
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val watchdogPollIntervalMs: Long = DEFAULT_WATCHDOG_POLL_MS,
    private val beforeVoiceAudioStarts: () -> Unit = {},
    val conversationMemory: VoiceConversationMemory = VoiceConversationMemory(),
    private val chatHistory: ChatHistoryStore? = null,
    private val historyExecutor: Executor = Executor { it.run() },
    private val onDirectVoiceInput: (String, String, VoiceEngineKind) -> String? = { _, _, _ -> null },
    private val clock: Clock = object : Clock { override fun monotonicNanos(): Long = System.nanoTime() },
    private val onHistoryChanged: (String) -> Unit = {},
    private val accessibilityConnected: () -> Boolean = { false },
) {
    private data class UiSubscriber(
        val token: Long,
        val dispatchUi: (() -> Unit) -> Unit,
        val listener: (VoiceUiState) -> Unit,
    )

    private val lock = Any()
    private val pcmLock = Any()
    private val nextToken = AtomicLong(1L)
    private val subscribers = linkedMapOf<Long, UiSubscriber>()
    private val eventListeners = mutableListOf<(VoiceSessionEvent) -> Unit>()
    private val nextLevelToken = AtomicLong(1L)
    private val voiceLevelListeners = ConcurrentHashMap<Long, (VoiceLevelSignal) -> Unit>()
    private val inputLevelThrottler = VoiceLevelThrottler(VoiceAudioRmsMath.THROTTLE_MS)
    private val outputLevelThrottler = VoiceLevelThrottler(VoiceAudioRmsMath.THROTTLE_MS)

    private var sessionActive = false
    private var sessionStopping = false
    private var foregroundSessionActive = false
    private var sessionGeneration: Any? = null
    private var callHistory: VoiceCallHistory? = null
    private var retiringEngine: RealtimeVoiceEngine? = null
    private var stoppingEngines: List<RealtimeVoiceEngine> = emptyList()
    @Volatile private var pcmLease: Any? = null
    private var sessionState: VoiceSessionState = VoiceSessionState.IDLE
    private var currentSettings: VoiceUserSettings = VoiceUserSettings()
    private var candidateQueue: List<VoiceEngineKind> = emptyList()
    private var candidateIndex: Int = -1
    private var activeEngine: RealtimeVoiceEngine? = null
    private var activeEngineStartMs: Long = 0L
    private var lastActivityMs: Long = 0L
    private var noticeBanner: String = ""
    private val uiTranscripts = ArrayDeque<String>()
    private var userPartialTranscript = ""
    private var assistantPartialTranscript = ""
    private val failingOver = AtomicBoolean(false)
    private var connectingEngine: RealtimeVoiceEngine? = null
    private var connectionError: VoiceSessionEvent.SessionError? = null
    private var lastEngineError: VoiceSessionEvent.SessionError? = null

    @Volatile
    private var watchdogThread: Thread? = null
    @Volatile
    private var watchdogStopFlag: AtomicBoolean? = null

    private val emergencyHook: (EmergencyStopSource) -> Unit = { handleEmergencyStop() }

    init {
        emergencyStopBus.addKillHook(emergencyHook)
    }

    fun currentChatSessionId(): String? = synchronized(lock) { callHistory?.sessionId }

    fun currentState(): VoiceSessionState = synchronized(lock) { sessionState }

    fun currentEngineKind(): VoiceEngineKind? = synchronized(lock) { activeEngine?.engineKind }

    fun currentUiState(): VoiceUiState = synchronized(lock) { buildUiStateLocked() }

    /** A call keeps exclusive audio through connection, ASR/TTS pauses, and hardware teardown. */
    fun isVoiceAudioActive(): Boolean = synchronized(lock) { sessionActive || sessionStopping }

    fun addEventListener(listener: (VoiceSessionEvent) -> Unit) {
        synchronized(lock) { eventListeners += listener }
    }

    fun removeEventListener(listener: (VoiceSessionEvent) -> Unit) {
        synchronized(lock) { eventListeners -= listener }
    }

    fun attachUi(
        dispatchUi: (() -> Unit) -> Unit,
        listener: (VoiceUiState) -> Unit,
    ): Long {
        val token = nextToken.getAndIncrement()
        val snap = synchronized(lock) {
            subscribers[token] = UiSubscriber(token, dispatchUi, listener)
            buildUiStateLocked()
        }
        dispatchUi { listener(snap) }
        return token
    }

    fun detachUi(token: Long) {
        synchronized(lock) { subscribers.remove(token) }
    }

    /**
     * Lightweight read-only audio level + Barge-in listener separated from [attachUi].
     * Never triggers full UI/timeline snapshot rebuilds.
     */
    fun registerVoiceLevelListener(listener: (VoiceLevelSignal) -> Unit): Closeable {
        val token = nextLevelToken.getAndIncrement()
        voiceLevelListeners[token] = listener
        return Closeable { voiceLevelListeners.remove(token) }
    }

    internal fun onExternalInputLevel(level: Float) {
        if (!synchronized(lock) { sessionActive } || emergencyStopBus.isKilled() || audioIo.isMuted()) return
        val clamped = VoiceAudioRmsMath.clamp01(level)
        emitVoiceLevelSignal(
            VoiceLevelSignal(
                level = clamped,
                direction = VoiceLevelDirection.INPUT,
                isTerminal = clamped == 0f,
            ),
        )
    }

    internal fun onNoPcmTtsPlaybackChanged(active: Boolean) {
        val cascadeActive = synchronized(lock) {
            sessionActive && activeEngine?.engineKind == VoiceEngineKind.CASCADE_FALLBACK
        }
        if (active && !cascadeActive) return
        if (!active) outputLevelThrottler.reset()
        emitVoiceLevelSignal(
            VoiceLevelSignal(
                level = if (active) 0.35f else 0f,
                direction = VoiceLevelDirection.OUTPUT,
                isTerminal = !active,
                noPcmTtsActive = active,
            ),
        )
    }

    private fun emitVoiceLevelSignal(signal: VoiceLevelSignal) {
        if (voiceLevelListeners.isEmpty()) return
        for (listener in voiceLevelListeners.values) {
            runCatching { listener(signal) }
        }
    }

    private fun resetAndEmitTerminalAudioLevels() {
        inputLevelThrottler.reset()
        outputLevelThrottler.reset()
        emitVoiceLevelSignal(VoiceLevelSignal(0f, VoiceLevelDirection.INPUT, isTerminal = true))
        emitVoiceLevelSignal(VoiceLevelSignal(0f, VoiceLevelDirection.OUTPUT, isTerminal = true, noPcmTtsActive = false))
    }

    fun release() {
        stopSession(reason = "orchestrator_released")
        emergencyStopBus.removeKillHook(emergencyHook)
        synchronized(lock) {
            subscribers.clear()
            eventListeners.clear()
        }
        voiceLevelListeners.clear()
    }

    fun toggleMute(): Boolean {
        val next = !audioIo.isMuted()
        audioIo.setMuted(next)
        if (next) {
            inputLevelThrottler.tryEmit(0f, nowEpochMs(), isTerminal = true)?.let { zero ->
                emitVoiceLevelSignal(VoiceLevelSignal(zero, VoiceLevelDirection.INPUT, isTerminal = true))
            }
        }
        val cascade = synchronized(lock) { activeEngine as? CascadeVoicePlugin }
        cascade?.setMicrophoneMuted(next)
        notifyUiSubscribers()
        return next
    }

    /** Starts with the first configured engine in the user's priority order. */
    fun startSession(overrideSettings: VoiceUserSettings? = null, sessionId: String? = null): Boolean {
        val dispatchGeneration = emergencyStopBus.dispatchGeneration()
        if (dispatchGeneration == null) {
            synchronized(lock) {
                sessionState = VoiceSessionState.STOPPED
                noticeBanner = "急停已激活，禁止开启麦克风与实时语音通话"
            }
            notifyUiSubscribers()
            return false
        }

        val settings = overrideSettings ?: configStorage.load()
        val candidates = resolveEligibleEngines(settings)

        val history = chatHistory
        val savedTurns = if (sessionId != null && history != null) {
            runCatching {
                history.conversationHistory(sessionId, VoiceConversationMemory.DEFAULT_MAX_TURNS * 2)
            }.getOrDefault(emptyList())
        } else emptyList()
        val generation = Any()
        synchronized(lock) {
            if (sessionActive) return true
            if (sessionStopping || emergencyStopBus.dispatchGeneration() !== dispatchGeneration) return false
            sessionGeneration = generation
            if (sessionId != null && chatHistory != null) {
                conversationMemory.clear()
                for (turn in savedTurns) {
                    if (turn.role == VoiceMemoryTurn.ROLE_USER) conversationMemory.appendUser(turn.content)
                    else conversationMemory.appendAssistant(turn.content)
                }
                callHistory = VoiceCallHistory(sessionId, nowEpochMs(), ledger.snapshot().perEngineUsage, clock)
            }
            currentSettings = settings
            candidateQueue = candidates
            candidateIndex = -1
            sessionActive = true
            sessionState = VoiceSessionState.CONNECTING
            noticeBanner = ""
            uiTranscripts.clear()
            vad.reset()
            lastActivityMs = nowEpochMs()
            foregroundSessionActive = true
            foregroundHook.onSessionActive(
                engineLabel = candidateQueue.firstOrNull()
                    ?.let(VoiceSessionLedger::displayNameForEngine)
                    ?: "实时语音",
                statusText = formatStateLabel(VoiceSessionState.CONNECTING),
            )
        }
        beforeVoiceAudioStarts()
        notifyUiSubscribers()

        if (!connectNextCandidate(generation)) return false

        synchronized(lock) {
            if (sessionGeneration !== generation || emergencyStopBus.isKilled()) return false
            startSilenceWatchdogLocked()
        }
        notifyUiSubscribers()
        return true
    }

    /** Appends a sanitized Mode 1 device-control receipt into the active call's short-term memory. */
    fun recordDeviceTaskReceipt(goal: String, statusSummary: String, sessionId: String? = null) = synchronized(lock) {
        if (sessionId != null && callHistory?.sessionId != sessionId) return@synchronized
        conversationMemory.appendTaskReceipt(goal, statusSummary)
    }

    /** Cleanly stops the active voice session, flushes playback, and releases the microphone. */
    fun stopSession(reason: String = "user_hangup") {
        stopSessionInternal(reason)
    }

    private fun stopSessionInternal(
        reason: String,
        generation: Any? = null,
        failureNotice: String? = null,
        sourceEngine: RealtimeVoiceEngine? = null,
    ): Boolean {
        val emergency = reason == "HALTED_USER_KILL"
        val enginesToClose: List<RealtimeVoiceEngine>
        val ownsStop: Boolean
        val finishedCall: VoiceCallRecord?
        val stopForeground: Boolean
        synchronized(lock) {
            if (generation != null && sessionGeneration !== generation) return false
            if (sourceEngine != null && activeEngine !== sourceEngine) return false
            if (sessionStopping && !emergency) return false
            if (reason == "SILENCE_TIMEOUT" && !hasSilenceTimedOutLocked()) return false
            ownsStop = !sessionStopping
            stopForeground = foregroundSessionActive && (ownsStop || emergency)
            if (ownsStop) {
                sessionStopping = true
                stopSilenceWatchdog()
                settleActiveEngineDurationLocked()
                finishedCall = callHistory?.finish(reason, nowEpochMs(), ledger.snapshot().perEngineUsage)
                callHistory = null
                stoppingEngines = listOfNotNull(retiringEngine, activeEngine)
                retiringEngine = null
                activeEngine = null
                connectingEngine = null
                connectionError = null
                lastEngineError = null
                userPartialTranscript = ""
                assistantPartialTranscript = ""
                sessionGeneration = null
                sessionActive = false
                sessionState = if (failureNotice == null) VoiceSessionState.STOPPED else VoiceSessionState.ERROR
                if (reason == "SILENCE_TIMEOUT") {
                    noticeBanner = "静音超过 ${currentSettings.silenceTimeoutSeconds} 秒，已自动停麦挂断"
                }
            } else finishedCall = null
            if (stopForeground) foregroundSessionActive = false
            enginesToClose = stoppingEngines
            if (failureNotice != null) noticeBanner = failureNotice
            if (emergency) {
                sessionState = VoiceSessionState.STOPPED
                noticeBanner = "急停已触发（HALTED_USER_KILL），麦克风与播报已物理释放"
            }
        }
        try {
            runCatching { stopPcmAudio(emergency) }
            enginesToClose.forEach { engine -> runCatching { engine.disconnect(reason) } }
            if (stopForeground) foregroundHook.onSessionStopped()
            if ((ownsStop || emergency) && reason != "external_app_handoff") {
                conversationMemory.clear()
            }
        } finally {
            if (ownsStop) synchronized(lock) {
                finishedCall?.let { call ->
                    persistHistory {
                        if (chatHistory?.finishVoiceCall(call) == true) onHistoryChanged(call.sessionId)
                    }
                }
                stoppingEngines = emptyList()
                sessionStopping = false
            }
        }
        notifyUiSubscribers()
        resetAndEmitTerminalAudioLevels()
        return true
    }

    /** Processes an inbound PCM-16 frame from the microphone (also directly callable in pure-JVM tests). */
    fun onMicrophonePcmFrame(frame: VoicePcmFrame) {
        if (emergencyStopBus.isKilled()) return
        val (active, state, engine) = synchronized(lock) {
            Triple(sessionActive, sessionState, activeEngine)
        }
        if (!active || engine == null || engine.engineKind == VoiceEngineKind.CASCADE_FALLBACK) return

        val eval = vad.evaluate(frame.pcm16Bytes)
        val now = if (frame.timestampMs > 0L) frame.timestampMs else nowEpochMs()
        if (audioIo.isMuted()) {
            inputLevelThrottler.tryEmit(0f, now, isTerminal = true)?.let { zero ->
                emitVoiceLevelSignal(VoiceLevelSignal(zero, VoiceLevelDirection.INPUT, isTerminal = true))
            }
        } else {
            val level = VoiceAudioRmsMath.pcmRmsToLevel(eval.rmsEnergy)
            inputLevelThrottler.tryEmit(level, now, isTerminal = level == 0f)?.let { emitted ->
                emitVoiceLevelSignal(VoiceLevelSignal(emitted, VoiceLevelDirection.INPUT, isTerminal = emitted == 0f))
            }
        }
        if (eval.isSpeechFrame) {
            synchronized(lock) { lastActivityMs = now }
        }

        // Local VAD Barge-in while the model is speaking -> flush playback in milliseconds & interrupt!
        if (state == VoiceSessionState.SPEAKING && eval.speechBurstTriggered) {
            triggerBargeIn(source = "local_vad", engine = engine, now = now)
        }

        if (isCurrentEngine(engine) && engine.sendAudioFrame(frame)) {
            ledger.recordUplinkAudioBytes(engine.engineKind, frame.pcm16Bytes.size, frame.sampleRateHz)
        }
    }

    /**
     * Checks whether the session has exceeded `silenceTimeoutSeconds` without speech activity.
     * Invoked periodically by the background watchdog and directly callable in pure-JVM tests.
     */
    fun checkSilenceTimeout(): Boolean = stopSessionInternal("SILENCE_TIMEOUT")

    private fun hasSilenceTimedOutLocked(): Boolean {
        if (!sessionActive) return false
        // Cascade stays in SPEAKING through the post-TTS cooldown, then resets the silence timer.
        if (activeEngine?.engineKind == VoiceEngineKind.CASCADE_FALLBACK && sessionState == VoiceSessionState.SPEAKING) {
            return false
        }
        val timeoutMs = currentSettings.silenceTimeoutSeconds.coerceAtLeast(1) * 1_000L
        return nowEpochMs() - lastActivityMs >= timeoutMs
    }

    private fun handleEmergencyStop() {
        stopSessionInternal("HALTED_USER_KILL")
    }

    private fun triggerBargeIn(source: String, engine: RealtimeVoiceEngine, now: Long) {
        if (!isCurrentEngine(engine)) return
        audioIo.flushPlaybackImmediately()
        engine.interrupt()
        outputLevelThrottler.reset()
        emitVoiceLevelSignal(VoiceLevelSignal(0f, VoiceLevelDirection.OUTPUT, isTerminal = true, isBargeIn = true))
        synchronized(lock) {
            if (activeEngine !== engine) return
            sessionState = VoiceSessionState.LISTENING
            assistantPartialTranscript = ""
            callHistory?.clearAssistantDraft()
            lastActivityMs = now
        }
        updateForegroundStatus(engine.engineKind, VoiceSessionState.LISTENING)
        emitEvent(VoiceSessionEvent.BargeInDetected(source = source, engineKind = engine.engineKind, timestampMs = now))
        notifyUiSubscribers()
    }

    private fun connectNextCandidate(generation: Any, previousFailure: VoiceSessionEvent.SessionError? = null): Boolean {
        var failure = previousFailure
        while (true) {
            val endpointConfig = synchronized(lock) {
                if (sessionGeneration !== generation || emergencyStopBus.isKilled()) return false
                candidateIndex += 1
                candidateQueue.getOrNull(candidateIndex)?.let { kind ->
                    val endpoint = currentSettings.endpointConfigFor(kind)
                    endpoint.copy(
                        tools = toolBridge.availableTools(),
                        systemInstruction = conversationIdentity(accessibilityConnected()) + "\n" + endpoint.systemInstruction +
                            "\n当用户问能力或边界时，概括设备控机、网页、偏好和只读核查，说明哪些动作须由本人确认。",
                    )
                }
            }
            if (endpointConfig == null) {
                val notice = failure?.let { "全部语音引擎不可用 · ${formatEngineError(it)}" }
                    ?: "所有实时语音引擎连接失败，已安全停麦"
                stopSessionInternal("ALL_ENGINES_EXHAUSTED", generation, failureNotice = notice)
                return false
            }
            val failedEngine = failure?.engineKind
            val nextKind = endpointConfig.engineKind
            val nextEngine = engineFactory(nextKind)
            val prev = synchronized(lock) {
                if (sessionGeneration !== generation || emergencyStopBus.isKilled()) return false
                settleActiveEngineDurationLocked()
                val old = activeEngine?.takeUnless { it === nextEngine }
                retiringEngine = old
                activeEngine = nextEngine
                callHistory?.engine = nextKind
                callHistory?.clearDrafts()
                userPartialTranscript = ""
                assistantPartialTranscript = ""
                activeEngineStartMs = nowEpochMs()
                lastEngineError = null
                sessionState = if (failedEngine != null) VoiceSessionState.FAILOVER_SWITCHING else VoiceSessionState.CONNECTING
                old
            }
            val isCascade = nextKind == VoiceEngineKind.CASCADE_FALLBACK
            if (isCascade) stopPcmAudio(generation = generation)
            if (prev != null) disconnectRetiringEngine(prev, "failover_${failure?.errorCode ?: "CONNECT_FAILED"}")

            if (!isCurrentEngine(nextEngine)) return false
            if (isCascade) (nextEngine as? CascadeVoicePlugin)?.setMicrophoneMuted(audioIo.isMuted())
            val audioReady = isCascade || startPcmAudio(generation)
            synchronized(lock) {
                if (sessionGeneration !== generation || emergencyStopBus.isKilled()) return false
                connectingEngine = nextEngine
                connectionError = if (audioReady) null else {
                    VoiceSessionEvent.SessionError(nextKind, "PCM_CAPTURE_UNAVAILABLE", "无法启动麦克风采集")
                }
            }
            val connected = audioReady && runCatching {
                nextEngine.connect(endpointConfig) { event ->
                    handleEngineEvent(nextEngine, generation, endpointConfig.apiKey, event)
                }
            }.getOrDefault(false)

            if (!isCurrentEngine(nextEngine)) {
                runCatching { nextEngine.disconnect("session_closed") }
                return false
            }
            val connectFailure = synchronized(lock) {
                if (sessionGeneration !== generation || connectingEngine !== nextEngine) return false
                connectingEngine = null
                val error = connectionError ?: lastEngineError.takeUnless { connected }
                connectionError = null
                if (!connected || error != null) {
                    settleActiveEngineDurationLocked()
                    retiringEngine = nextEngine
                    activeEngine = null
                }
                error
            }
            if (connected && connectFailure == null) {
                val cause = failure
                if (cause != null) {
                    val from = VoiceSessionLedger.displayNameForEngine(cause.engineKind)
                    val to = VoiceSessionLedger.displayNameForEngine(nextKind)
                    val notice = "$from 不可用（${formatEngineError(cause)}），已自动切换至 $to"
                    ledger.recordFailoverSwitch(cause.engineKind, nextKind)
                    synchronized(lock) {
                        if (sessionGeneration !== generation || activeEngine !== nextEngine) return false
                        noticeBanner = notice
                    }
                    emitEvent(
                        VoiceSessionEvent.EngineSwitched(
                            fromEngine = cause.engineKind,
                            toEngine = nextKind,
                            reasonCode = cause.errorCode,
                            userNotice = notice,
                            timestampMs = nowEpochMs(),
                        ),
                    )
                }
                return true
            }

            failure = connectFailure ?: VoiceSessionEvent.SessionError(nextKind, "CONNECT_FAILED", "语音引擎连接失败")
            disconnectRetiringEngine(nextEngine, "connect_failed")
        }
    }

    private fun disconnectRetiringEngine(engine: RealtimeVoiceEngine, reason: String) {
        // Keep the engine reachable by the synchronous stop hook until teardown returns.
        runCatching { engine.disconnect(reason) }
        synchronized(lock) {
            if (retiringEngine === engine) retiringEngine = null
        }
    }

    private fun startPcmAudio(generation: Any): Boolean = synchronized(pcmLock) {
        if (synchronized(lock) { sessionGeneration !== generation } || emergencyStopBus.isKilled()) return false
        if (pcmLease != null) return true
        val lease = Any()
        val started = audioIo.startCapture(
            format = AudioFormatSpec.DEFAULT_UPLINK_PCM_16K,
            onFrame = { frame -> if (pcmLease === lease) onMicrophonePcmFrame(frame) },
            onAudioFocusLost = {
                val showNotice = synchronized(lock) {
                    if (pcmLease !== lease || !sessionActive || activeEngine?.engineKind == VoiceEngineKind.CASCADE_FALLBACK) {
                        false
                    } else {
                        noticeBanner = "音频焦点被系统中断，已暂停语音播报"
                        true
                    }
                }
                if (showNotice) notifyUiSubscribers()
            },
        )
        if (started) pcmLease = lease
        started
    }

    private fun stopPcmAudio(emergency: Boolean = false, generation: Any? = null) = synchronized(pcmLock) {
        if (generation != null && synchronized(lock) { sessionGeneration !== generation }) return@synchronized
        if (pcmLease == null) return@synchronized
        pcmLease = null
        if (emergency) audioIo.emergencyStopAndRelease() else audioIo.stopCaptureAndRelease()
    }

    private fun isCurrentEngine(engine: RealtimeVoiceEngine): Boolean = synchronized(lock) {
        sessionActive && activeEngine === engine && !emergencyStopBus.isKilled()
    }

    private fun handleEngineEvent(
        sourceEngine: RealtimeVoiceEngine,
        generation: Any,
        apiKey: String,
        event: VoiceSessionEvent,
    ) {
        if (!synchronized(lock) { sessionGeneration === generation && isCurrentEngine(sourceEngine) }) return

        when (event) {
            is VoiceSessionEvent.StateChanged -> {
                if (event.state == VoiceSessionState.STOPPED) {
                    if (stopSessionInternal("remote_hangup", generation, sourceEngine = sourceEngine)) emitEvent(event)
                    return
                }
                synchronized(lock) {
                    if (activeEngine !== sourceEngine) return
                    if (sourceEngine.engineKind == VoiceEngineKind.CASCADE_FALLBACK &&
                        event.state == VoiceSessionState.LISTENING && sessionState == VoiceSessionState.SPEAKING
                    ) {
                        lastActivityMs = nowEpochMs()
                    }
                    sessionState = event.state
                    if (event.state in CONNECTED_STATES) callHistory?.markConnected()
                    if (event.state == VoiceSessionState.INTERRUPTED) {
                        assistantPartialTranscript = ""
                        callHistory?.clearAssistantDraft()
                    }
                    if (event.state == VoiceSessionState.CONNECTING && sessionActive) lastActivityMs = nowEpochMs()
                    if (event.state == VoiceSessionState.SPEAKING || event.state == VoiceSessionState.THINKING) {
                        lastActivityMs = nowEpochMs()
                    }
                }
                updateForegroundStatus(event.engineKind, event.state)
                emitEvent(event)
                notifyUiSubscribers()
            }
            is VoiceSessionEvent.AudioOut -> {
                if (sourceEngine.engineKind == VoiceEngineKind.CASCADE_FALLBACK) return
                synchronized(lock) {
                    if (activeEngine !== sourceEngine) return
                    sessionState = VoiceSessionState.SPEAKING
                    lastActivityMs = nowEpochMs()
                }
                updateForegroundStatus(sourceEngine.engineKind, VoiceSessionState.SPEAKING)
                audioIo.playPcmFrame(event.frame)
                val outNow = if (event.frame.timestampMs > 0L) event.frame.timestampMs else nowEpochMs()
                val outRms = LocalEnergyVad.computeRmsPcm16(event.frame.pcm16Bytes)
                val outLevel = VoiceAudioRmsMath.pcmRmsToLevel(outRms)
                outputLevelThrottler.tryEmit(outLevel, outNow, isTerminal = outLevel == 0f)?.let { emitted ->
                    emitVoiceLevelSignal(VoiceLevelSignal(emitted, VoiceLevelDirection.OUTPUT, isTerminal = emitted == 0f))
                }
                ledger.recordDownlinkAudioBytes(event.engineKind, event.frame.pcm16Bytes.size, event.frame.sampleRateHz)
                emitEvent(event)
            }
            is VoiceSessionEvent.TranscriptDelta -> {
                val now = if (event.timestampMs > 0L) event.timestampMs else nowEpochMs()
                synchronized(lock) {
                    if (sessionGeneration !== generation || activeEngine !== sourceEngine) return
                    if (event.text.isNotBlank()) lastActivityMs = now
                    val text = if (apiKey.isNotBlank()) event.text.replace(apiKey, "[REDACTED]") else event.text
                    updateUiTranscript(event, text)
                    val message = callHistory?.recordTranscript(
                        event.isUser, text, event.isFinal,
                        replacePartial = event.isUser && event.engineKind == VoiceEngineKind.CASCADE_FALLBACK,
                        nowMs = now,
                    )
                    if (event.isFinal) {
                        val clean = message?.content ?: ChatHistoryStore.clean(text)
                        ledger.recordTranscript(event.engineKind, event.isUser, clean, now)
                        val tainted = Gate1TaintScanner.containsTaint(event.text) || Gate1TaintScanner.containsTaint(clean)
                        if (message != null) {
                            persistHistory {
                                val saved = chatHistory?.appendMessage(
                                    message.sessionId, message.role, ChatMessageKind.VOICE_TRANSCRIPT, clean,
                                    createdAtMs = message.createdAtMs, usage = message.usage,
                                    voiceElapsedMs = message.voiceElapsedMs, messageId = message.messageId,
                                )
                                if (saved != null) {
                                    onHistoryChanged(message.sessionId)
                                    if (event.isUser && !tainted) {
                                        val notice = onDirectVoiceInput(message.sessionId, clean, sourceEngine.engineKind)
                                        if (notice != null) reportTranscriptNotice(generation, sourceEngine, notice)
                                    }
                                }
                            }
                        }
                        if (!tainted) {
                            if (event.isUser) conversationMemory.appendUser(clean)
                            else conversationMemory.appendAssistant(clean)
                        }
                    }
                }
                emitEvent(event)
                notifyUiSubscribers()
            }
            is VoiceSessionEvent.BargeInDetected -> {
                if (sourceEngine.engineKind != VoiceEngineKind.CASCADE_FALLBACK) audioIo.flushPlaybackImmediately()
                outputLevelThrottler.reset()
                emitVoiceLevelSignal(VoiceLevelSignal(0f, VoiceLevelDirection.OUTPUT, isTerminal = true, isBargeIn = true))
                synchronized(lock) {
                    if (activeEngine !== sourceEngine) return
                    assistantPartialTranscript = ""
                    callHistory?.clearAssistantDraft()
                    sessionState = VoiceSessionState.LISTENING
                    lastActivityMs = nowEpochMs()
                }
                updateForegroundStatus(sourceEngine.engineKind, VoiceSessionState.LISTENING)
                emitEvent(event)
                notifyUiSubscribers()
            }
            is VoiceSessionEvent.ToolCall -> {
                val generation = synchronized(lock) {
                    if (activeEngine !== sourceEngine) return
                    sessionState = VoiceSessionState.THINKING
                    lastActivityMs = nowEpochMs()
                    sessionGeneration
                }
                updateForegroundStatus(sourceEngine.engineKind, VoiceSessionState.THINKING)
                emitEvent(event)
                notifyUiSubscribers()
                val isCurrentCall = {
                    synchronized(lock) { sessionActive && sessionGeneration === generation && activeEngine === sourceEngine }
                }
                toolExecutor.execute {
                    if (!isCurrentCall()) return@execute
                    val result = toolBridge.execute(event.request, isCurrentCall)
                    if (isCurrentCall() && !emergencyStopBus.isKilled()) {
                        sourceEngine.submitToolResult(result)
                        if (result.status == VoiceToolBridge.STATUS_REQUIRE_L2_APPROVAL ||
                            result.status == VoiceToolBridge.STATUS_DENIED
                        ) {
                            synchronized(lock) {
                                noticeBanner = result.speechHint
                            }
                            notifyUiSubscribers()
                        }
                    }
                }
            }
            is VoiceSessionEvent.UsageSnapshot -> {
                synchronized(lock) {
                    if (sessionGeneration !== generation || activeEngine !== sourceEngine) return
                    val details = (sourceEngine as? VoiceUsageSource)?.usageFor(event)
                    val usage = details?.usage ?: TokenUsageSnapshot.fromExact(
                        org.mobileagent.v2.spi.TokenUsage(event.reportedPromptTokens, event.reportedCompletionTokens),
                    )
                    if (details?.usage?.estimated != true) {
                        ledger.recordReportedTokens(event.engineKind, event.reportedPromptTokens, event.reportedCompletionTokens)
                    }
                    if (usage != null) callHistory?.recordUsage(usage, forUser = details?.forUser == true)
                }
                emitEvent(event)
                notifyUiSubscribers()
            }
            is VoiceSessionEvent.EngineSwitched -> {
                emitEvent(event)
                notifyUiSubscribers()
            }
            is VoiceSessionEvent.SessionError -> {
                handleSessionError(sourceEngine, generation, apiKey, event)
            }
        }
    }

    private fun handleSessionError(
        sourceEngine: RealtimeVoiceEngine,
        generation: Any,
        apiKey: String,
        event: VoiceSessionEvent.SessionError,
    ) {
        val error = event.copy(
            engineKind = sourceEngine.engineKind,
            errorCode = JdkWssWebSocketClient.sanitizeTransportErrorCode(event.errorCode, "VOICE_ENGINE_ERROR", apiKey),
            message = JdkWssWebSocketClient.sanitizeTransportError(event.message, apiKey),
        )
        val (connecting, cause) = synchronized(lock) {
            if (sessionGeneration !== generation || !isCurrentEngine(sourceEngine)) return
            // Transport callbacks following a provider error still describe the same failed engine.
            val root = lastEngineError?.takeIf {
                isGenericDisconnect(error.errorCode) && !isGenericDisconnect(it.errorCode)
            } ?: error
            lastEngineError = root
            val isConnecting = connectingEngine === sourceEngine
            if (isConnecting && error.failoverEligible) connectionError = root
            if (!error.failoverEligible) noticeBanner = formatEngineError(error)
            isConnecting to root
        }
        emitEvent(error)
        if (!error.failoverEligible) {
            resetAndEmitTerminalAudioLevels()
            notifyUiSubscribers()
        } else if (!connecting) {
            toolExecutor.execute { failOver(sourceEngine, generation, cause) }
        }
    }

    private fun failOver(sourceEngine: RealtimeVoiceEngine, generation: Any, error: VoiceSessionEvent.SessionError) {
        if (!failingOver.compareAndSet(false, true)) return
        try {
            if (!synchronized(lock) { sessionGeneration === generation && isCurrentEngine(sourceEngine) }) return
            if (sourceEngine.engineKind != VoiceEngineKind.CASCADE_FALLBACK) audioIo.flushPlaybackImmediately()
            resetAndEmitTerminalAudioLevels()
            if (connectNextCandidate(generation, error)) notifyUiSubscribers()
        } finally {
            failingOver.set(false)
        }
    }

    private fun persistHistory(write: () -> Unit) {
        // Production uses one serial writer. Persistence failures cannot stall audio teardown.
        runCatching { historyExecutor.execute { runCatching(write) } }
    }

    private fun updateForegroundStatus(engineKind: VoiceEngineKind, state: VoiceSessionState) {
        foregroundHook.onSessionStatusChanged(
            engineLabel = VoiceSessionLedger.displayNameForEngine(engineKind),
            statusText = formatStateLabel(state),
        )
    }

    private fun reportTranscriptNotice(generation: Any, engine: RealtimeVoiceEngine, notice: String) {
        synchronized(lock) {
            if (sessionGeneration !== generation || activeEngine !== engine) return
            noticeBanner = notice
        }
        notifyUiSubscribers()
    }

    private fun updateUiTranscript(event: VoiceSessionEvent.TranscriptDelta, text: String) {
        if (event.isFinal) {
            if (event.isUser) userPartialTranscript = "" else assistantPartialTranscript = ""
            if (text.isNotBlank()) {
                if (uiTranscripts.size >= MAX_UI_TRANSCRIPTS) uiTranscripts.removeFirst()
                val prefix = if (event.isUser) "我：" else "Abel："
                uiTranscripts.addLast(prefix + ChatHistoryStore.clean(text).take(400))
            }
        } else if (event.isUser) {
            userPartialTranscript = if (event.engineKind == VoiceEngineKind.CASCADE_FALLBACK) text.take(400)
                else (userPartialTranscript + text).take(400)
        } else {
            assistantPartialTranscript = (assistantPartialTranscript + text).take(400)
        }
    }

    private fun formatEngineError(error: VoiceSessionEvent.SessionError): String =
        "${error.errorCode} · ${error.message}"

    private fun isGenericDisconnect(code: String): Boolean =
        code in GENERIC_DISCONNECT_CODES || code.startsWith("WS_CLOSED_")

    private fun resolveEligibleEngines(settings: VoiceUserSettings): List<VoiceEngineKind> {
        val baseOrder = settings.priorityOrder.distinct().ifEmpty { VoiceUserSettings.DEFAULT_PRIORITY_ORDER }
        val eligible = baseOrder.filter { kind ->
            if (kind == VoiceEngineKind.CASCADE_FALLBACK) return@filter true
            val rawUrl = if (kind == VoiceEngineKind.GEMINI_LIVE) settings.geminiWsUrl else settings.openAiWsUrl
            val key = settings.endpointConfigFor(kind).apiKey
            key.isNotBlank() && key.none { it.isWhitespace() || it.isISOControl() } &&
                runCatching { JdkWssWebSocketClient.validateWssUri(rawUrl) }
                    .getOrNull()?.let { it.port in -1..65535 && it.port != 0 && it.fragment == null } == true
        }
        return if (VoiceEngineKind.CASCADE_FALLBACK in eligible) eligible else eligible + VoiceEngineKind.CASCADE_FALLBACK
    }

    private fun settleActiveEngineDurationLocked() {
        val active = activeEngine ?: return
        if (activeEngineStartMs > 0L) {
            val deltaSec = ((nowEpochMs() - activeEngineStartMs) / 1_000L).coerceAtLeast(0L)
            if (deltaSec > 0L) {
                ledger.recordDurationSeconds(active.engineKind, deltaSec)
            }
            activeEngineStartMs = nowEpochMs()
        }
    }

    private fun startSilenceWatchdogLocked() {
        stopSilenceWatchdog()
        if (watchdogPollIntervalMs <= 0L) return
        val stopFlag = AtomicBoolean(false)
        watchdogStopFlag = stopFlag
        watchdogThread = Thread({
            while (!stopFlag.get() && !Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(watchdogPollIntervalMs)
                } catch (_: InterruptedException) {
                    break
                }
                if (stopFlag.get()) break
                if (checkSilenceTimeout()) break
            }
        }, "v2-voice-silence-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopSilenceWatchdog() {
        watchdogStopFlag?.set(true)
        watchdogThread?.takeUnless { it === Thread.currentThread() }?.interrupt()
        watchdogThread = null
        watchdogStopFlag = null
    }

    private fun emitEvent(event: VoiceSessionEvent) {
        val listeners = synchronized(lock) { eventListeners.toList() }
        listeners.forEach { listener -> runCatching { listener(event) } }
    }

    private fun notifyUiSubscribers() {
        val (snap, subs) = synchronized(lock) {
            buildUiStateLocked() to subscribers.values.toList()
        }
        subs.forEach { sub -> sub.dispatchUi { sub.listener(snap) } }
    }

    private fun buildUiStateLocked(): VoiceUiState {
        val kind = activeEngine?.engineKind
        return VoiceUiState(
            state = sessionState,
            isActive = sessionActive,
            isMuted = audioIo.isMuted(),
            activeEngine = kind,
            engineBadge = kind?.let(VoiceSessionLedger::displayNameForEngine) ?: "未连接",
            statusBadge = formatStateLabel(sessionState),
            noticeBanner = noticeBanner,
            transcriptLines = uiTranscripts.toList() + listOfNotNull(
                ChatHistoryStore.clean(userPartialTranscript).takeIf(String::isNotBlank)?.let { "我：$it" },
                ChatHistoryStore.clean(assistantPartialTranscript).takeIf(String::isNotBlank)?.let { "Abel：$it" },
            ),
            usageSummary = ledger.formatCompactUsageReport(),
            chatSessionId = callHistory?.sessionId,
            timelineMessages = callHistory?.messages().orEmpty(),
            usage = callHistory?.usage(),
        )
    }

    companion object {
        private val CONNECTED_STATES = setOf(VoiceSessionState.LISTENING, VoiceSessionState.THINKING, VoiceSessionState.SPEAKING)
        private val GENERIC_DISCONNECT_CODES = setOf("WS_DISCONNECTED", "WS_IO_ERROR")
        private const val MAX_UI_TRANSCRIPTS = 16
        private const val DEFAULT_WATCHDOG_POLL_MS = 1_000L

        fun formatStateLabel(state: VoiceSessionState): String = when (state) {
            VoiceSessionState.IDLE -> "待机"
            VoiceSessionState.CONNECTING -> "连接中"
            VoiceSessionState.LISTENING -> "监听中"
            VoiceSessionState.THINKING -> "思考中"
            VoiceSessionState.SPEAKING -> "播报中"
            VoiceSessionState.INTERRUPTED -> "已打断"
            VoiceSessionState.FAILOVER_SWITCHING -> "自动切换引擎"
            VoiceSessionState.STOPPED -> "已挂断"
            VoiceSessionState.ERROR -> "连接异常"
        }
    }
}
