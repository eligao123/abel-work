package org.mobileagent.v2.app.runtime

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RuntimeLifecycleCoordinatorTest {
    @Test
    fun awaitRecoveredTimesOutAndRestoresInterruptFlagSafely() {
        val owner = RuntimeExecutorOwner()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val coordinator = RuntimeLifecycleCoordinator(
            executorOwner = owner,
            recoveryWork = {
                started.countDown()
                try {
                    release.await(5, TimeUnit.SECONDS)
                } finally {
                    finished.countDown()
                }
            },
        )
        try {
            coordinator.ensureInitializedAsync()
            assertTrue(started.await(2, TimeUnit.SECONDS))

            val timeoutStart = System.nanoTime()
            coordinator.awaitRecovered(60L)
            val timeoutElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - timeoutStart)
            assertTrue(timeoutElapsedMs in 40L..1_000L, "bounded wait returned at $timeoutElapsedMs ms")

            Thread.currentThread().interrupt()
            try {
                val interruptStart = System.nanoTime()
                coordinator.awaitRecovered(10_000L)
                val interruptElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - interruptStart)
                assertTrue(interruptElapsedMs < 500L, "interrupt must abort wait promptly, took $interruptElapsedMs ms")
                assertTrue(Thread.currentThread().isInterrupted, "interrupt flag must be restored")
            } finally {
                Thread.interrupted()
            }
        } finally {
            release.countDown()
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            owner.shutdownAllExecutorsIfCreated()
        }
    }

    @Test
    fun ensureInitializedAsyncReleasesLatchWhenExecutorRejectsSubmission() {
        val owner = RuntimeExecutorOwner()
        owner.executors.uiDbExecutor
        owner.shutdownAllExecutorsIfCreated()
        val ran = AtomicBoolean(false)
        val coordinator = RuntimeLifecycleCoordinator(
            executorOwner = owner,
            recoveryWork = { ran.set(true) },
        )

        val startedAt = System.nanoTime()
        coordinator.ensureInitializedAsync()
        coordinator.awaitRecovered(2_000L)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

        assertFalse(ran.get())
        assertTrue(elapsedMs < 500L, "rejected submission must return promptly, took $elapsedMs ms")
    }

    @Test
    fun concurrentRecoveryRunsExactlyOnce() {
        val owner = RuntimeExecutorOwner()
        val recoveryCount = AtomicInteger()
        val afterCount = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val afterDone = CountDownLatch(1)
        val coordinator = RuntimeLifecycleCoordinator(
            executorOwner = owner,
            recoveryWork = {
                recoveryCount.incrementAndGet()
                started.countDown()
                release.await(2, TimeUnit.SECONDS)
            },
            afterRecoveryWork = {
                afterCount.incrementAndGet()
                afterDone.countDown()
            },
        )
        try {
            val callers = List(4) { Thread { coordinator.ensureInitializedAsync() } }
            callers.forEach(Thread::start)
            callers.forEach { it.join(2_000L) }
            assertTrue(started.await(2, TimeUnit.SECONDS))

            release.countDown()
            val awaitStart = System.nanoTime()
            coordinator.awaitRecovered(2_000L)
            val awaitElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - awaitStart)
            assertTrue(awaitElapsedMs < 1_000L, "recovery await should complete promptly, took $awaitElapsedMs ms")
            assertTrue(afterDone.await(2, TimeUnit.SECONDS))
            assertEquals(1, recoveryCount.get())
            assertEquals(1, afterCount.get())
        } finally {
            release.countDown()
            owner.shutdownAllExecutorsIfCreated()
        }
    }

    @Test
    fun channelDelegatesUseExpectedNamedExecutors() {
        val owner = RuntimeExecutorOwner()
        try {
            val coordinator = RuntimeLifecycleCoordinator(executorOwner = owner)
            assertEquals("v2-ui-db-io", threadNameFrom { coordinator.runIo(it) })
            assertEquals("v2-quant-io", threadNameFrom { coordinator.runQuantIo(it) })
            assertEquals("v2-chat-history", threadNameFrom { coordinator.runChatIo(it) })
            assertEquals("v2-voice-session", threadNameFrom { coordinator.runVoiceIo(it) })
            assertEquals("v2-model-settings", threadNameFrom { coordinator.runModelIo(it) })
            assertEquals(
                "v2-voice-session",
                threadNameFrom { coordinator.runAfterVoiceToolReceipt(Runnable { it() }) },
            )

            val elderOwner = RuntimeExecutorOwner()
            try {
                val elderCoordinator = RuntimeLifecycleCoordinator(elderOwner, elderCare = { true })
                assertEquals(
                    "v2-voice-tool",
                    threadNameFrom { elderCoordinator.runAfterVoiceToolReceipt(Runnable { it() }) },
                )
            } finally {
                elderOwner.shutdownAllExecutorsIfCreated()
            }
        } finally {
            owner.shutdownAllExecutorsIfCreated()
        }
    }

    @Test
    fun appExitRunsHooksInOrderOnceAndShutsDownCreatedExecutors() {
        val owner = RuntimeExecutorOwner()
        owner.priceCompareExecutor
        val events = mutableListOf<String>()
        val coordinator = RuntimeLifecycleCoordinator(
            executorOwner = owner,
            exitHooks = RuntimeLifecycleCoordinator.ExitHooks(
                cancelForegroundTasks = { events += "cancel" },
                shutdownWorkstation = { events += "workstation" },
                stopVoiceAndMeeting = { events += "voice" },
                stopBackgroundSubsystems = { events += "background" },
                clearEphemeralSessionState = { events += "clear" },
                disableAccessibilitySelf = { events += "disable" },
                scheduleOnMain = { _, action ->
                    events += "schedule"
                    action()
                },
            ),
        )

        coordinator.shutdownAllForAppExit(
            context = null,
            disableAccessibility = true,
            finishTask = { events += "finish" },
            terminateProcess = { events += "terminate" },
        )

        val expected = listOf("cancel", "workstation", "voice", "background", "clear", "disable", "finish", "schedule", "terminate")
        assertEquals(expected, events)
        assertTrue(owner.priceCompareExecutor.isShutdown)

        coordinator.shutdownAllForAppExit(
            context = null,
            disableAccessibility = true,
            finishTask = { events += "finish-again" },
            terminateProcess = { events += "terminate-again" },
        )
        assertEquals(expected, events, "app exit cleanup must be idempotent")
        owner.shutdownAllExecutorsIfCreated()
    }

    private fun threadNameFrom(block: (() -> Unit) -> Unit): String {
        val future = CompletableFuture<String>()
        block { future.complete(Thread.currentThread().name) }
        return future.get(2, TimeUnit.SECONDS)
    }
}