package org.mobileagent.v2.app


import org.mobileagent.v2.kernel.FinancialActionRisk
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.app.stall.StallAndBlockerGuard
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.WindowSecurityState
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage
import java.util.Locale

internal data class UiCardAnchor(
    val cardId: String,
    val key: String,
    val bounds: RectPx,
    val nodeIds: Set<String>,
)

internal data class UiSemanticSnapshot(
    val packageName: String,
    val layoutType: String,
    val selectedCategory: String?,
    val visibleCardKeys: List<String>,
    val footerSignature: String,
    val parsedCartAmount: Double?,
    val parsedCartCount: Int?,
    val overlayDetected: Boolean,
    val surfaceFingerprint: String,
    val searchInput: Boolean,
    val businessState: OrderingSurfaceState?,
    val skuOverlay: UiSkuOverlaySummary?,
    val visibleCardAnchors: List<UiCardAnchor> = emptyList(),
)

internal enum class UiActionDiffType {
    INITIAL,
    SCROLL_NEW_ITEMS,
    SCROLL_REVISITED,
    SCROLL_BOUNDARY,
    CART_UPDATED,
    MODAL_OR_PAGE_OPENED,
    CLICK_NO_EFFECT,
    ORDERING_CTA_LOOP,
    PAGE_TRANSITION,
    BACK_REVISITED,
}

internal enum class LoopGuardStatus {
    OSCILLATION_DETECTED,
    BLIND_SCROLL_LIMIT,
    CLICK_NO_EFFECT_LOOP,
    BACK_PING_PONG_DETECTED,
}

internal data class UiStateReceipt(
    val diffType: UiActionDiffType,
    val detail: String?,
    val seenCardsCount: Int,
    val loopGuardStatus: LoopGuardStatus?,
    val loopGuardRule: String?,
    val normalization: String? = null,
)

/**
 * Task-scoped semantic diff tracker and dynamic loop guard.
 *
 * - Maintains a bounded [seenCardBuffer] (FIFO, capacity 30) and lightweight [UiSemanticSnapshot]s
 *   without storing full accessibility trees.
 * - Produces strictly screen-text-free `STATE_DIFF_RECEIPT` metadata for [CloudSlowBrainProtocol]
 *   so no untrusted screen text can ever escape `<SURFACE_DATA_nonce>`.
 * - Provides [wrapBackend] implementing [EffortAwareSlowBrainBackend] to survive `withReasoningEffort`
 *   routing and pause/continue continuations, plus safe normalization of `TYPE_TEXT` targeting
 *   non-editable clickable search boxes into L1 `TAP`.
 */
