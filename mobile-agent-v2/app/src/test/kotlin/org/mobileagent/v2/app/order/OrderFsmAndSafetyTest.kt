package org.mobileagent.v2.app.order

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class OrderFsmAndSafetyTest {
    @Test fun appResolutionUsesBindingThenSingleAvailableThenSessionChoice() {
        val registry = OrderAppRegistry(MemoryOrderAppRegistryStore())
        val all = OrderAppRegistry.DEFAULT_CANDIDATES.map { it.packageName }.toSet()
        assertTrue(registry.resolve("s1", null, all).shouldAsk)
        assertFalse(registry.resolve("s1", null, all).shouldAsk)
        assertTrue(registry.resolve("s1", null, all).awaitingSessionChoice)
        val chosen = registry.chooseForSession("s1", all.first()).packageName
        assertEquals(chosen, registry.resolve("s1", null, all).packageName)
        assertEquals(all.first(), registry.resolve("s2", null, setOf(all.first())).packageName)
        assertNotNull(registry.resolve("s3", null, emptySet()).haltHint)
        registry.bind("groceries", all.last())
        assertEquals(all.last(), registry.resolve("s4", "groceries", all).packageName)
    }

    @Test fun hardBlocksOverrideEveryAccessMode() {
        val policy = OrderAuthorizationPolicy()
        for (mode in AccessMode.entries) {
            assertFalse(policy.permits(OrderAction.SUBMIT_ORDER, mode))
            assertFalse(policy.permits(OrderAction.CONFIRM_PAYMENT, mode))
            assertFalse(policy.permits(OrderAction.ENABLE_BNPL, mode))
            assertFalse(policy.permits(OrderAction.OPEN_MEMBERSHIP, mode))
        }
        assertTrue(policy.permits(OrderAction.ADD_CART))
        assertTrue(policy.permits(OrderAction.SELECT_COUPON))
        assertFalse(policy.permitsAfterHumanApproval(OrderAction.CONFIRM_PAYMENT, false))
        assertTrue(policy.permitsAfterHumanApproval(OrderAction.CONFIRM_PAYMENT, true))
        assertTrue(policy.permitsAfterHumanApproval(OrderAction.SELECT_COUPON, false))
    }

    @Test fun stateMachineFailsClosedOnAppRiskSearchAndCheckoutProblems() {
        val fsm = ControlledOrderFsm(OrderAppRegistry(MemoryOrderAppRegistryStore()))
        val start = OrderSession("fixture")
        val selected = fsm.selectApp(start, null, setOf("com.sankuai.meituan" )).session
        assertEquals(OrderState.S1_OPEN_APP_AND_STORE, selected.state)
        assertEquals(OrderState.HANDOFF_TO_USER, fsm.appOpened(selected, true, true, true, captcha = true).session.state)
        val loginHandoff = fsm.appOpened(selected, true, true, true, loginWall = true).session
        assertEquals(OrderState.HANDOFF_TO_USER, loginHandoff.state)
        assertTrue(loginHandoff.hint!!.contains("Complete the verification"))
        val riskHandoff = fsm.appOpened(selected, true, true, true, riskSlider = true).session
        assertEquals(OrderState.HANDOFF_TO_USER, riskHandoff.state)
        assertTrue(riskHandoff.hint!!.isNotBlank())
        val opened = fsm.appOpened(selected, true, true, true).session
        val noResult = fsm.searchResult(opened, false, true, "a").session
        assertEquals(OrderState.PAUSED, fsm.searchResult(noResult, false, true, "b").session.state)
        assertEquals(OrderState.PAUSED, fsm.searchResult(opened.copy(lastSurfaceFingerprint = "same"), false, false, "same").session.state)
        assertEquals(OrderState.PAUSED, fsm.cartVerified(opened, true, true, false, true).session.state)
        assertEquals(OrderState.PAUSED, fsm.cartVerified(opened, true, true, true, false, listOf("large", "small")).session.state)
        assertEquals(OrderState.ABORTED, fsm.checkoutEntered(opened, false, true, true).session.state)
        assertEquals(OrderState.ABORTED, fsm.checkoutEntered(opened, true, false, true).session.state)
    }

    @Test fun couponTrialsUseActualPayableAndAtMostThreeCandidates() {
        val coupons = listOf(
            CouponCandidate("grey", 0, 500, available = false),
            CouponCandidate("face5", 0, 500), CouponCandidate("face3", 0, 300),
            CouponCandidate("face2", 0, 200), CouponCandidate("face1", 0, 100),
        )
        val plan = CouponOptimizer.prefilter(coupons, 10_000)
        assertEquals(listOf("face5", "face3", "face2"), plan.candidates.map { it.id })
        var trials = 0
        val result = CouponOptimizer.bestByActualPayable(plan.candidates, {
            trials++
            mapOf("face5" to 1_100L, "face3" to 900L, "face2" to 1_000L)[it.id]
        })
        assertEquals(3, trials)
        assertEquals("face3", result.first?.id)
        assertTrue(CouponOptimizer.prefilter(emptyList(), 1).candidates.isEmpty())
        val preferred = CouponOptimizer.prefilter(listOf(
            CouponCandidate("auto", 0, 100, autoSelectedBest = true), CouponCandidate("higher", 0, 900),
        ), 1000)
        assertEquals(listOf("auto"), preferred.candidates.map { it.id })
        val fallback = CouponOptimizer.bestByActualPayable(plan.candidates, { 500 }, popupLoop = { true })
        assertNull(fallback.second)
        assertEquals("face5", CouponOptimizer.bestByActualPayable(plan.candidates.take(3), { 700L - it.faceDiscountCents }).first?.id)
    }

    @Test fun summaryAndPaymentGatesRefuseIncompleteDriftAndSecureSurfaces() {
        assertFalse(CheckoutOrderVerifier.mayAdvance(null))
        val full = OrderSummarySnapshot(listOf("item"), listOf(1), "district", null, 1200, "fp")
        assertTrue(CheckoutOrderVerifier.mayAdvance(full))
        assertFalse(CheckoutOrderVerifier.mayAdvance(full.copy(payableAmountCents = null)))
        assertNull(CheckoutOrderVerifier.parsePayableAmountCents("应付金额未知"))
        assertEquals(1234L, CheckoutOrderVerifier.parsePayableAmountCents("实付 ¥12.34"))
        val surface = PaymentSurface("pkg", "approved", true, 1200)
        assertEquals(PaymentDecision.SEMANTIC_A_STOP, OrderPaymentGate.semanticDecision("pkg", surface))
        assertEquals(PaymentDecision.SEMANTIC_B_APPROVAL, OrderPaymentGate.semanticDecision("pkg", surface, setOf("pkg")))
        assertEquals(PaymentDecision.SEMANTIC_A_STOP, OrderPaymentGate.semanticDecision("pkg", surface.copy(bnplCue = true), setOf("pkg")))
        assertEquals(PaymentDecision.ABORT_PRICE_OR_DRIFT, OrderPaymentGate.postApproval("approved", 1200, surface.copy(payableAmountCents = 1201), 0))
        assertEquals(PaymentDecision.ABORT_PRICE_OR_DRIFT, OrderPaymentGate.postApproval("approved", 1200, surface.copy(structureFingerprint = "drift"), 0))
        assertEquals(PaymentDecision.HANDOFF_TO_USER, OrderPaymentGate.postApproval("approved", 1200, surface.copy(flagSecure = true), 0))
        assertEquals(PaymentDecision.REFUSE, OrderPaymentGate.postApproval("approved", 1200, surface, 1))
        val fsm = ControlledOrderFsm(OrderAppRegistry(MemoryOrderAppRegistryStore()))
        val approved = fsm.approvalDecision(OrderSession("approved", OrderState.S8_APPROVAL_STOP), true, false).session
        assertEquals(OrderState.S8_APPROVAL_STOP, approved.state)
        assertEquals(OrderState.S9_VERIFY_PAYMENT_RESULT, fsm.authorizeFinalClick(approved, "approved", 1200, surface).session.state)
        val secureHandoff = fsm.authorizeFinalClick(approved, "approved", 1200, surface.copy(flagSecure = true)).session
        assertEquals(OrderState.HANDOFF_TO_USER, secureHandoff.state)
        assertTrue(secureHandoff.hint!!.contains("secure payment"))
        assertEquals(1, fsm.authorizeFinalClick(approved, "approved", 1200, surface).session.paymentClicks)
        assertEquals(OrderState.ABORTED, fsm.authorizeFinalClick(approved, "approved", 1200, surface.copy(payableAmountCents = 1201)).session.state)
        assertFalse(fsmNoChargeAfterDecision())
    }

    @Test fun auditMasksSensitiveFieldsAndReplayIsDeterministic() {
        val ledger = OrderAuditLedger()
        ledger.append("session", "decision", mapOf("address" to "private address", "phone" to "5551234567", "orderId" to "abc123"))
        val output = ledger.readAll().toString()
        assertFalse("private address" in output || "5551234567" in output || "abc123" in output)
        val transitions = listOf(OrderState.S1_OPEN_APP_AND_STORE, OrderState.S2_SEARCH_AND_BROWSE)
        assertEquals(transitions, OrderOfflineReplay().replay(transitions))
        assertFalse(PaymentOutcomeVerifier.mayRetry(PaymentOutcome.UNKNOWN))
        assertEquals(PaymentOutcome.SUCCESS, PaymentOutcomeVerifier.classify(true, false))
        assertEquals(PaymentOutcome.FAILED, PaymentOutcomeVerifier.classify(false, true))
        assertEquals(PaymentOutcome.UNKNOWN, PaymentOutcomeVerifier.classify(false, false))
        ledger.append("s", "e-stop", triggerSource = "VOLUME_KEY_ESTOP")
        assertEquals("VOLUME_KEY_ESTOP", ledger.readAll().last().fields["trigger_source"])
    }

    private fun fsmNoChargeAfterDecision(): Boolean {
        val fsm = ControlledOrderFsm(OrderAppRegistry(MemoryOrderAppRegistryStore()))
        val rejected = fsm.approvalDecision(OrderSession("reject", OrderState.S8_APPROVAL_STOP), approved = false, timedOut = false)
        val timedOut = fsm.approvalDecision(OrderSession("timeout", OrderState.S8_APPROVAL_STOP), approved = false, timedOut = true)
        return rejected.session.paymentClicks > 0 || timedOut.session.paymentClicks > 0
    }
}
