package org.mobileagent.v2.app.funnel

import org.mobileagent.v2.app.orchestration.OrchestrationDecision
import java.text.Normalizer

data class MarsSelfStatusSnapshot(
    val accessibilityConnected: Boolean,
    val elderCareMode: Boolean,
    val developerToolsEnabled: Boolean,
    val emergencyStopped: Boolean,
    val mainModel: String,
    val mainEffort: String,
    val fastOrchestratorEnabled: Boolean,
    val fastModel: String,
    val fastEffort: String,
    val localModelStateLabel: String,
    val pathwayModeLabel: String,
    val activeTaskRunning: Boolean,
    val pathwayStatsSummary: String? = null,
) {
    fun formatReport(): String = buildString {
        appendLine("Abel 本机运行状态（0 Token 自检）：")
        appendLine("• 无障碍控机：${if (accessibilityConnected) "已连接" else "未开启"}")
        appendLine("• 体验模式：${if (elderCareMode) "关怀模式" else "标准模式"} · 开发者工具：${if (developerToolsEnabled) "已开启" else "关闭"}")
        appendLine("• 急停状态：${if (emergencyStopped) "已触发急停" else "正常待命"} · 前台任务：${if (activeTaskRunning) "运行中" else "空闲"}")
        appendLine("• L1 符号通路：$pathwayModeLabel")
        if (!pathwayStatsSummary.isNullOrBlank()) {
            appendLine("• 通路与漏斗统计：$pathwayStatsSummary")
        }
        appendLine("• L2 快编排：${if (fastOrchestratorEnabled) "$fastModel (effort=$fastEffort)" else "已关闭"} · 端侧本地模型：$localModelStateLabel")
        append("• L3 强慢脑：$mainModel (effort=$mainEffort)")
    }.trim()
}

/**
 * L0 deterministic local sentinel (<50ms / 0-Token) intercepting Mars self-diagnostics,
 * storage inspection, safe cache/ledger cleanup, and local permission/runtime status queries.
 */
class LocalIntentSentinel(
    private val storageInspector: MarsSelfStorageInspector,
    private val statusProvider: () -> MarsSelfStatusSnapshot,
) {
    fun tryHandle(rawUtterance: String): OrchestrationDecision.DirectReply? {
        val text = Normalizer.normalize(rawUtterance.trim(), Normalizer.Form.NFKC)
        if (text.isEmpty() || text.length > 120) return null
        return when {
            STORAGE_CLEANUP_QUERY.containsMatchIn(text) -> {
                val report = storageInspector.cleanupSafeStorage().formatReport()
                OrchestrationDecision.DirectReply(report, zeroToken = true)
            }
            STORAGE_INSPECT_QUERY.containsMatchIn(text) -> {
                val report = storageInspector.inspect().formatReport()
                OrchestrationDecision.DirectReply(report, zeroToken = true)
            }
            SELF_STATUS_QUERY.containsMatchIn(text) -> {
                val report = statusProvider().formatReport()
                OrchestrationDecision.DirectReply(report, zeroToken = true)
            }
            else -> null
        }
    }

    companion object {
        private val STORAGE_INSPECT_QUERY = Regex(
            """(?i)(?:abel|mars|自己|自身|应用|你).{0,14}(?:存[储儲]|空间|占[用了]?多少|体积|大小|明细|账本大小)|(?:800\s*m|几百\s*m|存[储儲]|空间).{0,10}(?:用在哪|占在哪|明细|分布|去哪了)|(?:查(?:看|一下)?|看看).{0,6}(?:abel|mars)?(?:存[储儲]|空间)明细""",
        )
        private val STORAGE_CLEANUP_QUERY = Regex(
            """(?i)(?:清理|清除|释放|压缩|瘦身).{0,12}(?:abel|mars|本地|本机|旧)?(?:缓存|旧账本|审计记录|审计日志|存[储儲]|空间)""",
        )
        private val SELF_STATUS_QUERY = Regex(
            """(?i)^(?:请|帮我|查一下|看看|看一下)?\s*(?:(?:abel|mars)\s*)?(?:无障碍(?:服务)?(?:开了吗|连上了吗|状态)|权限状态|急停状态|当前(?:是什么|的)?(?:模式|运行状态|模型配置|分层状态)|快编排状态|本地模型状态|通路(?:状态|统计|命中率)|影子(?:验证|统计|一致率)|漏斗统计)[\s？?。！!]*$""",
        )
    }
}
