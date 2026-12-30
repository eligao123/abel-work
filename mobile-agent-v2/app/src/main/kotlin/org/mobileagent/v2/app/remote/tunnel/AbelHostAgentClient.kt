package org.mobileagent.v2.app.remote.tunnel

import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.util.concurrent.atomic.AtomicLong

internal const val AGENT_RUN_ID_PATTERN = "^[a-z0-9_-]{2,48}$"
internal const val AGENT_MAX_PROMPT_BYTES = 16 * 1024
internal const val AGENT_MIN_TIMEOUT_SECS = 15L
internal const val AGENT_MAX_TIMEOUT_SECS = 1800L
internal const val AGENT_EVENT_SUMMARY_MAX_CHARS = 180

private val AGENT_RUN_ID_REGEX = Regex(AGENT_RUN_ID_PATTERN)

internal enum class AbelHostAgentBackend(
    val wire: String,
    val label: String,
) {
    ABEL("abel", "Abel"),
    CLAUDE_CODE("claude_code", "Claude Code"),
    CODEX("codex", "Codex");

    companion object {
        fun fromWire(raw: String?): AbelHostAgentBackend? =
            entries.firstOrNull { it.wire == raw }
    }
}

internal enum class AbelHostAgentRunState(
    val wire: String,
    val isTerminal: Boolean,
    val labelZh: String,
) {
    QUEUED("queued", false, "排队中"),
    RUNNING("running", false, "运行中"),
    COMPLETED("completed", true, "已完成"),
    FAILED("failed", true, "失败"),
    CANCELLED("cancelled", true, "已取消"),
    ESTOP_KILLED("estop_killed", true, "急停终止"),
    TIMED_OUT("timed_out", true, "已超时");

    companion object {
        fun fromWire(raw: String?): AbelHostAgentRunState? =
            entries.firstOrNull { it.wire == raw }
    }
}

internal data class AbelHostAgentUsage(
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val cacheReadTokens: Long = 0L,
    val cacheWriteTokens: Long = 0L,
    val reasoningTokens: Long = 0L,
) {
    val totalTokens: Long
        get() = saturatingAdd(
            saturatingAdd(inputTokens, outputTokens),
            saturatingAdd(saturatingAdd(cacheReadTokens, cacheWriteTokens), reasoningTokens),
        )
}

internal data class AbelHostAgentChangedFile(
    val path: String,
    val status: String,
    val sha256: String? = null,
)

internal data class AbelHostAgentReadBack(
    val statusPorcelain: String,
    val changedFiles: List<AbelHostAgentChangedFile>,
    val evidenceSha256: String,
)

internal data class AbelHostAgentEventSummary(
    val kind: String,
    val summary: String,
    val isError: Boolean = false,
    val toolName: String? = null,
    val callId: String? = null,
    val sessionId: String? = null,
    val usage: AbelHostAgentUsage? = null,
    val detail: String? = null,
)

internal data class AbelHostAgentRunRequest(
    val backend: AbelHostAgentBackend,
    val prompt: String,
    val workspaceDir: String? = null,
    val timeoutSecs: Long? = null,
    val tokenBudgetLimit: Long? = null,
    val runId: String? = null,
)

internal data class AbelHostAgentRunSnapshot(
    val runId: String,
    val backend: String,
    val sessionId: String,
    val workspaceBaseRev: String,
    val worktreePath: String,
    val branchName: String,
    val state: AbelHostAgentRunState,
    val events: List<AbelHostAgentEventSummary>,
    val readback: AbelHostAgentReadBack? = null,
    val usage: AbelHostAgentUsage,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val startedMs: Long,
    val finishedMs: Long? = null,
    val diffPreview: String? = null,
)

/**
 * Strongly typed client for host-side managed CLI `agent.*` RPCs.
 * Wire field names mirror `abel-hostd/src/agent_runner.rs`,
 * `abel-hostd/src/sandbox/readback.rs`, `abel-hostd/src/adapter/mod.rs`,
 * and `abel-hostd/src/rpc.rs` byte-for-byte.
 */
