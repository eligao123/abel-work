package org.mobileagent.v2.app.remote

import android.content.Context
import org.mobileagent.v2.app.orchestration.OrchestrationDecision
import org.mobileagent.v2.app.orchestration.TextConversationIntent
import org.mobileagent.v2.app.terminal.AgentRunState
import org.mobileagent.v2.app.terminal.HttpRemoteMarsNodeTaskClient
import org.mobileagent.v2.app.terminal.LocalProjectExecutionBackend
import org.mobileagent.v2.app.terminal.ProjectExecutionBackend
import org.mobileagent.v2.app.terminal.RemoteNodeConnectionConfig
import org.mobileagent.v2.app.terminal.RemoteProjectExecutionBackend
import org.mobileagent.v2.app.terminal.WorkstationBootstrapManager
import org.mobileagent.v2.app.terminal.WorkstationController
import org.mobileagent.v2.app.storage.AndroidWorkspaceStorageManager

internal interface WorkspaceExportTarget {
    val displayRoot: String
    fun writeFile(relativePath: String, content: ByteArray): String
}

internal fun androidWorkspaceExportTarget(context: Context): WorkspaceExportTarget {
    val storage = AndroidWorkspaceStorageManager(context)
    return object : WorkspaceExportTarget {
        override val displayRoot: String get() = storage.displayRoot
        override fun writeFile(relativePath: String, content: ByteArray): String =
            storage.writeFile(relativePath, content)
    }
}

internal object WorkspaceExportPolicy {
    fun validateProjectDir(projectDir: String): String {
        val cleanRel = projectDir.trim().replace('\\', '/').trim('/')
        require(cleanRel.isNotEmpty() && !cleanRel.contains("..")) { "非法项目目录路径" }
        return cleanRel
    }

    fun destinationRoot(displayRoot: String, projectDir: String): String =
        "$displayRoot/${validateProjectDir(projectDir)}"

    fun resultMessage(projectDir: String, exported: List<String>, destinationRoot: String): String =
        if (exported.isEmpty()) {
            "项目目录 $projectDir 中暂无可导出的文件。"
        } else {
            "已导出 ${exported.size} 个项目文件到工作区：$destinationRoot"
        }
}

internal class RemoteProjectExecutionRuntime(
    private val workstationControllerProvider: () -> WorkstationController,
    private val connectionProvider: () -> RemoteNodeConnectionConfig?,
    private val clearRemoteQuestions: () -> Unit,
    private val runIo: (() -> Unit) -> Unit,
    private val appendChatReply: (String, String) -> Unit,
    private val activeSessionId: () -> String?,
    private val exportStorage: () -> WorkspaceExportTarget = { error("export storage not configured") },
    private val closeBackend: (ProjectExecutionBackend) -> Unit = { backend ->
        (backend as? AutoCloseable)?.let { closable -> runCatching { closable.close() } }
    },
    private val remoteBackendFactory: ((RemoteNodeConnectionConfig) -> ProjectExecutionBackend)? = null,
    private val bootstrapManagerProvider: () -> WorkstationBootstrapManager = { error("bootstrap manager not configured") },
) {
    private val backendLock = Any()
    private var backendCache: ProjectExecutionBackend? = null
    private var backendConnection: RemoteNodeConnectionConfig? = null

    val projectExecutionBackend: ProjectExecutionBackend
        get() = executionBackendFor(connectionProvider())

    internal fun executionBackendFor(connection: RemoteNodeConnectionConfig?): ProjectExecutionBackend {
        synchronized(backendLock) {
            backendCache?.takeIf { backendConnection == connection }?.let { return it }
        }
        val built = buildBackend(connection)
        var stale: ProjectExecutionBackend? = null
        val selected = synchronized(backendLock) {
            val existing = backendCache?.takeIf { backendConnection == connection }
            if (existing != null) {
                stale = built
                existing
            } else {
                stale = backendCache
                backendCache = built
                backendConnection = connection
                clearRemoteQuestions()
                built
            }
        }
        stale?.let(closeBackend)
        return selected
    }

    private fun buildBackend(connection: RemoteNodeConnectionConfig?): ProjectExecutionBackend {
        val target = connection?.validatedTarget()
        return if (connection != null && target != null) {
            remoteBackendFactory?.invoke(connection)
                ?: RemoteProjectExecutionBackend(target, HttpRemoteMarsNodeTaskClient(connection))
        } else {
            LocalProjectExecutionBackend(workstationControllerProvider())
        }
    }

    fun ensurePosixWorkspaceRoot(): java.io.File {
        val manager = bootstrapManagerProvider()
        val home = manager.homeDir
        if (!home.exists()) runCatching { home.mkdirs() }
        return home.takeIf { it.isDirectory } ?: manager.filesDir
    }

    fun handlePendingProjectPlan(sessionId: String?, utterance: String): OrchestrationDecision? {
        val controller = workstationControllerProvider()
        val runId = controller.pendingPlanRunId(sessionId)
        if (runId == null) {
            val agentState = controller.state().agentState
            if (agentState is AgentRunState.Planning &&
                !TextConversationIntent.requestsDeviceControl(utterance)
            ) {
                return if (TextConversationIntent.isPlanCancelReply(utterance)) {
                    projectExecutionBackend.cancelPlan(agentState.runId)
                    OrchestrationDecision.DirectReply("已中止正在生成的项目计划。", zeroToken = true)
                } else {
                    OrchestrationDecision.DirectReply("项目计划仍在制定中（${agentState.statusLine}），稍等片刻出炉后即可确认。", zeroToken = true)
                }
            }
            return null
        }
        if (TextConversationIntent.requestsDeviceControl(utterance)) return null
        return when {
            TextConversationIntent.isPlanApprovalReply(utterance) -> {
                projectExecutionBackend.approvePlan(runId)
                OrchestrationDecision.DirectReply("已批准计划，正在按 Todo 清单开始执行项目。", zeroToken = true)
            }
            TextConversationIntent.isPlanCancelReply(utterance) -> {
                projectExecutionBackend.cancelPlan(runId)
                OrchestrationDecision.DirectReply("已取消本次项目计划。", zeroToken = true)
            }
            else -> {
                projectExecutionBackend.revisePlan(runId, utterance)
                OrchestrationDecision.DirectReply("收到你的修改意见，正在重新制定项目计划。", zeroToken = true)
            }
        }
    }

    fun exportProjectToMarsWorkspace(runId: String, projectDir: String, sessionId: String?) {
        val targetSession = sessionId ?: activeSessionId() ?: return
        runIo {
            runCatching {
                val cleanProjectDir = WorkspaceExportPolicy.validateProjectDir(projectDir)
                val storage = exportStorage()
                val exported = workstationControllerProvider().exportProjectFiles(cleanProjectDir) { rel, bytes ->
                    storage.writeFile(rel, bytes)
                }
                val destRoot = WorkspaceExportPolicy.destinationRoot(storage.displayRoot, cleanProjectDir)
                val message = WorkspaceExportPolicy.resultMessage(projectDir, exported, destRoot)
                appendChatReply(targetSession, message)
            }.onFailure { err ->
                appendChatReply(targetSession, "导出项目到工作区失败：${err.message ?: "未知错误"}")
            }
        }
    }
}