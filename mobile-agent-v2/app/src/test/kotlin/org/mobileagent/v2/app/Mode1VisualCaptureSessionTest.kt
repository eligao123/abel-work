package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.screen.ScreenshotOutcome
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class Mode1VisualCaptureSessionTest {

    @Test
    fun `prefetchAsync overlaps capture and awaitOrCapture returns prefetched image without duplicate capture`() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            var now = 1_000L
            val session = Mode1VisualCaptureSession(nowMs = { now })
            val calls = AtomicInteger(0)
            val started = CountDownLatch(1)
            session.prefetchAsync("fp-a", pool, maxLongEdgePx = 640) {
                calls.incrementAndGet()
                started.countDown()
                Thread.sleep(30L)
                ScreenshotOutcome.Captured(byteArrayOf(1, 2, 3, 4), 640, 1280)
            }
            started.await()
            val result = session.awaitOrCapture("fp-a", maxWaitMs = 1_000L, maxLongEdgePx = 640) {
                calls.incrementAndGet()
                ScreenshotOutcome.Captured(byteArrayOf(9, 9, 9), 640, 1280)
            }
            assertTrue(result.status == "captured" || result.status == "reused", "unexpected status=${result.status}")
            assertEquals(640, result.maxLongEdgePx)
            assertNotNull(result.image)
            assertEquals(1, calls.get())

            // Subsequent reuse within TTL does not recapture.
            now += 2_000L
            val reused = session.awaitOrCapture("fp-a", maxWaitMs = 1_000L, maxLongEdgePx = 640) {
                calls.incrementAndGet()
                ScreenshotOutcome.Captured(byteArrayOf(8, 8, 8), 640, 1280)
            }
            assertEquals("reused", reused.status)
            assertEquals(1, calls.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `escalated maxLongEdgePx re-captures when outside rate limit and SecureWindowBlocked clears cache`() {
        var now = 5_000L
        val session = Mode1VisualCaptureSession(nowMs = { now })
        val directExecutor = Executor { it.run() }
        session.prefetchAsync("fp-b", directExecutor, maxLongEdgePx = 640) {
            ScreenshotOutcome.Captured(byteArrayOf(1, 2), 640, 1280)
        }
        now += 1_200L
        val upgraded = session.awaitOrCapture("fp-b", maxWaitMs = 500L, maxLongEdgePx = 768) {
            ScreenshotOutcome.Captured(byteArrayOf(3, 4, 5), 768, 1536)
        }
        assertEquals("captured", upgraded.status)
        assertEquals(768, upgraded.maxLongEdgePx)
        assertEquals(3, upgraded.jpegBytes)

        // SecureWindowBlocked clears cache cleanly.
        now += 1_200L
        val blocked = session.captureOrReuse("fp-c", maxLongEdgePx = 768) {
            ScreenshotOutcome.SecureWindowBlocked("FLAG_SECURE")
        }
        assertEquals("blocked_flag_secure", blocked.status)
        assertNull(blocked.image)
        now += 1_200L
        val afterClear = session.captureOrReuse("fp-b", maxLongEdgePx = 640) {
            ScreenshotOutcome.Unavailable("test_miss", "测试未命中")
        }
        assertTrue(afterClear.status.startsWith("unavailable:"))
    }

    @Test
    fun `awaitOrCapture waits out remaining local debounce on back-to-back steps instead of dropping screenshot`() {
        var now = 10_000L
        val slept = mutableListOf<Long>()
        val session = Mode1VisualCaptureSession(
            nowMs = { now },
            minIntervalMs = 1_050L,
            sleepMs = { ms ->
                slept += ms
                now += ms
            },
        )
        val first = session.captureOrReuse("fp-step-1", maxLongEdgePx = 640) {
            ScreenshotOutcome.Captured(byteArrayOf(1, 2), 640, 1280)
        }
        assertEquals("captured", first.status)
        // Step 2 arrives 400ms later with a new fingerprint.
        now += 400L
        val second = session.awaitOrCapture("fp-step-2", maxWaitMs = 1_250L, maxLongEdgePx = 640) {
            ScreenshotOutcome.Captured(byteArrayOf(3, 4, 5), 640, 1280)
        }
        assertEquals("captured", second.status)
        assertEquals(listOf(650L), slept)
        assertEquals(3, second.jpegBytes)
    }
}
