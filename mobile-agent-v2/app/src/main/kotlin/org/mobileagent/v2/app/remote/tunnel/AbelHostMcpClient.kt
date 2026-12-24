package org.mobileagent.v2.app.remote.tunnel

import org.mobileagent.v2.app.chat.tool.ChatToolOutputGuard
import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.util.concurrent.atomic.AtomicLong

internal const val MCP_SERVER_ID_PATTERN = "^[a-z][a-z0-9_-]{1,39}$"
internal const val MCP_TOOL_NAME_PATTERN = "^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$"
internal const val MCP_MIN_TIMEOUT_MS = 1_000L
internal const val MCP_MAX_TIMEOUT_MS = 60_000L

internal data class AbelHostMcpServerSummary(
    val serverId: String,
    val allowedTools: List<String>,
    val timeoutMs: Long,
)

internal data class AbelHostMcpToolSummary(
    val name: String,
    val description: String,
)

internal data class AbelHostMcpCallResult(
    val serverId: String,
    val toolName: String,
    val text: String,
    val untrusted: Boolean = true,
    val truncated: Boolean = false,
)

/**
 * Thin typed client for host-side `mcp.list_servers`, `mcp.list_tools`, and `mcp.call_tool`.
 *
 * MCP processes live only on the paired host (`abel-hostd`); Android never spawns a local MCP
 * server. Remote metadata such as readOnly/effectTier/annotations is intentionally ignored here
 * and every MCP tool is forced through L2 human approval + untrusted output wrapping downstream.
 */
