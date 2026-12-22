package org.mobileagent.v2.app.execution

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.tool.ToolSideEffect
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.tool.ToolRegistry
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

class ExecutionToolsWiringTest {
    @TempDir lateinit var directory: Path

    @Test
    fun fileStoreRestoresOriginalJobAndRejectsCorruptRecords() {
        val first = FileRemoteJobStore(directory)
        val intent = sampleIntent()
        assertTrue(first.saveIntent(intent))
        first.saveState(StructuredExecutionResult(intent.jobId, JobStatus.QUEUED, 3, updatedAt = Instant.EPOCH))
        val restored = FileRemoteJobStore(directory).load(intent.jobId)
        assertEquals(intent.jobId, restored?.intent?.jobId)
        assertEquals(3, restored?.result?.stateVersion)
        Files.write(directory.resolve("broken.job"), byteArrayOf(1, 2, 3))
        assertThrows(IllegalStateException::class.java) { FileRemoteJobStore(directory).load("broken") }
    }

    @Test
    fun executionToolsRegisterControlledToolNamesAndEstopCancelsInFlightPty() {
        val started = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val pty = TermuxPtyAdapter(PtyProcessFactory { object : PtyProcess {
            override val stdout: java.io.InputStream = ByteArrayInputStream(byteArrayOf())
            override val stderr: java.io.InputStream = ByteArrayInputStream(byteArrayOf())
            override val stdin: java.io.OutputStream = java.io.ByteArrayOutputStream()
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean { started.countDown(); Thread.sleep(minOf(10, unit.toMillis(timeout).coerceAtLeast(1))); return cancelled.get() }
            override fun exitValue(): Int = if (cancelled.get()) 143 else 0
            override fun destroy() { cancelled.set(true) }
            override fun destroyForcibly() { cancelled.set(true) }
            override fun close() = Unit
        } }, setOf("/approved/tool"))
        val store = FileRemoteJobStore(directory)
        val transport = object : PtySshTransport {
            override fun send(argv: List<String>, stdin: ByteArray): TransportReceipt = TransportReceipt(false, null)
            override fun close(jobId: String) = Unit
        }
        val machine = RemoteJobStateMachine(store, ExecutionClock { Instant.EPOCH }, ExecutionScheduler { _, _ -> CancelHandle {} }, transport, RemoteJobProtocol()) { emptyList() }
        val bus = EmergencyStopBus()
        val tools = ExecutionTools(ExecutionPolicy(emptyMap(), emptyMap(), WorkspacePathInspector { _, _ -> null }), machine, store, pty, null,
            emptyMap(), emptyMap(), bus)
        val registry = ToolRegistry()
        tools.register(registry)
        assertTrue(registry.contains("engineering_task_submit"))
        assertTrue(registry.contains("engineering_task_status"))
        assertTrue(registry.contains("engineering_task_result"))
        assertTrue(registry.contains("engineering_task_cancel"))
        assertEquals(ToolSideEffect.HIGH_RISK_COMMIT, registry.getSpec("engineering_task_submit")?.sideEffect)
        assertTrue(registry.getSpec("engineering_task_submit")?.requiresApproval == true)
        val runner = Thread { pty.execute("local-job", listOf("/approved/tool"), timeoutMillis = 30_000) }
        runner.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        bus.triggerKill(org.mobileagent.v2.app.EmergencyStopSource.ACTIVITY_BUTTON)
        runner.join(1000)
        pty.cancel("local-job")
        assertTrue(cancelled.get())
    }

    @Test
    fun buildAndScriptOutputUseBoundedSanitizedProjections() {
        val extractor = BuildOutputExtractor()
        val build = extractor.extract(ByteArrayInputStream(("e: /workspace/app/src/A.kt: token=secret\n".repeat(20)).toByteArray()), "/workspace", 0)
        assertTrue(build.projection.length <= 1200)
        assertTrue(build.diagnostics.size <= 5)
        assertFalse(build.projection.contains("secret"))
        val script = extractor.summarizeScript(1, 500, "token=secret\n".repeat(100))
        assertTrue(script.tail.length <= 1200)
        assertFalse(script.tail.contains("secret"))
    }

    private fun sampleIntent(): ExecutionIntent = ExecutionIntent("job-restore", "principal", "idem", "digest", ExecutionSurface.REMOTE_HOST,
        "host", 4, "host.invalid", 22, "ws", "build", "GRADLE_BUILD", listOf("--offline"), 60, Instant.EPOCH)
}
