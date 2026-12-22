package org.mobileagent.v2.app.execution.ui

import org.mobileagent.v2.app.execution.ApprovedHostConfig
import org.mobileagent.v2.app.execution.ExecutionTools
import org.mobileagent.v2.app.execution.FileRemoteJobStore
import org.mobileagent.v2.app.execution.JobStatus
import org.mobileagent.v2.app.execution.StoredExecution
import org.mobileagent.v2.app.execution.StructuredExecutionResult
import org.mobileagent.v2.app.execution.TrustedHostConfigStore
import org.mobileagent.v2.app.execution.TrustedHostEntry
import org.mobileagent.v2.app.execution.TrustedHostStoreSnapshot
import org.mobileagent.v2.app.execution.TrustedHostStoreStatus
import org.mobileagent.v2.app.execution.WorkspaceRoot
import java.time.Instant

interface HostMutationAuthorizer {
    fun authorize(actionTitle: String, onDecision: (Boolean) -> Unit)
}

data class HostDraftInput(
    val hostId: String,
    val endpoint: String,
    val port: String,
    val account: String,
    val hostKeyPin: String,
    val workspaceId: String,
    val workspaceRoot: String,
    val maxTimeoutSeconds: String,
    val sshKeyPath: String,
    val allowedTemplateIds: Set<String>,
)

data class RedactedWorkspaceSummary(
    val workspaceId: String,
    val rootSummary: String,
)

data class RedactedHostItem(
    val hostId: String,
    val endpointSummary: String,
    val port: Int,
    val configVersion: Long,
    val maxTimeoutSeconds: Long,
    val allowedTemplateIds: Set<String>,
    val workspaces: List<RedactedWorkspaceSummary>,
) {
    override fun toString(): String =
        "RedactedHostItem(hostId=$hostId, port=$port, configVersion=$configVersion, " +
            "allowedTemplateIds=$allowedTemplateIds, workspaceCount=${workspaces.size})"
}

data class RedactedRemoteJobItem(
    val jobId: String,
    val hostId: String,
    val templateId: String,
    val status: JobStatus,
    val stateVersion: Long,
    val diagnosticSummary: String,
    val canCancel: Boolean,
    val updatedAt: Instant,
) {
    override fun toString(): String =
        "RedactedRemoteJobItem(jobId=$jobId, hostId=$hostId, templateId=$templateId, " +
            "status=$status, stateVersion=$stateVersion)"
}

data class WorkstationRemoteUiState(
    val storeStatus: TrustedHostStoreStatus,
    val storeRevision: Long,
    val hosts: List<RedactedHostItem>,
    val jobs: List<RedactedRemoteJobItem>,
    val statusNotice: String? = null,
    val jobStoreCorrupt: Boolean = false,
)

sealed interface HostMutationOutcome {
    data class Applied(val state: WorkstationRemoteUiState) : HostMutationOutcome
    data class ValidationFailed(val message: String) : HostMutationOutcome
    data class Denied(val message: String) : HostMutationOutcome
    data class Failed(val message: String, val state: WorkstationRemoteUiState) : HostMutationOutcome
}

sealed interface RemoteJobActionOutcome {
    data class Completed(val state: WorkstationRemoteUiState, val message: String) : RemoteJobActionOutcome
    data class Failed(val state: WorkstationRemoteUiState, val message: String) : RemoteJobActionOutcome
}