internal class AbelHostAgentClient(
    private val tunnelClient: AbelTunnelClient,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val requestIdPrefix: String = "abel-agent",
) {
    private val requestSequence = AtomicLong(0L)

    fun startRun(
        hostNodeId: String,
        request: AbelHostAgentRunRequest,
    ): AbelHostAgentRunSnapshot {
        val host = requireHost(hostNodeId)
        val prompt = validateAgentPrompt(request.prompt)
        val args = linkedMapOf<String, Any?>(
            "backend" to request.backend.wire,
            "prompt" to prompt,
        )
        request.workspaceDir?.let { raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.any { it.isISOControl() || it == '\u0000' }) {
                throw invalidAgentRequest("工作目录格式无效。")
            }
            args["workspace_dir"] = trimmed
        }
        request.timeoutSecs?.let { timeout ->
            if (timeout !in AGENT_MIN_TIMEOUT_SECS..AGENT_MAX_TIMEOUT_SECS) {
                throw invalidAgentRequest(
                    "超时时间必须在 ${AGENT_MIN_TIMEOUT_SECS}–${AGENT_MAX_TIMEOUT_SECS} 秒之间。",
                )
            }
            args["timeout_secs"] = timeout
        }
        request.tokenBudgetLimit?.let { budget ->
            if (budget <= 0L) {
                throw invalidAgentRequest("Token 预算上限必须大于 0。")
            }
            args["token_budget_limit"] = budget
        }
        val expectedRunId = request.runId?.let { requireRunId(it) }
        if (expectedRunId != null) {
            args["run_id"] = expectedRunId
        }
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.GATED,
            toolId = AbelTunnelProtocol.TOOL_AGENT_RUN,
            args = args,
        )
        val payload = requireOkPayload(response, "托管任务启动响应格式无效")
        val snapshot = parseRunSnapshot(payload, "托管任务启动响应格式无效")
        if (expectedRunId != null && snapshot.runId != expectedRunId) {
            throw invalidAgentRequest("托管任务启动响应与请求编号不匹配。")
        }
        return snapshot
    }

    fun getStatus(
        hostNodeId: String,
        runId: String,
    ): AbelHostAgentRunSnapshot {
        val host = requireHost(hostNodeId)
        val id = requireRunId(runId)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_AGENT_STATUS,
            args = linkedMapOf("run_id" to id),
        )
        val payload = requireOkPayload(response, "托管任务状态响应格式无效")
        val snapshot = parseRunSnapshot(payload, "托管任务状态响应格式无效")
        if (snapshot.runId != id) {
            throw invalidAgentRequest("托管任务状态响应与请求编号不匹配。")
        }
        return snapshot
    }

    fun listRuns(hostNodeId: String): List<AbelHostAgentRunSnapshot> {
        val host = requireHost(hostNodeId)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_AGENT_LIST,
        )
        val payload = requireOkPayload(response, "托管任务列表响应格式无效")
        val rawRuns = payload["runs"] as? List<*>
            ?: throw invalidAgentRequest("托管任务列表响应格式无效")
        return rawRuns.map { raw ->
            val obj = raw as? Map<*, *>
                ?: throw invalidAgentRequest("托管任务列表响应格式无效")
            parseRunSnapshot(obj, "托管任务列表响应格式无效")
        }
    }

    fun cancelRun(
        hostNodeId: String,
        runId: String,
    ): AbelHostAgentRunSnapshot {
        val host = requireHost(hostNodeId)
        val id = requireRunId(runId)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.GATED,
            toolId = AbelTunnelProtocol.TOOL_AGENT_CANCEL,
            args = linkedMapOf("run_id" to id),
        )
        val payload = requireOkPayload(response, "托管任务取消响应格式无效")
        val snapshot = parseRunSnapshot(payload, "托管任务取消响应格式无效")
        if (snapshot.runId != id) {
            throw invalidAgentRequest("托管任务取消响应与请求编号不匹配。")
        }
        return snapshot
    }

    private fun parseRunSnapshot(obj: Map<*, *>, message: String): AbelHostAgentRunSnapshot {
        val runId = requireNonBlankString(obj, "run_id", message)
        if (!isValidAgentRunId(runId)) throw invalidAgentRequest(message)
        val backend = requireNonBlankString(obj, "backend", message)
        val sessionId = requireNonBlankString(obj, "session_id", message)
        val workspaceBaseRev = requireString(obj, "workspace_base_rev", message)
        val worktreePath = requireString(obj, "worktree_path", message)
        val branchName = requireString(obj, "branch_name", message)
        val stateRaw = requireNonBlankString(obj, "state", message)
        val state = AbelHostAgentRunState.fromWire(stateRaw)
            ?: throw invalidAgentRequest(message)
        val rawEvents = obj["events"] as? List<*>
            ?: throw invalidAgentRequest(message)
        val events = rawEvents.map { parseEventSummary(it, message) }
        val readback = if (!obj.containsKey("readback") || obj["readback"] == null) {
            null
        } else {
            parseReadBack(obj["readback"], message)
        }
        val usage = parseUsage(obj["usage"], message)
        val errorCode = optionalString(obj, "error_code", message)
        val errorMessage = optionalString(obj, "error_message", message)
        val startedMs = requireNonNegativeLong(obj, "started_ms", message)
        val finishedMs = optionalNonNegativeLong(obj, "finished_ms", message)
        return AbelHostAgentRunSnapshot(
            runId = runId,
            backend = backend,
            sessionId = sessionId,
            workspaceBaseRev = workspaceBaseRev,
            worktreePath = worktreePath,
            branchName = branchName,
            state = state,
            events = events,
            readback = readback,
            usage = usage,
            errorCode = errorCode,
            errorMessage = errorMessage,
            startedMs = startedMs,
            finishedMs = finishedMs,
            diffPreview = optionalString(obj, "diff_preview", message)?.take(6200),
        )
    }

    private fun parseReadBack(raw: Any?, message: String): AbelHostAgentReadBack {
        val obj = raw as? Map<*, *> ?: throw invalidAgentRequest(message)
        val statusPorcelain = requireString(obj, "status_porcelain", message)
        val rawFiles = obj["changed_files"] as? List<*>
            ?: throw invalidAgentRequest(message)
        val changedFiles = rawFiles.map { item ->
            val fileObj = item as? Map<*, *> ?: throw invalidAgentRequest(message)
            AbelHostAgentChangedFile(
                path = requireString(fileObj, "path", message),
                status = requireString(fileObj, "status", message),
                sha256 = optionalString(fileObj, "sha256", message),
            )
        }
        val evidenceSha256 = requireString(obj, "evidence_sha256", message)
        return AbelHostAgentReadBack(
            statusPorcelain = statusPorcelain,
            changedFiles = changedFiles,
            evidenceSha256 = evidenceSha256,
        )
    }

    private fun parseUsage(raw: Any?, message: String): AbelHostAgentUsage {
        val obj = raw as? Map<*, *> ?: throw invalidAgentRequest(message)
        return AbelHostAgentUsage(
            inputTokens = requireNonNegativeLong(obj, "input_tokens", message),
            outputTokens = requireNonNegativeLong(obj, "output_tokens", message),
            cacheReadTokens = requireNonNegativeLong(obj, "cache_read_tokens", message),
            cacheWriteTokens = requireNonNegativeLong(obj, "cache_write_tokens", message),
            reasoningTokens = requireNonNegativeLong(obj, "reasoning_tokens", message),
        )
    }

    private fun parseEventSummary(raw: Any?, message: String): AbelHostAgentEventSummary {
        val obj = raw as? Map<*, *> ?: throw invalidAgentRequest(message)
        val kind = requireNonBlankString(obj, "kind", message)
        return when (kind) {
            "session_started" -> {
                val sessionId = sanitizeEventText(requireString(obj, "session_id", message))
                AbelHostAgentEventSummary(
                    kind = kind,
                    summary = sanitizeEventText("会话已启动：$sessionId"),
                    sessionId = sessionId,
                )
            }
            "assistant_delta" -> {
                val text = sanitizeEventText(requireString(obj, "text", message))
                AbelHostAgentEventSummary(
                    kind = kind,
                    summary = text.ifEmpty { "输出片段" },
                )
            }
            "tool_call_proposed" -> {
                val toolName = sanitizeEventText(requireString(obj, "tool_name", message))
                val callId = optionalString(obj, "call_id", message)?.let(::sanitizeEventText)
                AbelHostAgentEventSummary(
                    kind = kind,
                    summary = sanitizeEventText("提议调用工具：$toolName"),
                    toolName = toolName,
                    callId = callId,
                )
            }
            "tool_call_result" -> {
                val isError = obj["is_error"] as? Boolean ?: throw invalidAgentRequest(message)
                val callId = optionalString(obj, "call_id", message)?.let(::sanitizeEventText)
                val toolName = optionalString(obj, "tool_name", message)?.let(::sanitizeEventText)
                val label = toolName?.takeIf { it.isNotEmpty() } ?: callId ?: "工具"
                val statusLabel = if (isError) "执行失败" else "执行完成"
                val detail = if (toolName == "verify") {
                    (obj["result"] as? Map<*, *>)?.let { result ->
                        val command = (result["command"] as? String).orEmpty().take(256)
                        val exitCode = result["exit_code"]?.toString()?.take(20) ?: "无"
                        val output = (result["output"] as? String).orEmpty().take(1500)
                        "$command\n退出码 $exitCode\n$output".trim()
                    }
                } else null
                AbelHostAgentEventSummary(
                    kind = kind,
                    summary = sanitizeEventText("$label $statusLabel"),
                    isError = isError,
                    toolName = toolName,
                    callId = callId,
                    detail = detail,
                )
            }
            "usage" -> {
                val usage = parseUsage(obj, message)
                AbelHostAgentEventSummary(
                    kind = kind,
                    summary = "Token 累计：输入 ${usage.inputTokens} / 输出 ${usage.outputTokens}",
                    usage = usage,
                )
            }
            "completed" -> {
                val sessionId = optionalString(obj, "session_id", message)?.let(::sanitizeEventText)
                val resultText = optionalString(obj, "result", message)?.let(::sanitizeEventText)
                val usage = if (!obj.containsKey("usage") || obj["usage"] == null) {
                    null
                } else {
                    parseUsage(obj["usage"], message)
                }
                val summary = if (!resultText.isNullOrEmpty()) {
                    sanitizeEventText("已完成：$resultText")
                } else {
                    "执行已完成"
                }
                AbelHostAgentEventSummary(
                    kind = kind,
                    summary = summary,
                    sessionId = sessionId,
                    usage = usage,
                    detail = optionalString(obj, "result", message)?.take(2048),
                )
            }
            "error" -> {
                val errorText = sanitizeEventText(requireString(obj, "message", message))
                AbelHostAgentEventSummary(
                    kind = kind,
                    summary = sanitizeEventText("错误：${errorText.ifEmpty { "未知错误" }}"),
                    isError = true,
                )
            }
            "raw_ignored" -> AbelHostAgentEventSummary(
                kind = kind,
                summary = "已忽略原始输出",
            )
            else -> throw invalidAgentRequest(message)
        }
    }

    private fun callRpc(
        hostNodeId: String,
        effectTier: EffectTier,
        toolId: String,
        args: Map<String, Any?> = emptyMap(),
    ): AbelRpcResponse {
        selectHost(hostNodeId)
        return tunnelClient.call(
            AbelRpcRequest(
                requestId = nextRequestId(effectTier.wire),
                effectTier = effectTier,
                toolId = toolId,
                args = args,
            ),
        )
    }

    private fun selectHost(hostNodeId: String) {
        if (tunnelClient.activeHostNodeId() != hostNodeId) {
            tunnelClient.connectPairedHost(hostNodeId)
        }
    }

    private fun requireHost(hostNodeId: String): String {
        val host = hostNodeId.trim()
        if (host.isEmpty()) throw invalidAgentRequest("请先连接已配对的电脑主机。")
        return host
    }

    private fun requireRunId(raw: String): String {
        if (!isValidAgentRunId(raw)) {
            throw invalidAgentRequest("托管任务编号无效（需匹配 $AGENT_RUN_ID_PATTERN）。")
        }
        return raw
    }

    private fun requireOkPayload(response: AbelRpcResponse, invalidMessage: String): Map<String, Any?> {
        if (!response.ok || response.status != AbelRpcStatus.OK) {
            val code = errorCodeOf(response)
            throw AbelTunnelException(code, agentFriendlyMessage(code))
        }
        return response.payloadObject() ?: throw invalidAgentRequest(invalidMessage)
    }

    private fun errorCodeOf(response: AbelRpcResponse): String {
        val raw = response.errorCode?.trim()
        if (!raw.isNullOrEmpty()) return raw
        return when (response.status) {
            AbelRpcStatus.CANCELLED -> AbelTunnelErrors.CANCELLED
            AbelRpcStatus.ESTOP_TRIGGERED -> AbelTunnelErrors.ESTOP_TRIGGERED
            else -> AbelTunnelErrors.INVALID_REQUEST
        }
    }

    private fun nextRequestId(operation: String): String =
        "$requestIdPrefix-$operation-${nowMs()}-${requestSequence.incrementAndGet()}"
}

