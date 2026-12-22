package org.mobileagent.v2.app.voice

import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VoiceToolConfirmationGateTest {
    @Test
    fun cancelledConfirmationCompletesFalseWithoutThrowing() {
        val gate = VoiceToolConfirmationGate(timeoutMillis = 500)
        val future = CompletableFuture<Boolean>()
        future.cancel(true)
        assertFalse(gate.awaitConfirmation(future))
        assertFalse(gate.completePendingAsFalse())
        assertTrue(runCatching { future.join() }.exceptionOrNull() is CancellationException)
    }

    @Test
    fun emergencyStopCompletesPendingAsFalseAndIsIdempotent() {
        val gate = VoiceToolConfirmationGate(timeoutMillis = 500)
        val future = gate.install(CompletableFuture())
        assertTrue(gate.completePendingAsFalse())
        assertTrue(future.isDone)
        assertFalse(future.get(1, TimeUnit.SECONDS))
        assertFalse(gate.completePendingAsFalse())
        assertFalse(future.complete(true))
    }

    @Test
    fun timeoutReturnsFalseAndCompletesFutureAsFalse() {
        val gate = VoiceToolConfirmationGate(timeoutMillis = 30)
        val future = CompletableFuture<Boolean>()
        assertFalse(gate.awaitConfirmation(future))
        assertTrue(future.isDone)
        assertFalse(future.getNow(true))
        assertFalse(future.complete(true))
    }

    @Test
    fun unconfirmedGateDoesNotDispatchEvenWhenCancelledByEmergencyStop() {
        val gate = VoiceToolConfirmationGate(timeoutMillis = 5_000)
        val future = CompletableFuture<Boolean>()
        val dispatched = AtomicBoolean(false)
        val outcome = AtomicReference<Boolean?>(null)
        val started = CountDownLatch(1)
        gate.install(future)
        val worker = Thread {
            started.countDown()
            val accepted = gate.awaitConfirmation(future)
            outcome.set(accepted)
            if (accepted) dispatched.set(true)
        }
        worker.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        Thread.sleep(30)
        assertFalse(dispatched.get())
        assertTrue(gate.completePendingAsFalse())
        worker.join(1_500)
        assertFalse(worker.isAlive)
        assertEquals(false, outcome.get())
        assertFalse(dispatched.get())
    }

    @Test
    fun confirmedGateReturnsTrueAndDispatchesExactlyOnce() {
        val gate = VoiceToolConfirmationGate(timeoutMillis = 5_000)
        val future = CompletableFuture<Boolean>()
        val dispatched = AtomicInteger(0)
        val outcome = AtomicReference<Boolean?>(null)
        gate.install(future)
        val worker = Thread {
            val accepted = gate.awaitConfirmation(future)
            outcome.set(accepted)
            if (accepted) dispatched.incrementAndGet()
        }
        worker.start()
        Thread.sleep(30)
        assertEquals(0, dispatched.get())
        assertTrue(future.complete(true))
        worker.join(1_500)
        assertFalse(worker.isAlive)
        assertEquals(true, outcome.get())
        assertEquals(1, dispatched.get())
        assertFalse(future.complete(true))
    }
}