package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.feedback.MarsFeedbackCue
import org.mobileagent.v2.app.screen.AnalysisTrack
import org.mobileagent.v2.app.screen.EdgeScreenAnalysisCompleted
import org.mobileagent.v2.app.screen.ScreenAnalysisPreset
import org.mobileagent.v2.app.screen.ScreenAnalysisResult
import org.mobileagent.v2.app.screen.ScreenCaptureMode
import org.mobileagent.v2.app.screen.ScreenRepresentation
import org.mobileagent.v2.app.screen.ScreenVisualStats
import org.mobileagent.v2.app.ui.edge.EdgeAction
import org.mobileagent.v2.app.ui.edge.EdgeActivity
import org.mobileagent.v2.app.ui.edge.EdgeAnalysisPhase
import org.mobileagent.v2.app.ui.edge.EdgeDock
import org.mobileagent.v2.app.ui.edge.EdgeEffect
import org.mobileagent.v2.app.ui.edge.EdgeGestureSignal
import org.mobileagent.v2.app.ui.edge.EdgeGestureTracker
import org.mobileagent.v2.app.ui.edge.EdgePanelConfig
import org.mobileagent.v2.app.ui.edge.EdgePanelSpec
import org.mobileagent.v2.app.ui.edge.EdgePanelStateMachine
import org.mobileagent.v2.app.ui.edge.EdgeScreen
import org.mobileagent.v2.app.ui.edge.EdgeSide
import org.mobileagent.v2.app.ui.edge.EdgeSnapGeometry
import org.mobileagent.v2.app.ui.edge.EdgeTaskInputPolicy
import org.mobileagent.v2.app.ui.edge.EdgeTaskEndState
import org.mobileagent.v2.app.ui.edge.EdgeVisual
import org.mobileagent.v2.app.ui.edge.ExpandDirection
import org.mobileagent.v2.app.ui.input.HardwareKeyBindings
import org.mobileagent.v2.app.ui.input.HardwareKeyChordDetector
import org.mobileagent.v2.app.ui.input.KeyBindingAction
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsMotion
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.widget.ScreenAnalysisResultLayout

class EdgePanelAndKeyChordTest {

    // Galaxy S24 FHD+ portrait (1080 x 2340, ~3.0x density, 114px cutout/status bar, 45px gesture bar).
    private val s24Screen = EdgeScreen(
        widthPx = 1080,
        heightPx = 2340,
        safeTopPx = 114,
        safeBottomPx = 45,
        density = 3.0f,
    )

