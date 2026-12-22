package org.mobileagent.v2.app.chat

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicReference

class WorkbenchRouteCancellationTest {
    @Test
    fun cancelledRequestBecomesStaleImmediately() {
        val turnId = Any()
        val session = "session-1"
        val generation = AtomicReference<Any?>("gen-1")
        val guard = WorkbenchRouteGuard(session, turnId, { session }, { session to turnId }, { generation.get() })
        assertTrue(guard.isCurrent(isCurrent = true))
        assertFalse(guard.isCurrent(isCurrent = false))
    }

    @Test
    fun emergencyStopGenerationChangeInvalidatesInFlightTurn() {
        val turnId = Any()
        val session = "session-1"
        val generation = AtomicReference<Any?>("gen-1")
        val guard = WorkbenchRouteGuard(session, turnId, { session }, { session to turnId }, { generation.get() })
        assertTrue(guard.isCurrent(true))

        generation.set("gen-2")
        assertFalse(guard.isCurrent(true), "a newer dispatch generation must invalidate the old turn")
        generation.set(String("gen-1".toCharArray()))
        assertFalse(guard.isCurrent(true), "returning to an equal-but-new generation object must stay stale")

        val killed = AtomicReference<Any?>("gen-1")
        val killedGuard = WorkbenchRouteGuard(session, turnId, { session }, { session to turnId }, { killed.get() })
        killed.set(null)
        assertFalse(killedGuard.isCurrent(true), "emergency stop (null generation) must cancel the turn")

        val alreadyKilled = WorkbenchRouteGuard(session, turnId, { session }, { session to turnId }, { null })
        assertFalse(alreadyKilled.isCurrent(true), "a turn opened during emergency stop never becomes current")
    }

    @Test
    fun nonCurrentRequestTurnAndSessionChangesAreRejected() {
        val turnId = Any()
        val otherTurn = Any()
        val session = "session-1"
        val activeSession = AtomicReference<String?>(session)
        val activeTurn = AtomicReference<Pair<String, Any>?>(session to turnId)
        val guard = WorkbenchRouteGuard(
            sessionId = session,
            turnId = turnId,
            activeSessionId = { activeSession.get() },
            activeTurn = { activeTurn.get() },
            generation = { "gen-1" },
        )
        assertTrue(guard.isCurrent(true))

        activeTurn.set(session to otherTurn)
        assertFalse(guard.isCurrent(true), "a superseded request turn must be rejected")
        activeTurn.set("session-2" to turnId)
        assertFalse(guard.isCurrent(true), "a turn owned by another session must be rejected")
        activeTurn.set(null)
        assertFalse(guard.isCurrent(true), "a dropped request turn must be rejected")

        activeTurn.set(session to turnId)
        activeSession.set("session-2")
        assertFalse(guard.isCurrent(true), "session switching must reject the previous session's turn")
        activeSession.set(null)
        assertFalse(guard.isCurrent(true), "clearing the active session must reject the turn")
    }

    @Test
    fun guardIsIdempotentAcrossRepeatedChecksAndTerminalStates() {
        val turnId = Any()
        val session = "session-1"
        val activeTurn = AtomicReference<Pair<String, Any>?>(session to turnId)
        val guard = WorkbenchRouteGuard(
            sessionId = session,
            turnId = turnId,
            activeSessionId = { session },
            activeTurn = { activeTurn.get() },
            generation = { "gen-1" },
        )
        repeat(5) { assertTrue(guard.isCurrent(true)) }
        activeTurn.set(null)
        repeat(5) { assertFalse(guard.isCurrent(true)) }
        activeTurn.set(session to turnId)
        repeat(5) { assertFalse(guard.isCurrent(isCurrent = false)) }
    }
}