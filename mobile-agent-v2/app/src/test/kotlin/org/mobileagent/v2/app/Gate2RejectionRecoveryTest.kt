package org.mobileagent.v2.app

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.kernel.EcdsaP256TokenSigner
import org.mobileagent.v2.kernel.EcdsaP256TokenVerifier
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.kernel.Gate2VerificationResult
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.LedgerState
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
import org.mobileagent.v2.spi.RiskLevel
import org.mobileagent.v2.spi.ScreenObserver
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.spi.WindowSecurityState
import java.nio.file.Path

/**
 * Pure JVM tests (zero `.so` loading) for Track G2-Diag:
 * - [Gate2RejectionClassifier] allowlist vs Fail-Closed classification
 * - Bounded UI drift / missing node auto-recovery (max 2 retries, reset after execution)
 * - Retry exhaustion Fail-Closed `GATE2_REJECTED` with structured diagnostic detail
 * - Zero retries on security/forged-captureId/L2/FLAG_SECURE/cross-package rejections
 * - Line 1463 L2 post-approval re-verification 3 distinct sub-reasons
 */
class Gate2RejectionRecoveryTest {
    @TempDir
    lateinit var directory: Path

    private val store: JdbcSqliteStore by lazy {
        JdbcSqliteStore.open(directory.resolve("g2_diag.sqlite").toString())
    }
    private var now = 1_000_000_000L
    private val clock = object : Clock {
        override fun monotonicNanos(): Long = now
    }
    private val keys = EcdsaP256TokenVerifier.generateKeyPair()
    private val ledger by lazy { DurableActionLedger(store, clock, EcdsaP256TokenVerifier(keys.public)) }
    private val budget by lazy { BudgetAndUsageGuard(store, 200, 20, 200, 20, clock) }
    private val audit by lazy { AuditLogStore(store) }

    @AfterEach
    fun tearDown() {
        store.close()
    }

    @Test
    fun `classifier strictly allows only non-security ui drift reasons and fails closed on all others`() {
        val safeSurface = ObservedSurface(
            captureId = "cap-1",
            monotonicNanos = now,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.shop.demo",
            viewportWidthPx = 1080,
            viewportHeightPx = 2400,
            isSecureFlagSuspected = false,
            nodes = listOf(PrunedNode("btn_ok", text = "确定", bounds = RectPx(10, 10, 100, 100), clickable = true)),
            surfaceFingerprint = "fp-1",
            windowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
        )
        val tapProposal = ActionProposal(
            actionId = "act-1",
            sessionId = "sess-1",
            captureId = safeSurface.captureId,
            monotonicDeadlineNanos = now + 10_000_000_000L,
            actionKind = ActionKind.TAP,
            nodeId = "btn_ok",
            expectedSurfaceFingerprint = safeSurface.surfaceFingerprint,
        )

        val allowlisted = listOf(
            "node does not exist" to "NODE_NOT_FOUND",
            "node id is not unique" to "NODE_ID_NOT_UNIQUE",
            "observed surface expired" to "OBSERVED_SURFACE_EXPIRED",
            "coordinates outside viewport" to "COORDINATES_OUTSIDE_VIEWPORT",
            "coordinates are not sourced from current surface" to "COORDINATES_NOT_ON_SURFACE",
            "coordinates outside target node" to "COORDINATES_OUTSIDE_NODE",
            "swipe endpoint outside viewport" to "SWIPE_ENDPOINT_OUTSIDE_VIEWPORT",
            "swipe endpoint outside target node" to "SWIPE_ENDPOINT_OUTSIDE_NODE",
        )
        for ((reason, expectedSubCode) in allowlisted) {
            val classified = Gate2RejectionClassifier.classify(
                Gate2VerificationResult(accepted = false, reason = reason),
                tapProposal,
                safeSurface,
            )
            assertTrue(classified is Gate2RejectionClassification.RecoverableUiDrift, "Expected recoverable for '$reason'")
            assertEquals(expectedSubCode, classified.subCode)
            if (expectedSubCode == "COORDINATES_OUTSIDE_NODE") {
                assertTrue(classified.reason.contains("目标节点中心"))
                assertTrue(classified.reason.contains("当前快照"))
            }
        }

        val hardBlockedReasons = listOf(
            "captureId mismatch",
            "surface fingerprint mismatch",
            "deadline expired",
            "surface is protected by FLAG_SECURE",
            "surface capture coverage is incomplete",
            "sensitive input rejected",
            "dangerous text controls rejected",
            "redacted placeholder rejected",
            "launch target package is blocked",
            "text target is not an editable surface node",
            "empty text",
            "some future unknown reason",
        )
        for (reason in hardBlockedReasons) {
            val classified = Gate2RejectionClassifier.classify(
                Gate2VerificationResult(accepted = false, reason = reason),
                tapProposal,
                safeSurface,
            )
            assertTrue(classified is Gate2RejectionClassification.NonRecoverable, "Expected NonRecoverable for '$reason'")
        }

        // Destructive / L2 actions must NEVER be classified as recoverable even if node is missing.
        for (kind in listOf(ActionKind.PAY, ActionKind.DELETE, ActionKind.SEND, ActionKind.SUBMIT)) {
            val classified = Gate2RejectionClassifier.classify(
                Gate2VerificationResult(accepted = false, reason = "node does not exist"),
                tapProposal.copy(actionKind = kind),
                safeSurface,
            )
            assertTrue(classified is Gate2RejectionClassification.NonRecoverable, "Destructive $kind must not recover")
        }

        // FLAG_SECURE surface must NEVER be classified as recoverable.
        val protectedSurface = safeSurface.copy(
            isSecureFlagSuspected = true,
            windowSecurityState = WindowSecurityState.SUSPECTED_PROTECTED,
        )
        val protectedClassified = Gate2RejectionClassifier.classify(
            Gate2VerificationResult(accepted = false, reason = "node does not exist"),
            tapProposal,
            protectedSurface,
        )
        assertTrue(protectedClassified is Gate2RejectionClassification.NonRecoverable)
    }