    @Test
    fun snapGeometryHonorsNearestEdgeFlingVelocitySafeInsetsAndPersistence() {
        val w = s24Screen.px(EdgePanelSpec.HIT_W_DP)
        val h = s24Screen.px(EdgePanelSpec.HIT_H_DP)

        val rightTarget = EdgeSnapGeometry.snap(s24Screen, handleLeftPx = 760f, handleTopPx = 800f, handleWidthPx = w, handleHeightPx = h)
        assertEquals(EdgeSide.RIGHT, rightTarget.dock.side)
        assertEquals(s24Screen.widthPx - w, rightTarget.xPx)
        assertEquals(ExpandDirection.TOWARD_LEFT, EdgeSnapGeometry.expandDirection(rightTarget.dock.side))

        // Strong leftward fling from right-of-center crosses projected midpoint -> docks LEFT.
        val flungLeft = EdgeSnapGeometry.snap(
            s24Screen,
            handleLeftPx = 620f,
            handleTopPx = 800f,
            handleWidthPx = w,
            handleHeightPx = h,
            velocityXPxPerS = -2400f,
        )
        assertEquals(EdgeSide.LEFT, flungLeft.dock.side)
        assertEquals(0, flungLeft.xPx)
        assertEquals(ExpandDirection.TOWARD_RIGHT, EdgeSnapGeometry.expandDirection(flungLeft.dock.side))

        // Extreme top/bottom release coordinates never overlap status bar or bottom gesture bar.
        val topClamped = EdgeSnapGeometry.snap(s24Screen, handleLeftPx = 10f, handleTopPx = -500f, handleWidthPx = w, handleHeightPx = h)
        assertTrue(topClamped.yPx >= s24Screen.safeTopPx + s24Screen.px(EdgePanelSpec.EDGE_SAFE_MARGIN_DP))

        val botClamped = EdgeSnapGeometry.snap(s24Screen, handleLeftPx = 10f, handleTopPx = 9999f, handleWidthPx = w, handleHeightPx = h)
        assertTrue(botClamped.yPx + h <= s24Screen.heightPx - s24Screen.safeBottomPx - s24Screen.px(EdgePanelSpec.EDGE_SAFE_MARGIN_DP))

        // Expanded 4-item capsule also stays strictly inside safe band at both extremes.
        val expH = s24Screen.px(EdgePanelSpec.expandedHeightDp())
        val expTopAtMin = EdgeSnapGeometry.expandedTop(s24Screen, EdgeDock(EdgeSide.LEFT, 0f), h)
        val expTopAtMax = EdgeSnapGeometry.expandedTop(s24Screen, EdgeDock(EdgeSide.RIGHT, 1f), h)
        assertTrue(expTopAtMin >= s24Screen.safeTopPx + s24Screen.px(EdgePanelSpec.EDGE_SAFE_MARGIN_DP))
        assertTrue(expTopAtMax + expH <= s24Screen.heightPx - s24Screen.safeBottomPx - s24Screen.px(EdgePanelSpec.EDGE_SAFE_MARGIN_DP))

        // Persistence round-trip & corrupt string fallback.
        val encoded = EdgeDock(EdgeSide.LEFT, 0.625f).encode()
        val decoded = EdgeDock.decode(encoded)
        assertEquals(EdgeSide.LEFT, decoded.side)
        assertEquals(0.625f, decoded.yFraction, 1e-4f)
        assertEquals(EdgeDock.DEFAULT, EdgeDock.decode("GARBAGE:NaN"))

        // Snap trajectory lands exactly on target at t=1.
        val (endX, endY) = EdgeSnapGeometry.snapFrame(320f, 540f, rightTarget, 1f)
        assertEquals(rightTarget.xPx.toFloat(), endX, 1e-3f)
        assertEquals(rightTarget.yPx.toFloat(), endY, 1e-3f)
    }

