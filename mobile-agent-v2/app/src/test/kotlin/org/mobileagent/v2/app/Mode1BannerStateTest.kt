package org.mobileagent.v2.app

import android.view.Gravity
import android.view.WindowManager.LayoutParams
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.Mode1BannerState.Presentation
import org.mobileagent.v2.app.progress.TaskProgressTracker
import org.mobileagent.v2.app.ui.input.DynamicIslandConfig
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsThemeMode
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens

class Mode1BannerStateTest {
    private val banner = Mode1BannerState()
    private val run = Mode1UserPause("task", "mars.app", setOf("home.app"), "shop.app").apply { activate(0L) }

    @Test
    fun activeMode1RunAndPreviewTakePriorityOverMarsAlerts() {
        val queue = DynamicIslandNotificationQueue()
        val alert = DynamicIslandNotification(
            "mars:screen-risk", "com.termux", "Mars", "Mars 看屏结果", "普通结果", openMarsAlert = { true },
        )
        fun attempt(mode1: Boolean, preview: Boolean): Boolean =
            canPresentMarsAlert(
                preferred = true,
                connected = true,
                emergencyStopped = false,
                mode1OccupiesIsland = mode1,
                previewEnabled = preview,
                deviceLocked = false,
            ) && queue.offerMarsAlert(alert) { true }

        assertFalse(attempt(mode1 = true, preview = false))
        assertFalse(attempt(mode1 = false, preview = true))
        assertNull(queue.current)
        assertTrue(attempt(mode1 = false, preview = false))
        assertEquals(alert, queue.current)
    }

    @Test
    fun overlayUsesAtLeast48dpInStandardAnd52dpInElderCare() {
        val standard = Mode1OverlayControls(MarsExperienceMode.fromStoredValue(null))
        val unknown = Mode1OverlayControls(MarsExperienceMode.fromStoredValue("unknown"))
        val elderCare = Mode1OverlayControls(MarsExperienceMode.fromStoredValue("ELDER_CARE"))
        assertEquals(standard, unknown)
        assertFalse(standard.elderCare)
        assertTrue(elderCare.elderCare)
        assertEquals(48, standard.minTouchDp)
        assertEquals(52, elderCare.minTouchDp)
        assertEquals(64, standard.minTouchPx(1.33f))
        assertEquals(70, elderCare.minTouchPx(1.33f))
        assertTrue(elderCare.compactTextSp > standard.compactTextSp)
        assertEquals(23f, elderCare.actionTextSp)
        assertEquals(23f, elderCare.panelTextSp)
    }

    @Test
    fun overlayPalettesFollowThemeSettingsAndMaintainTextContrast() {
        val palettes = listOf(
            MarsThemeTokens.resolve(MarsThemeTokens.parseMode(null), systemIsNight = false),
            MarsThemeTokens.resolve(MarsThemeMode.FOLLOW_SYSTEM, systemIsNight = true),
            MarsThemeTokens.resolve(MarsThemeMode.EYE_CARE_DARK, systemIsNight = false, warmNightText = true),
        )
        assertEquals(
            listOf(MarsThemeTokens.EYE_CARE_LIGHT, MarsThemeTokens.EYE_CARE_DARK, MarsThemeTokens.EYE_CARE_DARK_WARM),
            palettes,
        )
        assertEquals(palettes.first(), MarsThemeTokens.resolve(MarsThemeMode.EYE_CARE_LIGHT, true, true))
        for (colors in palettes) {
            val textAndFill = listOf(
                colors.textPrimary to colors.bgSurface,
                colors.textSecondary to colors.bgSurface,
                colors.textPrimary to colors.primaryActionFill,
                colors.textPrimary to colors.bgSurfaceAlt,
                colors.textSecondary to colors.bgSurfaceAlt,
                colors.onFill to colors.dangerFill,
                colors.inkPrimary to colors.bgSurface,
                colors.inkWarning to colors.bgSurface,
                colors.inkDanger to colors.bgSurface,
                colors.inkDanger to colors.bgSurfaceAlt,
            )
            for ((ink, fill) in textAndFill) {
                assertTrue(MarsColorMath.contrastRatio(ink, fill) >= 4.5) {
                    "${MarsColorMath.toHex(ink)} on ${MarsColorMath.toHex(fill)}"
                }
            }
        }
    }

