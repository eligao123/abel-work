package org.mobileagent.v2.app.tool

import org.mobileagent.v2.app.order.OrderAuditLedger
import org.mobileagent.v2.app.order.OrderOfflineReplay

data class MarsToolPorts(
    val ui: UiControlPort,
    val perception: PerceptionQueryPort,
    val externalDiag: ExternalDiagPort,
    val taskState: TaskStateStore = TaskStateStore(),
    val orderAuditLedger: OrderAuditLedger? = null,
    val orderOfflineReplay: OrderOfflineReplay? = null,
    val executionTools: org.mobileagent.v2.app.execution.ExecutionTools? = null,
)

class MarsToolRuntime(
    val registry: ToolRegistry,
    val pipeline: ToolPipeline,
    val taskStateStore: TaskStateStore,
) {
    companion object {
        fun create(
            ports: MarsToolPorts,
            policy: ToolPolicyEvaluator? = null,
            audit: ToolAuditSink = ToolAuditSink {},
            highRiskApprovalVerifier: org.mobileagent.v2.app.tool.approval.OneTimeHighRiskApprovalVerifier? = null,
        ): MarsToolRuntime {
            val registry = ToolRegistry()
            UiControlTools.register(registry, ports.ui)
            PerceptionQueryTools.register(registry, ports.perception)
            ExternalDiagTools.register(registry, ports.externalDiag)
            TaskStateTools.register(registry, TaskStateToolDependencies(ports.taskState, ports.orderAuditLedger, ports.orderOfflineReplay))
            ports.executionTools?.register(registry)
            return MarsToolRuntime(registry, ToolPipeline(registry, policy, audit, highRiskApprovalVerifier = highRiskApprovalVerifier), ports.taskState)
        }
    }
}

object WorkstationToolCatalog {
    private val definitions = listOf(
        "list_tree" to "List files in workspace", "glob_files" to "Find files matching glob",
        "read_file" to "Read lines of a workspace text file", "read_document" to "Extract structured text from a document",
        "rg_search" to "Search workspace text files", "git_inspect" to "Run read-only git inspection",
        "web_search" to "Search public web", "read_url" to "Fetch public webpage text",
        "update_todo" to "Update plan checklist progress", "apply_patch" to "Edit a file with snapshot",
        "export_document" to "Export a document deliverable", "delete_file" to "Delete a file with snapshot",
        "move_file" to "Move or rename a file with snapshot", "run_command" to "Run an approved workspace command",
        "ask_user" to "Ask a concise clarification", "spawn_subagent" to "Delegate a focused subtask",
        "final_answer" to "Complete the task and present a concise summary",
    )
    private val registry by lazy {
        ToolRegistry().also { target -> definitions.forEach { (name, description) ->
            target.register(ToolSpec(name, ToolCategory.EXTERNAL_DIAG, description, ToolSideEffect.READ_ONLY,
                schema(name), maxOutputChars = 16_384)) { _, _, _ ->
                ToolResult(false, name, ToolCategory.EXTERNAL_DIAG, "Workstation adapter is not bound", errorCode = ToolErrorCode.INTERNAL_ERROR)
            }
        } }
    }
    private fun schema(name: String): ToolSchema {
        val required = when (name) {
            "glob_files" -> setOf("pattern")
            "read_file", "read_document" -> setOf("path")
            "rg_search" -> setOf("query")
            "git_inspect" -> setOf("subcommand")
            "web_search" -> setOf("query")
            "read_url" -> setOf("url")
            "apply_patch", "delete_file" -> setOf("path")
            "export_document" -> setOf("path", "content")
            "move_file" -> setOf("source", "destination")
            "run_command" -> setOf("command")
            "ask_user" -> setOf("question")
            "spawn_subagent" -> setOf("role", "task")
            "final_answer" -> setOf("summary")
            else -> emptySet()
        }
        val fields = when (name) {
            "list_tree" -> listOf("path", "max_depth", "max_entries")
            "glob_files" -> listOf("pattern", "path", "max_results")
            "read_file" -> listOf("path", "start_line", "end_line")
            "read_document", "delete_file" -> listOf("path")
            "rg_search" -> listOf("query", "path", "max_matches")
            "git_inspect" -> listOf("subcommand", "args")
            "web_search" -> listOf("query", "max_results")
            "read_url" -> listOf("url")
            "update_todo" -> listOf("todo_id", "status", "note")
            "apply_patch" -> listOf("path", "old_text", "new_text", "edits_json", "full_content")
            "export_document" -> listOf("path", "title", "content")
            "move_file" -> listOf("source", "destination")
            "run_command" -> listOf("command", "cwd", "timeout_sec")
            "ask_user" -> listOf("question", "options")
            "spawn_subagent" -> listOf("role", "name", "task", "scope")
            "final_answer" -> listOf("summary", "verification")
            else -> emptyList()
        }
        return ToolSchema(fields.map { ToolParamSpec(it, ToolParamType.STRING, it.replace('_', ' '), it in required) })
    }
    fun listSpecs(): List<ToolSpec> = registry.listSpecs()
    fun exportOpenAiToolsJson(): String = registry.exportOpenAiToolsJson()
}
