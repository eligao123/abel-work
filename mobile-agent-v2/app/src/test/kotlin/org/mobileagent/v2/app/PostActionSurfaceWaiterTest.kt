package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx

class PostActionSurfaceWaiterTest {
    private val realNodes = listOf(
        PrunedNode("root", bounds = RectPx(0, 0, 1080, 2400)),
        PrunedNode("item", text = "Display", bounds = RectPx(0, 100, 1080, 220), clickable = true),
    )
    private val skeletonNodes = listOf(
        PrunedNode("root", bounds = RectPx(0, 0, 1080, 2400)),
    )
    private val before = ObservedSurface(
        captureId = "before",
        monotonicNanos = 0L,
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = "com.android.settings",
        viewportWidthPx = 1080,
        viewportHeightPx = 2400,
        isSecureFlagSuspected = false,
        nodes = realNodes,
        surfaceFingerprint = "before",
    )
    private val samples = mutableListOf<Long>()
    private var now = 0L
    private var stopped = false

    @Test
    fun `three scrolling fingerprints require a stable interval after the last change`() {
        assertTrue(await {
            val fingerprint = when (now) {
                100L -> "scroll-1"
                200L -> "scroll-2"
                else -> "scroll-3"
            }
            before.copy(surfaceFingerprint = fingerprint)
        })
        assertEquals(listOf(100L, 200L, 300L, 400L, 500L, 600L), samples)
    }

    @Test
    fun `early wakeups keep the first sample time after a package change`() {
        val actualSleeps = ArrayDeque(listOf(100L, 100L, 49L, 1L, 100L))
        assertTrue(await(sleep = { requested ->
            assertEquals(100L, requested)
            now += actualSleeps.removeFirst()
        }) { before.copy(packageName = "org.example.opened") })
        assertEquals(listOf(100L, 200L, 249L, 250L, 350L), samples)
        assertTrue(actualSleeps.isEmpty())
    }

    @Test
    fun `a missing frame breaks the consecutive sample interval`() {
        val settled = before.copy(surfaceFingerprint = "settled")
        assertTrue(await { if (now == 300L) null else settled })
        assertEquals((100L..700L step 100L).toList(), samples)
    }

    @Test
    fun `a late change that keeps refreshing uses the total timeout from the start`() {
        assertFalse(await {
            if (now < 1_000L) before else before.copy(surfaceFingerprint = "scroll-$now")
        })
        assertEquals(2_200L, now)
        assertEquals((100L..2_200L step 100L).toList(), samples)
    }

    @Test
    fun `without a change only the first timeout applies`() {
        assertFalse(await { before })
        assertEquals(1_000L, now)
        assertEquals((100L..1_000L step 100L).toList(), samples)
    }

    @Test
    fun `a stop during a stability read exits before the next sleep`() {
        assertThrows(InterruptedException::class.java) {
            await {
                if (now == 200L) stopped = true
                before.copy(surfaceFingerprint = "scrolling")
            }
        }
        assertEquals(200L, now)
        assertEquals(listOf(100L, 200L), samples)
    }

    @Test
    fun `two consecutive single-node skeleton frames are never treated as stable before real nodes settle`() {
        val skeleton = before.copy(nodes = skeletonNodes, surfaceFingerprint = "skeleton")
        val populated = before.copy(
            nodes = List(24) { index ->
                PrunedNode("n$index", text = "Row $index", bounds = RectPx(0, index * 80, 1080, (index + 1) * 80))
            },
            surfaceFingerprint = "populated",
        )
        assertTrue(await {
            if (now <= 200L) skeleton else populated
        })
        // 100, 200 are skeleton (skipped); 300 starts stability for populated; 600 reaches >= 250ms.
        assertEquals(listOf(100L, 200L, 300L, 400L, 500L, 600L), samples)
    }

    @Test
    fun `persistent single-node skeleton frames fall back cleanly at the total timeout`() {
        val skeleton = before.copy(nodes = skeletonNodes, surfaceFingerprint = "skeleton")
        assertFalse(await { skeleton })
        assertEquals(2_200L, now)
        assertEquals((100L..2_200L step 100L).toList(), samples)
    }