    @Test
    fun placementFitsTheSafeWidthWithoutTakingInputFocus() {
        assertEquals(LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, Mode1BannerLayout.TYPE)
        assertEquals(Gravity.TOP or Gravity.CENTER_HORIZONTAL, Mode1BannerLayout.GRAVITY)
        assertEquals(LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES, Mode1BannerLayout.CUTOUT_MODE)
        assertEquals(LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS, Mode1BannerLayout.cutoutMode(sdkInt = 30))
        assertEquals(LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES, Mode1BannerLayout.cutoutMode(sdkInt = 29))
        assertEquals(
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCH_MODAL or
                LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            Mode1BannerLayout.FLAGS,
        )
        assertEquals(6, Mode1BannerLayout.TOP_GAP_DP)
        assertEquals(1_008, Mode1BannerLayout.width(safeWidthPx = 1_080, density = 3f))
        assertEquals(1_380, Mode1BannerLayout.width(safeWidthPx = 2_020, density = 3f))
        assertEquals(1, Mode1BannerLayout.width(safeWidthPx = 20, density = 3f))
    }

    @Test
    fun dynamicIslandWrapsCenteredPunchHoleCutoutAndClearsAppSearchBars() {
        // Real Galaxy S24 punch-hole cutout: Rect(511, 0, 569, 103) on 1080px @ 3.0 density.
        val s24 = Mode1BannerLayout.computeIslandGeometry(
            displayWidthPx = 1_080,
            density = 3f,
            cutoutLeftPx = 511,
            cutoutTopPx = 0,
            cutoutRightPx = 569,
            cutoutBottomPx = 103,
        )
        assertTrue(s24.hasCenteredCutout)
        assertTrue(s24.cutoutGapPx >= 58 + 30)
        assertTrue(s24.islandTopPx + s24.islandHeightPx <= 125)
        assertTrue(s24.islandTopPx + s24.expandedTopPaddingPx > 103)

        // Compact Dynamic Island stays in status bar -> Amap y=169 and Meituan y=292 need zero pass-through.
        val islandLeft = (1_080 - s24.islandWidthPx) / 2
        val islandRight = islandLeft + s24.islandWidthPx
        val islandBottom = s24.islandTopPx + s24.islandHeightPx
        assertFalse(Mode1BannerLayout.shouldAvoidGesture(540, 292, islandLeft, s24.islandTopPx, islandRight, islandBottom))
        assertFalse(Mode1BannerLayout.shouldAvoidGesture(96, 169, islandLeft, s24.islandTopPx, islandRight, islandBottom))
        assertTrue(Mode1BannerLayout.shouldAvoidGesture(540, 60, islandLeft, s24.islandTopPx, islandRight, islandBottom))

        // Device without centered cutout degrades cleanly with zero camera bridge gap.
        val noCutout = Mode1BannerLayout.computeIslandGeometry(displayWidthPx = 1_080, density = 3f)
        assertFalse(noCutout.hasCenteredCutout)
        assertEquals(0, noCutout.cutoutGapPx)

        // Custom user sliders (top offset, width, height) clamp safely and apply directly.
        val customCfg = DynamicIslandConfig(topOffsetDp = 12, widthDp = 310, heightDp = 48).clamped()
        val custom = Mode1BannerLayout.computeIslandGeometry(
            displayWidthPx = 1_080,
            density = 3f,
            cutoutLeftPx = 511,
            cutoutTopPx = 0,
            cutoutRightPx = 569,
            cutoutBottomPx = 103,
            config = customCfg,
        )
        assertEquals(36, custom.islandTopPx)
        assertEquals(930, custom.islandWidthPx)
        assertEquals(144, custom.islandHeightPx)

        val extremeCfg = DynamicIslandConfig(
            topOffsetDp = 999,
            widthDp = 999,
            heightDp = 1,
            expandedWidthDp = 999,
            expandedMaxHeightDp = 50,
        ).clamped()
        assertEquals(DynamicIslandConfig.MAX_TOP_OFFSET_DP, extremeCfg.topOffsetDp)
        assertEquals(DynamicIslandConfig.MAX_WIDTH_DP, extremeCfg.widthDp)
        assertEquals(DynamicIslandConfig.MIN_HEIGHT_DP, extremeCfg.heightDp)
        assertEquals(DynamicIslandConfig.MAX_EXPANDED_WIDTH_DP, extremeCfg.expandedWidthDp)
        assertEquals(DynamicIslandConfig.MIN_EXPANDED_MAX_HEIGHT_DP, extremeCfg.expandedMaxHeightDp)

        val narrowCfg = DynamicIslandConfig(widthDp = 100, expandedWidthDp = 100, expandedMaxHeightDp = 999).clamped()
        assertEquals(DynamicIslandConfig.MIN_WIDTH_DP, narrowCfg.widthDp)
        assertEquals(DynamicIslandConfig.MIN_EXPANDED_WIDTH_DP, narrowCfg.expandedWidthDp)
        assertEquals(DynamicIslandConfig.MAX_EXPANDED_MAX_HEIGHT_DP, narrowCfg.expandedMaxHeightDp)
    }

