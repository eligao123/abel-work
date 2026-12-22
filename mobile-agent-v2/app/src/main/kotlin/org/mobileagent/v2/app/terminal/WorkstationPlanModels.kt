package org.mobileagent.v2.app.terminal

import org.mobileagent.v2.app.ui.timeline.ExecutionTraceArchive
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEngine
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEvent
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class PlanTodoStatus(val wire: String, val icon: String, val label: String) {
    PENDING("pending", "○", "待执行"),
    IN_PROGRESS("in_progress", "●", "进行中"),
    DONE("done", "✓", "已完成"),
    FAILED("failed", "✗", "失败"),
    SKIPPED("skipped", "–", "已跳过");

    companion object {
        fun parse(raw: String?): PlanTodoStatus = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "in_progress", "running", "active" -> IN_PROGRESS
            "done", "completed", "complete", "finished" -> DONE
            "failed", "error" -> FAILED
            "skipped", "skip" -> SKIPPED
            else -> PENDING
        }
    }
}

data class PlanTodoItem(
    val id: String,
    val title: String,
    val status: PlanTodoStatus = PlanTodoStatus.PENDING,
    val note: String? = null,
)

data class WorkstationProjectPlan(
    val planId: String,
    val title: String,
    val projectDir: String,
    val summary: String,
    val plannedFiles: List<String> = emptyList(),
    val verificationCommand: String? = null,
    val todos: List<PlanTodoItem> = emptyList(),
    val runtimeNotice: String? = null,
    val executionTarget: String = ProjectExecutionTarget.LOCAL_DEVICE_ID,
) {
    fun withTodoUpdated(todoId: String, status: PlanTodoStatus, note: String? = null): WorkstationProjectPlan {
        val targetId = todoId.trim()
        if (targetId.isEmpty()) return this
        var updated = false
        val next = todos.map { item ->
            if (item.id == targetId || item.title.equals(targetId, ignoreCase = true)) {
                updated = true
                item.copy(status = status, note = note?.trim()?.takeIf { it.isNotEmpty() } ?: item.note)
            } else if (status == PlanTodoStatus.IN_PROGRESS && item.status == PlanTodoStatus.IN_PROGRESS) {
                item.copy(status = PlanTodoStatus.DONE)
            } else {
                item
            }
        }
        return if (updated) copy(todos = next) else this
    }

    fun markRemainingOnCompletion(): WorkstationProjectPlan = copy(
        todos = todos.map { item ->
            if (item.status == PlanTodoStatus.IN_PROGRESS) item.copy(status = PlanTodoStatus.DONE) else item
        },
    )

    fun completedCount(): Int = todos.count { it.status == PlanTodoStatus.DONE }

    fun toPromptSummary(): String = buildString {
        appendLine("APPROVED_PROJECT_PLAN:")
        appendLine("TITLE: $title")
        appendLine("PROJECT_DIR: $projectDir")
        if (summary.isNotBlank()) appendLine("SUMMARY: $summary")
        if (plannedFiles.isNotEmpty()) appendLine("PLANNED_FILES: ${plannedFiles.joinToString(", ")}")
        if (!verificationCommand.isNullOrBlank()) appendLine("VERIFICATION_COMMAND: $verificationCommand")
        appendLine("TODOS:")
        for (item in todos) {
            append("- [").append(item.id).append("] (").append(item.status.wire).append(") ").appendLine(item.title)
        }
    }.trim()

    companion object {
        fun sanitizeProjectDir(raw: String?, fallbackGoal: String): String {
            val cleaned = raw?.trim()
                ?.replace('\\', '/')
                ?.trim('/')
                ?.split('/')
                ?.filter { it.isNotBlank() && it != "." && it != ".." }
                ?.joinToString("/")
                .orEmpty()
            if (cleaned.isNotEmpty() && !WorkstationPolicyGate.isSensitivePath(cleaned)) {
                return if (cleaned.startsWith("projects/")) cleaned else "projects/$cleaned"
            }
            val asciiSlug = fallbackGoal.lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(28)
                .ifBlank { "mars-proj-${UUID.randomUUID().toString().take(6)}" }
            return "projects/$asciiSlug"
        }
    }
}

enum class PlanCardPhase(val label: String) {
    PLANNING("规划中"),
    AWAITING_APPROVAL("待批准"),
    RUNNING("执行中"),
    WAITING_L2("待审批"),
    PENDING_REVIEW("待验收"),
    COMPLETED("已完成"),
    CANCELLED("已取消"),
    FAILED("未完成");

    internal val executionFinished: Boolean
        get() = when (this) {
            PENDING_REVIEW, COMPLETED, CANCELLED, FAILED -> true
            else -> false
        }
}

