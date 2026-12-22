package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.screen.ScreenAnalysisPreset
import org.mobileagent.v2.app.screen.ScreenCaptureMode
import org.mobileagent.v2.app.ui.edge.EdgeDock
import org.mobileagent.v2.app.ui.edge.EdgeEffect
import org.mobileagent.v2.app.ui.edge.EdgePanelChromePolicy
import org.mobileagent.v2.app.ui.edge.EdgePanelEntrySpec
import org.mobileagent.v2.app.ui.edge.EdgePanelFocusPolicy
import org.mobileagent.v2.app.ui.edge.EdgePanelStateMachine
import org.mobileagent.v2.app.ui.edge.EdgeTaskInputLayoutSpec
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import java.io.File

class EdgePanelV7ContractTest {
    private fun source(name: String): String {
        val root = sequenceOf(File("src/main/kotlin/org/mobileagent/v2/app"), File("app/src/main/kotlin/org/mobileagent/v2/app"))
            .first(File::isDirectory)
        return File(root, name).readText()
    }

    @Test
    fun taskInputUsesTwoRowsWithFullWidthInputAndRightAlignedActions() {
        assertEquals("输入任务...", EdgeTaskInputLayoutSpec.HINT_ZH)
        assertEquals(2, EdgeTaskInputLayoutSpec.MIN_LINES)
        assertEquals(4, EdgeTaskInputLayoutSpec.MAX_LINES)
        assertTrue(EdgeTaskInputLayoutSpec.FULL_WIDTH_INPUT)
        assertTrue(EdgeTaskInputLayoutSpec.VERTICAL_SCROLL)
        assertTrue(EdgeTaskInputLayoutSpec.TWO_ROW_LAYOUT)
        assertTrue(EdgeTaskInputLayoutSpec.ACTION_ROW_RIGHT_ALIGNED)
        assertEquals(8, EdgeTaskInputLayoutSpec.ACTION_GAP_DP)
        assertEquals(listOf("收起", "发送"), EdgeTaskInputLayoutSpec.actionRowLabels)
        assertEquals("IME_ACTION_SEND", EdgeTaskInputLayoutSpec.IME_ACTION)

        val overlay = source("ui/widget/MarsEdgePanelOverlayView.kt")
        assertTrue(overlay.contains("minLines = EdgeTaskInputLayoutSpec.MIN_LINES"))
        assertTrue(overlay.contains("maxLines = EdgeTaskInputLayoutSpec.MAX_LINES"))
        assertTrue(overlay.contains("imeOptions = EditorInfo.IME_ACTION_SEND"))
        assertTrue(overlay.contains("orientation = LinearLayout.VERTICAL"))
        assertTrue(overlay.contains("gravity = Gravity.END or Gravity.CENTER_VERTICAL"))
        assertTrue(overlay.contains("LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT"))
        assertTrue(overlay.contains("marginStart = dp(EdgeTaskInputLayoutSpec.ACTION_GAP_DP)"))
        assertTrue(overlay.contains("expandedScroll"))
        assertFalse(overlay.contains("taskInputRow.addView(taskInput, LinearLayout.LayoutParams(0"))
    }

    @Test
    fun sidebarHidesManualModeControlsAndKeepsAutomaticDefaultRouting() {
        val hidden = listOf("通用分析", "法语精讲", "智能双轨")
        for (label in hidden) {
            assertFalse(EdgePanelEntrySpec.isVisibleLabel(label), "manual control must not be visible: $label")
            assertFalse(EdgePanelEntrySpec.isManualModeControlVisible(label))
        }
        assertTrue(EdgePanelEntrySpec.isVisibleLabel("物理急停"))
        assertTrue(EdgePanelEntrySpec.isVisibleLabel("输入任务..."))
        assertTrue(EdgePanelEntrySpec.isVisibleLabel("分析当前页"))
        assertTrue(EdgePanelEntrySpec.isVisibleLabel("拼多屏（最多 4 屏）"))
        assertTrue(EdgePanelEntrySpec.isVisibleLabel("发任务"))
        assertTrue(EdgePanelEntrySpec.isVisibleLabel("回到 Abel 对话"))
        assertEquals(ScreenAnalysisPreset.GENERAL, EdgePanelEntrySpec.defaultAnalysisPreset)
        assertEquals(ScreenCaptureMode.AUTO, EdgePanelEntrySpec.defaultCaptureMode)

        val overlay = source("ui/widget/MarsEdgePanelOverlayView.kt")
        assertFalse(overlay.contains("analyzePresetButton"))
        assertFalse(overlay.contains("analyzeModeButton"))
        assertFalse(overlay.contains("analyzeOptionsRow"))
        assertFalse(overlay.contains("智能双轨"))
        assertTrue(overlay.contains("preset = EdgePanelEntrySpec.defaultAnalysisPreset"))
        assertTrue(overlay.contains("captureMode = EdgePanelEntrySpec.defaultCaptureMode"))

        val sm = EdgePanelStateMachine(EdgeDock.DEFAULT)
        sm.onGesture(org.mobileagent.v2.app.ui.edge.EdgeGestureSignal.Tap, 1_000L)
        val start = sm.onAnalyzeScreenTapped(1_100L).filterIsInstance<EdgeEffect.StartScreenAnalysis>().single()
        assertEquals(ScreenAnalysisPreset.GENERAL, start.preset)
        assertEquals(ScreenCaptureMode.AUTO, start.captureMode)
    }