    @Test
    fun dynamicIslandIncomingMessageRespectsVisualHeightRadiusAndExpandedDimensions() {
        val density = 3f
        val minTouchPx = 144 // 48dp @ 3x

        val thinGeom = Mode1BannerLayout.computeIslandGeometry(
            displayWidthPx = 1_080,
            density = density,
            config = DynamicIslandConfig(widthDp = 180, heightDp = 30),
        )
        assertEquals(90, Mode1BannerLayout.compactVisualHeightPx(thinGeom, hasInlineActionButtons = false, minTouchPx = minTouchPx))
        assertEquals(minTouchPx, Mode1BannerLayout.compactVisualHeightPx(thinGeom, hasInlineActionButtons = true, minTouchPx = minTouchPx))
        assertEquals(15, Mode1BannerLayout.compactVisualRadiusDp(30))
        assertEquals(18, Mode1BannerLayout.compactVisualRadiusDp(36))
        assertEquals(28, Mode1BannerLayout.compactVisualRadiusDp(56))

        // Expanded notification card width respects user setting and clamps cleanly to safe screen width.
        val compactExpanded = DynamicIslandConfig(expandedWidthDp = 240, expandedMaxHeightDp = 140)
        val mediumExpanded = DynamicIslandConfig(expandedWidthDp = 300, expandedMaxHeightDp = 240)
        val wideExpanded = DynamicIslandConfig(expandedWidthDp = 360, expandedMaxHeightDp = 360)
        assertEquals(720, Mode1BannerLayout.notificationExpandedWidth(1_080, density, compactExpanded))
        assertEquals(900, Mode1BannerLayout.notificationExpandedWidth(1_080, density, mediumExpanded))
        assertEquals(1_008, Mode1BannerLayout.notificationExpandedWidth(1_080, density, wideExpanded))
        assertEquals(600, Mode1BannerLayout.notificationExpandedWidth(672, density, compactExpanded))

        // Expanded height clamps to available screen/IME height and scales body maxLines monotonically.
        assertEquals(420, Mode1BannerLayout.notificationExpandedMaxHeightPx(1_500, density, compactExpanded))
        assertEquals(720, Mode1BannerLayout.notificationExpandedMaxHeightPx(1_500, density, mediumExpanded))
        assertEquals(1_080, Mode1BannerLayout.notificationExpandedMaxHeightPx(1_500, density, wideExpanded))
        assertEquals(600, Mode1BannerLayout.notificationExpandedMaxHeightPx(600, density, wideExpanded))

        assertEquals(2, Mode1BannerLayout.notificationBodyMaxLines(compactExpanded))
        assertEquals(7, Mode1BannerLayout.notificationBodyMaxLines(mediumExpanded))
        assertEquals(12, Mode1BannerLayout.notificationBodyMaxLines(wideExpanded))
    }

