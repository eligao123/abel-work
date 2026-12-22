package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.TerminalEmergencyStopBinder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class EmergencyStopTerminalHookTest {

    @Test
    fun emergencyStopTriggersTerminalKillAllOnBackgroundThreadAndRecordsAudit() {
        val bus = EmergencyStopBus { 1_000L }
        val workerName = AtomicReference<String?>()
        val killCalls = AtomicInteger(0)
        val audited = CountDownLatch(1)
        val auditedCount = AtomicInteger(0)
        val auditedSource = AtomicReference<EmergencyStopSource?>()

        val fakeGateway = object : TerminalEngineGateway {
            override fun spawnSession(config: TerminalSessionConfig): TerminalSessionHandle =
                throw UnsupportedOperationException()

            override fun extractBootstrapZip(zipPath: String, targetUsrDir: String): BootstrapExtractSummary =
                throw UnsupportedOperationException()

            override fun activeSessionCount(): Int = 2
            override fun killAllActiveSessions(): Int {
                workerName.set(Thread.currentThread().name)
                killCalls.incrementAndGet()
                return 2
            }

            override fun close() = Unit
        }

        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-terminal-estop") }
        try {
            TerminalEmergencyStopBinder.bind(
                bus = bus,
                gatewayProvider = { fakeGateway },
                executor = executor,
                onSessionsTerminated = { source, count ->
                    auditedSource.set(source)
                    auditedCount.set(count)
                    audited.countDown()
                },
            )

            bus.triggerKill(EmergencyStopSource.VOLUME_DOWN_DOUBLE_TAP)
            assertTrue(bus.isKilled())
            assertTrue(audited.await(2, TimeUnit.SECONDS))
            assertEquals(1, killCalls.get())
            assertEquals("test-terminal-estop", workerName.get())
            assertEquals(EmergencyStopSource.VOLUME_DOWN_DOUBLE_TAP, auditedSource.get())
            assertEquals(2, auditedCount.get())

            // Bus reset must NOT invoke kill hooks again.
            bus.reset()
            assertFalse(bus.isKilled())
            executor.submit {}.get(2, TimeUnit.SECONDS)
            assertEquals(1, killCalls.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun throwingTerminalHookDoesNotBlockEmergencyStopStateOrOtherHooks() {
        val bus = EmergencyStopBus { 2_000L }
        val otherHookCalled = AtomicBoolean(false)
        val listenerCalled = AtomicBoolean(false)
        val capturedError = AtomicReference<String?>()
        val errorLatch = CountDownLatch(1)

        val failingGateway = object : TerminalEngineGateway {
            override fun spawnSession(config: TerminalSessionConfig): TerminalSessionHandle =
                throw UnsupportedOperationException()

            override fun extractBootstrapZip(zipPath: String, targetUsrDir: String): BootstrapExtractSummary =
                throw UnsupportedOperationException()

            override fun activeSessionCount(): Int = 1
            override fun killAllActiveSessions(): Int {
                throw IllegalStateException("secret_token_should_not_leak")
            }

            override fun close() = Unit
        }

        // Synchronous inline executor guarantees immediate exception path verification.
        TerminalEmergencyStopBinder.bind(
            bus = bus,
            gatewayProvider = { failingGateway },
            executor = { runnable -> runnable.run() },
            onError = { _, sanitized ->
                capturedError.set(sanitized)
                errorLatch.countDown()
            },
        )
        bus.addKillHook { otherHookCalled.set(true) }
        bus.addListener { listenerCalled.set(true) }

        val snapshot = bus.triggerKill(EmergencyStopSource.FLOATING_PILL)
        assertTrue(snapshot.killed)
        assertTrue(bus.isKilled())
        assertTrue(otherHookCalled.get())
        assertTrue(listenerCalled.get())
        assertTrue(errorLatch.await(1, TimeUnit.SECONDS))
        val errorMsg = capturedError.get().orEmpty()
        assertTrue(errorMsg.contains("IllegalStateException"))
        assertFalse(errorMsg.contains("secret_token_should_not_leak"))
    }

    @Test
    fun uninitializedAndIdleTerminalGatewayEmergencyStopIsIdempotentWithoutLoadingNativeSo() {
        val bus = EmergencyStopBus { 3_000L }
        val executorCalls = AtomicInteger(0)
        val auditCalls = AtomicInteger(0)

        // Case 1: Terminal gateway has never been initialized (provider returns null).
        val uninitHook = TerminalEmergencyStopBinder.bind(
            bus = bus,
            gatewayProvider = { null },
            executor = { runnable ->
                executorCalls.incrementAndGet()
                runnable.run()
            },
            onSessionsTerminated = { _, _ -> auditCalls.incrementAndGet() },
        )

        bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        assertTrue(bus.isKilled())
        assertEquals(0, executorCalls.get())
        assertEquals(0, auditCalls.get())
        bus.removeKillHook(uninitHook)
        bus.reset()

        // Case 2: Real NativeTerminalEngineGateway exists but has zero active sessions -> zero .so load.
        val realIdleGateway = NativeTerminalEngineGateway()
        TerminalEmergencyStopBinder.bind(
            bus = bus,
            gatewayProvider = { realIdleGateway },
            executor = { runnable ->
                executorCalls.incrementAndGet()
                runnable.run()
            },
            onSessionsTerminated = { _, _ -> auditCalls.incrementAndGet() },
        )

        bus.triggerKill(EmergencyStopSource.NOTIFICATION_ACTION)
        assertTrue(bus.isKilled())
        assertEquals(1, executorCalls.get())
        assertEquals(0, auditCalls.get())
        assertEquals(0, realIdleGateway.activeSessionCount())
    }
}