    @Test
    fun edgeStateMachineCoversThreeMorphologiesMirroringAutoCollapseAndFailClosedIdleVisibility() {
        val sm = EdgePanelStateMachine(EdgeDock(EdgeSide.RIGHT, 0.4f))

        // 1. Docked idle: 4dp x 56dp, semi-transparent.
        val idle = sm.render()
        assertEquals(EdgeVisual.DOCKED, idle.visual)
        assertEquals(4, idle.widthDp)
        assertEquals(56, idle.heightDp)
        assertEquals(EdgePanelSpec.DOCKED_IDLE_ALPHA, idle.idleAlpha)

        // Fail-closed rule: hideWhenIdle alone CANNOT hide the handle unless hardware key cancel/stop is active.
        sm.updateConfig(EdgePanelConfig(hideWhenIdle = true, hardwareKeyBindingActive = false))
        assertEquals(EdgeVisual.DOCKED, sm.render().visual)
        sm.updateConfig(EdgePanelConfig(hideWhenIdle = true, hardwareKeyBindingActive = true))
        assertEquals(EdgeVisual.HIDDEN, sm.render().visual)

        // 2. Running / voice / attention wakes handle to 8dp x 64dp breathing even when hideWhenIdle is enabled.
        sm.onActivity(EdgeActivity.RUNNING)
        val running = sm.render()
        assertEquals(EdgeVisual.BREATHING, running.visual)
        assertEquals(8, running.widthDp)
        assertEquals(64, running.heightDp)
        assertEquals(MarsSemantic.SUCCESS, running.semantic)
        assertTrue(running.breathing)

        sm.onActivity(EdgeActivity.ATTENTION)
        assertEquals(MarsSemantic.WARNING, sm.render().semantic)
        assertEquals(MarsMotion.WARNING_BREATHING_PERIOD_MS, sm.breathingPeriodMs())
        sm.onActivity(EdgeActivity.RUNNING)

        // 3. Inward short swipe (>= 18dp = 54px at 3x density) expands 4-action capsule and schedules 18s collapse.
        val tracker = EdgeGestureTracker(3.0f) { sm.dock.side }
        tracker.down(1070f, 900f, 1_000L)
        val swipe = tracker.move(1010f, 902f, 1_040L) // -60px inward on RIGHT edge (>= 54px)
        assertEquals(EdgeGestureSignal.InwardSwipe, swipe)

        val expandEffects = sm.onGesture(swipe!!, 1_040L)
        assertTrue(expandEffects.contains(EdgeEffect.Cue(MarsFeedbackCue.MICRO_DETENT)))
        assertTrue(expandEffects.contains(EdgeEffect.ScheduleCollapse(1_040L + 18_000L)))
        val expanded = sm.render()
        assertEquals(EdgeVisual.EXPANDED, expanded.visual)
        assertEquals(
            listOf(EdgeAction.EMERGENCY_STOP, EdgeAction.CANCEL_TASK, EdgeAction.TOGGLE_VOICE, EdgeAction.DISPATCH_TASK, EdgeAction.OPEN_MARS),
            expanded.actions,
        )

        sm.updateConfig(EdgePanelConfig(elderCare = true))
        assertFalse(sm.render().actions.contains(EdgeAction.DISPATCH_TASK))
        sm.updateConfig(EdgePanelConfig())
        assertTrue(sm.render().actions.contains(EdgeAction.DISPATCH_TASK))

        // Touching inside refreshes the 18s timeout; it only collapses after 18s of inactivity.
        val refreshed = sm.onInteraction(2_500L)
        assertTrue(refreshed.contains(EdgeEffect.ScheduleCollapse(2_500L + 18_000L)))
        sm.onTick(19_000L)
        assertEquals(EdgeVisual.EXPANDED, sm.render().visual)
        sm.onTick(20_499L)
        assertEquals(EdgeVisual.EXPANDED, sm.render().visual)
        sm.onTick(20_500L)
        assertEquals(EdgeVisual.BREATHING, sm.render().visual)

        // Vertical movement > 8dp enters DRAGGING (10dp x 64dp), snapping to LEFT mirrors expansion direction.
        tracker.down(1070f, 900f, 6_000L)
        val dragStart = tracker.move(1068f, 940f, 6_050L) // dy = 40px > 24px (8dp)
        assertEquals(EdgeGestureSignal.DragStarted, dragStart)
        sm.onGesture(dragStart!!, 6_050L)
        assertEquals(EdgeVisual.DRAGGING, sm.render().visual)
        assertEquals(10, sm.render().widthDp)

        val snapEffects = sm.onSnapped(EdgeDock(EdgeSide.LEFT, 0.5f))
        assertTrue(snapEffects.contains(EdgeEffect.PersistDock(EdgeDock(EdgeSide.LEFT, 0.5f))))
        assertTrue(snapEffects.contains(EdgeEffect.Cue(MarsFeedbackCue.MICRO_DETENT)))
        assertEquals(ExpandDirection.TOWARD_RIGHT, sm.render().expandDirection)
    }