    @Test
    fun syntheticGesturePassThroughKeepsInputFocusAndRestoresBannerTouchability() {
        assertEquals(
            Mode1BannerLayout.FLAGS or LayoutParams.FLAG_NOT_TOUCHABLE,
            Mode1BannerLayout.flags(passThrough = true),
        )
        assertEquals(Mode1BannerLayout.FLAGS, Mode1BannerLayout.flags(passThrough = false))
        assertEquals(
            Mode1BannerLayout.FLAGS and LayoutParams.FLAG_NOT_FOCUSABLE.inv(),
            Mode1BannerLayout.flags(passThrough = false, focusable = true),
        )
        assertEquals(
            Mode1BannerLayout.FLAGS or LayoutParams.FLAG_NOT_TOUCHABLE,
            Mode1BannerLayout.flags(passThrough = true, focusable = true),
        )
    }

    @Test
    fun appearsAcrossAppsAndWhilePausedInMars() {
        assertEquals(Presentation.HIDDEN, render(external = false))
        assertEquals(Presentation.COMPACT, render())
        assertEquals(Presentation.HIDDEN, render(external = false))
        run.pause()
        assertEquals(Presentation.COMPACT, render(external = false))
        run.requestResume(run.snapshot.epoch)
        assertEquals(Presentation.HIDDEN, render(external = false))
        assertEquals(Presentation.COMPACT, render())
    }

    @Test
    fun orderMinimumQuestionExpandsAndSubmittingAChoiceReturnsToCompact() {
        val pending = clarification()
        assertEquals(Presentation.HIDDEN, render(pending, external = false))
        assertEquals(Presentation.INTERVENTION, render(pending))
        val content = checkNotNull(Mode1OverlayIntervention.forForeground(pending.request, true, false))
        assertEquals("还差 6 元起送，怎么处理？", content.explanation)
        val answer = content.choices.single().decision
        assertEquals(Mode1InterventionDecision.ClarificationAnswer("换一家店"), answer)

        assertTrue(banner.setFolded(true))
        assertEquals(Presentation.FOLDED, render(pending))
        assertSame(pending, banner.prompt)
        assertTrue(banner.setFolded(false))
        assertEquals(Presentation.INTERVENTION, banner.presentation)

        pending.decision.complete(checkNotNull(answer))
        banner.responseAccepted(pending)
        assertEquals(Presentation.COMPACT, render(pending))
        assertNull(banner.prompt)
        assertEquals(Presentation.INTERVENTION, render(clarification()))
    }

    @Test
    fun checkoutShowsSummaryAndRequiresAnExplicitChoice() {
        val pending = Mode1InterventionPrompt(
            Mode1InterventionRequest.CheckoutReview(2, "shop.app", "应付 ¥16.00 · 送到公司"),
            sandbox = false,
        )
        assertEquals(Presentation.INTERVENTION, render(pending))
        val content = checkNotNull(Mode1OverlayIntervention.forForeground(pending.request, true, false))
        assertEquals("核对订单", content.title)
        assertEquals("应付 ¥16.00 · 送到公司", content.explanation)
        assertEquals("取消", content.endLabel)
        assertEquals(Mode1OverlayIntervention.Choice(ALLOW_ORDER, Mode1InterventionDecision.ClarificationAnswer(ALLOW_ORDER)), content.choices.single())
        assertFalse(pending.decision.isDone)
        pending.decision.complete(Mode1InterventionDecision.Cancel)
        run.end()
        assertEquals(Presentation.HIDDEN, render(pending))
        assertNull(banner.prompt)
    }

    @Test
    fun onlyClarificationAllowsFreeTextAndL2PromptsStayOnTheirApprovalPath() {
        assertTrue(Mode1OverlayIntervention.allowsFreeText(clarification().request))
        assertFalse(Mode1OverlayIntervention.allowsFreeText(
            Mode1InterventionRequest.CheckoutReview(2, "shop.app", "应付 ¥16.00"),
        ))
        assertFalse(Mode1OverlayIntervention.allowsFreeText(
            Mode1InterventionRequest.PaymentAuthHandoff(2, "shop.app", "需要本人认证", "核对订单", ""),
        ))
    }

