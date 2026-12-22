package org.mobileagent.v2.app.order

/** Replays declarative inputs only. It has no Android, actuator, or dispatch dependency. */
class OrderOfflineReplay {
    fun replay(inputs: List<OrderState>): List<OrderState> {
        var current = OrderState.S0_SELECT_APP
        return inputs.map { next ->
            require(isAllowed(current, next)) { "invalid replay transition $current -> $next" }
            current = next
            current
        }
    }

    private fun isAllowed(from: OrderState, to: OrderState): Boolean = when (to) {
        OrderState.HANDOFF_TO_USER, OrderState.PAUSED, OrderState.ABORTED -> from !in TERMINAL
        OrderState.COMPLETED -> from == OrderState.S9_VERIFY_PAYMENT_RESULT
        else -> to.ordinal == from.ordinal + 1 && from !in TERMINAL
    }
    companion object { private val TERMINAL = setOf(OrderState.COMPLETED, OrderState.ABORTED) }
}
