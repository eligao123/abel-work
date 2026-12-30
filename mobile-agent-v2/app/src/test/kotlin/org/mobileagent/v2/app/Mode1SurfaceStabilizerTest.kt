package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.WindowSecurityState

class Mode1SurfaceStabilizerTest {
    private var now = 0L

    @Test
    fun `waits through the recorded 84 to 4 skeleton and returns the newest populated capture`() {
        val refreshed = frame(4, "loading")
        val change = change(84, refreshed)
        val lastCapture = frame(106, "ready", captureId = "latest")

        assertTrue(change.shouldSettle())
        val settled = await(change) {
            when (now) {
                0L, 100L, 200L, 300L -> refreshed
                400L, 500L, 600L -> frame(106, "ready", captureId = "ready-$now")
                else -> lastCapture
            }
        }

        assertSame(lastCapture.capture, settled)
        assertEquals(700L, now)
    }

    @Test
    fun `the recorded 106 to 40 churn times out without returning a capture`() {
        val change = change(106, frame(40, "refreshed"), action = ActionKind.SWIPE)

        assertNull(await(change) { frame(if (now % 200 == 0L) 40 else 106, "refresh-$now") })
        assertEquals(7_050L, now)
        assertTrue(change.receipt(timedOut = true).contains("第 17 步拟滑动，等待后页面仍未稳定（106 → 40 个节点），动作未执行"))
    }

    @Test
    fun `keeps the Meituan search controls in focus while unrelated content refreshes`() {
        val refreshed = searchFrame(36)
        var usedFocus = false
        val result = Mode1SurfaceStabilizer.await(
            frame(63, "planned").capture.surface, refreshed.windowId,
            { searchFrame(if (now % 200 == 0L) 36 else 63) },
            { now }, {}, { now += it }, { usedFocus = true },
        )

        assertEquals(300L, now)
        assertEquals("page-300", result?.surface?.surfaceFingerprint)
        assertEquals(63, result?.surface?.nodes?.size)
        assertTrue(usedFocus)
    }

    @Test
    fun `waits for the search area on Meituan navigation before planning a tap`() {
        val previous = frame(42, "previous").capture.surface
        val initial = searchFrame(60, overlay = true)
        assertTrue(Mode1SurfaceStabilizer.shouldSettleMeituanNavigation(previous, initial))
        assertFalse(Mode1SurfaceStabilizer.shouldSettleMeituanNavigation(initial.capture.surface, initial))
        val result = Mode1SurfaceStabilizer.await(
            referenceSurface = previous,
            windowId = initial.windowId,
            read = { if (now < 200L) searchFrame(60, overlay = true) else searchFrame(36) },
            nowMillis = { now },
            checkRunning = {},
            sleep = { now += it },
        )

        assertEquals(500L, now)
        assertEquals("page-500", result?.surface?.captureId)
        assertEquals(36, result?.surface?.nodes?.size)
        assertTrue(result?.surface?.localRiskNodes.orEmpty().isEmpty())
    }

    @Test
    fun `recognizes the search icon and submit button observed on S24`() {
        val refreshed = meituanSearchIconFrame(36)
        val result = await(change(114, refreshed)) {
            meituanSearchIconFrame(if (now % 200 == 0L) 36 else 114)
        }

        assertEquals(300L, now)
        assertEquals("page-300", result?.surface?.surfaceFingerprint)
        assertEquals(114, result?.surface?.let { it.nodes.size + it.localRiskNodes.size })
    }

    @Test
    fun `two slow Meituan frames can settle despite a rotating search suggestion`() {
        val first = meituanSearchIconFrame(65)
        var reads = 0
        val result = await(change(65, first)) {
            now += 2_400L
            val sample = meituanSearchIconFrame(if (++reads == 1) 65 else 64)
            val surface = sample.capture.surface
            val suggestion = PrunedNode(
                "suggestion", text = if (reads == 1) "汉堡" else "奶茶",
                bounds = RectPx(120, 373, 800, 425),
            )
            sample.copy(capture = sample.capture.copy(surface = surface.copy(nodes = surface.nodes + suggestion)))
        }

        assertEquals(2, reads)
        assertEquals(4_900L, now)
        assertEquals("奶茶", result?.surface?.nodes?.last()?.text)
    }