    @Test
    fun nullOverlayDecisionAcknowledgesPaymentReviewWithoutCancellingTheTask() {
        val payment = Mode1InterventionPrompt(
            Mode1InterventionRequest.PaymentAuthHandoff(
                2, "shop.app", "需要指纹验证", "核对订单", "", checkoutSummary = "应付 ¥16.00",
            ),
            sandbox = false,
        )
        assertEquals(
            Mode1OverlayDecisionAction.AcknowledgeCheckout,
            Mode1OverlayInterventionPolicy.decisionAction(payment, decision = null, controllerForeground = true),
        )
        assertFalse(payment.decision.isDone)
        payment.acknowledgeCheckout()
        assertTrue(payment.checkoutAcknowledged)
        assertFalse(payment.decision.isDone)

        val clarification = clarification()
        assertEquals(
            Mode1OverlayDecisionAction.NoOp,
            Mode1OverlayInterventionPolicy.decisionAction(clarification, decision = null, controllerForeground = true),
        )
        assertFalse(clarification.decision.isDone)
    }

    @Test
    fun externalClarificationSubmissionDoesNotRequireMovingMarsToTheBackground() {
        val pending = clarification()
        val answer = Mode1InterventionDecision.ClarificationAnswer("换一家店")
        val action = Mode1OverlayInterventionPolicy.decisionAction(
            prompt = pending,
            decision = answer,
            controllerForeground = false,
        )
        assertEquals(Mode1OverlayDecisionAction.Submit(answer, returnToBackground = false), action)

        // The external-foreground path completes the waiter directly. No Activity transition is part
        // of this branch, so an absent or non-foreground Activity cannot strand the clarification.
        val submitted = checkNotNull(action as? Mode1OverlayDecisionAction.Submit)
        assertTrue(pending.decision.complete(submitted.decision))
        assertEquals(answer, pending.decision.get(0, TimeUnit.MILLISECONDS))
    }

    @Test
    fun acknowledgementFoldsTheBannerAndKeepsManualVerificationAvailable() {
        val pending = Mode1InterventionPrompt(
            Mode1InterventionRequest.PaymentAuthHandoff(
                2, "shop.app", "需要指纹验证", "核对订单", "", checkoutSummary = "应付 ¥16.00",
            ),
            sandbox = false,
        )
        assertEquals(Presentation.INTERVENTION, render(pending))
        val review = checkNotNull(Mode1OverlayIntervention.forForeground(pending.request, true, false))
        assertEquals(ALLOW_ORDER, review.choices.single().label)
        assertNull(review.choices.single().decision)

        pending.acknowledgeCheckout()
        banner.responseAccepted(pending)
        assertEquals(Presentation.FOLDED, render(pending))
        assertFalse(pending.decision.isDone)
        assertTrue(banner.setFolded(false))
        assertEquals(Presentation.INTERVENTION, banner.presentation)
        val verification = checkNotNull(Mode1OverlayIntervention.forForeground(pending.request, true, pending.checkoutAcknowledged))
        assertEquals(Mode1InterventionDecision.AuthDoneResume, verification.choices.first().decision)
    }

    @Test
    fun taskCompletionAndEmergencyStopDiscardPendingAndFoldedState() {
        val pending = clarification()
        render(pending)
        banner.setFolded(true)
        assertEquals(Presentation.HIDDEN, render(pending, killed = true))
        assertNull(banner.prompt)
        assertFalse(banner.setFolded(false))

        render(pending)
        run.end()
        assertEquals(Presentation.HIDDEN, render(pending))
        assertNull(banner.prompt)
        val nextRun = Mode1UserPause("next", "mars.app", emptySet(), "shop.app")
        assertEquals(Presentation.COMPACT, banner.update(nextRun, nextRun.snapshot.state, true, null, false))
        banner.clear()
        assertEquals(Presentation.HIDDEN, banner.presentation)
    }