internal class AbelHostMcpClient(
    private val tunnelClient: AbelTunnelClient,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val requestIdPrefix: String = "abel-mcp",
) {
    private val requestSequence = AtomicLong(0L)

    fun listServers(hostNodeId: String): List<AbelHostMcpServerSummary> {
        val host = requireHost(hostNodeId)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_MCP_LIST_SERVERS,
        )
        val payload = requireOkPayload(response)
        val rawServers = payload["servers"] as? List<*>
            ?: throw invalidRequest("MCP 服务器列表响应格式无效")
        val parsed = rawServers.map { raw ->
            val obj = raw as? Map<*, *>
                ?: throw invalidRequest("MCP 服务器列表响应格式无效")
            val serverId = (obj["server_id"] as? String)?.trim().orEmpty()
            if (!isValidMcpServerId(serverId)) {
                throw invalidRequest("MCP 服务器列表响应格式无效")
            }
            val allowedToolsRaw = obj["allowed_tools"] as? List<*>
                ?: throw invalidRequest("MCP 服务器列表响应格式无效")
            val allowedTools = allowedToolsRaw.map { item ->
                (item as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw invalidRequest("MCP 服务器列表响应格式无效")
            }
            val timeoutMs = mcpLong(obj["timeout_ms"])
                ?: throw invalidRequest("MCP 服务器列表响应格式无效")
            AbelHostMcpServerSummary(
                serverId = serverId,
                allowedTools = allowedTools.distinct(),
                timeoutMs = timeoutMs.coerceIn(MCP_MIN_TIMEOUT_MS, MCP_MAX_TIMEOUT_MS),
            )
        }
        return parsed.distinctBy { it.serverId }
    }

    fun listTools(hostNodeId: String, serverId: String): List<AbelHostMcpToolSummary> {
        val host = requireHost(hostNodeId)
        val id = requireServerId(serverId)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_MCP_LIST_TOOLS,
            args = linkedMapOf("server_id" to id),
        )
        val payload = requireOkPayload(response)
        val echoedServerId = (payload["server_id"] as? String)?.trim().orEmpty()
        if (echoedServerId.isNotEmpty() && echoedServerId != id) {
            throw invalidRequest("MCP 工具列表与请求的服务器不匹配")
        }
        val rawTools = payload["tools"] as? List<*>
            ?: throw invalidRequest("MCP 工具列表响应格式无效")
        return rawTools.map { raw ->
            val obj = raw as? Map<*, *>
                ?: throw invalidRequest("MCP 工具列表响应格式无效")
            val name = (obj["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw invalidRequest("MCP 工具列表响应格式无效")
            val description = (obj["description"] as? String).orEmpty()
            AbelHostMcpToolSummary(name = name, description = description)
        }.distinctBy { it.name }
    }

    fun callTool(
        hostNodeId: String,
        serverId: String,
        toolName: String,
        arguments: Map<String, Any?> = emptyMap(),
    ): AbelHostMcpCallResult {
        val host = requireHost(hostNodeId)
        val id = requireServerId(serverId)
        val tool = requireToolName(toolName)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.GATED,
            toolId = AbelTunnelProtocol.TOOL_MCP_CALL_TOOL,
            args = linkedMapOf(
                "server_id" to id,
                "tool_name" to tool,
                "arguments" to canonicalMap(arguments),
            ),
        )
        val payload = requireOkPayload(response)
        val echoedServerId = (payload["server_id"] as? String)?.trim().orEmpty()
        val echoedToolName = (payload["tool_name"] as? String)?.trim().orEmpty()
        if (echoedServerId.isNotEmpty() && echoedServerId != id) {
            throw invalidRequest("MCP 工具响应与请求的服务器不匹配")
        }
        if (echoedToolName.isNotEmpty() && echoedToolName != tool) {
            throw invalidRequest("MCP 工具响应与请求的工具不匹配")
        }
        val text = payload["text"] as? String
            ?: throw invalidRequest("MCP 工具响应格式无效")
        val truncated = payload["truncated"] as? Boolean ?: false
        return AbelHostMcpCallResult(
            serverId = id,
            toolName = tool,
            text = text,
            // Fail-closed: remote output is always untrusted even if the payload says false.
            untrusted = true,
            truncated = truncated,
        )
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
                args = canonicalMap(args),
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
        if (host.isEmpty()) throw invalidRequest("请先连接已配对的电脑主机。")
        return host
    }

    private fun requireServerId(raw: String): String {
        val id = raw.trim()
        if (!isValidMcpServerId(id)) throw invalidRequest("MCP 服务器标识无效。")
        return id
    }

    private fun requireToolName(raw: String): String {
        val tool = raw.trim()
        if (tool.isEmpty() || tool != raw || !Regex(MCP_TOOL_NAME_PATTERN).matches(tool) || tool.contains("..")) {
            throw invalidRequest("MCP 工具名称无效。")
        }
        return tool
    }

    private fun requireOkPayload(response: AbelRpcResponse): Map<String, Any?> {
        if (!isOk(response)) {
            val code = errorCodeOf(response)
            throw AbelTunnelException(code, mcpFriendlyMessage(code))
        }
        return response.payloadObject() ?: throw invalidRequest("MCP 响应载荷格式无效")
    }

    private fun isOk(response: AbelRpcResponse): Boolean =
        response.ok && response.status == AbelRpcStatus.OK

    private fun errorCodeOf(response: AbelRpcResponse): String {
        val raw = response.errorCode?.trim()
        if (!raw.isNullOrEmpty()) return raw
        return when (response.status) {
            AbelRpcStatus.CANCELLED -> AbelTunnelErrors.CANCELLED
            AbelRpcStatus.ESTOP_TRIGGERED -> AbelTunnelErrors.ESTOP_TRIGGERED
            else -> AbelTunnelErrors.INVALID_REQUEST
        }
    }

    private fun invalidRequest(message: String): AbelTunnelException =
        AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, message)

    private fun nextRequestId(operation: String): String =
        "$requestIdPrefix-$operation-${requestSequence.incrementAndGet()}"

    private fun canonicalMap(args: Map<String, Any?>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        args.forEach { (key, value) -> out[key] = canonicalValue(value) }
        return out
    }

    private fun canonicalValue(value: Any?): Any? = when (value) {
        null, is Boolean, is String -> value
        is Number -> value
        is Map<*, *> -> {
            val out = LinkedHashMap<String, Any?>()
            value.forEach { (key, item) ->
                val stringKey = key as? String
                    ?: throw invalidRequest("MCP 工具参数格式无效")
                out[stringKey] = canonicalValue(item)
            }
            out
        }
        is Iterable<*> -> value.map { canonicalValue(it) }
        is Array<*> -> value.map { canonicalValue(it) }
        else -> throw invalidRequest("MCP 工具参数格式无效")
    }
}

