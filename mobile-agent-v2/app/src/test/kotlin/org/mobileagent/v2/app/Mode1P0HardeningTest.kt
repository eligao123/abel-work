package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.input.HardwareKeyChordDetector.Companion.KEYCODE_VOLUME_DOWN
import org.mobileagent.v2.app.ui.input.HardwareKeyChordDetector.Companion.KEYCODE_VOLUME_UP
import org.mobileagent.v2.app.ui.timeline.AccessibilityRecovery
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.spi.*

class Mode1P0HardeningTest {
    @Test
    fun syntheticGestureAndDebounceDoNotPauseButRealTouchInvalidatesThePlan() {
        val run = run()
        val synthetic = Mode1SyntheticInput()
        val gesture = synthetic.begin(100, 100)
        assertFalse(synthetic.contains(99))
        run.touch(synthetic.contains(170))
        synthetic.finish(gesture, 215)
        run.touch(synthetic.contains(665))
        assertTrue(run.isCurrent(0L))
        run.touch(synthetic.contains(666))
        assertEquals(Mode1UserPause.State.PAUSED_BY_USER, run.snapshot.state)
        assertEquals(Mode1UserPause.MANUAL_PAUSE_MESSAGE, run.snapshot.message)
        assertFalse(run.submit(0, 667, false, null) { fail("stale input must not dispatch") })
        assertTrue(run.snapshot.showCapsule)

        run.requestResume(0)
        assertEquals(Mode1UserPause.State.PAUSED_BY_USER, run.snapshot.state)
        run.requestResume(1)
        assertEquals(Mode1UserPause.State.RESTORING, run.awaitUser().state)
        assertFalse(run.restored(1, "home.app"))
        assertTrue(run.restored(1, "target.app"))
        assertTrue(run.isCurrent(1))
        assertFalse(run.isCurrent(0))
        run.end(1)
        assertEquals(Mode1UserPause.State.ENDED, run.awaitUser().state)
        assertFalse(run.snapshot.showCapsule)
    }

    @Test
    fun plannedCrossAppLaunchMovesTheTargetAndManualSwitchToHomeOrOtherAppPauses() {
        for (destination in listOf("home.app", "unrelated.app", "mars.app")) {
            val run = run()
            assertTrue(run.submit(0, 10, true, "shopping.app") { true })
            run.foreground("shopping.app", 100)
            assertTrue(run.isCurrent(0))
            assertEquals("shopping.app", run.snapshot.targetPackage)
            run.foreground(destination, 150)
            assertEquals(Mode1UserPause.State.PAUSED_BY_USER, run.snapshot.state)
            assertEquals("shopping.app", run.snapshot.targetPackage)
        }
    }

    @Test
    fun manualChangeBeforeRecaptureUsesNoSurfaceRetryAndContinuesWithTheFreshPage() {
        val run = run()
        val store = TaskBudgetStore()
        val clock = object : Clock { override fun monotonicNanos() = 100L }
        val guard = taskBudgetGuard(store, EncryptedConfigStore.CloudSettings(), clock)
        val warnings = mutableListOf<String>()
        val captures = mutableListOf<String>()
        var plans = 0
        var data = surface("列表")
        fun orchestrator(epoch: Long): Mode1TaskOrchestrator {
            val observer = object : ScreenObserver { override fun observe() = data }
            val actuator = object : InputActuator {
                override fun execute(proposal: ActionProposal): ActionExecutionResult = fail("unexpected tap")
            }
            return Mode1TaskOrchestrator(
                captureProvider = SurfaceCaptureProvider {
                    run.checkpoint(epoch)
                    captures += data.surfaceFingerprint
                    Mode1Capture(data, ByteArray(0))
                },
                slowBrain = object : SlowBrainBackend {
                    override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                        val done = ++plans > 1
                        if (!done) {
                            run.touch(false)
                            data = surface("新页面")
                        }
                        return BrainResponse(
                            ActionProposal("action-$plans", "session", surface.captureId, deadlineNanos,
                                if (done) ActionKind.UNKNOWN else ActionKind.TAP,
                                nodeId = "target", expectedSurfaceFingerprint = surface.surfaceFingerprint),
                            TokenUsage(3, 2), done = done, summary = if (done) "已读取新页面" else null,
                        )
                    }
                },
                budgetGuard = guard,
                session = AntiDowngradeSessionController.mode1(observer, actuator),
                ledger = DurableActionLedger(store, clock),
                gate2 = Gate2ActionVerifier(clock),
                approval = L2ApprovalProvider { _, _, _, _ -> fail("unexpected approval") },
                auditLog = AuditLogStore(store),
                clock = clock,
                warn = warnings::add,
            )
        }
        val paused = orchestrator(0).run("task", "读取页面", maxSteps = 2, sessionId = "before-pause")
        assertEquals(Mode1UserPause.PAUSED, paused.haltedReason)
        assertFalse(paused.securityBlocked)
        assertEquals(0, paused.executedActions)
        assertEquals(1, plans)
        assertTrue(captures.isNotEmpty())
        assertEquals(setOf("列表"), captures.toSet())
        assertTrue(warnings.none { "SURFACE_CHANGED" in it })
        assertTrue(store.auditWrites.none { "SURFACE_CHANGED" in it.detail.orEmpty() })

