package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.model.ModelPoolProfile
import org.mobileagent.v2.app.model.ModelPoolSettingsPolicy
import org.mobileagent.v2.app.ui.edge.EdgeActivity
import org.mobileagent.v2.app.ui.edge.EdgeDock
import org.mobileagent.v2.app.ui.edge.EdgeGestureSignal
import org.mobileagent.v2.app.ui.edge.EdgeGestureTracker
import org.mobileagent.v2.app.ui.edge.EdgeSide
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.widget.MarsWorkbenchLayout
import java.io.File

/** Wave 2: theme/contrast, M8 fusion and redaction guards that keep the 3.1 polish from regressing. */
class MarsHorizonFusionWaveTest {
    private val palettes = listOf(
        "dark" to MarsThemeTokens.EYE_CARE_DARK,
        "warm" to MarsThemeTokens.EYE_CARE_DARK_WARM,
        "light" to MarsThemeTokens.EYE_CARE_LIGHT,
    )

    @Test
    fun horizonPresentationUsesTheSelectedMarsPaletteDirectly() {
        val activity = source("MainActivity.kt")
        assertTrue(activity.contains("timelineSection.applyPalette(palette)"))
        assertTrue(activity.contains("base = base,"))
        assertFalse(activity.contains("palette.monochrome()"))
        assertFalse(activity.contains("base.monochrome()"))
        assertTrue(MarsColorMath.contrastRatio(
            MarsThemeTokens.EYE_CARE_DARK_WARM.textPrimary,
            MarsThemeTokens.EYE_CARE_DARK_WARM.bgCanvas,
        ) >= 12.0)
    }

    @Test
    fun horizonImeFadeHidesParticlesWithoutFlatteningTheirWaveAmplitude() {
        val horizon = source("ui/widget/MarsHorizonView.kt")
        val draw = horizon.substringAfter("private fun drawRibbon(")
        val amplitude = horizon.substringAfter("amplitudeScale = ").substringBefore("morphProgress =")
        assertFalse(amplitude.contains("imeFade"))
        assertTrue(draw.contains("if (imeFade <= 0.01f) return"))
        assertTrue(draw.contains("* imeFade * 255f"))
        assertTrue(draw.contains("particleField.morphDepth[i]"))
        assertFalse(horizon.contains("IDLE_AMBIENT_SLEEP_MS"))
        assertTrue(horizon.contains("NON_HOME_AMBIENT_SLEEP_MS = 12_000L"))
    }

    @Test
    fun horizonParticleOverlayDoesNotClearTheThemeCanvas() {
        val source = source("ui/widget/MarsHorizonView.kt")
        val particles = source.substringAfter("private inner class Particles(")
        assertFalse(particles.contains("PorterDuff.Mode.CLEAR"))
        assertFalse(particles.contains("PorterDuff.Mode.SRC"))
        assertFalse(particles.contains("drawColor("))
        assertTrue(particles.contains("top * bottom * (1f - home)"))
        assertTrue(particles.contains("spec.protectedAlpha(focus, readingCap, readingZone)"))
        assertTrue(source.contains("canvas.drawColor(palette.bgCanvas)"))
    }

    @Test
    fun plusToolGridUsesSevenDistinctLinearActionsAndWrapContentRows() {
        val composer = source("ui/widget/MarsDualModeComposerView.kt")
            .substringAfter("private fun renderQuickToolActions()")
            .substringBefore("private fun showComposerModeMenu()")
        val actionDrawables = listOf(
            "horizon_search", "horizon_file", "horizon_phone_wave", "horizon_workstation",
            "horizon_report", "horizon_fingerprint", "horizon_command",
        )
        assertTrue(actionDrawables.all(composer::contains))
        assertTrue(composer.contains("minHeight = dp(68)"))
        assertTrue(composer.contains("includeFontPadding = false"))
        assertTrue(composer.contains("height = LayoutParams.WRAP_CONTENT"))
    }

