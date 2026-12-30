package org.mobileagent.v2.app

import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.screen.ScreenshotOutcome
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Pure Kotlin session-scoped screenshot reuse, async prefetch, and rate-limit guard for Mode 1.
 *
 * - Reuses the previous in-memory JPEG when [surfaceFingerprint] is unchanged within [reuseTtlMs]
 *   (e.g., transient retries or JSON correction turns).
 * - Supports overlapping OS screenshot IPC with Gate 1 / diffing / prompt assembly via [prefetchAsync]
 *   and [awaitOrCapture].
 * - Skips invoking the OS screenshot bridge when less than [minIntervalMs] has elapsed since the
 *   last attempt so we avoid Android's `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT` without sleeping.
 * - Never writes screenshots to disk and clears cached pixels on `SecureWindowBlocked`.
 */
internal class Mode1VisualCaptureSession(
    private val nowMs: () -> Long,
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val reuseTtlMs: Long = DEFAULT_REUSE_TTL_MS,
    private val sleepMs: (Long) -> Unit = Thread::sleep,
) {
    data class Result(
        val image: ChatAttachment.Image?,
        val status: String,
        val jpegBytes: Int = 0,
        val maxLongEdgePx: Int = 0,
    )

    private var lastImage: ChatAttachment.Image? = null
    private var lastFingerprint: String? = null
    private var lastCapturedAtMs: Long = -1L
    private var lastAttemptAtMs: Long = -1L
    private var lastMaxLongEdgePx: Int = 0
    private var pendingFingerprint: String? = null
    private var pendingMaxLongEdgePx: Int = 0
    private var pendingFuture: CompletableFuture<Result>? = null

    @Synchronized
    fun captureOrReuse(
        surfaceFingerprint: String,
        capture: () -> ScreenshotOutcome,
    ): Result = captureOrReuse(surfaceFingerprint, maxLongEdgePx = 0, capture = capture)

    @Synchronized
    fun captureOrReuse(
        surfaceFingerprint: String,
        maxLongEdgePx: Int,
        capture: () -> ScreenshotOutcome,
    ): Result {
        val now = nowMs()
        val cached = lastImage
        if (cached != null &&
            lastFingerprint == surfaceFingerprint &&
            lastCapturedAtMs >= 0L &&
            (now - lastCapturedAtMs) in 0L..reuseTtlMs &&
            (maxLongEdgePx <= 0 || lastMaxLongEdgePx >= maxLongEdgePx)
        ) {
            return Result(
                image = cached,
                status = "reused",
                jpegBytes = cached.jpeg.size,
                maxLongEdgePx = lastMaxLongEdgePx,
            )
        }
        if (lastAttemptAtMs >= 0L && (now - lastAttemptAtMs) in 0L until minIntervalMs) {
            return if (cached != null && lastFingerprint == surfaceFingerprint && (now - lastCapturedAtMs) in 0L..reuseTtlMs) {
                Result(
                    image = cached,
                    status = "reused",
                    jpegBytes = cached.jpeg.size,
                    maxLongEdgePx = lastMaxLongEdgePx,
                )
            } else {
                Result(image = null, status = "rate_limited_local")
            }
        }
        lastAttemptAtMs = now
        return when (val outcome = capture()) {
            is ScreenshotOutcome.Captured -> {
                val image = ChatAttachment.Image(
                    name = "mode1-visual.jpg",
                    jpeg = outcome.jpegBytes,
                    thumbnail = ByteArray(0),
                )
                lastImage = image
                lastFingerprint = surfaceFingerprint
                lastCapturedAtMs = nowMs()
                lastMaxLongEdgePx = maxLongEdgePx
                Result(
                    image = image,
                    status = "captured",
                    jpegBytes = outcome.jpegBytes.size,
                    maxLongEdgePx = maxLongEdgePx,
                )
            }
            is ScreenshotOutcome.SecureWindowBlocked -> {
                clearCache()
                Result(image = null, status = "blocked_flag_secure")
            }
            is ScreenshotOutcome.Unavailable -> {
                Result(image = null, status = "unavailable:${outcome.reason}")
            }
        }
    }

    /**
     * Starts an asynchronous screenshot capture so OS IPC overlaps with tree inspection/prompt assembly.
     * No-op if the same fingerprint is already cached or in flight, or if inside the local rate-limit window.
     */
    fun prefetchAsync(
        surfaceFingerprint: String,
        executor: Executor,
        maxLongEdgePx: Int = 0,
        capture: () -> ScreenshotOutcome,
    ) {
        val future: CompletableFuture<Result>
        synchronized(this) {
            val now = nowMs()
            val cached = lastImage
            if (cached != null &&
                lastFingerprint == surfaceFingerprint &&
                lastCapturedAtMs >= 0L &&
                (now - lastCapturedAtMs) in 0L..reuseTtlMs &&
                (maxLongEdgePx <= 0 || lastMaxLongEdgePx >= maxLongEdgePx)
            ) {
                return
            }
            if (pendingFuture != null &&
                !pendingFuture!!.isDone &&
                pendingFingerprint == surfaceFingerprint &&
                (maxLongEdgePx <= 0 || pendingMaxLongEdgePx >= maxLongEdgePx)
            ) {
                return
            }
            if (lastAttemptAtMs >= 0L && (now - lastAttemptAtMs) in 0L until minIntervalMs) {
                return
            }
            pendingFuture?.cancel(false)
            val created = CompletableFuture<Result>()
            pendingFingerprint = surfaceFingerprint
            pendingMaxLongEdgePx = maxLongEdgePx
            pendingFuture = created
            future = created
        }
        runCatching {
            executor.execute {
                val res = runCatching { captureOrReuse(surfaceFingerprint, maxLongEdgePx, capture) }
                    .getOrElse { Result(image = null, status = "unavailable:prefetch_error") }
                future.complete(res)
                synchronized(this) {
                    if (pendingFuture === future) {
                        pendingFuture = null
                        pendingFingerprint = null
                        pendingMaxLongEdgePx = 0
                    }
                }
            }
        }.onFailure {
            future.complete(Result(image = null, status = "unavailable:executor_rejected"))
            synchronized(this) {
                if (pendingFuture === future) {
                    pendingFuture = null
                    pendingFingerprint = null
                    pendingMaxLongEdgePx = 0
                }
            }
        }
    }

    /**
     * Waits for an in-flight prefetch matching [surfaceFingerprint] up to [maxWaitMs], or falls
     * back to synchronous [captureOrReuse]. If an escalated [maxLongEdgePx] needs higher detail
     * than the prefetched frame, re-captures when outside the rate-limit window (otherwise reuses).
     */
    fun awaitOrCapture(
        surfaceFingerprint: String,
        maxWaitMs: Long,
        maxLongEdgePx: Int = 0,
        capture: () -> ScreenshotOutcome,
    ): Result {
        val inflight: CompletableFuture<Result>? = synchronized(this) {
            if (pendingFingerprint == surfaceFingerprint) pendingFuture else null
        }
        if (inflight != null) {
            val prefetched = try {
                inflight.get(maxWaitMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                return Result(image = null, status = "unavailable:prefetch_timeout")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return Result(image = null, status = "unavailable:interrupted")
            } catch (_: Exception) {
                null
            }
            if (prefetched != null) {
                if (prefetched.image != null && (maxLongEdgePx <= 0 || prefetched.maxLongEdgePx >= maxLongEdgePx)) {
                    return prefetched
                }
                if (prefetched.status == "blocked_flag_secure") {
                    return prefetched
                }
                if (prefetched.image != null) {
                    val upgraded = captureOrReuse(surfaceFingerprint, maxLongEdgePx, capture)
                    return if (upgraded.image != null) upgraded else prefetched
                }
            }
        }
        val firstAttempt = captureOrReuse(surfaceFingerprint, maxLongEdgePx, capture)
        if (firstAttempt.status != "rate_limited_local") return firstAttempt
        val remainingDebounce = synchronized(this) {
            if (lastAttemptAtMs >= 0L) {
                (minIntervalMs - (nowMs() - lastAttemptAtMs)).coerceIn(0L, minIntervalMs)
            } else 0L
        }
        if (remainingDebounce in 1L..maxWaitMs.coerceAtLeast(1L)) {
            try {
                sleepMs(remainingDebounce)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return Result(image = null, status = "unavailable:interrupted")
            }
            return captureOrReuse(surfaceFingerprint, maxLongEdgePx, capture)
        }
        return firstAttempt
    }

    @Synchronized
    fun clearCache() {
        lastImage = null
        lastFingerprint = null
        lastCapturedAtMs = -1L
        lastMaxLongEdgePx = 0
        pendingFuture?.cancel(false)
        pendingFuture = null
        pendingFingerprint = null
        pendingMaxLongEdgePx = 0
    }

    companion object {
        const val DEFAULT_MIN_INTERVAL_MS = 1_050L
        const val DEFAULT_REUSE_TTL_MS = 8_000L
    }
}