    @Test
    fun onlyVerticalSwipesPastTheThresholdChangeThePresentation() {
        render()
        assertNull(mode1BannerSwipe(6f, -9f, 16))
        assertNull(mode1BannerSwipe(30f, -20f, 16))
        assertTrue(banner.setFolded(checkNotNull(mode1BannerSwipe(4f, -22f, 16))))
        assertEquals(Presentation.FOLDED, banner.presentation)
        assertTrue(banner.setFolded(checkNotNull(mode1BannerSwipe(4f, 22f, 16))))
        assertEquals(Presentation.COMPACT, banner.presentation)
    }

    @Test
    fun syntheticPointerDownsAreIsolatedFromTheBannerAndOutsideTouchKeepsTheDebounce() {
        val input = Mode1SyntheticInput()
        val syncAction = input.begin(10L)
        input.finish(syncAction, 11L)
        assertTrue(input.contains(11L))
        assertFalse(input.containsPointerDown(11L))

        val gesture = input.begin(100L, duration = 40L)
        assertFalse(input.containsPointerDown(99L))
        assertTrue(input.containsPointerDown(101L))
        input.finish(gesture, 150L)
        assertTrue(input.containsPointerDown(120L))
        assertFalse(input.containsPointerDown(151L))
        // ACTION_OUTSIDE must classify by the pointer down, not by a later event timestamp.
        assertTrue(input.contains(151L))
        run.touch(input.containsPointerDown(120L))
        assertEquals(Mode1UserPause.State.RUNNING, run.snapshot.state)
        run.touch(input.containsPointerDown(151L))
        assertEquals(Mode1UserPause.State.PAUSED_BY_USER, run.snapshot.state)
    }

    @Test
    fun loopPauseExpandsOnTheTargetAppAndHasItsOwnStatusAndReason() {
        val pending = loopPrompt()
        assertEquals(Presentation.COMPACT, render(loop = pending, loopForeground = false))
        assertEquals(Presentation.LOOP_PAUSE, render(loop = pending))
        assertSame(pending, banner.loop)
        assertNull(banner.prompt)
        val content = Mode1LoopOverlayContent(pending.pause)
        assertEquals("页面重复，已暂停", content.status)
        assertEquals("检测到页面循环（第 7 步）", content.title)
        assertEquals("连续 4 步在两个页面重复往返", content.reason)
        assertEquals("您可以先手动点选或滑动目标页面，再点下方继续", content.guidance)
        assertTrue(banner.setFolded(true))
        assertEquals(Presentation.FOLDED, render(loop = pending))
        assertTrue(banner.setFolded(false))
        assertEquals(Presentation.LOOP_PAUSE, banner.presentation)
    }

    @Test
    fun loopPauseUsesExpandedWindowAgainAfterReopeningTheCapsule() {
        val pending = loopPrompt()
        val geometry = Mode1BannerLayout.computeIslandGeometry(1080, 3f)
        val expandedWidth = Mode1BannerLayout.width(1080, 3f)
        fun windowSize(): Mode1BannerLayout.WindowSize = Mode1BannerLayout.windowSize(
            banner.presentation.usesCompactWindow(paused = false, manualExpanded = false),
            geometry,
        ) { expandedWidth }

        assertEquals(Presentation.LOOP_PAUSE, render(loop = pending))
        assertTrue(banner.presentation.showsPromptPanel)
        val expanded = Mode1BannerLayout.WindowSize(expandedWidth, LayoutParams.WRAP_CONTENT)
        assertEquals(expanded, windowSize())

        assertTrue(banner.setFolded(true))
        assertEquals(Presentation.FOLDED, render(loop = pending))
        assertFalse(banner.presentation.showsPromptPanel)
        assertEquals(Mode1BannerLayout.WindowSize(geometry.islandWidthPx, geometry.islandHeightPx), windowSize())
        assertSame(pending, banner.loop)

        assertTrue(banner.setFolded(false))
        assertEquals(Presentation.LOOP_PAUSE, render(loop = pending))
        assertTrue(banner.presentation.showsPromptPanel)
        assertEquals(expanded, windowSize())
        assertTrue(Presentation.INTERVENTION.showsPromptPanel)
        assertFalse(Presentation.INTERVENTION.usesCompactWindow(paused = false, manualExpanded = false))
    }

