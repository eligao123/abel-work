package org.mobileagent.v2.app.tool

import org.mobileagent.v2.app.chat.tool.ChatToolSpec
import org.mobileagent.v2.app.remote.tunnel.AbelHostMcpServerSummary
import org.mobileagent.v2.app.remote.tunnel.AbelHostMcpToolSummary
import java.util.Locale

internal data class RejectedMcpTool(
    val serverId: String,
    val toolName: String?,
    val reason: String,
)

internal data class McpAdaptResult(
    val descriptors: List<UnifiedToolDescriptor>,
    val rejected: List<RejectedMcpTool>,
) {
    fun toChatToolSpecs(): List<ChatToolSpec> = descriptors.map { it.toChatToolSpec() }
    fun toToolSpecs(): List<ToolSpec> = descriptors.map { it.toToolSpec() }
}

/**
 * Thin Fail-Closed adapter for host-discovered MCP tools (`host_mcp.<server>.<tool>`).
 *
 * Remote readOnly/effectTier/annotations are ignored: every MCP tool is forced to
 * L2_HUMAN_APPROVAL, non-read-only, and CHAT_TOOL_OUTPUT_GUARD. Malformed identifiers,
 * path traversal, allowlist mismatches, duplicates, static-name collisions and oversized
 * names are rejected instead of rewritten.
 */
internal object HostMcpToolCatalogAdapter {
    private const val NAMESPACE = "host_mcp"
    private const val MAX_SERVER_ID_CHARS = 40
    private const val MAX_TOOL_NAME_CHARS = 64
    private const val MAX_DESCRIPTION_CHARS = UNIFIED_TOOL_DESCRIPTION_MAX_CHARS
    private const val DYNAMIC_GUIDANCE =
        "动态宿主 MCP 工具；远端只读等级与注解不生效，统一按 L2 人工审批与不可信输出处理。"