    @Test
    fun endingTaskConfirmsOnceAndWaitsForTheRuntimeToClearTheSameTask() {
        val sm = EdgePanelStateMachine()
        sm.onGesture(EdgeGestureSignal.Tap, 0L)
        assertEquals(EdgeTaskEndState.UNAVAILABLE, sm.render().taskEnd)
        assertFalse(sm.render().taskEnd.enabled)
        assertTrue(sm.onActionTapped(EdgeAction.CANCEL_TASK, 100L).isEmpty())

        sm.onActivity(EdgeActivity.RUNNING)
        sm.updateTask("task-1")
        sm.onGesture(EdgeGestureSignal.Tap, 150L)
        assertEquals("结束当前任务", sm.render().taskEnd.label)
        assertTrue(sm.render().taskEnd.enabled)
        assertEquals(
            listOf(
                EdgeEffect.Cue(MarsFeedbackCue.MICRO_DETENT),
                EdgeEffect.ScheduleCollapse(200L + EdgePanelSpec.CONFIRM_END_TIMEOUT_MS),
            ),
            sm.onActionTapped(EdgeAction.CANCEL_TASK, 200L),
        )
        assertEquals("确认结束任务", sm.render().taskEnd.label)
        assertEquals(EdgeVisual.EXPANDED, sm.render().visual)
        val confirmation = 200L + EdgePanelSpec.CONFIRM_END_MIN_MS
        assertTrue(sm.onActionTapped(EdgeAction.CANCEL_TASK, confirmation - 1).isEmpty())

        sm.onActivity(EdgeActivity.ATTENTION)
        sm.updateTask("task-1")
        assertEquals(
            listOf(EdgeEffect.Perform(EdgeAction.CANCEL_TASK, "task-1")),
            sm.onActionTapped(EdgeAction.CANCEL_TASK, confirmation),
        )
        assertEquals(EdgeTaskEndState.ENDING, sm.render().taskEnd)
        assertFalse(sm.render().taskEnd.enabled)
        assertTrue(sm.onActionTapped(EdgeAction.CANCEL_TASK, confirmation + 1).isEmpty())
        sm.onGesture(EdgeGestureSignal.Tap, confirmation + 2)
        assertTrue(sm.onActionTapped(EdgeAction.CANCEL_TASK, confirmation + 3).isEmpty())

        sm.onTaskEndRejected("a-different-task")
        assertEquals(EdgeTaskEndState.ENDING, sm.render().taskEnd)
        sm.onTaskEndRejected("task-1")
        assertEquals(EdgeTaskEndState.READY, sm.render().taskEnd)
        sm.updateTask(null)
        assertEquals(EdgeTaskEndState.UNAVAILABLE, sm.render().taskEnd)
    }

    @Test
    fun changingTaskClosingPanelOrTimingOutDiscardsEndConfirmation() {
        val sm = EdgePanelStateMachine()
        sm.onActivity(EdgeActivity.RUNNING)
        sm.updateTask("first")
        sm.onGesture(EdgeGestureSignal.Tap, 0L)
        sm.onActionTapped(EdgeAction.CANCEL_TASK, 100L)
        sm.updateTask("second")
        assertEquals(EdgeTaskEndState.READY, sm.render().taskEnd)
        assertTrue(sm.onActionTapped(EdgeAction.CANCEL_TASK, 1000L).none { it is EdgeEffect.Perform })
        sm.resetToDocked()
        sm.onGesture(EdgeGestureSignal.Tap, 1500L)
        assertEquals(EdgeTaskEndState.READY, sm.render().taskEnd)
        sm.onActionTapped(EdgeAction.CANCEL_TASK, 1600L)
        sm.onTick(1600L + EdgePanelSpec.CONFIRM_END_TIMEOUT_MS)
        assertEquals(EdgeVisual.BREATHING, sm.render().visual)
        assertEquals(EdgeTaskEndState.READY, sm.render().taskEnd)
        sm.onActivity(EdgeActivity.HALTED)
        assertEquals(EdgeTaskEndState.UNAVAILABLE, sm.render().taskEnd)
    }

