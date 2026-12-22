package org.mobileagent.v2.app.screen

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.mobileagent.v2.app.Mode1AccessibilityService
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

data class EdgeScreenAnalysisCompleted(
    val requestId: Long,
    val preset: ScreenAnalysisPreset,
    val captureMode: ScreenCaptureMode,
    val representation: ScreenRepresentation?,
    val result: ScreenAnalysisResult,
    val stitchLabel: String? = null,
)

/**
 * Coordinates strictly read-only accessibility tree capture, on-demand silent screenshot capture,
 * dual-track cloud analysis, and stale-request cancellation.
 */
class EdgeScreenAnalysisController(
    private val accessibilityReady: () -> Boolean,
    private val captureRepresentation: (ScreenCaptureMode) -> ScreenRepresentation?,
    private val captureScreenshot: () -> ScreenshotOutcome,
    private val withOverlayHiddenForScreenshot: (block: () -> ScreenshotOutcome) -> ScreenshotOutcome,
    private val transport: ScreenAnalysisTransport,
    private val executor: Executor,
    private val deliverResult: (EdgeScreenAnalysisCompleted) -> Unit,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val isCancelled: () -> Boolean = { false },
    private val capturePages: ((() -> Boolean) -> List<ScreenRepresentation>?)? = null,
) {
    private val activeRequestId = AtomicLong(0L)

    fun startAnalysis(
        requestId: Long,
        preset: ScreenAnalysisPreset,
        captureMode: ScreenCaptureMode,
        stitch: Boolean = false,
    ) {
        activeRequestId.set(requestId)
        executor.execute {
            runAnalysisTask(requestId, preset, captureMode, stitch)
        }
    }

    fun cancel(requestId: Long? = null) {
        if (requestId == null) {
            activeRequestId.incrementAndGet()
        } else {
            activeRequestId.compareAndSet(requestId, requestId + 1L)
        }
    }

    private fun isStillActive(requestId: Long): Boolean =
        activeRequestId.get() == requestId && !isCancelled()

    private fun runAnalysisTask(
        requestId: Long,
        preset: ScreenAnalysisPreset,
        captureMode: ScreenCaptureMode,
        stitch: Boolean,
    ) {
        var stitchLabel: String? = null
        val startedAtMs = clockMillis()
        fun elapsedMs(): Long = (clockMillis() - startedAtMs).coerceAtLeast(0L)
        fun emit(representation: ScreenRepresentation?, result: ScreenAnalysisResult) {
            if (!isStillActive(requestId)) return
            deliverResult(
                EdgeScreenAnalysisCompleted(
                    requestId = requestId,
                    preset = preset,
                    captureMode = captureMode,
                    representation = representation,
                    result = result,
                    stitchLabel = stitchLabel,
                ),
            )
        }

        if (!isStillActive(requestId)) return
        if (!accessibilityReady()) {
            emit(
                null,
                ScreenAnalysisResult.Failure(
                    preset = preset,
                    userMessage = "无障碍服务未连接，请先开启 Abel 无障碍服务",
                    recoverable = true,
                    elapsedMs = elapsedMs(),
                ),
            )
            return
        }

        val representation = runCatching {
            if (!stitch) return@runCatching captureRepresentation(captureMode)
            val captures = capturePages?.invoke { isStillActive(requestId) } ?: return@runCatching null
            val first = captures.firstOrNull() ?: return@runCatching null
            if (captures.any { it.packageName != first.packageName || it.passwordRedactedCount > 0 }) return@runCatching null
            val merged = MultiScreenStitcher.stitch(captures) ?: return@runCatching null
            if (merged.pseudoJsx.isBlank()) return@runCatching null
            stitchLabel = "已拼接 ${merged.screenCount} 屏 · 去重 ${merged.deduplicatedLines} 行"
            first.copy(pseudoJsx = merged.pseudoJsx, truncated = merged.truncated, suggestedTrack = AnalysisTrack.JSX_ONLY)
        }.getOrNull()
        if (!isStillActive(requestId)) return
        if (representation == null) {
            emit(
                null,
                ScreenAnalysisResult.Failure(
                    preset = preset,
                    userMessage = if (stitch) "拼屏已停止，请停留在同一可读页面重试" else "未能读取当前应用界面，请切换到目标应用后重试",
                    recoverable = true,
                    elapsedMs = elapsedMs(),
                ),
            )
            return
        }

        val selectedTrack = ScreenRepresentationEngine.decideTrack(representation.stats, captureMode).first
        if (stitch || selectedTrack == AnalysisTrack.JSX_ONLY) {
            val result = transport.analyze(
                ScreenAnalysisRequest(
                    preset = preset,
                    representation = representation,
                    jpegBytes = null,
                    requestedTrack = AnalysisTrack.JSX_ONLY,
                ),
            )
            emit(representation, result)
            return
        }

        val screenshotOutcome = runCatching {
            withOverlayHiddenForScreenshot { captureScreenshot() }
        }.getOrElse {
            ScreenshotOutcome.Unavailable("overlay_hide_error", "截屏准备失败，已尝试界面文本分析")
        }
        if (!isStillActive(requestId)) return

        when (screenshotOutcome) {
            is ScreenshotOutcome.Captured -> {
                val result = transport.analyze(
                    ScreenAnalysisRequest(
                        preset = preset,
                        representation = representation,
                        jpegBytes = screenshotOutcome.jpegBytes,
                        requestedTrack = AnalysisTrack.MULTIMODAL,
                    ),
                )
                emit(representation, result)
            }
            is ScreenshotOutcome.SecureWindowBlocked -> {
                if (representation.stats.meaningfulTextNodes == 0) {
                    emit(
                        representation,
                        ScreenAnalysisResult.ProtectedSkipped(
                            preset = preset,
                            notice = screenshotOutcome.userMessage,
                            elapsedMs = elapsedMs(),
                        ),
                    )
                } else {
                    val result = transport.analyze(
                        ScreenAnalysisRequest(
                            preset = preset,
                            representation = representation,
                            jpegBytes = null,
                            requestedTrack = AnalysisTrack.JSX_ONLY,
                            preNotice = screenshotOutcome.userMessage,
                        ),
                    )
                    emit(representation, result)
                }
            }
            is ScreenshotOutcome.Unavailable -> {
                if (representation.stats.meaningfulTextNodes == 0) {
                    emit(
                        representation,
                        ScreenAnalysisResult.Failure(
                            preset = preset,
                            userMessage = screenshotOutcome.userMessage,
                            recoverable = true,
                            elapsedMs = elapsedMs(),
                        ),
                    )
                } else {
                    val result = transport.analyze(
                        ScreenAnalysisRequest(
                            preset = preset,
                            representation = representation,
                            jpegBytes = null,
                            requestedTrack = AnalysisTrack.JSX_ONLY,
                            preNotice = screenshotOutcome.userMessage,
                        ),
                    )
                    emit(representation, result)
                }
            }
        }
    }

    companion object {
        fun createDefault(
            context: Context,
            withOverlayHiddenForScreenshot: (block: () -> ScreenshotOutcome) -> ScreenshotOutcome,
            deliverResult: (EdgeScreenAnalysisCompleted) -> Unit,
            isCancelled: () -> Boolean = { false },
        ): EdgeScreenAnalysisController {
            val appContext = context.applicationContext
            val mainHandler = Handler(Looper.getMainLooper())
            val worker = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "mars-edge-screen-analysis").apply { isDaemon = true }
            }
            val client = ScreenAnalysisCloudClient(
                endpointConfigProvider = { ScreenAnalysisEndpointConfig.fromConfigStore(appContext) },
                isCancelled = isCancelled,
            )
            return EdgeScreenAnalysisController(
                accessibilityReady = {
                    val svc = Mode1AccessibilityService.current
                    svc != null && svc.isBound
                },
                capturePages = { current -> AndroidPageCollector.collect(appContext, current) },
                captureRepresentation = { mode ->
                    Mode1AccessibilityService.current?.let { svc ->
                        AndroidScreenCaptureBridge.captureRepresentation(svc, captureMode = mode)
                    }
                },
                captureScreenshot = {
                    val svc = Mode1AccessibilityService.current
                    if (svc == null) {
                        ScreenshotOutcome.Unavailable(
                            reason = "service_unbound",
                            userMessage = "无障碍服务已断开，无法获取画面",
                        )
                    } else {
                        AndroidScreenCaptureBridge.captureSilentScreenshot(svc, worker)
                    }
                },
                withOverlayHiddenForScreenshot = withOverlayHiddenForScreenshot,
                transport = client,
                executor = worker,
                deliverResult = { completed -> mainHandler.post { deliverResult(completed) } },
                isCancelled = isCancelled,
            )
        }
    }
}