    @Test
    fun capsuleBoundariesAreVisibleOnTheCanvasInEveryTheme() {
        for ((name, palette) in palettes) {
            val border = MarsWorkbenchLayout.capsuleBorder(palette)
            val ratio = MarsColorMath.contrastRatio(border, palette.bgCanvas)
            assertTrue(ratio >= MarsWorkbenchLayout.MIN_BOUNDARY_CONTRAST, "$name capsule border $ratio")
            val rgb = border and 0xFFFFFF
            assertTrue(rgb != 0x000000 && rgb != 0xFFFFFF)
        }
        // The hairline alone is what made daytime capsules look borderless.
        assertTrue(MarsColorMath.contrastRatio(MarsThemeTokens.EYE_CARE_LIGHT.borderSubtle, MarsThemeTokens.EYE_CARE_LIGHT.bgCanvas) < 1.8)
    }

    @Test
    fun accessibilityRecoveryBannerAndSolidFillTextStayReadableAndNeverPureWhite() {
        for ((name, palette) in palettes) {
            val fill = palette.badgeContainer(MarsSemantic.WARNING)
            assertTrue(MarsColorMath.contrastRatio(palette.inkWarning, fill) >= 4.5, "$name warning banner")
        }
        assertNotEquals(0xFFFFFF, MarsThemeTokens.SOLID_FILL_TEXT and 0xFFFFFF)
        assertNotEquals(0x000000, MarsThemeTokens.SOLID_FILL_TEXT and 0xFFFFFF)
    }

    @Test
    fun modelPoolSummaryNeverShowsThePhysicalEndpoint() {
        val profile = ModelPoolProfile(
            profileId = "fast-backup", displayName = "极速备用",
            baseUrl = "https://private-node.example.test/v1", model = "fast-mini",
            apiKey = "sk-backup-fast-router-9999", supportsTools = false, supportsVision = false,
            timeoutSeconds = 10, enabled = true,
        )
        val summary = ModelPoolSettingsPolicy.formatProfileSummary(profile)
        assertFalse(summary.contains("private-node"), summary)
        assertFalse(summary.contains("example.test"), summary)
        assertFalse(summary.contains("https://"), summary)
        assertFalse(summary.contains("sk-backup-fast-router-9999"), summary)
        assertTrue(summary.contains("fast-mini"))
    }

    @Test
    fun edgeHandleDefaultsToTheThumbArcAndDescribesItsRealGestures() {
        assertEquals(EdgeSide.RIGHT, EdgeDock.DEFAULT.side)
        assertEquals(0.64f, EdgeDock.DEFAULT.yFraction, 1e-4f)
        assertEquals(EdgeDock.DEFAULT, EdgeDock.decode(EdgeDock.DEFAULT.encode()))
        // Long press is still the emergency stop (contract), so the spoken description must say so.
        val tracker = EdgeGestureTracker(1f) { EdgeSide.RIGHT }
        tracker.down(0f, 0f, 0L)
        assertEquals(EdgeGestureSignal.EmergencyStop, tracker.longPressCheck(500L))
        val overlay = source("ui/widget/MarsEdgePanelOverlayView.kt")
        assertTrue(overlay.contains("紧急停止"))
        assertFalse(overlay.contains("长按或拖动调整位置"))
        assertEquals(EdgeActivity.IDLE, EdgeActivity.valueOf("IDLE"))
    }

    @Test
    fun noHardcodedDarkPalettesOrPureWhiteSurvivesInThemedSurfaces() {
        assertFalse(source("ui/widget/MarsSoulArchiveView.kt").contains("EYE_CARE_DARK"))
        val activity = source("MainActivity.kt")
        val recoveryBar = activity.substringAfter("accessibilityRecoveryBar = LinearLayout(this).apply {").substringBefore("mainColumn.addView(accessibilityRecoveryBar")
        assertFalse(recoveryBar.contains("EYE_CARE_DARK"))
        assertTrue(activity.substringAfter("private fun applyThemePalette(").substringBefore("applySystemBarTheme(palette)").contains("accessibilityRecoveryBar"))
        val emergency = activity.substringAfter("EmergencyPanelView(").substringBefore("requestLocation")
        assertTrue(emergency.contains("themeController.palette("), "emergency tools must honour warm-night text")
        for (file in listOf("TaskPanels.kt", "VoicePanelSection.kt", "PriceCompareCardSection.kt", "quant/QuantPanelView.kt", "terminal/WorkstationPanelView.kt")) {
            assertFalse(source(file).contains("Color.WHITE"), "$file must not hard-code pure white")
        }
        assertTrue(source("ChatSessionUiController.kt").contains("dialogHost.palette()"))
    }