    @Test
    fun loopForegroundSurvivesWindowGapsButKeepsTheLastConfirmedMarsTransition() {
        val foreground = Mode1TaskForeground()
        run.foreground("shop.app", now = 1L)
        run.delegateControl(true, now = 2L)
        val pending = loopPrompt()
        assertEquals("shop.app", foreground.resolve(run, null))
        assertEquals("shop.app", foreground.resolve(run, "shop.app"))

        val duringGap = foreground.resolve(run, null)
        assertTrue(run.canUseLoopAction(duringGap, "mars.app", requireTarget = true))
        assertTrue(run.canUseLoopAction(duringGap, "mars.app", requireTarget = false))
        assertEquals(Presentation.LOOP_PAUSE, render(loop = pending, loopForeground = run.isLoopTargetForeground(duringGap)))

        val otherApp = foreground.resolve(run, "dialog.app")
        assertFalse(run.canUseLoopAction(otherApp, "mars.app", requireTarget = true))
        assertTrue(run.canUseLoopAction(otherApp, "mars.app", requireTarget = false))

        assertEquals("mars.app", foreground.resolve(run, "mars.app"))
        val afterMarsTransition = foreground.resolve(run, null)
        assertEquals("shop.app", run.snapshot.foreground)
        assertEquals("mars.app", afterMarsTransition)
        assertFalse(run.canUseLoopAction(afterMarsTransition, "mars.app", requireTarget = true))
        assertFalse(run.canUseLoopAction(afterMarsTransition, "mars.app", requireTarget = false))
        assertEquals(Presentation.HIDDEN, render(external = run.isExternalPackage(checkNotNull(afterMarsTransition)), loop = pending))
        assertEquals("shop.app", foreground.resolve(run, "shop.app"))
        assertEquals(Presentation.LOOP_PAUSE, render(loop = pending))

        val newRun = Mode1UserPause("another-task", "mars.app", setOf("home.app"), "other.app")
        assertNull(foreground.resolve(newRun, null))
        assertFalse(newRun.canUseLoopAction(null, "mars.app", requireTarget = true))
        assertTrue(newRun.canUseLoopAction(null, "mars.app", requireTarget = false))
    }

    @Test
    fun loopContinueUsesReadablePrimaryActionColorsInDarkAndCareModes() {
        val colors = MarsThemeTokens.EYE_CARE_DARK
        assertEquals("#292927", MarsColorMath.toHex(colors.primaryActionFill))
        assertEquals("#F2F2EF", MarsColorMath.toHex(colors.textPrimary))
        assertTrue(MarsColorMath.contrastRatio(colors.primaryActionFill, colors.textPrimary) >= 4.5)
    }

    @Test
    fun loopPauseHidesInMarsAndDefersToAnActiveIntervention() {
        val loop = loopPrompt()
        assertEquals(Presentation.COMPACT, render(loop = loopPrompt(sandbox = true)))
        assertEquals(Presentation.LOOP_PAUSE, render(loop = loop))
        assertEquals(Presentation.HIDDEN, render(external = false, loop = loop))
        assertNull(banner.loop)
        run.pause()
        assertEquals(Presentation.HIDDEN, render(external = false, loop = loop))

        assertEquals(Presentation.LOOP_PAUSE, render(loop = loop))
        assertTrue(banner.setFolded(true))
        val intervention = clarification()
        assertEquals(Presentation.INTERVENTION, render(pending = intervention, loop = loop))
        assertSame(intervention, banner.prompt)
        assertNull(banner.loop)
        intervention.decision.complete(Mode1InterventionDecision.Cancel)
        assertEquals(Presentation.LOOP_PAUSE, render(pending = intervention, loop = loop))
    }

