package org.mobileagent.v2.app

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal object RuntimeExecutors {
    fun newSingle(name: String, keepAliveMillis: Long = 30_000L): ThreadPoolExecutor {
        require(keepAliveMillis > 0L) { "keepAliveMillis must be positive" }
        return ThreadPoolExecutor(
            1,
            1,
            keepAliveMillis,
            TimeUnit.MILLISECONDS,
            LinkedBlockingQueue(),
            daemonThreadFactory(name),
        ).apply { allowCoreThreadTimeOut(true) }
    }

    internal fun daemonThreadFactory(name: String): ThreadFactory = ThreadFactory { runnable ->
        Thread(runnable, name).apply { isDaemon = true }
    }
}

internal class TaskRuntimeExecutors : AutoCloseable {
    val uiDbExecutor = Executors.newFixedThreadPool(2, RuntimeExecutors.daemonThreadFactory("v2-ui-db-io"))
    val quantExecutor = RuntimeExecutors.newSingle("v2-quant-io")
    val workstationIoExecutor = RuntimeExecutors.newSingle("v2-workstation-io")
    val workstationAgentExecutor = RuntimeExecutors.newSingle("v2-workstation-agent")

    val workstationBatchExecutor = workstationWorkers("v2-workstation-batch")
    val workstationSubagentExecutor = workstationWorkers("v2-workstation-subagent")

    override fun close() {
        workstationAgentExecutor.shutdownNow()
        workstationBatchExecutor.shutdownNow().filterIsInstance<Future<*>>().forEach { it.cancel(true) }
        workstationSubagentExecutor.shutdownNow()
        workstationIoExecutor.shutdownNow()
        quantExecutor.shutdownNow()
        uiDbExecutor.shutdownNow()
    }

    private fun workstationWorkers(name: String): ThreadPoolExecutor {
        val sequence = AtomicInteger()
        return ThreadPoolExecutor(
            4, 4, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(12),
            ThreadFactory { runnable ->
                Thread(runnable, "$name-${sequence.incrementAndGet()}").apply { isDaemon = true }
            },
        ).apply { allowCoreThreadTimeOut(true) }
    }

}