internal fun isValidAgentRunId(raw: String): Boolean =
    raw.isNotEmpty() && AGENT_RUN_ID_REGEX.matches(raw)

internal fun validateAgentPrompt(raw: String): String {
    if (raw.contains('\u0000')) {
        throw invalidAgentRequest("任务提示词不能包含空字符。")
    }
    if (raw.trim().isEmpty()) {
        throw invalidAgentRequest("任务提示词不能为空。")
    }
    if (raw.toByteArray(Charsets.UTF_8).size > AGENT_MAX_PROMPT_BYTES) {
        throw invalidAgentRequest("任务提示词超出 ${AGENT_MAX_PROMPT_BYTES} 字节上限。")
    }
    return raw
}

internal fun agentFriendlyMessage(errorCode: String): String = when (errorCode) {
    AbelAgentErrors.AGENT_UNAVAILABLE -> "主机上的隔离沙箱 CLI 执行器尚未启用，暂时无法运行托管任务。"
    AbelAgentErrors.AGENT_INVALID_REQUEST -> "托管任务请求内容无效，请检查提示词、参数和运行编号后重试。"
    AbelAgentErrors.AGENT_DENIED -> "主机拒绝了本次托管任务，请确认工作目录在允许范围内。"
    AbelAgentErrors.AGENT_NOT_FOUND -> "主机上没有找到这个托管任务记录。"
    AbelAgentErrors.AGENT_LIMIT_EXCEEDED -> "主机同时运行的托管任务已达上限，请等待现有任务完成后再试。"
    AbelAgentErrors.AGENT_INTERNAL_ERROR -> "主机处理托管任务时出现异常，请稍后重试。"
    AbelTunnelErrors.ESTOP_TRIGGERED -> "已触发紧急停止，托管任务已被拒绝或终止。"
    else -> AbelTunnelErrorPolicy.friendlyMessage(errorCode)
}

