package org.mobileagent.v2.app.remote

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.terminal.ProjectExecutionBackend
import org.mobileagent.v2.app.terminal.ProjectExecutionTarget
import org.mobileagent.v2.app.terminal.RemoteNodeConnectionConfig
import org.mobileagent.v2.app.terminal.WorkstationExecutionMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class RemoteProjectExecutionRuntimeTest {
    private fun connection(nodeId: String) = RemoteNodeConnectionConfig(
        enabled = true,
        endpointUrl = "https://node.example.test",
        bearerToken = "token",
        nodeId = nodeId,
    )

    private class FakeBackend(
        private val onClose: () -> Unit = {},
    ) : ProjectExecutionBackend, AutoCloseable {
        override val target: ProjectExecutionTarget = ProjectExecutionTarget.LocalDevice

        override fun startProject(
            goal: String,
            chatSessionId: String?,
            requirePlanApproval: Boolean,
            activeProjectDir: String?,
            canStart: () -> Boolean,
            executionMode: WorkstationExecutionMode?,
        ): Boolean = false

        override fun approvePlan(runId: String): Boolean = false
        override fun revisePlan(runId: String, feedback: String): Boolean = false
        override fun cancelPlan(runId: String): Boolean = false
        override fun approveL2(approvalId: String) = Unit
        override fun rejectL2(approvalId: String, reason: String) = Unit
        override fun confirmDelivery(runId: String) = Unit
        override fun rollbackDelivery(runId: String) = Unit

        override fun close() = onClose()
    }

    @Test
    fun `constructor does not invoke workstation controller provider`() {
        val providerCalls = AtomicInteger()
        val factoryCalls = AtomicInteger()
        val clearCalls = AtomicInteger()
        val runtime = RemoteProjectExecutionRuntime(
            workstationControllerProvider = {
                providerCalls.incrementAndGet()
                error("workstation controller must stay lazy")
            },
            connectionProvider = { null },
            clearRemoteQuestions = { clearCalls.incrementAndGet() },
            runIo = { it() },
            appendChatReply = { _, _ -> },
            activeSessionId = { "session-1" },
            remoteBackendFactory = {
                factoryCalls.incrementAndGet()
                FakeBackend()
            },
        )
        assertEquals(0, providerCalls.get())
        assertEquals(0, factoryCalls.get())
        assertEquals(0, clearCalls.get())
        assertTrue(runtime !== null)
    }

    @Test
    fun `executionBackendFor caches and reuses backend for the same connection`() {
        val factoryCalls = AtomicInteger()
        val clearCalls = AtomicInteger()
        val backend = FakeBackend()
        val runtime = RemoteProjectExecutionRuntime(
            workstationControllerProvider = { error("local provider must not be called") },
            connectionProvider = { connection("node-a") },
            clearRemoteQuestions = { clearCalls.incrementAndGet() },
            runIo = { it() },
            appendChatReply = { _, _ -> },
            activeSessionId = { "session-1" },
            remoteBackendFactory = {
                factoryCalls.incrementAndGet()
                backend
            },
        )
        val first = runtime.executionBackendFor(connection("node-a"))
        val second = runtime.executionBackendFor(connection("node-a"))
        val equalCopy = runtime.executionBackendFor(connection("node-a").copy())
        assertSame(backend, first)
        assertSame(first, second)
        assertSame(first, equalCopy)
        assertEquals(1, factoryCalls.get())
        assertEquals(1, clearCalls.get())
    }

    @Test
    fun `switching connection closes stale backend outside backendLock`() {
        val connA = connection("node-a")
        val connB = connection("node-b")
        val factoryCalls = AtomicInteger()
        val closeCalls = AtomicInteger()
        val probeDone = CountDownLatch(1)
        val probeResult = AtomicReference<ProjectExecutionBackend?>()
        val probeFailure = AtomicReference<Throwable?>()
        var runtimeRef: RemoteProjectExecutionRuntime? = null
        val backendA = FakeBackend {
            closeCalls.incrementAndGet()
            val reader = Thread {
                try {
                    probeResult.set(runtimeRef!!.executionBackendFor(connB))
                } catch (t: Throwable) {
                    probeFailure.set(t)
                } finally {
                    probeDone.countDown()
                }
            }
            reader.start()
            if (!probeDone.await(2, TimeUnit.SECONDS)) {
                throw AssertionError("backend close blocked concurrent executionBackendFor")
            }
            reader.join(1_000)
        }
        val backendB = FakeBackend()
        val runtime = RemoteProjectExecutionRuntime(
            workstationControllerProvider = { error("local provider must not be called") },
            connectionProvider = { connB },
            clearRemoteQuestions = {},
            runIo = { it() },
            appendChatReply = { _, _ -> },
            activeSessionId = { "session-1" },
            closeBackend = { (it as AutoCloseable).close() },
            remoteBackendFactory = { connection ->
                factoryCalls.incrementAndGet()
                if (connection.nodeId == "node-a") backendA else backendB
            },
        )
        runtimeRef = runtime
        assertSame(backendA, runtime.executionBackendFor(connA))
        assertSame(backendB, runtime.executionBackendFor(connB))
        assertSame(backendB, probeResult.get())
        assertNull(probeFailure.get())
        assertEquals(1, closeCalls.get())
        assertEquals(2, factoryCalls.get())
        assertTrue(probeDone.await(1, TimeUnit.SECONDS))
    }

    @Test
    fun `workspace export policy rejects blank and traversal paths`() {
        assertEquals("src/app", WorkspaceExportPolicy.validateProjectDir(" src\\app/ "))
        listOf("", "   ", "..", "../outside", "a/../b", "/").forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) {
                WorkspaceExportPolicy.validateProjectDir(bad)
            }
        }
    }

    @Test
    fun `workspace export policy builds destination and success messages`() {
        assertEquals("/workspace/src/app", WorkspaceExportPolicy.destinationRoot("/workspace", "src/app"))
        assertEquals(
            "已导出 2 个项目文件到工作区：/workspace/src/app",
            WorkspaceExportPolicy.resultMessage("src/app", listOf("a.kt", "b.kt"), "/workspace/src/app"),
        )
        assertEquals(
            "项目目录 src/app 中暂无可导出的文件。",
            WorkspaceExportPolicy.resultMessage("src/app", emptyList(), "/workspace/src/app"),
        )
    }

    @Test
    fun `invalid project directory fails export without touching provider or storage`() {
        val providerCalls = AtomicInteger()
        val storageCalls = AtomicInteger()
        val replies = mutableListOf<Pair<String, String>>()
        val runtime = RemoteProjectExecutionRuntime(
            workstationControllerProvider = {
                providerCalls.incrementAndGet()
                error("provider must not be called for invalid path")
            },
            connectionProvider = { null },
            clearRemoteQuestions = {},
            runIo = { it() },
            appendChatReply = { sessionId, message -> replies += sessionId to message },
            activeSessionId = { "fallback-session" },
            exportStorage = {
                storageCalls.incrementAndGet()
                error("storage must not be called for invalid path")
            },
        )
        runtime.exportProjectToMarsWorkspace("run-1", "../outside", sessionId = null)
        assertEquals(0, providerCalls.get())
        assertEquals(0, storageCalls.get())
        assertEquals(
            listOf("fallback-session" to "导出项目到工作区失败：非法项目目录路径"),
            replies,
        )
    }
}