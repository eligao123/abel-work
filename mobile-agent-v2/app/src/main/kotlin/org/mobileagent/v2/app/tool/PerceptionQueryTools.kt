package org.mobileagent.v2.app.tool

import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.WindowSecurityState

interface PerceptionQueryPort {
    fun currentSurface(): ObservedSurface?
    fun accessibilityReady(): Boolean = true
    fun deviceConfig(): Map<String, Any?> = emptyMap()
    fun businessContext(): Map<String, Any?> = emptyMap()
    fun queryState(query: String): Map<String, Any?> = mapOf("query" to query, "surface_fingerprint" to currentSurface()?.surfaceFingerprint)
}

object PerceptionQueryTools {
    private val specs = listOf(
        ToolSpec("ui_read_tree", ToolCategory.PERCEPTION_QUERY, "Read a bounded structured UI tree", ToolSideEffect.READ_ONLY,
            ToolSchema(listOf(ToolParamSpec("max_nodes", ToolParamType.INTEGER, "Maximum nodes", minNumber = 1.0, maxNumber = 120.0)))),
        ToolSpec("ui_query_state", ToolCategory.PERCEPTION_QUERY, "Query a concise current UI state", ToolSideEffect.READ_ONLY,
            ToolSchema(listOf(ToolParamSpec("query", ToolParamType.STRING, "State query", required = true)))),
        ToolSpec("query_device_config", ToolCategory.PERCEPTION_QUERY, "Read non-sensitive device configuration", ToolSideEffect.READ_ONLY),
        ToolSpec("query_business_context", ToolCategory.PERCEPTION_QUERY, "Read available business context", ToolSideEffect.READ_ONLY),
    )

    fun register(registry: ToolRegistry, port: PerceptionQueryPort) {
        registry.register(specs[0]) { args, _, cancel ->
            cancel.throwIfCancelled()
            if (!port.accessibilityReady()) return@register ToolResult(false, "ui_read_tree", ToolCategory.PERCEPTION_QUERY, "Accessibility is unavailable", errorCode = ToolErrorCode.TRANSIENT_FAILURE, retryable = true, data = mapOf("surface_state" to "UNAVAILABLE"))
            val surface = port.currentSurface() ?: return@register ToolResult(false, "ui_read_tree", ToolCategory.PERCEPTION_QUERY, "No active window", errorCode = ToolErrorCode.TRANSIENT_FAILURE, retryable = true, data = mapOf("surface_state" to "UNAVAILABLE"))
            val protected = surface.isSecureFlagSuspected || surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED || surface.nodes.any { it.sensitive }
            if (protected) return@register ToolResult(true, "ui_read_tree", ToolCategory.PERCEPTION_QUERY, "Protected surface", data = mapOf("surface_state" to "PROTECTED", "total_nodes" to 0, "returned_nodes" to 0, "omitted_nodes" to surface.nodes.size), postStateFingerprint = surface.surfaceFingerprint)
            val maxNodes = ((args["max_nodes"] as? Number)?.toInt() ?: 40).coerceIn(1, 120)
            val safeNodes = surface.nodes.filterNot { it.sensitive }
            val returned = safeNodes.take(maxNodes).map { node -> mapOf("node_id" to node.nodeId, "role" to node.semanticRole, "text" to node.text, "bounds" to listOf(node.bounds.left, node.bounds.top, node.bounds.right, node.bounds.bottom), "editable" to node.editable, "clickable" to node.clickable) }
            val state = if (safeNodes.isEmpty()) "EMPTY" else "READY"
            ToolResult(true, "ui_read_tree", ToolCategory.PERCEPTION_QUERY, "UI tree $state", data = mapOf("surface_state" to state, "total_nodes" to safeNodes.size, "returned_nodes" to returned.size, "omitted_nodes" to (safeNodes.size - returned.size), "nodes" to returned), postStateFingerprint = surface.surfaceFingerprint)
        }
        registry.register(specs[1]) { args, _, cancel -> cancel.throwIfCancelled(); val data = port.queryState(args["query"] as String); ToolResult(true, "ui_query_state", ToolCategory.PERCEPTION_QUERY, "State query complete", data = data) }
        registry.register(specs[2]) { _, _, cancel -> cancel.throwIfCancelled(); ToolResult(true, "query_device_config", ToolCategory.PERCEPTION_QUERY, "Device configuration", data = port.deviceConfig()) }
        registry.register(specs[3]) { _, _, cancel -> cancel.throwIfCancelled(); ToolResult(true, "query_business_context", ToolCategory.PERCEPTION_QUERY, "Business context", data = port.businessContext()) }
    }
}
