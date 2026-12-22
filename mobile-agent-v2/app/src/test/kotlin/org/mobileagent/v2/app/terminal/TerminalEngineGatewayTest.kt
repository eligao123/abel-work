package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.marsnative.NativeTerminalException
import java.util.concurrent.atomic.AtomicInteger

class TerminalEngineGatewayTest {

    @Test
    fun constructorAndIdleEmergencyStopDoNotLoadNativeLibrary() {
        val gateway = NativeTerminalEngineGateway()
        assertEquals(0, gateway.activeSessionCount())
        assertEquals(0, gateway.killAllActiveSessions())
        // Idempotent close & repeated emergency stop when idle must never trigger JNA/.so load.
        gateway.close()
        assertEquals(0, gateway.killAllActiveSessions())
        gateway.close()
    }

    @Test
    fun preValidationRejectsInvalidConfigsBeforeTouchingNativeLayer() {
        val gateway = NativeTerminalEngineGateway()

        val blankProgram = assertThrows(TerminalGatewayException::class.java) {
            gateway.spawnSession(TerminalSessionConfig(program = "   "))
        }
        assertEquals(TerminalErrorCode.INVALID_CONFIG, blankProgram.code)

        val zeroCols = assertThrows(TerminalGatewayException::class.java) {
            gateway.spawnSession(TerminalSessionConfig(program = "/bin/sh", cols = 0, rows = 24))
        }
        assertEquals(TerminalErrorCode.INVALID_CONFIG, zeroCols.code)

        val oversizedRows = assertThrows(TerminalGatewayException::class.java) {
            gateway.spawnSession(TerminalSessionConfig(program = "/bin/sh", cols = 80, rows = 999))
        }
        assertEquals(TerminalErrorCode.INVALID_CONFIG, oversizedRows.code)

        val badScrollback = assertThrows(TerminalGatewayException::class.java) {
            gateway.spawnSession(
                TerminalSessionConfig(program = "/bin/sh", scrollbackLimit = 999_999),
            )
        }
        assertEquals(TerminalErrorCode.INVALID_CONFIG, badScrollback.code)

        val badEnvKey = assertThrows(TerminalGatewayException::class.java) {
            gateway.spawnSession(
                TerminalSessionConfig(program = "/bin/sh", env = mapOf("BAD=KEY" to "1")),
            )
        }
        assertEquals(TerminalErrorCode.INVALID_CONFIG, badEnvKey.code)

        val nulWorkingDir = assertThrows(TerminalGatewayException::class.java) {
            gateway.spawnSession(
                TerminalSessionConfig(program = "/bin/sh", workingDir = "/tmp\u0000evil"),
            )
        }
        assertEquals(TerminalErrorCode.INVALID_CONFIG, nulWorkingDir.code)

        val blankBootstrap = assertThrows(TerminalGatewayException::class.java) {
            gateway.extractBootstrapZip(zipPath = "", targetUsrDir = "/data/usr")
        }
        assertEquals(TerminalErrorCode.INVALID_CONFIG, blankBootstrap.code)

        val blankTargetUsr = assertThrows(TerminalGatewayException::class.java) {
            gateway.extractBootstrapZip(zipPath = "/tmp/bootstrap.zip", targetUsrDir = "  ")
        }
        assertEquals(TerminalErrorCode.INVALID_CONFIG, blankTargetUsr.code)

        assertEquals(0, gateway.activeSessionCount())
    }

    @Test
    fun closedGatewayRejectsSubsequentOperationsWithoutLoadingNativeLibrary() {
        val gateway = NativeTerminalEngineGateway()
        gateway.close()

        val spawnErr = assertThrows(TerminalGatewayException::class.java) {
            gateway.spawnSession(TerminalSessionConfig(program = "/bin/sh"))
        }
        assertEquals(TerminalErrorCode.SESSION_CLOSED, spawnErr.code)

        val bootstrapErr = assertThrows(TerminalGatewayException::class.java) {
            gateway.extractBootstrapZip("/tmp/bootstrap.zip", "/tmp/usr")
        }
        assertEquals(TerminalErrorCode.SESSION_CLOSED, bootstrapErr.code)
    }

