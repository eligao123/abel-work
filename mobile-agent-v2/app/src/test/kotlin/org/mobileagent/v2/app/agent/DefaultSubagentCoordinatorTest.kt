package org.mobileagent.v2.app.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mobileagent.v2.app.agent.contracts.SubagentOutcome
import org.mobileagent.v2.app.agent.contracts.SubagentSpec
import org.mobileagent.v2.app.agent.contracts.SubagentState

@Timeout(5)
class DefaultSubagentCoordinatorTest {
    @Test
    fun runsSubagentsConcurrentlyAndRetainsEachOutcome() = runBlocking {
        val counts = Channel<Int>(Channel.UNLIMITED)
        val coordinator = DefaultSubagentCoordinator(this) { counts.trySend(it) }
        val started = Channel<String>(2)
        val release = CompletableDeferred<Unit>()
        val first = completed("first")
        val second = completed("second")

        val firstId = coordinator.submit(spec(first.id)) {
            started.send(first.id)
            release.await()
            first
        }
        val secondId = coordinator.submit(spec(second.id)) {
            started.send(second.id)
            release.await()
            second
        }

        assertEquals(setOf(first.id, second.id), setOf(firstId, secondId))
        assertEquals(setOf(firstId, secondId), setOf(started.receive(), started.receive()))
        assertEquals(2, coordinator.activeCount())
        assertEquals(SubagentState.RUNNING, coordinator.latestOutcome(firstId)?.state)
        assertEquals(SubagentState.RUNNING, coordinator.latestOutcome(secondId)?.state)

        release.complete(Unit)
        assertEquals(listOf(1, 2, 1, 0), List(4) { counts.receive() })
        assertEquals(first, coordinator.latestOutcome(firstId))
        assertEquals(second, coordinator.latestOutcome(secondId))
        assertEquals(0, coordinator.activeCount())
    }

    @Test
    fun isolatesFailureWithAShortSanitizedSummary() = runBlocking {
        val counts = Channel<Int>(Channel.UNLIMITED)
        val coordinator = DefaultSubagentCoordinator(this) { counts.trySend(it) }
        val siblingStarted = CompletableDeferred<Unit>()
        val releaseSibling = CompletableDeferred<Unit>()
        val sibling = completed("sibling")

        val failingId = coordinator.submit(spec("failing")) {
            siblingStarted.await()
            error("private exception detail\nraw stack frame")
        }
        coordinator.submit(spec(sibling.id)) {
            siblingStarted.complete(Unit)
            releaseSibling.await()
            sibling
        }

        assertEquals(listOf(1, 2, 1), List(3) { counts.receive() })
        val failure = requireNotNull(coordinator.latestOutcome(failingId))
        assertEquals(SubagentState.FAILED, failure.state)
        assertTrue(failure.briefSummary.length in 1..15)
        assertFalse(failure.briefSummary.contains("private"))
        assertNull(failure.requiresGate2Reason)
        assertEquals(SubagentState.RUNNING, coordinator.latestOutcome(sibling.id)?.state)

        releaseSibling.complete(Unit)
        assertEquals(0, counts.receive())
        assertEquals(sibling, coordinator.latestOutcome(sibling.id))
    }

    @Test
    fun cancelsOnlyTheRequestedSubagentAndEventuallyReportsZero() = runBlocking {
        val counts = Channel<Int>(Channel.UNLIMITED)
        val coordinator = DefaultSubagentCoordinator(this) { counts.trySend(it) }
        val started = CompletableDeferred<Unit>()
        val releaseSibling = CompletableDeferred<Unit>()
        val sibling = completed("sibling")

        val cancelledId = coordinator.submit(spec("cancelled")) {
            started.complete(Unit)
            awaitCancellation()
        }
        coordinator.submit(spec(sibling.id)) {
            releaseSibling.await()
            sibling
        }

        started.await()
        coordinator.cancel(cancelledId)
        assertEquals(listOf(1, 2, 1), List(3) { counts.receive() })
        assertEquals(SubagentState.CANCELLED, coordinator.latestOutcome(cancelledId)?.state)
        assertEquals(1, coordinator.activeCount())

        releaseSibling.complete(Unit)
        assertEquals(0, counts.receive())
        assertEquals(0, coordinator.activeCount())
        assertEquals(sibling, coordinator.latestOutcome(sibling.id))
    }

    @Test
    fun clearsTheCountWhenCancelledBeforeStarting() = runBlocking {
        val counts = Channel<Int>(Channel.UNLIMITED)
        val coordinator = DefaultSubagentCoordinator(this) { counts.trySend(it) }
        var ran = false

        val id = coordinator.submit(spec("queued")) {
            ran = true
            completed("queued")
        }
        assertEquals(SubagentState.PENDING, coordinator.latestOutcome(id)?.state)
        coordinator.cancel(id)

        assertEquals(listOf(1, 0), List(2) { counts.receive() })
        assertEquals(SubagentState.CANCELLED, coordinator.latestOutcome(id)?.state)
        assertEquals(0, coordinator.activeCount())
        assertFalse(ran)
    }

    @Test
    fun cancellingTheWaiterCancelsItsCoordinatorJob() = runBlocking {
        val counts = Channel<Int>(Channel.UNLIMITED)
        val coordinator = DefaultSubagentCoordinator(this) { counts.trySend(it) }
        val started = CompletableDeferred<Unit>()
        val waiter = async {
            coordinator.submitAndAwait(spec("awaited")) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        waiter.cancelAndJoin()
        assertEquals(listOf(1, 0), List(2) { counts.receive() })
        assertEquals(SubagentState.CANCELLED, coordinator.latestOutcome("awaited")?.state)
        assertEquals(0, coordinator.activeCount())
    }

    @Test
    fun preservesTheGate2OutcomeAsReturned() = runBlocking {
        val counts = Channel<Int>(Channel.UNLIMITED)
        val coordinator = DefaultSubagentCoordinator(this) { counts.trySend(it) }
        val gated = SubagentOutcome(
            id = "gated",
            state = SubagentState.NEEDS_GATE2,
            briefSummary = "等待审批",
            requiresGate2Reason = " 外部操作需确认\n保留审批提示 ",
        )

        val outcome = coordinator.submitAndAwait(spec(gated.id)) { gated }

        assertEquals(listOf(1, 0), List(2) { counts.receive() })
        assertSame(gated, outcome)
        assertSame(gated, coordinator.latestOutcome(gated.id))
    }

    private fun spec(id: String) = SubagentSpec(id, role = "test", prompt = "test")

    private fun completed(id: String) = SubagentOutcome(id, SubagentState.COMPLETED, "已完成")
}