    @Test
    fun repeatedNavigationAndVoiceTapsAreThrottledButEmergencyStopIsImmediate() {
        val sm = EdgePanelStateMachine()
        sm.onActivity(EdgeActivity.RUNNING, voiceLive = true)
        sm.updateTask("task")
        assertTrue(sm.render().voiceLive)

        for (action in listOf(EdgeAction.OPEN_MARS, EdgeAction.TOGGLE_VOICE)) {
            val firstTap = if (action == EdgeAction.OPEN_MARS) 100L else 1_000L
            sm.onGesture(EdgeGestureSignal.Tap, firstTap - 1)
            assertEquals(listOf(EdgeEffect.Perform(action)), sm.onActionTapped(action, firstTap))
            sm.onGesture(EdgeGestureSignal.Tap, firstTap + 10)
            assertTrue(sm.onActionTapped(action, firstTap + 20).isEmpty())
            assertEquals(
                listOf(EdgeEffect.Perform(action)),
                sm.onActionTapped(action, firstTap + EdgePanelSpec.ACTION_DEBOUNCE_MS),
            )
        }

        sm.onGesture(EdgeGestureSignal.Tap, 2_000L)
        sm.onActionTapped(EdgeAction.CANCEL_TASK, 2_010L)
        assertEquals(
            listOf(EdgeEffect.Perform(EdgeAction.EMERGENCY_STOP)),
            sm.onActionTapped(EdgeAction.EMERGENCY_STOP, 2_020L),
        )
        assertEquals(EdgeTaskEndState.READY, sm.render().taskEnd)
    }

    @Test
    fun dispatchTaskActionKeepsCapsuleOpenUntilTheInputIsSubmitted() {
        val sm = EdgePanelStateMachine()
        sm.onActivity(EdgeActivity.RUNNING)
        sm.onGesture(EdgeGestureSignal.Tap, 0L)
        val effect = sm.onActionTapped(EdgeAction.DISPATCH_TASK, 100L)
        assertEquals(listOf(EdgeEffect.Perform(EdgeAction.DISPATCH_TASK)), effect)
        assertEquals(EdgeVisual.EXPANDED, sm.render().visual)

        val opened = EdgeTaskInputPolicy.opened()
        assertTrue(opened.focusable)
        val submitted = checkNotNull(EdgeTaskInputPolicy.submitted("  发补充任务  "))
        assertFalse(submitted.focusable)
        assertTrue(submitted.clearDraft)
        assertTrue(submitted.collapsePanel)
        assertEquals(
            listOf(EdgeEffect.Perform(EdgeAction.DISPATCH_TASK, text = "发补充任务")),
            sm.onTaskInputSubmitted("  发补充任务  "),
        )
        assertEquals(EdgeVisual.BREATHING, sm.render().visual)
        assertTrue(sm.onTaskInputSubmitted("不会重复派发").isEmpty())

        val closed = EdgeTaskInputPolicy.closed()
        assertFalse(closed.focusable)
        assertFalse(closed.clearDraft)
        assertFalse(closed.collapsePanel)
    }

    @Test
    fun endTaskAndEmergencyStopUseLegibleThemeTokens() {
        val palettes = listOf(MarsThemeTokens.EYE_CARE_DARK, MarsThemeTokens.EYE_CARE_DARK_WARM, MarsThemeTokens.EYE_CARE_LIGHT)
        for (palette in palettes) {
            assertTrue(MarsColorMath.contrastRatio(palette.inkDanger, palette.bgSurface) >= 4.5)
            assertTrue(MarsColorMath.contrastRatio(palette.inkDanger, palette.badgeContainer(MarsSemantic.DANGER)) >= 4.5)
            assertTrue(MarsColorMath.contrastRatio(palette.textSecondary, palette.bgSurface) >= 4.5)
            assertTrue(MarsColorMath.contrastRatio(palette.onFill, palette.dangerFill) >= 4.5)
        }
    }