    @Test
    fun continueAndEndResolveOnlyTheCurrentLoopRequestOnce() {
        for (choice in TaskLoopDecision.entries) {
            val stopBus = EmergencyStopBus()
            val lease = checkNotNull(GuiExecutionLease(stopBus).tryAcquire(GuiExecutionLease.Owner.MODE1_TASK, run.taskId))
            val pending = loopPrompt()
            val tracker = TaskProgressTracker(TaskProgressTracker.Template.DEVICE_CONTROL)
            tracker.pause(TaskProgressTracker.Phase.ASK_USER)
            val state = Mode1RunState().apply {
                runLease = lease
                pendingLoop = pending
                progress = tracker
            }
            assertEquals(Presentation.LOOP_PAUSE, render(loop = pending))
            assertFalse(state.submitLoopDecision("old-task", pending, choice, stopBus))
            assertFalse(state.submitLoopDecision(run.taskId, loopPrompt(), choice, stopBus))
            assertFalse(pending.decision.isDone)

            assertTrue(state.submitLoopDecision(run.taskId, pending, choice, stopBus))
            assertEquals(choice, pending.decision.getNow(null))
            assertNull(state.pendingLoop)
            val phase = when (choice) {
                TaskLoopDecision.CONTINUE -> TaskProgressTracker.Phase.RUNNING
                TaskLoopDecision.END -> TaskProgressTracker.Phase.ASK_USER
            }
            assertEquals(phase, tracker.snapshot().phase)
            assertFalse(state.submitLoopDecision(run.taskId, pending, choice, stopBus))
            assertEquals(Presentation.COMPACT, render(loop = pending))
            assertNull(banner.loop)
            val next = loopPrompt()
            state.pendingLoop = next
            state.clearPendingLoop(pending)
            assertSame(next, state.pendingLoop)
        }
    }

    @Test
    fun emergencyStopReleasesTheLoopWaitAndRejectsLateDecisions() {
        val stopBus = EmergencyStopBus()
        val lease = checkNotNull(GuiExecutionLease(stopBus).tryAcquire(GuiExecutionLease.Owner.MODE1_TASK, run.taskId))
        val pending = loopPrompt()
        val state = Mode1RunState().apply {
            runLease = lease
            pendingLoop = pending
        }
        val waiting = CompletableFuture<Unit>()
        val result = CompletableFuture.supplyAsync {
            try {
                pending.awaitLoopDecision(stopBus) { waiting.complete(Unit) }
            } finally {
                state.clearPendingLoop(pending)
            }
        }
        try {
            waiting.get(2, TimeUnit.SECONDS)
            assertEquals(Presentation.LOOP_PAUSE, render(loop = pending))
            stopBus.triggerKill(EmergencyStopSource.FLOATING_PILL)
            assertEquals(TaskLoopDecision.END, result.get(2, TimeUnit.SECONDS))
            assertFalse(state.submitLoopDecision(run.taskId, pending, TaskLoopDecision.CONTINUE, stopBus))
            assertNull(state.pendingLoop)
            assertEquals(Presentation.HIDDEN, render(killed = true, loop = pending))
            assertNull(banner.loop)
        } finally {
            pending.decision.complete(TaskLoopDecision.END)
        }
    }

    private fun loopPrompt(sandbox: Boolean = false) =
        Mode1LoopPrompt(TaskLoopPause(TaskLoopReason.OSCILLATION, steps = 7), sandbox)

    private fun clarification() = Mode1InterventionPrompt(
        Mode1InterventionRequest.Clarification(1, "shop.app", "还差 6 元起送，怎么处理？", listOf("换一家店"), ""),
        sandbox = false,
    )

    private fun render(
        pending: Mode1InterventionPrompt? = null,
        external: Boolean = true,
        killed: Boolean = false,
        loop: Mode1LoopPrompt? = null,
        loopForeground: Boolean = external,
    ) = banner.update(run, run.snapshot.state, external, pending, killed, loop, loopForeground)
}
