package org.mobileagent.v2.app.ui

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.AccessibilityRecoveryBarState
import org.mobileagent.v2.app.ui.input.MarsSettingsPresentation
import org.mobileagent.v2.app.ui.input.MarsSettingsSection
import org.mobileagent.v2.app.ui.widget.MarsReadinessInput
import org.mobileagent.v2.app.ui.widget.MarsReadinessStateResolver

/** Source + pure-policy contracts for UX-SIMPLE-POLISH (managed phone polish, settings home, readiness card). */
class UxSimplePolishContractTest {

    private fun source(path: String): String {
        val root = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app"),
            File("app/src/main/kotlin/org/mobileagent/v2/app"),
        ).first(File::isDirectory)
        return File(root, path).readText()
    }

    @Test
    fun `readiness resolver hides when complete, elder-care, secondary page, or dismissed for same mask`() {
        assertEquals(3, MarsReadinessStateResolver.missingMask(false, false))
        assertEquals(1, MarsReadinessStateResolver.missingMask(false, true))
        assertEquals(2, MarsReadinessStateResolver.missingMask(true, false))
        assertEquals(0, MarsReadinessStateResolver.missingMask(true, true))

        assertEquals(
            "开始前还差 2 步：① 连接模型 ② 开启无障碍",
            MarsReadinessStateResolver.headline(3),
        )
        assertEquals("开始前还差 1 步：① 连接模型", MarsReadinessStateResolver.headline(1))
        assertEquals("开始前还差 1 步：② 开启无障碍", MarsReadinessStateResolver.headline(2))
        assertEquals("", MarsReadinessStateResolver.headline(0))

        val missingBoth = MarsReadinessInput(false, false, elderCare = false, homeVisible = true)
        assertTrue(MarsReadinessStateResolver.shouldShow(missingBoth))
        assertFalse(MarsReadinessStateResolver.shouldShow(missingBoth.copy(elderCare = true)))
        assertFalse(MarsReadinessStateResolver.shouldShow(missingBoth.copy(homeVisible = false)))
        assertFalse(MarsReadinessStateResolver.shouldShow(missingBoth.copy(dismissedMissingMask = 3)))
        assertTrue(MarsReadinessStateResolver.shouldShow(missingBoth.copy(dismissedMissingMask = 1)))

        val complete = MarsReadinessInput(true, true, elderCare = false, homeVisible = true)
        assertFalse(MarsReadinessStateResolver.shouldShow(complete))
    }

    @Test
    fun `readiness card uses matte palette, 48dp controls, dismissal per missing set, and zero WebView`() {
        val card = source("ui/widget/MarsReadinessCardView.kt")
        assertTrue(card.contains("MarsMatteSurfacePolicy.resolve("))
        assertTrue(card.contains("MarsDimens.MIN_TOUCH_TARGET_DP"))
        assertTrue(card.contains("MarsPalette"))
        assertTrue(card.contains("SharedPreferences"))
        assertTrue(card.contains("prefs.edit().remove(KEY_DISMISSED_MASK)"))
        assertTrue(card.contains("\"连接模型\""))
        assertTrue(card.contains("\"开启无障碍\""))
        assertTrue(card.contains("\"先不提醒\""))
        assertFalse(card.contains("WebView"))
        assertFalse(Regex("""(?:Color\.(?:BLACK|WHITE)|#(?:000000|ffffff|000|fff)|0x(?:FF000000|FFFFFFFF))""", RegexOption.IGNORE_CASE).containsMatchIn(card))

        val activity = source("MainActivity.kt")
        assertTrue(activity.contains("MarsReadinessCardView(this)"))
        assertTrue(activity.contains("refreshReadinessCard()"))
        assertTrue(activity.contains("activeTab == MainTab.CHAT && horizonHomeVisible"))
        assertTrue(activity.contains("card.onOpenModelSettings"))
        assertTrue(activity.contains("card.onOpenAccessibilitySettings"))
    }

    @Test
    fun `settings home groups rows under three calm headings and keeps plain subtitles`() {
        val settings = source("SettingsPanelSection.kt")
        val dailyIdx = settings.indexOf("val dailyCard = card(\"日常高频\")")
        val lookIdx = settings.indexOf("val lookCard = card(\"外观与语音\")")
        val safetyIdx = settings.indexOf("val safetyCard = card(\"安全与连接\")")
        assertTrue(dailyIdx >= 0 && lookIdx > dailyIdx && safetyIdx > lookIdx)
        val daily = settings.substring(dailyIdx, lookIdx)
        assertTrue(daily.contains("ManagedPhoneCopy.ENTRY_TITLE"))
        assertTrue(daily.contains("\"主动守望与定时任务\""))
        assertTrue(daily.contains("\"定时帮你留个心 · 有变化才提醒\""))
        assertTrue(settings.contains("ManagedPhoneCopy.plainTierSummary"))
        assertFalse(daily.contains("L0 只读 / L1 白名单代理"))

        val nonDeveloperSections = MarsSettingsSection.entries.map {
            MarsSettingsPresentation.sectionDescription(it, developerMode = false)
        }
        for (text in nonDeveloperSections) {
            for (jargon in listOf("L3", "L2", "L1", "Token", "账本", "硬件签发", "实时引擎")) {
                assertFalse(text.contains(jargon), "settings subtitle still contains technical jargon '$jargon': $text")
            }
        }
        assertEquals("说话风格 · 语言 · 音色 · 语音输入", MarsSettingsSection.VOICE_PERSONA.description)
    }

    @Test
    fun `elder care recovery banner has vertical breathing room and line spacing`() {
        assertTrue(AccessibilityRecoveryBarState.ELDER_BANNER_VERTICAL_PADDING_DP in 8..10)
        assertTrue(AccessibilityRecoveryBarState.ELDER_BANNER_LINE_SPACING_EXTRA_DP >= 2)
        val activity = source("MainActivity.kt")
        assertTrue(activity.contains("AccessibilityRecoveryBarState.ELDER_BANNER_VERTICAL_PADDING_DP"))
        assertTrue(activity.contains("AccessibilityRecoveryBarState.ELDER_BANNER_LINE_SPACING_EXTRA_DP"))
        assertTrue(activity.contains("setLineSpacing("))
        val elder = source("ElderCareHomeView.kt")
        assertTrue(elder.contains("setPadding(activity.dp(8), activity.dp(8), activity.dp(8), activity.dp(8))"))
    }

    @Test
    fun `primary onFill buttons never pair with subtle primaryActionFill and mode and memory copy stay clean`() {
        val readiness = source("ui/widget/MarsReadinessCardView.kt")
        assertFalse(readiness.contains("palette.primaryActionFill"))
        assertTrue(readiness.contains("palette.accentPrimary"))

        val managed = source("managed/ManagedPhonePanelView.kt")
        assertFalse(managed.contains("palette.primaryActionFill"))
        assertTrue(managed.contains("palette.accentPrimary"))

        val activity = source("MainActivity.kt")
        assertFalse(activity.contains(".setTitle(\"任务专精与变体控制\")"))

        val memory = source("ui/memory/MemoryHubWorkstreamPane.kt")
        assertTrue(memory.contains("\"继续对话\""))
        assertFalse(memory.contains("\"在对话中继续\""))
        assertTrue(memory.contains("minimumHeight = minTouchPx"))

        val dialogController = source("managed/ManagedPhoneDialogController.kt")
        val showDialogIdx = dialogController.indexOf("val shown = MarsLegacyPanelStyler.showDialog(builder, palette)")
        val postShowApplyIdx = dialogController.indexOf("view.applyPalette(palette)", startIndex = showDialogIdx.coerceAtLeast(0))
        assertTrue(showDialogIdx >= 0 && postShowApplyIdx > showDialogIdx)
        val styleDialogIdx = dialogController.indexOf("dialog?.let { MarsLegacyPanelStyler.styleDialog(it, palette) }")
        val postStylePanelApplyIdx = dialogController.indexOf("panel?.applyPalette(palette)", startIndex = styleDialogIdx.coerceAtLeast(0))
        assertTrue(styleDialogIdx >= 0 && postStylePanelApplyIdx > styleDialogIdx)
    }
}