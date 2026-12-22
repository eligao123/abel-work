package org.mobileagent.v2.app.order

enum class OrderAction {
    LAUNCH_APP, SKIP_SPLASH, SEARCH, BROWSE, SWITCH_SPEC, ADD_CART, REMOVE_CART,
    ENTER_CHECKOUT, EXPAND_COUPONS, SELECT_COUPON, DESELECT_COUPON, CLOSE_MARKETING,
    SUBMIT_ORDER, CONFIRM_PAYMENT, ENABLE_PASSWORDLESS, ENABLE_EXPRESS_PAY, ENABLE_BNPL,
    OPEN_MEMBERSHIP, OPEN_SAVINGS_CARD, CLAIM_PHONE_AUTH_COUPON, ENABLE_AUTO_DEBIT,
}

enum class AccessMode { LIMITED, AUTO, FULL_ACCESS }

class OrderAuthorizationPolicy {
    fun permits(action: OrderAction, mode: AccessMode = AccessMode.LIMITED): Boolean = when (action) {
        OrderAction.SUBMIT_ORDER, OrderAction.CONFIRM_PAYMENT, OrderAction.ENABLE_PASSWORDLESS,
        OrderAction.ENABLE_EXPRESS_PAY, OrderAction.ENABLE_BNPL, OrderAction.OPEN_MEMBERSHIP,
        OrderAction.OPEN_SAVINGS_CARD, OrderAction.CLAIM_PHONE_AUTH_COUPON,
        OrderAction.ENABLE_AUTO_DEBIT -> false
        else -> action in REVERSIBLE
    }

    fun permitsAfterHumanApproval(action: OrderAction, hasSignedApproval: Boolean): Boolean =
        if (action == OrderAction.SUBMIT_ORDER || action == OrderAction.CONFIRM_PAYMENT) {
            hasSignedApproval
        } else {
            permits(action)
        }

    companion object {
        private val REVERSIBLE = setOf(
            OrderAction.LAUNCH_APP, OrderAction.SKIP_SPLASH, OrderAction.SEARCH, OrderAction.BROWSE,
            OrderAction.SWITCH_SPEC, OrderAction.ADD_CART, OrderAction.REMOVE_CART,
            OrderAction.ENTER_CHECKOUT, OrderAction.EXPAND_COUPONS, OrderAction.SELECT_COUPON,
            OrderAction.DESELECT_COUPON, OrderAction.CLOSE_MARKETING,
        )
    }
}