    @Test
    fun swarmCardKeepsRoleNamesReadableAndSkipsRedundantRebuilds() {
        val card = source("ui/widget/MarsSwarmTraceCardView.kt")
        val row = card.substringAfter("private fun buildRoleRowView(").substringBefore("private fun applyExpandedVisibility")
        assertTrue(row.contains("orientation = VERTICAL"), "tier/effort must sit on a second line")
        assertFalse(row.contains("tierChip") || row.contains("effortChip"))
        assertTrue(card.substringAfter("fun bind(").substringBefore("render(animateBody = false)").contains("return"))
        assertTrue(card.contains("MarsMatteSurfacePolicy.resolve"))
        assertTrue(card.contains("MarsType.TABULAR_NUMS"))
    }

    @Test
    fun wave2TouchTargetsDialogsSystemBarsAndOffMainEmergencyIoAreWired() {
        val activity = source("MainActivity.kt")
        val recoveryBar = activity.substringAfter("accessibilityRecoveryBar = LinearLayout(this).apply {")
            .substringBefore("mainColumn.addView(accessibilityRecoveryBar")
        assertFalse(recoveryBar.contains("dp(44)"), "recovery bar must meet >= 48dp touch target")
        assertTrue(recoveryBar.contains("touchHeightDp(elderUi)"))

        val emergencyDialog = activity.substringAfter("onOpenEmergencyTools = {")
            .substringBefore("onRequestFullExit =")
        assertFalse(emergencyDialog.contains("android.app.AlertDialog.Builder"), "emergency dialog must use themed host")
        assertTrue(emergencyDialog.contains("panelDialog()") && emergencyDialog.contains("showThemed(onDismiss"))

        val variantSheet = activity.substringAfter("private fun showVariantControlSheet()")
            .substringBefore("private fun showAttachmentPicker()")
        assertFalse(variantSheet.contains("dialog.setOnDismissListener"), "must not clobber MainDialogHost dismiss cleanup")
        assertTrue(variantSheet.contains("showThemed(onDismiss"))

        val sysBars = activity.substringAfter("private fun applySystemBarTheme(")
            .substringBefore("private fun updateModelStatus(")
        assertTrue(sysBars.contains("SYSTEM_UI_FLAG_LIGHT_STATUS_BAR"), "API < 30 must keep light status bar icons readable")

        val composer = source("ui/widget/MarsDualModeComposerView.kt")
        assertFalse(composer.contains("minWidth = dp(36)"), "clearDraftButton must meet >= 48dp touch target")
        assertFalse(composer.contains("LayoutParams(dp(36), touchTarget)"))
        val composerPalette = composer.substringAfter("fun applyPalette(next: MarsPalette)")
            .substringBefore("fun dispatch(event: ComposerEvent)")
        assertTrue(composerPalette.contains("MarsMatteSurfacePolicy.resolve"))
        assertTrue(composerPalette.contains("slashSuggestionPanel.childCount"))

        val emergency = source("offline/EmergencyPanelView.kt")
        assertTrue(emergency.contains("bearingInput.setTextColor(palette.textPrimary)"))
        assertTrue(emergency.contains("distanceInput.setTextColor(palette.textPrimary)"))
        assertTrue(emergency.contains("MarsMatteSurfacePolicy.resolve"))
        assertTrue(emergency.contains("ioExecutor.execute"))
        assertTrue(emergency.contains("MarsLegacyPanelStyler.apply(this, palette)"))

        val soul = source("ui/widget/MarsSoulArchiveView.kt")
        assertTrue(soul.contains("MarsType.TABULAR_NUMS"))
        assertTrue(soul.contains("MarsMatteSurfacePolicy.resolve"))
        assertTrue(soul.contains("minWidth = dp(48)"))
        assertTrue(soul.contains("MarsDrawables.roundedRect"))
        assertFalse(soul.contains("MarsDrawables.capsule"))

        val sessionCtrl = source("ChatSessionUiController.kt")
        assertTrue(sessionCtrl.contains("onSessionChanged("))
        val renameFn = sessionCtrl.substringAfter("private fun showRenameSessionDialog(")
            .substringBefore("private fun showSessionTopicDialog(")
        assertTrue(renameFn.contains("host.setTopicTitle("))
        assertTrue(renameFn.contains("context.dp(48)"))

        val dialogHost = source("MainDialogHost.kt")
        assertTrue(dialogHost.contains("onDismiss: (() -> Unit)? = null"))
        assertTrue(dialogHost.contains("onDismiss?.invoke()"))
    }

