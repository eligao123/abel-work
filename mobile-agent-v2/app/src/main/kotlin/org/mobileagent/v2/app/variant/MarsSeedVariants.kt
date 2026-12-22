package org.mobileagent.v2.app.variant

import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.screen.ScreenAnalysisPreset
import org.mobileagent.v2.app.ui.timeline.TimelineCardKind

/** Built-in seed task variants covering general fallback plus core specialized modes. */
object MarsSeedVariants {
    const val ID_GENERAL = "general"
    const val ID_OPS_ENGINEER = "ops-engineer"
    const val ID_PRICE_BUYER = "price-buyer"
    const val ID_FRENCH_TUTOR = "french-tutor"
    const val ID_OFFICE_ASSISTANT = "office-assistant"
    const val ID_DEEP_RESEARCHER = "deep-researcher"

    val GENERAL = MarsVariantManifest(
        variantId = ID_GENERAL,
        displayBadge = "通用",
        origin = VariantOrigin.GENERAL,
        routingHints = listOf("闲聊", "日常问答", "通用"),
        modelSlot = ModelRoleSlot.DEFAULT_CHAT,
        reasoningEffort = ReasoningEffort.DEFAULT,
        allowedTools = emptySet(),
        maxRiskCap = VariantRiskCap.READ_ONLY,
        memoryNamespace = MarsVariantManifest.DEFAULT_MEMORY_NAMESPACE,
        edgePreset = ScreenAnalysisPreset.GENERAL,
        promptOverlay = "",
        preferredCardType = TimelineCardKind.AGENT_BUBBLE,
    )

    val OPS_ENGINEER = MarsVariantManifest(
        variantId = ID_OPS_ENGINEER,
        displayBadge = "远端节点",
        origin = VariantOrigin.SEED,
        routingHints = listOf(
            "远端节点", "受审工作区", "远端命令", "服务器", "ssh", "systemd", "git status", "docker", "日志排查",
        ),
        modelSlot = ModelRoleSlot.TOOL_RELIABLE,
        reasoningEffort = ReasoningEffort.MEDIUM,
        allowedTools = setOf(VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND),
        maxRiskCap = VariantRiskCap.AUDITED_EXTERNAL,
        memoryNamespace = "ns_ops_workspace",
        edgePreset = null,
        promptOverlay = "当前处于远端节点/工程诊断专精态：优先定位目录、服务与日志事实，外部命令必须经受审通道确认，绝不绕过安全门禁。",
        preferredCardType = TimelineCardKind.REMOTE_COMMAND_CONFIRMATION_CARD,
    )

    val PRICE_BUYER = MarsVariantManifest(
        variantId = ID_PRICE_BUYER,
        displayBadge = "比价买手",
        origin = VariantOrigin.SEED,
        routingHints = listOf(
            "比价", "查价", "核价", "到手价", "优惠券", "百亿补贴", "哪个平台便宜", "商品详情",
        ),
        modelSlot = ModelRoleSlot.TOOL_RELIABLE,
        reasoningEffort = ReasoningEffort.MEDIUM,
        allowedTools = setOf(
            VariantToolPolicy.TOOL_INSPECT_CURRENT_SCREEN,
            VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES,
        ),
        maxRiskCap = VariantRiskCap.READ_ONLY,
        memoryNamespace = "ns_price_basket",
        edgePreset = ScreenAnalysisPreset.PRODUCT_EXTRACT,
        promptOverlay = "当前处于比价买手专精态（只读）：聚焦规格对齐、券后/补贴实付价与运费前提，优先输出结构化核价对比结论，不触发下单支付。",
        preferredCardType = TimelineCardKind.PRICE_TABLE_CARD,
    )

