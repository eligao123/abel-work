package org.mobileagent.v2.app.remote.tunnel

/**
 * Selectable backend deployment modules exposed inside the unified Abel Work host dialog.
 * Contains zero credentials, tokens, or pairing tickets.
 */
enum class AbelBackendModule(
    val wireId: String,
    val titleZh: String,
    val summaryZh: String,
    val required: Boolean,
) {
    CORE(
        wireId = "core",
        titleZh = "核心电脑直连",
        summaryZh = "扫码配对、远程让电脑写代码与进度查看（必选）",
        required = true,
    ),
    LOCAL_RAG(
        wireId = "rag",
        titleZh = "本地文档检索",
        summaryZh = "按需索引电脑目录，对话时检索本地资料",
        required = false,
    ),
    MARS_OPS(
        wireId = "ops",
        titleZh = "运维与更新控制台（Mars Ops）",
        summaryZh = "日志排查、构建与局域网应用更新后台",
        required = false,
    ),
}

/** User-chosen selective deployment combination for the companion computer backend. */
data class AbelBackendSelection(
    val enableRag: Boolean = false,
    val enableOps: Boolean = false,
) {
    fun selectedModules(): List<AbelBackendModule> = buildList {
        add(AbelBackendModule.CORE)
        if (enableRag) add(AbelBackendModule.LOCAL_RAG)
        if (enableOps) add(AbelBackendModule.MARS_OPS)
    }

    fun modulesCsv(): String = selectedModules().joinToString(",") { it.wireId }

    fun deployCommand(): String = "./scripts/deploy_abel_backend.sh --modules ${modulesCsv()} --pair"

    fun hostdPlanCommand(): String = when {
        enableRag && enableOps -> "abel-hostd deploy plan --profile full"
        enableRag -> "abel-hostd deploy plan --profile standard"
        enableOps -> "abel-hostd deploy plan --profile minimal --with-ops"
        else -> "abel-hostd deploy plan --profile minimal"
    }

    fun summaryBadge(): String = when {
        enableRag && enableOps -> "已选：核心直连 + 文档检索 + 运维后台"
        enableRag -> "已选：核心直连 + 文档检索"
        enableOps -> "已选：核心直连 + 运维后台"
        else -> "已选：仅核心直连（最轻量）"
    }
}

/** Optional Mars Ops & HTTPS remote host integration hooks passed into the unified dialog. */
data class AbelHostBackendIntegration(
    val marsOpsSummary: String = "",
    val marsOpsConfigured: Boolean = false,
    val auditedNodeSummary: String = "",
    val auditedNodeEnabled: Boolean = false,
    val onOpenMarsOpsConfig: (() -> Unit)? = null,
    val onOpenAuditedNodeConfig: (() -> Unit)? = null,
    val onOpenDiagnosticsUpload: (() -> Unit)? = null,
) {
    val hasOptionalBackends: Boolean
        get() = onOpenMarsOpsConfig != null || onOpenAuditedNodeConfig != null
}

/** Pure formatting helpers for the unified settings row & backend deploy hub. */
object AbelBackendDeployCatalog {
    const val SECTION_TITLE_COLLAPSED = "按需部署电脑后台与备用连接"
    const val DEPLOY_COPY_ACTION = "复制部署命令"
    const val DEPLOY_COPIED_HINT = "已复制部署命令，粘贴到电脑终端即可运行。"
    const val MARS_OPS_TITLE = "Mars Ops 运维后台（可选）"
    const val MARS_OPS_CONFIG_ACTION = "配置 Mars Ops"
    const val AUDITED_HOST_TITLE = "远端云主机（HTTPS 备用）"
    const val AUDITED_HOST_HINT = "已用电脑直连时无需开启，仅用于带 HTTPS 入口的远端服务器。"
    const val AUDITED_HOST_CONFIG_ACTION = "配置远端主机"

    fun unifiedEntrySummary(
        baseSummary: String,
        marsOpsConfigured: Boolean,
        auditedNodeEnabled: Boolean,
    ): String = buildString {
        append(baseSummary)
        if (marsOpsConfigured) append(" · 已配运维后台")
        if (auditedNodeEnabled) append(" · 另启远端主机")
    }
}
