package org.mobileagent.v2.app.execution

import java.time.Instant

enum class ExecutionSurface { LOCAL_TERMUX, REMOTE_HOST }
enum class TaskTemplateKind { GRADLE_BUILD, SCRIPT_JOB }
enum class ExecutionRisk { READ_ONLY, REVIEWED_JOB, HIGH_RISK_COMMIT, DENIED }
enum class JobStatus {
    INTENT_PERSISTED, SUBMIT_UNKNOWN, QUEUED, RUNNING, CANCELLING,
    DISCONNECTED, STOP_REQUESTED_UNCONFIRMED, SUCCEEDED, FAILED, CANCELLED, LOST, CONFLICT
}

data class WorkspaceRoot(val workspaceId: String, val root: String)

data class ApprovedHostConfig(
    val hostId: String,
    val endpoint: String,
    val port: Int,
    val account: String,
    val hostKeyPin: String,
    val workspaces: List<WorkspaceRoot>,
    val configVersion: Long,
    val maxTimeoutSeconds: Long,
    val sshKeyPath: String,
) {
    fun workspaceRoot(workspaceId: String): String? = workspaces.firstOrNull { it.workspaceId == workspaceId }?.root
}

data class TaskTemplate(
    val id: String,
    val kind: TaskTemplateKind,
    val executable: String,
    val allowedArguments: Set<String> = emptySet(),
    val maxRuntimeSeconds: Long,
)

data class ExecutionIntent(
    val jobId: String,
    val principalId: String,
    val idempotencyKey: String,
    val requestDigest: String,
    val surface: ExecutionSurface,
    val hostId: String,
    val configVersion: Long,
    val endpoint: String,
    val port: Int,
    val workspaceId: String,
    val relativeWorkingDirectory: String,
    val templateId: String,
    val arguments: List<String>,
    val timeoutSeconds: Long,
    val createdAt: Instant,
)

data class StructuredExecutionResult(
    val jobId: String,
    val status: JobStatus,
    val stateVersion: Long,
    val transportExitCode: Int? = null,
    val taskExitCode: Int? = null,
    val summary: String = "",
    val leaseExpiresAtEpochMillis: Long = 0,
    val updatedAt: Instant,
)

fun interface ExecutionClock { fun now(): Instant }
fun interface ExecutionScheduler { fun schedule(delayMillis: Long, action: () -> Unit): CancelHandle }
fun interface CancelHandle { fun cancel() }

interface PtySshTransport {
    fun send(argv: List<String>, stdin: ByteArray = byteArrayOf()): TransportReceipt
    fun close(jobId: String)
}

data class TransportReceipt(val connected: Boolean, val exitCode: Int?, val response: ByteArray = byteArrayOf())

interface ExecutionStore {
    fun findByIdempotencyKey(principalId: String, key: String): StoredExecution?
    fun saveIntent(intent: ExecutionIntent): Boolean
    fun saveState(result: StructuredExecutionResult): Boolean
    fun load(jobId: String): StoredExecution?
}

fun interface WorkspacePathInspector {
    /** Returns the resolved path only when every existing component remains beneath the configured root. */
    fun resolveWithoutEscape(root: String, relativePath: String): String?
}

data class StoredExecution(val intent: ExecutionIntent, val result: StructuredExecutionResult?)