class WorkstationRemoteController(
    private val hostStore: TrustedHostConfigStore,
    private val jobStore: FileRemoteJobStore,
    private val executionTools: ExecutionTools,
    private val authorizer: HostMutationAuthorizer,
    private val jobLimit: Int = 20,
) {
    init {
        require(jobLimit > 0) { "jobLimit must be positive" }
    }

    fun loadState(statusNotice: String? = null): WorkstationRemoteUiState {
        val snapshot: TrustedHostStoreSnapshot = hostStore.loadSnapshot()
        val secretPaths: Set<String> = snapshot.entries.values
            .mapNotNull { entry: TrustedHostEntry -> entry.host.sshKeyPath.takeIf { it.isNotBlank() } }
            .toSet()
        val accounts: Set<String> = snapshot.entries.values
            .mapNotNull { entry: TrustedHostEntry -> entry.host.account.takeIf { it.isNotBlank() } }
            .toSet()
        val hostItems: List<RedactedHostItem> = if (snapshot.status == TrustedHostStoreStatus.READY) {
            snapshot.entries.values
                .sortedBy { entry: TrustedHostEntry -> entry.host.hostId }
                .map { entry: TrustedHostEntry -> toRedactedHostItem(entry) }
        } else {
            emptyList()
        }
        val jobsResult: Result<List<StoredExecution>> = runCatching { jobStore.listRecentExecutions(limit = jobLimit) }
        val jobItems: List<RedactedRemoteJobItem> = jobsResult.getOrDefault(emptyList())
            .map { stored: StoredExecution -> toRedactedJobItem(stored, secretPaths, accounts) }
        val corruptJobs: Boolean = jobsResult.isFailure
        val effectiveNotice: String? = when {
            statusNotice != null -> statusNotice
            corruptJobs -> "远端任务账本存在损坏记录，已 fail-closed 拦截展示"
            else -> null
        }
        return WorkstationRemoteUiState(
            storeStatus = snapshot.status,
            storeRevision = snapshot.storeRevision,
            hosts = hostItems,
            jobs = jobItems,
            statusNotice = effectiveNotice,
            jobStoreCorrupt = corruptJobs,
        )
    }

    fun validateDraft(draft: HostDraftInput): Result<TrustedHostEntry> {
        val hostId: String = draft.hostId.trim()
        val endpoint: String = draft.endpoint.trim()
        val port: Int? = draft.port.trim().toIntOrNull()
        val account: String = draft.account.trim()
        val hostKeyPin: String = draft.hostKeyPin.trim()
        val workspaceId: String = draft.workspaceId.trim()
        val workspaceRoot: String = draft.workspaceRoot.trim()
        val maxTimeoutSeconds: Long? = draft.maxTimeoutSeconds.trim().toLongOrNull()
        val sshKeyPath: String = draft.sshKeyPath.trim()
        val allowedTemplates: Set<String> = draft.allowedTemplateIds
            .map { id: String -> id.trim() }
            .filter { id: String -> id.isNotEmpty() }
            .toSet()

        if (!HOST_ID_REGEX.matches(hostId)) {
            return Result.failure(IllegalArgumentException("主机标识仅允许 1-64 位字母、数字、下划线或短横线"))
        }
        if (endpoint.isBlank() || endpoint.startsWith("-") || !SAFE_TOKEN_REGEX.matches(endpoint) || endpoint.any(Char::isWhitespace)) {
            return Result.failure(IllegalArgumentException("主机地址格式无效"))
        }
        if (port == null || port !in 1..65535) {
            return Result.failure(IllegalArgumentException("端口必须为 1-65535 的整数"))
        }
        if (account.isBlank() || account.startsWith("-") || !SAFE_TOKEN_REGEX.matches(account) || account.any(Char::isWhitespace)) {
            return Result.failure(IllegalArgumentException("远端账号格式无效"))
        }
        if (!HOST_PIN_REGEX.matches(hostKeyPin)) {
            return Result.failure(IllegalArgumentException("主机指纹 Pin 格式无效"))
        }
        if (!HOST_ID_REGEX.matches(workspaceId)) {
            return Result.failure(IllegalArgumentException("工作区 ID 格式无效"))
        }
        if (!workspaceRoot.startsWith("/") || workspaceRoot.length < 2 || !SAFE_PATH_REGEX.matches(workspaceRoot)) {
            return Result.failure(IllegalArgumentException("工作区根路径必须为安全的绝对路径"))
        }
        if (maxTimeoutSeconds == null || maxTimeoutSeconds !in 1L..86_400L) {
            return Result.failure(IllegalArgumentException("最大超时需在 1-86400 秒之间"))
        }
        if (!sshKeyPath.startsWith("/") || sshKeyPath.length < 2 || !SAFE_PATH_REGEX.matches(sshKeyPath)) {
            return Result.failure(IllegalArgumentException("私钥路径必须为安全的绝对路径"))
        }
        if (allowedTemplates.isEmpty() || allowedTemplates.any { id: String -> id !in SUPPORTED_TEMPLATES }) {
            return Result.failure(IllegalArgumentException("请至少选择一个受审任务模板"))
        }

        val existingVersion: Long = hostStore.currentEntries()[hostId]?.host?.configVersion ?: 0L
        val hostConfig = ApprovedHostConfig(
            hostId = hostId,
            endpoint = endpoint,
            port = port,
            account = account,
            hostKeyPin = hostKeyPin,
            workspaces = listOf(WorkspaceRoot(workspaceId = workspaceId, root = workspaceRoot)),
            configVersion = (existingVersion + 1L).coerceAtLeast(1L),
            maxTimeoutSeconds = maxTimeoutSeconds,
            sshKeyPath = sshKeyPath,
        )
        return Result.success(
            TrustedHostEntry(
                host = hostConfig,
                allowedTemplateIds = allowedTemplates,
            ),
        )
    }

    fun upsertHost(draft: HostDraftInput, onResult: (HostMutationOutcome) -> Unit) {
        val currentStatus: TrustedHostStoreStatus = hostStore.loadSnapshot().status
        if (currentStatus == TrustedHostStoreStatus.UNAVAILABLE) {
            onResult(
                HostMutationOutcome.Failed(
                    message = "受审主机配置当前处于损坏锁定状态，请先完成身份确认并清空恢复",
                    state = loadState(),
                ),
            )
            return
        }
        val validated: Result<TrustedHostEntry> = validateDraft(draft)
        val entry: TrustedHostEntry = validated.getOrElse { error: Throwable ->
            onResult(HostMutationOutcome.ValidationFailed(error.message ?: "主机配置格式校验失败"))
            return
        }
        authorizer.authorize(actionTitle = "保存受审远端主机 ${entry.host.hostId}") { approved: Boolean ->
            if (!approved) {
                onResult(HostMutationOutcome.Denied("未通过系统身份确认，已拒绝修改受审主机"))
                return@authorize
            }
            val saved: Boolean = hostStore.upsertHost(entry)
            if (saved) {
                onResult(
                    HostMutationOutcome.Applied(
                        loadState(statusNotice = "已保存受审主机 ${entry.host.hostId}，并已撤销旧配置在途远端任务"),
                    ),
                )
            } else {
                onResult(
                    HostMutationOutcome.Failed(
                        message = "受审主机写入失败，已保持原配置",
                        state = loadState(),
                    ),
                )
            }
        }
    }

    fun removeHost(hostId: String, onResult: (HostMutationOutcome) -> Unit) {
        val normalizedId: String = hostId.trim()
        if (normalizedId.isEmpty() || hostStore.currentEntries()[normalizedId] == null) {
            onResult(HostMutationOutcome.ValidationFailed("未找到待删除的受审主机"))
            return
        }
        authorizer.authorize(actionTitle = "删除受审远端主机 $normalizedId") { approved: Boolean ->
            if (!approved) {
                onResult(HostMutationOutcome.Denied("未通过系统身份确认，已拒绝删除受审主机"))
                return@authorize
            }
            val removed: Boolean = hostStore.removeHost(normalizedId)
            if (removed) {
                onResult(
                    HostMutationOutcome.Applied(
                        loadState(statusNotice = "已删除受审主机 $normalizedId，并已撤销相关在途远端任务"),
                    ),
                )
            } else {
                onResult(
                    HostMutationOutcome.Failed(
                        message = "删除受审主机失败",
                        state = loadState(),
                    ),
                )
            }
        }
    }

    fun clearCorruptedStore(onResult: (HostMutationOutcome) -> Unit) {
        val snapshot: TrustedHostStoreSnapshot = hostStore.loadSnapshot()
        if (snapshot.status == TrustedHostStoreStatus.UNCONFIGURED) {
            onResult(HostMutationOutcome.Applied(loadState(statusNotice = "受审主机配置当前为空")))
            return
        }
        authorizer.authorize(actionTitle = "清空损坏的受审主机配置") { approved: Boolean ->
            if (!approved) {
                onResult(HostMutationOutcome.Denied("未通过系统身份确认，已拒绝清空受审主机配置"))
                return@authorize
            }
            val cleared: Boolean = hostStore.clear()
            if (cleared) {
                onResult(
                    HostMutationOutcome.Applied(
                        loadState(statusNotice = "已清空损坏配置并恢复为未配置状态（fail-closed）"),
                    ),
                )
            } else {
                onResult(
                    HostMutationOutcome.Failed(
                        message = "清空受审主机配置失败，仍处于不可用锁定状态",
                        state = loadState(),
                    ),
                )
            }
        }
    }

    fun refreshJobStatus(jobId: String): RemoteJobActionOutcome {
        val normalizedId: String = jobId.trim()
        if (!HOST_ID_REGEX.matches(normalizedId)) {
            return RemoteJobActionOutcome.Failed(loadState(), "任务 ID 无效")
        }
        val secretInputs: SecretHints = collectSecretHints()
        val updated: StructuredExecutionResult? = try {
            executionTools.refreshRemoteJobStatus(normalizedId)
        } catch (error: Exception) {
            val notice: String = redactText("刷新任务状态失败", secretInputs)
            return RemoteJobActionOutcome.Failed(loadState(statusNotice = notice), notice)
        }
        if (updated == null) {
            return RemoteJobActionOutcome.Failed(loadState(), "未找到远端任务 $normalizedId")
        }
        val message: String = "已刷新 $normalizedId：${updated.status.name} (v${updated.stateVersion})"
        return RemoteJobActionOutcome.Completed(loadState(statusNotice = message), message)
    }

    fun fetchJobResult(jobId: String): RemoteJobActionOutcome {
        val normalizedId: String = jobId.trim()
        if (!HOST_ID_REGEX.matches(normalizedId)) {
            return RemoteJobActionOutcome.Failed(loadState(), "任务 ID 无效")
        }
        val secretInputs: SecretHints = collectSecretHints()
        val updated: StructuredExecutionResult? = try {
            executionTools.fetchRemoteJobResult(normalizedId)
        } catch (_: Exception) {
            val notice: String = redactText("拉取任务结果失败", secretInputs)
            return RemoteJobActionOutcome.Failed(loadState(statusNotice = notice), notice)
        }
        if (updated == null) {
            return RemoteJobActionOutcome.Failed(loadState(), "未找到远端任务 $normalizedId")
        }
        val message: String = "已拉取 $normalizedId 结果：${updated.status.name}"
        return RemoteJobActionOutcome.Completed(loadState(statusNotice = message), message)
    }

    fun cancelJob(jobId: String): RemoteJobActionOutcome {
        val normalizedId: String = jobId.trim()
        if (!HOST_ID_REGEX.matches(normalizedId)) {
            return RemoteJobActionOutcome.Failed(loadState(), "任务 ID 无效")
        }
        val secretInputs: SecretHints = collectSecretHints()
        val updated: StructuredExecutionResult? = try {
            executionTools.cancelRemoteJob(normalizedId)
        } catch (_: Exception) {
            val notice: String = redactText("取消任务失败", secretInputs)
            return RemoteJobActionOutcome.Failed(loadState(statusNotice = notice), notice)
        }
        if (updated == null) {
            return RemoteJobActionOutcome.Failed(loadState(), "未找到远端任务 $normalizedId")
        }
        val message: String = "已发送取消请求：$normalizedId -> ${updated.status.name}"
        return RemoteJobActionOutcome.Completed(loadState(statusNotice = message), message)
    }

    private fun toRedactedHostItem(entry: TrustedHostEntry): RedactedHostItem {
        val host: ApprovedHostConfig = entry.host
        val workspaceSummaries: List<RedactedWorkspaceSummary> = host.workspaces.map { ws: WorkspaceRoot ->
            RedactedWorkspaceSummary(
                workspaceId = ws.workspaceId,
                rootSummary = summarizeWorkspaceRoot(ws.root),
            )
        }
        return RedactedHostItem(
            hostId = host.hostId,
            endpointSummary = maskEndpoint(host.endpoint),
            port = host.port,
            configVersion = host.configVersion,
            maxTimeoutSeconds = host.maxTimeoutSeconds,
            allowedTemplateIds = entry.allowedTemplateIds.toSortedSet(),
            workspaces = workspaceSummaries,
        )
    }

    private fun toRedactedJobItem(
        stored: StoredExecution,
        secretPaths: Set<String>,
        accounts: Set<String>,
    ): RedactedRemoteJobItem {
        val status: JobStatus = stored.result?.status ?: JobStatus.INTENT_PERSISTED
        val version: Long = stored.result?.stateVersion ?: 0L
        val rawSummary: String = stored.result?.summary.orEmpty().ifBlank { "等待状态同步" }
        val sanitizedSummary: String = redactText(rawSummary, SecretHints(secretPaths, accounts))
            .take(MAX_SUMMARY_CHARS)
        return RedactedRemoteJobItem(
            jobId = stored.intent.jobId,
            hostId = stored.intent.hostId,
            templateId = stored.intent.templateId,
            status = status,
            stateVersion = version,
            diagnosticSummary = sanitizedSummary,
            canCancel = status !in TERMINAL_STATUSES,
            updatedAt = stored.result?.updatedAt ?: stored.intent.createdAt,
        )
    }

    private fun summarizeWorkspaceRoot(root: String): String {
        val segments: List<String> = root.split('/').filter { seg: String -> seg.isNotEmpty() }
        return when {
            segments.isEmpty() -> "/"
            segments.size <= 2 -> "/${segments.joinToString("/")}"
            else -> "/…/${segments.takeLast(2).joinToString("/")}"
        }
    }

    private fun maskEndpoint(endpoint: String): String {
        val trimmed: String = endpoint.trim()
        if (trimmed.length <= 4) return "***"
        val parts: List<String> = trimmed.split('.')
        if (parts.size == 4 && parts.all { part: String -> part.toIntOrNull() in 0..255 }) {
            return "${parts[0]}.*.*.${parts[3]}"
        }
        return "${trimmed.take(2)}***${trimmed.takeLast(2)}"
    }

    private fun collectSecretHints(): SecretHints {
        val snapshot: TrustedHostStoreSnapshot = hostStore.loadSnapshot()
        val paths: Set<String> = snapshot.entries.values
            .mapNotNull { entry: TrustedHostEntry -> entry.host.sshKeyPath.takeIf { it.isNotBlank() } }
            .toSet()
        val accounts: Set<String> = snapshot.entries.values
            .mapNotNull { entry: TrustedHostEntry -> entry.host.account.takeIf { it.isNotBlank() } }
            .toSet()
        return SecretHints(paths, accounts)
    }

    private fun redactText(raw: String, hints: SecretHints): String {
        var cleaned: String = raw
        hints.secretPaths.forEach { secretPath: String ->
            cleaned = cleaned.replace(secretPath, REDACTED_CREDENTIAL)
        }
        hints.accounts.forEach { account: String ->
            if (account.isNotBlank()) {
                cleaned = cleaned.replace("$account@", "$REDACTED_ACCOUNT@")
            }
        }
        cleaned = SSH_KEY_FLAG_REGEX.replace(cleaned, "-i $REDACTED_CREDENTIAL")
        cleaned = SSH_KEY_FILE_REGEX.replace(cleaned, REDACTED_CREDENTIAL)
        cleaned = TOKEN_KV_REGEX.replace(cleaned, "$1=$REDACTED_CREDENTIAL")
        return cleaned
    }

    private data class SecretHints(
        val secretPaths: Set<String>,
        val accounts: Set<String>,
    )

    companion object {
        val SUPPORTED_TEMPLATES: Set<String> = setOf("GRADLE_BUILD", "SCRIPT_JOB")
        private const val MAX_SUMMARY_CHARS: Int = 240
        private const val REDACTED_CREDENTIAL: String = "[REDACTED_CREDENTIAL]"
        private const val REDACTED_ACCOUNT: String = "[REDACTED_ACCOUNT]"
        private val TERMINAL_STATUSES: Set<JobStatus> = setOf(
            JobStatus.SUCCEEDED,
            JobStatus.FAILED,
            JobStatus.CANCELLED,
            JobStatus.LOST,
            JobStatus.CONFLICT,
        )
        private val HOST_ID_REGEX: Regex = Regex("[A-Za-z0-9_-]{1,64}")
        private val HOST_PIN_REGEX: Regex = Regex("[A-Za-z0-9:+/_=-]{1,256}")
        private val SAFE_TOKEN_REGEX: Regex = Regex("[^\\s`;$\\r\\n\\u0000-\\u001F\\u007F]{1,256}")
        private val SAFE_PATH_REGEX: Regex = Regex("/[^`;$\\r\\n\\u0000-\\u001F\\u007F]{1,512}")
        private val SSH_KEY_FLAG_REGEX: Regex = Regex("(?i)-i\\s+\\S+")
        private val SSH_KEY_FILE_REGEX: Regex = Regex("/[^\\s]+\\.ssh/[^\\s]+")
        private val TOKEN_KV_REGEX: Regex = Regex("(?i)(token|password|passwd|secret|private[_-]?key|ssh[_-]?key)=([^\\s]+)")
    }
}
