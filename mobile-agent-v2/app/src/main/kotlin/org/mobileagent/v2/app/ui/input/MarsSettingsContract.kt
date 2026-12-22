package org.mobileagent.v2.app.ui.input

import org.mobileagent.v2.app.ui.theme.MarsThemeMode
import org.mobileagent.v2.spi.feedback.FeedbackProfile

/** Top-level (Level 1) categories of the redesigned 3-level Mars Settings menu. */
internal enum class MarsSettingsSection(
    val title: String,
    val description: String,
) {
    MODEL_ORCHESTRATION("模型与智能编排", "模型连接 · L3/L2 思考程度 · L1 通路 · 预算"),
    VOICE_PERSONA("语音与交互风格", "交流风格 · 语言 · 音色 · 离线语音 · 实时引擎"),
    APPEARANCE_ISLAND("外观与灵动岛", "护眼主题 · 触觉反馈 · 灵动岛与通知"),
    SECURITY_STORAGE("安全、权限与存储", "权限状态 · 急停与支付 · 0-Token 存储清理"),
    DEVELOPER_DIAGNOSTICS("开发者与诊断", "开发者工具 · 模型覆写 · 账本与硬件签发"),
}

internal object MarsSettingsPresentation {
    fun sectionDescription(section: MarsSettingsSection, developerMode: Boolean): String {
        if (section != MarsSettingsSection.MODEL_ORCHESTRATION || developerMode) return section.description
        return "模型连接 · 自动路由与智能编排 · 预算"
    }

    fun modelOrchestrationSummary(
        modelShort: String,
        l3Label: String,
        l2Label: String,
        fastOrchestratorEnabled: Boolean,
        pathwayModeName: String,
        pathwayLabel: String,
        developerMode: Boolean,
    ): String {
        if (developerMode) {
            return "$modelShort · L3$l3Label / $l2Label · $pathwayLabel"
        }
        val routing = if (fastOrchestratorEnabled) "自动编排已开启" else "自动编排已关闭"
        val pathway = when (pathwayModeName.uppercase()) {
            "SHADOW" -> "智能辅助路由试运行"
            "ACTIVE" -> "智能辅助路由已启用"
            "OFF" -> "标准逐步执行"
            else -> "标准模式"
        }
        return "$modelShort · $routing · $pathway"
    }
}

internal object MarsSettingsOptions {
    val themes = listOf(
        MarsThemeMode.FOLLOW_SYSTEM to "跟随",
        MarsThemeMode.EYE_CARE_DARK to "深色",
        MarsThemeMode.EYE_CARE_LIGHT to "浅色",
    )
    val feedback = listOf(
        FeedbackProfile.STANDARD_LIGHT to "标准",
        FeedbackProfile.HAPTIC_ONLY to "柔和",
        FeedbackProfile.OFF to "静音",
    )
}

/** Immutable navigation state for Level 1 (home) <-> Level 2 (section) <-> Level 3 (dialogs/folds). */
internal data class MarsSettingsLayoutState(
    val activeSection: MarsSettingsSection? = null,
    val apiCredentialsExpanded: Boolean = false,
) {
    val isHome: Boolean get() = activeSection == null

    fun openSection(section: MarsSettingsSection): MarsSettingsLayoutState =
        copy(activeSection = section)

    fun navigateUp(): MarsSettingsLayoutState =
        copy(activeSection = null)

    fun toggleCredentials(): MarsSettingsLayoutState =
        copy(apiCredentialsExpanded = !apiCredentialsExpanded)

    companion object {
        fun initial(hasSavedApiKey: Boolean): MarsSettingsLayoutState =
            MarsSettingsLayoutState(
                activeSection = null,
                apiCredentialsExpanded = !hasSavedApiKey,
            )
    }
}
