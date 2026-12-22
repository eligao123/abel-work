package org.mobileagent.v2.app.screen

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.Executor

class EdgeScreenAnalysisControllerTest {

    private val directExecutor = Executor { it.run() }

    private fun makeRepresentation(
        track: AnalysisTrack,
        meaningfulTextNodes: Int,
    ) = ScreenRepresentation(
        packageName = "com.example.app",
        pseudoJsx = if (meaningfulTextNodes > 0) "<Screen app=\"com.example.app\"><Text>商品详情</Text></Screen>" else "<Screen app=\"com.example.app\"></Screen>",
        truncated = false,
        passwordRedactedCount = 0,
        stats = ScreenVisualStats(
            totalVisibleNodes = maxOf(1, meaningfulTextNodes),
            meaningfulTextNodes = meaningfulTextNodes,
            totalTextChars = meaningfulTextNodes * 12,
            visualWidgetCount = if (track == AnalysisTrack.MULTIMODAL) 2 else 0,
            visualAreaRatio = if (track == AnalysisTrack.MULTIMODAL) 0.72f else 0.05f,
            hasLargeVisualSurface = track == AnalysisTrack.MULTIMODAL,
        ),
        suggestedTrack = track,
        routingReason = "test",
    )

    @Test
    fun structuredTextPageRunsJsxTrackWithoutHidingOverlayOrTakingScreenshot() {
        var hideCount = 0
        var screenshotCount = 0
        var receivedRequest: ScreenAnalysisRequest? = null
        var completed: EdgeScreenAnalysisCompleted? = null

        val controller = EdgeScreenAnalysisController(
            accessibilityReady = { true },
            captureRepresentation = { makeRepresentation(AnalysisTrack.JSX_ONLY, meaningfulTextNodes = 8) },
            captureScreenshot = {
                screenshotCount++
                ScreenshotOutcome.Captured(byteArrayOf(1, 2, 3), 1080, 2340)
            },
            withOverlayHiddenForScreenshot = { block ->
                hideCount++
                block()
            },
            transport = object : ScreenAnalysisTransport {
                override fun analyze(request: ScreenAnalysisRequest): ScreenAnalysisResult {
                    receivedRequest = request
                    return ScreenAnalysisResult.Success(
                        preset = request.preset,
                        summary = "• 纯文本结构分析完成",
                        rawText = "• 纯文本结构分析完成",
                        actualTrack = AnalysisTrack.JSX_ONLY,
                        elapsedMs = 120L,
                    )
                }
            },
            executor = directExecutor,
            deliverResult = { completed = it },
        )

        controller.startAnalysis(requestId = 1L, preset = ScreenAnalysisPreset.GENERAL, captureMode = ScreenCaptureMode.AUTO)

        assertEquals(0, hideCount)
        assertEquals(0, screenshotCount)
        assertEquals(AnalysisTrack.JSX_ONLY, receivedRequest?.requestedTrack)
        assertEquals(null, receivedRequest?.jpegBytes)
        assertTrue(completed?.result is ScreenAnalysisResult.Success)
    }

