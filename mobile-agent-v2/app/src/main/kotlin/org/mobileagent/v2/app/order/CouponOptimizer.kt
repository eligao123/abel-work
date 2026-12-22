package org.mobileagent.v2.app.order

data class CouponCandidate(
    val id: String,
    val thresholdCents: Long,
    val faceDiscountCents: Long,
    val available: Boolean = true,
    val autoSelectedBest: Boolean = false,
)

data class CouponPlan(val candidates: List<CouponCandidate>, val trialLimit: Int = 3)

object CouponOptimizer {
    fun prefilter(coupons: List<CouponCandidate>, orderSubtotalCents: Long): CouponPlan {
        val eligible = coupons.filter { it.available && it.thresholdCents <= orderSubtotalCents }
        if (eligible.any { it.autoSelectedBest }) return CouponPlan(eligible.filter { it.autoSelectedBest }.take(1))
        return CouponPlan(eligible.sortedByDescending { it.faceDiscountCents }.take(3))
    }

    fun bestByActualPayable(
        candidates: List<CouponCandidate>,
        trial: (CouponCandidate) -> Long?,
        budget: Int = 3,
        popupLoop: () -> Boolean = { false },
    ): Pair<CouponCandidate?, Long?> {
        require(budget in 0..3)
        var best: CouponCandidate? = null
        var bestAmount: Long? = null
        for (candidate in candidates.take(budget)) {
            if (popupLoop()) break
            val payable = trial(candidate) ?: continue
            if (bestAmount == null || payable < bestAmount) {
                best = candidate
                bestAmount = payable
            }
        }
        return best to bestAmount
    }
}
