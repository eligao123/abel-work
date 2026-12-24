package org.mobileagent.v2.app.tool

import org.mobileagent.v2.app.chat.tool.ChatToolSpec
import org.mobileagent.v2.app.remote.tunnel.AbelHostExtensionSummary
import java.util.Locale

internal data class RejectedExtensionTool(
    val extId: String,
    val capability: String?,
    val reason: String,
)

internal data class AdaptResult(
    val descriptors: List<UnifiedToolDescriptor>,
    val rejected: List<RejectedExtensionTool>,
) {
    fun toChatToolSpecs(): List<ChatToolSpec> = descriptors.map { it.toChatToolSpec() }
    fun toToolSpecs(): List<ToolSpec> = descriptors.map { it.toToolSpec() }
}

/**
 * Thin Fail-Closed adapter for dynamically discovered `extension.json` host summaries.
 *
 * Remote `effectTier` values are intentionally ignored: every dynamic host extension capability
 * is projected as L2 human-approval, non-read-only, and wrapped with CHAT_TOOL_OUTPUT_GUARD.
 * Static built-in names and malformed/unsafe identifiers are rejected instead of overwritten.
 */
internal object HostExtensionToolCatalogAdapter {
    private const val NAMESPACE = "host_ext"
    private const val MAX_EXT_ID_CHARS = 40
    private const val MAX_CAPABILITY_CHARS = 48
    private const val MAX_TOOL_NAME_CHARS = 64
    private const val MAX_DESCRIPTION_CHARS = UNIFIED_TOOL_DESCRIPTION_MAX_CHARS
    private const val DYNAMIC_GUIDANCE =
        "动态宿主扩展工具；宿主自报只读等级不生效，统一按 L2 人工审批与不可信输出处理。"

    private val TOOL_NAME_REGEX = Regex("^[a-z][a-z0-9_.-]{1,63}$")
    private val RAW_IDENTIFIER_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]*$")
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

    fun adapt(summaries: Iterable<AbelHostExtensionSummary>): AdaptResult {
        val descriptors = mutableListOf<UnifiedToolDescriptor>()
        val rejected = mutableListOf<RejectedExtensionTool>()
        val acceptedNames = mutableSetOf<String>()

        for (summary in summaries) {
            val normalizedExtId = normalizeIdentifier(summary.extId, MAX_EXT_ID_CHARS)
            if (normalizedExtId == null) {
                rejected += RejectedExtensionTool(
                    extId = summary.extId,
                    capability = null,
                    reason = "invalid_ext_id:${identifierRejectionReason(summary.extId, MAX_EXT_ID_CHARS)}",
                )
                continue
            }
            if (normalizedExtId in STATIC_TOOL_NAMES) {
                rejected += RejectedExtensionTool(
                    extId = summary.extId,
                    capability = null,
                    reason = "static_tool_collision:ext_id",
                )
                continue
            }
            if (summary.capabilities.isEmpty()) {
                rejected += RejectedExtensionTool(
                    extId = summary.extId,
                    capability = null,
                    reason = "no_capabilities",
                )
                continue
            }

            for (rawCapability in summary.capabilities) {
                val normalizedCapability = normalizeIdentifier(rawCapability, MAX_CAPABILITY_CHARS)
                if (normalizedCapability == null) {
                    rejected += RejectedExtensionTool(
                        extId = summary.extId,
                        capability = rawCapability,
                        reason = "invalid_capability:${identifierRejectionReason(rawCapability, MAX_CAPABILITY_CHARS)}",
                    )
                    continue
                }
                if (normalizedCapability in STATIC_TOOL_NAMES) {
                    rejected += RejectedExtensionTool(
                        extId = summary.extId,
                        capability = rawCapability,
                        reason = "static_tool_collision:capability",
                    )
                    continue
                }
                val toolName = "$NAMESPACE.$normalizedExtId.$normalizedCapability"
                if (toolName.length > MAX_TOOL_NAME_CHARS || !TOOL_NAME_REGEX.matches(toolName)) {
                    rejected += RejectedExtensionTool(
                        extId = summary.extId,
                        capability = rawCapability,
                        reason = "invalid_tool_name:${toolName.length}",
                    )
                    continue
                }
                if (toolName in STATIC_TOOL_NAMES) {
                    rejected += RejectedExtensionTool(
                        extId = summary.extId,
                        capability = rawCapability,
                        reason = "static_tool_collision",
                    )
                    continue
                }
                if (!acceptedNames.add(toolName)) {
                    rejected += RejectedExtensionTool(
                        extId = summary.extId,
                        capability = rawCapability,
                        reason = "duplicate_tool_name",
                    )
                    continue
                }
                descriptors += UnifiedToolDescriptor(
                    name = toolName,
                    domain = ToolCatalogDomain.HOST_EXTENSION_DYNAMIC,
                    description = sanitizeDescription(summary.description, normalizedExtId, normalizedCapability),
                    parametersSchema = OPEN_ARGUMENTS_SCHEMA,
                    defaultRiskTier = UnifiedToolRiskTier.L2_HUMAN_APPROVAL,
                    untrustedOutputPolicy = UntrustedOutputPolicy.CHAT_TOOL_OUTPUT_GUARD,
                    readOnly = false,
                    guidance = DYNAMIC_GUIDANCE,
                    isDynamicExtension = true,
                )
            }
        }
        return AdaptResult(descriptors = descriptors.toList(), rejected = rejected.toList())
    }

    fun adaptExtensions(summaries: Iterable<AbelHostExtensionSummary>): AdaptResult = adapt(summaries)

    fun toChatToolSpecs(result: AdaptResult): List<ChatToolSpec> = result.toChatToolSpecs()

    fun toToolSpecs(result: AdaptResult): List<ToolSpec> = result.toToolSpecs()

    private fun normalizeIdentifier(raw: String, maxChars: Int): String? {
        if (raw.isEmpty() || raw.length > maxChars) return null
        if (raw != raw.trim()) return null
        if (raw.any { it.isISOControl() || it.isWhitespace() }) return null
        if (raw.contains('/') || raw.contains('\\') || raw.contains("..")) return null
        if (!RAW_IDENTIFIER_REGEX.matches(raw)) return null
        return raw.lowercase(Locale.ROOT)
    }

    private fun identifierRejectionReason(raw: String, maxChars: Int): String = when {
        raw.isEmpty() -> "empty"
        raw.length > maxChars -> "too_long"
        raw.any { it.isISOControl() } -> "control_char"
        raw.contains('/') || raw.contains('\\') || raw.contains("..") -> "path_traversal"
        raw.any { it.isWhitespace() } -> "whitespace"
        else -> "invalid_identifier"
    }

    private fun sanitizeDescription(rawDescription: String, extId: String, capability: String): String {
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
        val prefix = "Host extension $extId.$capability: "
        val body = sanitized.ifBlank { "dynamic host extension capability" }
        val combined = prefix + body
        if (combined.length <= MAX_DESCRIPTION_CHARS) return combined.trimEnd()
        val bodyBudget = (MAX_DESCRIPTION_CHARS - prefix.length).coerceAtLeast(1)
        return (prefix + body.take(bodyBudget)).trimEnd().take(MAX_DESCRIPTION_CHARS)
    }
}