    private val SERVER_ID_REGEX = Regex("^[a-z][a-z0-9_-]{1,39}$")
    private val RAW_TOOL_NAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]*$")
    private val FULL_TOOL_NAME_REGEX = Regex("^[a-z][a-z0-9_.-]{1,63}$")
    private val XML_TAG_REGEX = Regex("(?is)<[^<>]*>")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val STATIC_TOOL_NAMES: Set<String> =
        UnifiedToolCatalog.allStaticDescriptors().mapTo(linkedSetOf()) { it.name }

    private val OPEN_ARGUMENTS_SCHEMA: Map<String, Any?> = linkedMapOf(
        "type" to "object",
        "properties" to linkedMapOf<String, Any?>(),
        "required" to emptyList<String>(),
        "additionalProperties" to true,
    )

    fun adapt(
        servers: Iterable<AbelHostMcpServerSummary>,
        toolsByServer: Map<String, List<AbelHostMcpToolSummary>>,
    ): McpAdaptResult = adaptInternal(servers, toolsByServer, STATIC_TOOL_NAMES)

    internal fun adaptWithReservedNames(
        servers: Iterable<AbelHostMcpServerSummary>,
        toolsByServer: Map<String, List<AbelHostMcpToolSummary>>,
        reservedNames: Set<String>,
    ): McpAdaptResult = adaptInternal(servers, toolsByServer, reservedNames)

    private fun adaptInternal(
        servers: Iterable<AbelHostMcpServerSummary>,
        toolsByServer: Map<String, List<AbelHostMcpToolSummary>>,
        reservedNames: Set<String>,
    ): McpAdaptResult {
        val descriptors = mutableListOf<UnifiedToolDescriptor>()
        val rejected = mutableListOf<RejectedMcpTool>()
        val acceptedNames = mutableSetOf<String>()
        val validServerIds = mutableSetOf<String>()

        for (summary in servers) {
            val serverId = normalizeServerId(summary.serverId)
            if (serverId == null) {
                rejected += RejectedMcpTool(
                    serverId = summary.serverId,
                    toolName = null,
                    reason = "invalid_server_id:${serverIdRejectionReason(summary.serverId)}",
                )
                continue
            }
            if (!validServerIds.add(serverId)) {
                rejected += RejectedMcpTool(
                    serverId = summary.serverId,
                    toolName = null,
                    reason = "duplicate_server_id",
                )
                continue
            }
            if (summary.allowedTools.isEmpty()) {
                rejected += RejectedMcpTool(
                    serverId = serverId,
                    toolName = null,
                    reason = "empty_allowed_tools",
                )
                continue
            }
            val allowedTools = summary.allowedTools.toSet()
            val tools = toolsByServer[summary.serverId]
                ?: toolsByServer[serverId]
                ?: emptyList()
            for (tool in tools) {
                if (tool.name !in allowedTools) {
                    rejected += RejectedMcpTool(
                        serverId = serverId,
                        toolName = tool.name,
                        reason = "not_allowlisted",
                    )
                    continue
                }
                val normalizedTool = normalizeToolName(tool.name)
                if (normalizedTool == null) {
                    rejected += RejectedMcpTool(
                        serverId = serverId,
                        toolName = tool.name,
                        reason = "invalid_tool_name:${toolRejectionReason(tool.name)}",
                    )
                    continue
                }
                val fullName = "$NAMESPACE.$serverId.$normalizedTool"
                if (fullName.length > MAX_TOOL_NAME_CHARS || !FULL_TOOL_NAME_REGEX.matches(fullName)) {
                    rejected += RejectedMcpTool(
                        serverId = serverId,
                        toolName = tool.name,
                        reason = "invalid_tool_name:length_or_charset",
                    )
                    continue
                }
                if (fullName in reservedNames || fullName in STATIC_TOOL_NAMES) {
                    rejected += RejectedMcpTool(
                        serverId = serverId,
                        toolName = tool.name,
                        reason = "static_tool_collision",
                    )
                    continue
                }
                if (!acceptedNames.add(fullName)) {
                    rejected += RejectedMcpTool(
                        serverId = serverId,
                        toolName = tool.name,
                        reason = "duplicate_tool_name",
                    )
                    continue
                }
                descriptors += UnifiedToolDescriptor(
                    name = fullName,
                    domain = ToolCatalogDomain.HOST_MCP_DYNAMIC,
                    description = sanitizeDescription(tool.description, serverId, normalizedTool),
                    parametersSchema = OPEN_ARGUMENTS_SCHEMA,
                    defaultRiskTier = UnifiedToolRiskTier.L2_HUMAN_APPROVAL,
                    untrustedOutputPolicy = UntrustedOutputPolicy.CHAT_TOOL_OUTPUT_GUARD,
                    readOnly = false,
                    guidance = DYNAMIC_GUIDANCE,
                    isDynamicExtension = true,
                )
            }
        }

        val knownServerRaw = servers.map { it.serverId }.toSet()
        for ((serverId, tools) in toolsByServer) {
            if (serverId in knownServerRaw) continue
            for (tool in tools) {
                rejected += RejectedMcpTool(
                    serverId = serverId,
                    toolName = tool.name,
                    reason = "unknown_server",
                )
            }
        }
        return McpAdaptResult(descriptors = descriptors.toList(), rejected = rejected.toList())
    }

    fun toChatToolSpecs(result: McpAdaptResult): List<ChatToolSpec> = result.toChatToolSpecs()

    fun toToolSpecs(result: McpAdaptResult): List<ToolSpec> = result.toToolSpecs()

    private fun normalizeServerId(raw: String): String? {
        if (raw.isEmpty() || raw.length > MAX_SERVER_ID_CHARS || raw != raw.trim()) return null
        if (!SERVER_ID_REGEX.matches(raw)) return null
        return raw
    }

    private fun normalizeToolName(raw: String): String? {
        if (raw.isEmpty() || raw.length > MAX_TOOL_NAME_CHARS || raw != raw.trim()) return null
        if (!RAW_TOOL_NAME_REGEX.matches(raw)) return null
        val normalized = raw.lowercase(Locale.ROOT)
        if (normalized.contains("..")) return null
        return normalized
    }

    private fun serverIdRejectionReason(raw: String): String = when {
        raw.isEmpty() -> "empty"
        raw.length > MAX_SERVER_ID_CHARS -> "too_long"
        raw.any { it.isISOControl() } -> "control_char"
        raw.contains('/') || raw.contains('\\') || raw.contains("..") -> "path_traversal"
        raw.any { it.isWhitespace() } -> "whitespace"
        else -> "invalid_identifier"
    }

    private fun toolRejectionReason(raw: String): String = when {
        raw.isEmpty() -> "empty"
        raw.length > MAX_TOOL_NAME_CHARS -> "too_long"
        raw.any { it.isISOControl() } -> "control_char"
        raw.contains('/') || raw.contains('\\') || raw.contains("..") -> "path_traversal"
        raw.any { it.isWhitespace() } -> "whitespace"
        else -> "invalid_identifier"
    }

    private fun sanitizeDescription(rawDescription: String, serverId: String, toolName: String): String {
        val withoutControls = buildString {
            for (ch in rawDescription) {
                if (ch.isISOControl() || ch == '\u2028' || ch == '\u2029' || ch == '\uFEFF') {
                    append(' ')
                } else {
                    append(ch)
                }
            }
        }
        val sanitized = withoutControls
            .replace(XML_TAG_REGEX, " ")
            .replace('<', ' ')
            .replace('>', ' ')
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        val prefix = "Host MCP $serverId.$toolName: "
        val body = sanitized.ifBlank { "dynamic MCP host tool capability" }
        val combined = prefix + body
        if (combined.length <= MAX_DESCRIPTION_CHARS) return combined.trimEnd()
        val bodyBudget = (MAX_DESCRIPTION_CHARS - prefix.length).coerceAtLeast(1)
        return (prefix + body.take(bodyBudget)).trimEnd().take(MAX_DESCRIPTION_CHARS)
    }
}