internal class UiStateDiffTracker(
    private val requireExecutionConfirmation: Boolean = false,
    private val maxSeenCards: Int = DEFAULT_MAX_SEEN_CARDS,
) {
    private enum class NormalizationKind {
        SEARCH_OPEN_TAP,
        TAP_CENTERED,
    }

    private data class DeadClick(
        val nodeId: String?,
        val x: Int?,
        val y: Int?,
        val businessTarget: String?,
        var failCount: Int = 1,
    ) {
        fun matches(candidateNodeId: String?, point: Pair<Int, Int>?, candidateBusinessTarget: String?): Boolean {
            if (candidateBusinessTarget != null && businessTarget == candidateBusinessTarget) return true
            if (candidateNodeId != null && nodeId == candidateNodeId) return true
            if (point != null && x != null && y != null && pointsAreNear(x, y, point.first, point.second)) return true
            return false
        }

        fun label(): String = if (x != null && y != null) "$x,$y" else nodeId ?: "unknown"
    }

    private val lock = Any()
    private var turn: Int = 0
    private var prevSnapshot: UiSemanticSnapshot? = null
    private var lastProposal: ActionProposal? = null
    private var lastNormalizationKind: NormalizationKind? = null
    private var lastProposalPoint: Pair<Int, Int>? = null
    private var lastProposedExecuted: Boolean = false
    private val seenCardBuffer = LinkedHashMap<String, Int>()
    private var consecutiveSwipesWithoutProgress: Int = 0
    private var consecutiveBrowseSwipes: Int = 0
    private var consecutiveScrollBoundary: Int = 0
    private var consecutiveClickNoEffect: Int = 0
    private var lastClickTarget: String? = null
    private var lastClickPoint: Pair<Int, Int>? = null
    private val deadClicksBySurface = LinkedHashMap<String, MutableList<DeadClick>>()
    private val ineffectiveOrderingClickPoints = ArrayDeque<String>(ORDERING_CTA_LOOP_WINDOW)
    private var ineffectiveOrderingBusinessFingerprint: String? = null
    private var lastSwipeDirection: String? = null
    private var activeLoopGuard: Pair<LoopGuardStatus, String>? = null
    private var backCountSinceProgress = 0
    private var searchReturnCards: List<String> = emptyList()
    private var lastBackFromRichSurfaceTurn = -100
    private var browseStop: BrowseStop? = null
    private var pendingStallRecoveryReply: String? = null
    private var pendingSwitchTarget: Boolean = false
    private var switchTargetTurnActive: Boolean = false
    private var lastNormalizationWasSearchNoEffect: Boolean = false
    private var reopenedStuckSurface: Boolean = false
    private var lastResultsCards: List<String> = emptyList()
    private var lastOpenedFromResultsPoint: Pair<Int, Int>? = null
    private var lastOpenedFromResultsCardKey: String? = null
    private val rejectedStoreCardKeys = LinkedHashSet<String>()
    private var inStoreSearchCycles: Int = 0
    private var lastInStoreSearchPoint: Pair<Int, Int>? = null
    private var lastTapWasUiBack: Boolean = false
    private var lastTapWasTopHeader: Boolean = false
    private var lastObservedViewportHeight: Int = 0

    /** Returns the live viewport height or a neutral safety baseline before the first frame arrives. */
    internal fun effectiveViewportHeightPx(): Int =
        lastObservedViewportHeight.takeIf { it > 0 } ?: DEFAULT_VIEWPORT_HEIGHT_PX

    internal fun hasObservedViewportHeight(): Boolean = lastObservedViewportHeight > 0

    private fun recordObservedViewportHeight(viewportHeightPx: Int) {
        if (viewportHeightPx > 0) lastObservedViewportHeight = viewportHeightPx
    }

    private data class BrowseStop(
        val snapshot: UiSemanticSnapshot,
        val reason: LoopGuardStatus,
        val humanReply: String?,
        var candidateOffered: Boolean = false,
    )

    fun noteActionExecuted() {
        synchronized(lock) {
            lastProposedExecuted = true
        }
    }

    fun noteStallRecoveryReply() {
        synchronized(lock) {
            pendingSwitchTarget = false
            val priorPoints = ineffectiveOrderingClickPoints.distinct().joinToString("|")
            val editableSearchOpen = prevSnapshot?.searchInput == true
            val actionHint = if (editableSearchOpen) {
                "editable_search_already_open=true;use_TYPE_TEXT_directly"
            } else {
                "inspect_required_options_confirm_cta_or_scroll_overlay"
            }
            pendingStallRecoveryReply = if (priorPoints.isEmpty()) {
                "user_requested_continue=true;$actionHint"
            } else {
                "user_requested_continue=true;prior_ineffective_regions=$priorPoints;$actionHint"
            }
        }
    }

    fun noteSwitchTargetReply() {
        synchronized(lock) {
            pendingSwitchTarget = true
            val currentKey = prevSnapshot?.let(::surfaceMemoryKey)
            val deadLabels = currentKey?.let { deadClicksBySurface[it] }.orEmpty().map(DeadClick::label).distinct()
            val deadSegment = if (deadLabels.isEmpty()) "" else ";dead_taps=${deadLabels.joinToString("|")}"
            pendingStallRecoveryReply =
                "user_requested_switch_target=true$deadSegment;prefer_BACK_to_leave_current_store_and_research;do_NOT_retry_dead_taps"
        }
    }

    fun buildSnapshot(surface: ObservedSurface): UiSemanticSnapshot {
        val clustered = UiCardClusterer.clusterPrunedNodes(
            nodes = surface.nodes,
            viewportWidthPx = surface.viewportWidthPx,
            viewportHeightPx = surface.viewportHeightPx,
        )
        val selectedCat = clustered.categories.firstOrNull { it.selected }?.name
        val cardKeys = clustered.cards.map { "${it.title}|${it.price ?: ""}" }
        val cardAnchors = clustered.cards.map { card ->
            val key = if (card.isStore && card.title.isNotBlank()) {
                "store:${card.title.trim()}"
            } else {
                "${card.title}|${card.price ?: ""}"
            }
            UiCardAnchor(
                cardId = card.id,
                key = key,
                bounds = card.bounds,
                nodeIds = setOfNotNull(card.openNodeId, card.titleNodeId, card.action?.nodeId),
            )
        }
        val amt = clustered.footer?.parsedAmount
        val cnt = clustered.footer?.parsedItemCount
        val hasFooter = clustered.footer != null
        val footerSig = if (hasFooter) {
            "amt=${amt ?: -1.0}|cnt=${cnt ?: -1}|co=${clustered.footer?.checkoutNodeId != null}"
        } else {
            ""
        }
        return UiSemanticSnapshot(
            packageName = surface.packageName,
            layoutType = clustered.layout.name,
            selectedCategory = selectedCat,
            visibleCardKeys = cardKeys,
            footerSignature = footerSig,
            parsedCartAmount = amt,
            parsedCartCount = cnt,
            overlayDetected = clustered.overlayDetected,
            surfaceFingerprint = surface.surfaceFingerprint,
            searchInput = surface.nodes.any {
                it.enabled && it.editable && !it.sensitive && it.bounds.top in 0..(surface.viewportHeightPx / 4)
            },
            businessState = OrderingSurfaceState.from(surface),
            skuOverlay = clustered.skuOverlay,
            visibleCardAnchors = cardAnchors,
        )
    }

    fun onBeforeSlowBrain(surface: ObservedSurface): UiStateReceipt? = synchronized(lock) {
        val normKind = lastNormalizationKind.takeIf { lastProposedExecuted }
        lastNormalizationKind = null
        val switchTarget = pendingSwitchTarget
        pendingSwitchTarget = false
        switchTargetTurnActive = switchTarget
        val recoveryReply = pendingStallRecoveryReply
        pendingStallRecoveryReply = null
        reopenedStuckSurface = false
        lastNormalizationWasSearchNoEffect = false
        val receipt = observe(surface)
        if (receipt != null) lastProposedExecuted = false
        val normalization = when (normKind) {
            NormalizationKind.TAP_CENTERED -> "TAP_COORDINATES_CENTERED"
            NormalizationKind.SEARCH_OPEN_TAP -> {
                if (receipt != null && (receipt.diffType == UiActionDiffType.CLICK_NO_EFFECT ||
                        receipt.diffType == UiActionDiffType.ORDERING_CTA_LOOP)
                ) {
                    lastNormalizationWasSearchNoEffect = true
                    "SEARCH_TAP_NO_EFFECT: tapping that control did not open an editable search field; do NOT retry TYPE_TEXT or TAP there; use BACK or choose a different control"
                } else {
                    "SEARCH_OPENED_BY_TAP: target the editable search field next"
                }
            }
            null -> null
        }
        when {
            receipt != null -> receipt.copy(
                detail = listOfNotNull(receipt.detail, recoveryReply).joinToString(";").ifEmpty { null },
                normalization = normalization,
            )
            recoveryReply != null -> UiStateReceipt(
                diffType = UiActionDiffType.CLICK_NO_EFFECT,
                detail = recoveryReply,
                seenCardsCount = seenCardBuffer.size,
                loopGuardStatus = null,
                loopGuardRule = null,
                normalization = normalization,
            )
            else -> null
        }
    }

    private fun observe(surface: ObservedSurface): UiStateReceipt? {
        recordObservedViewportHeight(surface.viewportHeightPx)
        val curr = buildSnapshot(surface)
        val prev = prevSnapshot
        val proposal = lastProposal

        // Retry debounce: if the previous proposal never executed (e.g. INVALID_JSON or SURFACE_CHANGED_RETRY),
        // do not pollute click-no-effect or blind-swipe counters.
        if (requireExecutionConfirmation && proposal != null && !lastProposedExecuted) {
            recordVisibleCards(curr.visibleCardKeys)
            prevSnapshot = curr
            val guard = activeLoopGuard
            val checkedIds = checkedVisibleCardIds(curr)
            if (guard == null && checkedIds.isEmpty()) return null
            val checkedTag = checkedIds.takeIf { it.isNotEmpty() }?.let {
                "checked_cards=${it.joinToString(",")};do_NOT_reopen_checked_cards"
            }
            return UiStateReceipt(
                diffType = UiActionDiffType.PAGE_TRANSITION,
                detail = listOfNotNull("retry=debounced", checkedTag).joinToString(";"),
                seenCardsCount = seenCardBuffer.size,
                loopGuardStatus = guard?.first,
                loopGuardRule = guard?.second,
            )
        }

        turn++

        if (prev == null || proposal == null) {
            recordVisibleCards(curr.visibleCardKeys)
            prevSnapshot = curr
            return null
        }

        val sameApp = prev.packageName == curr.packageName
        if (!sameApp) {
            deadClicksBySurface.clear()
            rejectedStoreCardKeys.clear()
            lastResultsCards = emptyList()
            lastOpenedFromResultsPoint = null
            lastOpenedFromResultsCardKey = null
            inStoreSearchCycles = 0
            lastInStoreSearchPoint = null
        } else if (proposal.actionKind == ActionKind.TYPE_TEXT) {
            deadClicksBySurface.remove(surfaceMemoryKey(prev))
            deadClicksBySurface.remove(surfaceMemoryKey(curr))
            rejectedStoreCardKeys.clear()
            if (lastOpenedFromResultsPoint == null ||
                overlapRatio(prev.visibleCardKeys, lastResultsCards) >= 0.5
            ) {
                lastResultsCards = emptyList()
                lastOpenedFromResultsPoint = null
                lastOpenedFromResultsCardKey = null
            }
        } else if (
            proposal.actionKind == ActionKind.TAP &&
            prev.searchInput &&
            prev.visibleCardAnchors.none { it.key.startsWith("store:") } &&
            (!curr.searchInput || curr.visibleCardAnchors.any { it.key.startsWith("store:") })
        ) {
            val enteringStoreResults = curr.visibleCardAnchors.any { it.key.startsWith("store:") }
            if (lastOpenedFromResultsPoint == null || enteringStoreResults ||
                overlapRatio(prev.visibleCardKeys, lastResultsCards) >= 0.5
            ) {
                rejectedStoreCardKeys.clear()
                lastResultsCards = emptyList()
                lastOpenedFromResultsPoint = null
                lastOpenedFromResultsCardKey = null
                inStoreSearchCycles = 0
                lastInStoreSearchPoint = null
            }
        }

        val prevWasRich = prev.visibleCardKeys.size >= 2
        val currIsRich = curr.visibleCardKeys.size >= 2
        val returnDetail = resolveStoreReturnDetail(sameApp, currIsRich, curr, proposal)
        fun withCheckedCards(receipt: UiStateReceipt): UiStateReceipt {
            val checkedIds = checkedVisibleCardIds(curr)
            if (checkedIds.isEmpty()) return receipt
            val tag = "checked_cards=${checkedIds.joinToString(",")};do_NOT_reopen_checked_cards"
            return receipt.copy(detail = listOfNotNull(receipt.detail, tag).joinToString(";"))
        }
        if (sameApp && lastOpenedFromResultsPoint != null && returnDetail == null) {
            if (proposal.actionKind == ActionKind.TAP && !prev.searchInput && curr.searchInput) {
                inStoreSearchCycles++
                lastInStoreSearchPoint = lastProposalPoint
            } else if (proposal.actionKind == ActionKind.BACK && prev.overlayDetected && !curr.overlayDetected) {
                inStoreSearchCycles++
            }
        }
        val backToSearch = sameApp && proposal.actionKind == ActionKind.BACK &&
            prevWasRich && curr.searchInput && !currIsRich
        val revisitedResults = sameApp && proposal.actionKind != ActionKind.BACK && currIsRich &&
            (turn - lastBackFromRichSurfaceTurn) in 1..4 &&
            curr.visibleCardKeys.any { it in searchReturnCards }

        if (backToSearch) {
            backCountSinceProgress++
            searchReturnCards = prev.visibleCardKeys
            lastBackFromRichSurfaceTurn = turn
        } else if (!sameApp || (currIsRich && !revisitedResults && prev.searchInput) ||
            (prevWasRich && !currIsRich && !curr.searchInput) ||
            (turn - lastBackFromRichSurfaceTurn) > 4
        ) {
            resetBackPingPongState()
        }

        // A new context starts a fresh browsing window.
        val contextChanged = !sameApp ||
            (prev.selectedCategory != null && curr.selectedCategory != null && prev.selectedCategory != curr.selectedCategory) ||
            proposal.actionKind == ActionKind.TYPE_TEXT ||
            (prev.layoutType != curr.layoutType && (prev.layoutType == "GENERIC" || curr.layoutType == "GENERIC"))
        if (contextChanged || backToSearch || revisitedResults) {
            if (returnDetail == null) {
                maybeRememberOpenedResultsCard(sameApp, prevWasRich, currIsRich, prev, curr, proposal)
            }
            resetBrowseState()
            recordVisibleCards(curr.visibleCardKeys)
            prevSnapshot = curr
            if (revisitedResults || (backToSearch && backCountSinceProgress >= 2)) {
                return withCheckedCards(
                    UiStateReceipt(
                        diffType = UiActionDiffType.BACK_REVISITED,
                        detail = listOfNotNull(
                            if (backToSearch) "backs=$backCountSinceProgress" else "reentered_after_back=$backCountSinceProgress",
                            returnDetail,
                        ).joinToString(";"),
                        seenCardsCount = seenCardBuffer.size,
                        loopGuardStatus = LoopGuardStatus.BACK_PING_PONG_DETECTED,
                        loopGuardRule = RULE_NO_BACK_PING_PONG,
                    ),
                )
            }
            val diff = if ((!prev.overlayDetected && curr.overlayDetected) || prev.layoutType != curr.layoutType) {
                UiActionDiffType.MODAL_OR_PAGE_OPENED
            } else {
                UiActionDiffType.PAGE_TRANSITION
            }
            return withCheckedCards(
                applyInStoreLoopGuard(
                    sameApp = sameApp,
                    curr = curr,
                    returnDetail = returnDetail,
                    receipt = UiStateReceipt(
                        diffType = diff,
                        detail = listOfNotNull(if (!sameApp) "pkg_switched" else null, returnDetail).joinToString(";").ifEmpty { null },
                        seenCardsCount = seenCardBuffer.size,
                        loopGuardStatus = null,
                        loopGuardRule = null,
                    ),
                ),
            )
        }

        val receipt = withCheckedCards(
            applyInStoreLoopGuard(
                sameApp = sameApp,
                curr = curr,
                returnDetail = returnDetail,
                receipt = computeDiffAndUpdateCounters(prev, curr, proposal, sameApp, prevWasRich, currIsRich, returnDetail),
            ),
        )
        recordVisibleCards(curr.visibleCardKeys)
        prevSnapshot = curr
        return receipt
    }

    private fun applyInStoreLoopGuard(
        sameApp: Boolean,
        curr: UiSemanticSnapshot,
        returnDetail: String?,
        receipt: UiStateReceipt,
    ): UiStateReceipt {
        if (!sameApp ||
            lastOpenedFromResultsPoint == null ||
            inStoreSearchCycles < MAX_IN_STORE_SEARCH_CYCLES ||
            curr.searchInput ||
            curr.overlayDetected ||
            receipt.diffType == UiActionDiffType.CART_UPDATED ||
            returnDetail != null
        ) {
            return receipt
        }
        lastInStoreSearchPoint?.let { pt ->
            val entries = recordDeadClick(curr, nodeId = null, point = pt, businessTarget = null)
            entries.firstOrNull { it.matches(candidateNodeId = null, point = pt, candidateBusinessTarget = null) }?.let {
                it.failCount = maxOf(it.failCount, 2)
            }
        }
        val tag = "in_store_no_match_cycles=$inStoreSearchCycles;do_NOT_repeat_in_store_search;execute_BACK_to_leave_store_and_try_next_store"
        val updatedStatus = receipt.loopGuardStatus ?: LoopGuardStatus.CLICK_NO_EFFECT_LOOP
        val updatedRule = receipt.loopGuardRule ?: RULE_LEAVE_UNSUITABLE_STORE
        activeLoopGuard = updatedStatus to updatedRule
        return receipt.copy(
            detail = listOfNotNull(receipt.detail, tag).joinToString(";"),
            loopGuardStatus = updatedStatus,
            loopGuardRule = updatedRule,
        )
    }

    private fun resolveStoreReturnDetail(
        sameApp: Boolean,
        currIsRich: Boolean,
        curr: UiSemanticSnapshot,
        proposal: ActionProposal,
    ): String? {
        val openedKey = lastOpenedFromResultsCardKey
        val returned = sameApp &&
            (proposal.actionKind == ActionKind.BACK || (proposal.actionKind == ActionKind.TAP && lastTapWasUiBack)) &&
            currIsRich &&
            lastOpenedFromResultsPoint != null &&
            (overlapRatio(curr.visibleCardKeys, lastResultsCards) >= 0.5 ||
                (openedKey != null && curr.visibleCardAnchors.any { it.key == openedKey }))
        if (!returned) return null
        val pt = checkNotNull(lastOpenedFromResultsPoint)
        val entries = recordDeadClick(curr, nodeId = null, point = pt, businessTarget = null)
        entries.firstOrNull { it.matches(candidateNodeId = null, point = pt, candidateBusinessTarget = null) }?.let {
            it.failCount = maxOf(it.failCount, 2)
        }
        if (openedKey != null && openedKey.isNotBlank()) {
            rejectedStoreCardKeys.remove(openedKey)
            rejectedStoreCardKeys.add(openedKey)
            while (rejectedStoreCardKeys.size > MAX_REJECTED_STORE_CARDS) {
                val oldest = rejectedStoreCardKeys.firstOrNull() ?: break
                rejectedStoreCardKeys.remove(oldest)
            }
        }
        lastOpenedFromResultsPoint = null
        lastOpenedFromResultsCardKey = null
        lastResultsCards = emptyList()
        inStoreSearchCycles = 0
        lastInStoreSearchPoint = null
        return "returned_from_store_card=${pt.first},${pt.second};do_NOT_reopen_same_card"
    }

    private fun checkedVisibleCardIds(curr: UiSemanticSnapshot): List<String> {
        if (curr.visibleCardAnchors.size < 2 || curr.overlayDetected || rejectedStoreCardKeys.isEmpty()) {
            return emptyList()
        }
        return curr.visibleCardAnchors
            .filter { it.key in rejectedStoreCardKeys }
            .map { it.cardId }
            .distinct()
    }

    private fun maybeRememberOpenedResultsCard(
        sameApp: Boolean,
        prevWasRich: Boolean,
        currIsRich: Boolean,
        prev: UiSemanticSnapshot,
        curr: UiSemanticSnapshot,
        proposal: ActionProposal,
    ) {
        val prevIsSearchEntryPage = prev.searchInput && prev.visibleCardAnchors.none { it.key.startsWith("store:") }
        if (!sameApp || !prevWasRich || prev.overlayDetected || prevIsSearchEntryPage) {
            return
        }
        if (proposal.actionKind == ActionKind.TAP &&
            curr.surfaceFingerprint != prev.surfaceFingerprint &&
            !curr.searchInput &&
            (!currIsRich || overlapRatio(curr.visibleCardKeys, prev.visibleCardKeys) < 0.5)
        ) {
            val matchedAnchor = prev.visibleCardAnchors.firstOrNull { anchor ->
                proposal.nodeId != null && proposal.nodeId in anchor.nodeIds
            } ?: lastProposalPoint?.let { (x, y) ->
                prev.visibleCardAnchors.firstOrNull { anchor -> anchor.bounds.contains(x, y) }
            }
            val isExplicitStoreCard = matchedAnchor != null && matchedAnchor.key.startsWith("store:")
            if (lastOpenedFromResultsPoint != null && !isExplicitStoreCard) {
                return
            }
            lastResultsCards = prev.visibleCardKeys
            lastOpenedFromResultsPoint = lastProposalPoint
            lastOpenedFromResultsCardKey = matchedAnchor?.key
            inStoreSearchCycles = 0
            lastInStoreSearchPoint = null
        }
    }

    private fun computeDiffAndUpdateCounters(
        prev: UiSemanticSnapshot,
        curr: UiSemanticSnapshot,
        proposal: ActionProposal,
        sameApp: Boolean,
        prevWasRich: Boolean,
        currIsRich: Boolean,
        returnDetail: String?,
    ): UiStateReceipt {
        return when (proposal.actionKind) {
            ActionKind.SWIPE -> handleSwipeDiff(prev, curr, proposal)
            ActionKind.TAP, ActionKind.LONG_PRESS, ActionKind.SUBMIT ->
                handleClickDiff(prev, curr, proposal, sameApp, prevWasRich, currIsRich, returnDetail)
            else -> {
                resetStallCounters()
                UiStateReceipt(
                    diffType = UiActionDiffType.PAGE_TRANSITION,
                    detail = returnDetail,
                    seenCardsCount = seenCardBuffer.size,
                    loopGuardStatus = null,
                    loopGuardRule = null,
                )
            }
        }
    }

    private fun handleSwipeDiff(
        prev: UiSemanticSnapshot,
        curr: UiSemanticSnapshot,
        proposal: ActionProposal,
    ): UiStateReceipt {
        val direction = inferSwipeDirection(proposal)
        val listVisible = curr.visibleCardKeys.isNotEmpty()
        consecutiveBrowseSwipes = if (listVisible) consecutiveBrowseSwipes + 1 else 0
        val newCards = curr.visibleCardKeys.count { it !in seenCardBuffer }
        val overlap = overlapRatio(prev.visibleCardKeys, curr.visibleCardKeys)
        val sameVisible = newCards == 0 && listVisible &&
            (curr.surfaceFingerprint == prev.surfaceFingerprint || curr.visibleCardKeys == prev.visibleCardKeys ||
                overlap >= 0.85)

        val diffType: UiActionDiffType
        val detail: String?
        when {
            sameVisible -> {
                diffType = UiActionDiffType.SCROLL_BOUNDARY
                detail = direction?.let { "dir=$it" }
                consecutiveScrollBoundary++
                consecutiveSwipesWithoutProgress++
            }
            newCards > 0 || curr.visibleCardKeys.isEmpty() -> {
                diffType = if (newCards > 0) UiActionDiffType.SCROLL_NEW_ITEMS else UiActionDiffType.PAGE_TRANSITION
                detail = if (newCards > 0) "added=$newCards" else null
                consecutiveScrollBoundary = 0
                consecutiveSwipesWithoutProgress = 0
            }
            else -> {
                diffType = UiActionDiffType.SCROLL_REVISITED
                detail = direction?.let { "dir=$it" }
                consecutiveScrollBoundary = 0
                consecutiveSwipesWithoutProgress++
            }
        }
        consecutiveClickNoEffect = 0
        lastClickTarget = null
        lastClickPoint = null

        val oppositeDirection = lastSwipeDirection != null && direction != null && lastSwipeDirection != direction
        if (direction != null) lastSwipeDirection = direction

        val triggerGuard: Pair<LoopGuardStatus, String>? = when {
            diffType == UiActionDiffType.SCROLL_REVISITED ||
                consecutiveScrollBoundary >= 2 ||
                (oppositeDirection && newCards == 0 && curr.visibleCardKeys.isNotEmpty()) -> {
                LoopGuardStatus.OSCILLATION_DETECTED to RULE_NO_SCROLL
            }
            consecutiveSwipesWithoutProgress >= 3 || consecutiveBrowseSwipes >= 3 -> {
                LoopGuardStatus.BLIND_SCROLL_LIMIT to RULE_NO_SCROLL
            }
            else -> null
        }
        activeLoopGuard = triggerGuard

        return UiStateReceipt(
            diffType = diffType,
            detail = listOfNotNull(detail, "ineffective_swipes=$consecutiveSwipesWithoutProgress",
                "browse_swipes=$consecutiveBrowseSwipes").joinToString(";"),
            seenCardsCount = seenCardBuffer.size,
            loopGuardStatus = triggerGuard?.first,
            loopGuardRule = triggerGuard?.second,
        )
    }

    private fun handleClickDiff(
        prev: UiSemanticSnapshot,
        curr: UiSemanticSnapshot,
        proposal: ActionProposal,
        sameApp: Boolean,
        prevWasRich: Boolean,
        currIsRich: Boolean,
        returnDetail: String?,
    ): UiStateReceipt {
        consecutiveBrowseSwipes = 0
        consecutiveSwipesWithoutProgress = 0
        consecutiveScrollBoundary = 0
        lastSwipeDirection = null
        val hasFooterBoth = prev.footerSignature.isNotEmpty() && curr.footerSignature.isNotEmpty()
        val amountChanged = hasFooterBoth &&
            (prev.parsedCartAmount != null || curr.parsedCartAmount != null) &&
            prev.parsedCartAmount != curr.parsedCartAmount
        val countChanged = hasFooterBoth &&
            (prev.parsedCartCount != null || curr.parsedCartCount != null) &&
            prev.parsedCartCount != curr.parsedCartCount

        if (amountChanged || countChanged) {
            deadClicksBySurface.clear()
            inStoreSearchCycles = 0
            lastInStoreSearchPoint = null
            resetStallCounters()
            resetBackPingPongState()
            val detail = if (amountChanged) {
                "amt:${formatNum(prev.parsedCartAmount)}->${formatNum(curr.parsedCartAmount)}"
            } else {
                "cnt:${prev.parsedCartCount ?: 0}->${curr.parsedCartCount ?: 0}"
            }
            return UiStateReceipt(
                diffType = UiActionDiffType.CART_UPDATED,
                detail = detail,
                seenCardsCount = seenCardBuffer.size,
                loopGuardStatus = null,
                loopGuardRule = null,
            )
        }

        val clickPoint = lastProposalPoint
        val businessTarget = clickPoint?.let { (x, y) ->
            prev.businessState?.controls?.firstOrNull { it.contains(x, y) }
        }
        val sameOrderingState = prev.businessState?.fingerprint != null &&
            prev.businessState.fingerprint == curr.businessState?.fingerprint &&
            prev.layoutType == curr.layoutType &&
            prev.visibleCardKeys == curr.visibleCardKeys &&
            prev.searchInput == curr.searchInput
        val sameBusinessState = (businessTarget != null && prev.businessState?.fingerprint == curr.businessState?.fingerprint) ||
            sameOrderingState
        val surfaceAdvanced = prev.overlayDetected != curr.overlayDetected ||
            prev.selectedCategory != curr.selectedCategory ||
            prev.searchInput != curr.searchInput ||
            (!sameBusinessState && (prev.layoutType != curr.layoutType ||
                curr.visibleCardKeys != prev.visibleCardKeys || curr.surfaceFingerprint != prev.surfaceFingerprint))

        if (surfaceAdvanced) {
            if (returnDetail == null) {
                maybeRememberOpenedResultsCard(sameApp, prevWasRich, currIsRich, prev, curr, proposal)
            }
            resetStallCounters()
            val priorDead = deadClicksBySurface[surfaceMemoryKey(curr)].orEmpty().map(DeadClick::label).distinct()
            val priorDeadDetail = if (priorDead.isNotEmpty()) {
                reopenedStuckSurface = true
                "prior_dead_taps=${priorDead.joinToString("|")};do_NOT_retry_prior_dead_taps"
            } else null
            return UiStateReceipt(
                diffType = UiActionDiffType.MODAL_OR_PAGE_OPENED,
                detail = listOfNotNull(returnDetail, priorDeadDetail).joinToString(";").ifEmpty { null },
                seenCardsCount = seenCardBuffer.size,
                loopGuardStatus = null,
                loopGuardRule = null,
            )
        }

        val deadList = recordDeadClick(curr, proposal.nodeId, clickPoint, businessTarget?.toString())
        val clickTarget = businessTarget?.toString() ?: proposal.nodeId ?: clickPoint?.toString()
        val sameTarget = clickTarget == lastClickTarget ||
            (clickPoint != null && lastClickPoint != null &&
                pointsAreNear(clickPoint.first, clickPoint.second, lastClickPoint!!.first, lastClickPoint!!.second))
        consecutiveClickNoEffect = if (sameTarget) consecutiveClickNoEffect + 1 else 1
        lastClickTarget = clickTarget
        lastClickPoint = clickPoint
        val orderingLoop = recordIneffectiveOrderingClick(clickPoint, prev, curr)
        val guard = if (orderingLoop) {
            LoopGuardStatus.CLICK_NO_EFFECT_LOOP to RULE_ORDERING_CTA_LOOP
        } else if (consecutiveClickNoEffect >= 2) {
            val rule = if (lastTapWasTopHeader) RULE_HEADER_CLICK_NO_EFFECT else RULE_CLICK_NO_EFFECT
            LoopGuardStatus.CLICK_NO_EFFECT_LOOP to rule
        } else {
            null
        }
        activeLoopGuard = guard
        val detail = if (orderingLoop) {
            orderingLoopDetail(prev)
        } else {
            val deadLabels = deadList.map(DeadClick::label).distinct()
            val editableOpenHint = if (curr.searchInput && clickPoint != null && clickPoint.second <= effectiveViewportHeightPx() / 4) {
                "editable_search_already_open=true;use_TYPE_TEXT_directly"
            } else null
            listOfNotNull(
                "repeats=$consecutiveClickNoEffect",
                if (deadLabels.isNotEmpty()) "dead_taps=${deadLabels.joinToString("|")}" else null,
                editableOpenHint,
            ).joinToString(";")
        }
        return UiStateReceipt(
            diffType = if (orderingLoop) UiActionDiffType.ORDERING_CTA_LOOP else UiActionDiffType.CLICK_NO_EFFECT,
            detail = detail,
            seenCardsCount = seenCardBuffer.size,
            loopGuardStatus = guard?.first,
            loopGuardRule = guard?.second,
        )
    }

    private fun recordIneffectiveOrderingClick(
        point: Pair<Int, Int>?,
        prev: UiSemanticSnapshot,
        curr: UiSemanticSnapshot,
    ): Boolean {
        val businessFingerprint = prev.businessState?.fingerprint
        if (point == null || businessFingerprint == null || businessFingerprint != curr.businessState?.fingerprint) {
            ineffectiveOrderingClickPoints.clear()
            ineffectiveOrderingBusinessFingerprint = null
            return false
        }
        if (ineffectiveOrderingBusinessFingerprint != businessFingerprint) {
            ineffectiveOrderingClickPoints.clear()
            ineffectiveOrderingBusinessFingerprint = businessFingerprint
        }
        if (ineffectiveOrderingClickPoints.size == ORDERING_CTA_LOOP_WINDOW) ineffectiveOrderingClickPoints.removeFirst()
        ineffectiveOrderingClickPoints.addLast("${point.first},${point.second}")
        if (ineffectiveOrderingClickPoints.size < ORDERING_CTA_LOOP_MIN_STEPS) return false
        val uniqueTargets = ineffectiveOrderingClickPoints.distinct().size
        return uniqueTargets in 2..3 && ineffectiveOrderingClickPoints.size > uniqueTargets
    }

    private fun orderingLoopDetail(snapshot: UiSemanticSnapshot): String {
        val points = ineffectiveOrderingClickPoints.distinct().joinToString("|")
        val missingRequired = snapshot.skuOverlay?.groups?.any { it.suspectedUnselected } == true
        val clue = if (missingRequired) "required_group_unselected" else "check_required_options_or_confirm_cta"
        return "ineffective_regions=$points;business_state_unchanged=true;$clue;try_select_required_option_confirm_or_scroll_overlay"
    }

    private fun resetBrowseState() {
        seenCardBuffer.clear()
        resetStallCounters()
    }

    private fun resetBackPingPongState() {
        backCountSinceProgress = 0
        searchReturnCards = emptyList()
        lastBackFromRichSurfaceTurn = -100
    }

    private fun resetStallCounters() {
        consecutiveSwipesWithoutProgress = 0
        consecutiveBrowseSwipes = 0
        consecutiveScrollBoundary = 0
        consecutiveClickNoEffect = 0
        lastClickTarget = null
        lastClickPoint = null
        ineffectiveOrderingClickPoints.clear()
        ineffectiveOrderingBusinessFingerprint = null
        lastSwipeDirection = null
        activeLoopGuard = null
    }

    private fun surfaceMemoryKey(snapshot: UiSemanticSnapshot): String =
        snapshot.businessState?.fingerprint?.let { "biz:$it" } ?: "fp:${snapshot.packageName}:${snapshot.surfaceFingerprint}"

    private fun recordDeadClick(
        snapshot: UiSemanticSnapshot,
        nodeId: String?,
        point: Pair<Int, Int>?,
        businessTarget: String?,
    ): List<DeadClick> {
        val key = surfaceMemoryKey(snapshot)
        val existing = deadClicksBySurface.remove(key) ?: mutableListOf()
        val match = existing.firstOrNull { it.matches(nodeId, point, businessTarget) }
        if (match != null) {
            match.failCount++
        } else {
            if (existing.size >= MAX_DEAD_CLICKS_PER_SURFACE) existing.removeAt(0)
            existing += DeadClick(nodeId, point?.first, point?.second, businessTarget, failCount = 1)
        }
        deadClicksBySurface[key] = existing
        while (deadClicksBySurface.size > MAX_DEAD_CLICK_SURFACES) {
            val oldest = deadClicksBySurface.entries.firstOrNull()?.key ?: break
            deadClicksBySurface.remove(oldest)
        }
        return existing
    }

    private fun findKnownDeadClick(
        snapshot: UiSemanticSnapshot,
        nodeId: String?,
        point: Pair<Int, Int>?,
        businessTarget: String?,
    ): DeadClick? = deadClicksBySurface[surfaceMemoryKey(snapshot)]?.firstOrNull {
        it.matches(nodeId, point, businessTarget)
    }

    private fun isKnownDeadClick(surface: ObservedSurface, nodeId: String?, point: Pair<Int, Int>?): Boolean {
        val curr = buildSnapshot(surface)
        return synchronized(lock) {
            findKnownDeadClick(curr, nodeId, point, businessTarget = null) != null
        }
    }

    private fun recordVisibleCards(keys: List<String>) {
        for (key in keys) {
            if (key.isBlank()) continue
            if (!seenCardBuffer.containsKey(key)) {
                seenCardBuffer[key] = turn
                while (seenCardBuffer.size > maxSeenCards) {
                    val oldestKey = seenCardBuffer.entries.firstOrNull()?.key ?: break
                    seenCardBuffer.remove(oldestKey)
                }
            }
        }
    }

    fun formatReceiptLine(receipt: UiStateReceipt): String = buildString {
        append("STATE_DIFF_RECEIPT {")
        append(""""last_action_diff":${StrictJsonCodec.quote(receipt.diffType.name)}""")
        receipt.detail?.let { d ->
            append(""","detail":${StrictJsonCodec.quote(d)}""")
        }
        append(""","seen_cards_count":${receipt.seenCardsCount}""")
        receipt.normalization?.let { append(""","normalization":${StrictJsonCodec.quote(it)}""") }
        if (receipt.loopGuardStatus != null && receipt.loopGuardRule != null) {
            append(""","loop_guard":{"status":${StrictJsonCodec.quote(receipt.loopGuardStatus.name)},"seen_cards_count":${receipt.seenCardsCount},"rule":${StrictJsonCodec.quote(receipt.loopGuardRule)}}""")
        }
        append('}')
    }

    fun injectReceiptIntoPrompt(prompt: String, receipt: UiStateReceipt?): String {
        if (receipt == null) return prompt
        return injectLineIntoPrompt(prompt, formatReceiptLine(receipt))
    }

    private fun injectLineIntoPrompt(prompt: String, line: String): String {
        val fenceIdx = prompt.lastIndexOf("<SURFACE_DATA_")
        if (fenceIdx < 0) {
            return "$prompt\n$line"
        }
        val prefix = prompt.substring(0, fenceIdx) + line + "\n"
        val surfacePayload = prompt.substring(fenceIdx)
        val combined = prefix + surfacePayload
        val sysPrompt = CloudSlowBrainProtocol.stepSystemPrompt(prefix)
        val maxUserTokens = CloudSlowBrainProtocol.MAX_SINGLE_STEP_INPUT_TOKENS -
            CloudSlowBrainProtocol.estimateInputTokens(sysPrompt) -
            CloudSlowBrainProtocol.estimateInputTokens(CloudSlowBrainProtocol.LENGTH_RETRY_HINT)
        if (CloudSlowBrainProtocol.estimateInputTokens(combined) <= maxUserTokens) {
            return combined
        }
        val compressedPayload = CloudSlowBrainProtocol.compressSurfacePayloadForBudget(
            payload = surfacePayload,
            remainingTokenBudget = null,
            prefixTokens = CloudSlowBrainProtocol.estimateInputTokens(prefix),
            maxSingleStepInputTokens = maxUserTokens,
        )
        return prefix + compressedPayload
    }

    internal fun normalizeProposal(surface: ObservedSurface, response: BrainResponse): BrainResponse {
        val proposal = response.proposal
        if (response.done || (proposal.actionKind != ActionKind.TYPE_TEXT && proposal.actionKind != ActionKind.TAP) ||
            CloudSlowBrainProtocol.extractClarification(response) != null ||
            surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED ||
            surface.coverageIncomplete || proposal.captureId != surface.captureId ||
            proposal.expectedSurfaceFingerprint != surface.surfaceFingerprint
        ) return response
        val target = proposal.nodeId?.let(surface::nodeById) ?: return response
        if (!safeNode(target)) return response

        val clickTarget = when (proposal.actionKind) {
            ActionKind.TYPE_TEXT -> {
                if (target.editable) return response
                if (target.clickable) target else enclosingSearchControl(surface, target) ?: return response
            }
            ActionKind.TAP -> {
                val x = proposal.xPx ?: return response
                val y = proposal.yPx ?: return response
                if (target.bounds.contains(x, y) || unsafeHit(surface, x, y)) return response
                target
            }
            else -> return response
        }
        val (x, y) = viewportCenter(surface, clickTarget.bounds) ?: return response
        if (unsafeHit(surface, x, y) || (clickTarget !== target && hasNestedControl(surface, clickTarget, x, y))) {
            return response
        }
        if (proposal.actionKind == ActionKind.TYPE_TEXT && isKnownDeadClick(surface, clickTarget.nodeId, x to y)) {
            return response
        }
        val corrected = proposal.copy(
            actionKind = ActionKind.TAP,
            nodeId = clickTarget.nodeId,
            xPx = x,
            yPx = y,
            text = if (proposal.actionKind == ActionKind.TYPE_TEXT) null else proposal.text,
        )
        if (DeceptiveBillingGuard.evaluate(surface, corrected, strictPolicy = true) != null) return response
        return response.copy(proposal = corrected)
    }

    private fun enclosingSearchControl(surface: ObservedSurface, target: PrunedNode): PrunedNode? {
        if (target.text.isNullOrBlank() && target.contentDescription.isNullOrBlank()) return null
        val bounds = target.bounds
        val searchCue = labels(target).any(SEARCH_LABEL::containsMatchIn)
        val topSearch = UiCardClusterer.clusterPrunedNodes(
            surface.nodes, surface.viewportWidthPx, surface.viewportHeightPx,
        ).inStoreSearchNodeId
        val enclosing = surface.nodes.filter { node ->
            val outer = node.bounds
            outer != bounds && outer.left <= bounds.left && outer.right >= bounds.right &&
                outer.top <= bounds.top && outer.bottom >= bounds.bottom &&
                outer.height <= surface.viewportHeightPx / 8 && outer.width >= surface.viewportWidthPx / 3 &&
                node.clickable && !node.editable && !node.scrollable && surface.nodeById(node.nodeId) != null &&
                (searchCue || node.nodeId == topSearch || labels(node).any(SEARCH_LABEL::containsMatchIn))
        }.sortedBy { it.bounds.width.toLong() * it.bounds.height }
        val nearest = enclosing.firstOrNull()?.takeIf(::safeNode) ?: return null
        if (enclosing.drop(1).any { other ->
                !safeNode(other) || other.bounds == nearest.bounds ||
                    !other.bounds.contains(nearest.bounds.left, nearest.bounds.top) ||
                    !other.bounds.contains(nearest.bounds.right - 1, nearest.bounds.bottom - 1)
            }
        ) return null
        return nearest
    }

    private fun labels(node: PrunedNode): List<String> =
        listOfNotNull(node.text, node.contentDescription).map(MultilingualSafetyTerms::normalize)

    private fun safeNode(node: PrunedNode): Boolean =
        node.enabled && !node.sensitive && node.bounds.width > 0 && node.bounds.height > 0 &&
            labels(node).none { label ->
                DeceptiveBillingGuard.isCheckoutLabel(label) || FinancialActionRisk.requiresApproval(label) ||
                    DESTRUCTIVE_OR_EXIT_TERMS.containsMatchIn(label) || BILLING_OR_PAYMENT_TERMS.containsMatchIn(label) ||
                    MultilingualSafetyTerms.credential.containsMatchIn(label) ||
                    MultilingualSafetyTerms.financeField.containsMatchIn(label)
            }

    private fun unsafeHit(surface: ObservedSurface, x: Int, y: Int): Boolean =
        (surface.nodes.asSequence() + surface.localRiskNodes.asSequence()).any { node ->
            node.bounds.contains(x, y) && !safeNode(node)
        }

    private fun hasNestedControl(surface: ObservedSurface, target: PrunedNode, x: Int, y: Int): Boolean =
        (surface.nodes.asSequence() + surface.localRiskNodes.asSequence()).any { node ->
            (node.clickable || node.checkable || node.editable) && node.nodeId != target.nodeId &&
                node.bounds.contains(x, y) &&
                target.bounds.contains(node.bounds.left, node.bounds.top) &&
                target.bounds.contains(node.bounds.right - 1, node.bounds.bottom - 1)
        }

    private fun viewportCenter(surface: ObservedSurface, bounds: RectPx): Pair<Int, Int>? {
        val left = maxOf(bounds.left, 0)
        val top = maxOf(bounds.top, 0)
        val right = minOf(bounds.right, surface.viewportWidthPx)
        val bottom = minOf(bounds.bottom, surface.viewportHeightPx)
        if (right <= left || bottom <= top) return null
        return left + (right - left) / 2 to top + (bottom - top) / 2
    }

    private fun resolveDeadClickCandidate(
        surface: ObservedSurface,
        raw: BrainResponse,
        normalized: BrainResponse,
    ): Triple<String?, Pair<Int, Int>?, String?>? {
        if (normalized.done ||
            CloudSlowBrainProtocol.extractClarification(normalized) != null ||
            surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED
        ) return null
        val proposal = normalized.proposal
        if (proposal.actionKind == ActionKind.TAP || proposal.actionKind == ActionKind.LONG_PRESS || proposal.actionKind == ActionKind.SUBMIT) {
            val targetNode = proposal.nodeId?.let(surface::nodeById)
            val point = proposal.gestureStart(targetNode?.bounds)
            return Triple(proposal.nodeId, point, null)
        }
        val rawProposal = raw.proposal
        if (rawProposal.actionKind == ActionKind.TYPE_TEXT) {
            val target = rawProposal.nodeId?.let(surface::nodeById) ?: return null
            if (target.editable || !safeNode(target)) return null
            val clickTarget = if (target.clickable) target else enclosingSearchControl(surface, target) ?: return null
            val center = viewportCenter(surface, clickTarget.bounds) ?: return null
            return Triple(clickTarget.nodeId, center, null)
        }
        return null
    }

    private data class DeadTapBlockInfo(
        val dead: DeadClick,
        val allDeadLabels: List<String>,
        val curr: UiSemanticSnapshot,
        val switchTarget: Boolean,
        val checkedStoreCardId: String? = null,
    )

    private fun blockedDeadClickFor(
        surface: ObservedSurface,
        raw: BrainResponse,
        normalized: BrainResponse,
    ): DeadTapBlockInfo? {
        val (nodeId, point, _) = resolveDeadClickCandidate(surface, raw, normalized) ?: return null
        val curr = buildSnapshot(surface)
        val businessTarget = point?.let { (x, y) ->
            curr.businessState?.controls?.firstOrNull { it.contains(x, y) }?.toString()
        }
        return synchronized(lock) {
            val key = surfaceMemoryKey(curr)
            val entries = deadClicksBySurface[key]
            val dead = entries?.firstOrNull { it.matches(nodeId, point, businessTarget) }
            val shouldBlock = dead != null && (dead.failCount >= 2 ||
                (dead.failCount >= 1 && (switchTargetTurnActive || lastNormalizationWasSearchNoEffect || reopenedStuckSurface)))
            if (shouldBlock) {
                return@synchronized DeadTapBlockInfo(
                    dead = dead!!,
                    allDeadLabels = entries!!.map(DeadClick::label).distinct(),
                    curr = curr,
                    switchTarget = switchTargetTurnActive,
                )
            }
            if (curr.visibleCardAnchors.size >= 2 && !curr.overlayDetected && rejectedStoreCardKeys.isNotEmpty()) {
                val checkedAnchor = curr.visibleCardAnchors.firstOrNull { anchor ->
                    anchor.key in rejectedStoreCardKeys &&
                        ((nodeId != null && nodeId in anchor.nodeIds) ||
                            (point != null && anchor.bounds.contains(point.first, point.second)))
                }
                if (checkedAnchor != null) {
                    val allCheckedIds = curr.visibleCardAnchors
                        .filter { it.key in rejectedStoreCardKeys }
                        .map { it.cardId }
                        .distinct()
                    return@synchronized DeadTapBlockInfo(
                        dead = DeadClick(nodeId, point?.first, point?.second, checkedAnchor.cardId, failCount = 2),
                        allDeadLabels = allCheckedIds,
                        curr = curr,
                        switchTarget = false,
                        checkedStoreCardId = checkedAnchor.cardId,
                    )
                }
            }
            null
        }
    }

    private fun formatDeadTapBlockedLine(block: DeadTapBlockInfo): String {
        val isEmptyEditableSearch = block.curr.searchInput && block.curr.visibleCardKeys.size < 2
        val guidance = when {
            block.checkedStoreCardId != null ->
                "card ${block.checkedStoreCardId} was already checked and rejected; choose a different unchecked store card or SWIPE down to browse more stores"
            block.switchTarget -> "execute BACK to leave current store and search/select another store or item"
            lastOpenedFromResultsPoint != null && inStoreSearchCycles >= MAX_IN_STORE_SEARCH_CYCLES && !block.curr.searchInput ->
                "execute BACK to leave current store and choose another store on search results; do NOT repeat in-store search"
            isEmptyEditableSearch -> "editable search field is already visible; use TYPE_TEXT directly on the editable node"
            else -> "choose a different clickable control, scroll, or BACK; do NOT tap the blocked coordinate again"
        }
        return "DEAD_TAP_BLOCKED {\"blocked\":${StrictJsonCodec.quote(block.dead.label())}," +
            "\"dead_taps\":${StrictJsonCodec.quote(block.allDeadLabels.joinToString("|"))}," +
            "\"rule\":${StrictJsonCodec.quote(guidance)}}"
    }

    private fun deadTapAskUser(switchTarget: Boolean, editableSearchOpen: Boolean): StallAndBlockerGuard.AskUser =
        when {
            switchTarget -> StallAndBlockerGuard.AskUser(
                reason = StallAndBlockerGuard.Reason.UNCHANGED_SURFACE,
                question = "当前店铺页顶部区域点击无效，无法直接重搜。请手动点返回上一页或重进搜索后继续。",
                shortfallYuan = null,
                options = listOf("我手动返回后继续", "结束任务"),
            )
            editableSearchOpen -> StallAndBlockerGuard.AskUser(
                reason = StallAndBlockerGuard.Reason.UNCHANGED_SURFACE,
                question = "搜索输入框已打开但反复点击未输入关键词。请确认搜索内容或手动输入后继续。",
                shortfallYuan = null,
                options = listOf("我手动输入后继续", "换个商品或店家", "结束任务"),
            )
            else -> StallAndBlockerGuard.AskUser(
                reason = StallAndBlockerGuard.Reason.UNCHANGED_SURFACE,
                question = "连续点击无效区域后仍未能推进页面或加购，请手动点选目标或返回后继续。",
                shortfallYuan = null,
                options = listOf("我来手动点一下", "换个商品或店家", "结束任务"),
            )
        }

    private fun isUiBackTap(surface: ObservedSurface, targetNode: PrunedNode?, point: Pair<Int, Int>?): Boolean {
        if (targetNode != null && labels(targetNode).any(BACK_LABEL::containsMatchIn)) return true
        if (point == null) return false
        return point.first <= surface.viewportWidthPx / 6 && point.second <= surface.viewportHeightPx / 6
    }

    private fun isTopHeaderTap(
        surface: ObservedSurface,
        targetNode: PrunedNode?,
        point: Pair<Int, Int>?,
        uiBack: Boolean,
    ): Boolean {
        if (uiBack) return false
        if (point != null && point.second <= surface.viewportHeightPx / 6) return true
        return targetNode != null && labels(targetNode).any(SEARCH_LABEL::containsMatchIn) &&
            point != null && point.second <= surface.viewportHeightPx / 4
    }

    fun wrapBackend(delegate: SlowBrainBackend): SlowBrainBackend = WrappedBackend(delegate)

    private inner class WrappedBackend(
        private val delegate: SlowBrainBackend,
    ) : EffortAwareSlowBrainBackend {
        override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
            val receipt = onBeforeSlowBrain(surface)
            val enrichedPrompt = injectReceiptIntoPrompt(prompt, receipt)
            val raw = delegate.invoke(surface, enrichedPrompt, deadlineNanos)
            val normalized = normalizeProposal(surface, raw)

            var finalRaw = raw
            var finalNormalized = normalized
            val block = blockedDeadClickFor(surface, raw, normalized)
            if (block != null) {
                val remainingNanos = deadlineNanos - System.nanoTime()
                val mayReplan = !block.switchTarget && block.dead.failCount < DEAD_CLICK_CLARIFICATION_THRESHOLD &&
                    remainingNanos > DEAD_TAP_REPLAN_SAFETY_MARGIN_NANOS
                if (!mayReplan) {
                    val isEmptyEditableSearch = block.curr.searchInput && block.curr.visibleCardKeys.size < 2
                    return Mode1StallPlanner.clarificationResponse(
                        deadTapAskUser(block.switchTarget, isEmptyEditableSearch),
                        surface,
                        deadlineNanos,
                    ).copy(usage = raw.usage)
                }

                val replanPrompt = injectLineIntoPrompt(enrichedPrompt, formatDeadTapBlockedLine(block))
                val replanRaw = delegate.invoke(surface, replanPrompt, deadlineNanos)
                val replanNormalized = normalizeProposal(surface, replanRaw)
                val combinedUsage = TokenUsage(
                    promptTokens = sumNullableTokens(raw.usage.promptTokens, replanRaw.usage.promptTokens),
                    completionTokens = sumNullableTokens(raw.usage.completionTokens, replanRaw.usage.completionTokens),
                )
                if (blockedDeadClickFor(surface, replanRaw, replanNormalized) == null) {
                    finalRaw = replanRaw
                    finalNormalized = replanNormalized.copy(usage = combinedUsage)
                } else {
                    val isEmptyEditableSearch = block.curr.searchInput && block.curr.visibleCardKeys.size < 2
                    return Mode1StallPlanner.clarificationResponse(
                        deadTapAskUser(block.switchTarget, isEmptyEditableSearch),
                        surface,
                        deadlineNanos,
                    ).copy(usage = combinedUsage)
                }
            }

            synchronized(lock) {
                if (!finalNormalized.done && CloudSlowBrainProtocol.extractClarification(finalNormalized) == null) {
                    lastNormalizationKind = if (finalNormalized === finalRaw) null else when (finalRaw.proposal.actionKind) {
                        ActionKind.TYPE_TEXT -> NormalizationKind.SEARCH_OPEN_TAP
                        else -> NormalizationKind.TAP_CENTERED
                    }
                    val targetNode = finalNormalized.proposal.nodeId?.let(surface::nodeById)
                    val point = finalNormalized.proposal.gestureStart(targetNode?.bounds)
                    val uiBack = finalNormalized.proposal.actionKind == ActionKind.TAP &&
                        isUiBackTap(surface, targetNode, point)
                    lastTapWasUiBack = uiBack
                    lastTapWasTopHeader = finalNormalized.proposal.actionKind == ActionKind.TAP &&
                        isTopHeaderTap(surface, targetNode, point, uiBack)
                    lastProposal = finalNormalized.proposal
                    lastProposalPoint = point
                    lastProposedExecuted = !requireExecutionConfirmation
                }
            }
            return finalNormalized
        }

        override fun withReasoningEffort(effort: ReasoningEffort): SlowBrainBackend {
            val routed = (delegate as? EffortAwareSlowBrainBackend)?.withReasoningEffort(effort) ?: delegate
            return if (routed === delegate) this else wrapBackend(routed)
        }
    }

    companion object {
        internal const val DEFAULT_MAX_SEEN_CARDS = 30
        internal const val DEFAULT_VIEWPORT_HEIGHT_PX = 1920
        private const val ORDERING_CTA_LOOP_WINDOW = 6
        private const val ORDERING_CTA_LOOP_MIN_STEPS = 4
        private const val DEAD_CLICK_RADIUS_PX = 36
        private const val DEAD_CLICK_CLARIFICATION_THRESHOLD = 3
        private const val DEAD_TAP_REPLAN_SAFETY_MARGIN_NANOS = 15_000_000_000L
        private const val MAX_IN_STORE_SEARCH_CYCLES = 2
        private const val MAX_DEAD_CLICK_SURFACES = 6
        private const val MAX_DEAD_CLICKS_PER_SURFACE = 8
        private const val MAX_REJECTED_STORE_CARDS = 20
        internal const val RULE_LEAVE_UNSUITABLE_STORE =
            "当前门店已多次店内搜索或查看规格但仍未加购，禁止继续重搜或反复打开规格弹窗。请立刻执行 BACK 退出当前门店，返回外层搜索结果页选择下一家满足起送的门店。"
        internal const val RULE_NO_SCROLL =
            "禁止继续滚动。请立刻从当前 cards 中选择第一个符合预算的项执行点击，或改用 shortcuts.in_store_search / shortcuts.categories；若确无合适项，直接结束并说明原因。"
        internal const val RULE_CLICK_NO_EFFECT =
            "连续点击未产生页面或购物车变化。请换选其他卡片按钮、使用 shortcuts.categories/in_store_search，或核对是否漏选必选规格；切勿重复点击无效区域。"
        internal const val RULE_HEADER_CLICK_NO_EFFECT =
            "顶部搜索或标题栏点击无效，禁止再次点击该位置；若要换店或换商品，请优先执行 BACK 返回结果页，或改选其他可见控件。"
        internal const val RULE_ORDERING_CTA_LOOP =
            "购物或规格页多个区域点击后业务状态仍未变化。已点击区域见 STATE_DIFF_RECEIPT，请检查未选必选项，优先点选必选项、点击底部确认按钮或滚动弹层，禁止继续盲点已试过的区域。"
        internal const val RULE_NO_BACK_PING_PONG =
            "禁止继续按 BACK 返回重搜。你刚从结果页返回后又重新进入了结果页，请直接从当前 cards 或列表点击非广告店铺/商品项，或下滑查看更多结果，切勿再次按 BACK。"

        private val SEARCH_LABEL = Regex("搜索|搜本店|店内搜|search", RegexOption.IGNORE_CASE)
        private val BACK_LABEL = Regex("""^(?:返回|上一页|back)$""", RegexOption.IGNORE_CASE)
        private fun pointsAreNear(ax: Int, ay: Int, bx: Int, by: Int): Boolean {
            val dx = ax - bx
            val dy = ay - by
            return dx * dx + dy * dy <= DEAD_CLICK_RADIUS_PX * DEAD_CLICK_RADIUS_PX
        }

        private fun sumNullableTokens(a: Long?, b: Long?): Long? =
            if (a == null && b == null) null else (a ?: 0L) + (b ?: 0L)
        private val BILLING_OR_PAYMENT_TERMS = Regex(
            "账单|付款|支付|收银台|免密|自动续费|先用后付|搭售|延保|运费险|默认勾选|billing|payment|pay later|auto[- ]?renew",
            RegexOption.IGNORE_CASE,
        )
        private val DESTRUCTIVE_OR_EXIT_TERMS = Regex(
            """删除|清空|退出|注销|取消订单|卸载|解绑|停用|清除|\b(?:delete|clear|logout|sign\s*out|uninstall|cancel\s*order)\b""",
            RegexOption.IGNORE_CASE,
        )

        private fun inferSwipeDirection(proposal: ActionProposal): String? {
            val startY = proposal.yPx ?: return null
            val endY = proposal.metadata["endYPx"]?.toIntOrNull() ?: return null
            return when {
                endY < startY -> "UP"
                endY > startY -> "DOWN"
                else -> null
            }
        }

        private fun overlapRatio(a: List<String>, b: List<String>): Double {
            if (a.isEmpty() || b.isEmpty()) return 0.0
            val setA = a.toSet()
            val common = b.count { it in setA }
            return common.toDouble() / maxOf(a.size, b.size).toDouble()
        }

        private fun formatNum(value: Double?): String {
            if (value == null) return "0"
            val rounded = (value * 100.0).toLong()
            return if (rounded % 100L == 0L) (rounded / 100L).toString()
            else if (rounded % 10L == 0L) "${rounded / 100L}.${(rounded / 10L) % 10L}"
            else "${rounded / 100L}.${(rounded % 100L).toString().padStart(2, '0')}"
        }
    }
}
