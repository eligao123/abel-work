package org.mobileagent.v2.app.ui.input

/**
 * Display-only copy for the "模型与智能编排" settings section.
 *
 * Developer mode keeps the legacy L3/L2/L1 labels and diagnostics wording so
 * existing debugging workflows stay unchanged. Non-developer mode uses plain
 * language and never exposes internal tier names or shadow-validation wording.
 */
internal object ModelOrchestrationCopy {
    fun effortRowTitle(developerMode: Boolean): String =
        if (developerMode) "L3 主模型思考程度（复杂推理）" else "主模型思考程度（复杂推理）"

    fun flashEffortRowTitle(developerMode: Boolean): String =
        if (developerMode) "L2 快编排思考程度（Orchestration）" else "快速编排思考程度"

    fun orchestrationHint(developerMode: Boolean): String =
        if (developerMode) {
            "L3 负责多规格澄清、异常弹窗与结算核验；L2 负责快编排与常规步（默认自动低耗 + 前缀缓存）。"
        } else {
            "复杂问题交由主模型深入核验；常规步骤自动走快速编排（默认低耗 + 前缀缓存）。"
        }

    fun fastOrchestratorSwitchTitle(developerMode: Boolean): String =
        if (developerMode) "启用 L2 快编排（默认复用主模型）" else "启用快速编排（默认复用主模型）"

    fun chooseEffortDialogTitle(developerMode: Boolean): String =
        if (developerMode) "L3 主模型思考程度" else "主模型思考程度"

    fun chooseFlashEffortDialogTitle(developerMode: Boolean): String =
        if (developerMode) "L2 快编排思考程度" else "快速编排思考程度"

    fun flashModelRowTitle(developerMode: Boolean): String =
        if (developerMode) "L2 快编排模型覆写" else "快速编排模型覆写"

    fun flashModelDialogTitle(developerMode: Boolean): String =
        if (developerMode) "L2 快编排模型覆盖（可选）" else "快速编排模型覆盖（可选）"

    fun pathwayModeRowTitle(developerMode: Boolean): String =
        if (developerMode) "L1 符号通路模式" else "符号通路模式"

    fun pathwayModeDialogTitle(developerMode: Boolean): String = pathwayModeRowTitle(developerMode)

    fun pathwayModeLabel(modeName: String, developerLabel: String, developerMode: Boolean): String {
        if (developerMode) return developerLabel
        return when (modeName.uppercase()) {
            "SHADOW" -> "智能辅助路由试运行"
            "ACTIVE" -> "智能辅助路由已启用"
            "OFF" -> "关闭"
            else -> "标准模式"
        }
    }

    fun pathwayStatsText(compactLine: String?, developerMode: Boolean): String {
        if (compactLine.isNullOrBlank()) return "符号通路统计：暂不可用"
        val detail = if (developerMode) compactLine else naturalizePathwayStats(compactLine)
        return "符号通路统计：$detail"
    }

    private fun naturalizePathwayStats(raw: String): String = raw
        .replace("L1直通", "快速直通")
        .replace("L2快编排", "快速编排")
        .replace("L3慢脑", "深度核验")
        .replace("影子验证", "智能辅助路由")
        .replace("影子一致率", "辅助路由一致率")
        .replace("影子样本", "辅助路由样本")
        .replace("影子", "辅助路由")
        .replace("CAS ", "")
        .replace(Regex("""(?i)L[123]"""), "")
}