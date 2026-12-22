package org.mobileagent.v2.app.trajectory

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class TrajectoryCollector(private val sanitizer: TrajectorySanitizer, private val sink: (SanitizedTrajectoryRecord) -> Unit) : TrajectoryRecorder, AutoCloseable {
    private val dropped = AtomicLong()
    private val executor = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(64), { r -> Thread(r, "mars-trajectory").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
    val droppedCount: Long get() = dropped.get()
    override fun record(turn: RawTurnTrajectory, runtimeSecrets: List<String>) {
        try { executor.execute { (sanitizer.sanitize(turn, runtimeSecrets) as? TrajectorySanitizeResult.Keep)?.record?.let(sink) } } catch (_: java.util.concurrent.RejectedExecutionException) { dropped.incrementAndGet() }
    }

    /**
     * Same as [record], but the runtime secret list is resolved on the collector thread so callers on the UI or
     * routing threads never pay for decrypting configuration. Fail-closed: if the secrets cannot be resolved the
     * turn is dropped (and counted) instead of being sanitized against an incomplete list.
     */
    fun recordWithSecrets(turn: RawTurnTrajectory, secretsProvider: () -> List<String>) {
        try {
            executor.execute {
                val secrets = runCatching(secretsProvider).getOrNull()
                if (secrets == null) {
                    dropped.incrementAndGet()
                } else {
                    (sanitizer.sanitize(turn, secrets) as? TrajectorySanitizeResult.Keep)?.record?.let(sink)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { dropped.incrementAndGet() }
    }
    override fun close() { executor.shutdown() }
}