    val FRENCH_TUTOR = MarsVariantManifest(
        variantId = ID_FRENCH_TUTOR,
        displayBadge = "法语私教",
        origin = VariantOrigin.SEED,
        routingHints = listOf(
            "法语", "法文", "français", "french", "动词变位", "阴阳性", "连诵", "法语私教", "法语翻译",
        ),
        modelSlot = ModelRoleSlot.MULTILINGUAL_AUDIO,
        reasoningEffort = ReasoningEffort.MEDIUM,
        allowedTools = setOf(
            VariantToolPolicy.TOOL_INSPECT_CURRENT_SCREEN,
            VariantToolPolicy.TOOL_RECORD_LANGUAGE_NOTE,
        ),
        maxRiskCap = VariantRiskCap.READ_ONLY,
        memoryNamespace = "ns_french_srs",
        edgePreset = ScreenAnalysisPreset.FRENCH_TUTOR,
        promptOverlay = "当前处于法语私教专精态（只读）：讲解准确地道，标注词性/阴阳性、变位及常见连诵发音提示，必要时记录只读语言笔记。",
        preferredCardType = TimelineCardKind.AGENT_BUBBLE,
    )

    val OFFICE_ASSISTANT = MarsVariantManifest(
        variantId = ID_OFFICE_ASSISTANT,
        displayBadge = "办公助理",
        origin = VariantOrigin.SEED,
        routingHints = listOf(
            "办公助理", "周报", "会议纪要", "知识库", "整理文档", "工作区文件",
        ),
        modelSlot = ModelRoleSlot.LONG_WRITING,
        reasoningEffort = ReasoningEffort.MEDIUM,
        allowedTools = setOf(
            VariantToolPolicy.TOOL_SEARCH_KNOWLEDGE_BASE,
            VariantToolPolicy.TOOL_READ_WORKSPACE_DOCUMENT,
            VariantToolPolicy.TOOL_INSPECT_CURRENT_SCREEN,
        ),
        maxRiskCap = VariantRiskCap.READ_ONLY,
        memoryNamespace = "ns_office_workspace",
        edgePreset = ScreenAnalysisPreset.GENERAL,
        promptOverlay = "当前处于办公助理专精态（只读）：先检索本地知识库与受审工作区文档证据，先给结论再列条理清晰的待办与文档摘要。",
        preferredCardType = TimelineCardKind.AGENT_BUBBLE,
    )

    val DEEP_RESEARCHER = MarsVariantManifest(
        variantId = ID_DEEP_RESEARCHER,
        displayBadge = "深度研报",
        origin = VariantOrigin.SEED,
        routingHints = listOf(
            "深度研报", "竞品分析", "行业分析", "文献综述", "多源研报",
        ),
        modelSlot = ModelRoleSlot.LONG_WRITING,
        reasoningEffort = ReasoningEffort.MEDIUM,
        allowedTools = setOf(
            VariantToolPolicy.TOOL_SEARCH_KNOWLEDGE_BASE,
            VariantToolPolicy.TOOL_READ_WORKSPACE_DOCUMENT,
            VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES,
        ),
        maxRiskCap = VariantRiskCap.READ_ONLY,
        memoryNamespace = "ns_deep_research",
        edgePreset = ScreenAnalysisPreset.GENERAL,
        promptOverlay = "当前处于深度研报专精态（只读）：优先多维拆解问题并引用本地资料与量化对比证据，清晰标注前提假设与局限。",
        preferredCardType = TimelineCardKind.AGENT_BUBBLE,
    )

    val SPECIALIZED_SEEDS: List<MarsVariantManifest> = listOf(
        OPS_ENGINEER,
        PRICE_BUYER,
        FRENCH_TUTOR,
        OFFICE_ASSISTANT,
        DEEP_RESEARCHER,
    )

    val ALL: List<MarsVariantManifest> = listOf(GENERAL) + SPECIALIZED_SEEDS

    val RESERVED_IDS: Set<String> = ALL.mapTo(linkedSetOf()) { it.variantId }

    fun byId(variantId: String?): MarsVariantManifest? =
        ALL.firstOrNull { it.variantId == variantId }
}
