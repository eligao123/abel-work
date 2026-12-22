package org.mobileagent.v2.app.skill

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.terminal.BootstrapExtractSummary
import org.mobileagent.v2.app.terminal.TerminalEngineGateway
import org.mobileagent.v2.app.terminal.TerminalExitStatus
import org.mobileagent.v2.app.terminal.TerminalScreenSnapshot
import org.mobileagent.v2.app.terminal.TerminalSessionConfig
import org.mobileagent.v2.app.terminal.TerminalSessionHandle
import org.mobileagent.v2.app.terminal.WorkstationPolicyGate
import org.mobileagent.v2.app.terminal.WorkstationSnapshotManager
import org.mobileagent.v2.spi.skill.CapabilityCall
import org.mobileagent.v2.spi.skill.SkillDomain
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class WorkstationCapabilityDriverInterruptTest {
    private class BlockingSession(private val onWait: () -> Unit = {}) : TerminalSessionHandle {
        override val sessionId: String = "fake-session"
        val killCalls = AtomicInteger()
        val closeCalls = AtomicInteger()

        override fun writeInput(data: ByteArray): Long = 0L
        override fun resize(cols: Int, rows: Int) = Unit
        override fun tryWait(): TerminalExitStatus? {
            onWait()
            return null
        }
        override fun plainTextSnapshot(maxLines: Int): String = ""
        override fun screenSnapshot(): TerminalScreenSnapshot = TerminalScreenSnapshot(0, 120, 40, emptyList())
        override fun killProcessGroup(): TerminalExitStatus {
            killCalls.incrementAndGet()
            return TerminalExitStatus(143, null, false)
        }
        override fun close() {
            closeCalls.incrementAndGet()
        }
    }

    private class StubGateway(private val session: TerminalSessionHandle) : TerminalEngineGateway {
        var spawnCalls = 0
        override fun spawnSession(config: TerminalSessionConfig): TerminalSessionHandle {
            spawnCalls++
            return session
        }
        override fun extractBootstrapZip(zipPath: String, targetUsrDir: String): BootstrapExtractSummary =
            BootstrapExtractSummary(0, 0, 0, 0)
        override fun activeSessionCount(): Int = 0
        override fun killAllActiveSessions(): Int = 0
        override fun close() = Unit
    }

    private fun driver(
        workspace: Path,
        session: TerminalSessionHandle,
        bus: EmergencyStopBus = EmergencyStopBus(),
    ): WorkstationCapabilityDriver {
        val workspaceRoot = workspace.resolve("ws").toFile().apply { mkdirs() }
        val snapshots = workspace.resolve("snapshots").toFile().apply { mkdirs() }
        return WorkstationCapabilityDriver(
            policyGate = WorkstationPolicyGate(workspaceRoot),
            snapshotManager = WorkstationSnapshotManager(snapshots),
            gatewayProvider = { StubGateway(session) },
            emergencyStopBus = bus,
            commandTimeoutMillis = 20_000L,
        )
    }

    @Test
    fun interruptDuringCommandPollRestoresFlagKillsSessionAndReturnsHalted(@TempDir dir: Path) {
        val entered = CountDownLatch(1)
        val session = BlockingSession { entered.countDown() }
        val capabilityDriver = driver(dir, session)
        val result = AtomicReference<org.mobileagent.v2.spi.skill.CapabilityExecutionResult?>(null)
        val flagAfter = AtomicBoolean(false)
        val elapsed = AtomicLong()
        val worker = Thread {
            val started = System.nanoTime()
            result.set(
                capabilityDriver.execute(
                    CapabilityCall(
                        callId = "interrupt-1",
                        domain = SkillDomain.WORKSTATION,
                        capability = WorkstationCapabilityDriver.CAP_RUN_COMMAND,
                        arguments = mapOf("command" to "pwd"),
                    ),
                ),
            )
            elapsed.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            flagAfter.set(Thread.currentThread().isInterrupted)
        }
        worker.start()
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        worker.interrupt()
        worker.join(1_500L)
        assertFalse(worker.isAlive)
        assertEquals("HALTED_USER_KILL", result.get()?.errorCode)
        assertFalse(result.get()?.success ?: true)
        assertTrue(flagAfter.get(), "interrupt flag must stay restored")
        assertTrue(session.killCalls.get() >= 1, "session process group must be killed")
        assertTrue(session.closeCalls.get() >= 1, "session must be closed")
        assertTrue(elapsed.get() < 1_500L)
    }

    @Test
    fun emergencyStopDuringCommandPollReturnsHaltedWithoutWaitingForTimeout(@TempDir dir: Path) {
        val bus = EmergencyStopBus()
        val session = BlockingSession()
        val capabilityDriver = driver(dir, session, bus)
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            scheduler.schedule(
                { bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON) },
                30L,
                TimeUnit.MILLISECONDS,
            )
            val started = System.nanoTime()
            val result = capabilityDriver.execute(
                CapabilityCall(
                    callId = "estop-1",
                    domain = SkillDomain.WORKSTATION,
                    capability = WorkstationCapabilityDriver.CAP_RUN_COMMAND,
                    arguments = mapOf("command" to "pwd"),
                ),
            )
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertEquals("HALTED_USER_KILL", result.errorCode)
            assertTrue(session.killCalls.get() >= 1)
            assertTrue(elapsedMs < 1_000L, "emergency stop waited too long: $elapsedMs ms")
        } finally {
            scheduler.shutdownNow()
        }
    }
}