    @Test
    fun flagSecureWindowGracefullySkipsPixelsAndPromptsUserWithoutCrashing() {
        val events = mutableListOf<String>()
        var deliveredEmpty: EdgeScreenAnalysisCompleted? = null

        // Case A: FLAG_SECURE window with zero readable text nodes -> ProtectedSkipped without cloud call.
        val emptyTextController = EdgeScreenAnalysisController(
            accessibilityReady = { true },
            captureRepresentation = { makeRepresentation(AnalysisTrack.MULTIMODAL, meaningfulTextNodes = 0) },
            captureScreenshot = {
                events += "screenshot"
                ScreenshotOutcome.SecureWindowBlocked()
            },
            withOverlayHiddenForScreenshot = { block ->
                events += "hide"
                try {
                    block()
                } finally {
                    events += "restore"
                }
            },
            transport = object : ScreenAnalysisTransport {
                override fun analyze(request: ScreenAnalysisRequest): ScreenAnalysisResult {
                    error("cloud should not be called when both pixels and text are protected/empty")
                }
            },
            executor = directExecutor,
            deliverResult = { deliveredEmpty = it },
        )

        emptyTextController.startAnalysis(1L, ScreenAnalysisPreset.GENERAL, ScreenCaptureMode.AUTO)
        assertEquals(listOf("hide", "screenshot", "restore"), events)
        assertTrue(deliveredEmpty?.result is ScreenAnalysisResult.ProtectedSkipped)
        assertEquals(
            "当前页面受隐私保护，已跳过画面采集",
            (deliveredEmpty?.result as ScreenAnalysisResult.ProtectedSkipped).notice,
        )

        // Case B: FLAG_SECURE window that still exposes readable text -> degrades to JSX_ONLY with notice.
        var deliveredWithText: EdgeScreenAnalysisCompleted? = null
        var capturedReq: ScreenAnalysisRequest? = null
        val readableTextController = EdgeScreenAnalysisController(
            accessibilityReady = { true },
            captureRepresentation = { makeRepresentation(AnalysisTrack.MULTIMODAL, meaningfulTextNodes = 6) },
            captureScreenshot = { ScreenshotOutcome.SecureWindowBlocked() },
            withOverlayHiddenForScreenshot = { block -> block() },
            transport = object : ScreenAnalysisTransport {
                override fun analyze(request: ScreenAnalysisRequest): ScreenAnalysisResult {
                    capturedReq = request
                    return ScreenAnalysisResult.Success(
                        preset = request.preset,
                        summary = "• 仅基于文本节点分析",
                        rawText = "• 仅基于文本节点分析",
                        actualTrack = AnalysisTrack.JSX_ONLY,
                        degradedNotice = request.preNotice,
                    )
                }
            },
            executor = directExecutor,
            deliverResult = { deliveredWithText = it },
        )

        readableTextController.startAnalysis(2L, ScreenAnalysisPreset.GENERAL, ScreenCaptureMode.VISUAL)
        assertEquals(AnalysisTrack.JSX_ONLY, capturedReq?.requestedTrack)
        assertEquals("当前页面受隐私保护，已跳过画面采集", capturedReq?.preNotice)
        val ok = deliveredWithText?.result as ScreenAnalysisResult.Success
        assertEquals("当前页面受隐私保护，已跳过画面采集", ok.degradedNotice)
    }

    @Test
    fun staleCancelledRequestDoesNotDeliverResult() {
        val pending = mutableListOf<Runnable>()
        val delivered = mutableListOf<EdgeScreenAnalysisCompleted>()
        val controller = EdgeScreenAnalysisController(
            accessibilityReady = { true },
            captureRepresentation = { makeRepresentation(AnalysisTrack.JSX_ONLY, meaningfulTextNodes = 6) },
            captureScreenshot = { ScreenshotOutcome.Unavailable("unused", "unused") },
            withOverlayHiddenForScreenshot = { it() },
            transport = object : ScreenAnalysisTransport {
                override fun analyze(request: ScreenAnalysisRequest): ScreenAnalysisResult =
                    ScreenAnalysisResult.Success(request.preset, "ok", "ok", AnalysisTrack.JSX_ONLY)
            },
            executor = Executor { pending += it },
            deliverResult = { delivered += it },
        )

        controller.startAnalysis(10L, ScreenAnalysisPreset.GENERAL, ScreenCaptureMode.AUTO)
        controller.cancel(10L)
        pending.forEach(Runnable::run)

        assertTrue(delivered.isEmpty())
        assertFalse(pending.isEmpty())
    }

