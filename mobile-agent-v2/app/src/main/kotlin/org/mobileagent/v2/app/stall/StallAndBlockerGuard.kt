package org.mobileagent.v2.app.stall

import org.mobileagent.v2.app.MarsDiagLog
import java.text.Normalizer
import java.util.Collections

/** One guard per task, with one observation after each completed action attempt. */
class StallAndBlockerGuard {
    data class Step(
        val surfaceFingerprint: String,
        val pageTexts: List<String>,
        val actionSummary: String,
        val pageTextBytes: Int = pageTexts.sumOf { it.encodeToByteArray().size },
        val businessFingerprint: String? = null,
        val businessClick: Boolean = false,
        val orderingContext: Boolean? = null,
        val dismissibleOverlay: Boolean = false,
    )

    enum class Reason { MINIMUM_ORDER, SOLD_OUT, REQUIRED_SELECTION, UNCHANGED_SURFACE, OSCILLATION, DISMISSIBLE_OVERLAY }

    data class AskUser(
        val reason: Reason,
        val question: String,
        val shortfallYuan: String?,
        val options: List<String>,
    ) {
        val kind: String get() = "ASK_USER"
    }

    private val steps = ArrayDeque<Step>(WINDOW_SIZE)
    private var stepsSinceCheckout = 0

    /** Pass checkout state explicitly when the caller has a verified checkout signal. */
    @Synchronized
    fun record(step: Step, isCheckoutPage: Boolean? = null): AskUser? {
        val current = step.copy(
            surfaceFingerprint = step.surfaceFingerprint.trim(),
            pageTexts = Collections.unmodifiableList(step.pageTexts.toList()),
        )
        if (steps.size == WINDOW_SIZE) steps.removeFirst()
        steps.addLast(current)

        val labels = current.pageTexts.joinToString(" ") { Normalizer.normalize(it, Normalizer.Form.NFKC) }
        val atCheckout = isCheckoutPage ?: CHECKOUT_MARKER.containsMatchIn(labels)
        stepsSinceCheckout = if (atCheckout) 0 else (stepsSinceCheckout + 1).coerceAtMost(BLOCKER_STEP_COUNT)

        val businessStall = hasUnchangedBusinessClick()
        val orderingClickLoop = hasRepeatedOrderingClickLoop()
        val previous = steps.getOrNull(steps.lastIndex - 1)
        val businessAdvanced = previous?.businessFingerprint != null &&
            previous.businessFingerprint != current.businessFingerprint
        if (businessAdvanced) return null
        val blocker = if (stepsSinceCheckout == BLOCKER_STEP_COUNT &&
            (current.orderingContext == null || businessStall || orderingClickLoop ||
                (current.businessFingerprint == null &&
                    (current.orderingContext == true || findShortfall(labels) != null)))
        ) blockerReason(labels, businessStall || orderingClickLoop) else null
        val browsing = current.orderingContext == true &&
            (isSwipeAction(current.actionSummary) || isBackAction(current.actionSummary))
        var pauseVariant: PauseVariant = PauseVariant.DEFAULT
        val reason = when {
            businessStall && !atCheckout && current.dismissibleOverlay && OVERLAY_CONTEXT.containsMatchIn(labels) ->
                Reason.DISMISSIBLE_OVERLAY
            blocker != null -> blocker
            !atCheckout && current.orderingContext != false && hasSkuModalNoProgressLoop() -> {
                pauseVariant = PauseVariant.SKU_LOOP
                Reason.REQUIRED_SELECTION
            }
            orderingClickLoop -> {
                pauseVariant = PauseVariant.ORDERING_CLICK_LOOP
                if ("必选" in REQUIRED_COMPLETED.replace(labels, "")) Reason.REQUIRED_SELECTION
                else Reason.UNCHANGED_SURFACE
            }
            businessStall -> {
                pauseVariant = PauseVariant.REPEATED_CLICK
                Reason.UNCHANGED_SURFACE
            }
            hasRepeatedNearClickWithMicroJitter() -> {
                pauseVariant = PauseVariant.REPEATED_CLICK
                Reason.UNCHANGED_SURFACE
            }
            !browsing && !atCheckout && current.orderingContext != false && hasSamePageSelectionLoop() -> {
                pauseVariant = PauseVariant.SELECTION_LOOP
                Reason.OSCILLATION
            }
            !browsing && steps.size >= UNCHANGED_STEP_COUNT &&
                current.surfaceFingerprint.isNotEmpty() &&
                steps.takeLast(UNCHANGED_STEP_COUNT).all {
                    it.surfaceFingerprint == current.surfaceFingerprint
                } -> Reason.UNCHANGED_SURFACE
            hasOscillation() -> Reason.OSCILLATION
            else -> return null
        }
        val shortfall = if (atCheckout || reason == Reason.DISMISSIBLE_OVERLAY ||
            (current.orderingContext != null && reason != Reason.MINIMUM_ORDER)
        ) null else findShortfall(labels)
        MarsDiagLog.stallAskUser(
            when (pauseVariant) {
                PauseVariant.REPEATED_CLICK -> if (businessStall) "ORDER_CTA_NO_PROGRESS" else "REPEATED_CLICK_MICRO_JITTER"
                PauseVariant.ORDERING_CLICK_LOOP -> "ORDERING_CLICK_ALTERNATION"
                PauseVariant.SKU_LOOP -> "SKU_MODAL_NO_PROGRESS_LOOP"
                PauseVariant.SELECTION_LOOP -> "SAME_PAGE_SELECTION_LOOP"
                PauseVariant.DEFAULT -> reason.name
            },
            steps.size,
            shortfall != null,
        )
        return askUser(reason, shortfall, pauseVariant)
    }