internal object TimelineFailureCopy {
    const val SEMANTIC_CODE = "SEMANTIC_RESPONSE_INVALID"
    const val SEMANTIC_MESSAGE = "刚刚理解指令时出了点小状况，请重试或换种说法。"

    private val formatError = Regex(
        """\b(PROTOCOL_ERROR|INVALID_JSON|INVALID_FIELD|EMPTY_MODEL_OUTPUT)\b|JSON\s*(解析|格式)|格式异常""",
        RegexOption.IGNORE_CASE,
    )
    private val connectionError = Regex(
        """\bIO_FAILED\b|IOException|连接失败|网络异常""",
        RegexOption.IGNORE_CASE,
    )
    private val stackFrame = Regex("""(?m)^\s*(?:Caused by:|at [\w.$]+\([^\r\n]*\))""")

    fun semantic(reasonCode: String): String? = SEMANTIC_MESSAGE.takeIf { reasonCode == SEMANTIC_CODE }

    fun historicalSemantic(text: String): Boolean =
        text == "语义路由结果无效，任务未派发。" ||
            text == "云端返回的语义路由结果无效，请重试。" ||
            text.startsWith(SEMANTIC_CODE)

    fun workstation(detail: String): String = when {
        "轮次上限" in detail || "超过最大" in detail && "轮次" in detail ->
            "任务达到最大执行轮次，已安全停止。"
        "停滞熔断" in detail || "STALL_CIRCUIT_BREAKER" in detail ->
            "任务多次遇到重复错误，已安全停止。"
        "预算熔断" in detail -> "任务达到本次资源预算，已安全停止。"
        "超时" in detail || "TimeoutException" in detail -> "等待模型响应超时，已安全停止。"
        formatError.containsMatchIn(detail) -> "模型返回格式异常，已安全停止。"
        connectionError.containsMatchIn(detail) -> "暂时无法连接模型服务，已安全停止。"
        "无法启动" in detail -> "工作站任务暂时无法启动。"
        else -> "工作站任务遇到异常，已安全停止。"
    }

    fun deliverySummary(summary: String): String = when {
        summary.startsWith("任务因熔断提前停止") || summary.startsWith("模型调用异常") ||
            formatError.containsMatchIn(summary) || connectionError.containsMatchIn(summary) || stackFrame.containsMatchIn(summary) ||
            listOf("预算熔断", "停滞熔断", "轮次上限", "请求超时").any { it in summary } -> workstation(summary)
        else -> summary
    }

    fun deliveryVerification(note: String?): String? = note?.let {
        if (formatError.containsMatchIn(it) || connectionError.containsMatchIn(it) || stackFrame.containsMatchIn(it)) {
            "验证未能完成。"
        } else it
    }
}

internal data class SemanticRouteRetry(val input: String) {
    fun encode(): String = StrictJsonCodec.encode(mapOf("type" to "semantic_route_retry", "input" to input))

    companion object {
        private val codec = StrictJsonCodec()

        fun decode(raw: String?): SemanticRouteRetry? = runCatching {
            val map = codec.parseObject(requireNotNull(raw))
            if (map["type"] != "semantic_route_retry") return@runCatching null
            (map["input"] as? String)?.takeIf(String::isNotBlank)?.let(::SemanticRouteRetry)
        }.getOrNull()
    }
}

internal enum class TimelineRetryState(val label: String) {
    READY("重试"),
    STARTING("重试中…"),
    SUBMITTED("已提交重试"),
}

internal class TimelineRetryAttempts {
    private val states = ConcurrentHashMap<String, TimelineRetryState>()

    fun state(messageId: String): TimelineRetryState = states[messageId] ?: TimelineRetryState.READY

    fun begin(messageId: String): Boolean = states.putIfAbsent(messageId, TimelineRetryState.STARTING) == null

    fun finish(messageId: String, submitted: Boolean) {
        if (submitted) states.replace(messageId, TimelineRetryState.STARTING, TimelineRetryState.SUBMITTED)
        else states.remove(messageId, TimelineRetryState.STARTING)
    }
}

