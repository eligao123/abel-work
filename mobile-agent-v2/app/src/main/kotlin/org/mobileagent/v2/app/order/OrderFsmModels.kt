package org.mobileagent.v2.app.order

enum class OrderState {
    S0_SELECT_APP, S1_OPEN_APP_AND_STORE, S2_SEARCH_AND_BROWSE, S3_CART_AND_VERIFY,
    S4_ENTER_CHECKOUT, S5_SELECT_BEST_COUPON, S6_VERIFY_ORDER_SUMMARY,
    S7_CLICK_PAY_SEMANTIC_B, S8_APPROVAL_STOP, S9_VERIFY_PAYMENT_RESULT,
    HANDOFF_TO_USER, PAUSED, ABORTED, COMPLETED,
}

data class OrderSession(
    val id: String,
    val state: OrderState = OrderState.S0_SELECT_APP,
    val selectedPackage: String? = null,
    val consecutiveEmptySearches: Int = 0,
    val lastSurfaceFingerprint: String? = null,
    val paymentClicks: Int = 0,
    val approvalGranted: Boolean = false,
    val bestPayableAmountCents: Long? = null,
    val triggerSource: String? = null,
    val hint: String? = null,
)

data class OrderSummarySnapshot(
    val items: List<String>,
    val quantities: List<Int>,
    val addressSummary: String?,
    val selectedCoupon: String?,
    val payableAmountCents: Long?,
    val surfaceFingerprint: String,
) {
    fun isComplete(): Boolean = items.isNotEmpty() && items.size == quantities.size &&
        quantities.all { it > 0 } && !addressSummary.isNullOrBlank() &&
        payableAmountCents != null && payableAmountCents >= 0 && surfaceFingerprint.isNotBlank()
}

enum class PaymentOutcome { SUCCESS, FAILED, UNKNOWN }

data class TransitionResult(val session: OrderSession, val advanced: Boolean)

data class CheckoutSummary(
    val amount: String?,
    val merchantOrItem: String?,
    val address: String? = null,
    val confirmationText: String? = null,
) {
    val announcement: String get() = listOfNotNull(merchantOrItem, amount, confirmationText).joinToString("，")
}

