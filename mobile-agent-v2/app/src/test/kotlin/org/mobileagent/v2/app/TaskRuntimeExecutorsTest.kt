package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.SECONDS

class TaskRuntimeExecutorsTest {
    @Test
    fun blockedQuantAndAgentWorkLeaveBothUiDbWorkersAndTerminalIoAvailable() {
        val executors = TaskRuntimeExecutors()
        val longJobsStarted = CountDownLatch(2)
        val bothUiJobsStarted = CountDownLatch(2)
        val releaseLongJobs = CountDownLatch(1)
        val longJob = Runnable {
            longJobsStarted.countDown()
            releaseLongJobs.await()
        }
        try {
            executors.quantExecutor.execute(longJob)
            executors.workstationAgentExecutor.execute(longJob)
            assertTrue(longJobsStarted.await(2, SECONDS))

            val uiJobs = List(2) {
                executors.uiDbExecutor.submit<Pair<String, Boolean>> {
                    bothUiJobsStarted.countDown()
                    assertTrue(bothUiJobsStarted.await(2, SECONDS))
                    Thread.currentThread().name to Thread.currentThread().isDaemon
                }
            }
            val terminal = executors.workstationIoExecutor.submit<Pair<String, Boolean>> {
                Thread.currentThread().name to Thread.currentThread().isDaemon
            }
            assertEquals("v2-workstation-io" to true, terminal.get(2, SECONDS))
            uiJobs.forEach { assertEquals("v2-ui-db-io" to true, it.get(2, SECONDS)) }
        } finally {
            releaseLongJobs.countDown()
            executors.uiDbExecutor.shutdownNow()
            executors.workstationIoExecutor.shutdownNow()
            executors.quantExecutor.shutdownNow()
            executors.workstationAgentExecutor.shutdownNow()
        }
    }

    @Test
    fun freshExecutorsHaveNoLiveThreadsUntilFirstTask() {
        val executors = TaskRuntimeExecutors()
        val pools = listOf(
            executors.uiDbExecutor,
            executors.quantExecutor,
            executors.workstationIoExecutor,
            executors.workstationAgentExecutor,
            executors.workstationBatchExecutor,
            executors.workstationSubagentExecutor,
        ).map { it as ThreadPoolExecutor }
        try {
            assertTrue(pools.all { it.poolSize == 0 }, "fresh executors must not start worker threads")
            executors.quantExecutor.submit(Callable { Unit }).get(2, SECONDS)
            assertEquals(1, (executors.quantExecutor as ThreadPoolExecutor).poolSize)
            assertTrue(
                pools.filter { it !== executors.quantExecutor }.all { it.poolSize == 0 },
                "only the touched executor may start a worker",
            )
        } finally {
            executors.close()
        }
        assertTrue(pools.all { it.isShutdown }, "close() must shut down every internal executor")
    }

    @Test
    fun singleExecutorWorkerReapsAfterKeepAlive() {
        val executor = RuntimeExecutors.newSingle("v2-test-reap", keepAliveMillis = 50L)
        try {
            assertTrue(executor.allowsCoreThreadTimeOut())
            val worker = executor.submit(Callable { Thread.currentThread() }).get(2, SECONDS)
            worker.join(2_000L)
            assertFalse(worker.isAlive, "idle single executor thread must exit after keep-alive")
            assertEquals(0, executor.poolSize)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun newSingleRejectsNonPositiveKeepAlive() {
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeExecutors.newSingle("v2-test-invalid-zero", keepAliveMillis = 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RuntimeExecutors.newSingle("v2-test-invalid-negative", keepAliveMillis = -1L)
        }
    }
}
