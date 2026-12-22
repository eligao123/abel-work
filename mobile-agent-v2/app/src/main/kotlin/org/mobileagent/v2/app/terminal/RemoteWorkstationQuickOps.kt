package org.mobileagent.v2.app.terminal

import org.mobileagent.v2.kernel.StrictJsonCodec

/**
 * Curated read-only workstation quick actions built exclusively on top of the audited
 * [RemoteAuditedCommandPlanner] allowlist. Never bypasses the preview/confirmation gate.
 */
internal object RemoteWorkstationQuickOps {
    enum class QuickOpId(
        val labelZh: String,
        val descriptionZh: String,
        val command: List<String>,
        val summaryZh: String,
    ) {
        GIT_STATUS(
            labelZh = "查看 Git 状态",
            descriptionZh = "安全只读检查工作区变更（不锁索引）",
            command = listOf("git", "status"),
            summaryZh = "只读检查受审工作区 Git 状态，不改动文件与索引。",
        ),
        LIST_WORKSPACE(
            labelZh = "列出工作区文件",
            descriptionZh = "查看受审根目录（含隐藏文件）",
            command = listOf("ls", "-la"),
            summaryZh = "列出当前受审目录下的全部文件与隐藏文件，仅只读。",
        ),
        LIST_WORKSPACE_DETAIL(
            labelZh = "精简目录清单",
            descriptionZh = "以 ls -l 格式核对最近修改文件",
            command = listOf("ls", "-l"),
            summaryZh = "以详细列表方式只读查看当前受审目录条目。",
        ),
        PRINT_PWD(
            labelZh = "查看工作区路径",
            descriptionZh = "核对宿主机当前受审绝对路径",
            command = listOf("pwd"),
            summaryZh = "只读获取远端节点当前绑定的受审工作区绝对路径。",
        ),
    }

    data class QuickOpTemplate(
        val id: QuickOpId,
        val labelZh: String,
        val descriptionZh: String,
        val requiresConfirmation: Boolean = true,
    )

    private val planner = RemoteAuditedCommandPlanner()

    fun availableTemplates(
        nodeReady: Boolean,
        elderCare: Boolean = false,
    ): List<QuickOpTemplate> {
        if (!nodeReady || elderCare) return emptyList()
        return QuickOpId.entries.map { op ->
            QuickOpTemplate(
                id = op,
                labelZh = op.labelZh,
                descriptionZh = op.descriptionZh,
                requiresConfirmation = true,
            )
        }
    }

    /**
     * Produces a validated [PlannedRemoteCommand] (or [RemoteAuditedCommandPlanner.Result.Rejected])
     * ready to feed into [RemoteCommandConfirmationCard] without calling an LLM.
     */
    fun buildValidatedPlan(
        id: QuickOpId,
        workspace: String? = null,
        bearerToken: String? = null,
    ): RemoteAuditedCommandPlanner.Result {
        val cleanWorkspace = workspace?.trim()?.takeIf { it.isNotEmpty() }
        val payloadJson = StrictJsonCodec.encode(
            linkedMapOf<String, Any?>(
                "command" to id.command,
                "workspace" to cleanWorkspace,
                "ask_user" to null,
                "summary" to id.summaryZh,
            ),
        )
        return planner.parseAndValidate(payloadJson, bearerToken = bearerToken)
    }
}