internal fun sanitizeEventText(raw: String, maxChars: Int = AGENT_EVENT_SUMMARY_MAX_CHARS): String {
    val cleaned = buildString(raw.length.coerceAtMost(maxChars)) {
        for (ch in raw) {
            if (length >= maxChars) break
            append(if (ch.isISOControl()) ' ' else ch)
        }
    }
    return cleaned.trim()
}

private fun invalidAgentRequest(message: String): AbelTunnelException =
    AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, message)

private fun requireString(obj: Map<*, *>, key: String, message: String): String =
    obj[key] as? String ?: throw invalidAgentRequest(message)

private fun requireNonBlankString(obj: Map<*, *>, key: String, message: String): String {
    val value = requireString(obj, key, message)
    if (value.isBlank()) throw invalidAgentRequest(message)
    return value
}

private fun optionalString(obj: Map<*, *>, key: String, message: String): String? {
    if (!obj.containsKey(key) || obj[key] == null) return null
    return obj[key] as? String ?: throw invalidAgentRequest(message)
}

private fun requireNonNegativeLong(obj: Map<*, *>, key: String, message: String): Long {
    val value = agentLong(obj[key]) ?: throw invalidAgentRequest(message)
    if (value < 0L) throw invalidAgentRequest(message)
    return value
}

private fun optionalNonNegativeLong(obj: Map<*, *>, key: String, message: String): Long? {
    if (!obj.containsKey(key) || obj[key] == null) return null
    val value = agentLong(obj[key]) ?: throw invalidAgentRequest(message)
    if (value < 0L) throw invalidAgentRequest(message)
    return value
}

private fun agentLong(value: Any?): Long? = when (value) {
    is JsonNumber -> value.asLongOrNull()
    is Byte -> value.toLong()
    is Short -> value.toLong()
    is Int -> value.toLong()
    is Long -> value
    else -> null
}

private fun saturatingAdd(a: Long, b: Long): Long {
    val sum = a + b
    return if (((a xor sum) and (b xor sum)) < 0L) Long.MAX_VALUE else sum
}
