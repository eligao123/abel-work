package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Mode1RunControllerHostLifecyclePolicyTest {
    private class FakeHost(val name: String, val destroyed: Boolean = false)

    @Test
    fun switchedHostResolvesCurrentHostAndNeverDispatchesToOldHost() {
        val oldHost = FakeHost("old")
        val newHost = FakeHost("new")

        assertSame(
            newHost,
            Mode1UiHostPolicy.resolveCurrent(newHost, oldHost) { it.destroyed },
        )

        val dispatched = mutableListOf<String>()
        assertFalse(
            Mode1UiHostPolicy.dispatchOwned(newHost, oldHost, { it.destroyed }) {
                dispatched += it.name
            },
        )
        assertTrue(dispatched.isEmpty())

        assertTrue(
            Mode1UiHostPolicy.dispatchCurrent(newHost, oldHost, { it.destroyed }) {
                dispatched += it.name
            },
        )
        assertEquals(listOf("new"), dispatched)
    }

    @Test
    fun missingOrDestroyedHostSkipsUiDispatchWithoutThrowing() {
        val oldHost = FakeHost("old")
        val destroyedHost = FakeHost("destroyed", destroyed = true)

        assertNull(Mode1UiHostPolicy.resolveCurrent<FakeHost>(null, null) { it.destroyed })
        assertNull(Mode1UiHostPolicy.liveOwnedHost<FakeHost>(null, oldHost) { it.destroyed })
        assertNull(
            Mode1UiHostPolicy.liveOwnedHost(destroyedHost, destroyedHost) { it.destroyed },
            "destroyed owned host must not be dispatched",
        )
        assertNull(
            Mode1UiHostPolicy.resolveCurrent(destroyedHost, oldHost) { it.destroyed },
            "a destroyed current host must not silently fall back to an old host",
        )

        val dispatched = mutableListOf<String>()
        assertFalse(
            Mode1UiHostPolicy.dispatchOwned(null, oldHost, { it.destroyed }) {
                dispatched += it.name
            },
        )
        assertFalse(
            Mode1UiHostPolicy.dispatchCurrent(destroyedHost, oldHost, { it.destroyed }) {
                dispatched += it.name
            },
        )
        assertTrue(dispatched.isEmpty())
    }

    @Test
    fun completedTaskCleanupClearsCancelPendingAndTraceSteeringCallbacks() {
        val state = Mode1RunState()
        state.cancelPendingRun = {}
        state.traceSteeringAccepted = { }

        state.clearPendingLaunchCallbacks()

        assertNull(state.cancelPendingRun)
        assertNull(state.traceSteeringAccepted)
    }

    @Test
    fun cancelledTaskStopReturnsPendingCancelOnceAndClearsBothCallbacks() {
        val state = Mode1RunState()
        var cancelInvocations = 0
        val pendingCancel: () -> Unit = { cancelInvocations += 1 }
        state.cancelPendingRun = pendingCancel
        state.traceSteeringAccepted = { }

        val taken = state.clearPendingCallbacksForStop()
        assertSame(pendingCancel, taken)
        assertNull(state.cancelPendingRun)
        assertNull(state.traceSteeringAccepted)

        taken?.invoke()
        assertEquals(1, cancelInvocations)
        assertNull(state.clearPendingCallbacksForStop())
    }
}