    @Synchronized
    fun recentSteps(): List<Step> = Collections.unmodifiableList(steps.toList())

    /** Start a fresh window after the user changes course or resumes after handling a blocker. */
    @Synchronized
    fun reset() {
        steps.clear()
        stepsSinceCheckout = 0
    }

    private fun hasUnchangedBusinessClick(): Boolean {
        val recent = steps.takeLast(UNCHANGED_STEP_COUNT)
        if (recent.size < UNCHANGED_STEP_COUNT) return false
        val fingerprint = recent.first().businessFingerprint ?: return false
        val actions = recent.drop(1)
        if (recent.any { it.businessFingerprint != fingerprint } || actions.any { !it.businessClick }) return false
        val points = actions.map { clickPoint(it.actionSummary) ?: return false }
        return pointsAreNear(points.first(), points.last())
    }

    private fun hasRepeatedOrderingClickLoop(): Boolean {
        if (steps.size < ORDERING_CLICK_LOOP_STEP_COUNT) return false
        val recent = steps.takeLast(ORDERING_CLICK_LOOP_STEP_COUNT)
        val fingerprint = recent.first().businessFingerprint ?: return false
        if (recent.any { it.businessFingerprint != fingerprint || !it.businessClick }) return false
        val points = recent.map { clickPoint(it.actionSummary) ?: return false }
        val uniquePoints = points.distinct().size
        return uniquePoints in 2..3 && points.size > uniquePoints
    }

    private fun hasRepeatedNearClickWithMicroJitter(): Boolean {
        if (steps.size < UNCHANGED_STEP_COUNT) return false
        val recent = steps.takeLast(UNCHANGED_STEP_COUNT)
        val bizFingerprints = recent.map { it.businessFingerprint }
        if (bizFingerprints.any { it != null } && bizFingerprints.distinct().size > 1) return false
        val packages = recent.map { it.surfaceFingerprint.substringBefore(':', "") }
        if (packages.any { it.isNotEmpty() } && packages.distinct().size > 1) return false
        val coords = recent.map { clickPoint(it.actionSummary) ?: return false }
        for (i in coords.indices) {
            for (j in i + 1 until coords.size) {
                if (!pointsAreNear(coords[i], coords[j])) return false
            }
        }
        val minBytes = recent.minOf(Step::pageTextBytes)
        val maxBytes = recent.maxOf(Step::pageTextBytes)
        if (maxBytes - minBytes > MICRO_JITTER_MAX_BYTES) return false
        val firstSet = recent.first().pageTexts.filter { it.isNotBlank() }.toSet()
        val lastSet = recent.last().pageTexts.filter { it.isNotBlank() }.toSet()
        if (firstSet.isEmpty() && lastSet.isEmpty()) return true
        val union = firstSet.size + lastSet.size - firstSet.intersect(lastSet).size
        val jaccard = if (union == 0) 1.0 else firstSet.intersect(lastSet).size.toDouble() / union
        return jaccard >= MICRO_JITTER_MIN_OVERLAP
    }

