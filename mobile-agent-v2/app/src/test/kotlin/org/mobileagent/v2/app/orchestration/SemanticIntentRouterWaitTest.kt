package org.mobileagent.v2.app.orchestration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.ProtocolAttempts
import org.mobileagent.v2.app.SemanticCloudBackend
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ObservedSurface
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class SemanticIntentRouterWaitTest {
    private val settings = EncryptedConfigStore.CloudSettings(
        baseUrl = "https://provider.test/v1",
        model = "fixture",
        apiKey = "fixture",
    )
    private val clock = object : Clock {
        override fun monotonicNanos(): Long = 1_000_000L
    }

    private fun transientFailureBackend(onInvoke: () -> Unit = {}): SemanticCloudBackend =
        object : SemanticCloudBackend {
            override fun invokeSemantic(
                surface: ObservedSurface,
                prompt: String,
                deadlineNanos: Long,
                attempts: ProtocolAttempts,
                correctionField: String?,
                diagnosticSessionId: UUID?,
            ): BrainResponse {
                onInvoke()
                throw IOException("transient stream drop")
            }
        }

    @Test
    fun cancellationDuringLongTransientRetryWaitReturnsCancelledEarly() {
        val router = CloudSemanticIntentRouter(
            taskId = "semantic-wait-cancel",
            clock = clock,
            settingsProvider = { settings },
            contextProvider = { SemanticRouteContext() },
            backendFactory = { _, _, _ -> transientFailureBackend() },
            transientRetryDelayMs = 5_000L,
        )
        var currentChecks = 0
        val started = System.nanoTime()
        val outcome = router.route("解释一下") {
            currentChecks++
            currentChecks < 5
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        val refused = outcome as SemanticRoutingOutcome.Refused
        assertEquals("SEMANTIC_ROUTER_CANCELLED", refused.reasonCode)
        assertTrue(currentChecks >= 5)
        assertTrue(elapsedMs < 1_500L, "expected early cancellation, took $elapsedMs ms")
    }

    @Test
    fun interruptDuringLongTransientRetryWaitReturnsCancelledAndRestoresFlag() {
        val enteredDelay = CountDownLatch(1)
        val router = CloudSemanticIntentRouter(
            taskId = "semantic-wait-interrupt",
            clock = clock,
            settingsProvider = { settings },
            contextProvider = { SemanticRouteContext() },
            backendFactory = { _, _, _ -> transientFailureBackend() },
            transientRetryDelayMs = 5_000L,
        )
        var currentChecks = 0
        val outcome = AtomicReference<SemanticRoutingOutcome?>(null)
        val flagAfter = AtomicBoolean(false)
        val elapsed = AtomicLong()
        val worker = Thread {
            val started = System.nanoTime()
            outcome.set(
                router.route("解释一下") {
                    currentChecks++
                    if (currentChecks == 4) enteredDelay.countDown()
                    true
                },
            )
            elapsed.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            flagAfter.set(Thread.currentThread().isInterrupted)
        }
        worker.start()
        assertTrue(enteredDelay.await(2, TimeUnit.SECONDS))
        worker.interrupt()
        worker.join(1_500L)
        assertFalse(worker.isAlive, "interrupt must wake retry wait promptly")
        val refused = outcome.get() as? SemanticRoutingOutcome.Refused
        assertEquals("SEMANTIC_ROUTER_CANCELLED", refused?.reasonCode)
        assertTrue(flagAfter.get(), "interrupt flag must stay restored")
        assertTrue(elapsed.get() < 1_500L)
    }
}