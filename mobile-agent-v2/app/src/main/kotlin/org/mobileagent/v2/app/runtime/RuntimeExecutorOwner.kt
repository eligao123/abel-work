package org.mobileagent.v2.app.runtime

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.mobileagent.v2.app.RuntimeExecutors
import org.mobileagent.v2.app.TaskRuntimeExecutors

/**
 * Owns the lazily-created worker pools used by the runtime facade.
 *
 * Construction is side-effect free: individual pools are created only when their getter is
 * first read, and worker threads start only after the first task is submitted. Closing only
 * touches pools that were actually initialized and also runs registered child cleanup hooks.
 */
internal class RuntimeExecutorOwner(
    private val executorsFactory: () -> TaskRuntimeExecutors = { TaskRuntimeExecutors() },
) {
    private val executorsLazy = lazy { executorsFactory() }
    val executors: TaskRuntimeExecutors get() = executorsLazy.value

    private val priceCompareExecutorLazy = lazy { RuntimeExecutors.newSingle("v2-price-compare") }
    val priceCompareExecutor: ThreadPoolExecutor get() = priceCompareExecutorLazy.value

    private val voiceExecutorLazy = lazy { RuntimeExecutors.newSingle("v2-voice-session") }
    val voiceExecutor: ThreadPoolExecutor get() = voiceExecutorLazy.value

    private val voiceToolExecutorLazy = lazy { RuntimeExecutors.newSingle("v2-voice-tool") }
    val voiceToolExecutor: ThreadPoolExecutor get() = voiceToolExecutorLazy.value

    private val voiceTurnExecutorLazy = lazy { RuntimeExecutors.newSingle("v2-voice-turn") }
    val voiceTurnExecutor: ThreadPoolExecutor get() = voiceTurnExecutorLazy.value

    private val agyAcpWorkerLazy = lazy { RuntimeExecutors.newSingle("v2-acp-chat") }
    val agyAcpWorker: ThreadPoolExecutor get() = agyAcpWorkerLazy.value

    private val agyAcpCleanupLazy = lazy {
        Executors.newFixedThreadPool(2, RuntimeExecutors.daemonThreadFactory("v2-acp-cleanup"))
    }
    val agyAcpCleanup: ExecutorService get() = agyAcpCleanupLazy.value

    private val chatIoExecutorLazy = lazy { RuntimeExecutors.newSingle("v2-chat-history") }
    val chatIoExecutor: ThreadPoolExecutor get() = chatIoExecutorLazy.value

    private val webResearchExecutorLazy = lazy {
        ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4),
            RuntimeExecutors.daemonThreadFactory("v2-web-research"),
        )
    }
    val webResearchExecutor: ThreadPoolExecutor get() = webResearchExecutorLazy.value

    private val modelIoExecutorLazy = lazy {
        Executors.newFixedThreadPool(2, RuntimeExecutors.daemonThreadFactory("v2-model-settings"))
    }
    val modelIoExecutor: ExecutorService get() = modelIoExecutorLazy.value

    private val terminalStopExecutorLazy = lazy { RuntimeExecutors.newSingle("v2-terminal-estop") }
    val terminalStopExecutor: ThreadPoolExecutor get() = terminalStopExecutorLazy.value

    private val executionDeadlineExecutorLazy = lazy {
        Executors.newSingleThreadScheduledExecutor(RuntimeExecutors.daemonThreadFactory("v2-execution-deadlines"))
    }
    val executionDeadlineExecutor: ScheduledExecutorService get() = executionDeadlineExecutorLazy.value

    private val shutdownHooks = CopyOnWriteArrayList<() -> Unit>()
    private val shutdownHooksRan = AtomicBoolean(false)

    /** Registers a child subsystem cleanup hook (for example trajectory or voice owned pools). */
    fun registerShutdownHook(hook: () -> Unit) {
        if (shutdownHooksRan.get()) {
            runCatching { hook() }
        } else {
            shutdownHooks += hook
        }
    }

    fun shutdownLazyExecutor(executor: Lazy<ExecutorService>) {
        if (!executor.isInitialized()) return
        runCatching { executor.value.shutdownNow() }
    }

    /** Snapshot of which lazily-created pools exist; useful for lifecycle assertions and tests. */
    internal fun initializedExecutorMap(): Map<String, Boolean> = linkedMapOf(
        "executors" to executorsLazy.isInitialized(),
        "priceCompare" to priceCompareExecutorLazy.isInitialized(),
        "voice" to voiceExecutorLazy.isInitialized(),
        "voiceTool" to voiceToolExecutorLazy.isInitialized(),
        "voiceTurn" to voiceTurnExecutorLazy.isInitialized(),
        "agyAcpWorker" to agyAcpWorkerLazy.isInitialized(),
        "agyAcpCleanup" to agyAcpCleanupLazy.isInitialized(),
        "chatIo" to chatIoExecutorLazy.isInitialized(),
        "webResearch" to webResearchExecutorLazy.isInitialized(),
        "modelIo" to modelIoExecutorLazy.isInitialized(),
        "terminalStop" to terminalStopExecutorLazy.isInitialized(),
        "executionDeadline" to executionDeadlineExecutorLazy.isInitialized(),
    )

    fun shutdownAllExecutorsIfCreated() {
        shutdownLazyExecutor(executionDeadlineExecutorLazy)
        shutdownLazyExecutor(terminalStopExecutorLazy)
        shutdownLazyExecutor(webResearchExecutorLazy)
        shutdownLazyExecutor(modelIoExecutorLazy)
        shutdownLazyExecutor(chatIoExecutorLazy)
        shutdownLazyExecutor(voiceTurnExecutorLazy)
        shutdownLazyExecutor(voiceToolExecutorLazy)
        shutdownLazyExecutor(voiceExecutorLazy)
        shutdownLazyExecutor(priceCompareExecutorLazy)
        shutdownLazyExecutor(agyAcpCleanupLazy)
        shutdownLazyExecutor(agyAcpWorkerLazy)
        if (shutdownHooksRan.compareAndSet(false, true)) {
            shutdownHooks.forEach { hook -> runCatching { hook() } }
        }
        if (executorsLazy.isInitialized()) runCatching { executorsLazy.value.close() }
    }
}