        run.requestResume(1)
        assertTrue(run.restored(1, "target.app"))
        val beforeResume = captures.size
        val completed = orchestrator(1).run("task", "读取页面", maxSteps = 2, sessionId = "after-pause")
        assertTrue(completed.completed, completed.haltedStatus)
        assertEquals(setOf("新页面"), captures.drop(beforeResume).toSet())
        assertEquals(10L, guard.snapshot("task").taskTokens)
    }

    @Test
    fun volumeDownPassesThroughAndOnlyTheTripleKillsGlobally() {
        val bus = EmergencyStopBus()
        var vibrations = 0
        val keys = VolumeDownEmergencyStop(bus) { vibrations++ }
        for (time in listOf(0L, 1_201L, 2_402L)) {
            assertFalse(keys.onKeyDown(KEYCODE_VOLUME_DOWN, time, repeatCount = 0))
            assertFalse(bus.isKilled())
        }
        assertFalse(keys.onKeyDown(KEYCODE_VOLUME_UP, 2_500L, repeatCount = 0))
        assertFalse(keys.onKeyDown(KEYCODE_VOLUME_DOWN, 3_000L, repeatCount = 0))
        assertFalse(keys.onKeyDown(KEYCODE_VOLUME_DOWN, 3_200L, repeatCount = 1))
        assertFalse(keys.onKeyDown(KEYCODE_VOLUME_DOWN, 3_800L, repeatCount = 0))
        assertFalse(bus.isKilled())
        assertFalse(keys.onKeyDown(KEYCODE_VOLUME_DOWN, 4_200L, repeatCount = 0))
        assertTrue(bus.isKilled())
        assertEquals(EmergencyStopSource.VOLUME_DOWN_TRIPLE_TAP, bus.snapshot().source)
        assertEquals(1, vibrations)
    }

    @Test
    fun verifiesOnlySensitiveWindowsAndReusesTheCurrentWindowsProof() {
        var now = 0L
        val verifier = Mode1WindowVerification { now }
        val window = Mode1WindowVerification.Window(7, "target.app")
        val ordinary = WindowVerificationPurpose.forSurface(surface("商品列表"))
        val unknown = WindowSecurityState.UNKNOWN
        var calls = 0
        fun verify(purpose: WindowVerificationPurpose, tree: String = "tree") =
            verifier.verify(window, tree, unknown, purpose) { calls++; WindowVerificationResult.SAFE }
        assertEquals(WindowVerificationPurpose.ORDINARY, ordinary)
        assertEquals(unknown, verify(ordinary))
        assertEquals(0, calls)
        assertEquals(WindowVerificationPurpose.SENSITIVE, WindowVerificationPurpose.forSurface(surface("请输入验证码")))
        assertEquals(WindowVerificationPurpose.SENSITIVE, WindowVerificationPurpose.forSurface(surface("账单").copy(packageName = "com.eg.android.AlipayGphone")))
        val checkout = WindowVerificationPurpose.forSurface(surface("收银台"))
        assertEquals(WindowVerificationPurpose.CHECKOUT, checkout)
        assertEquals(WindowVerificationPurpose.L2, WindowVerificationPurpose.forSurface(surface("普通列表"), beforeL2 = true))
        assertEquals(WindowSecurityState.CONFIRMED_SAFE, verify(checkout))
        now = 1_199
        assertEquals(WindowSecurityState.CONFIRMED_SAFE, verify(WindowVerificationPurpose.L2))
        assertEquals(unknown, verify(WindowVerificationPurpose.L2, "changed"))
        assertEquals(1, calls)
        now = 1_200
        assertEquals(WindowSecurityState.CONFIRMED_SAFE, verify(checkout, "changed"))
        assertEquals(2, calls)
    }

    @Test
    fun screenshotRateLimitPreservesOrdinaryBrowsingAndDefersSensitiveAutomation() {
        var now = 40L
        val verifier = Mode1WindowVerification { now }
        val unknown = WindowSecurityState.UNKNOWN
        val checkout = WindowVerificationPurpose.CHECKOUT
        val window = Mode1WindowVerification.Window(7, "target.app")
        assertEquals(unknown, verifier.verify(window, "tree", unknown, checkout) { WindowVerificationResult.RATE_LIMITED })
        assertTrue(checkout.requiresHumanControl(unknown, true))
        assertTrue(WindowVerificationPurpose.L2.requiresHumanControl(unknown, true))
        assertFalse(WindowVerificationPurpose.ORDINARY.requiresHumanControl(unknown, true))
        assertEquals(unknown, verifier.verify(window.copy(id = 8), "tree", unknown, checkout) { fail("framework cooldown") })
        assertEquals(unknown, verifier.verify(window, "tree", unknown, WindowVerificationPurpose.ORDINARY) { fail("ordinary L1") })
        now += 1_200
        assertEquals(WindowSecurityState.SUSPECTED_PROTECTED,
            verifier.verify(window, "tree", unknown, checkout) { WindowVerificationResult.PROTECTED })
    }

    @Test
    fun recoveryBarHidesOnlyWhenTheServiceIsEnabledAndBound() {
        assertFalse(AccessibilityRecovery.visible(true, true))
        assertTrue(AccessibilityRecovery.visible(true, false))
        assertTrue(AccessibilityRecovery.visible(false, true))
        assertTrue(AccessibilityRecovery.visible(false, false))
    }

    private fun run() = Mode1UserPause("task", "mars.app", setOf("home.app"), "target.app").apply {
        activate(0)
        foreground("target.app", 0)
    }

    private fun surface(label: String) = ObservedSurface(
        label, 100L, ExecutionMode.MODE_1_ACCESSIBILITY, "target.app",
        viewportWidthPx = 200, viewportHeightPx = 200, isSecureFlagSuspected = false,
        nodes = listOf(PrunedNode("target", text = label, bounds = RectPx(0, 0, 40, 40), clickable = true)),
        surfaceFingerprint = label,
    )
}
