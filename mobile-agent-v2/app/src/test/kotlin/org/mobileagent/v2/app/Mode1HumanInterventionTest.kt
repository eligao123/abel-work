package org.mobileagent.v2.app

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.Mode1InterventionCountdown.Emphasis
import org.mobileagent.v2.app.terminal.TimelineRetryAttempts
import org.mobileagent.v2.app.terminal.TimelineRetryState
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.kernel.EcdsaP256TokenSigner
import org.mobileagent.v2.kernel.EcdsaP256TokenVerifier
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.SessionState
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.InputActuator
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.RefusedResponseWithUsageException
import org.mobileagent.v2.spi.ScreenObserver
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.spi.WindowSecurityState

class Mode1HumanInterventionTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun timeoutRecoveryCopyKeepsThePendingQuestionAndOnlyOffersAnExplicitRestart() {
        val goal = "打开美团并挑选午餐"
        val request = Mode1InterventionRequest.Clarification(
            3, "com.sankuai.meituan", "选择哪种规格？\n选择大份", emptyList(), "",
        )
        val reason = "${Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT} · 等待超时"

        val recovery = checkNotNull(interventionTimeoutRecovery(reason, goal, request))
        val summary = recovery.summary
        assertTrue(summary.contains("等待回复超时"))
        assertTrue(summary.contains("已安全暂停"))
        assertTrue(summary.contains("本次执行已结束"))
        assertTrue(summary.contains("第 3 步"))
        assertTrue(summary.contains("选择哪种规格？ 选择大份"))
        assertTrue(summary.contains("重新发起或调整指令"))
        assertEquals(goal, recovery.prompt)
        assertNull(interventionTimeoutRecovery(Mode1HumanIntervention.STATUS_CANCELLED_BY_USER, goal, request))
        assertNull(interventionTimeoutRecovery(reason, goal, request, superseded = true))
        assertNull(checkNotNull(interventionTimeoutRecovery(reason, " ", request)).prompt)