    private enum class PauseVariant { DEFAULT, REPEATED_CLICK, ORDERING_CLICK_LOOP, SKU_LOOP, SELECTION_LOOP }

    private fun hasSkuModalNoProgressLoop(): Boolean {
        if (steps.size < UNCHANGED_STEP_COUNT) return false
        val recent = steps.takeLast(UNCHANGED_STEP_COUNT)
        if (!sameNonEmptyPackage(recent)) return false
        val allHaveSkuMarkers = recent.all { step ->
            val joined = step.pageTexts.joinToString(" ") { Normalizer.normalize(it, Normalizer.Form.NFKC) }
            SKU_MODAL_MARKER.containsMatchIn(joined) && SKU_CONFIRM_MARKER.containsMatchIn(joined)
        }
        if (!allHaveSkuMarkers) return false
        if (recent.any { isTextEntryAction(it.actionSummary) }) return false
        return textJaccard(recent.first().pageTexts, recent.last().pageTexts) >= SKU_LOOP_MIN_OVERLAP
    }

    /**
     * Catches same-package isomorphic product-selection loops (alternating swipes, back-and-forth
     * re-entry into the same item/tab, or >=4 consecutive non-typing browsing actions without
     * advancing to a new stage). Requires a non-empty `pkg:` prefix so synthetic unit-test
     * fingerprints without package prefixes never false-trigger.
     */
    private fun hasSamePageSelectionLoop(): Boolean {
        if (steps.size < SELECTION_LOOP_STEP_COUNT) return false
        val recent = steps.takeLast(SELECTION_LOOP_STEP_COUNT)
        if (!sameNonEmptyPackage(recent)) return false
        if (recent.any { isTextEntryAction(it.actionSummary) }) return false
        val actions = recent.map(Step::actionSummary)
        if (actions.any { it == "初始页面" || it.isBlank() }) return false
        val swipeCount = actions.count(::isSwipeAction)
        val hasBack = actions.any(::isBackAction)
        val hasOpposingSwipes = hasOpposingSwipeDirections(actions)
        val overlap = textJaccard(recent.first().pageTexts, recent.last().pageTexts)
        val hasNonEmptyTexts = recent.first().pageTexts.isNotEmpty() && recent.last().pageTexts.isNotEmpty()

        // Case 1: Alternating/excessive swipes on the same product list (e.g., UP+DOWN or >=3 swipes in 4 steps).
        if (hasOpposingSwipes || (swipeCount >= 3 && (!hasNonEmptyTexts || overlap >= SELECTION_SWIPE_MIN_OVERLAP))) {
            return true
        }
        // Case 2: Back-and-forth revisit loop (BACK followed by revisiting a prior fingerprint or repeating a pre-BACK click).
        if (hasBack && hasPostBackRevisit(recent)) {
            return true
        }
        // Case 3: >=4 consecutive taps/swipes on an isomorphic store/list/detail surface with high text overlap
        // and repeated near-coordinate taps (e.g., Meituan 31-step top-tab/card ping-pong).
        if (hasNonEmptyTexts && overlap >= SELECTION_ISOMORPHIC_MIN_OVERLAP && hasRevisitedNearClick(recent)) {
            return true
        }
        return false
    }

    private fun sameNonEmptyPackage(window: List<Step>): Boolean {
        val pkgs = window.map { it.surfaceFingerprint.substringBefore(':', "") }
        return pkgs.all { it.isNotEmpty() } && pkgs.distinct().size == 1
    }

