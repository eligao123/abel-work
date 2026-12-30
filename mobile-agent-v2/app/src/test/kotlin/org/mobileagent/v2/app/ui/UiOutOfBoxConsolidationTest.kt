package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** Contracts for the P0+P1 UI/UX consolidation & out-of-the-box simplification wave. */
class UiOutOfBoxConsolidationTest {

    private fun source(relativePath: String): String {
        val root = sequenceOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first(File::isDirectory)
        return File(root, "org/mobileagent/v2/app/$relativePath").readText()
    }

    @Test
    fun `plus panel surfaces direct media tiles and folds execution preferences`() {
        val plus = source("ui/widget/HorizonPlusPanel.kt")
        assertTrue(plus.contains("Triple(\"拍照\", CAMERA_ICON_PATH)"))
        assertTrue(plus.contains("Triple(\"相册\", IMAGE_ICON_PATH)"))
        assertTrue(plus.contains("Triple(\"文件\", FILE_ICON_PATH)"))
        assertTrue(plus.contains("private var preferencesExpanded = false"))
        assertTrue(plus.contains("执行偏好 · "))
        assertTrue(plus.contains("visibility = if (preferencesExpanded) View.VISIBLE else View.GONE"))
        assertTrue(plus.contains("prefBody.addView(wrapFunctionRow(thinkingText"))
        assertTrue(plus.contains("prefBody.addView(wrapFunctionRow(planText"))
        assertTrue(plus.contains("prefBody.addView(buildFunctionRow(\"自主权限 · \$autonomySummary\""))
        assertFalse(plus.contains("buildFunctionRow(\"添加图片或文件\""))

        val main = source("MainActivity.kt")
        assertTrue(main.contains("onCamera = {"))
        assertTrue(main.contains("onPickImage = {"))
        assertTrue(main.contains("onPickFile = {"))
    }

    @Test
    fun `default auto autonomy badge stays hidden while full access warning remains visible`() {
        val main = source("MainActivity.kt")
        val fn = main.substringAfter("private fun refreshAutonomyBadge()")
            .substringBefore("private fun confirmFullExit()")
        assertTrue(fn.contains("MarsAutonomyLevel.SUPERVISED, MarsAutonomyLevel.AUTO -> composerView.setAutonomyBadge(null)"))
        assertTrue(fn.contains("MarsAutonomyLevel.FULL_ACCESS -> {"))
        assertTrue(fn.contains("warningTone = true"))
    }

    @Test
    fun `readiness card deduplicates active accessibility recovery bar and uses horizon back icon`() {
        val main = source("MainActivity.kt")
        val refreshReadiness = main.substringAfter("private fun refreshReadinessCard()")
            .substringBefore("internal fun refreshTopBarStatus()")
        assertTrue(refreshReadiness.contains("val recoveryVisible = ::accessibilityRecoveryBar.isInitialized && accessibilityRecoveryBar.visibility == View.VISIBLE"))
        assertTrue(refreshReadiness.contains("runtime.accessibilityConnected() || recoveryVisible"))

        val refreshRecovery = main.substringAfter("private fun refreshAccessibilityRecovery(")
            .substringBefore("internal fun canShowCareConfirmation()")
        assertTrue(refreshRecovery.contains("finally {"))
        assertTrue(refreshRecovery.contains("refreshReadinessCard()"))

        assertFalse(main.contains("R.drawable.ic_mars_back"))
        assertTrue(main.contains("R.drawable.horizon_back"))
    }

    @Test
    fun `settings model orchestration folds specialist cards inside advanced parameters`() {
        val settings = source("SettingsPanelSection.kt")
        val modelSection = settings.substringAfter("private fun buildModelOrchestrationSection()")
            .substringBefore("private fun buildVoicePersonaSection(")
        assertTrue(modelSection.contains("advancedParameters.addView(embeddingCard, cardLayout())"))
        assertTrue(modelSection.contains("advancedParameters.addView(poolCard, cardLayout())"))
        assertTrue(modelSection.contains("advancedParameters.addView(buildAgyAcpSection(), cardLayout())"))
        assertTrue(modelSection.contains("advancedParameters.addView(buildLocalTtsCatalogCard(), cardLayout())"))
        assertTrue(
            modelSection.indexOf("addView(buildLocalLlmCatalogCard(), cardLayout())") <
                modelSection.indexOf("addSettingsAdvancedFold(\"高级模型与预算参数\", advancedParameters)"),
        )
    }

    @Test
    fun `drawables and voiceprint particle engine avoid hardcoded color literals`() {
        val drawables = source("ui/widget/MarsDrawables.kt")
        assertFalse(drawables.contains("0xFFF2F2F2"))
        assertTrue(drawables.contains("MarsThemeTokens.SOLID_FILL_TEXT"))

        val voiceprint = source("ui/widget/VoiceprintParticleEngine.kt")
        assertFalse(voiceprint.contains("0xFF7A7A75"))
        assertFalse(voiceprint.contains("0xFF8A8A85"))
        assertFalse(voiceprint.contains("0xFF343431"))
        assertFalse(voiceprint.contains("0xFFD4D4D0"))
        assertTrue(voiceprint.contains("fun mutedRingColor(palette: MarsPalette): Int = palette.textHint"))
        assertTrue(voiceprint.contains("fun muteActiveFillColor(palette: MarsPalette): Int = palette.borderSubtle"))
    }
}
