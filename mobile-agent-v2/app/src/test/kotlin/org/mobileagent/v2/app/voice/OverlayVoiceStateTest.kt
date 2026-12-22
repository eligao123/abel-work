package org.mobileagent.v2.app.voice

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.LazyStopGuard
import org.mobileagent.v2.app.OverlayVoiceRelayController
import org.mobileagent.v2.app.OverlayVoiceRelayController.Mode
import org.mobileagent.v2.app.OverlayVoiceRelayController.State
import org.mobileagent.v2.app.OverlayVoiceRelayController.UiState

class OverlayVoiceStateTest {
    private class FakeRelay {
        var stopSpeechCalls = 0
        var stopListeningCalls = 0
        var requestFocusCalls = 0
        var abandonFocusCalls = 0
        val emittedStates = mutableListOf<UiState>()
        val controller = OverlayVoiceRelayController(
            speak = { _, _ -> },
            stopSpeech = { stopSpeechCalls++ },
            startListening = { _, _, _, _, _ -> true },
            stopListening = { stopListeningCalls++ },
            schedule = { _, _ -> Any() },
            cancelScheduled = {},
            requestAudioFocus = { requestFocusCalls++ },
            abandonAudioFocus = { abandonFocusCalls++ },
            emergencyKilled = { false },
            onUiStateChanged = { emittedStates += it },
        )
    }

    @Test
    fun emergencyStopMapsAnyActiveOverlayStateBackToIdle() {
        val active = UiState(state = State.LISTENING, mode = Mode.CLARIFICATION, canRetryTapToSpeak = true)
        val emergencyState = OverlayVoiceStatePolicy.effectiveUiState(active, emergencyKilled = true)
        assertEquals(State.IDLE, emergencyState.state)
        assertEquals(Mode.NONE, emergencyState.mode)
        assertEquals(UiState(), emergencyState)
        assertEquals(active, OverlayVoiceStatePolicy.effectiveUiState(active, emergencyKilled = false))
    }

    @Test
    fun stopAlwaysReleasesAudioFocusAndReturnsToIdle() {
        val relay = FakeRelay()
        relay.controller.startClarificationRelay("要不要继续？", {}, {})
        assertEquals(State.SPEAKING, relay.controller.currentUiState.state)
        assertTrue(relay.requestFocusCalls >= 1)

        relay.controller.stop()
        assertTrue(relay.abandonFocusCalls >= 1)
        assertTrue(relay.stopSpeechCalls >= 1)
        assertEquals(State.IDLE, relay.controller.currentUiState.state)
        assertEquals(State.IDLE, relay.emittedStates.last().state)
    }

    @Test
    fun concurrentStateTransitionsAndStopsStayThreadSafe() {
        val relay = FakeRelay()
        val failures = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(4)
        val tasks = (0 until 4).map { worker ->
            pool.submit {
                repeat(200) { iteration ->
                    try {
                        if ((worker + iteration) % 2 == 0) {
                            relay.controller.stop()
                        } else {
                            val current = relay.controller.currentUiState
                            if (current.state != State.SPEAKING && current.state != State.IDLE) {
                                failures.incrementAndGet()
                            }
                            val mapped = OverlayVoiceStatePolicy.effectiveUiState(current, emergencyKilled = true)
                            if (mapped.state != State.IDLE) failures.incrementAndGet()
                        }
                    } catch (_: Throwable) {
                        failures.incrementAndGet()
                    }
                }
            }
        }
        tasks.forEach { it.get(5, TimeUnit.SECONDS) }
        pool.shutdownNow()
        assertEquals(0, failures.get())
        assertEquals(State.IDLE, relay.controller.currentUiState.state)
    }

    @Test
    fun stopBeforeInitializationNeverTriggersLazyConstruction() {
        var constructions = 0
        var stops = 0
        val delegate = lazy {
            constructions++
            Any()
        }
        assertFalse(LazyStopGuard.stopIfInitialized(delegate) { stops++ })
        assertEquals(0, constructions)
        assertEquals(0, stops)

        assertNotNull(delegate.value)
        assertEquals(1, constructions)
        assertTrue(LazyStopGuard.stopIfInitialized(delegate) { stops++ })
        assertEquals(1, stops)
    }

    @Test
    fun emergencyKilledRelayDoesNotStartListeningWhenKilled() {
        val relay = OverlayVoiceRelayController(
            speak = { _, _ -> },
            stopSpeech = {},
            startListening = { _, _, _, _, _ -> true },
            stopListening = {},
            schedule = { _, _ -> Any() },
            cancelScheduled = {},
            emergencyKilled = { true },
        )
        relay.startMidTaskSteeringRelay({}, {}, {})
        assertEquals(State.IDLE, relay.currentUiState.state)
        assertEquals(Mode.NONE, relay.currentUiState.mode)
    }
}