    @Test
    fun sidebarAndResultOverlayChromeMatchesV7MonochromeTokens() {
        val light = EdgePanelChromePolicy.resolve(MarsThemeTokens.EYE_CARE_LIGHT)
        assertEquals(0xFFEFEFED.toInt(), light.surface)
        assertEquals(0xFFE5E5E2.toInt(), light.control)
        assertEquals(0xFFD4D4D0.toInt(), light.border)
        assertEquals(0xFF181817.toInt(), light.primaryText)
        assertEquals(0xFF181817.toInt(), light.primaryFill)
        assertEquals(0xFFF5F5F3.toInt(), light.inverseText)
        assertEquals(0xFF5C5C58.toInt(), light.secondaryText)
        assertEquals(0xFF8A8A85.toInt(), light.hintText)

        val dark = EdgePanelChromePolicy.resolve(MarsThemeTokens.EYE_CARE_DARK)
        assertEquals(0xFF1E1E1C.toInt(), dark.surface)
        assertEquals(0xFF292927.toInt(), dark.control)
        assertEquals(0xFF343431.toInt(), dark.border)
        assertEquals(0xFFF2F2EF.toInt(), dark.primaryText)
        assertEquals(0xFFF2F2EF.toInt(), dark.primaryFill)
        assertEquals(0xFF161615.toInt(), dark.inverseText)
        assertEquals(0xFFB3B3AE.toInt(), dark.secondaryText)
        assertEquals(0xFF7A7A75.toInt(), dark.hintText)

        for (chrome in listOf(light, dark)) {
            for (color in chrome.allColors) {
                assertEquals(255, MarsColorMath.alpha(color), "overlay chrome must be opaque")
                assertFalse(EdgePanelChromePolicy.isPureBlackOrWhite(color), "pure black/white is forbidden")
                assertTrue(EdgePanelChromePolicy.chroma(color) <= 8, "chroma must stay <= 8")
                assertTrue(EdgePanelChromePolicy.isMonochromeOpaque(color, requireOpaque = true))
            }
            assertTrue(MarsColorMath.contrastRatio(chrome.inverseText, chrome.primaryFill) >= 4.5)
            val matte = MarsMatteSurfacePolicy.resolve(
                if (chrome.isDark) MarsThemeTokens.EYE_CARE_DARK else MarsThemeTokens.EYE_CARE_LIGHT,
                thirdPartyOverlay = true,
                elevated = true,
            )
            assertEquals(255, matte.surfaceAlpha)
            assertEquals(255, MarsColorMath.alpha(matte.surfaceColor))
            assertTrue(EdgePanelChromePolicy.isMonochromeOpaque(matte.surfaceColor, requireOpaque = true))
        }

        val resultOverlay = source("ui/widget/MarsScreenAnalysisResultOverlay.kt")
        assertTrue(resultOverlay.contains("EdgePanelChromePolicy.resolve(palette)"))
        assertTrue(resultOverlay.contains("MarsMatteSurfacePolicy.resolve"))
        assertFalse(resultOverlay.contains("#000000"))
        assertFalse(resultOverlay.contains("#FFFFFF"))
        assertFalse(resultOverlay.contains("Color.BLACK"))
        assertFalse(resultOverlay.contains("Color.WHITE"))
    }

    @Test
    fun taskInputFocusFlagsAreRemovedAndRestoredSynchronously() {
        val notFocusable = 0x00000008
        val notTouchModal = 0x00000020
        val base = notFocusable or notTouchModal or 0x00000100
        val focused = EdgePanelFocusPolicy.applyFocusable(base, true, notFocusable, notTouchModal)
        assertEquals(0, focused and notFocusable)
        assertTrue((focused and notTouchModal) != 0)
        assertTrue((focused and 0x00000100) != 0)
        val restored = EdgePanelFocusPolicy.applyFocusable(focused, false, notFocusable, notTouchModal)
        assertTrue((restored and notFocusable) != 0)
        assertEquals(0, restored and notTouchModal)
        assertTrue((restored and 0x00000100) != 0)

        val capsule = source("EmergencyStopCapsule.kt")
        assertTrue(capsule.contains("EdgePanelFocusPolicy.applyFocusable"))
        assertTrue(capsule.contains("SOFT_INPUT_ADJUST_RESIZE"))
        assertTrue(capsule.contains("updateWindowLayout(current)"))
    }
}