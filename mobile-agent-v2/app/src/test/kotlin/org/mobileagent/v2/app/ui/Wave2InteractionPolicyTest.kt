package org.mobileagent.v2.app.ui

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.composer.ComposerMorphMachine
import org.mobileagent.v2.app.ui.composer.TypingStopAction
import org.mobileagent.v2.app.ui.theme.MarsMotion
import org.mobileagent.v2.app.ui.timeline.MarsWorkbenchStateModel
import org.mobileagent.v2.app.ui.timeline.TopBarStatusInputs

class Wave2InteractionPolicyTest {
    private fun source(path: String): String =
        sequenceOf(File("src/main/kotlin"), File("app/src/main/kotlin"))
            .first(File::isDirectory).resolve("org/mobileagent/v2/app").resolve(path).readText()

    @Test
    fun streamingOnlyGenerationUsesStopGenerationSeparateFromEmergencyStop() {
        assertEquals(TypingStopAction.STOP_GENERATION, ComposerMorphMachine.typingStopAction(false, true))
        assertEquals(TypingStopAction.EMERGENCY_STOP, ComposerMorphMachine.typingStopAction(true, true))
        assertEquals(TypingStopAction.EMERGENCY_STOP, ComposerMorphMachine.typingStopAction(true, false))
        assertNull(ComposerMorphMachine.typingStopAction(false, false))

        val pureText = MarsWorkbenchStateModel.emergencyStopControls(TopBarStatusInputs(assistantGenerating = true))
        assertFalse(pureText.showComposer)
        assertTrue(pureText.showStopGeneration)
        val task = MarsWorkbenchStateModel.emergencyStopControls(
            TopBarStatusInputs(assistantGenerating = true, foregroundTaskRunning = true),
        )
        assertTrue(task.showComposer)
        assertFalse(task.showStopGeneration)

        val activity = source("MainActivity.kt")
        assertEquals(
            1,
            Regex("onStopGenerationClick = ::stopActiveTextGeneration").findAll(activity).count(),
        )
        assertTrue(activity.contains("composerView.setStopGenerationVisible(stop.showStopGeneration)"))
        val stopBody = activity.substringAfter("private fun stopActiveTextGeneration()")
            .substringBefore("private fun openOverlaySettings()")
        assertTrue(stopBody.contains("runtime.stopStreamingTextGeneration(sessionId)"))
        assertTrue(stopBody.contains("chatSessionUiController.reloadChatTimelineAsync()"))
        assertFalse(stopBody.contains("triggerKill"))
        assertFalse(stopBody.contains("emergencyStopBus"))

        val composer = source("ui/widget/MarsDualModeComposerView.kt")
        assertTrue(composer.contains("typingStop.contentDescription = \"停止生成\""))
        assertTrue(composer.contains("onStopGenerationClick?.invoke()"))
        assertTrue(composer.contains("fun setStopGenerationVisible(visible: Boolean)"))
    }

    @Test
    fun retryAndBannerAndEdgePanelWiringMatchWave2Contracts() {
        val composerController = source("ChatComposerController.kt")
        val retryBody = composerController.substringAfter("fun submitTimelineRetry(")
            .substringBefore("fun finishTimelineRetryRouting(")
        val clearIndex = retryBody.indexOf("runtime.modelPoolRouter.clearAllCooldowns()")
        val startIndex = retryBody.indexOf("host.startCloudTask(prompt, sandbox = false, retry = message)")
        assertTrue(clearIndex >= 0 && startIndex > clearIndex, "retry must clear cooldown before submitting")

        val activity = source("MainActivity.kt")
        val refreshBanner = activity.substringAfter("private fun refreshAccessibilityRecovery(")
            .substringBefore("internal fun canShowCareConfirmation")
        assertTrue(refreshBanner.contains("activeTab == MainTab.SETTINGS"))
        assertTrue(refreshBanner.contains("accessibilityRecoveryDismissed"))
        assertTrue(refreshBanner.contains("if (lastAccessibilityState != state)"))
        assertTrue(refreshBanner.contains("accessibilityRecoveryDismissed = false"))
        val bannerBuild = activity.substringAfter("accessibilityRecoveryBar = LinearLayout(this).apply {")
            .substringBefore("mainColumn.addView(accessibilityRecoveryBar")
        assertTrue(bannerBuild.contains("accessibilityRecoveryDismissButton"))
        assertTrue(bannerBuild.contains("关闭本次无障碍提示"))
        val dismissBlock = bannerBuild.substringAfter("accessibilityRecoveryDismissButton = TextView(this).apply {")
            .substringBefore("accessibilityRecoveryBar.addView(")
        assertTrue(dismissBlock.contains("accessibilityRecoveryDismissed = true"))
        assertFalse(dismissBlock.contains("runtime.accessibilityHealth"))

        val overlay = source("ui/widget/MarsEdgePanelOverlayView.kt")
        val scrollBlock = overlay.substringAfter("private val expandedScroll = ScrollView(context).apply {")
            .substringBefore("private val orbitBadge")
        assertTrue(scrollBlock.contains("setOnTouchListener"))
        assertTrue(scrollBlock.contains("machine.onInteraction(SystemClock.uptimeMillis())"))
        assertEquals(18_000L, MarsMotion.EDGE_AUTO_COLLAPSE_MS)
    }
}
