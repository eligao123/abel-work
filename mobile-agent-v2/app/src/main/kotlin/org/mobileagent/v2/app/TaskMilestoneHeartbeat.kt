package org.mobileagent.v2.app

import org.mobileagent.v2.app.MarsLocalizedCopy.Line
import java.util.Locale

/** One throttle for the entire task, including runs resumed from a pause or replan. */
internal class TaskMilestoneHeartbeat(
    private val consumerGoal: Boolean,
    private val locale: Locale,
    private val tone: ControlTone = ControlTone.WARM,
    private val nowMillis: () -> Long,
) {
    constructor(consumerGoal: Boolean, clock: () -> Long) : this(consumerGoal, Locale.CHINA, ControlTone.WARM, clock)

    private enum class Stage { APP, WORKING, SEARCH, PREPARATION }
    private data class Milestone(val stage: Stage, val line: Line?)

    private var current: Milestone? = null
    private var planned: Milestone? = null
    private var announced = false
    private var lastAnnouncement: Long? = null
    private var quietSince = nowMillis()
    private var quietSteps = 0
    private var fallbackUsed = false

    @Synchronized
    fun onTaskEvent(event: Mode1TaskEvent, canSpeak: () -> Boolean): String? = when (event) {
        is Mode1TaskEvent.TargetAppEntered -> advance(Milestone(Stage.APP, Line.APP_OPENED), canSpeak)
        is Mode1TaskEvent.PlanCreated -> observePlan(event.plan, event.plan.clarificationQuestion == null, canSpeak)
        is Mode1TaskEvent.PlanUpdated -> observePlan(event.plan, true, canSpeak)
        else -> null
    }

    @Synchronized
    fun onStepExecuted(canSpeak: () -> Boolean): String? {
        val next = planned ?: Milestone(Stage.WORKING, null).takeIf { current?.stage == Stage.APP }
        val milestone = next?.let { advance(it, canSpeak) }
        quietSteps++
        return milestone ?: fallback(canSpeak)
    }

    @Synchronized
    fun onTick(canSpeak: () -> Boolean): String? = fallback(canSpeak)

    @Synchronized
    fun restartProgressWindow() {
        quietSince = nowMillis()
        quietSteps = 0
        planned = null
    }

    private fun observePlan(plan: Mode1TaskPlan, ready: Boolean, canSpeak: () -> Boolean): String? {
        planned = if (consumerGoal) classify(plan.activeStep()?.title.orEmpty()) else null
        return planned?.takeIf { ready && current != null }?.let { advance(it, canSpeak) }
    }

    private fun advance(next: Milestone, canSpeak: () -> Boolean): String? {
        val stage = current?.stage
        if (stage == null || next.stage > stage) {
            current = next
            quietSince = nowMillis()
            quietSteps = 0
            announced = false
        }
        return current?.takeIf { it.stage == next.stage }?.line?.let { announce(it, canSpeak) }
    }

    private fun fallback(canSpeak: () -> Boolean): String? {
        if (fallbackUsed || (quietSteps < QUIET_STEPS && nowMillis() - quietSince < QUIET_MILLIS)) return null
        return announce(Line.WORKING, canSpeak)?.also { fallbackUsed = true }
    }

    private fun announce(line: Line, canSpeak: () -> Boolean): String? {
        val now = nowMillis()
        if (announced || lastAnnouncement?.let { now - it < COOLDOWN_MILLIS } == true || !canSpeak()) return null
        announced = true
        lastAnnouncement = now
        return MarsLocalizedCopy.milestone(line, locale, tone)
    }

    private fun classify(title: String): Milestone? = when {
        COUPONS.containsMatchIn(title) -> Milestone(Stage.PREPARATION, Line.DEALS)
        CART.containsMatchIn(title) -> Milestone(Stage.PREPARATION, Line.CART)
        REVIEW.containsMatchIn(title) -> Milestone(Stage.PREPARATION, Line.REVIEW)
        SEARCH.containsMatchIn(title) -> Milestone(Stage.SEARCH, Line.SEARCHING)
        else -> null
    }

    private companion object {
        const val COOLDOWN_MILLIS = 8_000L
        const val QUIET_STEPS = 4
        const val QUIET_MILLIS = 20_000L
        val COUPONS = Regex("领券|优惠|满减|补贴|coupon|クーポン|쿠폰|cup[oó]n|gutschein|cupom|купон|قسيمة", RegexOption.IGNORE_CASE)
        val CART = Regex("加购|加[入到进]购物车|add to cart|カートに追加|장바구니|(?:añadir|agregar) al carrito|au panier|warenkorb|ao carrinho|в корзину|إلى السلة", RegexOption.IGNORE_CASE)
        val REVIEW = Regex("核对订单|确认订单|结算准备|checkout review|注文内容|주문 확인|revisar el pedido|vérifier la commande|bestellung prüfen|revisar o pedido|проверить заказ|مراجعة الطلب", RegexOption.IGNORE_CASE)
        val SEARCH = Regex("搜|选品|挑选|选购|比价|对比|查找|search|compare|検索|比較|검색|비교|buscar|comparar|rechercher|comparer|suchen|vergleichen|pesquisar|поиск|сравнить|بحث|مقارنة", RegexOption.IGNORE_CASE)
    }
}
