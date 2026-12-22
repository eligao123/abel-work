package org.mobileagent.v2.app.funnel

import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.tool.ToolCategory
import org.mobileagent.v2.app.tool.ToolErrorCode
import org.mobileagent.v2.app.tool.ToolPipeline
import org.mobileagent.v2.app.tool.ToolParamSpec
import org.mobileagent.v2.app.tool.ToolParamType
import org.mobileagent.v2.app.tool.ToolRegistry
import org.mobileagent.v2.app.tool.ToolResult
import org.mobileagent.v2.app.tool.ToolSchema
import org.mobileagent.v2.app.tool.ToolSideEffect
import org.mobileagent.v2.app.tool.ToolSpec

data class FastBrainToolResult(
    val ok: Boolean,
    val toolName: String,
    val output: String,
)

/**
 * Deterministic, safe local tools callable by L2 Fast Orchestrator (Cloud Flash or Local 1.7B).
 * Strictly limited to read-only inspection and safe cache/audit compaction; never performs
 * financial, payment, or unconstrained device actions.
 */
class FastBrainToolRegistry(
    private val storageInspector: MarsSelfStorageInspector,
    private val statusProvider: () -> MarsSelfStatusSnapshot,
    private val activityBoard: CrossModuleActivityBoard? = null,
) {
    private val toolRegistry = ToolRegistry().apply {
        register(ToolSpec(TOOL_INSPECT_STORAGE, ToolCategory.PERCEPTION_QUERY, "Inspect Mars storage usage", ToolSideEffect.READ_ONLY)) { _, _, _ ->
            ToolResult(true, TOOL_INSPECT_STORAGE, ToolCategory.PERCEPTION_QUERY, storageInspector.inspect().formatReport())
        }
        register(ToolSpec(TOOL_CLEANUP_SAFE_CACHE, ToolCategory.TASK_STATE, "Compact safe local audit cache", ToolSideEffect.LOCAL_STATE_WRITE,
            ToolSchema(listOf(ToolParamSpec("keep_sessions", ToolParamType.INTEGER, "Sessions to retain", minNumber = 5.0, maxNumber = 200.0))), debounceWindowMs = 500L)) { args, _, _ ->
            val keep = (args["keep_sessions"] as? Number)?.toInt()?.coerceIn(5, 200) ?: MarsSelfStorageInspector.DEFAULT_KEEP_AUDIT_SESSIONS
            ToolResult(true, TOOL_CLEANUP_SAFE_CACHE, ToolCategory.TASK_STATE, storageInspector.cleanupSafeStorage(keep).formatReport())
        }
        register(ToolSpec(TOOL_CHECK_SELF_STATUS, ToolCategory.PERCEPTION_QUERY, "Read Mars self status", ToolSideEffect.READ_ONLY)) { _, _, _ ->
            ToolResult(true, TOOL_CHECK_SELF_STATUS, ToolCategory.PERCEPTION_QUERY, statusProvider().formatReport())
        }
        register(ToolSpec(TOOL_QUERY_ACTIVITY_BOARD, ToolCategory.PERCEPTION_QUERY, "Read recent activity board entries", ToolSideEffect.READ_ONLY)) { _, _, _ ->
            val recent = activityBoard?.recent().orEmpty()
            val text = if (recent.isEmpty()) "当前没有后台或跨模块活动记录。" else recent.joinToString("\n") { a ->
                "• ${a.module.label}「${a.title}」· ${a.status.label} · ${a.summary}"
            }
            ToolResult(true, TOOL_QUERY_ACTIVITY_BOARD, ToolCategory.PERCEPTION_QUERY, text)
        }
    }
    private val toolPipeline = ToolPipeline(toolRegistry)

    fun availableToolNames(): List<String> = listOf(
        TOOL_INSPECT_STORAGE,
        TOOL_CLEANUP_SAFE_CACHE,
        TOOL_CHECK_SELF_STATUS,
        TOOL_QUERY_ACTIVITY_BOARD,
    )

    fun invoke(toolName: String, args: Map<String, String> = emptyMap()): FastBrainToolResult {
        val name = toolName.trim()
        val result = toolPipeline.execute(name, org.mobileagent.v2.app.tool.ToolArgCoercer.fromStringMap(toolRegistry.getSpec(name)?.schema ?: ToolSchema(), args))
        if (result.errorCode == ToolErrorCode.NOT_FOUND) return FastBrainToolResult(false, toolName, "UNSUPPORTED_LOCAL_TOOL:$toolName")
        return FastBrainToolResult(result.ok, result.toolName, result.output)
    }

    companion object {
        const val TOOL_INSPECT_STORAGE = "inspect_storage"
        const val TOOL_CLEANUP_SAFE_CACHE = "cleanup_safe_cache"
        const val TOOL_CHECK_SELF_STATUS = "check_self_status"
        const val TOOL_QUERY_ACTIVITY_BOARD = "query_activity_board"
    }
}
