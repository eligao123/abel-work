package org.mobileagent.v2.app.execution

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.tool.ToolCategory
import org.mobileagent.v2.app.tool.ToolCallContext
import org.mobileagent.v2.app.tool.ToolCancelHandle
import org.mobileagent.v2.app.tool.ToolErrorCode
import org.mobileagent.v2.app.tool.ToolParamSpec
import org.mobileagent.v2.app.tool.ToolParamType
import org.mobileagent.v2.app.tool.ToolRegistry
import org.mobileagent.v2.app.tool.ToolResult
import org.mobileagent.v2.app.tool.ToolSchema
import org.mobileagent.v2.app.tool.ToolSideEffect
import org.mobileagent.v2.app.tool.ToolSpec
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.security.MessageDigest
import java.util.concurrent.Executors

class ExecutionTools(
    private val policy: ExecutionPolicy,
    private val stateMachine: RemoteJobStateMachine,
    private val store: ExecutionStore,
    private val pty: TermuxPtyAdapter,
    private val transport: TermuxSshTransport?,
    private val templates: Map<String, TaskTemplate>,
    private val hosts: Map<String, ApprovedHostConfig>,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val principalId: String = "app-principal",
    private val hostsProvider: () -> Map<String, ApprovedHostConfig> = { hosts },
) {
    private val sequence: AtomicLong = AtomicLong()
    private val inFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val estopExecutor = Executors.newSingleThreadExecutor { task -> Thread(task, "execution-estop").apply { isDaemon = true } }
    private val extractor: BuildOutputExtractor = BuildOutputExtractor()
    private val listener: () -> Unit = {
        pty.cancelAll()
        transport?.cancelAll()
        inFlight.filterNot { it.startsWith("local-") }.toList().forEach { jobId ->
            estopExecutor.execute { runCatching { stateMachine.cancel(jobId) } }
        }
    }

    init { emergencyStopBus.addListener(listener) }

    fun cancelInFlightRemoteJobs() {
        transport?.cancelAll()
        inFlight.filterNot { it.startsWith("local-") }.toList().forEach { jobId ->
            estopExecutor.execute { runCatching { stateMachine.cancel(jobId) } }
        }
    }

    fun refreshRemoteJobStatus(jobId: String): StructuredExecutionResult? {
        val stored = store.load(jobId) ?: return null
        transport?.registerIntent(stored.intent)
        return stateMachine.query(jobId)
    }

    fun fetchRemoteJobResult(jobId: String): StructuredExecutionResult? {
        val stored = store.load(jobId) ?: return null
        transport?.registerIntent(stored.intent)
        return stateMachine.fetchResult(jobId)
    }

    fun cancelRemoteJob(jobId: String): StructuredExecutionResult? {
        val stored = store.load(jobId) ?: return null
        transport?.registerIntent(stored.intent)
        pty.cancel("local-$jobId")
        return stateMachine.cancel(jobId)
    }

    fun register(registry: ToolRegistry) {
        val params = listOf(
            ToolParamSpec("surface", ToolParamType.ENUM, "Execution surface", true, listOf("LOCAL_TERMUX", "REMOTE_HOST")),
            ToolParamSpec("host_id", ToolParamType.STRING, "Approved host identifier", true),
            ToolParamSpec("workspace_id", ToolParamType.STRING, "Workspace identifier", true),
            ToolParamSpec("cwd", ToolParamType.STRING, "Relative working directory", true),
            ToolParamSpec("template_id", ToolParamType.ENUM, "Reviewed task template", true, listOf("GRADLE_BUILD", "SCRIPT_JOB")),
            ToolParamSpec("arguments", ToolParamType.STRING, "JSON array of allowlisted arguments", false, maxLength = 8192),
            ToolParamSpec("timeout_seconds", ToolParamType.INTEGER, "Task timeout", true, minNumber = 1.0, maxNumber = 86400.0),
            ToolParamSpec("job_id", ToolParamType.STRING, "Existing job identifier", true, maxLength = 64),
        )
        registry.register(ToolSpec("engineering_task_submit", ToolCategory.EXTERNAL_DIAG, "Submit a reviewed engineering task", ToolSideEffect.HIGH_RISK_COMMIT,
            ToolSchema(params.take(7)), defaultTimeoutMs = 90_000, maxOutputChars = 1200)) { args, context, cancel ->
            cancel.throwIfCancelled()
            val surface = ExecutionSurface.valueOf(args.getValue("surface") as String)
            val hostId = args.getValue("host_id") as String
            val workspaceId = args.getValue("workspace_id") as String
            val cwd = args.getValue("cwd") as String
            val templateId = args.getValue("template_id") as String
            val template = templates[templateId] ?: return@register denied("UNKNOWN_TEMPLATE")
            val host = hostsProvider()[hostId] ?: if (surface == ExecutionSurface.LOCAL_TERMUX && hostId == "local") {
                ApprovedHostConfig(
                    hostId = "local",
                    endpoint = "127.0.0.1",
                    port = 22,
                    account = "local",
                    hostKeyPin = "local",
                    workspaces = listOf(WorkspaceRoot(workspaceId, workspaceId)),
                    configVersion = 1L,
                    maxTimeoutSeconds = 1800L,
                    sshKeyPath = "",
                )
            } else {
                return@register denied("UNKNOWN_HOST")
            }
            val rawArgs = parseArgs(args["arguments"] as? String ?: "[]") ?: return@register denied("INVALID_ARGUMENTS")
            val jobId = context.callId.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) } ?: "job-${sequence.incrementAndGet()}"
            val timeout = (args.getValue("timeout_seconds") as Number).toLong()
            val requestDigest = digest(templateId, cwd, rawArgs)
            val intent = ExecutionIntent(jobId, principalId, context.idempotencyKey ?: jobId, requestDigest, surface,
                hostId, host.configVersion, host.endpoint, host.port, workspaceId, cwd, templateId, rawArgs, timeout, Instant.now())
            val prior = store.findByIdempotencyKey(principalId, intent.idempotencyKey)
            if (prior != null) {
                if (prior.intent.requestDigest != requestDigest) return@register denied("IDEMPOTENCY_CONFLICT")
                val priorResult = prior.result
                return@register ToolResult(priorResult != null, "engineering_task_submit", ToolCategory.EXTERNAL_DIAG,
                    priorResult?.summary.orEmpty().take(1200), data = priorResult?.toMap().orEmpty())
            }
            when (val decision = policy.validate(intent)) {
                is PolicyDecision.Rejected -> denied(decision.code)
                is PolicyDecision.Accepted -> {
                    val risk = classifyReviewedArguments(rawArgs)
                    if (risk == ExecutionRisk.DENIED) return@register denied("COMMAND_DENIED")
                    if (risk == ExecutionRisk.HIGH_RISK_COMMIT && context.approvalCredential == null) return@register denied("HIGH_RISK_APPROVAL_REQUIRED")
                    if (surface == ExecutionSurface.REMOTE_HOST) {
                        val remote = transport ?: return@register denied("REMOTE_HOST_NOT_CONFIGURED")
                        remote.registerIntent(intent)
                        inFlight.add(jobId)
                        val result = try { stateMachine.submit(intent) } finally { inFlight.remove(jobId) }
                        ToolResult(result.status in setOf(JobStatus.QUEUED, JobStatus.RUNNING, JobStatus.SUCCEEDED), "engineering_task_submit", ToolCategory.EXTERNAL_DIAG,
                            result.summary.take(1200), data = result.toMap())
                    } else {
                        val handle = "local-$jobId"
                        require(store.saveIntent(intent)) { "execution intent persistence failed" }
                        require(store.saveState(StructuredExecutionResult(jobId, JobStatus.INTENT_PERSISTED, 0, updatedAt = Instant.now()))) { "execution state persistence failed" }
                        inFlight.add(handle)
                        try {
                            val local = pty.execute(handle, listOf(template.executable) + rawArgs, timeoutMillis = timeout * 1000) {
                                cancel.isCancelled() || context.cancelSignal() || emergencyStopBus.isKilled()
                            }
                            val stdout = local.stdout.decodeToString().let { raw -> host.sshKeyPath.takeIf(String::isNotBlank)?.let { raw.replace(it, "[REDACTED_CREDENTIAL_PATH]") } ?: raw }
                            val summary = if (template.kind == TaskTemplateKind.GRADLE_BUILD) extractor.extract(stdout.byteInputStream(), decision.resolvedWorkingDirectory, null)
                                else extractor.summarizeScript(local.exitCode, timeout * 1000, stdout)
                            val output = if (summary is BuildOutputSummary) summary.projection else (summary as ScriptJobSummary).tail
                            val status = when { local.cancelled -> JobStatus.CANCELLED; local.timedOut -> JobStatus.FAILED; local.exitCode == 0 -> JobStatus.SUCCEEDED; else -> JobStatus.FAILED }
                            store.saveState(StructuredExecutionResult(jobId, status, 1, taskExitCode = local.exitCode, summary = output.take(1200), updatedAt = Instant.now()))
                            ToolResult(!local.timedOut && !local.cancelled && local.exitCode == 0, "engineering_task_submit", ToolCategory.EXTERNAL_DIAG,
                                output.take(1200), data = mapOf("job_id" to jobId, "exit_code" to local.exitCode, "timed_out" to local.timedOut, "truncated" to local.truncated),
                                errorCode = if (local.timedOut) ToolErrorCode.TIMEOUT else if (local.cancelled) ToolErrorCode.CANCELLED else null, truncated = local.truncated)
                        } finally { inFlight.remove(handle) }
                    }
                }
            }
        }
        registry.register(ToolSpec("engineering_task_status", ToolCategory.EXTERNAL_DIAG, "Query a persisted engineering task", ToolSideEffect.READ_ONLY,
            ToolSchema(listOf(params.last())), maxOutputChars = 1200)) { a, _, _ -> status(a, false) }
        registry.register(ToolSpec("engineering_task_result", ToolCategory.EXTERNAL_DIAG, "Fetch a bounded engineering task result", ToolSideEffect.READ_ONLY,
            ToolSchema(listOf(params.last())), maxOutputChars = 1200)) { a, _, _ -> status(a, true) }
        registry.register(
            spec = ToolSpec(
                name = "engineering_task_cancel",
                category = ToolCategory.EXTERNAL_DIAG,
                description = "Cancel an engineering task",
                sideEffect = ToolSideEffect.EXTERNAL_NETWORK,
                schema = ToolSchema(listOf(params.last())),
                requiresApproval = false,
            ),
            handler = { args: Map<String, Any?>, context: ToolCallContext, cancelHandle: ToolCancelHandle ->
                context.cancelSignal.invoke()
                cancelHandle.throwIfCancelled()
                val id = args["job_id"] as String
                val localCancelled = pty.cancel("local-$id")
                val result = stateMachine.cancel(id)
                ToolResult(result != null || localCancelled, "engineering_task_cancel", ToolCategory.EXTERNAL_DIAG,
                    result?.summary ?: if (localCancelled) "Cancellation requested" else "Job not found", data = result?.toMap().orEmpty())
            },
        )
    }

    private fun status(args: Map<String, Any?>, result: Boolean): ToolResult {
        val id = args["job_id"] as String
        val stored = store.load(id) ?: return denied("JOB_NOT_FOUND")
        transport?.registerIntent(stored.intent)
        val current = if (result) stateMachine.fetchResult(id) else stateMachine.query(id)
        return ToolResult(current != null, if (result) "engineering_task_result" else "engineering_task_status", ToolCategory.EXTERNAL_DIAG,
            current?.summary.orEmpty().take(1200), data = current?.toMap().orEmpty())
    }
    private fun denied(code: String) = ToolResult(false, "engineering_task_submit", ToolCategory.EXTERNAL_DIAG, "Execution rejected", errorCode = ToolErrorCode.BLOCKED_POLICY, data = mapOf("reason_code" to code))
    private fun parseArgs(value: String): List<String>? = try {
        val source = value.trim()
        require(source.startsWith("[") && source.endsWith("]"))
        val body = source.substring(1, source.length - 1).trim()
        if (body.isEmpty()) emptyList() else body.split(',').map { encoded ->
            val item = encoded.trim()
            require(item.length >= 2 && item.first() == '"' && item.last() == '"')
            item.substring(1, item.length - 1).also { require('"' !in it && '\\' !in it) }
        }.also { list -> require(list.size <= 64 && list.all(ExecutionPolicy::isSafeArgument)) }
    } catch (_: Exception) { null }
    private fun classifyReviewedArguments(arguments: List<String>): ExecutionRisk {
        val joined = arguments.joinToString(" ").lowercase()
        val deniedMarkers = listOf("sudo", "apt install", "apt-get install", "pkg install", "git config", "core.hooks", "hookspath")
        if (deniedMarkers.any(joined::contains)) return ExecutionRisk.DENIED
        val highRiskMarkers = listOf("git push", "git clean", "git reset --hard", "rm ", "delete", "truncate", "--overwrite", "--force")
        if (highRiskMarkers.any(joined::contains)) return ExecutionRisk.HIGH_RISK_COMMIT
        return ExecutionRisk.REVIEWED_JOB
    }
    private fun digest(template: String, cwd: String, args: List<String>): String = MessageDigest.getInstance("SHA-256").digest((listOf(template, cwd) + args).joinToString("\u0000").toByteArray()).joinToString("") { "%02x".format(it) }
    private fun StructuredExecutionResult.toMap(): Map<String, Any?> = mapOf("job_id" to jobId, "status" to status.name, "state_version" to stateVersion,
        "transport_exit_code" to transportExitCode, "task_exit_code" to taskExitCode, "summary" to summary.take(1200))
}