    @Test
    fun `waits for the changed search query or covering controls to settle`() {
        val refreshed = searchFrame(36)
        val result = await(change(63, refreshed)) {
            searchFrame(
                count = 36,
                query = if (now < 200L) "咖啡" else "拿铁",
                overlay = now in 200L..300L,
            )
        }

        assertEquals(700L, now)
        assertEquals("拿铁", result?.surface?.nodes?.first()?.text)
    }

    @Test
    fun `does not use search focus after the search field disappears or becomes ambiguous`() {
        val refreshed = searchFrame(36)
        assertNull(await(change(63, refreshed)) {
            val sample = searchFrame(36)
            val nodes = sample.capture.surface.nodes
            val updated = if (now < 200L) nodes else if (now < 400L) nodes.drop(1) else {
                nodes + nodes.first().copy(nodeId = "second-field")
            }
            sample.copy(capture = sample.capture.copy(surface = sample.capture.surface.copy(nodes = updated)))
        })
        assertEquals(7_050L, now)
    }

    @Test
    fun `a checkout marker outside the search area still returns to the normal window policy`() {
        val refreshed = searchFrame(36)
        val checkout = PrunedNode("checkout", text = "提交订单", bounds = RectPx(680, 2100, 1000, 2260))
        val result = await(change(63, refreshed)) {
            val sample = searchFrame(36)
            if (now < 200L) sample else sample.copy(
                capture = sample.capture.copy(surface = sample.capture.surface.copy(localRiskNodes = listOf(checkout))),
            )
        }

        assertEquals(200L, now)
        assertEquals(listOf(checkout), result?.surface?.localRiskNodes)
    }

    @Test
    fun `missing frames break the stability interval`() {
        val frame = frame(40, "ready")
        assertSame(frame.capture, await(change(106, frame)) { if (now == 200L) null else frame })
        assertEquals(600L, now)
    }

    @Test
    fun `hands off window changes and protected pages as soon as they are seen`() {
        val ordinary = frame(106, "ready")
        val change = change(106, ordinary)
        val protectedSurface = ordinary.capture.surface.copy(windowSecurityState = WindowSecurityState.SUSPECTED_PROTECTED)
        val protected = ordinary.copy(capture = ordinary.capture.copy(surface = protectedSurface))
        val checkoutSurface = ordinary.capture.surface.copy(activityHint = "checkout")
        val checkout = ordinary.copy(capture = ordinary.capture.copy(surface = checkoutSurface))
        val otherPackage = ordinary.copy(capture = ordinary.capture.copy(
            surface = ordinary.capture.surface.copy(packageName = "com.android.settings"),
        ))
        for (boundary in listOf(ordinary.copy(windowId = 8), otherPackage, protected, checkout)) {
            now = 0
            assertFalse(change.copy(refreshed = boundary).shouldSettle())
            assertSame(boundary.capture, await(change) { if (now == 0L) ordinary else boundary })
            assertEquals(100L, now)
        }
        assertFalse(Mode1SurfaceStabilizer.shouldSettleMeituanNavigation(null, checkout))
        assertFalse(Mode1SurfaceStabilizer.shouldSettleMeituanNavigation(null, protected))
        assertFalse(change.copy(plannedWindowId = null).shouldSettle())
    }

    @Test
    fun `a stop while reading prevents returning an otherwise stable sample`() {
        val sample = frame(40, "ready")
        var stopped = false
        assertThrows(InterruptedException::class.java) {
            Mode1SurfaceStabilizer.await(
                referenceSurface = frame(106, "planned").capture.surface,
                windowId = sample.windowId,
                read = {
                    if (now == 300L) stopped = true
                    sample
                },
                nowMillis = { now },
                checkRunning = { if (stopped) throw InterruptedException() },
                sleep = { now += it },
            )
        }
        assertEquals(300L, now)
    }