internal fun isValidMcpServerId(raw: String): Boolean =
    raw.isNotEmpty() && Regex(MCP_SERVER_ID_PATTERN).matches(raw)

internal fun mcpFriendlyMessage(errorCode: String): String = when (errorCode) {
    AbelMcpErrors.MCP_INVALID_REQUEST -> "MCP 请求内容无效，请检查后重试。"
    AbelMcpErrors.MCP_SERVER_NOT_FOUND -> "主机上没有配置这个 MCP 服务器。"
    AbelMcpErrors.MCP_TOOL_NOT_ALLOWED -> "该 MCP 工具不在主机白名单内，已拒绝执行。"
    AbelMcpErrors.MCP_EXEC_FAILED -> "MCP 服务器启动或执行失败，请稍后重试。"
    AbelMcpErrors.MCP_TIMEOUT -> "MCP 工具执行超时，已终止本次操作。"
    AbelMcpErrors.MCP_FRAME_TOO_LARGE -> "MCP 返回内容过大，已停止本次操作。"
    AbelMcpErrors.MCP_PROTOCOL_ERROR -> "MCP 协议响应无效，已停止本次操作。"
    AbelMcpErrors.MCP_TOOL_ERROR -> "MCP 工具报告执行失败。"
    else -> AbelTunnelErrorPolicy.friendlyMessage(errorCode)
}

/**
 * Wraps raw MCP output as untrusted external data, runs optional/lexical taint scanning and
 * credential redaction, and adds an explicit `TAINT_DETECTED` marker whenever a scan fires.
 */
internal fun sanitizeMcpToolOutput(
    raw: String,
    toolName: String,
    secrets: List<String>,
    taintScanner: ((String) -> String?)? = null,
): String {
    val reasons = mutableListOf<String>()
    val callbackResult = if (taintScanner == null) {
        null
    } else {
        try {
            taintScanner(raw)
        } catch (_: Exception) {
            "scanner_error"
        }
    }
    val trimmedDetail = callbackResult?.trim()?.takeIf { it.isNotEmpty() }
    if (trimmedDetail != null) {
        reasons += "scanner:${sanitizeTaintDetail(trimmedDetail)}"
    }
    if (Gate1TaintScanner.containsTaint(raw)) {
        reasons += "gate1_prompt_injection"
    }
    val explicitSecret = secrets.any { secret -> secret.isNotBlank() && raw.contains(secret) }
    if (explicitSecret || VariantSecretGuard.containsSecret(raw)) {
        reasons += "secret_or_credential"
    }
    val body = buildString {
        if (reasons.isNotEmpty()) {
            append("TAINT_DETECTED: ").append(reasons.joinToString(",")).append('\n')
        }
        if (raw.isBlank()) {
            append("[empty MCP tool output]")
        } else {
            append(raw)
        }
    }
    return ChatToolOutputGuard.wrapUntrustedOutput(
        toolName = toolName,
        body = body,
        secrets = secrets,
        tagName = "untrusted_tool_output",
    )
}

private fun sanitizeTaintDetail(raw: String): String = raw
    .map { if (it.isISOControl() || it == '<' || it == '>') ' ' else it }
    .joinToString("")
    .trim()
    .take(80)
    .ifEmpty { "detected" }

private fun mcpLong(value: Any?): Long? = when (value) {
    is JsonNumber -> value.asLongOrNull()
    is Byte -> value.toLong()
    is Short -> value.toLong()
    is Int -> value.toLong()
    is Long -> value
    is Number -> value.toLong()
    else -> null
}