    @Test
    fun disconnectedAccessibilityReturnsRecoverableFailureWithoutCaptureOrCloudCall() {
        var captureCalled = false
        var screenshotCalled = false
        var cloudCalled = false
        var delivered: EdgeScreenAnalysisCompleted? = null

        val controller = EdgeScreenAnalysisController(
            accessibilityReady = { false },
            captureRepresentation = {
                captureCalled = true
                null
            },
            captureScreenshot = {
                screenshotCalled = true
                ScreenshotOutcome.Unavailable("unused", "unused")
            },
            withOverlayHiddenForScreenshot = { it() },
            transport = object : ScreenAnalysisTransport {
                override fun analyze(request: ScreenAnalysisRequest): ScreenAnalysisResult {
                    cloudCalled = true
                    return ScreenAnalysisResult.Failure(request.preset, "should not run")
                }
            },
            executor = directExecutor,
            deliverResult = { delivered = it },
        )

        controller.startAnalysis(99L, ScreenAnalysisPreset.GENERAL, ScreenCaptureMode.AUTO)

        assertFalse(captureCalled)
        assertFalse(screenshotCalled)
        assertFalse(cloudCalled)
        assertTrue(delivered?.result is ScreenAnalysisResult.Failure)
        val failure = delivered?.result as ScreenAnalysisResult.Failure
        assertTrue(failure.recoverable)
        assertTrue(failure.userMessage.contains("无障碍"))
    }
    private fun analyzeStitched(
        pages: () -> List<ScreenRepresentation>?,
        cancelled: () -> Boolean = { false },
    ): Pair<ScreenAnalysisRequest?, EdgeScreenAnalysisCompleted?> {
        var submitted: ScreenAnalysisRequest? = null
        var completed: EdgeScreenAnalysisCompleted? = null
        val controller = EdgeScreenAnalysisController(
            accessibilityReady = { true },
            captureRepresentation = { error("single capture") },
            captureScreenshot = { error("pixels") },
            withOverlayHiddenForScreenshot = { error("pixels") },
            transport = object : ScreenAnalysisTransport {
                override fun analyze(request: ScreenAnalysisRequest): ScreenAnalysisResult {
                    submitted = request
                    return ScreenAnalysisResult.Success(request.preset, "结果", "结果", request.requestedTrack)
                }
            },
            executor = directExecutor,
            deliverResult = { completed = it },
            isCancelled = cancelled,
            capturePages = { pages() },
        )
        controller.startAnalysis(7L, ScreenAnalysisPreset.GENERAL, ScreenCaptureMode.AUTO, stitch = true)
        return submitted to completed
    }

    @Test fun stitchForcesStructuredOnlyDeduplicatesAndCapsAtFour() {
        val first = makeRepresentation(AnalysisTrack.MULTIMODAL, 4)
        val (request, completed) = analyzeStitched({ (1..5).map { first.copy(pseudoJsx = "重复\n正文$it") } })
        assertEquals(AnalysisTrack.JSX_ONLY, request?.requestedTrack)
        assertEquals(null, request?.jpegBytes)
        assertEquals("已拼接 4 屏 · 去重 3 行", completed?.stitchLabel)
        assertFalse(requireNotNull(completed?.representation).pseudoJsx.contains("正文5"))
    }

    @Test fun stitchRejectsEmptyProtectedOrChangedPackageBeforeUpload() {
        val first = makeRepresentation(AnalysisTrack.JSX_ONLY, 5)
        for (frames in listOf(emptyList(), listOf(first, first.copy(packageName = "another.app")),
            listOf(first.copy(passwordRedactedCount = 1)))) {
            val (submitted, completed) = analyzeStitched({ frames })
            assertEquals(null, submitted)
            assertTrue(completed?.result is ScreenAnalysisResult.Failure)
        }
    }

    @Test fun stitchCancellationDuringCaptureDropsBothSubmissionAndResult() {
        var stopped = false
        val result = analyzeStitched({
            stopped = true
            listOf(makeRepresentation(AnalysisTrack.JSX_ONLY, 2))
        }, { stopped })
        assertEquals(null to null, result)
    }
}