    @Test
    fun hardwareKeyChordEnforces600msWindowAndAvoidsVoiceCallVolumeConflict() {
        val detector = HardwareKeyChordDetector(
            HardwareKeyBindings(
                volumeDownTriple = KeyBindingAction.EMERGENCY_STOP,
                headsetHook = KeyBindingAction.CANCEL_TASK,
            ),
        )

        // Three presses within 600ms trigger EMERGENCY_STOP without swallowing system volume.
        assertEquals(KeyBindingAction.NONE, detector.onKeyDown(HardwareKeyChordDetector.KEYCODE_VOLUME_DOWN, 1_000L, voiceCallLive = false).action)
        assertEquals(KeyBindingAction.NONE, detector.onKeyDown(HardwareKeyChordDetector.KEYCODE_VOLUME_DOWN, 1_240L, voiceCallLive = false).action)
        val hit = detector.onKeyDown(HardwareKeyChordDetector.KEYCODE_VOLUME_DOWN, 1_550L, voiceCallLive = false)
        assertEquals(KeyBindingAction.EMERGENCY_STOP, hit.action)
        assertFalse(hit.consume)

        // Slow presses spanning > 600ms do NOT fire.
        detector.onKeyDown(HardwareKeyChordDetector.KEYCODE_VOLUME_DOWN, 2_000L, voiceCallLive = false)
        detector.onKeyDown(HardwareKeyChordDetector.KEYCODE_VOLUME_DOWN, 2_400L, voiceCallLive = false)
        val tooSlow = detector.onKeyDown(HardwareKeyChordDetector.KEYCODE_VOLUME_DOWN, 2_700L, voiceCallLive = false)
        assertEquals(KeyBindingAction.NONE, tooSlow.action)

        // During a live voice call, rapid volume-down adjustments NEVER trigger emergency stop.
        detector.onKeyDown(HardwareKeyChordDetector.KEYCODE_VOLUME_DOWN, 4_000L, voiceCallLive = true)
        detector.onKeyDown(HardwareKeyChordDetector.KEYCODE_VOLUME_DOWN, 4_150L, voiceCallLive = true)
        val duringCall = detector.onKeyDown(HardwareKeyChordDetector.KEYCODE_VOLUME_DOWN, 4_300L, voiceCallLive = true)
        assertEquals(KeyBindingAction.NONE, duringCall.action)

        // Bluetooth headset hook single press triggers CANCEL_TASK and consumes key event; key-repeat is ignored.
        assertEquals(KeyBindingAction.NONE, detector.onKeyDown(HardwareKeyChordDetector.KEYCODE_HEADSETHOOK, 5_000L, voiceCallLive = true, repeatCount = 1).action)
        val hook = detector.onKeyDown(HardwareKeyChordDetector.KEYCODE_HEADSETHOOK, 5_050L, voiceCallLive = true, repeatCount = 0)
        assertEquals(KeyBindingAction.CANCEL_TASK, hook.action)
        assertTrue(hook.consume)
    }

