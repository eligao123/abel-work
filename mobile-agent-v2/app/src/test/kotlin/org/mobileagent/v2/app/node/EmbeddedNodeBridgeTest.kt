package org.mobileagent.v2.app.node

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

@Timeout(10)
class EmbeddedNodeBridgeTest {
    @Test
    fun startsAndStopsIdempotentlyAndRestartsAfterStop() {
        val native = NativeFixture()
        val bridge = native.bridge
        val worldModelPath = "/private/files/mars_world_model_cas.jsonl"

        assertEquals(EmbeddedNodeStatus.STOPPED, bridge.status())
        assertEquals(9240, bridge.start("data", worldModelPath, 0, "token"))
        assertEquals(9240, bridge.start("data", worldModelPath, 9240, "token"))
        assertEquals(-1, bridge.start("data", "/other/ledger.jsonl", 0, "token"))
        assertEquals(-1, bridge.start("data", worldModelPath, 0, "other-token"))
        assertEquals(1, native.starts)
        assertEquals(listOf(worldModelPath), native.worldModelPaths)
        assertEquals(EmbeddedNodeStatus.RUNNING, bridge.status())
        assertTrue(bridge.stop())
        assertTrue(bridge.stop())
        assertEquals(1, native.stops)
        assertEquals(EmbeddedNodeStatus.STOPPED, bridge.status())
        assertEquals(9240, bridge.start("data", worldModelPath, 0, "other-token"))
        assertEquals(2, native.starts)
    }

    @Test
    fun missingLibraryDegradesWithoutInvokingJni() {
        var loads = 0
        val bridge = EmbeddedNodeLifecycle(
            load = {
                loads++
                throw UnsatisfiedLinkError("test library missing")
            },
            startNative = { _, _, _, _ -> error("unexpected JNI start") },
            stopNative = { error("unexpected JNI stop") },
            isRunningNative = { error("unexpected JNI query") },
        )

        assertEquals(-1, bridge.start("data", "/ledger.jsonl", 0, "token"))
        assertFalse(bridge.stop())
        assertFalse(bridge.isRunning())
        assertEquals(EmbeddedNodeStatus.UNAVAILABLE, bridge.status())
        assertEquals(1, loads)
    }

    @Test
    fun nativeExceptionsReturnFailureAndAllowRetry() {
        val native = NativeFixture()
        val bridge = native.bridge

        native.queryFailure = SecurityException("JNI query rejected")
        assertEquals(EmbeddedNodeStatus.UNAVAILABLE, bridge.status())
        assertEquals(-1, bridge.start("data", "/ledger.jsonl", 0, "token"))
        native.queryFailure = null

        native.startFailure = UnsatisfiedLinkError("JNI symbol unavailable")
        assertEquals(-1, bridge.start("data", "/ledger.jsonl", 0, "token"))
        assertEquals(EmbeddedNodeStatus.STOPPED, bridge.status())
        native.startFailure = null
        assertEquals(9240, bridge.start("data", "/ledger.jsonl", 0, "token"))

        native.stopFailure = IllegalStateException("JNI stop failed")
        assertFalse(bridge.stop())
        assertEquals(EmbeddedNodeStatus.RUNNING, bridge.status())
        native.stopFailure = null
        assertTrue(bridge.stop())
        assertEquals(EmbeddedNodeStatus.STOPPED, bridge.status())
    }

    @Test
    fun concurrentStartsAndStopsShareOneListener() {
        val native = NativeFixture()
        val workers = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val stop = CountDownLatch(1)
        try {
            val ports = List(8) {
                workers.submit<Int> {
                    start.await()
                    native.bridge.start("data", "/ledger.jsonl", 0, "token")
                }
            }
            start.countDown()
            assertEquals(List(8) { 9240 }, ports.map { it.get() })
            assertEquals(1, native.starts)

            val stopped = List(8) {
                workers.submit<Boolean> {
                    stop.await()
                    native.bridge.stop()
                }
            }
            stop.countDown()
            assertTrue(stopped.all { it.get() })
            assertEquals(1, native.stops)
        } finally {
            workers.shutdownNow()
        }
    }

    private class NativeFixture {
        var running = false
        var starts = 0
        var stops = 0
        val worldModelPaths = mutableListOf<String>()
        var queryFailure: Exception? = null
        var startFailure: LinkageError? = null
        var stopFailure: Exception? = null

        val bridge = EmbeddedNodeLifecycle(
            load = {},
            startNative = { _, worldModelPath, _, _ ->
                startFailure?.let { throw it }
                starts++
                worldModelPaths += worldModelPath
                running = true
                9240
            },
            stopNative = {
                stopFailure?.let { throw it }
                stops++
                running = false
            },
            isRunningNative = {
                queryFailure?.let { throw it }
                running
            },
        )
    }
}