    private fun isTextEntryAction(actionSummary: String): Boolean =
        TEXT_ENTRY_ACTION_REGEX.containsMatchIn(actionSummary)

    private fun isSwipeAction(actionSummary: String): Boolean =
        SWIPE_ACTION_REGEX.containsMatchIn(actionSummary)

    private fun isBackAction(actionSummary: String): Boolean =
        BACK_ACTION_REGEX.containsMatchIn(actionSummary)

    private fun hasOpposingSwipeDirections(actions: List<String>): Boolean {
        var sawDown = false
        var sawUp = false
        for (a in actions) {
            val m = SWIPE_COORD_REGEX.find(a)
            if (m != null) {
                val y1 = m.groupValues[2].toIntOrNull() ?: continue
                val y2 = m.groupValues[4].toIntOrNull() ?: continue
                if (y2 < y1 - 80) sawDown = true else if (y2 > y1 + 80) sawUp = true
            } else {
                if ("下滑" in a || "向下" in a) sawDown = true
                if ("上滑" in a || "向上" in a) sawUp = true
            }
        }
        return sawDown && sawUp
    }

    private fun hasPostBackRevisit(window: List<Step>): Boolean {
        val backIdx = window.indexOfLast { isBackAction(it.actionSummary) }
        if (backIdx <= 0 || backIdx >= window.lastIndex) return false
        val beforeBack = window.subList(0, backIdx)
        val afterBack = window.subList(backIdx + 1, window.size)
        val priorFps = beforeBack.map(Step::surfaceFingerprint).filter(String::isNotEmpty).toSet()
        if (afterBack.any { it.surfaceFingerprint.isNotEmpty() && it.surfaceFingerprint in priorFps }) return true
        val priorClicks = beforeBack.mapNotNull { clickPoint(it.actionSummary) }
        val postClicks = afterBack.mapNotNull { clickPoint(it.actionSummary) }
        return postClicks.any { post ->
            priorClicks.any { prior ->
                val dx = post.first - prior.first
                val dy = post.second - prior.second
                dx * dx + dy * dy <= NEAR_CLICK_RADIUS_PX * NEAR_CLICK_RADIUS_PX
            }
        }
    }

    private fun hasRevisitedNearClick(window: Iterable<Step>): Boolean {
        val coords = window.mapNotNull { clickPoint(it.actionSummary) }
        for (i in coords.indices) {
            for (j in i + 1 until coords.size) {
                val dx = coords[i].first - coords[j].first
                val dy = coords[i].second - coords[j].second
                if (dx * dx + dy * dy <= NEAR_CLICK_RADIUS_PX * NEAR_CLICK_RADIUS_PX) return true
            }
        }
        return false
    }

    private fun textJaccard(a: List<String>, b: List<String>): Double {
        val firstSet = a.filter { it.isNotBlank() }.toSet()
        val lastSet = b.filter { it.isNotBlank() }.toSet()
        if (firstSet.isEmpty() && lastSet.isEmpty()) return 1.0
        val inter = firstSet.intersect(lastSet).size
        val union = firstSet.size + lastSet.size - inter
        return if (union == 0) 1.0 else inter.toDouble() / union
    }

    private fun hasOscillation(): Boolean =
        steps.map(Step::surfaceFingerprint).windowed(OSCILLATION_STEP_COUNT).any { window ->
            val (first, second) = window
            first.isNotEmpty() && second.isNotEmpty() && first != second &&
                first == window[2] && second == window[3] &&
                first == window[4] && second == window[5]
        }

    private fun blockerReason(labels: String, businessStall: Boolean): Reason? = when {
        businessStall && "必选" in REQUIRED_COMPLETED.replace(labels, "") -> Reason.REQUIRED_SELECTION
        "已售罄" in labels || (businessStall && SOLD_OUT_MARKER.containsMatchIn(labels)) -> Reason.SOLD_OUT
        "必选" in REQUIRED_COMPLETED.replace(labels, "") -> Reason.REQUIRED_SELECTION
        MINIMUM_ORDER_MARKER.containsMatchIn(labels) -> Reason.MINIMUM_ORDER
        else -> null
    }