    @Test
    fun `settles through a 67-node Meituan shimmer skeleton even when the fingerprint repeats`() {
        val searchHeader = listOf(
            PrunedNode("back", contentDescription = "返回", clickable = true, bounds = RectPx(0, 128, 111, 220)),
            PrunedNode("input", text = "美式咖啡", editable = true, bounds = RectPx(153, 132, 844, 216)),
            PrunedNode("search", text = "搜索", clickable = true, bounds = RectPx(844, 126, 940, 222)),
            PrunedNode("icon1", bounds = RectPx(982, 135, 1044, 213), clickable = true),
            PrunedNode("icon2", bounds = RectPx(982, 135, 1044, 174)),
            PrunedNode("icon3", bounds = RectPx(982, 174, 1044, 213)),
        )
        val scroller = PrunedNode("list", scrollable = true, bounds = RectPx(0, 246, 1080, 2340))
        val shimmerNodes = searchHeader + scroller + List(60) { i ->
            val top = 276 + (i % 15) * 130
            PrunedNode("shimmer-$i", className = "android.widget.TextView", bounds = RectPx(36, top, 838, top + 60))
        }
        val shimmer = Mode1WindowCapture(
            Mode1Capture(
                ObservedSurface(
                    captureId = "shimmer",
                    monotonicNanos = 0L,
                    mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                    packageName = "com.sankuai.meituan",
                    viewportWidthPx = 1080,
                    viewportHeightPx = 2340,
                    isSecureFlagSuspected = false,
                    nodes = shimmerNodes,
                    surfaceFingerprint = "same-shimmer-fp",
                ),
                byteArrayOf(),
            ),
            7,
        )
        assertTrue(Mode1SurfaceStabilizer.shouldSettleMeituanNavigation(shimmer.capture.surface, shimmer))

        val loaded = shimmer.copy(
            capture = shimmer.capture.copy(
                surface = shimmer.capture.surface.copy(
                    captureId = "loaded",
                    surfaceFingerprint = "loaded-fp",
                    nodes = searchHeader + scroller + List(6) { i ->
                        PrunedNode("store-$i", text = "美式门店 $i", clickable = true, bounds = RectPx(36, 520 + i * 160, 980, 650 + i * 160))
                    },
                ),
            ),
        )
        val result = Mode1SurfaceStabilizer.await(
            referenceSurface = shimmer.capture.surface,
            windowId = 7,
            read = { if (now < 300L) shimmer else loaded },
            nowMillis = { now },
            checkRunning = {},
            sleep = { now += it },
        )
        assertEquals("loaded", result?.surface?.captureId)
        assertEquals(600L, now)
    }

    private fun await(change: Mode1SurfaceChange, read: () -> Mode1WindowCapture?): Mode1Capture? =
        Mode1SurfaceStabilizer.await(change.plannedSurface, change.plannedWindowId, read, { now }, {}, { now += it })

    private fun change(
        beforeCount: Int,
        refreshed: Mode1WindowCapture,
        action: ActionKind = ActionKind.BACK,
    ): Mode1SurfaceChange = Mode1SurfaceChange(17, action, frame(beforeCount, "planned").capture.surface, 7, refreshed)

    private fun searchFrame(count: Int, query: String = "咖啡", overlay: Boolean = false): Mode1WindowCapture {
        val sample = frame(count, "page-$now")
        val searchControls = listOf(
            PrunedNode("field-$now", text = query, contentDescription = "搜索框",
                bounds = RectPx(70, 250, 820, 340), editable = true),
            PrunedNode("submit-$now", text = "搜索", bounds = RectPx(890, 250, 1030, 340), clickable = true),
        )
        val coverage = if (overlay) {
            listOf(PrunedNode("cover", text = "确认提示", bounds = RectPx(10, 200, 980, 500), clickable = true))
        } else emptyList()
        return sample.copy(capture = sample.capture.copy(surface = sample.capture.surface.copy(
            nodes = searchControls + sample.capture.surface.nodes.drop(2),
            localRiskNodes = coverage,
        )))
    }