    @Test
    fun performanceShaderAndPathCachesAsrSeparationAndLinearVectorsHold() {
        val drawables = source("ui/widget/MarsDrawables.kt")
        val ringDraw = drawables.substringAfter("class MarsAtmosphericRingDrawable").substringAfter("override fun draw(canvas: Canvas)")
        assertFalse(ringDraw.contains("LinearGradient("), "MarsAtmosphericRingDrawable.draw must reuse cached shader")

        val sheet = source("ui/widget/HorizonToolSheet.kt")
        val sheetSymbol = sheet.substringAfter("private fun symbol(").substringBefore("fun favorites(")
        assertFalse(sheetSymbol.contains("PathParser.createPathFromPathData"), "Tool paths must be statically cached")
        assertTrue(sheet.contains("companion object"))

        val composer = source("ui/widget/MarsDualModeComposerView.kt")
        assertTrue(composer.substringAfter("override fun onVisibilityAggregated(").substringBefore("override fun onWindowFocusChanged(").contains("stopGlowFrames()"))
        assertTrue(composer.substringAfter("override fun onWindowFocusChanged(").substringBefore("private fun cancelKeypadIme(").contains("stopGlowFrames()"))

        val sherpa = source("voice/plugins/SherpaOnnxAsrEngine.kt")
        assertFalse(sherpa.contains("onPartial(\"正在本地识别…\")"), "Status hint must not flow through onPartial")
        assertTrue(sherpa.contains("onStatusHint(LOCAL_RECOGNIZING_STATUS_HINT)"))

        val resDir = listOf(File("src/main/res"), File("app/src/main/res")).first(File::isDirectory)
        val dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        for (name in listOf(
            "horizon_drawer.xml", "horizon_chevron_down.xml", "horizon_plus.xml",
            "horizon_thinking.xml", "horizon_mic.xml", "horizon_sun.xml", "horizon_moon.xml", "horizon_new_chat.xml",
        )) {
            val file = File(resDir, "drawable/$name")
            assertTrue(file.isFile, "Missing $name")
            val raw = file.readText()
            assertFalse(raw.contains("#000000", ignoreCase = true))
            assertFalse(raw.contains("#FFFFFF", ignoreCase = true))
            dbf.newDocumentBuilder().parse(file)
        }

        val themeCtrl = source("ui/theme/MarsThemeController.kt")
        val setModeBody = themeCtrl.substringAfter("fun setMode(").substringBefore("fun toggleLightDark(")
        assertFalse(setModeBody.contains("applyNightOverride"), "setMode must not trigger UiModeManager activity recreation")
        assertFalse(setModeBody.contains("setApplicationNightMode"))

        val estopFn = composer.substringAfter("fun setEmergencyStopVisible(").substringBefore("private fun renderEmergencyStop(")
        assertTrue(estopFn.contains("renderDictationButton()"), "setEmergencyStopVisible must re-evaluate dictation mic visibility")

        val horizonView = source("ui/widget/MarsHorizonView.kt")
        assertFalse(horizonView.contains("width * 0.75f"), "Particles must use Artwork shared sun coordinates")
        assertTrue(horizonView.contains("postInvalidateOnAnimation()"), "Horizon particles must pace at display VSYNC")

        val timeline = source("ui/widget/MarsUnifiedTimelineSection.kt")
        assertFalse(timeline.contains("sceneHeightAnimator"), "fitHomeScene must resize synchronously without self-cancelling animator")
        assertTrue(timeline.contains("bottom - top != oldBottom - oldTop"), "Layout listener must guard on height changes")
        assertTrue(timeline.contains("starterPillsBox.height == 0"), "fitHomeScene must wait for starterPillsBox initial measurement")
        assertTrue(timeline.contains("scene.isInLayout"), "applySceneHeight must defer layout changes during layout pass")
        val hideKbFn = source("MainActivity.kt").substringAfter("private fun hideSoftKeyboard()").substringBefore("private fun cycleThinkingModeFromComposer()")
        assertTrue(hideKbFn.contains("clearInputFocus()"), "hideSoftKeyboard must clear lingering EditText focus")
    }