    @Test
    fun `recoverable ui drift self heals after 1 and 2 missing node or stale rejections and resets counter after execution`() {
        val prompts = mutableListOf<String>()
        val progress = mutableListOf<String>()
        val haptics = mutableListOf<HapticCue>()
        val executed = mutableListOf<ActionProposal>()
        var l2BlockedCalls = 0
        var backendCalls = 0
        var stage = 0

        fun surfaceForStage(): ObservedSurface = when (stage) {
            0 -> surface("cap-0", "fp-0", listOf(PrunedNode("btn_old", text = "旧按钮", bounds = RectPx(10, 10, 100, 100), clickable = true)))
            1 -> surface("cap-1", "fp-1", listOf(PrunedNode("btn_step1_new", text = "新按钮", bounds = RectPx(10, 120, 200, 220), clickable = true)))
            2 -> surface("cap-2", "fp-2", listOf(PrunedNode("btn_step2_ok", text = "继续", bounds = RectPx(10, 240, 200, 340), clickable = true)))
            else -> surface("cap-3", "fp-3", listOf(PrunedNode("btn_done", text = "完成", bounds = RectPx(10, 360, 200, 460), clickable = true)))
        }

        val controller = AntiDowngradeSessionController.mode1(
            object : ScreenObserver {
                override fun observe(): ObservedSurface = surfaceForStage()
            },
            object : InputActuator {
                override fun execute(proposal: ActionProposal): ActionExecutionResult {
                    executed += proposal
                    if (proposal.nodeId == "btn_step1_new") stage = 2
                    else if (proposal.nodeId == "btn_step2_ok") stage = 3
                    return ActionExecutionResult(true)
                }
            },
        )

        val orch = Mode1TaskOrchestrator(
            captureProvider = SurfaceCaptureProvider { Mode1Capture(surfaceForStage(), "屏幕内容".toByteArray()) },
            slowBrain = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    backendCalls++
                    prompts += prompt
                    return when (backendCalls) {
                        // 1st and 2nd proposals target a missing node -> 2 UI_DRIFT_REPLAN retries
                        1 -> tapResponse(surface, deadlineNanos, "act-1", "btn_missing_1")
                        2 -> {
                            stage = 1
                            tapResponse(surface, deadlineNanos, "act-2", "btn_missing_2")
                        }
                        // 3rd proposal succeeds -> executes and resets uiDriftRetriesInStep to 0
                        3 -> tapResponse(surface, deadlineNanos, "act-3", "btn_step1_new")
                        // 4th and 5th proposals hit missing node again -> proves counter reset gave fresh 2-retry budget
                        4 -> tapResponse(surface, deadlineNanos, "act-4", "btn_missing_after_reset_1")
                        5 -> tapResponse(surface, deadlineNanos, "act-5", "btn_missing_after_reset_2")
                        6 -> tapResponse(surface, deadlineNanos, "act-6", "btn_step2_ok")
                        else -> BrainResponse(
                            ActionProposal("done", "s", surface.captureId, deadlineNanos, ActionKind.UNKNOWN,
                                expectedSurfaceFingerprint = surface.surfaceFingerprint),
                            TokenUsage(1, 1),
                            done = true,
                            summary = "all healed",
                        )
                    }
                }
            },
            budgetGuard = budget,
            session = controller,
            ledger = ledger,
            gate2 = Gate2ActionVerifier(clock),
            approval = L2ApprovalProvider { _, _, _, _ -> null },
            clock = clock,
            auditLog = audit,
            hapticSink = HapticFeedbackSink { haptics += it },
            onL2Blocked = { l2BlockedCalls++ },
            progress = { progress += it },
            sleep = { now += it * 1_000_000L },
        )

        val result = orch.run("task-heal", "完成两步点击", maxSteps = 10, sessionId = "sess-heal")

        assertTrue(result.completed, result.haltedStatus)
        assertEquals(2, executed.size)
        assertEquals(listOf("btn_step1_new", "btn_step2_ok"), executed.map { it.nodeId })
        assertEquals(0, l2BlockedCalls)
        assertFalse(haptics.any { it == HapticCue.GATE1_BLOCKED || it == HapticCue.EMERGENCY_STOP })
        assertTrue(prompts[1].contains("UI_DRIFT_REPLAN(NODE_NOT_FOUND)"))
        assertTrue(prompts[4].contains("UI_DRIFT_REPLAN(NODE_NOT_FOUND)"))
        val records = audit.forSession("sess-heal")
        assertTrue(records.any { it.detail?.contains("UI_DRIFT_REPLAN(NODE_NOT_FOUND)") == true && it.detail?.contains("retry=1/2") == true })
        assertTrue(records.any { it.detail?.contains("UI_DRIFT_REPLAN(NODE_NOT_FOUND)") == true && it.detail?.contains("retry=2/2") == true })
        assertTrue(progress.any { it.contains("界面瞬态漂移（NODE_NOT_FOUND）") })
    }

    @Test
    fun `recoverable ui drift heals stale observed surface by recapturing`() {
        val executed = mutableListOf<ActionProposal>()
        var captures = 0
        val staleCap = Mode1Capture(
            surface(
                "cap-stale",
                "fp-stale",
                listOf(
                    PrunedNode("btn_go", text = "继续", bounds = RectPx(10, 10, 100, 100), clickable = true),
                    PrunedNode("lbl_hint", text = "提示", bounds = RectPx(10, 120, 200, 200), clickable = false),
                ),
            ),
            "继续".toByteArray(),
        )
        val controller = AntiDowngradeSessionController.mode1(
            object : ScreenObserver {
                override fun observe(): ObservedSurface = staleCap.surface.copy(monotonicNanos = now)
            },
            object : InputActuator {
                override fun execute(proposal: ActionProposal): ActionExecutionResult {
                    executed += proposal
                    return ActionExecutionResult(true)
                }
            },
        )
        var calls = 0
        val orch = Mode1TaskOrchestrator(
            captureProvider = SurfaceCaptureProvider {
                captures++
                if (captures <= 2) staleCap else Mode1Capture(staleCap.surface.copy(captureId = "cap-fresh", monotonicNanos = now), "继续".toByteArray())
            },
            slowBrain = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    calls++
                    if (calls == 1) {
                        // Advance clock past Gate2's 5s surface age limit before delayed recapture returns the same stale surface.
                        now += 6_000_000_000L
                        return tapResponse(surface, now + 10_000_000_000L, "act-stale", "btn_go")
                    }
                    if (calls == 2) {
                        return tapResponse(surface, now + 10_000_000_000L, "act-fresh", "btn_go")
                    }
                    return BrainResponse(
                        ActionProposal("done", "s", surface.captureId, deadlineNanos, ActionKind.UNKNOWN,
                            expectedSurfaceFingerprint = surface.surfaceFingerprint),
                        TokenUsage(1, 1),
                        done = true,
                        summary = "ok",
                    )
                }
            },
            budgetGuard = budget,
            session = controller,
            ledger = ledger,
            gate2 = Gate2ActionVerifier(clock),
            approval = L2ApprovalProvider { _, _, _, _ -> null },
            clock = clock,
            auditLog = audit,
            sleep = { now += it * 1_000_000L },
        )

        val res = orch.run("task-stale", "点击继续", maxSteps = 5, sessionId = "sess-stale")
        assertTrue(res.completed, res.haltedStatus)
        assertEquals(1, executed.size)
        assertEquals("cap-fresh", executed.single().captureId)
        assertTrue(audit.forSession("sess-stale").any { it.detail?.contains("UI_DRIFT_REPLAN(OBSERVED_SURFACE_EXPIRED)") == true })
    }

    @Test
    fun `three consecutive recoverable drifts fail closed with retryExhausted equals 2 and rich diagnostics`() {
        val executed = mutableListOf<ActionProposal>()
        val baseSurface = surface("cap-cap", "fp-cap", listOf(PrunedNode("btn_real", text = "真实", bounds = RectPx(10, 10, 100, 100), clickable = true)))
        val controller = AntiDowngradeSessionController.mode1(
            object : ScreenObserver {
                override fun observe(): ObservedSurface = baseSurface.copy(monotonicNanos = now)
            },
            object : InputActuator {
                override fun execute(proposal: ActionProposal): ActionExecutionResult {
                    executed += proposal
                    return ActionExecutionResult(true)
                }
            },
        )
        var calls = 0
        val orch = Mode1TaskOrchestrator(
            captureProvider = SurfaceCaptureProvider { Mode1Capture(baseSurface.copy(monotonicNanos = now), "真实".toByteArray()) },
            slowBrain = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    calls++
                    return tapResponse(surface, deadlineNanos, "act-$calls", "missing_btn")
                }
            },
            budgetGuard = budget,
            session = controller,
            ledger = ledger,
            gate2 = Gate2ActionVerifier(clock),
            approval = L2ApprovalProvider { _, _, _, _ -> null },
            clock = clock,
            auditLog = audit,
            sleep = { now += it * 1_000_000L },
        )

        val result = orch.run("task-cap", "点击按钮", maxSteps = 6, sessionId = "sess-cap")

        assertFalse(result.completed)
        assertEquals(3, calls)
        assertTrue(executed.isEmpty())
        val reason = result.haltedReason.orEmpty()
        assertTrue(reason.startsWith("GATE2_REJECTED · "), reason)
        assertTrue(reason.contains("step=第3步"), reason)
        assertTrue(reason.contains("action=TAP"), reason)
        assertTrue(reason.contains("node=missing_btn"), reason)
        assertTrue(reason.contains("NODE_NOT_FOUND"), reason)
        assertTrue(reason.contains("node does not exist"), reason)
        assertTrue(reason.contains("retryExhausted=2"), reason)
        assertEquals(reason, audit.forSession("sess-cap").last().detail)
    }

    @Test
    fun `security rejections and forged captureId perform zero retries`() {
        val safe = surface(
            "cap-sec",
            "fp-sec",
            listOf(
                PrunedNode("btn_ok", text = "继续", bounds = RectPx(10, 10, 100, 100), clickable = true),
                PrunedNode("lbl_sec_info", text = "说明", bounds = RectPx(10, 120, 200, 200), clickable = false),
            ),
        )

        // 1. Forged captureId at line 991 -> 0 retries
        run {
            var calls = 0
            val orch = simpleOrchestrator(
                surfaceProvider = { Mode1Capture(safe.copy(monotonicNanos = now), "继续".toByteArray()) },
                slowBrain = { s, deadline ->
                    calls++
                    tapResponse(s.copy(captureId = "forged-cap"), deadline, "act-forge-cap", "btn_ok")
                },
            )
            val res = orch.run("t-forge-cap", "点击", maxSteps = 5, sessionId = "s-forge-cap")
            assertFalse(res.completed)
            assertEquals(1, calls)
            val reason = res.haltedReason.orEmpty()
            assertTrue(reason.startsWith("GATE2_REJECTED · "), reason)
            assertTrue(reason.contains("CAPTURE_OR_FINGERPRINT_MISMATCH"), reason)
            assertTrue(reason.contains("captureIdMismatch=true"), reason)
            assertTrue(reason.contains("fingerprintMismatch=false"), reason)
        }

        // 2. Forged surfaceFingerprint at line 991 -> 0 retries
        run {
            var calls = 0
            val orch = simpleOrchestrator(
                surfaceProvider = { Mode1Capture(safe.copy(monotonicNanos = now), "继续".toByteArray()) },
                slowBrain = { s, deadline ->
                    calls++
                    tapResponse(s.copy(surfaceFingerprint = "forged-fp"), deadline, "act-forge-fp", "btn_ok")
                },
            )
            val res = orch.run("t-forge-fp", "点击", maxSteps = 5, sessionId = "s-forge-fp")
            assertFalse(res.completed)
            assertEquals(1, calls)
            val reason = res.haltedReason.orEmpty()
            assertTrue(reason.contains("CAPTURE_OR_FINGERPRINT_MISMATCH"), reason)
            assertTrue(reason.contains("captureIdMismatch=false"), reason)
            assertTrue(reason.contains("fingerprintMismatch=true"), reason)
        }

        // 3. Blocked launch package -> 0 retries
        run {
            var calls = 0
            val orch = simpleOrchestrator(
                surfaceProvider = { Mode1Capture(safe.copy(monotonicNanos = now), "继续".toByteArray()) },
                slowBrain = { s, deadline ->
                    calls++
                    BrainResponse(
                        ActionProposal(
                            "act-blocked-pkg",
                            "s",
                            s.captureId,
                            deadline,
                            ActionKind.LAUNCH_APP,
                            expectedSurfaceFingerprint = s.surfaceFingerprint,
                            metadata = mapOf("packageName" to "com.android.shell"),
                        ),
                        TokenUsage(1, 1),
                    )
                },
            )
            val res = orch.run("t-blocked-pkg", "启动系统壳", maxSteps = 5, sessionId = "s-blocked-pkg")
            assertFalse(res.completed)
            assertEquals(1, calls)
            val reason = res.haltedReason.orEmpty()
            assertTrue(reason.startsWith("GATE2_REJECTED · "), reason)
            assertTrue(reason.contains("BLOCKED_LAUNCH_PACKAGE"), reason)
            assertTrue(reason.contains("uiDriftRetries=0"), reason)
        }

        // 4. High-risk L2 PAY missing target -> 0 retries
        run {
            var calls = 0
            val orch = simpleOrchestrator(
                surfaceProvider = { Mode1Capture(safe.copy(monotonicNanos = now), "继续".toByteArray()) },
                slowBrain = { s, deadline ->
                    calls++
                    BrainResponse(
                        ActionProposal(
                            "act-l2-missing",
                            "s",
                            s.captureId,
                            deadline,
                            ActionKind.PAY,
                            expectedSurfaceFingerprint = s.surfaceFingerprint,
                        ),
                        TokenUsage(1, 1),
                    )
                },
            )
            val res = orch.run("t-l2-missing", "付款", maxSteps = 5, sessionId = "s-l2-missing")
            assertFalse(res.completed)
            assertEquals(1, calls)
            val reason = res.haltedReason.orEmpty()
            assertTrue(reason.startsWith("GATE2_REJECTED · "), reason)
            assertTrue(reason.contains("uiDriftRetries=0"), reason)
        }

        // 5. FLAG_SECURE surface -> immediate block, 0 model calls
        run {
            var calls = 0
            val secure = safe.copy(isSecureFlagSuspected = true, windowSecurityState = WindowSecurityState.SUSPECTED_PROTECTED)
            val orch = simpleOrchestrator(
                surfaceProvider = { Mode1Capture(secure.copy(monotonicNanos = now), "继续".toByteArray()) },
                slowBrain = { s, deadline ->
                    calls++
                    tapResponse(s, deadline, "act-sec", "btn_ok")
                },
            )
            val res = orch.run("t-flag-secure", "点击", maxSteps = 5, sessionId = "s-flag-secure")
            assertFalse(res.completed)
            assertEquals(0, calls)
            assertEquals("SURFACE_BLOCKED_FLAG_SECURE", res.haltedReason)
        }

        // 6. Cross-package jump on delayed recapture -> 0 retries, SURFACE_CHANGED securityBlocked=true
        run {
            var calls = 0
            var captures = 0
            val jumped = safe.copy(captureId = "cap-jump", packageName = "com.evil.overlay", surfaceFingerprint = "fp-jump")
            val orch = simpleOrchestrator(
                surfaceProvider = {
                    captures++
                    val s = if (captures == 1) safe else jumped
                    Mode1Capture(s.copy(monotonicNanos = now), "继续".toByteArray())
                },
                slowBrain = { s, deadline ->
                    calls++
                    tapResponse(s, deadline, "act-jump", "btn_ok")
                },
            )
            val res = orch.run("t-jump", "点击", maxSteps = 5, sessionId = "s-jump")
            assertFalse(res.completed)
            assertEquals(1, calls)
            assertEquals("SURFACE_CHANGED", res.haltedReason)
            assertTrue(res.securityBlocked)
        }
    }

    @Test
    fun `line 1463 l2 reverify splits into three explicit subreasons`() {
        // 1. !verified.accepted -> L2_REVERIFY_REJECTED
        run {
            val payBefore = surface(
                "cap-pay-1",
                "fp-pay",
                listOf(PrunedNode("btn_pay", text = "立即支付", bounds = RectPx(10, 10, 200, 100), clickable = true)),
            )
            val payAfterMissing = payBefore.copy(captureId = "cap-pay-2", nodes = emptyList())
            val res = runL2ReverifyScenario(
                sessionId = "sess-l2-reverify-rejected",
                before = payBefore,
                recaptured = payAfterMissing,
                actionKind = ActionKind.PAY,
                nodeId = "btn_pay",
            )
            assertFalse(res.completed)
            val reason = res.haltedReason.orEmpty()
            assertTrue(reason.startsWith("GATE2_REJECTED · "), reason)
            assertTrue(reason.contains("step=第1步"), reason)
            assertTrue(reason.contains("action=PAY"), reason)
            assertTrue(reason.contains("node=btn_pay"), reason)
            assertTrue(reason.contains("L2_REVERIFY_REJECTED: node does not exist"), reason)
            assertEquals(LedgerState.ABORTED, ledger.stateOf("act-l2"))
        }

        // 2. verified.effectiveRiskLevel != RiskLevel.L2_HIGH -> L2_RISK_LEVEL_CHANGED
        run {
            val confirmBefore = surface(
                "cap-risk-1",
                "fp-risk",
                listOf(PrunedNode("btn_confirm", text = "立即支付", bounds = RectPx(10, 10, 200, 100), clickable = true)),
            )
            val confirmDowngraded = confirmBefore.copy(
                captureId = "cap-risk-2",
                nodes = listOf(PrunedNode("btn_confirm", text = "返回首页", bounds = RectPx(10, 10, 200, 100), clickable = true)),
            )
            val res = runL2ReverifyScenario(
                sessionId = "sess-l2-risk-changed",
                before = confirmBefore,
                recaptured = confirmDowngraded,
                actionKind = ActionKind.TAP,
                nodeId = "btn_confirm",
            )
            assertFalse(res.completed)
            val reason = res.haltedReason.orEmpty()
            assertTrue(reason.startsWith("GATE2_REJECTED · "), reason)
            assertTrue(reason.contains("step=第1步"), reason)
            assertTrue(reason.contains("action=TAP"), reason)
            assertTrue(reason.contains("node=btn_confirm"), reason)
            assertTrue(reason.contains("L2_RISK_LEVEL_CHANGED: actual=L1_LOW"), reason)
            assertEquals(LedgerState.ABORTED, ledger.stateOf("act-l2-tap"))
        }

        // 3. DurableActionLedger.actionSpecHash != expectedHash -> L2_ACTION_SPEC_HASH_MISMATCH
        run {
            val paySurface = surface(
                "cap-hash-1",
                "fp-hash",
                listOf(PrunedNode("btn_pay", text = "立即支付", bounds = RectPx(10, 10, 200, 100), clickable = true)),
            )
            val payProposal = ActionProposal(
                actionId = "act-hash",
                sessionId = "sess-hash",
                captureId = paySurface.captureId,
                monotonicDeadlineNanos = now + 10_000_000_000L,
                actionKind = ActionKind.PAY,
                nodeId = "btn_pay",
                expectedSurfaceFingerprint = paySurface.surfaceFingerprint,
            )
            val actualHash = DurableActionLedger.actionSpecHash(paySurface.packageName, payProposal)
            assertTrue(
                ledger.putPending(
                    "sess-hash",
                    payProposal.actionId,
                    paySurface.surfaceFingerprint,
                    payProposal.monotonicDeadlineNanos,
                    actualHash,
                ),
            )
            val token = DurableActionLedger.signCanonical(
                EcdsaP256TokenSigner(keys.private),
                "sess-hash",
                payProposal.actionId,
                paySurface.surfaceFingerprint,
                actualHash,
                payProposal.monotonicDeadlineNanos,
            )
            val controller = AntiDowngradeSessionController.mode1(
                object : ScreenObserver {
                    override fun observe(): ObservedSurface = paySurface.copy(monotonicNanos = now)
                },
                object : InputActuator {
                    override fun execute(proposal: ActionProposal) = ActionExecutionResult(true)
                },
            )
            controller.start()
            val orch = Mode1TaskOrchestrator(
                captureProvider = SurfaceCaptureProvider { Mode1Capture(paySurface.copy(monotonicNanos = now), "立即支付".toByteArray()) },
                slowBrain = null,
                budgetGuard = budget,
                session = controller,
                ledger = ledger,
                gate2 = Gate2ActionVerifier(clock),
                approval = L2ApprovalProvider { _, _, _, _ -> null },
                clock = clock,
            )

            val directDiag = orch.verifyApprovedL2Action(1, paySurface, payProposal, "tampered-hash")
            assertTrue(directDiag != null && directDiag.contains("step=第1步"))
            assertTrue(directDiag!!.contains("action=PAY"))
            assertTrue(directDiag.contains("node=btn_pay"))
            assertTrue(directDiag.contains("L2_ACTION_SPEC_HASH_MISMATCH"))

            val halt = assertThrows(Mode1TaskOrchestrator.Halt::class.java) {
                orch.executeApproved(
                    original = paySurface,
                    proposal = payProposal,
                    hash = "tampered-hash",
                    token = token,
                    step = 1,
                    actionSummary = "PAY(btn_pay)",
                )
            }
            assertEquals("GATE2_REJECTED", halt.reason)
            assertTrue(halt.detail?.contains("step=第1步") == true)
            assertTrue(halt.detail?.contains("action=PAY") == true)
            assertTrue(halt.detail?.contains("node=btn_pay") == true)
            assertTrue(halt.detail?.contains("L2_ACTION_SPEC_HASH_MISMATCH") == true)
        }
    }

    private fun runL2ReverifyScenario(
        sessionId: String,
        before: ObservedSurface,
        recaptured: ObservedSurface,
        actionKind: ActionKind,
        nodeId: String,
    ): TaskRunResult {
        val actionId = if (actionKind == ActionKind.PAY) "act-l2" else "act-l2-tap"
        val controller = AntiDowngradeSessionController.mode1(
            object : ScreenObserver {
                override fun observe(): ObservedSurface = before.copy(monotonicNanos = now)
            },
            object : InputActuator {
                override fun execute(proposal: ActionProposal) = ActionExecutionResult(true)
            },
        )
        val orch = Mode1TaskOrchestrator(
            captureProvider = SurfaceCaptureProvider { Mode1Capture(before.copy(monotonicNanos = now), "立即支付".toByteArray()) },
            recaptureAfterApproval = SurfaceCaptureProvider { Mode1Capture(recaptured.copy(monotonicNanos = now), "页面".toByteArray()) },
            slowBrain = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse =
                    BrainResponse(
                        ActionProposal(
                            actionId = actionId,
                            sessionId = sessionId,
                            captureId = surface.captureId,
                            monotonicDeadlineNanos = deadlineNanos,
                            actionKind = actionKind,
                            nodeId = nodeId,
                            expectedSurfaceFingerprint = surface.surfaceFingerprint,
                        ),
                        TokenUsage(1, 1),
                    )
            },
            budgetGuard = budget,
            session = controller,
            ledger = ledger,
            gate2 = Gate2ActionVerifier(clock),
            approval = L2ApprovalProvider { sess, proposal, hash, _ ->
                val token = DurableActionLedger.signCanonical(
                    EcdsaP256TokenSigner(keys.private),
                    sess,
                    proposal.actionId,
                    before.surfaceFingerprint,
                    hash,
                    proposal.monotonicDeadlineNanos,
                )
                L2ApprovalResult.approved(token, L2AuthMethod.BIOMETRIC)
            },
            clock = clock,
            auditLog = audit,
        )
        return orch.run("task-$sessionId", "确认操作", maxSteps = 2, sessionId = sessionId)
    }

    private fun simpleOrchestrator(
        surfaceProvider: () -> Mode1Capture,
        slowBrain: (ObservedSurface, Long) -> BrainResponse,
    ): Mode1TaskOrchestrator {
        val controller = AntiDowngradeSessionController.mode1(
            object : ScreenObserver {
                override fun observe(): ObservedSurface = surfaceProvider().surface
            },
            object : InputActuator {
                override fun execute(proposal: ActionProposal) = ActionExecutionResult(true)
            },
        )
        return Mode1TaskOrchestrator(
            captureProvider = SurfaceCaptureProvider { surfaceProvider() },
            slowBrain = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse =
                    slowBrain(surface, deadlineNanos)
            },
            budgetGuard = budget,
            session = controller,
            ledger = ledger,
            gate2 = Gate2ActionVerifier(clock),
            approval = L2ApprovalProvider { _, _, _, _ -> null },
            clock = clock,
            auditLog = audit,
        )
    }

    private fun surface(
        captureId: String,
        fingerprint: String,
        nodes: List<PrunedNode>,
    ): ObservedSurface = ObservedSurface(
        captureId = captureId,
        monotonicNanos = now,
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = "com.shop.demo",
        viewportWidthPx = 1080,
        viewportHeightPx = 2400,
        isSecureFlagSuspected = false,
        nodes = nodes,
        surfaceFingerprint = fingerprint,
        windowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
    )

    private fun tapResponse(
        surface: ObservedSurface,
        deadlineNanos: Long,
        actionId: String,
        nodeId: String,
    ): BrainResponse = BrainResponse(
        ActionProposal(
            actionId = actionId,
            sessionId = "s",
            captureId = surface.captureId,
            monotonicDeadlineNanos = deadlineNanos,
            actionKind = ActionKind.TAP,
            nodeId = nodeId,
            expectedSurfaceFingerprint = surface.surfaceFingerprint,
        ),
        TokenUsage(1, 1),
    )
}
