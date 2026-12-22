package org.mobileagent.v2.app.runtime

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class RuntimeExecutorOwnerTest {
    @Test
    fun constructAndReadGettersDoNotStartWorkersUntilFirstTask() {
        val owner = RuntimeExecutorOwner()
        try {
            val pools = listOf(
                owner.executors.uiDbExecutor as ThreadPoolExecutor,
                owner.executors.quantExecutor as ThreadPoolExecutor,
                owner.executors.workstationIoExecutor as ThreadPoolExecutor,
                owner.executors.workstationAgentExecutor as ThreadPoolExecutor,
                owner.executors.workstationBatchExecutor as ThreadPoolExecutor,
                owner.executors.workstationSubagentExecutor as ThreadPoolExecutor,
                owner.priceCompareExecutor,
                owner.voiceExecutor,
                owner.voiceToolExecutor,
                owner.voiceTurnExecutor,
                owner.chatIoExecutor,
                owner.webResearchExecutor,
                owner.terminalStopExecutor,
                owner.agyAcpWorker,
                owner.agyAcpCleanup as ThreadPoolExecutor,
                owner.modelIoExecutor as ThreadPoolExecutor,
            )
            val deadlineExecutorThreads = {
                Thread.getAllStackTraces().keys.filter { it.name == "v2-execution-deadlines" }
            }
            owner.executionDeadlineExecutor // getter must not start a thread either
            assertTrue(pools.all { it.poolSize == 0 }, "constructing/getters must not start worker threads")
            assertTrue(deadlineExecutorThreads().isEmpty(), "scheduled deadline executor must stay idle")

            val threadName = owner.executors.quantExecutor.submit(Callable { Thread.currentThread().name }).get(2, TimeUnit.SECONDS)
            assertEquals("v2-quant-io", threadName)
            assertTrue((owner.executors.quantExecutor as ThreadPoolExecutor).poolSize >= 1)
            assertTrue(
                pools.filter { it !== owner.executors.quantExecutor }.all { it.poolSize == 0 },
                "only the pool receiving the first task may start a worker",
            )
            assertTrue(deadlineExecutorThreads().isEmpty())
        } finally {
            owner.shutdownAllExecutorsIfCreated()
        }
    }

    @Test
    fun shutdownAllExecutorsIfCreatedOnlyClosesInitializedPools() {
        val owner = RuntimeExecutorOwner()
        owner.chatIoExecutor
        owner.priceCompareExecutor
        val before = owner.initializedExecutorMap()
        assertEquals(setOf("chatIo", "priceCompare"), before.filterValues { it }.keys)

        owner.shutdownAllExecutorsIfCreated()

        assertTrue(owner.chatIoExecutor.isShutdown)
        assertTrue(owner.priceCompareExecutor.isShutdown)
        val after = owner.initializedExecutorMap()
        assertEquals(setOf("chatIo", "priceCompare"), after.filterValues { it }.keys)
        assertFalse(after.getValue("executors"), "unused owner pools must not be instantiated")
        assertTrue(after.entries.filter { it.key !in setOf("chatIo", "priceCompare") }.none { it.value })
    }

    @Test
    fun repeatedShutdownIsIdempotentAndFreshOwnerStaysUntouched() {
        val owner = RuntimeExecutorOwner()
        owner.executors.uiDbExecutor.submit(Callable { Unit }).get(2, TimeUnit.SECONDS)
        assertDoesNotThrow {
            owner.shutdownAllExecutorsIfCreated()
            owner.shutdownAllExecutorsIfCreated()
        }
        assertTrue((owner.executors.uiDbExecutor as ThreadPoolExecutor).isShutdown)

        val fresh = RuntimeExecutorOwner()
        assertDoesNotThrow {
            fresh.shutdownAllExecutorsIfCreated()
            fresh.shutdownAllExecutorsIfCreated()
        }
        assertTrue(fresh.initializedExecutorMap().values.none { it })
    }

    @Test
    fun registeredHooksRunOnceAndOneFailureDoesNotBlockOthers() {
        val events = mutableListOf<String>()
        val owner = RuntimeExecutorOwner()
        owner.registerShutdownHook { events += "first" }
        owner.registerShutdownHook { error("hook boom") }
        owner.registerShutdownHook { events += "third" }

        owner.shutdownAllExecutorsIfCreated()

        assertEquals(listOf("first", "third"), events)
        owner.shutdownAllExecutorsIfCreated()
        assertEquals(listOf("first", "third"), events)

        owner.registerShutdownHook { events += "late" }
        assertEquals(listOf("first", "third", "late"), events)
    }

    @Test
    fun hookFailureDoesNotPreventClosingInitializedExecutors() {
        val owner = RuntimeExecutorOwner()
        owner.priceCompareExecutor
        owner.registerShutdownHook { throw IllegalStateException("boom") }

        owner.shutdownAllExecutorsIfCreated()

        assertTrue(owner.priceCompareExecutor.isShutdown)
    }
}