    @Test
    fun mapNativeTerminalExceptionMapsAllVariantsAndSanitizesOutput() {
        val longLeakyDetail =
            "detail=zip-slip rejected\n\tat rust::internal\tstack backtrace: 0xdeadbeef " +
                "x".repeat(300)

        val sec = NativeTerminalEngineGateway.mapNativeTerminalException(
            NativeTerminalException.SecurityViolation(longLeakyDetail),
        )
        assertEquals(TerminalErrorCode.SECURITY_VIOLATION, sec.code)
        assertFalse(sec.userMessage.contains('\n'))
        assertFalse(sec.userMessage.contains('\t'))
        assertFalse(sec.userMessage.contains("0xdeadbeef"))
        assertFalse(sec.userMessage.contains("detail="))
        assertTrue(sec.userMessage.length <= 180)

        assertEquals(
            TerminalErrorCode.INVALID_CONFIG,
            NativeTerminalEngineGateway.mapNativeTerminalException(
                NativeTerminalException.InvalidConfig("cols 0"),
            ).code,
        )
        assertEquals(
            TerminalErrorCode.PTY_FAILED,
            NativeTerminalEngineGateway.mapNativeTerminalException(
                NativeTerminalException.PtyFailed("openpt"),
            ).code,
        )
        assertEquals(
            TerminalErrorCode.SPAWN_FAILED,
            NativeTerminalEngineGateway.mapNativeTerminalException(
                NativeTerminalException.SpawnFailed("execve"),
            ).code,
        )
        assertEquals(
            TerminalErrorCode.IO_FAILED,
            NativeTerminalEngineGateway.mapNativeTerminalException(
                NativeTerminalException.IoFailed("eio"),
            ).code,
        )
        assertEquals(
            TerminalErrorCode.BOOTSTRAP_LIMIT_EXCEEDED,
            NativeTerminalEngineGateway.mapNativeTerminalException(
                NativeTerminalException.BootstrapLimitExceeded("512MB"),
            ).code,
        )
        assertEquals(
            TerminalErrorCode.BOOTSTRAP_INVALID_FORMAT,
            NativeTerminalEngineGateway.mapNativeTerminalException(
                NativeTerminalException.BootstrapInvalidFormat("bad zip"),
            ).code,
        )
        val internal = NativeTerminalEngineGateway.mapNativeTerminalException(
            NativeTerminalException.InternalState("poisoned mutex /secret/internal/path"),
        )
        assertEquals(TerminalErrorCode.INTERNAL_ERROR, internal.code)
        assertFalse(internal.userMessage.contains("/secret/internal/path"))
    }

    @Test
    fun killAllActiveSessionsTerminatesEveryRegisteredSessionEvenIfOneThrows() {
        val gateway = NativeTerminalEngineGateway()
        val killCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)

        val failingSession = FakeSessionHandle(
            sessionId = "term_fail",
            onKill = {
                killCount.incrementAndGet()
                throw IllegalStateException("simulated kill error")
            },
            onClose = { closeCount.incrementAndGet() },
        )
        val healthySession = FakeSessionHandle(
            sessionId = "term_ok",
            onKill = { killCount.incrementAndGet() },
            onClose = { closeCount.incrementAndGet() },
        )

        gateway.registerSessionForTest(failingSession)
        gateway.registerSessionForTest(healthySession)
        assertEquals(2, gateway.activeSessionCount())

        val killed = gateway.killAllActiveSessions()
        assertEquals(2, killed)
        assertEquals(0, gateway.activeSessionCount())
        assertEquals(2, killCount.get())
        assertEquals(2, closeCount.get())
        // Second emergency stop is idempotent and returns 0.
        assertEquals(0, gateway.killAllActiveSessions())
    }

    private class FakeSessionHandle(
        override val sessionId: String,
        private val onKill: () -> Unit,
        private val onClose: () -> Unit,
    ) : TerminalSessionHandle {
        override fun writeInput(data: ByteArray): Long = data.size.toLong()
        override fun resize(cols: Int, rows: Int) = Unit
        override fun tryWait(): TerminalExitStatus? = null
        override fun plainTextSnapshot(maxLines: Int): String = ""
        override fun screenSnapshot(): TerminalScreenSnapshot =
            TerminalScreenSnapshot(0L, 80, 24, emptyList())

        override fun killProcessGroup(): TerminalExitStatus {
            onKill()
            return TerminalExitStatus(code = null, signal = 9, success = false)
        }

        override fun close() {
            onClose()
        }
    }
}