    @Test
    fun `six chrome nodes cannot settle before 109 result nodes replace them`() {
        val initial = populated(41, "initial")
        val skeleton = before.copy(
            surfaceFingerprint = "chrome",
            nodes = skeletonNodes + List(5) { i ->
                PrunedNode("c$i", text = if (i == 0) "返回" else "搜索", clickable = true,
                    bounds = RectPx(0, i * 65, 1000, i * 65 + 60))
            },
        )
        val results = populated(109, "results")
        assertTrue(await(initial = initial) { if (now <= 700L) skeleton else results })
        assertEquals(1_100L, now)
    }

    @Test
    fun `sparse but functional page keeps the ordinary stability interval`() {
        val sparse = before.copy(
            surfaceFingerprint = "functional",
            nodes = realNodes + PrunedNode("field", bounds = RectPx(40, 150, 980, 220), editable = true),
        )
        assertTrue(await(initial = populated(41, "initial")) { sparse })
        assertEquals(400L, now)
    }

    @Test
    fun `67-node GlobalSearchActivity shimmer skeleton waits for real labeled results`() {
        val searchHeader = listOf(
            PrunedNode("back", contentDescription = "返回", clickable = true, bounds = RectPx(0, 128, 111, 220)),
            PrunedNode("input", text = "美式咖啡", editable = true, bounds = RectPx(153, 132, 844, 216)),
            PrunedNode("search", text = "搜索", clickable = true, bounds = RectPx(844, 126, 940, 222)),
            PrunedNode("icon1", bounds = RectPx(982, 135, 1044, 213), clickable = true),
            PrunedNode("icon2", bounds = RectPx(982, 135, 1044, 174)),
            PrunedNode("icon3", bounds = RectPx(982, 174, 1044, 213)),
        )
        val scroller = PrunedNode("list", scrollable = true, bounds = RectPx(0, 246, 1080, 2340))
        val shimmerBlocks = List(60) { i ->
            val top = 276 + (i % 15) * 130
            PrunedNode("shimmer-$i", className = "android.widget.TextView", bounds = RectPx(36, top, 838, top + 60))
        }
        val shimmerSurface = before.copy(
            packageName = "com.sankuai.meituan",
            viewportHeightPx = 2340,
            surfaceFingerprint = "shimmer-67",
            nodes = searchHeader + scroller + shimmerBlocks,
        )
        assertTrue(PostActionSurfaceWaiter.isBodyPlaceholderSkeleton(shimmerSurface))
        assertTrue(PostActionSurfaceWaiter.isSkeleton(before, shimmerSurface))

        val loadedResults = shimmerSurface.copy(
            surfaceFingerprint = "results-loaded",
            nodes = searchHeader + scroller + List(6) { i ->
                PrunedNode("store-$i", text = "瑞幸咖啡（店$i）", clickable = true, bounds = RectPx(36, 520 + i * 160, 980, 650 + i * 160))
            },
        )
        assertFalse(PostActionSurfaceWaiter.isBodyPlaceholderSkeleton(loadedResults))
        assertTrue(await(initial = populated(36, "typed-query")) { if (now <= 500L) shimmerSurface else loadedResults })
        assertEquals(900L, now)

        val emptyResultsPage = shimmerSurface.copy(
            surfaceFingerprint = "empty-results",
            nodes = searchHeader + scroller + List(6) { i ->
                PrunedNode(
                    "empty-$i",
                    text = if (i == 0) "暂无相关商家" else null,
                    bounds = RectPx(36, 600 + i * 90, 800, 660 + i * 90),
                )
            },
        )
        assertFalse(PostActionSurfaceWaiter.isBodyPlaceholderSkeleton(emptyResultsPage))
    }

    private fun populated(size: Int, fingerprint: String) = before.copy(
        surfaceFingerprint = fingerprint,
        nodes = List(size) { i ->
            PrunedNode("n$i", text = "Item $i", bounds = RectPx(32, 560 + i * 10, 890, 570 + i * 10))
        },
    )

    private fun await(
        sleep: (Long) -> Unit = { now += it },
        initial: ObservedSurface = before,
        capture: () -> ObservedSurface?,
    ): Boolean = PostActionSurfaceWaiter.await(
        before = initial,
        read = {
            samples += now
            capture()
        },
        nowMillis = { now },
        checkRunning = { if (stopped) throw InterruptedException() },
        sleep = sleep,
    )
}