    private fun findShortfall(labels: String): String? =
        SHORTFALL.findAll(labels)
            .filterNot { NON_FIXED_SHORTFALL.containsMatchIn(labels.substring(it.range.last + 1)) }
            .map { it.groupValues[1].ifEmpty { it.groupValues[2] } }
            .map { it to it.replace(",", "").toBigDecimal().stripTrailingZeros() }
            .filter { (_, value) -> value.signum() > 0 }
            .distinctBy { (_, value) -> value }
            .singleOrNull()?.first

    private fun askUser(reason: Reason, shortfall: String?, variant: PauseVariant = PauseVariant.DEFAULT): AskUser {
        val detail = when {
            reason == Reason.DISMISSIBLE_OVERLAY -> "检测到营销或定位浮层，请先关闭后再继续加购或结算"
            variant == PauseVariant.ORDERING_CLICK_LOOP && reason == Reason.REQUIRED_SELECTION -> "规格页还有必选项没选好，点击不同位置后页面仍未变化"
            variant == PauseVariant.ORDERING_CLICK_LOOP -> "加购或规格页的几个位置点过后都没有变化"
            variant == PauseVariant.REPEATED_CLICK -> "重复点击同一位置，页面与购物车均未推进"
            variant == PauseVariant.SKU_LOOP -> "规格页点过后仍没变化，可能还有必选项或底部确认按钮"
            variant == PauseVariant.SELECTION_LOOP -> "选品页面几次操作后仍停在原处，请选择商品或换一家"
            reason == Reason.MINIMUM_ORDER -> "页面显示起送或凑单限制"
            reason == Reason.SOLD_OUT -> "页面显示商品已售罄"
            reason == Reason.REQUIRED_SELECTION -> "页面提示需要完成必选项"
            reason == Reason.UNCHANGED_SURFACE -> "加购或规格页面几次操作后仍没有变化"
            reason == Reason.OSCILLATION -> "页面几次操作后仍停在原处"
            else -> "页面几次操作后仍没有变化"
        }
        val question = if (shortfall == null) "$detail。您想怎么继续？" else "$detail，页面显示还差${shortfall}元。您想怎么继续？"
        val options = when {
            reason == Reason.DISMISSIBLE_OVERLAY -> listOf("我关闭浮层后继续", "结束任务")
            variant == PauseVariant.ORDERING_CLICK_LOOP && reason == Reason.REQUIRED_SELECTION ->
                listOf("按默认规格加购", "我来手动点一下", "换个商品或店家")
            variant == PauseVariant.ORDERING_CLICK_LOOP ->
                listOf("按默认规格加购", "我来手动点一下", "换个商品或店家")
            variant == PauseVariant.SKU_LOOP -> listOf("按默认规格加购", "我来手动点一下", "换个商品或店家")
            variant == PauseVariant.SELECTION_LOOP -> listOf("换个商品或店家", "我来手动点一下", "结束任务")
            reason == Reason.MINIMUM_ORDER -> listOf("加同店热门凑单", "换一家无起送限制", "我手动选完继续", "结束任务")
            reason == Reason.SOLD_OUT -> listOf("换同店在售商品", "换一家店", "我手动选完继续", "结束任务")
            reason == Reason.REQUIRED_SELECTION -> listOf("按系统推荐主规格", "我手动选完继续", "换个商品", "结束任务")
            else -> listOf("我来手动点一下", "换个商品或店家", "结束任务")
        }
        return AskUser(reason, question, shortfall, Collections.unmodifiableList(options))
    }

