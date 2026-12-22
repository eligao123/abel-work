package org.mobileagent.v2.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.InputActuator
import org.mobileagent.v2.spi.Mode2Accessory
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PreFlightCheck
import org.mobileagent.v2.spi.PreFlightResult
import org.mobileagent.v2.spi.ScreenObserver
import org.mobileagent.v2.spi.TerminalHaltReason
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AntiDowngradeAndSqliteRegressionTest {
    @Test
    fun `mode 2 factory rejects accessibility dependencies`() {
        val observer = object : ScreenObserver { override fun observe() = surface(ExecutionMode.MODE_1_ACCESSIBILITY) }
        val actuator = object : InputActuator { override fun execute(proposal: ActionProposal) = ActionExecutionResult(true) }
        assertThrows(IllegalArgumentException::class.java) {
            AntiDowngradeSessionController.forMode(
                ExecutionMode.MODE_2_STEALTH_HID,
                observer = observer,
                preFlightCheck = acceptedCheck(),
                accessory = accessory(),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            AntiDowngradeSessionController.forMode(
                ExecutionMode.MODE_2_STEALTH_HID,
                actuator = actuator,
                preFlightCheck = acceptedCheck(),
                accessory = accessory(),
            )
        }
    }

    @Test
    fun `sessions reject surfaces from the other execution mode`() {
        val mode1 = AntiDowngradeSessionController.mode1(
            observer = object : ScreenObserver { override fun observe() = surface(ExecutionMode.MODE_1_ACCESSIBILITY) },
            actuator = object : InputActuator { override fun execute(proposal: ActionProposal) = ActionExecutionResult(true) },
        )
        assertEquals(SessionState.PREFLIGHT_REJECTED, mode1.step(surface(ExecutionMode.MODE_2_STEALTH_HID), proposal()).state)

        val mode2 = AntiDowngradeSessionController.mode2(acceptedCheck(), accessory())
        assertEquals(SessionState.RUNNING, mode2.start().state)
        assertEquals(SessionState.PREFLIGHT_REJECTED, mode2.step(surface(ExecutionMode.MODE_1_ACCESSIBILITY), proposal()).state)
        assertEquals(SessionState.PREFLIGHT_REJECTED, mode2.step(surface(ExecutionMode.MODE_2_STEALTH_HID), proposal()).state)
    }

    @Test
    fun `mode 2 execution exception and post execution disconnect are terminal`() {
        val throwing = object : Mode2Accessory {
            override fun isReady() = true
            override fun isConnected() = true
            override fun execute(proposal: ActionProposal): ActionExecutionResult = error("accessory failure")
        }
        val session = AntiDowngradeSessionController.mode2(acceptedCheck(), throwing)
        session.start()
        val failed = session.step(surface(ExecutionMode.MODE_2_STEALTH_HID), proposal())
        assertEquals(SessionState.HALTED_ACCESSORY_DISCONNECTED, failed.state)
        assertEquals(SessionState.HALTED_ACCESSORY_DISCONNECTED, session.step().state)

        val disconnecting = object : Mode2Accessory {
            var connected = true
            override fun isReady() = true
            override fun isConnected() = connected
            override fun execute(proposal: ActionProposal): ActionExecutionResult {
                connected = false
                return ActionExecutionResult(true)
            }
        }
        val disconnected = AntiDowngradeSessionController.mode2(acceptedCheck(), disconnecting)
        disconnected.start()
        val result = disconnected.step(surface(ExecutionMode.MODE_2_STEALTH_HID), proposal())
        assertFalse(result.executed)
        assertEquals(SessionState.HALTED_ACCESSORY_DISCONNECTED, result.state)
    }

    @Test
    fun `mode 1 observer failure does not claim secure surface`() {
        val session = AntiDowngradeSessionController.mode1(
            observer = object : ScreenObserver { override fun observe(): ObservedSurface = error("observer failure") },
            actuator = object : InputActuator { override fun execute(proposal: ActionProposal) = ActionExecutionResult(true) },
        )
        val result = session.step(proposal())
        assertEquals(SessionState.RUNNING, result.state)
        assertFalse(result.haltReason == org.mobileagent.v2.spi.TerminalHaltReason.SURFACE_BLOCKED_FLAG_SECURE)
    }

    @Test
    fun `concurrent kill leaves mode 2 in irreversible user halt`() {
        val session = AntiDowngradeSessionController.mode2(acceptedCheck(), accessory())
        session.start()
        val ready = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val kill = pool.submit {
                ready.await()
                repeat(100) { session.kill() }
            }
            val step = pool.submit {
                ready.countDown()
                repeat(100) { session.step() }
            }
            kill.get(2, TimeUnit.SECONDS)
            step.get(2, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        assertEquals(SessionState.HALTED_USER_KILL, session.state)
    }

    @Test
    fun `mode 2 kill and state read complete while accessory execution is blocked`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = AntiDowngradeSessionController.mode2(acceptedCheck(), object : Mode2Accessory {
            override fun isReady() = true
            override fun isConnected() = true
            override fun execute(proposal: ActionProposal): ActionExecutionResult {
                entered.countDown()
                release.await()
                error("accessory failure after kill")
            }
        })
        assertEquals(SessionState.RUNNING, session.start().state)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val step = pool.submit<SessionStepResult> { session.step(surface(ExecutionMode.MODE_2_STEALTH_HID), proposal()) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val kill = pool.submit<SessionState> {
                assertEquals(TerminalHaltReason.HALTED_USER_KILL, session.kill().haltReason)
                session.state
            }
            assertEquals(SessionState.HALTED_USER_KILL, kill.get(1, TimeUnit.SECONDS))
            assertFalse(step.isDone)
            release.countDown()
            assertEquals(TerminalHaltReason.HALTED_USER_KILL, step.get(2, TimeUnit.SECONDS).haltReason)
            assertEquals(SessionState.HALTED_USER_KILL, session.start().state)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `sqlite adapter serializes concurrent write transactions with immediate begin`() {
        val db = Files.createTempFile("v2-immediate", ".db")
        JdbcSqliteStore.open(db.toString()).use { store ->
            store.transaction {
                execute("CREATE TABLE IF NOT EXISTS writes (id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
            }
        }
        val errors = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val jobs = (1..2).map { id ->
                pool.submit {
                    runCatching {
                        JdbcSqliteStore.open(db.toString()).use { store ->
                            store.transaction {
                                execute("INSERT INTO writes(id, value) VALUES (?, ?)", listOf(id, "v$id"))
                                Thread.sleep(30)
                            }
                        }
                    }.onFailure { errors.incrementAndGet() }
                }
            }
            jobs.forEach { it.get(3, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(0, errors.get())
        JdbcSqliteStore.open(db.toString()).use { store ->
            val count = store.transaction { query("SELECT COUNT(*) AS count FROM writes").single()["count"] as Number }
            assertEquals(2L, count.toLong())
        }
        Files.deleteIfExists(db)
    }

    private fun acceptedCheck() = object : PreFlightCheck {
        override fun check() = PreFlightResult(adbEnabled = false, accessibilityEnabled = false, accessoryReady = true)
    }

    private fun accessory() = object : Mode2Accessory {
        override fun isReady() = true
        override fun isConnected() = true
        override fun execute(proposal: ActionProposal) = ActionExecutionResult(true)
    }

    private fun surface(mode: ExecutionMode) = ObservedSurface(
        captureId = "capture",
        monotonicNanos = 1L,
        mode = mode,
        packageName = "com.example",
        viewportWidthPx = 100,
        viewportHeightPx = 100,
        isSecureFlagSuspected = false,
        surfaceFingerprint = "fp",
    )

    private fun proposal() = ActionProposal(
        actionId = "action",
        sessionId = "session",
        captureId = "capture",
        monotonicDeadlineNanos = 100L,
        actionKind = ActionKind.TAP,
        xPx = 1,
        yPx = 1,
        expectedSurfaceFingerprint = "fp",
    )
}