    @Test
    fun edgePanelScreenAnalysisLifecycleCollapsesImmediatelyShowsResultAndSupportsSwipeDismiss() {
        val sm = EdgePanelStateMachine(
            initialDock = EdgeDock(EdgeSide.RIGHT, 0.35f),
            config = EdgePanelConfig(hideWhenIdle = true, hardwareKeyBindingActive = true),
        )
        assertEquals(EdgeVisual.HIDDEN, sm.render().visual)

        // Expand -> switch preset/mode -> tap analyze.
        sm.onGesture(EdgeGestureSignal.Tap, 1_000L)
        assertEquals(EdgeVisual.EXPANDED, sm.render().visual)
        sm.onSelectAnalysisPreset(ScreenAnalysisPreset.PRODUCT_EXTRACT, 1_100L)
        sm.onToggleCaptureMode(1_200L)
        assertEquals(ScreenAnalysisPreset.PRODUCT_EXTRACT, sm.render().selectedAnalysisPreset)
        assertEquals(ScreenCaptureMode.VISUAL, sm.render().selectedCaptureMode)

        val startEffects = sm.onAnalyzeScreenTapped(1_300L)
        val start = startEffects.filterIsInstance<EdgeEffect.StartScreenAnalysis>().single()
        assertEquals(ScreenAnalysisPreset.PRODUCT_EXTRACT, start.preset)
        assertEquals(ScreenCaptureMode.VISUAL, start.captureMode)
        // Immediately retracts into narrow breathing capsule (never hidden while analyzing).
        val analyzingRender = sm.render()
        assertEquals(EdgeVisual.BREATHING, analyzingRender.visual)
        assertTrue(analyzingRender.analyzingPulse)
        assertEquals(EdgeAnalysisPhase.ANALYZING, analyzingRender.analysisState.phase)

        val rep = ScreenRepresentation(
            packageName = "com.example.shop",
            pseudoJsx = "<Screen app=\"com.example.shop\"><Text>降噪耳机 ¥1,899.00</Text></Screen>",
            truncated = false,
            passwordRedactedCount = 0,
            stats = ScreenVisualStats(4, 3, 24, 1, 0.25f, false),
            suggestedTrack = AnalysisTrack.JSX_ONLY,
            routingReason = "structured_text",
        )
        val resultEffects = sm.onScreenAnalysisCompleted(
            EdgeScreenAnalysisCompleted(
                requestId = start.requestId,
                preset = start.preset,
                captureMode = start.captureMode,
                representation = rep,
                result = ScreenAnalysisResult.Success(
                    preset = ScreenAnalysisPreset.PRODUCT_EXTRACT,
                    summary = "• 商品：降噪耳机\n• 到手价：¥1,899.00",
                    rawText = "{}",
                    actualTrack = AnalysisTrack.JSX_ONLY,
                    elapsedMs = 420L,
                ),
            ),
        )
        assertTrue(resultEffects.contains(EdgeEffect.Cue(MarsFeedbackCue.ACK_TICK)))
        val completedRender = sm.render()
        assertEquals(EdgeAnalysisPhase.RESULT, completedRender.analysisState.phase)
        assertTrue(completedRender.analysisState.canCopy)
        assertTrue(completedRender.analysisState.canSendToMainChat)

        val copyEffects = sm.onAnalysisCopyTapped()
        assertTrue(copyEffects.any { it is EdgeEffect.CopyAnalysisSummary && it.text.contains("¥1,899.00") })

        val chatEffects = sm.onAnalysisSendToChatTapped()
        val handoff = chatEffects.filterIsInstance<EdgeEffect.OpenMainChatWithContext>().single()
        assertTrue(handoff.contextText.contains("<Screen app=\"com.example.shop\">"))
        assertEquals(EdgeAnalysisPhase.IDLE, sm.render().analysisState.phase)

        // Result overlay layout invariants: compact width, non-focusable + non-touch-modal, left/right swipe dismiss.
        val flags = ScreenAnalysisResultLayout.requiredWindowFlags()
        assertTrue((flags and ScreenAnalysisResultLayout.FLAG_NOT_FOCUSABLE_BIT) != 0)
        assertTrue((flags and ScreenAnalysisResultLayout.FLAG_NOT_TOUCH_MODAL_BIT) != 0)
        val cardW = ScreenAnalysisResultLayout.compactCardWidthPx(s24Screen)
        assertTrue(cardW < s24Screen.widthPx)
        assertTrue(ScreenAnalysisResultLayout.shouldDismissSwipe(dxPx = -cardW * 0.35f, velocityXPxPerS = 0f, cardWidthPx = cardW, density = s24Screen.density))
        assertTrue(ScreenAnalysisResultLayout.shouldDismissSwipe(dxPx = cardW * 0.35f, velocityXPxPerS = 0f, cardWidthPx = cardW, density = s24Screen.density))
        assertFalse(ScreenAnalysisResultLayout.shouldDismissSwipe(dxPx = 20f, velocityXPxPerS = 0f, cardWidthPx = cardW, density = s24Screen.density))

        // Dismiss while analyzing cancels background task and resets to docked.
        sm.onGesture(EdgeGestureSignal.Tap, 2_000L)
        sm.onAnalyzeScreenTapped(2_100L)
        assertTrue(sm.onAnalysisDismissed().contains(EdgeEffect.CancelScreenAnalysis))
        assertEquals(EdgeAnalysisPhase.IDLE, sm.render().analysisState.phase)
    }
}