    companion object {
        internal fun browseLoop(backToSearch: Boolean): AskUser = AskUser(
            Reason.OSCILLATION,
            if (backToSearch) "搜索输入页与结果页反复切换。请选择当前候选，或确认新的搜索词。"
            else "继续浏览未能确定合适选项。请选择可见候选，或补充商品、价格或门店偏好。",
            null,
            listOf("我手动选定后继续", "换个关键词或补充偏好", "结束任务"),
        )

        private fun pointsAreNear(first: Pair<Int, Int>, second: Pair<Int, Int>): Boolean {
            val dx = first.first - second.first
            val dy = first.second - second.second
            return dx * dx + dy * dy <= NEAR_CLICK_RADIUS_PX * NEAR_CLICK_RADIUS_PX
        }

        internal fun clickPoint(actionSummary: String): Pair<Int, Int>? {
            val match = CLICK_POINT_REGEX.find(actionSummary) ?: return null
            val x = match.groupValues[1].toIntOrNull() ?: return null
            val y = match.groupValues[2].toIntOrNull() ?: return null
            return x to y
        }

        private val OVERLAY_CONTEXT = Regex("领取优惠|领券弹窗|定位权限|开启定位|允许.*定位|选择定位|营销活动|广告弹窗")
        private val REQUIRED_COMPLETED = Regex("必选项?已(?:选齐|完成)|已完成必选|必选规格已选齐")
        private val SOLD_OUT_MARKER = Regex("售罄|暂不可售|商品缺货|out of stock", RegexOption.IGNORE_CASE)

        private const val WINDOW_SIZE = 6
        private const val BLOCKER_STEP_COUNT = 2
        private const val UNCHANGED_STEP_COUNT = 3
        private const val SELECTION_LOOP_STEP_COUNT = 4
        private const val OSCILLATION_STEP_COUNT = 6
        private const val ORDERING_CLICK_LOOP_STEP_COUNT = 4
        private const val NEAR_CLICK_RADIUS_PX = 36
        private const val MICRO_JITTER_MAX_BYTES = 16
        private const val MICRO_JITTER_MIN_OVERLAP = 0.80
        private const val SKU_LOOP_MIN_OVERLAP = 0.70
        private const val SELECTION_SWIPE_MIN_OVERLAP = 0.45
        private const val SELECTION_ISOMORPHIC_MIN_OVERLAP = 0.65
        private val CLICK_POINT_REGEX = Regex("""(?:CLICK|TAP|点击)\s*\(\s*(\d{1,4})\s*,\s*(\d{1,4})\s*\)""", RegexOption.IGNORE_CASE)
        private val SWIPE_COORD_REGEX = Regex("""SWIPE\s*\(\s*(\d{1,4})\s*,\s*(\d{1,4})\s*->\s*(\d{1,4})\s*,\s*(\d{1,4})\s*\)""", RegexOption.IGNORE_CASE)
        private val SWIPE_ACTION_REGEX = Regex("""SWIPE|上滑|下滑|滑动|滚动""", RegexOption.IGNORE_CASE)
        private val BACK_ACTION_REGEX = Regex("""\bBACK\b|返回""", RegexOption.IGNORE_CASE)
        private val TEXT_ENTRY_ACTION_REGEX = Regex("""TEXT\(|TYPE_TEXT|输入""", RegexOption.IGNORE_CASE)
        private val SKU_MODAL_MARKER = Regex("""选规格|规格|口味|尺码|颜色分类|款式|版本|套餐|净含量|件装""")
        private val SKU_CONFIRM_MARKER = Regex("""确定|确认|选好了|加入购物车|立即购买|下一步""")
        private val CHECKOUT_MARKER = Regex("结算页|确认订单|订单确认|提交订单|收银台|确认付款|确认支付|立即支付")
        private val MINIMUM_ORDER_MARKER = Regex("""差[^。！？;!?]*起送|还差[^。！？;!?]*元|未满起送|去凑单|起送价""")
        private const val NUMBER = """(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\.[0-9]{1,2})?"""
        private const val NUMBER_END = """(?![0-9]|[.,]\s*[0-9]|[eE][+-]?[0-9])"""
        private val SHORTFALL = Regex(
            """(?:还差|尚差|仍差|差)\s*(?:¥\s*($NUMBER)$NUMBER_END\s*(?:元)?|($NUMBER)$NUMBER_END\s*(?:元|(?=起送)))""",
        )
        private val NON_FIXED_SHORTFALL = Regex(
            """^\s*(?:起(?!送)|左右|以上|以下|以内|[万亿千百kKwW%]|/\s*[件份单]|[-+~〜–—至到/]\s*¥?\s*[0-9])""",
        )
    }
}
