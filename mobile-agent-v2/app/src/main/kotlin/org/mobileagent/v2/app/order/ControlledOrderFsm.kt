package org.mobileagent.v2.app.order

class ControlledOrderFsm(
    private val registry: OrderAppRegistry,
    private val audit: OrderAuditLedger = OrderAuditLedger(),
    private val semanticBAllowlist: Set<String> = emptySet(),
    private val transitionAllowed: () -> Boolean = { true },
) {
    fun selectApp(session: OrderSession, requested: String?, visiblePackages: Set<String>): TransitionResult {
        if (!transitionAllowed()) return TransitionResult(session, advanced = false)
        val resolution = registry.resolve(session.id, requested, visiblePackages)
        val next = when {
            resolution.haltHint != null -> session.copy(state = OrderState.ABORTED, hint = resolution.haltHint)
            resolution.packageName == null -> session.copy(
                state = OrderState.S0_SELECT_APP,
                hint = if (resolution.shouldAsk) "Choose an available app for this session." else session.hint,
            )
            else -> session.copy(state = OrderState.S1_OPEN_APP_AND_STORE, selectedPackage = resolution.packageName, hint = null)
        }
        record(session, next, "APP_RESOLUTION")
        return TransitionResult(next, next.state != session.state)
    }

    fun appOpened(session: OrderSession, foregroundMatches: Boolean, splashCleared: Boolean, mainUiVisible: Boolean, loginWall: Boolean = false, captcha: Boolean = false, riskSlider: Boolean = false): TransitionResult = update(session) {
        when {
            loginWall || captcha || riskSlider -> it.copy(state = OrderState.HANDOFF_TO_USER, hint = "Complete the verification in the app, then resume.")
            foregroundMatches && splashCleared && mainUiVisible -> it.copy(state = OrderState.S2_SEARCH_AND_BROWSE)
            else -> it.copy(state = OrderState.PAUSED, hint = "Target app is not ready in the foreground.")
        }
    }

    fun searchResult(session: OrderSession, itemAndSpecVisible: Boolean, empty: Boolean, surfaceFingerprint: String): TransitionResult = update(session) {
        val emptyCount = if (empty) it.consecutiveEmptySearches + 1 else 0
        val unchanged = it.lastSurfaceFingerprint == surfaceFingerprint
        when {
            itemAndSpecVisible -> it.copy(state = OrderState.S3_CART_AND_VERIFY, consecutiveEmptySearches = emptyCount, lastSurfaceFingerprint = surfaceFingerprint)
            emptyCount >= 2 || unchanged -> it.copy(state = OrderState.PAUSED, consecutiveEmptySearches = emptyCount, lastSurfaceFingerprint = surfaceFingerprint, hint = "Search results did not change. Clarify the item or search terms.")
            else -> it.copy(consecutiveEmptySearches = emptyCount, lastSurfaceFingerprint = surfaceFingerprint)
        }
    }

    fun cartVerified(session: OrderSession, itemsMatch: Boolean, quantitiesMatch: Boolean, stockAvailable: Boolean, specsComplete: Boolean, selectableSpecs: List<String> = emptyList()): TransitionResult = update(session) {
        if (!stockAvailable || !specsComplete || !itemsMatch || !quantitiesMatch) it.copy(state = OrderState.PAUSED, hint = "Review selectable options: ${selectableSpecs.joinToString().take(160)}")
        else it.copy(state = OrderState.S4_ENTER_CHECKOUT)
    }

    fun checkoutEntered(session: OrderSession, addressPresent: Boolean, inDeliveryRange: Boolean, orderButtonVisible: Boolean): TransitionResult = update(session) {
        if (!addressPresent || !inDeliveryRange) it.copy(state = OrderState.ABORTED, hint = "Select a valid delivery address manually.")
        else if (orderButtonVisible) it.copy(state = OrderState.S5_SELECT_BEST_COUPON)
        else it.copy(state = OrderState.PAUSED, hint = "Checkout summary is incomplete.")
    }

    fun couponStageComplete(session: OrderSession): TransitionResult = update(session) { it.copy(state = OrderState.S6_VERIFY_ORDER_SUMMARY) }
    fun verifySummary(
        session: OrderSession,
        snapshot: OrderSummarySnapshot?,
        currentPaymentSurface: PaymentSurface? = null,
    ): TransitionResult = update(session) {
        if (!CheckoutOrderVerifier.mayAdvance(snapshot)) it.copy(state = OrderState.PAUSED, hint = "Order summary is incomplete or amount is unreadable.")
        else {
            val verifiedSnapshot = checkNotNull(snapshot)
            val semanticB = currentPaymentSurface?.let { surface ->
                surface.structureFingerprint == verifiedSnapshot.surfaceFingerprint &&
                    surface.payableAmountCents == verifiedSnapshot.payableAmountCents &&
                    OrderPaymentGate.semanticDecision(it.selectedPackage.orEmpty(), surface, semanticBAllowlist) ==
                    PaymentDecision.SEMANTIC_B_APPROVAL
            } == true
            it.copy(state = if (semanticB) OrderState.S7_CLICK_PAY_SEMANTIC_B else OrderState.S8_APPROVAL_STOP)
        }
    }

    fun approvalDecision(session: OrderSession, approved: Boolean, timedOut: Boolean): TransitionResult = update(session) {
        when {
            !approved || timedOut -> it.copy(state = OrderState.PAUSED, hint = "Approval ended without payment.")
            else -> it.copy(approvalGranted = true, state = OrderState.S8_APPROVAL_STOP, hint = "Approval recorded. Recheck the checkout surface before the single payment action.")
        }
    }

    fun authorizeFinalClick(
        session: OrderSession,
        approvedFingerprint: String,
        approvedPayableCents: Long,
        current: PaymentSurface,
    ): TransitionResult = update(session) {
        val decision = if (!it.approvalGranted || it.state != OrderState.S8_APPROVAL_STOP) {
            PaymentDecision.REFUSE
        } else {
            OrderPaymentGate.postApproval(approvedFingerprint, approvedPayableCents, current, it.paymentClicks)
        }
        when (decision) {
            PaymentDecision.CLICK_ONCE -> it.copy(state = OrderState.S9_VERIFY_PAYMENT_RESULT, paymentClicks = 1, hint = null)
            PaymentDecision.ABORT_PRICE_OR_DRIFT -> it.copy(state = OrderState.ABORTED, hint = "Checkout changed after approval. Payment stopped.")
            PaymentDecision.HANDOFF_TO_USER -> it.copy(state = OrderState.HANDOFF_TO_USER, hint = "Complete the secure payment step in the app.")
            else -> it.copy(state = OrderState.PAUSED, hint = "Payment action is not authorized.")
        }
    }

    fun paymentResult(session: OrderSession, outcome: PaymentOutcome): TransitionResult = update(session) {
        when (outcome) {
            PaymentOutcome.SUCCESS -> it.copy(state = OrderState.COMPLETED)
            PaymentOutcome.FAILED -> it.copy(state = OrderState.PAUSED, hint = "Payment failed. Review the app before continuing.")
            PaymentOutcome.UNKNOWN -> it.copy(state = OrderState.HANDOFF_TO_USER, hint = "Payment status is unknown. Check the bill manually. Do not retry automatically.")
        }
    }

    private inline fun update(session: OrderSession, crossinline change: (OrderSession) -> OrderSession): TransitionResult {
        if (!transitionAllowed()) return TransitionResult(session, advanced = false)
        val next = change(session)
        record(session, next, "TRANSITION")
        return TransitionResult(next, next != session)
    }

    private fun record(from: OrderSession, to: OrderSession, type: String) {
        audit.append(from.id, type, mapOf("from" to from.state.name, "to" to to.state.name, "hint" to (to.hint ?: "")))
    }
}