data class WorkstationPlanCardPayload(
    val runId: String,
    val phase: PlanCardPhase,
    val statusLine: String,
    val plan: WorkstationProjectPlan?,
    val round: Int = 0,
    val maxRounds: Int = 0,
    val activeTool: String = "",
    val totalTokensUsed: Long = 0L,
    val retryAvailable: Boolean = false,
    val traceV1: List<ExecutionTraceEvent>? = null,
) {
    fun displayStatus(): String =
        if (phase == PlanCardPhase.FAILED) TimelineFailureCopy.workstation(statusLine) else statusLine

    internal fun withRetryAvailability(requestMatches: Boolean, reviewPending: Boolean, hasSnapshot: Boolean) = copy(
        retryAvailable = phase == PlanCardPhase.FAILED && requestMatches && !reviewPending && !hasSnapshot,
    )

    fun encode(): String = StrictJsonCodec.encode(
        buildMap {
            put("type", "workstation_plan_card")
            put("runId", runId)
            put("phase", phase.name)
            put("statusLine", statusLine)
            put("round", round)
            put("maxRounds", maxRounds)
            put("activeTool", activeTool)
            put("totalTokensUsed", totalTokensUsed)
            if (retryAvailable) put("retryAvailable", true)
            traceV1?.let { put(ExecutionTraceArchive.KEY, ExecutionTraceArchive.fields(it)) }
            if (plan != null) {
                put("planId", plan.planId)
                put("title", plan.title)
                put("projectDir", plan.projectDir)
                put("summary", plan.summary)
                put("plannedFiles", plan.plannedFiles)
                plan.verificationCommand?.let { put("verificationCommand", it) }
                plan.runtimeNotice?.let { put("runtimeNotice", it) }
                put("executionTarget", plan.executionTarget)
                put(
                    "todos",
                    plan.todos.map { todo ->
                        buildMap {
                            put("id", todo.id)
                            put("title", todo.title)
                            put("status", todo.status.wire)
                            todo.note?.let { put("note", it) }
                        }
                    },
                )
            }
        },
    )

    companion object {
        private val codec = StrictJsonCodec()

        fun decode(raw: String?, projectionRunId: String? = null): WorkstationPlanCardPayload? = runCatching {
            val map = codec.parseObject(requireNotNull(raw))
            if (map["type"] != "workstation_plan_card") return@runCatching null
            val runId = projectionRunId ?: (map["runId"] as? String) ?: return@runCatching null
            val phase = PlanCardPhase.entries.firstOrNull { it.name == map["phase"] } ?: PlanCardPhase.PLANNING
            val statusLine = (map["statusLine"] as? String).orEmpty()
            val round = (map["round"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull()?.toInt() ?: 0
            val maxRounds = (map["maxRounds"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull()?.toInt() ?: 0
            val activeTool = (map["activeTool"] as? String).orEmpty()
            val totalTokensUsed = (map["totalTokensUsed"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull() ?: 0L
            val planTitle = map["title"] as? String
            val plan = if (planTitle != null) {
                val rawTodos = (map["todos"] as? List<*>).orEmpty().mapIndexedNotNull { index, item ->
                    val obj = item as? Map<*, *> ?: return@mapIndexedNotNull null
                    val title = (obj["title"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapIndexedNotNull null
                    val id = (obj["id"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "${index + 1}"
                    val status = PlanTodoStatus.parse(obj["status"] as? String)
                    val note = (obj["note"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    PlanTodoItem(id = id, title = title, status = status, note = note)
                }
                WorkstationProjectPlan(
                    planId = (map["planId"] as? String).orEmpty().ifBlank { "plan-$runId" },
                    title = planTitle,
                    projectDir = (map["projectDir"] as? String).orEmpty(),
                    summary = (map["summary"] as? String).orEmpty(),
                    plannedFiles = (map["plannedFiles"] as? List<*>).orEmpty().mapNotNull { it as? String },
                    verificationCommand = map["verificationCommand"] as? String,
                    todos = rawTodos,
                    runtimeNotice = map["runtimeNotice"] as? String,
                    executionTarget = (map["executionTarget"] as? String).orEmpty()
                        .ifBlank { ProjectExecutionTarget.LOCAL_DEVICE_ID },
                )
            } else null
            WorkstationPlanCardPayload(
                runId = runId,
                phase = phase,
                statusLine = statusLine,
                plan = plan,
                round = round,
                maxRounds = maxRounds,
                activeTool = activeTool,
                totalTokensUsed = totalTokensUsed,
                retryAvailable = map["retryAvailable"] == true,
                traceV1 = ExecutionTraceArchive.read(map[ExecutionTraceArchive.KEY], runId, ExecutionTraceEngine.WORKSTATION),
            )
        }.getOrNull()
    }
}

data class DeliveryFileEntry(
    val relativePath: String,
    val isNewFile: Boolean,
    val addedLines: Int,
    val removedLines: Int,
    val previewText: String? = null,
    val sizeBytes: Long? = null,
    val sha256: String? = null,
    val previewBlocked: Boolean = false,
    val previewRedacted: Boolean = false,
    val previewTruncated: Boolean = false,
)

data class WorkstationDeliveryCardPayload(
    val runId: String,
    val projectDir: String?,
    val summary: String,
    val verificationNote: String?,
    val files: List<DeliveryFileEntry>,
    val status: ReviewDecisionStatus,
    val exportedPath: String? = null,
    val executionTarget: String = ProjectExecutionTarget.LOCAL_DEVICE_ID,
) {
    fun encode(): String = StrictJsonCodec.encode(
        buildMap {
            put("type", "workstation_delivery_card")
            put("runId", runId)
            projectDir?.let { put("projectDir", it) }
            put("summary", summary)
            verificationNote?.let { put("verificationNote", it) }
            put("status", status.name)
            exportedPath?.let { put("exportedPath", it) }
            put("executionTarget", executionTarget)
            put(
                "files",
                files.map { f ->
                    mapOf(
                        "path" to f.relativePath,
                        "isNew" to f.isNewFile,
                        "added" to f.addedLines,
                        "removed" to f.removedLines,
                    ) + buildMap<String, Any> {
                        f.previewText?.let { put("preview", it) }
                        f.sizeBytes?.let { put("size_bytes", it) }
                        f.sha256?.let { put("sha256", it) }
                        if (f.previewBlocked) put("blocked", true)
                        if (f.previewRedacted) put("redacted", true)
                        if (f.previewTruncated) put("truncated", true)
                    }
                },
            )
        },
    )

    companion object {
        private val codec = StrictJsonCodec()

        fun decode(raw: String?): WorkstationDeliveryCardPayload? = runCatching {
            val map = codec.parseObject(requireNotNull(raw))
            if (map["type"] != "workstation_delivery_card") return@runCatching null
            val runId = map["runId"] as? String ?: return@runCatching null
            val summary = (map["summary"] as? String).orEmpty()
            val status = ReviewDecisionStatus.entries.firstOrNull { it.name == map["status"] }
                ?: ReviewDecisionStatus.PENDING
            val files = (map["files"] as? List<*>).orEmpty().mapNotNull { entry ->
                val obj = entry as? Map<*, *> ?: return@mapNotNull null
                val path = obj["path"] as? String ?: return@mapNotNull null
                val isNew = obj["isNew"] as? Boolean ?: false
                val added = (obj["added"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull()?.toInt() ?: 0
                val removed = (obj["removed"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull()?.toInt() ?: 0
                DeliveryFileEntry(path, isNew, added, removed,
                    previewText = obj["preview"] as? String,
                    sizeBytes = (obj["size_bytes"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull(),
                    sha256 = obj["sha256"] as? String,
                    previewBlocked = obj["blocked"] == true,
                    previewRedacted = obj["redacted"] == true,
                    previewTruncated = obj["truncated"] == true,
                )
            }
            WorkstationDeliveryCardPayload(
                runId = runId,
                projectDir = map["projectDir"] as? String,
                summary = summary,
                verificationNote = map["verificationNote"] as? String,
                files = files,
                status = status,
                exportedPath = map["exportedPath"] as? String,
                executionTarget = (map["executionTarget"] as? String).orEmpty()
                    .ifBlank { ProjectExecutionTarget.LOCAL_DEVICE_ID },
            )
        }.getOrNull()
    }
}

data class WorkstationChatL2CardPayload(
    val runId: String,
    val approvalId: String,
    val toolName: String,
    val summary: String,
    val detail: String,
    val targetDisplay: String,
    val resolution: String? = null,
) {
    fun encode(): String = StrictJsonCodec.encode(
        buildMap {
            put("type", "workstation_l2_card")
            put("runId", runId)
            put("approvalId", approvalId)
            put("toolName", toolName)
            put("summary", summary)
            put("detail", detail)
            put("targetDisplay", targetDisplay)
            resolution?.let { put("resolution", it) }
        },
    )

    companion object {
        private val codec = StrictJsonCodec()

        fun decode(raw: String?): WorkstationChatL2CardPayload? = runCatching {
            val map = codec.parseObject(requireNotNull(raw))
            if (map["type"] != "workstation_l2_card") return@runCatching null
            WorkstationChatL2CardPayload(
                runId = map["runId"] as? String ?: return@runCatching null,
                approvalId = map["approvalId"] as? String ?: return@runCatching null,
                toolName = (map["toolName"] as? String).orEmpty(),
                summary = (map["summary"] as? String).orEmpty(),
                detail = (map["detail"] as? String).orEmpty(),
                targetDisplay = (map["targetDisplay"] as? String).orEmpty(),
                resolution = map["resolution"] as? String,
            )
        }.getOrNull()
    }
}