        val payment = Mode1InterventionRequest.PaymentAuthHandoff(
            4, "shop.app", "等待本人完成验证", "确认支付", "",
        )
        val paymentSummary = checkNotNull(interventionTimeoutRecovery(reason, goal, payment)).summary
        assertTrue(paymentSummary.contains("第 4 步"))
        assertTrue(paymentSummary.contains("等待本人完成验证"))
        assertTrue(paymentSummary.contains("核对订单和付款状态"))
    }

    @Test
    fun checkoutTimeoutCanRecoverButAnOrdinaryL2RefusalCannot() {
        val goal = "确认订单"
        val checkout = Mode1InterventionRequest.CheckoutReview(6, "shop.app", "确认收货方式")
        val refused = "L2_APPROVAL_REFUSED"
        val recovery = checkNotNull(interventionTimeoutRecovery(refused, goal, checkout))
        assertTrue(recovery.summary.contains("已安全暂停"))
        assertTrue(recovery.summary.contains("第 6 步"))
        assertTrue(recovery.summary.contains("确认收货方式"))
        assertTrue(recovery.summary.contains("核对订单和付款状态"))
        assertEquals(goal, recovery.prompt)
        assertNull(interventionTimeoutRecovery(refused, goal, null))
        assertNull(interventionTimeoutRecovery(refused, goal, checkout, superseded = true))
    }

    @Test
    fun timeoutRecoverySubmissionIsSingleShotAndCanRetryAfterRejectedSubmission() {
        val attempts = TimelineRetryAttempts()
        val messageId = "timeout-task"

        assertEquals(TimelineRetryState.READY, attempts.state(messageId))
        assertTrue(attempts.begin(messageId))
        assertEquals(TimelineRetryState.STARTING, attempts.state(messageId))
        assertFalse(attempts.begin(messageId))
        attempts.finish(messageId, submitted = false)
        assertEquals(TimelineRetryState.READY, attempts.state(messageId))

        assertTrue(attempts.begin(messageId))
        attempts.finish(messageId, submitted = true)
        assertEquals(TimelineRetryState.SUBMITTED, attempts.state(messageId))
        assertFalse(attempts.begin(messageId))
    }

    @Test
    fun timeoutAndTaskControlsUseLegibleThemeColors() {
        for (palette in listOf(MarsThemeTokens.EYE_CARE_DARK, MarsThemeTokens.EYE_CARE_DARK_WARM, MarsThemeTokens.EYE_CARE_LIGHT)) {
            assertTrue(MarsColorMath.contrastRatio(palette.textPrimary, palette.surfaceElevated) >= 4.5)
            assertTrue(MarsColorMath.contrastRatio(palette.inkWarning, palette.surfaceElevated) >= 4.5)
            for (role in listOf(MarsSemantic.ACCENT, MarsSemantic.NEUTRAL, MarsSemantic.DANGER)) {
                assertTrue(MarsColorMath.contrastRatio(palette.ink(role), palette.badgeContainer(role)) >= 4.5)
            }
        }
    }

    @Test
    fun countdownCoversTheDefaultClarificationAndPaymentRanges() {
        val requests = listOf(
            Mode1InterventionRequest.Clarification(1, "shop.app", "选什么规格？", emptyList(), "") to 120L,
            Mode1InterventionRequest.PaymentAuthHandoff(2, "shop.app", "请验证", "付款", "") to 180L,
        )
        for ((request, timeout) in requests) {
            var now = 5_000L
            val countdown = Mode1InterventionCountdown(request.timeoutSeconds) { now }
            val deadline = now + timeout * 1_000L
            assertEquals(deadline, countdown.deadlineElapsedMs)
            assertEquals("剩余 ${timeout / 60} 分 00 秒后自动安全暂停", countdown.status().text)

            val expected = listOf(
                Triple(60L, "剩余 1 分 00 秒后自动安全暂停", Emphasis.NORMAL),
                Triple(59L, "剩余 59 秒后自动安全暂停", Emphasis.NORMAL),
                Triple(31L, "剩余 31 秒后自动安全暂停", Emphasis.NORMAL),
                Triple(30L, "剩余 30 秒后自动安全暂停", Emphasis.WARNING),
                Triple(1L, "剩余 01 秒后自动安全暂停", Emphasis.WARNING),
                Triple(0L, "等待已超时，正在安全暂停…", Emphasis.DANGER),
            )
            for ((seconds, text, emphasis) in expected) {
                now = deadline - seconds * 1_000L
                assertEquals(Mode1InterventionCountdown.Status(seconds, text, emphasis), countdown.status())
            }
        }
    }

    @Test
    fun customCountdownRoundsUpAndNeverReturnsNegativeSeconds() {
        val request = Mode1InterventionRequest.Clarification(
            1, "shop.app", "选什么规格？", emptyList(), "", timeoutSeconds = 2L,
        )
        var now = 10_000L
        val countdown = Mode1InterventionCountdown(request.timeoutSeconds) { now }
        assertEquals(12_000L, countdown.deadlineElapsedMs)
        val remaining = listOf(10_000L, 10_999L, 11_000L, 11_999L, 12_000L, 15_000L)
            .map { sample ->
                now = sample
                countdown.status().remainingSeconds
            }
        assertEquals(listOf(2L, 2L, 1L, 1L, 0L, 0L), remaining)
    }

    @Test
    fun bothUiSurfacesReadTheSameCountdownForEachPendingRequest() {
        val prompt = Mode1InterventionPrompt(
            Mode1InterventionRequest.CheckoutReview(2, "shop.app", "请核对订单"), sandbox = false,
        )
        val other = Mode1InterventionPrompt(prompt.request, sandbox = false)
        assertNull(Mode1InterventionCountdown.forPrompt(prompt))
        Mode1InterventionCountdown.start(prompt)
        try {
            val countdown = checkNotNull(Mode1InterventionCountdown.forPrompt(prompt))
            assertSame(countdown, Mode1InterventionCountdown.forPrompt(prompt))
            assertNull(Mode1InterventionCountdown.forPrompt(other))
        } finally {
            Mode1InterventionCountdown.finish(prompt)
        }
        assertNull(Mode1InterventionCountdown.forPrompt(prompt))
    }

    @Test
    fun countdownInkHasSufficientContrastOnItsPanelSurfaces() {
        val dark = MarsThemeTokens.EYE_CARE_DARK
        val light = MarsThemeTokens.EYE_CARE_LIGHT
        val surfaces = listOf(dark to dark.surfaceElevated, light to light.surfaceElevated, dark to 0xFF0A0B0E.toInt())
        for ((palette, background) in surfaces) {
            for (color in listOf(palette.textSecondary, palette.inkWarning, palette.inkDanger)) {
                assertTrue(MarsColorMath.contrastRatio(color, background) >= 4.5)
            }
        }
    }

    private inner class Harness(
        val dbName: String = "hitl-${System.nanoTime()}.sqlite",
    ) {
        val store = JdbcSqliteStore.open(directory.resolve(dbName).toString())
        var now = 1_000_000L
        val clock = object : Clock {
            override fun monotonicNanos(): Long = now
        }
        val keys = EcdsaP256TokenVerifier.generateKeyPair()
        val ledger = DurableActionLedger(store, clock, EcdsaP256TokenVerifier(keys.public))
        val budget = BudgetAndUsageGuard(store, 1000, 30, 1000, 30, clock)
        val audit = AuditLogStore(store)
        val bus = EmergencyStopBus()
        val executed = mutableListOf<ActionProposal>()
        val prompts = mutableListOf<String>()
        val phases = mutableListOf<TaskCapsulePhase>()
        var approvalCalls = 0
        var backendCalls = 0
        var currentSurface: ObservedSurface = ObservedSurface(
            captureId = "cap-default",
            monotonicNanos = now,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2400,
            isSecureFlagSuspected = false,
            nodes = listOf(
                PrunedNode("n1", text = "选择规格", bounds = RectPx(10, 10, 400, 120), clickable = true),
            ),
            surfaceFingerprint = "fp-default",
            windowSecurityState = WindowSecurityState.UNKNOWN,
        )

        val controller = AntiDowngradeSessionController.mode1(
            object : ScreenObserver {
                override fun observe(): ObservedSurface = currentSurface
            },
            object : InputActuator {
                override fun execute(proposal: ActionProposal): ActionExecutionResult {
                    executed += proposal
                    return ActionExecutionResult(executed = true)
                }
            },
        )

        fun createOrchestrator(
            captures: ArrayDeque<Mode1Capture>,
            onHumanIntervention: ((Mode1InterventionRequest) -> Mode1InterventionDecision)? = null,
            nextBrain: (ObservedSurface, String) -> BrainResponse = { surface, _ ->
                BrainResponse(
                    proposal = ActionProposal(
                        actionId = "done-${backendCalls}",
                        sessionId = "s",
                        captureId = surface.captureId,
                        monotonicDeadlineNanos = now + 5_000_000_000L,
                        actionKind = ActionKind.UNKNOWN,
                        expectedSurfaceFingerprint = surface.surfaceFingerprint,
                    ),
                    usage = TokenUsage(3, 2),
                    done = true,
                    summary = "completed",
                )
            },
        ): Mode1TaskOrchestrator {
            bus.bindSession(controller)
            return Mode1TaskOrchestrator(
                captureProvider = SurfaceCaptureProvider {
                    val next = captures.removeFirstOrNull()?.let { cap ->
                        cap.copy(surface = cap.surface.copy(monotonicNanos = now))
                    } ?: Mode1Capture(currentSurface.copy(monotonicNanos = now), "ok".toByteArray())
                    currentSurface = next.surface
                    next
                },
                slowBrain = object : SlowBrainBackend {
                    override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                        backendCalls++
                        prompts += prompt
                        return nextBrain(surface, prompt)
                    }
                },
                budgetGuard = budget,
                session = controller,
                ledger = ledger,
                gate2 = Gate2ActionVerifier(clock),
                approval = L2ApprovalProvider { sessionId, proposal, hash, _ ->
                    approvalCalls++
                    val token = DurableActionLedger.signCanonical(
                        EcdsaP256TokenSigner(keys.private),
                        sessionId,
                        proposal.actionId,
                        currentSurface.surfaceFingerprint,
                        hash,
                        proposal.monotonicDeadlineNanos,
                    )
                    L2ApprovalResult.approved(token, L2AuthMethod.BIOMETRIC)
                },
                emergencyKilled = bus::isKilled,
                clock = clock,
                auditLog = audit,
                overlayPhase = { phases += it },
                sleep = { delay -> now += delay * 1_000_000L },
                ownPackageName = "org.mobileagent.v2.app",
                onHumanIntervention = onHumanIntervention,
            )
        }
    }

    private fun surface(
        pkg: String = "com.sankuai.meituan",
        captureId: String = "cap-1",
        fingerprint: String = "fp-1",
        securityState: WindowSecurityState = WindowSecurityState.UNKNOWN,
        nodes: List<PrunedNode>,
        activityHint: String? = null,
    ): ObservedSurface = ObservedSurface(
        captureId = captureId,
        monotonicNanos = 1_000_000L,
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = pkg,
        activityHint = activityHint,
        viewportWidthPx = 1080,
        viewportHeightPx = 2400,
        isSecureFlagSuspected = securityState == WindowSecurityState.SUSPECTED_PROTECTED,
        nodes = nodes,
        surfaceFingerprint = fingerprint,
        windowSecurityState = securityState,
    )

    private fun captureOf(s: ObservedSurface): Mode1Capture = Mode1Capture(s, "ok".toByteArray())

    @Test
    fun `payment auth detector distinguishes biometric pin flag_secure and completed pages`() {
        val bioSurface = surface(
            nodes = listOf(PrunedNode("b1", text = "请使用指纹验证完成支付", bounds = RectPx(10, 10, 500, 120))),
        )
        val enPinSurface = surface(
            nodes = listOf(PrunedNode("b2", text = "Enter PIN to verify identity", bounds = RectPx(10, 10, 500, 120))),
        )
        val nonPayProtected = surface(
            securityState = WindowSecurityState.SUSPECTED_PROTECTED,
            nodes = listOf(PrunedNode("p0", text = "隐私设置", bounds = RectPx(10, 10, 300, 100))),
        )
        val paidConfirmation = surface(
            nodes = listOf(
                PrunedNode("done1", text = "支付成功", bounds = RectPx(10, 10, 300, 100)),
                PrunedNode("done2", text = "实付金额 ¥28.50", bounds = RectPx(10, 120, 400, 200)),
                PrunedNode("done3", text = "查看订单", bounds = RectPx(10, 220, 300, 300), clickable = true),
            ),
        )
        val activeCheckout = surface(
            nodes = listOf(
                PrunedNode("c1", text = "应付金额 ¥28.50", bounds = RectPx(10, 10, 300, 100)),
                PrunedNode("c2", text = "确认付款", bounds = RectPx(10, 200, 300, 300), clickable = true),
            ),
        )

        assertTrue(PaymentAuthSurfaceDetector.detectAuthSurface(bioSurface, inPaymentFlow = false) != null)
        assertTrue(PaymentAuthSurfaceDetector.detectAuthSurface(enPinSurface, inPaymentFlow = false) != null)
        assertNull(PaymentAuthSurfaceDetector.detectAuthSurface(nonPayProtected, inPaymentFlow = false))
        assertTrue(PaymentAuthSurfaceDetector.detectAuthSurface(nonPayProtected, inPaymentFlow = true) != null)

        assertFalse(PaymentAuthSurfaceDetector.isStillOnPaymentOrAuthSurface(paidConfirmation, inPaymentFlow = true))
        assertFalse(PaymentAuthSurfaceDetector.isPaymentFlowSurface(paidConfirmation))
        assertTrue(PaymentAuthSurfaceDetector.isPaymentFlowSurface(activeCheckout))
        assertTrue(PaymentAuthSurfaceDetector.isStillOnPaymentOrAuthSurface(activeCheckout, inPaymentFlow = true))
        assertTrue(PaymentAuthSurfaceDetector.isStillOnPaymentOrAuthSurface(bioSurface, inPaymentFlow = false))
    }

    @Test
    fun `f1 biometric surface hands off without clicking and resumes to order confirmation`() {
        val bio = surface(
            captureId = "cap-bio",
            fingerprint = "fp-bio",
            nodes = listOf(
                PrunedNode("bio-title", text = "安全验证", bounds = RectPx(20, 20, 500, 80)),
                PrunedNode("bio", text = "指纹验证付款", bounds = RectPx(20, 100, 500, 200), clickable = true),
            ),
        )
        val paid = surface(
            captureId = "cap-paid",
            fingerprint = "fp-paid",
            nodes = listOf(
                PrunedNode("paid", text = "支付成功 · 实付 ¥28.5", bounds = RectPx(20, 20, 500, 120)),
                PrunedNode("order-btn", text = "查看订单", bounds = RectPx(20, 140, 500, 220), clickable = true),
            ),
        )
        val harness = Harness()
        harness.store.use {
            val requests = mutableListOf<Mode1InterventionRequest>()
            val orchestrator = harness.createOrchestrator(
                captures = ArrayDeque(listOf(captureOf(bio), captureOf(paid), captureOf(paid))),
                onHumanIntervention = { req ->
                    requests += req
                    val session = harness.audit.sessions().single()
                    assertEquals(Mode1HumanIntervention.STATUS_WAITING_HUMAN_AUTH, session.status)
                    assertNull(session.endedAtMs)
                    Mode1InterventionDecision.AuthDoneResume
                },
            )
            val result = orchestrator.run("t-bio", "下单并完成付款", maxSteps = 3, sessionId = "s-bio")
            assertTrue(result.completed)
            assertEquals(1, requests.size)
            assertTrue(requests.single() is Mode1InterventionRequest.PaymentAuthHandoff)
            assertEquals(1, harness.backendCalls)
            assertTrue("USER_VERIFIED_RESUMED" in harness.prompts.single())
            assertTrue(harness.executed.isEmpty())
            assertTrue(harness.phases.any { it is TaskCapsulePhase.AwaitingUser })
        }
    }

    @Test
    fun `f1 external l2 payment hands off when handler exists and keeps strict refusal without handler`() {
        val checkout = surface(
            captureId = "cap-pay",
            fingerprint = "fp-pay",
            securityState = WindowSecurityState.UNKNOWN,
            nodes = listOf(PrunedNode("pay", text = "确认支付", bounds = RectPx(20, 20, 300, 100), clickable = true)),
        )
        fun payBrain(): (ObservedSurface, String) -> BrainResponse = { s, _ ->
            BrainResponse(
                proposal = ActionProposal(
                    actionId = "act-pay",
                    sessionId = "s",
                    captureId = s.captureId,
                    monotonicDeadlineNanos = 10_000_000_000L,
                    actionKind = ActionKind.PAY,
                    nodeId = "pay",
                    expectedSurfaceFingerprint = s.surfaceFingerprint,
                ),
                usage = TokenUsage(3, 2),
                done = false,
            )
        }

        // With HITL handler: hands off to user with 0 clicks and 0 L2 approvals, AuthDoneFinish completes cleanly.
        val h1 = Harness("hitl-l2-on.sqlite")
        h1.store.use {
            val requests = mutableListOf<Mode1InterventionRequest>()
            val orch = h1.createOrchestrator(
                captures = ArrayDeque(listOf(captureOf(checkout), captureOf(checkout))),
                onHumanIntervention = { req ->
                    requests += req
                    Mode1InterventionDecision.AuthDoneFinish
                },
                nextBrain = payBrain(),
            )
            val res = orch.run("t-l2-on", "去付款", maxSteps = 3, sessionId = "s-l2-on")
            assertTrue(res.completed)
            assertEquals(1, requests.size)
            assertEquals(0, h1.approvalCalls)
            assertTrue(h1.executed.isEmpty())
            val frame = h1.audit.forSession("s-l2-on").single()
            assertTrue(frame.detail?.contains("USER_CONFIRMED_HANDOFF_DONE") == true)
        }

        // Without HITL handler: preserves strict WINDOW_SECURITY_UNKNOWN_REFUSED behavior.
        val h2 = Harness("hitl-l2-off.sqlite")
        h2.store.use {
            val orch = h2.createOrchestrator(
                captures = ArrayDeque(listOf(captureOf(checkout), captureOf(checkout))),
                onHumanIntervention = null,
                nextBrain = payBrain(),
            )
            val res = orch.run("t-l2-off", "去付款", maxSteps = 3, sessionId = "s-l2-off")
            assertFalse(res.completed)
            assertEquals("WINDOW_SECURITY_UNKNOWN_REFUSED · flag_secure_unverified", res.haltedReason)
            assertEquals(0, h2.approvalCalls)
            assertTrue(h2.executed.isEmpty())
        }
    }

    @Test
    fun `f1 flag_secure after payment context hands off instead of hard aborting`() {
        val checkout = surface(
            captureId = "cap-chk",
            fingerprint = "fp-chk",
            securityState = WindowSecurityState.UNKNOWN,
            nodes = listOf(
                PrunedNode("amount", text = "应付金额 ¥50", bounds = RectPx(10, 10, 300, 80)),
                PrunedNode("next", text = "下一步", bounds = RectPx(10, 100, 300, 200), clickable = true),
            ),
        )
        val securePin = surface(
            captureId = "cap-sec",
            fingerprint = "fp-sec",
            securityState = WindowSecurityState.SUSPECTED_PROTECTED,
            nodes = emptyList(),
        )
        val h = Harness()
        h.store.use {
            val requests = mutableListOf<Mode1InterventionRequest>()
            val orch = h.createOrchestrator(
                captures = ArrayDeque(listOf(captureOf(checkout), captureOf(checkout), captureOf(securePin))),
                onHumanIntervention = { req ->
                    requests += req
                    Mode1InterventionDecision.AuthDoneFinish
                },
                nextBrain = { s, _ ->
                    BrainResponse(
                        proposal = ActionProposal(
                            actionId = "act-next",
                            sessionId = "s",
                            captureId = s.captureId,
                            monotonicDeadlineNanos = 10_000_000_000L,
                            actionKind = ActionKind.TAP,
                            nodeId = "next",
                            expectedSurfaceFingerprint = s.surfaceFingerprint,
                        ),
                        usage = TokenUsage(3, 2),
                    )
                },
            )
            val res = orch.run("t-sec-pay", "结账", maxSteps = 3, sessionId = "s-sec-pay")
            assertTrue(res.completed)
            assertEquals(1, requests.size)
            val handoff = requests.single() as Mode1InterventionRequest.PaymentAuthHandoff
            assertTrue("FLAG_SECURE" in handoff.reasonSummary)
            assertEquals(1, h.executed.size) // only the L1 pre-checkout tap; zero taps on FLAG_SECURE
        }
    }

    @Test
    fun `ordinary external page clears payment context before unrelated flag secure window`() {
        assertFlagSecureAfterPayment(
            ordinaryPackages = listOf("org.example.unrelated"),
            expectedHandoff = false,
        )
    }

    @Test
    fun `two same app steps decay payment context and one step including recapture preserves it`() {
        assertFlagSecureAfterPayment(listOf("com.sankuai.meituan"), expectedHandoff = true)
        assertFlagSecureAfterPayment(List(2) { "com.sankuai.meituan" }, expectedHandoff = false)
    }

    @Test
    fun `switching to an ordinary payment channel frame preserves the secure handoff`() {
        assertFlagSecureAfterPayment(listOf("com.eg.android.AlipayGphone"), expectedHandoff = true)
    }

    private fun assertFlagSecureAfterPayment(ordinaryPackages: List<String>, expectedHandoff: Boolean) {
        val nodes = listOf(
            PrunedNode("label", text = "商品详情", bounds = RectPx(10, 10, 300, 80)),
            PrunedNode("next", text = "下一步", bounds = RectPx(10, 100, 300, 200), clickable = true),
        )
        val frames = buildList {
            add(surface(nodes = listOf(nodes.first().copy(text = "应付金额 ¥50"), nodes.last())))
            for ((index, pkg) in ordinaryPackages.withIndex()) {
                add(surface(pkg, "cap-ordinary-$index", "fp-ordinary-$index", nodes = nodes))
            }
            add(surface(
                pkg = ordinaryPackages.last(), captureId = "cap-protected", fingerprint = "fp-protected",
                securityState = WindowSecurityState.SUSPECTED_PROTECTED, nodes = emptyList(),
            ))
        }
        var frame = 0
        var now = 1_000_000L
        val clock = object : Clock { override fun monotonicNanos(): Long = now }
        val observer = object : ScreenObserver {
            override fun observe() = frames[frame].copy(monotonicNanos = now)
        }
        val session = AntiDowngradeSessionController.mode1(observer, object : InputActuator {
            override fun execute(proposal: ActionProposal): ActionExecutionResult {
                frame++
                return ActionExecutionResult(true)
            }
        })
        val store = TaskBudgetStore()
        val requests = mutableListOf<Mode1InterventionRequest>()
        val result = Mode1TaskOrchestrator(
            captureProvider = SurfaceCaptureProvider { captureOf(observer.observe()) },
            slowBrain = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long) = BrainResponse(
                    ActionProposal(
                        "tap-$frame", "session", surface.captureId, deadlineNanos, ActionKind.TAP,
                        nodeId = "next", expectedSurfaceFingerprint = surface.surfaceFingerprint,
                    ),
                    TokenUsage(3, 2),
                )
            },
            budgetGuard = BudgetAndUsageGuard(store, 1000, 30, 1000, 30, clock),
            session = session,
            ledger = DurableActionLedger(store, clock),
            gate2 = Gate2ActionVerifier(clock),
            approval = L2ApprovalProvider { _, _, _, _ -> error("No L2 approval expected") },
            clock = clock,
            sleep = { now += it * 1_000_000L },
            onHumanIntervention = { requests += it; Mode1InterventionDecision.AuthDoneFinish },
        ).run("task", "浏览商品", maxSteps = 5, sessionId = "session")

        assertEquals(ordinaryPackages.size + 1, result.executedActions)
        if (expectedHandoff) {
            assertTrue(result.completed)
            assertTrue((requests.single() as Mode1InterventionRequest.PaymentAuthHandoff).reasonSummary.contains("FLAG_SECURE"))
        } else {
            assertFalse(result.completed)
            assertEquals("SURFACE_BLOCKED_FLAG_SECURE", result.haltedReason)
            assertTrue(result.securityBlocked)
            assertTrue(requests.isEmpty())
        }
    }

    @Test
    fun `f1 auth resume while still on payment screen pauses safely without clicking`() {
        val stillCheckout = surface(
            captureId = "cap-still",
            fingerprint = "fp-still",
            nodes = listOf(PrunedNode("pay", text = "指纹支付", bounds = RectPx(20, 20, 300, 100), clickable = true)),
        )
        val h = Harness()
        h.store.use {
            val orch = h.createOrchestrator(
                captures = ArrayDeque(listOf(captureOf(stillCheckout), captureOf(stillCheckout))),
                onHumanIntervention = { Mode1InterventionDecision.AuthDoneResume },
            )
            val res = orch.run("t-still", "付款", maxSteps = 3, sessionId = "s-still")
            assertFalse(res.completed)
            assertFalse(res.securityBlocked)
            assertTrue(res.haltedReason?.startsWith(Mode1HumanIntervention.STATUS_PAYMENT_AUTH_PENDING) == true)
            assertTrue(res.haltedReason?.contains("USER_AUTH_RETURNED_STILL_ON_PAYMENT_PAGE") == true)
            assertTrue(h.executed.isEmpty())
            assertEquals(0, h.backendCalls)
        }
    }

    @Test
    fun `f1 timeout pauses cleanly and emergency stop halts with HALTED_USER_KILL`() {
        val bio = surface(
            captureId = "cap-to",
            fingerprint = "fp-to",
            nodes = listOf(PrunedNode("bio", text = "输入支付密码", bounds = RectPx(10, 10, 300, 100))),
        )
        val hTimeout = Harness("hitl-timeout.sqlite")
        hTimeout.store.use {
            val res = hTimeout.createOrchestrator(
                captures = ArrayDeque(listOf(captureOf(bio))),
                onHumanIntervention = { Mode1InterventionDecision.TimedOut },
            ).run("t-to", "付款", maxSteps = 2, sessionId = "s-to")
            assertFalse(res.completed)
            assertFalse(res.securityBlocked)
            assertTrue(res.haltedReason?.startsWith(Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT) == true)
            assertTrue(hTimeout.executed.isEmpty())
        }

        val hStop = Harness("hitl-stop.sqlite")
        hStop.store.use {
            val res = hStop.createOrchestrator(
                captures = ArrayDeque(listOf(captureOf(bio))),
                onHumanIntervention = {
                    hStop.bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
                    Mode1InterventionDecision.Cancel
                },
            ).run("t-stop", "付款", maxSteps = 2, sessionId = "s-stop")
            assertFalse(res.completed)
            assertEquals("HALTED_USER_KILL", res.haltedReason)
            assertEquals(SessionState.HALTED_USER_KILL, hStop.controller.state)
            assertTrue(hStop.executed.isEmpty())
        }
    }

    @Test
    fun `f2 protocol parses clarification questions options and rejects malformed clarification payloads`() {
        val validJson = """
            {
              "actionKind": null,
              "nodeId": null,
              "xPx": null,
              "yPx": null,
              "endXPx": null,
              "endYPx": null,
              "text": null,
              "done": false,
              "summary": null,
              "clarificationQuestion": "通讯录里有两个张三，要联系哪一位？",
              "clarificationOptions": ["张三（同事）", "张三（家人）"]
            }
        """.trimIndent()
        val parsed = CloudSlowBrainProtocol.parseResponseJson(CloudSlowBrainProtocolTest.envelope(validJson))
        assertEquals(ActionKind.UNKNOWN, parsed.actionKind)
        assertFalse(parsed.done)
        assertEquals("通讯录里有两个张三，要联系哪一位？", parsed.clarificationQuestion)
        assertEquals(listOf("张三（同事）", "张三（家人）"), parsed.clarificationOptions)

        val brainResp = parsed.toBrainResponse(
            surface(nodes = listOf(PrunedNode("n1", text = "张三", bounds = RectPx(0, 0, 100, 100)))),
            10_000_000_000L,
        )
        val extracted = CloudSlowBrainProtocol.extractClarification(brainResp)
        assertEquals("通讯录里有两个张三，要联系哪一位？", extracted?.question)
        assertEquals(listOf("张三（同事）", "张三（家人）"), extracted?.options)

        // > 3 options, mixed done=true + clarification, or mixed actionKind + clarification must fail with exact usage preserved.
        val tooManyOptions = validJson.replace("""["张三（同事）", "张三（家人）"]""", """["1","2","3","4"]""")
        val mixedDone = validJson.replace("\"done\": false", "\"done\": true")
            .replace("\"summary\": null", "\"summary\": \"done\"")
        val mixedAction = validJson.replace("\"actionKind\": null", "\"actionKind\": \"HOME\"")
        val blankQuestion = validJson.replace("通讯录里有两个张三，要联系哪一位？", "   ")
        for (bad in listOf(tooManyOptions, mixedDone, mixedAction, blankQuestion)) {
            val err = assertThrows(RefusedResponseWithUsageException::class.java) {
                CloudSlowBrainProtocol.parseResponseJson(CloudSlowBrainProtocolTest.envelope(bad))
            }
            assertEquals(TokenUsage(3L, 2L), err.usage)
        }
    }

    @Test
    fun `f2 clarification suspends injects sanitized answer and enforces anti-nagging quota`() {
        val listPage = surface(
            captureId = "cap-list",
            fingerprint = "fp-list",
            nodes = listOf(
                PrunedNode("item1", text = "拿铁 中杯", bounds = RectPx(10, 10, 400, 100), clickable = true),
                PrunedNode("item2", text = "拿铁 大杯", bounds = RectPx(10, 120, 400, 220), clickable = true),
            ),
        )
        fun clarificationResponse(): BrainResponse {
            val json = """
                {"actionKind":null,"nodeId":null,"xPx":null,"yPx":null,"endXPx":null,"endYPx":null,"text":null,"done":false,"summary":null,"clarificationQuestion":"要选哪种杯型？","clarificationOptions":["中杯","大杯"]}
            """.trimIndent()
            return CloudSlowBrainProtocol.parseResponseJson(CloudSlowBrainProtocolTest.envelope(json))
                .toBrainResponse(listPage, 10_000_000_000L)
        }

        // Normal answer resumes and injects sanitized USER_CLARIFICATION into history.
        val h1 = Harness("hitl-clarify-ok.sqlite")
        h1.store.use {
            val requests = mutableListOf<Mode1InterventionRequest>()
            var asked = false
            val res = h1.createOrchestrator(
                captures = ArrayDeque(listOf(captureOf(listPage), captureOf(listPage))),
                onHumanIntervention = { req ->
                    requests += req
                    val session = h1.audit.sessions().single()
                    assertEquals(Mode1HumanIntervention.STATUS_WAITING_CLARIFICATION, session.status)
                    assertNull(session.endedAtMs)
                    Mode1InterventionDecision.ClarificationAnswer("选择\n大杯 api_key=secret123")
                },
                nextBrain = { s, _ ->
                    if (!asked) {
                        asked = true
                        clarificationResponse()
                    } else {
                        BrainResponse(
                            proposal = ActionProposal(
                                actionId = "act-done",
                                sessionId = "s",
                                captureId = s.captureId,
                                monotonicDeadlineNanos = 10_000_000_000L,
                                actionKind = ActionKind.UNKNOWN,
                                expectedSurfaceFingerprint = s.surfaceFingerprint,
                            ),
                            usage = TokenUsage(2, 2),
                            done = true,
                            summary = "已选大杯",
                        )
                    }
                },
            ).run("t-clarify", "点一杯拿铁", maxSteps = 4, sessionId = "s-clarify")
            assertTrue(res.completed)
            assertEquals(1, requests.size)
            assertEquals(2, h1.backendCalls)
            val secondPrompt = h1.prompts[1]
            assertTrue("USER_CLARIFICATION:" in secondPrompt)
            assertTrue("[REDACTED]" in secondPrompt)
            assertFalse("secret123" in secondPrompt)
        }

        // Consecutive clarification nag on maxSteps pauses safely with PAUSED_CLARIFICATION_LIMIT instead of spamming user.
        val h2 = Harness("hitl-clarify-nag.sqlite")
        h2.store.use {
            var interventionCount = 0
            val res = h2.createOrchestrator(
                captures = ArrayDeque(listOf(captureOf(listPage), captureOf(listPage))),
                onHumanIntervention = {
                    interventionCount++
                    Mode1InterventionDecision.ClarificationAnswer("大杯")
                },
                nextBrain = { _, _ -> clarificationResponse() },
            ).run("t-nag", "点一杯拿铁", maxSteps = 2, sessionId = "s-nag")
            assertFalse(res.completed)
            assertFalse(res.securityBlocked)
            assertEquals(1, interventionCount)
            assertTrue(res.haltedReason?.startsWith(Mode1HumanIntervention.STATUS_CLARIFICATION_LIMIT) == true)
        }
    }

    @Test
    fun `notification router and task capsule phases sanitize secrets and format awaiting user states`() {
        val payReq = Mode1InterventionRequest.PaymentAuthHandoff(
            step = 8,
            targetPackage = "com.sankuai.meituan",
            reasonSummary = "检测到指纹验证 Bearer topsecret999 4111111111111111",
            actionSummary = "确认支付",
            budgetSummary = "第 8/64 步",
        )
        val title = Mode1InterventionNotificationRouter.formatTitle(payReq)
        val body = Mode1InterventionNotificationRouter.formatBody(payReq)
        assertTrue("支付/认证" in title)
        assertFalse("topsecret999" in body)
        assertFalse("4111111111111111" in body)
        assertTrue("第 8 步" in body)

        val route = Mode1InterventionNotificationRouter.parseRoute(
            interventionFlag = true,
            kindExtra = Mode1InterventionNotificationRouter.KIND_PAYMENT_AUTH,
        )
        assertTrue(route.openChatTab)
        assertEquals(Mode1InterventionNotificationRouter.KIND_PAYMENT_AUTH, route.kind)

        assertEquals("S8 待你验证支付 · 急停", TaskCapsulePhase.AwaitingUser(8, "待你验证支付").label())
        assertEquals("S3 待你确认 · 急停", TaskCapsulePhase.AwaitingUser(3, "待你确认").label())
        assertEquals(
            "已暂停 · 急停",
            taskCapsuleFinalPhase(false, false, haltedReason = Mode1HumanIntervention.STATUS_PAYMENT_AUTH_PENDING).label(),
        )
        assertEquals(
            "已暂停 · 急停",
            taskCapsuleFinalPhase(false, false, haltedReason = Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT).label(),
        )
        assertEquals(
            "已停止 · 急停",
            taskCapsuleFinalPhase(false, false, haltedReason = Mode1HumanIntervention.STATUS_CANCELLED_BY_USER).label(),
        )
    }

    @Test
    fun `minimum order notification shows the unanswered question and opens chat`() {
        val question = "当前还差 12 元起送，怎么处理？"
        val options = listOf("查看凑单推荐", "换一家无起送限制的店", "我手动加购")
        val request = Mode1InterventionRequest.Clarification(
            step = 5, targetPackage = "com.sankuai.meituan", question = question,
            options = options, budgetSummary = "第 5/64 步",
        )
        assertEquals(question, Mode1InterventionNotificationRouter.formatBody(request))
        assertTrue(Mode1InterventionNotificationRouter.parseRoute(
            interventionFlag = true,
            kindExtra = Mode1InterventionNotificationRouter.KIND_CLARIFICATION,
        ).openChatTab)
        assertFalse("secret12345" in Mode1InterventionNotificationRouter.formatBody(
            request.copy(question = "$question Bearer secret12345"),
        ))
    }

    @Test
    fun `body placeholder skeleton check never triggers on checkout auth or modal screens`() {
        val blankBlocks = List(8) { i ->
            PrunedNode("block-$i", className = "android.widget.TextView", bounds = RectPx(40, 600 + i * 120, 900, 660 + i * 120))
        }
        for (marker in listOf("确认订单", "立即支付", "短信验证码", "登录", "取消")) {
            val modalSurface = surface(
                nodes = listOf(PrunedNode("title", text = marker, bounds = RectPx(40, 140, 500, 220))) + blankBlocks,
            )
            assertFalse(PostActionSurfaceWaiter.isBodyPlaceholderSkeleton(modalSurface), "marker=$marker")
        }
        val protectedSurface = surface(
            securityState = WindowSecurityState.SUSPECTED_PROTECTED,
            nodes = blankBlocks,
        )
        assertFalse(PostActionSurfaceWaiter.isBodyPlaceholderSkeleton(protectedSurface))
    }
}