    @Test
    fun persistentHorizonAndFieldStageWiringPreventHistoryLoadingFlash() {
        val timeline = source("ui/widget/MarsUnifiedTimelineSection.kt")
        assertTrue(timeline.contains("timelineRoot.addView(horizon"))
        assertTrue(timeline.contains("setBackgroundColor(android.graphics.Color.TRANSPARENT)"))
        assertTrue(timeline.contains("horizon.setFieldStage(decision.stage, decision.semantic, decision.immediate)"))
        assertTrue(timeline.contains("horizon.setScrollParallax(scrollY)"))
        assertTrue(timeline.contains("MarsFieldChoreographer.resolve("))
        assertFalse(timeline.contains("scene.addView(horizon"))
    }

    @Test
    fun historyLoadingWithNonEmptyTimelineStillRequestsGatherTransition() {
        val source = source("ui/widget/MarsFieldChoreographer.kt")
        assertTrue(source.contains("if (empty || loadingHistory)"))
        assertTrue(source.contains("if (loadingHistory) MarsFieldStage.NEW_CHAT_GATHER"))
        assertTrue(source.contains("class MarsFieldTransition"))
        assertTrue(source.contains("dampedFraction"))
        val timeline = source("ui/widget/MarsUnifiedTimelineSection.kt")
        val status = timeline.substringAfter("private fun rebindTimelineStatus()")
            .substringBefore("private fun rebindPersistedMessages")
        assertTrue(status.contains("empty = status == ConversationTimelineStatus.EMPTY"))
        assertTrue(status.contains("loadingHistory = status == ConversationTimelineStatus.LOADING_HISTORY"))
        assertTrue(status.contains("horizon.setFieldStage"))
    }

    @Test
    fun transparencySurvivesPaletteRebindAndHorizonStageUsesThreeDimensionalOcclusion() {
        val timeline = source("ui/widget/MarsUnifiedTimelineSection.kt")
        val build = timeline.substringAfter("fun build()").substringBefore("private fun")
        assertTrue(build.contains("container.setBackgroundColor(android.graphics.Color.TRANSPARENT)"))
        val palette = timeline.substringAfter("fun applyPalette(")
        assertTrue(palette.contains("scrollView.setBackgroundColor(android.graphics.Color.TRANSPARENT)"))
        assertTrue(palette.contains("container.setBackgroundColor(android.graphics.Color.TRANSPARENT)"))
        val horizon = source("ui/widget/MarsHorizonView.kt")
        assertTrue(horizon.contains("drawHemisphere("))
        assertTrue(horizon.contains("front = false"))
        assertTrue(horizon.contains("front = true"))
        assertTrue(horizon.contains("drawCore("))
        assertFalse(horizon.substringAfter("private fun drawField(").substringBefore("private fun drawHemisphere(").contains("chatOverlayAlpha("),
            "chat contrast opacity is cached outside the frame draw path")
        assertTrue(horizon.contains("postInvalidateOnAnimation()"))
        val particle = source("ui/widget/HorizonParticleField.kt")
        assertTrue(particle.contains("const val SPHERE_COUNT = 128"))
        assertTrue(particle.contains("fun step(dtSec: Float, voiceLevel: Float, idleFade: Float = 1f)"))
    }

    private fun source(path: String): String {
        val root = sequenceOf(File("src/main/kotlin/org/mobileagent/v2/app"), File("app/src/main/kotlin/org/mobileagent/v2/app")).first(File::isDirectory)
        return File(root, path).readText()
    }
}
