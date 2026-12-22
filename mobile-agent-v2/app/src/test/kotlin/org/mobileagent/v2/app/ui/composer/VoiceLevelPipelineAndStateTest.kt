package org.mobileagent.v2.app.ui.composer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.runtime.DeviceTier
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.widget.ImmersiveVoiceUiLatch
import org.mobileagent.v2.app.ui.widget.VoiceprintParticlePolicy
import org.mobileagent.v2.app.ui.widget.VoiceprintStateFlags
import org.mobileagent.v2.app.ui.widget.VoiceprintVisualState
import org.mobileagent.v2.app.ui.widget.VoiceprintVisualStateResolver
import org.mobileagent.v2.app.voice.FullDuplexAudioIO
import org.mobileagent.v2.app.voice.LocalEnergyVad
import org.mobileagent.v2.app.voice.VoiceConfigStorage
import org.mobileagent.v2.app.voice.VoiceSessionLedger
import org.mobileagent.v2.app.voice.VoiceSessionOrchestrator
import org.mobileagent.v2.app.voice.VoiceToolBridge
import org.mobileagent.v2.app.voice.VoiceUserSettings
import org.mobileagent.v2.app.fastbrain.FastBrainActionExecutor
import org.mobileagent.v2.app.fastbrain.FastBrainActionKind
import org.mobileagent.v2.app.fastbrain.FastBrainPrimitiveRouter
import org.mobileagent.v2.app.fastbrain.Mode1FastBrainFirstHopCoordinator
import org.mobileagent.v2.app.fastbrain.SqliteFastBrainCatalogStore
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.spi.voice.AudioFormatSpec
import org.mobileagent.v2.spi.voice.RealtimeVoiceEngine
import org.mobileagent.v2.spi.voice.VoiceEngineEndpointConfig
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import org.mobileagent.v2.spi.voice.VoicePcmFrame
import org.mobileagent.v2.spi.voice.VoiceSessionEvent
import org.mobileagent.v2.spi.voice.VoiceSessionState
import org.mobileagent.v2.spi.voice.VoiceToolCallResult
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class VoiceLevelPipelineAndStateTest {

    @Test
    fun continuousSoftThresholdIsContinuousAtFloor100AndSafeOnNaNOrNegative() {
        assertEquals(0f, VoiceAudioRmsMath.pcmRmsToLevel(Double.NaN))
        assertEquals(0f, VoiceAudioRmsMath.pcmRmsToLevel(-50.0))
        assertEquals(0f, VoiceAudioRmsMath.pcmRmsToLevel(60.0))
        assertEquals(0f, VoiceAudioRmsMath.pcmRmsToLevel(99.0))
        assertEquals(0f, VoiceAudioRmsMath.pcmRmsToLevel(100.0))
        val at101 = VoiceAudioRmsMath.pcmRmsToLevel(101.0)
        assertTrue(at101 > 0f && at101 < 0.02f, "Expected smooth onset at rms=101, got $at101")
        assertTrue(VoiceAudioRmsMath.pcmRmsToLevel(650.0) > at101)
        assertEquals(1f, VoiceAudioRmsMath.pcmRmsToLevel(32767.0))

        val samples = shortArrayOf(1000, -1000, 1000, -1000)
        assertEquals(1000.0, VoiceAudioRmsMath.pcm16ShortRms(samples, 4), 1e-6)
        assertEquals(0.0, VoiceAudioRmsMath.pcm16ShortRms(samples, 0), 1e-6)
        assertEquals(0f, VoiceAudioRmsMath.speechRecognizerRmsDbToLevel(Float.NaN))
        assertEquals(0f, VoiceAudioRmsMath.speechRecognizerRmsDbToLevel(-5f))
        assertEquals(1f, VoiceAudioRmsMath.speechRecognizerRmsDbToLevel(12f))
    }

    @Test
    fun throttlerIsThreadSafeBypassesTerminalZeroAndDedupsRepeatedZero() {
        val throttler = VoiceLevelThrottler(minIntervalMs = 33L)
        assertEquals(0.5f, throttler.tryEmit(0.5f, 100L))
        assertNull(throttler.tryEmit(0.6f, 110L))
        // Terminal 0f bypasses 33ms throttle immediately
        assertEquals(0f, throttler.tryEmit(0f, 112L, isTerminal = true))
        // Consecutive terminal 0f is deduped
        assertNull(throttler.tryEmit(0f, 113L, isTerminal = true))
        assertEquals(0.4f, throttler.tryEmit(0.4f, 150L))

        val pool = Executors.newFixedThreadPool(4)
        val latch = CountDownLatch(4)
        repeat(4) { tid ->
            pool.execute {
                for (i in 0 until 200) {
                    throttler.tryEmit((i % 10) / 10f, 200L + i * 5L + tid, isTerminal = (i % 25 == 0))
                }
                latch.countDown()
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        pool.shutdownNow()
    }

    @Test
    fun duplexArbiterHoldsOutput300msIgnoresInputEchoAndReleasesOnBargeIn() {
        val arbiter = VoiceDuplexLevelArbiter(outputHoldMs = 300L)
        arbiter.onSignal(VoiceLevelSignal(0.62f, VoiceLevelDirection.OUTPUT), nowMs = 1_000L, isMuted = false)
        // Concurrent INPUT echo during 300ms OUTPUT hold must not steal visual state or amplitude
        arbiter.onSignal(VoiceLevelSignal(0.18f, VoiceLevelDirection.INPUT), nowMs = 1_050L, isMuted = false)
        val duringHold = arbiter.resolve(nowMs = 1_200L, isMuted = false)
        assertTrue(duringHold.isSpeaking)
        assertEquals(VoiceLevelDirection.OUTPUT, duringHold.direction)
        assertEquals(0.62f, duringHold.effectiveLevel, 1e-5f)

        // Barge-in when unmuted immediately drops hold and switches back to INPUT
        arbiter.onSignal(VoiceLevelSignal(0f, VoiceLevelDirection.OUTPUT, isTerminal = true, isBargeIn = true), nowMs = 1_210L, isMuted = false)
        val afterBargeIn = arbiter.resolve(nowMs = 1_211L, isMuted = false)
        assertFalse(afterBargeIn.isSpeaking)
        assertEquals(VoiceLevelDirection.INPUT, afterBargeIn.direction)

        // Re-trigger OUTPUT hold and verify expiry after > 300ms
        arbiter.onSignal(VoiceLevelSignal(0.48f, VoiceLevelDirection.OUTPUT), nowMs = 2_000L, isMuted = false)
        assertTrue(arbiter.isSpeaking(nowMs = 2_299L))
        assertFalse(arbiter.isSpeaking(nowMs = 2_305L))
    }

    @Test
    fun sevenStatePriorityHandlesMutedWhileSpeakingThenFallsBackToMuted() {
        // Estop overrides everything
        assertEquals(
            VoiceprintVisualState.ESTOP,
            VoiceprintVisualStateResolver.resolve(
                VoiceprintStateFlags(true, true, true, true, true, true, true),
            ),
        )
        // Dismissed to typing shows CHAT even while voice is active
        assertEquals(
            VoiceprintVisualState.CHAT,
            VoiceprintVisualStateResolver.resolve(
                VoiceprintStateFlags(false, true, true, false, true, true, false),
            ),
        )
        // Connecting beats speaking/muted (even when isVoiceActive = true)
        assertEquals(
            VoiceprintVisualState.CONNECTING,
            VoiceprintVisualStateResolver.resolve(
                VoiceprintStateFlags(false, isVoiceActive = true, typingDismissed = false, isConnecting = true, isSpeaking = true, isMuted = true, isThinking = false),
            ),
        )
        // Mic muted + AI speaking => stays SPEAKING (button renders mute-active stroke separately)
        assertEquals(
            VoiceprintVisualState.SPEAKING,
            VoiceprintVisualStateResolver.resolve(
                VoiceprintStateFlags(false, true, false, false, isSpeaking = true, isMuted = true, isThinking = false),
            ),
        )
        // Once AI stops speaking while mic muted => falls back to Plan C MUTED dashed ring
        assertEquals(
            VoiceprintVisualState.MUTED,
            VoiceprintVisualStateResolver.resolve(
                VoiceprintStateFlags(false, true, false, false, isSpeaking = false, isMuted = true, isThinking = false),
            ),
        )
        // Unmuted + thinking => THINKING
        assertEquals(
            VoiceprintVisualState.THINKING,
            VoiceprintVisualStateResolver.resolve(
                VoiceprintStateFlags(false, true, false, false, isSpeaking = false, isMuted = false, isThinking = true),
            ),
        )
        // Unmuted + active => LISTENING
        assertEquals(
            VoiceprintVisualState.LISTENING,
            VoiceprintVisualStateResolver.resolve(
                VoiceprintStateFlags(false, true, false, false, isSpeaking = false, isMuted = false, isThinking = false),
            ),
        )
    }

    @Test
    fun dismissToTypingAntiBounceLatchPreservesScrollAndClearsOnHangupOrEstop() {
        val latch = ImmersiveVoiceUiLatch()
        latch.onVoiceStarted()
        assertTrue(latch.shouldShowImmersiveStage(elderCare = false, activeTabIsChat = true, voiceActive = true, connecting = false, emergencyKilled = false))
        latch.onDismissToTyping(currentScrollY = 640)
        assertEquals(640, latch.savedScrollY)
        assertFalse(latch.shouldShowImmersiveStage(elderCare = false, activeTabIsChat = true, voiceActive = true, connecting = false, emergencyKilled = false))
        assertTrue(latch.shouldShowReturnPill(elderCare = false, activeTabIsChat = true, voiceActive = true, emergencyKilled = false))

        latch.onReturnToVoice()
        assertTrue(latch.shouldShowImmersiveStage(elderCare = false, activeTabIsChat = true, voiceActive = true, connecting = false, emergencyKilled = false))
        assertFalse(latch.shouldShowReturnPill(elderCare = false, activeTabIsChat = true, voiceActive = true, emergencyKilled = false))

        latch.onDismissToTyping(320)
        latch.onEmergencyStop(wasVoiceActiveOrImmersive = true)
        assertFalse(latch.typingDismissed)
        assertTrue(latch.shouldShowImmersiveStage(elderCare = false, activeTabIsChat = true, voiceActive = false, connecting = false, emergencyKilled = true))
        latch.onEmergencyReset()
        assertFalse(latch.shouldShowImmersiveStage(elderCare = false, activeTabIsChat = true, voiceActive = false, connecting = false, emergencyKilled = false))
    }

    @Test
    fun dismissToTypingKeepsMuteThenReturnToVoiceAllowsUnmuteToListening() {
        val latch = ImmersiveVoiceUiLatch()
        val overrides = VoiceprintPreviewOverrideState()
        latch.onVoiceStarted()
        var realMuted = false
        fun visual() = VoiceprintVisualStateResolver.resolve(
            VoiceprintStateFlags(
                isEstopKilled = false,
                isVoiceActive = true,
                typingDismissed = latch.typingDismissed,
                isConnecting = false,
                isSpeaking = false,
                isMuted = overrides.resolveMuted(realMuted),
                isThinking = false,
            ),
        )
        assertEquals(VoiceprintVisualState.LISTENING, visual())

        // Immersive voice -> dismiss to typing: session preserves mute (real state), no preview override is written.
        realMuted = true
        overrides.onDismissToTyping()
        latch.onDismissToTyping(640)
        assertNull(overrides.muted)
        assertEquals(VoiceprintVisualState.CHAT, visual())
        assertTrue(latch.shouldShowReturnPill(elderCare = false, activeTabIsChat = true, voiceActive = true, emergencyKilled = false))

        // Return to voice: still muted, and the mute control reflects the real session state.
        overrides.onReturnToVoice()
        latch.onReturnToVoice()
        assertTrue(overrides.resolveMuted(realMuted))
        assertEquals(VoiceprintVisualState.MUTED, visual())

        // Tap mute to unmute: the stage must be able to leave MUTED and resume LISTENING.
        overrides.onUserToggleMute()
        realMuted = false
        assertFalse(overrides.resolveMuted(realMuted))
        assertEquals(VoiceprintVisualState.LISTENING, visual())
        assertTrue(latch.shouldShowImmersiveStage(elderCare = false, activeTabIsChat = true, voiceActive = true, connecting = false, emergencyKilled = false))
    }

    @Test
    fun stalePreviewMuteOverrideIsClearedByRealVoiceActionsUnlessPreviewIsActive() {
        val overrides = VoiceprintPreviewOverrideState()
        overrides.applyPreview(visual = null, muted = true)
        assertTrue(overrides.resolveMuted(realMuted = false))
        overrides.onReturnToVoice()
        assertNull(overrides.muted)
        assertFalse(overrides.resolveMuted(realMuted = false))

        overrides.applyPreview(visual = null, muted = true)
        overrides.onUserToggleMute()
        assertNull(overrides.muted)

        // An active debug preview keeps its overrides until cleared.
        overrides.setForceConnecting(true)
        overrides.applyPreview(VoiceprintVisualState.MUTED, muted = true)
        overrides.onUserToggleMute()
        overrides.onReturnToVoice()
        assertTrue(overrides.isPreviewActive)
        assertTrue(overrides.resolveMuted(realMuted = false))
        overrides.clear()
        assertFalse(overrides.isPreviewActive)
        assertFalse(overrides.resolveMuted(realMuted = false))
    }

    @Test
    fun orchestratorVoiceLevelListenerReceivesInputOutputBargeInWithoutTriggeringUiRebind() {
        var nowMs = 1_000L
        val audioIo = object : FullDuplexAudioIO {
            private var capturing = false
            private var muted = false
            override fun isCapturing(): Boolean = capturing
            override fun isMuted(): Boolean = muted
            override fun setMuted(muted: Boolean) { this.muted = muted }
            override fun startCapture(format: AudioFormatSpec, onFrame: (VoicePcmFrame) -> Unit, onAudioFocusLost: () -> Unit): Boolean {
                capturing = true
                return true
            }
            override fun stopCaptureAndRelease() { capturing = false }
            override fun playPcmFrame(frame: VoicePcmFrame) = Unit
            override fun flushPlaybackImmediately() = Unit
            override fun emergencyStopAndRelease() { capturing = false }
        }
        lateinit var engineEmit: (VoiceSessionEvent) -> Unit
        val fakeEngine = object : RealtimeVoiceEngine {
            override val engineKind = VoiceEngineKind.OPENAI_REALTIME_COMPAT
            override fun connect(config: VoiceEngineEndpointConfig, onEvent: (VoiceSessionEvent) -> Unit): Boolean {
                engineEmit = onEvent
                onEvent(VoiceSessionEvent.StateChanged(VoiceSessionState.LISTENING, engineKind, "ready", nowMs))
                return true
            }
            override fun sendAudioFrame(frame: VoicePcmFrame): Boolean = true
            override fun interrupt(): Boolean = true
            override fun submitToolResult(result: VoiceToolCallResult): Boolean = true
            override fun disconnect(reason: String) = Unit
        }
        val bus = EmergencyStopBus()
        val db = JdbcSqliteStore.open(":memory:")
        val catalog = SqliteFastBrainCatalogStore(db)
        val noOpExecutor = object : FastBrainActionExecutor {
            override fun queryBatterySummary(): String = ""
            override fun queryVolumeSummary(): String = ""
            override fun queryStorageMemoryThermalSummary(): String = ""
            override fun launchApp(packageName: String, activityName: String?): Boolean = false
            override fun setTorchNative(cameraId: String, enabled: Boolean): Boolean = false
            override fun setVolume(directionOrPercent: String): Boolean = false
            override fun setRingerMode(mode: String): Boolean = false
            override fun dispatchMediaKey(command: String): Boolean = false
            override fun performGlobalAction(actionKind: FastBrainActionKind): Boolean = false
            override fun openCameraPreview(targetPackage: String?): Boolean = false
            override fun openRecorderUi(targetPackage: String?): Boolean = false
            override fun openDialerDraft(phoneNumber: String?): Boolean = false
            override fun openSmsDraft(recipient: String?, body: String?): Boolean = false
            override fun openCalendarDraft(title: String?): Boolean = false
            override fun openMapQuery(query: String): Boolean = false
            override fun openHttpsUrl(url: String): Boolean = false
            override fun writeClipboard(text: String): Boolean = false
            override fun openShareSheet(text: String): Boolean = false
            override fun addLocalNote(content: String): Boolean = false
        }
        val coordinator = Mode1FastBrainFirstHopCoordinator(
            router = FastBrainPrimitiveRouter(catalog, noOpExecutor, emergencyStopBus = bus),
            emergencyStopBus = bus,
        )
        val orch = VoiceSessionOrchestrator(
            audioIo = audioIo,
            toolBridge = VoiceToolBridge(coordinator, bus),
            ledger = VoiceSessionLedger(),
            configStorage = object : VoiceConfigStorage {
                override fun load(): VoiceUserSettings = VoiceUserSettings(
                    priorityOrder = listOf(VoiceEngineKind.OPENAI_REALTIME_COMPAT),
                    openAiWsUrl = "wss://example.invalid/realtime",
                    openAiApiKey = "sk-test-valid-key",
                )
                override fun save(settings: VoiceUserSettings) = Unit
                override fun clearApiKeys() = Unit
            },
            engineFactory = { fakeEngine },
            emergencyStopBus = bus,
            vad = LocalEnergyVad(rmsThreshold = 650.0, minConsecutiveFrames = 3),
            nowEpochMs = { nowMs },
            watchdogPollIntervalMs = 0L,
        )

        val uiCalls = AtomicInteger(0)
        val uiToken = orch.attachUi(dispatchUi = { it() }) { uiCalls.incrementAndGet() }
        val signals = mutableListOf<VoiceLevelSignal>()
        val levelHandle = orch.registerVoiceLevelListener { signals += it }

        assertTrue(orch.startSession())
        val uiCallsAfterStart = uiCalls.get()

        // 1. Send INPUT PCM frame -> triggers INPUT signal, ZERO attachUi rebinds!
        val pcm2000 = pcmFrame(amplitude = 2000, timestampMs = 2_000L)
        nowMs = 2_000L
        orch.onMicrophonePcmFrame(pcm2000)
        assertEquals(uiCallsAfterStart, uiCalls.get(), "Input RMS must NOT trigger attachUi rebind")
        assertTrue(signals.any { it.direction == VoiceLevelDirection.INPUT && it.level > 0.2f })

        // 2. Receive AudioOut -> triggers OUTPUT signal, ZERO attachUi rebinds!
        nowMs = 2_100L
        engineEmit(VoiceSessionEvent.AudioOut(frame = pcmFrame(amplitude = 2500, timestampMs = 2_100L), engineKind = VoiceEngineKind.OPENAI_REALTIME_COMPAT, timestampMs = 2_100L))
        assertEquals(uiCallsAfterStart, uiCalls.get(), "Output RMS must NOT trigger attachUi rebind")
        assertTrue(signals.any { it.direction == VoiceLevelDirection.OUTPUT && it.level > 0.2f })

        // 3. 3 consecutive speech frames above 650.0 trigger Barge-in read-only signal
        for (k in 0 until 3) {
            nowMs = 2_200L + k * 40L
            orch.onMicrophonePcmFrame(pcmFrame(amplitude = 1800, timestampMs = nowMs))
        }
        assertTrue(signals.any { it.isBargeIn && it.direction == VoiceLevelDirection.OUTPUT && it.isTerminal })

        levelHandle.close()
        orch.detachUi(uiToken)
        orch.release()
        db.close()
    }

    @Test
    fun paletteDeviceTierAndSourceRedLinesHold() {
        assertEquals(1, VoiceprintParticlePolicy.renderStrideFor(DeviceTier.HIGH))
        assertEquals(2, VoiceprintParticlePolicy.renderStrideFor(DeviceTier.MID))
        assertEquals(3, VoiceprintParticlePolicy.renderStrideFor(DeviceTier.LOW))

        for (palette in listOf(
            MarsThemeTokens.EYE_CARE_DARK,
            MarsThemeTokens.EYE_CARE_DARK_WARM,
            MarsThemeTokens.EYE_CARE_LIGHT,
        )) {
            val violations = VoiceprintParticlePolicy.auditPalette(palette)
            assertTrue(violations.isEmpty(), "Palette violations: $violations")
        }

        val appRoot = sequenceOf(File("src/main"), File("app/src/main")).first(File::isDirectory)
        val mainActivity = File(appRoot, "kotlin/org/mobileagent/v2/app/MainActivity.kt").readText()
        assertFalse(mainActivity.contains("0.55f"), "Hardcoded 0.55f level must be removed from MainActivity.kt")
        assertFalse(mainActivity.contains("DEBUG_VOICEPRINT_PREVIEW"))
        assertFalse(mainActivity.contains("BuildConfig.DEBUG"))

        val micOffDrawable = File(appRoot, "res/drawable/horizon_mic_off.xml").readText()
        assertFalse(micOffDrawable.contains("#000000", ignoreCase = true))
        assertFalse(micOffDrawable.contains("#FFFFFF", ignoreCase = true))
        assertNotNull(EmergencyStopSource.ACTIVITY_BUTTON)
    }

    private fun pcmFrame(amplitude: Short, timestampMs: Long): VoicePcmFrame {
        val sampleCount = 160
        val buf = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(sampleCount) { buf.putShort(amplitude) }
        return VoicePcmFrame(buf.array(), sampleRateHz = 16_000, channels = 1, timestampMs = timestampMs)
    }
}