    private fun meituanSearchIconFrame(count: Int): Mode1WindowCapture {
        val sample = frame(count, "page-$now")
        val searchControls = listOf(
            PrunedNode("icon-$now", contentDescription = "搜索框", className = "android.widget.ImageView",
                bounds = RectPx(72, 382, 110, 418)),
            PrunedNode("submit-$now", text = "搜索", className = "android.widget.Button",
                bounds = RectPx(870, 351, 1044, 450), clickable = true),
        )
        return sample.copy(capture = sample.capture.copy(surface = sample.capture.surface.copy(
            nodes = searchControls.take(1) + sample.capture.surface.nodes.drop(2),
            localRiskNodes = searchControls.drop(1),
        )))
    }

    private fun frame(nodes: Int, fingerprint: String, captureId: String = fingerprint): Mode1WindowCapture {
        val surface = ObservedSurface(
            captureId = captureId,
            monotonicNanos = now * 1_000_000L,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            nodes = List(nodes) { index ->
                val top = if (nodes <= 8) index * 60 else 700 + index * 10
                PrunedNode("node-$index", text = "列表 $index", bounds = RectPx(10, top, 1000, top + 50))
            },
            surfaceFingerprint = fingerprint,
            isSecureFlagSuspected = false,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        )
        return Mode1WindowCapture(Mode1Capture(surface, byteArrayOf()), 7)
    }

    @Test
    fun `skips redundant Meituan navigation resample for same-activity SWIPE and TYPE_TEXT`() {
        val prev = frame(24, "fp-1").capture.surface.copy(activityHint = "WMSearchActivity")
        val next = frame(26, "fp-2").capture.surface.copy(activityHint = "WMSearchActivity")
        val sample = Mode1WindowCapture(Mode1Capture(next, byteArrayOf()), 7)
        assertTrue(Mode1SurfaceStabilizer.shouldSettleMeituanNavigation(prev, sample, ActionKind.TAP))
        assertFalse(Mode1SurfaceStabilizer.shouldSettleMeituanNavigation(prev, sample, ActionKind.SWIPE))
        assertFalse(Mode1SurfaceStabilizer.shouldSettleMeituanNavigation(prev, sample, ActionKind.TYPE_TEXT))
        // Different activity still settles.
        val otherActivity = sample.copy(capture = sample.capture.copy(surface = next.copy(activityHint = "WMRestaurantActivity")))
        assertTrue(Mode1SurfaceStabilizer.shouldSettleMeituanNavigation(prev, otherActivity, ActionKind.SWIPE))
        // Missing activity hint falls back to settling.
        val noHint = sample.copy(capture = sample.capture.copy(surface = next.copy(activityHint = null)))
        assertTrue(Mode1SurfaceStabilizer.shouldSettleMeituanNavigation(prev, noHint, ActionKind.SWIPE))
    }

    @Test
    fun `initialSample settles in a single confirmation read when already stable`() {
        now = 0L
        val prev = frame(20, "prev").capture.surface
        val stable = frame(24, "ready")
        var reads = 0
        val settled = Mode1SurfaceStabilizer.await(
            referenceSurface = prev,
            windowId = stable.windowId,
            read = {
                reads++
                stable
            },
            nowMillis = { now },
            checkRunning = {},
            sleep = { now += it },
            initialSample = stable,
        )
        assertSame(stable.capture, settled)
        assertEquals(1, reads)
        assertEquals(PostActionSurfaceWaiter.STABLE_MILLIS, now)
    }
}
