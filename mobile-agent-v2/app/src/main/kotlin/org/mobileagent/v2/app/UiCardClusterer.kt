package org.mobileagent.v2.app

import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import java.util.IdentityHashMap
import kotlin.math.abs

internal enum class UiLayoutMode {
    SPLIT_LIST,
    DUAL_GRID,
    SINGLE_LIST,
    GENERIC,
}

internal enum class UiCardActionType {
    ADD,
    SPEC,
    OPEN,
}

internal data class UiCategoryShortcut(
    val name: String,
    val nodeId: String,
    val selected: Boolean,
)

internal data class UiCardAction(
    val type: UiCardActionType,
    val nodeId: String,
)

internal data class UiCardPreviewItem(
    val title: String?,
    val price: Double?,
)

internal data class UiCard(
    val id: String,
    val title: String,
    val price: Double?,
    val tags: List<String>,
    val action: UiCardAction?,
    val openNodeId: String?,
    val status: String?,
    val bounds: RectPx,
    val isStore: Boolean = false,
    val minimumOrder: Double? = null,
    val deliveryFee: Double? = null,
    val titleNodeId: String? = null,
    val previews: List<UiCardPreviewItem> = emptyList(),
)

internal data class UiFooterSummary(
    val cartSummary: String?,
    val checkoutNodeId: String?,
    val cartNodeId: String?,
    val parsedAmount: Double?,
    val parsedItemCount: Int?,
)

internal data class UiExtraControl(
    val label: String,
    val nodeId: String,
    val role: String,
)

internal data class UiOverlayAction(
    val label: String,
    val nodeId: String,
    val centerX: Int,
    val centerY: Int,
)

internal data class UiSkuOption(
    val label: String,
    val nodeId: String,
    val selected: Boolean,
)

internal data class UiSkuGroup(
    val label: String,
    val required: Boolean,
    val suspectedUnselected: Boolean,
    val options: List<UiSkuOption>,
)

internal data class UiSkuOverlaySummary(
    val groups: List<UiSkuGroup>,
    val mainCta: UiOverlayAction?,
    val closeButton: UiOverlayAction?,
)

internal data class UiClusterResult(
    val layout: UiLayoutMode,
    val overlayDetected: Boolean,
    val inStoreSearchNodeId: String?,
    val backNodeId: String?,
    val categories: List<UiCategoryShortcut>,
    val cards: List<UiCard>,
    val footer: UiFooterSummary?,
    val extraControls: List<UiExtraControl>,
    val skuOverlay: UiSkuOverlaySummary? = null,
) {
    val isEffectiveListPage: Boolean
        get() = !overlayDetected && cards.size >= 2
}

/**
 * Pure Kotlin two-stage UI geometric card clusterer.
 *
 * - Stage 1 ([selectPriorityNodesForPruning]): runs BEFORE the 128-node crop in [AccessibilityTreePruner]
 *   on the full tree (preserving parent-child LCA structure) so atomic cards, safety/billing nodes,
 *   categories, and the bottom cart bar survive pruning intact.
 * - Stage 2 ([clusterPrunedNodes] + [formatFencedCardPayload]): runs AFTER [DehydrationFirewall] PII
 *   redaction on the sanitized [PrunedNode] list, emitting compact line-delimited JSON inside
 *   `<SURFACE_DATA_nonce>...</SURFACE_DATA_nonce>` while passing through exact string nodeIds (`"n24"`).
 */
internal object UiCardClusterer {

    private data class FlatNode(
        val index: Int,
        val nodeId: String,
        val label: String,
        val text: String?,
        val contentDescription: String?,
        val semanticRole: String?,
        val bounds: RectPx,
        val clickable: Boolean,
        val editable: Boolean,
        val sensitive: Boolean,
        val enabled: Boolean,
        val checkable: Boolean,
        val checked: Boolean,
        val selected: Boolean,
        val scrollable: Boolean,
        val depth: Int,
        val parentIndex: Int,
        val childIndices: MutableList<Int> = mutableListOf(),
        val rawNode: AccessibilityTreePruner.Node? = null,
    ) {
        val centerX: Int get() = bounds.left + bounds.width / 2
        val centerY: Int get() = bounds.top + bounds.height / 2
        val area: Long get() = bounds.width.toLong() * bounds.height.toLong()
        val isVisibleArea: Boolean get() = bounds.width > 0 && bounds.height > 0
    }

    private data class CardBuildResult(
        val card: UiCard,
        val contributingIndices: Set<Int>,
    )

    private data class CardAnchor(
        val anchorTop: Int,
        val anchorBottom: Int,
        val priceNode: FlatNode?,
        val actionNode: FlatNode?,
    ) {
        val centerY: Int
            get() = when {
                priceNode != null && actionNode != null -> (priceNode.centerY + actionNode.centerY) / 2
                actionNode != null -> actionNode.centerY
                priceNode != null -> priceNode.centerY
                else -> (anchorTop + anchorBottom) / 2
            }
    }

    fun selectPriorityNodesForPruning(
        root: AccessibilityTreePruner.Node,
        maxDepth: Int,
        maxNodes: Int,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
    ): IdentityHashMap<AccessibilityTreePruner.Node, Boolean>? {
        if (viewportWidthPx <= 0 || viewportHeightPx <= 0 || maxNodes < 16) return null
        val flat = flattenRawTree(root, maxDepth, viewportWidthPx, viewportHeightPx)
        if (flat.size <= maxNodes) return null

        val clustered = analyzeFlatNodes(flat, viewportWidthPx, viewportHeightPx, collectContributing = true)
        if (clustered.result.overlayDetected) {
            return selectOverlayPriorityNodes(flat, maxNodes, viewportWidthPx, viewportHeightPx)
        }
        if (!clustered.result.isEffectiveListPage) return null

        val selected = IdentityHashMap<AccessibilityTreePruner.Node, Boolean>()
        fun tryAdd(nodeIndex: Int): Boolean {
            val raw = flat.getOrNull(nodeIndex)?.rawNode ?: return false
            if (selected.containsKey(raw)) return true
            if (selected.size >= maxNodes) return false
            selected[raw] = true
            return true
        }

        // Priority 1: Safety, billing, password, and checkable controls (never drop deceptive billing cues).
        for (n in flat) {
            val raw = n.rawNode ?: continue
            if (n.sensitive || n.checkable || n.checked || DeceptiveBillingGuard.retainForBilling(raw)) {
                tryAdd(n.index)
            }
        }

        // Priority 2: Popup dismiss, top search/back/sort controls, and extra controls.
        for (n in flat) {
            if (n.isVisibleArea && n.label.isNotEmpty() && POPUP_DISMISS_REGEX.matches(n.label)) {
                tryAdd(n.index)
            }
        }
        clustered.topControlIndices.forEach(::tryAdd)
        clustered.extraControlIndices.forEach(::tryAdd)

        // Priority 3: Bottom persistent cart / checkout footer or homepage bottom navigation bar.
        clustered.footerIndices.forEach(::tryAdd)
        val bottomCutoff = (viewportHeightPx * 82) / 100
        val structuralNavTabs = findStructuralBottomNavTabs(flat, viewportWidthPx, viewportHeightPx)
        val structuralNavTabSet = structuralNavTabs.mapTo(HashSet()) { it.index }
        for (n in flat) {
            if (!n.isVisibleArea || n.bounds.top < bottomCutoff) continue
            val isLabeledBottomNav = n.label.isNotEmpty() &&
                AccessibilityTreePruner.HOMEPAGE_BOTTOM_NAV_LABELS.matches(n.label.trim())
            val isInsideNavTab = n.label.isNotEmpty() &&
                structuralNavTabs.any { tab -> tab.bounds.contains(n.centerX, n.centerY) }
            if (n.index in structuralNavTabSet || isLabeledBottomNav || isInsideNavTab) {
                tryAdd(n.index)
            }
        }

        // Priority 4: Left category rail (for SPLIT_LIST).
        clustered.categoryIndices.forEach(::tryAdd)

        // Priority 5: Atomic complete cards (top to bottom). Stop before emitting a partial broken card.
        for (cardIndices in clustered.cardNodeGroups) {
            val needed = cardIndices.count { idx ->
                val raw = flat.getOrNull(idx)?.rawNode
                raw != null && !selected.containsKey(raw)
            }
            if (needed == 0) continue
            if (selected.size + needed > maxNodes) break
            cardIndices.forEach(::tryAdd)
        }

        // Priority 6A: Fill remaining budget with visible labeled nodes first so store menus
        // retain product titles, prices, and badges instead of unlabeled clickable wrappers.
        if (selected.size < maxNodes) {
            for (n in flat) {
                if (selected.size >= maxNodes) break
                if (n.isVisibleArea && n.label.isNotEmpty()) {
                    tryAdd(n.index)
                }
            }
        }
        // Priority 6B: Fill any remaining budget with interactive nodes in deterministic pre-order.
        if (selected.size < maxNodes) {
            for (n in flat) {
                if (selected.size >= maxNodes) break
                if (n.isVisibleArea && (n.clickable || n.editable || n.scrollable)) {
                    tryAdd(n.index)
                }
            }
        }

        return selected.takeIf { it.isNotEmpty() }
    }

    private fun selectOverlayPriorityNodes(
        flat: List<FlatNode>,
        maxNodes: Int,
        width: Int,
        height: Int,
    ): IdentityHashMap<AccessibilityTreePruner.Node, Boolean>? {
        val selected = IdentityHashMap<AccessibilityTreePruner.Node, Boolean>()
        fun tryAdd(nodeIndex: Int): Boolean {
            val raw = flat.getOrNull(nodeIndex)?.rawNode ?: return false
            if (selected.containsKey(raw)) return true
            if (selected.size >= maxNodes) return false
            selected[raw] = true
            return true
        }

        // Priority 1: Safety, billing, password, and checkable/checked controls.
        for (n in flat) {
            val raw = n.rawNode ?: continue
            if (n.sensitive || n.checkable || n.checked || DeceptiveBillingGuard.retainForBilling(raw)) {
                tryAdd(n.index)
            }
        }

        // Priority 2: Foreground overlay (cart drawer / SKU sheet / checkout modal / sort dropdown) mounted late in the tree.
        var lateModalOverlay = false
        var lateOverlayStartIdx = -1
        val dropdownBackdrop = findDropdownMenuOverlay(flat, width, height)
        if (dropdownBackdrop != null) {
            dropdownBackdrop.rows.forEach { row ->
                tryAdd(row.index)
                for (n in flat) {
                    if (n.isVisibleArea && n.label.isNotEmpty() && containsBounds(row.bounds, n.bounds)) {
                        tryAdd(n.index)
                    }
                }
            }
            tryAdd(dropdownBackdrop.backdrop.index)
        }
        val firstAnchorIdx = flat.firstOrNull {
            it.isVisibleArea && it.label.isNotEmpty() && OVERLAY_PRIORITY_CUE_REGEX.containsMatchIn(it.label)
        }?.index
        if (firstAnchorIdx != null) {
            var overlayStartIdx: Int = firstAnchorIdx
            while (flat[overlayStartIdx].parentIndex >= 0) {
                val p = flat[flat[overlayStartIdx].parentIndex]
                if (p.bounds.top < (height * 5) / 100 || p.index <= flat.size / 4) break
                overlayStartIdx = p.index
            }
            val beforePass2Count = selected.size
            // Pass 2A: All labeled visible nodes inside/after the overlay root first.
            for (n in flat) {
                if (n.index >= overlayStartIdx && n.isVisibleArea && n.label.isNotEmpty()) {
                    tryAdd(n.index)
                }
            }
            // Pass 2B: Interactive wrappers inside/after the overlay root.
            for (n in flat) {
                if (n.index >= overlayStartIdx && n.isVisibleArea && (n.clickable || n.editable || n.scrollable)) {
                    tryAdd(n.index)
                }
            }
            if (overlayStartIdx > flat.size / 4 && selected.size - beforePass2Count >= 4) {
                lateModalOverlay = true
                lateOverlayStartIdx = overlayStartIdx
            }
        }

        // Pass 2C: Global dismiss/close controls and bottom checkout/cart controls.
        for (n in flat) {
            if (!n.isVisibleArea || n.label.isEmpty()) continue
            val isDismiss = POPUP_DISMISS_REGEX.matches(n.label) || OVERLAY_CLOSE_REGEX.matches(n.label.trim())
            val isBottomCheckout = n.bounds.top >= (height * 80) / 100 &&
                (FOOTER_CHECKOUT_REGEX.containsMatchIn(n.label) || CART_LABEL_REGEX.containsMatchIn(n.label))
            if (isDismiss || isBottomCheckout) {
                tryAdd(n.index)
            }
        }

        // Priority 3: For late-mounted modal overlays (cart drawer / SKU sheet), avoid backfilling
        // dimmed background menu cards so the overlay never gets tail-truncated by token budgets.
        if (lateModalOverlay) {
            var headerAdded = 0
            for (n in flat) {
                if (headerAdded >= 6 || selected.size >= maxNodes) break
                if (n.index < lateOverlayStartIdx && n.isVisibleArea && n.bounds.bottom <= (height * 14) / 100 && n.label.isNotEmpty()) {
                    if (tryAdd(n.index)) headerAdded++
                }
            }
        } else if (selected.size < maxNodes) {
            for (n in flat) {
                if (selected.size >= maxNodes) break
                if (n.isVisibleArea && (n.label.isNotEmpty() || n.clickable || n.editable)) {
                    tryAdd(n.index)
                }
            }
        }

        return selected.takeIf { it.isNotEmpty() }
    }

    fun clusterPrunedNodes(
        nodes: List<PrunedNode>,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
    ): UiClusterResult {
        if (nodes.isEmpty() || viewportWidthPx <= 0 || viewportHeightPx <= 0) {
            return emptyGenericResult(overlayDetected = false)
        }
        val flat = flattenPrunedNodes(nodes)
        return analyzeFlatNodes(flat, viewportWidthPx, viewportHeightPx, collectContributing = false).result
    }

    fun formatFencedCardPayload(nonce: String, result: UiClusterResult): String {
        val body = formatCompactCardJson(result)
        val escaped = body.replace("<", "&lt;").replace(">", "&gt;")
        return "<SURFACE_DATA_$nonce>$escaped</SURFACE_DATA_$nonce>"
    }

    /**
     * Fixed line order:
     *   1. layout
     *   2. shortcuts
     *   3. footer
     *   4. extra_controls
     *   5. cards (one card per line so [CloudSlowBrainProtocol.compressSurfacePayloadForBudget]
     *      only truncates tail cards under tight budgets, never dropping footer or safety controls).
     */
    internal fun formatCompactCardJson(result: UiClusterResult): String = buildString {
        appendLine("""{"layout":${q(result.layout.name)},""")

        append(""""shortcuts":{"in_store_search":${nq(result.inStoreSearchNodeId)},"back":${nq(result.backNodeId)},"categories":[""")
        result.categories.forEachIndexed { idx, cat ->
            if (idx > 0) append(',')
            append("""{"name":${q(cat.name)},"node":${q(cat.nodeId)},"selected":${cat.selected}}""")
        }
        appendLine("]},")

        result.footer?.let { footer ->
            append(""" "footer":{"cart_summary":${nq(footer.cartSummary)},"checkout_node":${nq(footer.checkoutNodeId)},"cart_node":${nq(footer.cartNodeId)}}""".trimStart())
            appendLine(",")
        }

        if (result.extraControls.isNotEmpty()) {
            append(""""extra_controls":[""")
            result.extraControls.forEachIndexed { idx, ctrl ->
                if (idx > 0) append(',')
                append("""{"label":${q(ctrl.label)},"node":${q(ctrl.nodeId)},"role":${q(ctrl.role)}}""")
            }
            appendLine("],")
        }

        result.skuOverlay?.let { overlay ->
            append("\"sku_overlay\":{\"groups\":[")
            overlay.groups.forEachIndexed { groupIndex, group ->
                if (groupIndex > 0) append(',')
                append("{\"label\":${q(group.label)},\"required\":${group.required},")
                append("\"suspected_unselected\":${group.suspectedUnselected},\"options\":[")
                group.options.forEachIndexed { optionIndex, option ->
                    if (optionIndex > 0) append(',')
                    append("{\"label\":${q(option.label)},\"node\":${q(option.nodeId)},\"selected\":${option.selected}}")
                }
                append("]}")
            }
            append("],\"main_cta\":")
            appendOverlayAction(overlay.mainCta)
            append(",\"close\":")
            appendOverlayAction(overlay.closeButton)
            appendLine("},")
        }

        appendLine(""""cards":[""")
        result.cards.forEachIndexed { idx, card ->
            append("""{"id":${q(card.id)},"title":${q(card.title)}""")
            append(""","price":${card.price?.let(::formatPrice) ?: "null"}""")
            if (card.isStore) append(""","kind":"STORE"""")
            card.minimumOrder?.let { append(""","min_order":${formatPrice(it)}""") }
            card.deliveryFee?.let { append(""","delivery_fee":${formatPrice(it)}""") }
            if (card.tags.isNotEmpty()) {
                append(""","tags":[${card.tags.joinToString(",") { q(it) }}]""")
            }
            card.action?.let { act ->
                append(""","action":{"type":${q(act.type.name)},"node":${q(act.nodeId)}}""")
            }
            card.openNodeId?.let { openId ->
                append(""","open_node":${q(openId)}""")
            }
            card.status?.let { st ->
                append(""","status":${q(st)}""")
            }
            if (card.previews.isNotEmpty()) {
                append(""","previews":[""")
                card.previews.forEachIndexed { pIdx, item ->
                    if (pIdx > 0) append(',')
                    val fields = buildList {
                        item.title?.takeIf { it.isNotBlank() }?.let { add(""""t":${q(it)}""") }
                        item.price?.let { add(""""p":${formatPrice(it)}""") }
                    }
                    append('{').append(fields.joinToString(",")).append('}')
                }
                append(']')
            }
            append('}')
            if (idx < result.cards.lastIndex) append(',')
            appendLine()
        }
        append("]}")
    }

    private data class AnalyzedCluster(
        val result: UiClusterResult,
        val topControlIndices: List<Int>,
        val footerIndices: List<Int>,
        val categoryIndices: List<Int>,
        val extraControlIndices: List<Int>,
        val cardNodeGroups: List<List<Int>>,
    )

    private fun analyzeFlatNodes(
        flat: List<FlatNode>,
        width: Int,
        height: Int,
        collectContributing: Boolean,
    ): AnalyzedCluster {
        if (detectOverlay(flat, width, height)) {
            return AnalyzedCluster(
                result = emptyGenericResult(overlayDetected = true).copy(
                    skuOverlay = extractSkuOverlay(flat, width, height),
                ),
                topControlIndices = emptyList(),
                footerIndices = emptyList(),
                categoryIndices = emptyList(),
                extraControlIndices = emptyList(),
                cardNodeGroups = emptyList(),
            )
        }

        val topCutoff = (height * 16) / 100
        val bottomCutoff = (height * 84) / 100
        val assignedIndices = HashSet<Int>()

        // 1. Top function band
        val topBandNodes = flat.filter { n ->
            n.isVisibleArea &&
                n.bounds.width < (width * 96) / 100 &&
                (n.bounds.bottom <= topCutoff ||
                    (n.bounds.top <= (height * 12) / 100 && n.bounds.height <= (height * 12) / 100))
        }
        val topControlIndices = mutableListOf<Int>()
        val extraControls = mutableListOf<UiExtraControl>()
        val extraControlIndices = mutableListOf<Int>()

        val extendedSearchNodes = collectExtendedSearchCandidates(flat, topCutoff, width, height)
        val inStoreSearchNode = pickTopSearchNode(topBandNodes, extendedSearchNodes, width)
        inStoreSearchNode?.let { searchNode ->
            assignedIndices += searchNode.index
            topControlIndices += searchNode.index
            for (c in flat) {
                if (c.index == searchNode.index || !c.isVisibleArea) continue
                val insideSearch = containsBounds(searchNode.bounds, c.bounds) ||
                    searchNode.bounds.contains(c.centerX, c.centerY)
                if (insideSearch && isSearchCueNode(c)) {
                    assignedIndices += c.index
                    topControlIndices += c.index
                }
            }
        }
        val backNode = pickTopBackNode(topBandNodes, width, inStoreSearchNode?.index)
        backNode?.let {
            assignedIndices += it.index
            topControlIndices += it.index
        }
        val searchTop = inStoreSearchNode?.bounds?.top ?: topCutoff
        if (searchTop > (height * 6) / 100) {
            val addressMaxBottom = minOf(searchTop + (height * 1) / 100, (height * 22) / 100)
            val addressCandidates = flat.filter { n ->
                n.isVisibleArea &&
                    n.index !in assignedIndices &&
                    AccessibilityTreePruner.isTopDeliveryAddressCandidate(n.bounds, n.label, width, height, addressMaxBottom) &&
                    !PROMO_BANNER_REGEX.containsMatchIn(n.label) &&
                    !TOP_TAB_SORT_REGEX.containsMatchIn(n.label)
            }
            if (addressCandidates.isNotEmpty()) {
                val hintMatches = addressCandidates.filter {
                    AccessibilityTreePruner.HOMEPAGE_ADDRESS_LOCATION_HINT.containsMatchIn(it.label)
                }
                val pool = hintMatches.ifEmpty { addressCandidates }
                val maxBottom = pool.maxOf { it.bounds.bottom }
                val chosen = pool
                    .filter { maxBottom - it.bounds.bottom <= (height * 3) / 100 }
                    .sortedBy { it.bounds.left }
                    .take(2)
                for (addr in chosen) {
                    topControlIndices += addr.index
                    assignedIndices += addr.index
                    if (!addr.clickable) {
                        val wrapper = findSmallestEnclosingClickable(addr, flat, (width * 80) / 100)
                        if (wrapper != null &&
                            wrapper.index !in assignedIndices &&
                            wrapper.bounds.top >= (height * 3) / 100 &&
                            wrapper.bounds.bottom <= addressMaxBottom &&
                            wrapper.bounds.height <= (height * 8) / 100
                        ) {
                            topControlIndices += wrapper.index
                            assignedIndices += wrapper.index
                        }
                    }
                }
            }
        }
        for (n in topBandNodes) {
            if (n.index in assignedIndices) continue
            if (n.clickable && n.label.isNotEmpty() && TOP_TAB_SORT_REGEX.containsMatchIn(n.label) &&
                !PROMO_BANNER_REGEX.containsMatchIn(n.label)
            ) {
                extraControls += UiExtraControl(cleanLabel(n.label, 24), n.nodeId, if (n.selected) "tab_selected" else "tab")
                extraControlIndices += n.index
                topControlIndices += n.index
                assignedIndices += n.index
            }
        }
        topBandNodes.forEach { assignedIndices += it.index }

        // 2. Bottom persistent band (cart / checkout)
        val hasTallBodyCardCrossingBottom = flat.any { n ->
            n.isVisibleArea &&
                n.index !in assignedIndices &&
                !isFullScreenContainer(n, width, height) &&
                n.bounds.height > (height * 18) / 100 &&
                n.bounds.top < bottomCutoff &&
                n.bounds.bottom > bottomCutoff + (height * 4) / 100
        }
        val bottomBandNodes = flat.filter { n ->
            n.isVisibleArea &&
                n.index !in assignedIndices &&
                n.bounds.top >= bottomCutoff &&
                n.bounds.height <= (height * 18) / 100
        }
        val footerIndices = mutableListOf<Int>()
        val footer = extractFooter(bottomBandNodes, width, footerIndices, strictCartCueOnly = hasTallBodyCardCrossingBottom)
        if (footer != null) {
            bottomBandNodes.forEach { assignedIndices += it.index }
        }

        // Preserve popup dismiss, mid-screen sort tabs, & safety/billing/checkable controls outside cards
        val sortTabIndices = HashSet<Int>()
        for (n in flat) {
            if (!n.isVisibleArea || n.index in assignedIndices) continue
            val isPopupDismiss = n.clickable && n.label.isNotEmpty() && n.label.length <= 16 && POPUP_DISMISS_REGEX.matches(n.label)
            val isBillingOrCheckable = n.checkable || n.checked ||
                (n.rawNode != null && DeceptiveBillingGuard.retainForBilling(n.rawNode))
            val isMidSortTab = n.label.isNotEmpty() &&
                n.bounds.width <= (width * 42) / 100 &&
                n.bounds.height <= (height * 9) / 100 &&
                MID_SORT_TAB_REGEX.matches(n.label.trim()) &&
                !PROMO_BANNER_REGEX.containsMatchIn(n.label) &&
                (n.clickable || findSmallestEnclosingClickable(n, flat, (width * 42) / 100) != null)
            if (isPopupDismiss) {
                extraControls += UiExtraControl(cleanLabel(n.label, 16), n.nodeId, "dismiss")
                extraControlIndices += n.index
            } else if (isBillingOrCheckable && n.label.isNotEmpty()) {
                extraControls += UiExtraControl(cleanLabel(n.label, 32), n.nodeId, if (n.checked) "checked_option" else "option")
                extraControlIndices += n.index
            } else if (isMidSortTab) {
                val clickTarget = if (n.clickable) n else findSmallestEnclosingClickable(n, flat, (width * 42) / 100)
                if (clickTarget != null && clickTarget.bounds.height <= (height * 10) / 100) {
                    extraControls += UiExtraControl(cleanLabel(n.label, 24), clickTarget.nodeId, if (n.selected || clickTarget.selected) "tab_selected" else "tab")
                    extraControlIndices += clickTarget.index
                    sortTabIndices += n.index
                    sortTabIndices += clickTarget.index
                }
            }
        }
        assignedIndices += sortTabIndices

        // 3. Body region nodes (between top band and footer, excluding full-screen wrappers)
        val unfilteredBody = flat.filter { n ->
            n.isVisibleArea &&
                n.index !in assignedIndices &&
                !isFullScreenContainer(n, width, height) &&
                n.centerY > topCutoff &&
                (footer == null || n.centerY < bottomCutoff)
        }

        val previews = nestedCardPreviews(unfilteredBody, flat, width, height)
        val previewIndices = previews.values.flatMapTo(HashSet()) { it.members }
        val bodyNodes = unfilteredBody.filterNot { it.index in previewIndices }

        // 4. Determine body layout mode: SPLIT_LIST vs DUAL_GRID vs SINGLE_LIST
        val leftRailMaxX = (width * 32) / 100
        val rightColMinX = (width * 22) / 100
        val categoryIndices = mutableListOf<Int>()
        val categories = mutableListOf<UiCategoryShortcut>()

        val splitCheck = detectSplitList(bodyNodes, flat, width, height, leftRailMaxX, rightColMinX)
        val layoutMode: UiLayoutMode
        val cardBuildResults: List<CardBuildResult>

        if (splitCheck != null) {
            layoutMode = UiLayoutMode.SPLIT_LIST
            categories += splitCheck.categories
            categoryIndices += splitCheck.categoryIndices
            val rightNodes = bodyNodes.filter { n ->
                n.index !in splitCheck.leftRailAllIndices &&
                    n.centerX >= splitCheck.contentLeftBound &&
                    n.bounds.right >= (width * 45) / 100
            }
            cardBuildResults = clusterColumn(
                columnNodes = rightNodes,
                allFlat = flat,
                colLeft = splitCheck.contentLeftBound,
                colRight = width,
                colTop = topCutoff,
                colBottom = if (footer != null) bottomCutoff else height,
                viewportHeight = height,
                collectContributing = collectContributing,
            )
        } else if (detectDualGrid(bodyNodes, width, height)) {
            layoutMode = UiLayoutMode.DUAL_GRID
            val midX = width / 2
            val leftCol = bodyNodes.filter { n ->
                n.centerX < midX && n.bounds.right <= (width * 56) / 100
            }
            val rightCol = bodyNodes.filter { n ->
                n.centerX >= midX && n.bounds.left >= (width * 44) / 100
            }
            val leftCards = clusterColumn(
                columnNodes = leftCol,
                allFlat = flat,
                colLeft = 0,
                colRight = (width * 54) / 100,
                colTop = topCutoff,
                colBottom = if (footer != null) bottomCutoff else height,
                viewportHeight = height,
                collectContributing = collectContributing,
            )
            val rightCards = clusterColumn(
                columnNodes = rightCol,
                allFlat = flat,
                colLeft = (width * 46) / 100,
                colRight = width,
                colTop = topCutoff,
                colBottom = if (footer != null) bottomCutoff else height,
                viewportHeight = height,
                collectContributing = collectContributing,
            )
            cardBuildResults = (leftCards + rightCards).sortedWith(
                compareBy<CardBuildResult> { it.card.bounds.top }.thenBy { it.card.bounds.left },
            )
        } else {
            layoutMode = UiLayoutMode.SINGLE_LIST
            cardBuildResults = clusterColumn(
                columnNodes = bodyNodes,
                allFlat = flat,
                colLeft = 0,
                colRight = width,
                colTop = topCutoff,
                colBottom = if (footer != null) bottomCutoff else height,
                viewportHeight = height,
                collectContributing = collectContributing,
                previews = previews,
            )
        }

        val finalCards = cardBuildResults.mapIndexed { idx, built ->
            built.card.copy(id = "c${idx + 1}")
        }
        val isSearchGuideScreen = inStoreSearchNode != null &&
            (inStoreSearchNode.editable || inStoreSearchNode.semanticRole == "edit_text") &&
            finalCards.none { it.isStore || it.action != null } &&
            (flat.any { it.isVisibleArea && SEARCH_GUIDE_MARKER_REGEX.containsMatchIn(it.label) } ||
                finalCards.none { it.price != null })
        val effectiveCards = if (isSearchGuideScreen) emptyList() else finalCards
        val finalLayout = if (effectiveCards.size >= 2) layoutMode else UiLayoutMode.GENERIC
        val cardNodeGroups = if (collectContributing) {
            cardBuildResults.map { it.contributingIndices.sorted() }
        } else {
            emptyList()
        }

        return AnalyzedCluster(
            result = UiClusterResult(
                layout = finalLayout,
                overlayDetected = false,
                inStoreSearchNodeId = inStoreSearchNode?.nodeId,
                backNodeId = backNode?.nodeId,
                categories = categories,
                cards = effectiveCards,
                footer = footer,
                extraControls = extraControls.distinctBy { it.nodeId }.take(8),
            ),
            topControlIndices = topControlIndices.distinct(),
            footerIndices = footerIndices.distinct(),
            categoryIndices = categoryIndices.distinct(),
            extraControlIndices = extraControlIndices.distinct(),
            cardNodeGroups = cardNodeGroups,
        )
    }

    private fun StringBuilder.appendOverlayAction(action: UiOverlayAction?) {
        if (action == null) {
            append("null")
        } else {
            append("{\"label\":${q(action.label)},\"node\":${q(action.nodeId)},")
            append("\"center\":[${action.centerX},${action.centerY}]}")
        }
    }

    private fun extractSkuOverlay(flat: List<FlatNode>, width: Int, height: Int): UiSkuOverlaySummary? {
        if (flat.none { SKU_CONFIRM_CTA_REGEX.containsMatchIn(it.label) } ||
            flat.none { SKU_REQUIRED_MARKER_REGEX.containsMatchIn(it.label) || SKU_SPEC_DIM_REGEX.containsMatchIn(it.label) }
        ) return null

        val mainCta = flat.asSequence()
            .filter { it.isVisibleArea && it.clickable && it.enabled && !it.sensitive && SKU_CONFIRM_CTA_REGEX.containsMatchIn(it.label) }
            .maxByOrNull { it.centerY }
            ?.let(::overlayAction)
        val closeButton = flat.asSequence()
            .filter { node ->
                node.isVisibleArea && node.clickable && node.enabled && !node.sensitive &&
                    (OVERLAY_CLOSE_REGEX.matches(node.label.trim()) ||
                        (node.centerY < height / 3 && (node.bounds.left < width / 6 || node.bounds.right > width * 5 / 6)))
            }
            .minByOrNull { it.centerY }
            ?.let(::overlayAction)

        val headers = flat.filter { node ->
            node.isVisibleArea && node.label.isNotBlank() && SKU_GROUP_HEADER_REGEX.containsMatchIn(node.label) &&
                !SKU_CHOICE_REGEX.matches(node.label.trim()) && !SKU_CONFIRM_CTA_REGEX.containsMatchIn(node.label)
        }.sortedBy { it.centerY }
        val choices = flat.filter { node ->
            node.isVisibleArea && node.enabled && !node.sensitive && node.label.isNotBlank() && node.label.length <= 18 &&
                (node.clickable || node.checkable || node.checked || node.selected) &&
                !SKU_CONFIRM_CTA_REGEX.containsMatchIn(node.label) && !OVERLAY_CLOSE_REGEX.matches(node.label.trim()) &&
                !SKU_GROUP_HEADER_REGEX.containsMatchIn(node.label)
        }.sortedBy { it.centerY }

        val groups = if (headers.isEmpty()) {
            choices.groupBy { it.centerY / 72 }.values.mapIndexed { index, row ->
                skuGroup("规格${index + 1}", emptyList(), row)
            }
        } else {
            headers.mapIndexedNotNull { index, header ->
                val bottom = headers.getOrNull(index + 1)?.centerY ?: height
                val row = choices.filter { it.centerY > header.centerY && it.centerY < bottom && it.centerY - header.centerY <= 520 }
                if (row.isEmpty()) null else skuGroup(header.label, listOf(header), row)
            }
        }
        return UiSkuOverlaySummary(groups.take(6), mainCta, closeButton)
    }

    private fun skuGroup(label: String, headers: List<FlatNode>, choices: List<FlatNode>): UiSkuGroup {
        val required = headers.any { SKU_REQUIRED_MARKER_REGEX.containsMatchIn(it.label) }
        val options = choices.distinctBy { it.nodeId }.take(5).map { node ->
            UiSkuOption(cleanLabel(node.label, 16), node.nodeId, node.selected || node.checked)
        }
        return UiSkuGroup(
            label = cleanLabel(label, 18),
            required = required,
            suspectedUnselected = required && options.isNotEmpty() && options.none(UiSkuOption::selected),
            options = options,
        )
    }

    private fun overlayAction(node: FlatNode) = UiOverlayAction(
        label = cleanLabel(node.label, 16), nodeId = node.nodeId, centerX = node.centerX, centerY = node.centerY,
    )

    private data class DropdownMenuOverlayMatch(
        val backdrop: FlatNode,
        val rows: List<FlatNode>,
    )

    private fun findDropdownMenuOverlay(flat: List<FlatNode>, width: Int, height: Int): DropdownMenuOverlayMatch? {
        if (width <= 0 || height <= 0) return null
        val minBackdropWidth = (width * 90) / 100
        val minBackdropHeight = (height * 45) / 100
        val minBackdropTop = (height * 12) / 100
        val minRowWidth = (width * 85) / 100
        val minRowHeight = (height * 3) / 100
        val maxRowHeight = (height * 9) / 100
        val maxGap = (height * 2) / 100
        val maxHeightDelta = (height * 2) / 100
        val bucketPx = maxOf(1, (height * 2) / 100)

        for (bg in flat) {
            if (!bg.isVisibleArea || !bg.clickable || bg.scrollable) continue
            if (bg.bounds.width < minBackdropWidth ||
                bg.bounds.height < minBackdropHeight ||
                bg.bounds.top < minBackdropTop
            ) {
                continue
            }
            val rawRows = flat.filter { r ->
                r.index > bg.index &&
                    r.isVisibleArea &&
                    r.clickable &&
                    !r.scrollable &&
                    containsBounds(bg.bounds, r.bounds) &&
                    r.bounds.width >= minRowWidth &&
                    r.bounds.height in minRowHeight..maxRowHeight
            }
            if (rawRows.size < 3) continue
            val dedupedRows = rawRows
                .sortedWith(compareBy<FlatNode> { it.bounds.top }.thenBy { it.index })
                .distinctBy { it.bounds.top / bucketPx }
            if (dedupedRows.size < 3) continue

            // Helper: inspect only overlay-scoped child text (never underlying background cards).
            fun rowTexts(row: FlatNode): List<String> = buildList {
                if (row.label.isNotBlank()) add(row.label.trim())
                if (row.rawNode != null) {
                    val queue = ArrayDeque<Int>()
                    row.childIndices.forEach(queue::addLast)
                    while (queue.isNotEmpty()) {
                        val child = flat.getOrNull(queue.removeFirst()) ?: continue
                        if (child.isVisibleArea && child.label.isNotBlank()) {
                            add(child.label.trim())
                        }
                        child.childIndices.forEach(queue::addLast)
                    }
                } else {
                    for (child in flat) {
                        if (child.index > bg.index &&
                            child.index != row.index &&
                            child.isVisibleArea &&
                            child.label.isNotBlank() &&
                            containsBounds(row.bounds, child.bounds)
                        ) {
                            add(child.label.trim())
                        }
                    }
                }
            }

            // Check consecutive uniform stacked rows with menu-option text (no prices/store ratings).
            val run = mutableListOf<FlatNode>()
            for (row in dedupedRows) {
                val enclosedTexts = rowTexts(row)
                val looksLikeCard = enclosedTexts.any { txt ->
                    PRICE_REGEX.containsMatchIn(txt) || STORE_RATING_TAG_REGEX.containsMatchIn(txt)
                }
                if (looksLikeCard) {
                    if (run.size >= 3) break
                    run.clear()
                    continue
                }
                if (run.isEmpty()) {
                    run += row
                } else {
                    val prev = run.last()
                    val gap = row.bounds.top - prev.bounds.bottom
                    val heightDelta = abs(row.bounds.height - prev.bounds.height)
                    if (gap in (-bucketPx)..maxGap && heightDelta <= maxHeightDelta) {
                        run += row
                    } else {
                        if (run.size >= 3) break
                        run.clear()
                        run += row
                    }
                }
            }
            if (run.size >= 3) {
                val shortLabeledCount = run.count { row ->
                    rowTexts(row).any { it.isNotEmpty() && it.length <= 24 }
                }
                if (shortLabeledCount >= 2) {
                    return DropdownMenuOverlayMatch(backdrop = bg, rows = run.toList())
                }
            }
        }
        return null
    }

    private fun detectOverlay(flat: List<FlatNode>, width: Int, height: Int): Boolean {
        var hasSkuConfirm = false
        var skuDimHits = 0
        var hasRequiredMarker = false
        var hasSelectDoneCta = false
        var hasCartDrawerHeader = false
        var hasCartClear = false
        var hasCartDetail = false
        for (n in flat) {
            if (!n.isVisibleArea || n.label.isEmpty()) continue
            if (CHECKOUT_OR_AUTH_OVERLAY_REGEX.containsMatchIn(n.label)) {
                return true
            }
            if (CART_DRAWER_HEADER_REGEX.containsMatchIn(n.label)) {
                hasCartDrawerHeader = true
            }
            if (CART_DRAWER_CLEAR_REGEX.matches(n.label.trim())) {
                hasCartClear = true
            }
            if (CART_DRAWER_DETAIL_REGEX.containsMatchIn(n.label)) {
                hasCartDetail = true
            }
            if (SKU_CONFIRM_EXACT_REGEX.matches(n.label)) {
                hasSelectDoneCta = true
                hasSkuConfirm = true
            } else if (SKU_CONFIRM_CTA_REGEX.containsMatchIn(n.label)) {
                hasSkuConfirm = true
            }
            if (SKU_REQUIRED_MARKER_REGEX.containsMatchIn(n.label)) {
                hasRequiredMarker = true
            }
            if (SKU_SPEC_DIM_REGEX.containsMatchIn(n.label)) {
                skuDimHits++
            }
        }
        if (hasCartDrawerHeader || (hasCartClear && hasCartDetail)) {
            return true
        }
        if (hasSkuConfirm && (hasRequiredMarker || (hasSelectDoneCta && skuDimHits >= 1) || skuDimHits >= 2)) {
            return true
        }
        return findDropdownMenuOverlay(flat, width, height) != null
    }

    private fun isSearchCueNode(node: FlatNode): Boolean {
        val textTrim = node.text?.trim().orEmpty()
        val descTrim = node.contentDescription?.trim().orEmpty()
        return textTrim == "搜索框" || descTrim == "搜索框" ||
            (node.label.isNotEmpty() && TOP_SEARCH_REGEX.containsMatchIn(node.label))
    }

    private fun hasEnclosedSearchCue(container: FlatNode, flat: List<FlatNode>): Boolean =
        flat.any { c ->
            c.isVisibleArea && c.index != container.index &&
                containsBounds(container.bounds, c.bounds) &&
                isSearchCueNode(c)
        }

    private fun hasSearchSibling(container: FlatNode, flat: List<FlatNode>, width: Int): Boolean =
        flat.any { s ->
            if (!s.isVisibleArea || !s.clickable || s.index == container.index) return@any false
            if (s.bounds.width >= (width * 32) / 100) return@any false
            val yOverlap = minOf(container.bounds.bottom, s.bounds.bottom) - maxOf(container.bounds.top, s.bounds.top)
            if (yOverlap <= 0) return@any false
            val trimmed = s.label.trim()
            val isSearchBtn = trimmed == "搜索" || trimmed.equals("search", ignoreCase = true) || trimmed == "搜一搜"
            isSearchBtn && (containsBounds(container.bounds, s.bounds) || s.bounds.left >= container.bounds.right - 40)
        }

    private fun findStructuralBottomNavTabs(flat: List<FlatNode>, width: Int, height: Int): List<FlatNode> {
        val bottomCutoff = (height * 82) / 100
        val maxTabHeight = (height * 12) / 100
        val minTabWidth = (width * 15) / 100
        val maxTabWidth = (width * 30) / 100
        val rowTolY = (height * 3) / 100
        val colMinGapX = (width * 12) / 100
        val candidates = flat.filter { n ->
            n.isVisibleArea && n.clickable &&
                n.bounds.top >= bottomCutoff &&
                n.bounds.height in 1..maxTabHeight &&
                n.bounds.width in minTabWidth..maxTabWidth
        }
        if (candidates.size < 3) return emptyList()
        var bestRow: List<FlatNode> = emptyList()
        for (anchor in candidates) {
            val row = candidates.filter { cand -> abs(cand.centerY - anchor.centerY) <= rowTolY }
                .sortedBy { it.bounds.left }
            val distinctCols = mutableListOf<FlatNode>()
            for (item in row) {
                if (distinctCols.none { prev -> abs(item.centerX - prev.centerX) < colMinGapX }) {
                    distinctCols += item
                }
            }
            if (distinctCols.size in 3..5 && distinctCols.size > bestRow.size) {
                val widths = distinctCols.map { it.bounds.width }
                val heights = distinctCols.map { it.bounds.height }
                val firstLeft = distinctCols.first().bounds.left
                val lastRight = distinctCols.last().bounds.right
                val isFullWidthUniformBar =
                    firstLeft <= (width * 2) / 100 &&
                        lastRight >= (width * 95) / 100 &&
                        widths.max() - widths.min() <= (width * 6) / 100 &&
                        heights.max() - heights.min() <= (height * 2) / 100 &&
                        widths.sum() >= (width * 88) / 100
                if (isFullWidthUniformBar) {
                    bestRow = distinctCols
                }
            }
        }
        return bestRow
    }

    private fun collectExtendedSearchCandidates(
        flat: List<FlatNode>,
        topCutoff: Int,
        width: Int,
        height: Int,
    ): List<FlatNode> {
        val searchMaxBottom = (height * 25) / 100
        val maxSearchHeight = (height * 12) / 100
        return flat.filter { n ->
            n.isVisibleArea &&
                n.bounds.bottom in (topCutoff + 1)..searchMaxBottom &&
                n.bounds.height in 1..maxSearchHeight &&
                n.bounds.width < (width * 96) / 100 &&
                !PRICE_REGEX.containsMatchIn(n.label) &&
                !STORE_CARD_CUE_REGEX.containsMatchIn(n.label) &&
                !PROMO_BANNER_REGEX.containsMatchIn(n.label) &&
                !TOP_TAB_SORT_REGEX.containsMatchIn(n.label) &&
                (n.editable || n.semanticRole == "edit_text" ||
                    (n.clickable && n.bounds.width >= (width * 45) / 100 &&
                        (TOP_SEARCH_REGEX.containsMatchIn(n.label) ||
                            (n.bounds.left <= (width * 12) / 100 && n.bounds.right >= (width * 85) / 100 &&
                                (n.label.isEmpty() || hasEnclosedSearchCue(n, flat) || hasSearchSibling(n, flat, width))))))
        }
    }

    private fun pickTopSearchNode(
        topNodes: List<FlatNode>,
        extendedSearchNodes: List<FlatNode>,
        width: Int,
    ): FlatNode? {
        val allCandidates = topNodes + extendedSearchNodes
        val editable = allCandidates.firstOrNull { it.editable || it.semanticRole == "edit_text" }
        if (editable != null) return editable
        val explicitSearch = allCandidates.filter { n ->
            n.clickable &&
                n.label.isNotEmpty() &&
                !PROMO_BANNER_REGEX.containsMatchIn(n.label) &&
                TOP_SEARCH_REGEX.containsMatchIn(n.label)
        }.maxByOrNull { it.bounds.width }
        if (explicitSearch != null) return explicitSearch
        return extendedSearchNodes.maxByOrNull { it.bounds.width }
            ?: topNodes.filter { n ->
                n.clickable &&
                    n.bounds.width >= (width * 32) / 100 &&
                    n.bounds.left >= (width * 8) / 100 &&
                    !PROMO_BANNER_REGEX.containsMatchIn(n.label) &&
                    !TOP_TAB_SORT_REGEX.containsMatchIn(n.label) &&
                    !TOP_LOCATION_REGEX.containsMatchIn(n.label)
            }.maxByOrNull { it.bounds.width }
    }

    private fun pickTopBackNode(topNodes: List<FlatNode>, width: Int, searchIdx: Int?): FlatNode? {
        return topNodes.firstOrNull { n ->
            n.index != searchIdx &&
                n.clickable &&
                n.bounds.right <= (width * 18) / 100 &&
                n.bounds.width <= (width * 16) / 100 &&
                (n.label.isEmpty() || TOP_BACK_REGEX.matches(n.label))
        }
    }

    private fun extractFooter(
        bottomNodes: List<FlatNode>,
        width: Int,
        footerIndicesOut: MutableList<Int>,
        strictCartCueOnly: Boolean = false,
    ): UiFooterSummary? {
        if (bottomNodes.isEmpty()) return null
        val navTabLabelHits = bottomNodes.asSequence()
            .filter { it.label.isNotEmpty() }
            .map { it.label.trim() }
            .filter { HOMEPAGE_NAV_FOOTER_GUARD_LABELS.matches(it) }
            .distinct()
            .count()
        val hasExplicitCartOrCheckoutCue = bottomNodes.any { n ->
            n.label.isNotEmpty() && FOOTER_SUMMARY_OR_CHECKOUT_REGEX.containsMatchIn(n.label)
        }
        if (navTabLabelHits >= 2 && !hasExplicitCartOrCheckoutCue) return null
        val cueRegex = if (strictCartCueOnly) FOOTER_STRICT_CART_REGEX else FOOTER_CUE_REGEX
        val hasCartCue = bottomNodes.any { n ->
            n.label.isNotEmpty() && cueRegex.containsMatchIn(n.label)
        }
        if (!hasCartCue) return null

        bottomNodes.forEach { footerIndicesOut += it.index }

        val checkoutNode = bottomNodes
            .filter { it.clickable && it.label.isNotEmpty() && FOOTER_CHECKOUT_REGEX.containsMatchIn(it.label) }
            .maxByOrNull { it.bounds.right }
            ?: bottomNodes
                .filter { it.label.isNotEmpty() && FOOTER_CHECKOUT_REGEX.containsMatchIn(it.label) }
                .firstNotNullOfOrNull { labelNode -> findSmallestEnclosingClickable(labelNode, bottomNodes, width) }

        val cartNode = bottomNodes
            .filter {
                it.clickable &&
                    it.index != checkoutNode?.index &&
                    (CART_LABEL_REGEX.containsMatchIn(it.label) ||
                        (it.bounds.left <= (width * 28) / 100 && it.bounds.width <= (width * 25) / 100))
            }
            .minByOrNull { it.bounds.left }

        val labelParts = bottomNodes
            .asSequence()
            .filter { it.label.isNotEmpty() }
            .sortedWith(compareBy<FlatNode> { it.bounds.left }.thenBy { it.bounds.top })
            .map { cleanLabel(it.label, 32) }
            .distinct()
            .toList()

        val parsedAmount = parseCartAmount(labelParts)
        val parsedCount = parseCartItemCount(labelParts)
        val summary = labelParts.joinToString(" ").take(64).takeIf { it.isNotEmpty() }

        return UiFooterSummary(
            cartSummary = summary,
            checkoutNodeId = checkoutNode?.nodeId,
            cartNodeId = cartNode?.nodeId,
            parsedAmount = parsedAmount,
            parsedItemCount = parsedCount,
        )
    }

    private data class SplitListDetection(
        val categories: List<UiCategoryShortcut>,
        val categoryIndices: List<Int>,
        val leftRailAllIndices: Set<Int>,
        val contentLeftBound: Int,
    )

    private fun detectSplitList(
        bodyNodes: List<FlatNode>,
        allFlat: List<FlatNode>,
        width: Int,
        height: Int,
        leftRailMaxX: Int,
        rightColMinX: Int,
    ): SplitListDetection? {
        val leftScrollContainer = bodyNodes.firstOrNull { n ->
            n.scrollable &&
                n.bounds.right <= leftRailMaxX &&
                n.bounds.height >= (height * 25) / 100
        }
        val railRightLimit = leftScrollContainer?.bounds?.right ?: leftRailMaxX

        val leftCandidates = bodyNodes.filter { n ->
            n.bounds.right <= railRightLimit + (width * 2) / 100 &&
                n.bounds.width <= leftRailMaxX &&
                n.bounds.height <= (height * 14) / 100
        }

        // Pair each clickable left item with its own label (or child label if raw tree)
        val categoryPairs = mutableListOf<Pair<UiCategoryShortcut, List<Int>>>()
        val leftClickable = leftCandidates.filter { it.clickable }.sortedBy { it.bounds.top }
        for (btn in leftClickable) {
            val childLabels = if (btn.rawNode != null) {
                btn.childIndices.mapNotNull { idx ->
                    allFlat.getOrNull(idx)?.takeIf { it.label.isNotEmpty() }
                }
            } else {
                leftCandidates.filter { child ->
                    child.index != btn.index &&
                        child.label.isNotEmpty() &&
                        btn.bounds.contains(child.centerX, child.centerY)
                }
            }
            val labelText = btn.label.ifEmpty {
                childLabels.joinToString(" ") { it.label }.trim()
            }
            if (labelText.isBlank() || labelText.length > 20) continue
            if (PRICE_REGEX.containsMatchIn(labelText) || ACTION_CTA_REGEX.matches(labelText)) continue
            val isSelected = btn.selected || childLabels.any { it.selected }
            val involved = buildList {
                add(btn.index)
                childLabels.forEach { add(it.index) }
            }
            categoryPairs += UiCategoryShortcut(cleanLabel(labelText, 18), btn.nodeId, isSelected) to involved
        }

        // Also support non-clickable category text items inside a left scrollable container
        val distinctCategoryRows = if (categoryPairs.size >= 2) {
            categoryPairs.distinctBy { (_, idxs) ->
                val b = flatBoundsTop(allFlat, idxs)
                b / maxOf(1, (height * 2) / 100)
            }
        } else {
            emptyList()
        }

        if (leftScrollContainer == null && distinctCategoryRows.size < 3) return null
        if (distinctCategoryRows.size < 2) return null

        val contentLeftBound = maxOf(rightColMinX, railRightLimit - (width * 2) / 100)
        val hasRightContent = bodyNodes.any { n ->
            n.centerX >= contentLeftBound &&
                n.bounds.right >= (width * 65) / 100 &&
                (isPriceNode(n) || isActionAnchorNode(n, width) || n.bounds.width >= (width * 40) / 100)
        }
        if (!hasRightContent) return null

        val leftRailAll = HashSet<Int>()
        leftScrollContainer?.let { leftRailAll += it.index }
        leftCandidates.forEach { leftRailAll += it.index }

        return SplitListDetection(
            categories = distinctCategoryRows.map { it.first },
            categoryIndices = distinctCategoryRows.flatMap { it.second } + listOfNotNull(leftScrollContainer?.index),
            leftRailAllIndices = leftRailAll,
            contentLeftBound = contentLeftBound,
        )
    }

    private fun detectDualGrid(bodyNodes: List<FlatNode>, width: Int, height: Int): Boolean {
        val midX = width / 2
        val halfMaxW = (width * 52) / 100
        val hasWideCrossingItems = bodyNodes.count { n ->
            !n.scrollable &&
                n.bounds.height <= (height * 45) / 100 &&
                n.bounds.left < (width * 38) / 100 &&
                n.bounds.right > (width * 62) / 100 &&
                n.label.isNotEmpty()
        } >= 2
        val hasWideCardContainers = bodyNodes.count { n ->
            n.clickable && !n.scrollable &&
                n.bounds.width >= (width * 75) / 100 &&
                n.bounds.height in ((height * 8) / 100)..((height * 45) / 100)
        } >= 2
        if (hasWideCrossingItems || hasWideCardContainers) return false

        val leftPriceAnchors = bodyNodes.count { n ->
            n.bounds.width <= halfMaxW &&
                n.bounds.right <= (width * 55) / 100 &&
                n.centerX < midX &&
                isPriceNode(n)
        }
        val rightPriceAnchors = bodyNodes.count { n ->
            n.bounds.width <= halfMaxW &&
                n.bounds.left >= (width * 45) / 100 &&
                n.centerX >= midX &&
                isPriceNode(n)
        }
        if (leftPriceAnchors >= 1 && rightPriceAnchors >= 1) {
            return true
        }
        val leftCards = bodyNodes.count { n ->
            n.clickable &&
                n.bounds.width in ((width * 34) / 100)..halfMaxW &&
                n.bounds.height in ((height * 10) / 100)..((height * 48) / 100) &&
                n.centerX < midX &&
                n.bounds.right <= (width * 55) / 100
        }
        val rightCards = bodyNodes.count { n ->
            n.clickable &&
                n.bounds.width in ((width * 34) / 100)..halfMaxW &&
                n.bounds.height in ((height * 10) / 100)..((height * 48) / 100) &&
                n.centerX >= midX &&
                n.bounds.left >= (width * 45) / 100
        }
        return leftCards >= 1 && rightCards >= 1
    }

    private data class NestedPreview(
        val container: Int,
        val members: Set<Int>,
        val items: List<UiCardPreviewItem> = emptyList(),
        val contributingIndices: Set<Int> = setOf(container),
    )

    private fun nestedCardPreviews(
        body: List<FlatNode>, flat: List<FlatNode>, width: Int, height: Int,
    ): Map<Int, NestedPreview> {
        val owners = body.filter {
            it.clickable && it.enabled && !it.sensitive && !it.scrollable &&
                it.bounds.width >= width * 3 / 4 && it.bounds.height in (height / 8)..(height * 48 / 100)
        }
        if (owners.isEmpty()) return emptyMap()
        val bodyIndices = body.mapTo(HashSet()) { it.index }
        val previews = mutableMapOf<Int, NestedPreview>()
        for (rail in body) {
            if (!rail.scrollable || rail.bounds.width < width / 2 || rail.bounds.width < rail.bounds.height * 2) continue
            val owner = owners.filter {
                containsBounds(it.bounds, rail.bounds) && it.bounds.top < rail.bounds.top &&
                    rail.bounds.height <= it.bounds.height * 3 / 4
            }.minByOrNull { it.area } ?: continue
            if (rail.rawNode != null && collectSubtreeMembers(owner, flat, setOf(rail.index)).none { it.index == rail.index }) continue
            val members = if (rail.rawNode != null) {
                collectSubtreeMembers(rail, flat, bodyIndices)
            } else {
                body.filter { containsBounds(rail.bounds, it.bounds) }
            }.filter { containsBounds(rail.bounds, it.bounds) }
            val tiles = members
                .filter { it.clickable && it.bounds.width <= rail.bounds.width * 2 / 3 }
                .sortedBy { it.bounds.left }
            val sideBySide = tiles.any { first ->
                tiles.any { second ->
                    first.bounds.right <= second.bounds.left &&
                        minOf(first.bounds.bottom, second.bounds.bottom) > maxOf(first.bounds.top, second.bounds.top)
                }
            }
            // Pruning may retain the rail and only part of its first tile.
            if (!sideBySide && (rail.rawNode != null || tiles.size >= 2)) continue
            val ownerNodes = if (owner.rawNode != null) {
                collectSubtreeMembers(owner, flat, bodyIndices)
            } else body.filter { containsBounds(owner.bounds, it.bounds) }
            val header = ownerNodes.filter { it.index == owner.index || it.bounds.bottom <= rail.bounds.top }
            if (pickTitleNode(header, listOf("广告", "推广", "赞助")) == null) continue
            val extractedItems = mutableListOf<UiCardPreviewItem>()
            val contrib = linkedSetOf(rail.index)
            val seenItems = LinkedHashSet<Pair<String?, Double?>>()
            for (tile in tiles) {
                if (extractedItems.size >= 3) break
                val tileMembers = members.filter { containsBounds(tile.bounds, it.bounds) }
                val titleNode = pickTitleNode(tileMembers, listOf("广告", "推广", "赞助"))
                val title = titleNode?.let { cleanTitle(it.label).take(24).takeIf(String::isNotBlank) }
                val priceNode = tileMembers.firstOrNull { n ->
                    n.label.isNotEmpty() && isPriceNode(n)
                }
                val price = extractPrimaryPrice(tileMembers)
                if (title == null && price == null) continue
                val key = title to price
                if (!seenItems.add(key)) continue
                extractedItems += UiCardPreviewItem(title = title, price = price)
                titleNode?.let { contrib += it.index }
                priceNode?.let { contrib += it.index }
            }
            val indices = members.mapTo(HashSet()) { it.index }.apply { add(rail.index) }
            val previous = previews[owner.index]
            val mergedItems = ((previous?.items.orEmpty()) + extractedItems)
                .distinctBy { it.title to it.price }
                .take(3)
            previews[owner.index] = NestedPreview(
                container = previous?.container ?: rail.index,
                members = previous?.members.orEmpty() + indices,
                items = mergedItems,
                contributingIndices = previous?.contributingIndices.orEmpty() + contrib,
            )
        }
        return previews
    }

    private fun containsBounds(outer: RectPx, inner: RectPx): Boolean =
        outer.left <= inner.left && outer.top <= inner.top && outer.right >= inner.right && outer.bottom >= inner.bottom

    private fun clusterColumn(
        columnNodes: List<FlatNode>,
        allFlat: List<FlatNode>,
        colLeft: Int,
        colRight: Int,
        colTop: Int,
        colBottom: Int,
        viewportHeight: Int,
        collectContributing: Boolean,
        previews: Map<Int, NestedPreview> = emptyMap(),
    ): List<CardBuildResult> {
        if (columnNodes.isEmpty()) return emptyList()
        val colWidth = (colRight - colLeft).coerceAtLeast(1)

        // Level 1: Container LCA clustering (preferred when clear card containers exist)
        val level1 = tryLevel1ContainerClustering(
            columnNodes = columnNodes,
            allFlat = allFlat,
            colWidth = colWidth,
            colRight = colRight,
            viewportHeight = viewportHeight,
            collectContributing = collectContributing,
            previews = previews,
        )
        if (level1.size >= 2) return level1

        // Level 2: Bottom-anchored spatial clustering (fallback for flat/Compose/Flutter trees)
        return clusterByBottomAnchors(
            columnNodes = columnNodes,
            colWidth = colWidth,
            colRight = colRight,
            colTop = colTop,
            colBottom = colBottom,
            viewportHeight = viewportHeight,
            collectContributing = collectContributing,
        )
    }

    private fun tryLevel1ContainerClustering(
        columnNodes: List<FlatNode>,
        allFlat: List<FlatNode>,
        colWidth: Int,
        colRight: Int,
        viewportHeight: Int,
        collectContributing: Boolean,
        previews: Map<Int, NestedPreview> = emptyMap(),
    ): List<CardBuildResult> {
        val minCardW = (colWidth * 60) / 100
        val minCardH = (viewportHeight * 6) / 100
        val maxCardH = (viewportHeight * 48) / 100

        // Path 1A: Raw tree scrollable parent -> direct child containers
        val hasRawTree = columnNodes.any { it.rawNode != null }
        val colNodeSet = columnNodes.mapTo(HashSet()) { it.index }
        val candidateContainers: List<FlatNode> = if (hasRawTree) {
            val scrollables = columnNodes.filter { it.scrollable && it.bounds.width >= minCardW }
            val directFromScrollable = scrollables.flatMap { sc ->
                sc.childIndices.mapNotNull { idx -> allFlat.getOrNull(idx) }
            }.filter { c ->
                c.index in colNodeSet && c.isVisibleArea &&
                    c.bounds.width >= minCardW &&
                    c.bounds.height in minCardH..maxCardH
            }
            if (directFromScrollable.size >= 2) {
                directFromScrollable
            } else {
                // Direct children of a non-scrollable list container parent with >= 2 sibling cards
                val byParent = columnNodes
                    .filter { c ->
                        c.parentIndex >= 0 &&
                            c.bounds.width >= minCardW &&
                            c.bounds.height in minCardH..maxCardH &&
                            c.childIndices.isNotEmpty()
                    }
                    .groupBy { it.parentIndex }
                byParent.values.maxByOrNull { it.size }.orEmpty()
            }
        } else {
            // Path 1B: PrunedNodes explicit card-sized containers containing product cues
            columnNodes.filter { n ->
                n.bounds.width >= minCardW &&
                    n.bounds.height in minCardH..maxCardH &&
                    (n.clickable || n.semanticRole == null)
            }
        }

        val containers = (candidateContainers + columnNodes.filter { it.index in previews }).distinct()
        if (containers.size < 2) return emptyList()

        // Keep mutually non-overlapping vertical containers (take largest when nested)
        val sorted = containers.sortedWith(
            compareByDescending<FlatNode> { it.index in previews }.thenBy { it.bounds.top }.thenByDescending { it.area },
        )
        val disjoint = mutableListOf<FlatNode>()
        for (c in sorted) {
            val overlapsExisting = disjoint.any { existing ->
                val yOverlap = minOf(existing.bounds.bottom, c.bounds.bottom) - maxOf(existing.bounds.top, c.bounds.top)
                val xOverlap = minOf(existing.bounds.right, c.bounds.right) - maxOf(existing.bounds.left, c.bounds.left)
                yOverlap > minOf(existing.bounds.height, c.bounds.height) / 3 &&
                    xOverlap > minOf(existing.bounds.width, c.bounds.width) / 3
            }
            if (!overlapsExisting) {
                disjoint += c
            }
        }
        if (disjoint.size < 2) return emptyList()

        val builtCards = mutableListOf<CardBuildResult>()
        for (container in disjoint.sortedBy { it.bounds.top }) {
            val members = if (hasRawTree) {
                collectSubtreeMembers(container, allFlat, colNodeSet)
            } else {
                columnNodes.filter { n ->
                    n.index == container.index ||
                        (if (container.index in previews) containsBounds(container.bounds, n.bounds)
                        else n.bounds.width <= container.bounds.width + 8 &&
                            container.bounds.contains(n.centerX, n.centerY))
                }
            }
            val hasText = members.any { it.label.isNotEmpty() }
            val hasClickable = members.any { it.clickable }
            val hasProductCue = members.any { isPriceNode(it) || isActionAnchorNode(it, colRight, colWidth) }
            val nestedPreview = previews[container.index]
            val hasPreview = nestedPreview != null
            val hasStoreCue = container.clickable &&
                members.count { it.label.isNotEmpty() } >= 2 &&
                members.any { STORE_CARD_CUE_REGEX.containsMatchIn(it.label) }
            val isStoreCardOnly = hasStoreCue && (hasPreview ||
                members.none { isActionAnchorNode(it, colRight, colWidth) })
            val isTopBannerBlock = container.clickable &&
                container.bounds.top <= (viewportHeight * 4) / 100 &&
                container.bounds.height >= (viewportHeight * 25) / 100 &&
                (hasText || members.count { it.clickable } >= 2)
            if (!isTopBannerBlock && (!hasText || !hasClickable || (!hasProductCue && !hasStoreCue && !hasPreview))) continue

            extractCardFromGroup(
                group = members,
                explicitContainer = container,
                colWidth = colWidth,
                colRight = colRight,
                viewportHeight = viewportHeight,
                collectContributing = collectContributing,
                isStoreSearchCard = isStoreCardOnly,
                isTopBrandAdBanner = isTopBannerBlock,
                hasNestedPreview = hasPreview,
                nestedPreview = nestedPreview,
            )?.let { card ->
                builtCards += if (collectContributing && nestedPreview != null) {
                    card.copy(contributingIndices = card.contributingIndices + nestedPreview.contributingIndices)
                } else card
            }
        }
        return if (builtCards.size >= 2) builtCards else emptyList()
    }

    private fun collectSubtreeMembers(
        rootContainer: FlatNode,
        allFlat: List<FlatNode>,
        allowedIndices: Set<Int>,
    ): List<FlatNode> {
        val result = mutableListOf<FlatNode>()
        val queue = ArrayDeque<Int>()
        queue.addLast(rootContainer.index)
        while (queue.isNotEmpty()) {
            val idx = queue.removeFirst()
            val node = allFlat.getOrNull(idx) ?: continue
            if (idx == rootContainer.index || idx in allowedIndices) {
                result += node
            }
            node.childIndices.forEach(queue::addLast)
        }
        return result
    }

    private fun clusterByBottomAnchors(
        columnNodes: List<FlatNode>,
        colWidth: Int,
        colRight: Int,
        colTop: Int,
        colBottom: Int,
        viewportHeight: Int,
        collectContributing: Boolean,
    ): List<CardBuildResult> {
        val priceAnchors = columnNodes
            .filter(::isPriceNode)
            .sortedWith(compareBy<FlatNode> { it.bounds.top }.thenBy { it.bounds.left })
        val actionAnchors = columnNodes
            .filter { isActionAnchorNode(it, colRight, colWidth) }
            .sortedWith(compareBy<FlatNode> { it.bounds.top }.thenBy { it.bounds.left })

        if (priceAnchors.isEmpty() && actionAnchors.isEmpty()) return emptyList()

        val rowTolerance = (viewportHeight * 8) / 100
        val belowTolerance = (viewportHeight * 10) / 100
        val usedActions = HashSet<Int>()
        val rawAnchors = mutableListOf<CardAnchor>()

        // Deduplicate multiple price nodes on the same card row (e.g. discounted price + strikethrough original price)
        val mergedPriceRows = mutableListOf<FlatNode>()
        for (p in priceAnchors) {
            val existingSameRow = mergedPriceRows.lastOrNull { prev ->
                abs(prev.centerY - p.centerY) <= (viewportHeight * 4) / 100
            }
            if (existingSameRow == null) {
                mergedPriceRows += p
            }
        }

        for (p in mergedPriceRows) {
            val matchingAction = actionAnchors
                .filter { a ->
                    a.index !in usedActions &&
                        (abs(a.centerY - p.centerY) <= rowTolerance ||
                            (a.centerY in p.centerY..(p.centerY + belowTolerance)))
                }
                .minByOrNull { abs(it.centerY - p.centerY) }
            if (matchingAction != null) {
                usedActions += matchingAction.index
            }
            val top = minOf(p.bounds.top, matchingAction?.bounds?.top ?: p.bounds.top)
            val bottom = maxOf(p.bounds.bottom, matchingAction?.bounds?.bottom ?: p.bounds.bottom)
            rawAnchors += CardAnchor(top, bottom, p, matchingAction)
        }

        // Remaining unpaired action buttons (e.g., item without separate price node or price combined in title)
        for (a in actionAnchors) {
            if (a.index !in usedActions) {
                val closeToExisting = rawAnchors.any { abs(it.centerY - a.centerY) <= (viewportHeight * 5) / 100 }
                if (!closeToExisting) {
                    rawAnchors += CardAnchor(a.bounds.top, a.bounds.bottom, null, a)
                }
            }
        }

        val anchors = rawAnchors.sortedBy { it.anchorBottom }
        if (anchors.size < 2) return emptyList()

        // Typical card height from adjacent bottom anchors
        val gaps = anchors.zipWithNext { a, b -> b.anchorBottom - a.anchorBottom }
            .filter { it in ((viewportHeight * 8) / 100)..((viewportHeight * 42) / 100) }
            .sorted()
        val typicalHeight = if (gaps.isNotEmpty()) gaps[gaps.size / 2] else (viewportHeight * 18) / 100
        val bottomMargin = (viewportHeight * 2) / 100

        val bands = ArrayList<IntRange>(anchors.size)
        for (i in anchors.indices) {
            val anchor = anchors[i]
            val bandBottom = if (i < anchors.lastIndex) {
                val nextTop = anchors[i + 1].anchorTop
                maxOf(anchor.anchorBottom, minOf(anchor.anchorBottom + bottomMargin, nextTop - 1))
            } else {
                maxOf(anchor.anchorBottom, colBottom)
            }
            val bandTop = if (i == 0) {
                maxOf(colTop, minOf(anchor.anchorTop, anchor.anchorBottom - typicalHeight))
            } else {
                bands[i - 1].last + 1
            }
            bands += bandTop..maxOf(bandTop, bandBottom)
        }

        // Assign column nodes to bands; keep explicit card containers only for their matching band
        val grouped = Array(anchors.size) { mutableListOf<FlatNode>() }
        for (n in columnNodes) {
            if (n.bounds.height > (viewportHeight * 48) / 100) continue
            val directBandIdx = bands.indexOfFirst { n.centerY in it }
            if (directBandIdx >= 0) {
                grouped[directBandIdx] += n
            } else if (isActionAnchorNode(n, colRight, colWidth)) {
                val nearestIdx = anchors.indices.minByOrNull { abs(anchors[it].centerY - n.centerY) }
                if (nearestIdx != null && abs(anchors[nearestIdx].centerY - n.centerY) <= (viewportHeight * 8) / 100) {
                    grouped[nearestIdx] += n
                }
            }
        }

        val results = mutableListOf<CardBuildResult>()
        for (i in anchors.indices) {
            val group = grouped[i]
            if (group.isEmpty()) continue
            val anchor = anchors[i]
            anchor.priceNode?.let { if (it !in group) group += it }
            anchor.actionNode?.let { if (it !in group) group += it }
            extractCardFromGroup(
                group = group,
                explicitContainer = null,
                colWidth = colWidth,
                colRight = colRight,
                viewportHeight = viewportHeight,
                collectContributing = collectContributing,
            )?.let { results += it }
        }
        return results
    }

    private fun extractCardFromGroup(
        group: List<FlatNode>,
        explicitContainer: FlatNode?,
        colWidth: Int,
        colRight: Int,
        viewportHeight: Int,
        collectContributing: Boolean,
        isStoreSearchCard: Boolean = false,
        isTopBrandAdBanner: Boolean = false,
        hasNestedPreview: Boolean = false,
        nestedPreview: NestedPreview? = null,
    ): CardBuildResult? {
        val cardBounds = explicitContainer?.bounds ?: computeBoundingRect(group)

        // Status detection
        val status = detectCardStatus(group)

        // Tags (keep up to 2, retaining 广告/推广/赞助 so the model skips ads)
        val tags = extractCardTags(group, isStoreSearchCard = isStoreSearchCard, isTopBrandAdBanner = isTopBrandAdBanner)

        // Price extraction (prefer non-strikethrough/non-original smaller valid selling price; fall back to min preview price)
        val previewItems = nestedPreview?.items.orEmpty()
        val price = extractPrimaryPrice(group) ?: previewItems.mapNotNull { it.price }.minOrNull()

        // Action extraction: SPEC > ADD > OPEN (store cards use OPEN rather than preview tiles)
        val actionPair = if (isStoreSearchCard || isTopBrandAdBanner || hasNestedPreview) {
            null
        } else {
            extractPrimaryAction(group, explicitContainer, colWidth, colRight, viewportHeight)
        }

        // Open node: card container or clickable title node
        val openNode = findOpenNode(group, explicitContainer, colWidth, viewportHeight, actionPair?.second)

        // Title extraction: topmost, non-noise, non-price, non-button text
        val titleNode = pickTitleNode(group, tags)
        val title = when {
            titleNode != null -> cleanTitle(titleNode.label)
            isTopBrandAdBanner -> "顶部品牌活动横幅"
            else -> return null
        }
        if (title.isBlank()) return null

        val primaryAction = actionPair?.first ?: openNode?.let { UiCardAction(UiCardActionType.OPEN, it.nodeId) }
        if (price == null && primaryAction == null && openNode == null) return null

        val contributing = if (collectContributing) {
            buildSet {
                titleNode?.let { add(it.index) }
                group.filter(::isPriceNode).forEach { add(it.index) }
                actionPair?.second?.let { add(it.index) }
                openNode?.let { add(it.index) }
                group.filter { n ->
                    n.label.isNotEmpty() &&
                        (MIN_ORDER_FEE.containsMatchIn(n.label) || MIN_ORDER_TRAILING.containsMatchIn(n.label) ||
                            DELIVERY_FEE.containsMatchIn(n.label) || FREE_DELIVERY.matches(n.label) ||
                            AD_BADGE.containsMatchIn(n.label) || STATUS_SOLD_OUT_REGEX.containsMatchIn(n.label) ||
                            STATUS_SELECTED_REGEX.containsMatchIn(n.label) ||
                            TAG_ANY_REGEX.containsMatchIn(n.label))
                }.forEach { add(it.index) }
                explicitContainer?.let { add(it.index) }
            }
        } else {
            emptySet()
        }

        val card = UiCard(
            id = "c0",
            title = title,
            price = price,
            tags = tags,
            action = primaryAction,
            openNodeId = openNode?.nodeId,
            status = status,
            bounds = cardBounds,
            isStore = isStoreSearchCard && !isTopBrandAdBanner,
            minimumOrder = group.firstNotNullOfOrNull {
                amountFrom(MIN_ORDER_FEE, it.label) ?: amountFrom(MIN_ORDER_TRAILING, it.label)
            },
            deliveryFee = group.firstNotNullOfOrNull {
                if (FREE_DELIVERY.matches(it.label)) 0.0 else amountFrom(DELIVERY_FEE, it.label)
            },
            titleNodeId = titleNode?.nodeId,
            previews = previewItems,
        )
        return CardBuildResult(card, contributing)
    }

    private fun amountFrom(pattern: Regex, label: String): Double? =
        pattern.find(label)?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it in 0.0..99_999.0 }

    private fun extractPrimaryPrice(group: List<FlatNode>): Double? {
        group.firstNotNullOfOrNull { amountFrom(PAYABLE_PRICE, it.label) }?.let { return it }
        val regularPrices = mutableListOf<Double>()
        val originalPrices = mutableListOf<Double>()
        for (n in group) {
            if (n.label.isEmpty()) continue
            if (PROMO_PRICE_NOISE_REGEX.containsMatchIn(n.label) && !MAIN_PRICE_TEXT_ONLY.matches(n.label.trim())) continue
            val isOriginal = ORIGINAL_PRICE_HINT_REGEX.containsMatchIn(n.label)
            for (match in PRICE_REGEX.findAll(n.label)) {
                val value = (match.groupValues[1].ifEmpty { match.groupValues[2] }).toDoubleOrNull() ?: continue
                if (value < 0.0 || value > 99_999.0) continue
                if (isOriginal) originalPrices += value else regularPrices += value
            }
        }
        return regularPrices.minOrNull() ?: originalPrices.minOrNull()
    }

    private fun extractPrimaryAction(
        group: List<FlatNode>,
        explicitContainer: FlatNode?,
        colWidth: Int,
        colRight: Int,
        viewportHeight: Int,
    ): Pair<UiCardAction, FlatNode>? {
        val specCandidate = group.firstOrNull { n ->
            n.clickable && n.enabled && !n.sensitive && n.label.isNotEmpty() && ACTION_SPEC_REGEX.containsMatchIn(n.label)
        } ?: group.firstOrNull { n ->
            n.label.isNotEmpty() && ACTION_SPEC_REGEX.containsMatchIn(n.label)
        }?.let { labelNode ->
            findSmallestEnclosingClickable(labelNode, group, (colWidth * 48) / 100)
        }
        if (specCandidate != null && specCandidate.enabled && !specCandidate.sensitive) {
            return UiCardAction(UiCardActionType.SPEC, specCandidate.nodeId) to specCandidate
        }

        val addCandidate = group.firstOrNull { n ->
            n.clickable && n.label.isNotEmpty() && ACTION_ADD_REGEX.matches(n.label.trim())
        } ?: group.firstOrNull { n ->
            n.label.isNotEmpty() && ACTION_ADD_REGEX.matches(n.label.trim())
        }?.let { labelNode ->
            findSmallestEnclosingClickable(labelNode, group, (colWidth * 45) / 100)
        } ?: group.filter { n ->
            n.index != explicitContainer?.index &&
                n.clickable &&
                n.label.isEmpty() &&
                n.bounds.right >= colRight - (colWidth * 22) / 100 &&
                n.bounds.width <= (colWidth * 22) / 100 &&
                n.bounds.height <= (viewportHeight * 7) / 100
        }.minByOrNull { it.area }

        if (addCandidate != null && addCandidate.enabled && !addCandidate.sensitive) {
            return UiCardAction(UiCardActionType.ADD, addCandidate.nodeId) to addCandidate
        }
        return null
    }

    private fun findOpenNode(
        group: List<FlatNode>,
        explicitContainer: FlatNode?,
        colWidth: Int,
        viewportHeight: Int,
        actionNode: FlatNode?,
    ): FlatNode? {
        if (explicitContainer != null && explicitContainer.clickable && explicitContainer.enabled &&
            !explicitContainer.sensitive
        ) return explicitContainer
        val wideClickable = group
            .filter { n ->
                n.clickable && n.enabled && !n.sensitive &&
                    n.index != actionNode?.index &&
                    n.bounds.width >= (colWidth * 45) / 100 &&
                    n.bounds.height <= (viewportHeight * 48) / 100
            }
            .maxByOrNull { it.area }
        if (wideClickable != null) return wideClickable
        return group
            .filter { n ->
                n.clickable && n.enabled && !n.sensitive &&
                    n.index != actionNode?.index &&
                    n.label.isNotEmpty() &&
                    !ACTION_CTA_REGEX.matches(n.label.trim()) &&
                    !CARD_NOISE_REGEX.containsMatchIn(n.label)
            }
            .minByOrNull { it.bounds.top }
    }

    private fun pickTitleNode(group: List<FlatNode>, tags: List<String>): FlatNode? {
        val candidates = group.filter { n ->
            if (n.label.isEmpty()) return@filter false
            val t = n.label.trim()
            if (ACTION_SPEC_REGEX.matches(t) || ACTION_ADD_REGEX.matches(t)) return@filter false
            if (MAIN_PRICE_TEXT_ONLY.matches(t)) return@filter false
            if (STATUS_SOLD_OUT_REGEX.matches(t) || STATUS_SELECTED_REGEX.matches(t)) return@filter false
            if (CARD_NOISE_REGEX.matches(t)) return@filter false
            if ((t in tags && t.length <= 4) || AD_BADGE.matches(t)) return@filter false
            cleanTitle(t).isNotEmpty()
        }
        if (candidates.isEmpty()) return null
        val minTop = candidates.minOf { it.bounds.top }
        val topBandThreshold = minTop + 40
        return candidates
            .sortedWith(
                compareBy<FlatNode> { if (it.bounds.top <= topBandThreshold) 0 else 1 }
                    .thenBy { it.bounds.top }
                    .thenByDescending { cleanTitle(it.label).length },
            )
            .firstOrNull()
    }

    private fun cleanTitle(raw: String): String {
        var text = raw.replace('\r', ' ').replace('\n', ' ').trim()
        // If a single container concatenated title + price + noise, strip trailing price/noise fragments
        text = CARD_NOISE_INLINE_REGEX.replace(text, " ").trim()
        text = TRAILING_PRICE_REGEX.replace(text, "").trim()
        return text.replace(MULTI_SPACE, " ").take(48)
    }

    private fun extractCardTags(
        group: List<FlatNode>,
        isStoreSearchCard: Boolean = false,
        isTopBrandAdBanner: Boolean = false,
    ): List<String> {
        val found = LinkedHashSet<String>()
        if (isTopBrandAdBanner || group.any { AD_BADGE.containsMatchIn(it.label) }) {
            found += "广告"
        }
        for (n in group) {
            if (n.label.isEmpty()) continue
            for (tag in PRIORITY_TAGS) {
                if (n.label.contains(tag)) {
                    found += tag
                    if (found.size >= 2) return found.toList()
                }
            }
        }
        if (isStoreSearchCard && found.size < 2) {
            for (n in group) {
                val m = STORE_RATING_TAG_REGEX.find(n.label) ?: continue
                found += m.value.replace(" ", "")
                if (found.size >= 2) break
            }
        }
        return found.toList()
    }

    private fun detectCardStatus(group: List<FlatNode>): String? {
        for (n in group) {
            if (n.label.isEmpty()) continue
            if (STATUS_SOLD_OUT_REGEX.containsMatchIn(n.label)) return "SOLD_OUT"
            val selMatch = STATUS_SELECTED_REGEX.find(n.label)
            if (selMatch != null) return "SELECTED(${selMatch.groupValues[1]})"
        }
        return null
    }

    private fun isPriceNode(node: FlatNode): Boolean {
        if (node.label.isEmpty()) return false
        if (PROMO_PRICE_NOISE_REGEX.containsMatchIn(node.label) && !MAIN_PRICE_TEXT_ONLY.matches(node.label.trim())) {
            return false
        }
        return PRICE_REGEX.containsMatchIn(node.label)
    }

    private fun isActionAnchorNode(node: FlatNode, colRight: Int, colWidth: Int = colRight): Boolean {
        if (!node.clickable && node.label.isEmpty()) return false
        if (node.label.isNotEmpty() && ACTION_CTA_REGEX.matches(node.label.trim())) return true
        return node.clickable &&
            node.label.isEmpty() &&
            node.bounds.right >= colRight - (colWidth * 20) / 100 &&
            node.bounds.width <= (colWidth * 20) / 100 &&
            node.bounds.height <= 240
    }

    private fun findSmallestEnclosingClickable(
        labelNode: FlatNode,
        candidates: List<FlatNode>,
        maxWidth: Int,
    ): FlatNode? {
        if (labelNode.clickable) return labelNode
        return candidates
            .filter { c ->
                c.clickable &&
                    c.index != labelNode.index &&
                    c.bounds.width <= maxWidth &&
                    c.bounds.contains(labelNode.centerX, labelNode.centerY)
            }
            .minByOrNull { it.area }
    }

    private fun isFullScreenContainer(node: FlatNode, width: Int, height: Int): Boolean =
        node.bounds.width >= (width * 94) / 100 && node.bounds.height >= (height * 82) / 100

    private fun computeBoundingRect(nodes: List<FlatNode>): RectPx {
        var l = Int.MAX_VALUE
        var t = Int.MAX_VALUE
        var r = 0
        var b = 0
        for (n in nodes) {
            if (!n.isVisibleArea) continue
            l = minOf(l, n.bounds.left)
            t = minOf(t, n.bounds.top)
            r = maxOf(r, n.bounds.right)
            b = maxOf(b, n.bounds.bottom)
        }
        if (l == Int.MAX_VALUE) return RectPx(0, 0, 0, 0)
        return RectPx(l, t, maxOf(l, r), maxOf(t, b))
    }

    private fun parseCartAmount(labels: List<String>): Double? {
        for (lbl in labels) {
            if (FOOTER_NON_CART_PRICE_REGEX.containsMatchIn(lbl) && !lbl.contains("合计") && !lbl.contains("已选")) {
                continue
            }
            val match = PRICE_REGEX.find(lbl) ?: continue
            val value = (match.groupValues[1].ifEmpty { match.groupValues[2] }).toDoubleOrNull()
            if (value != null) return value
        }
        return null
    }

    private fun parseCartItemCount(labels: List<String>): Int? {
        for (lbl in labels) {
            val m = STATUS_SELECTED_REGEX.find(lbl) ?: CART_COUNT_REGEX.find(lbl) ?: continue
            val count = m.groupValues[1].toIntOrNull()
            if (count != null) return count
        }
        if (labels.any { it.contains("未选购") || it.contains("空购物车") }) return 0
        return null
    }

    private fun flatBoundsTop(allFlat: List<FlatNode>, indices: List<Int>): Int =
        indices.mapNotNull { allFlat.getOrNull(it)?.bounds?.top }.minOrNull() ?: 0

    private fun flattenRawTree(
        root: AccessibilityTreePruner.Node,
        maxDepth: Int,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
    ): List<FlatNode> {
        val flat = mutableListOf<FlatNode>()
        data class Entry(val node: AccessibilityTreePruner.Node, val depth: Int, val parentIdx: Int)
        val stack = ArrayDeque<Entry>()
        stack.addLast(Entry(root, 0, -1))
        var visited = 0
        while (stack.isNotEmpty() && visited < AccessibilityTreePruner.MAX_CAPTURE_NODES) {
            val (node, depth, parentIdx) = stack.removeLast()
            visited++
            val collapsible = !node.retainInSurface ||
                AccessibilityTreePruner.isCollapsiblePassThroughContainer(node, depth)
            val thisIdx = if (!collapsible && depth <= maxDepth) {
                val idx = flat.size
                val clamped = node.bounds.clamp(viewportWidthPx, viewportHeightPx)
                val cleanText = AccessibilityTreePruner.retainedLabel(node.text)
                val cleanDesc = AccessibilityTreePruner.retainedLabel(node.contentDescription)
                val combined = sequenceOf(cleanText, cleanDesc)
                    .filterNotNull()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .joinToString(" ")
                flat += FlatNode(
                    index = idx,
                    nodeId = "n$idx",
                    label = combined,
                    text = cleanText,
                    contentDescription = cleanDesc,
                    semanticRole = node.semanticRole,
                    bounds = clamped,
                    clickable = node.clickable,
                    editable = node.editable,
                    sensitive = node.password,
                    enabled = node.enabled,
                    checkable = node.checkable || node.checked,
                    checked = node.checked,
                    selected = node.selected,
                    scrollable = node.scrollable,
                    depth = depth,
                    parentIndex = parentIdx,
                    rawNode = node,
                )
                if (parentIdx >= 0) {
                    flat[parentIdx].childIndices += idx
                }
                idx
            } else {
                parentIdx
            }
            for (child in node.children.asReversed()) {
                stack.addLast(Entry(child, depth + 1, thisIdx))
            }
        }
        return flat
    }

    private fun flattenPrunedNodes(nodes: List<PrunedNode>): List<FlatNode> =
        nodes.mapIndexed { idx, n ->
            val combined = sequenceOf(n.text, n.contentDescription)
                .filterNotNull()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString(" ")
            FlatNode(
                index = idx,
                nodeId = n.nodeId,
                label = combined,
                text = n.text,
                contentDescription = n.contentDescription,
                semanticRole = n.semanticRole,
                bounds = n.bounds,
                clickable = n.clickable,
                editable = n.editable,
                sensitive = n.sensitive,
                enabled = n.enabled,
                checkable = n.checkable,
                checked = n.checked,
                selected = n.selected,
                scrollable = n.scrollable,
                depth = 0,
                parentIndex = -1,
                rawNode = null,
            )
        }

    private fun emptyGenericResult(overlayDetected: Boolean) = UiClusterResult(
        layout = UiLayoutMode.GENERIC,
        overlayDetected = overlayDetected,
        inStoreSearchNodeId = null,
        backNodeId = null,
        categories = emptyList(),
        cards = emptyList(),
        footer = null,
        extraControls = emptyList(),
    )

    private fun cleanLabel(raw: String, maxChars: Int): String =
        raw.replace('\r', ' ').replace('\n', ' ').replace(MULTI_SPACE, " ").trim().take(maxChars)

    private fun q(value: String): String = StrictJsonCodec.quote(value.replace('\r', ' ').replace('\n', ' '))

    private fun nq(value: String?): String = if (value == null) "null" else q(value)

    private fun formatPrice(price: Double): String {
        val rounded = (price * 100.0).toLong()
        return if (rounded % 100L == 0L) (rounded / 100L).toString()
        else if (rounded % 10L == 0L) "${rounded / 100L}.${(rounded / 10L) % 10L}"
        else "${rounded / 100L}.${(rounded % 100L).toString().padStart(2, '0')}"
    }

    private val MULTI_SPACE = Regex("\\s+")
    private val PRICE_REGEX = Regex("""[¥￥]\s*(\d+(?:\.\d{1,2})?)|(\d+(?:\.\d{1,2})?)\s*元""")
    private val MAIN_PRICE_TEXT_ONLY = Regex("""^(?:[¥￥]\s*\d+(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?\s*元)$""")
    private val TRAILING_PRICE_REGEX = Regex("""\s*[¥￥]\s*\d+(?:\.\d{1,2})?.*$""")
    private val PROMO_PRICE_NOISE_REGEX = Regex("""满\s*\d+\s*减\s*\d+|满\s*\d+\s*可用|起送|配送费|包装费|立减|补贴|券后价?""")
    private val ORIGINAL_PRICE_HINT_REGEX = Regex("""原价|门市价|划线""")
    private val CARD_NOISE_REGEX = Regex(
        """^(?:月售\s*\d.*|回头率.*|好评率.*|店内第\d+名.*|门店销量第.*|满\s*\d+\s*减\s*\d.*|\d+(?:\.\d)?折.*|单点不送.*|已抢\d.*|半年售.*|近期\d+人.*|\d+人评价.*|起送.*|配送费.*|\d(?:\.\d)?\s*分|距您.*|(?:约|预计)?\d+\s*分钟)$""",
    )
    private val CARD_NOISE_INLINE_REGEX = Regex(
        """(?:月售\s*\d+(?:\.\d+)?[万千wWkK]?\+?|回头率\s*\d+%?|好评率\s*\d+%?|门店销量第\d+名?|满\s*\d+\s*减\s*\d+|单点不送|半年售\s*\d+\+?)""",
    )
    private val ACTION_SPEC_REGEX = Regex("""^(?:选规格|选口味|选套餐|多规格)$""")
    private val ACTION_ADD_REGEX = Regex("""^(?:[+＋]|加购|加入购物车|抢购|立即抢购|选购|添加)$""")
    private val ACTION_CTA_REGEX = Regex("""^(?:[+＋]|选规格|选口味|选套餐|多规格|加购|加入购物车|抢购|立即抢购|选购|添加)$""")
    private val STATUS_SOLD_OUT_REGEX = Regex("""已售罄|售罄|已抢光|暂不可售|补货中""")
    private val STATUS_SELECTED_REGEX = Regex("""已选\s*(\d+)\s*件?""")
    private val CART_COUNT_REGEX = Regex("""(\d+)\s*件""")
    private val POPUP_DISMISS_REGEX = Regex("""^(?:[×✕✖xX]|关闭弹窗|关闭广告|跳过广告|关闭|跳过|取消|暂不|以后再说|我知道了|不再提示|close|skip|dismiss)$""", RegexOption.IGNORE_CASE)
    private val TOP_SEARCH_REGEX = Regex("""搜本店|店内搜索|搜索店内|搜索|search""", RegexOption.IGNORE_CASE)
    private val SEARCH_GUIDE_MARKER_REGEX = Regex("""历史搜索|搜索历史|最近搜索|大家都在搜|猜你想搜|热门搜索|搜索发现|热搜榜""")
    private val TOP_LOCATION_REGEX = Regex("""(?:省|市|区|路|街|大道|广场|大厦|小区|送至|定位)""")
    private val TOP_BACK_REGEX = Regex("""^(?:返回|back|<)$""", RegexOption.IGNORE_CASE)
    private val TOP_TAB_SORT_REGEX = Regex("""^(?:点菜|评价|商家|综合排序|销量最高|评分最高|距离最近|起送|筛选|全部|热销|推荐).*""")
    private val MID_SORT_TAB_REGEX = Regex(
        """^(?:综合(?:排序)?[▼▾▽⌄]?|销量最高|评分最高|距离最近|起送价?最低|低起送|配送费?最低|免配送费|配送最快|速度最快|好评优先|价格最低|低价优先|人均最低|人均低到高|筛选)$"""
    )
    private val PROMO_BANNER_REGEX = Regex("""公告|满\s*\d+\s*减\s*\d+|领券|神券""")
    private val FOOTER_CUE_REGEX = Regex("""购物车|去结算|结算|选好了|未选购|起送|合计|已选\s*\d+|差.*起送|[¥￥]\s*\d+""")
    private val FOOTER_STRICT_CART_REGEX = Regex("""购物车|去结算|结算|选好了|未选购|合计|已选\s*\d+|差.*起送|空购物车""")
    private val FOOTER_SUMMARY_OR_CHECKOUT_REGEX = Regex("""去结算|结算|选好了|未选购|合计|已选\s*\d+|差.*起送|空购物车""")
    private val HOMEPAGE_NAV_FOOTER_GUARD_LABELS = Regex("""^(?:首页|外卖|闪购|神抢手|神券|订单|我的|消息|团购|超市|发现|拼好饭)(?:\s*\d+\+?)?$""")
    private val STORE_CARD_CUE_REGEX = Regex(
        """\d(?:\.\d)?\s*分|起送|配送|人评价|营业中|距您|\d+(?:\.\d+)?\s*(?:km|公里|分钟)""",
        RegexOption.IGNORE_CASE,
    )
    private val STORE_RATING_TAG_REGEX = Regex("""\d\.\d\s*分""")
    private val AD_BADGE = Regex("""广告|推广|赞助|\bsponsored\b|^ad$""", RegexOption.IGNORE_CASE)
    private const val MONEY = """[¥￥]?\s*(\d+(?:\.\d{1,2})?)(?![\d.])\s*元?"""
    private val MIN_ORDER_FEE = Regex("""(?:起送价?|最低起送)\s*[:：]?\s*$MONEY""")
    private val MIN_ORDER_TRAILING = Regex("""(?:[¥￥]\s*|(?=\d+元))$MONEY\s*起送""")
    private val FREE_DELIVERY = Regex("""免配送费|免运费|免费配送""")
    private val DELIVERY_FEE = Regex("""(?:配送费|运费)\s*[:：]?\s*$MONEY""")
    private val PAYABLE_PRICE = Regex("""(?:实付(?:价|金额)?|券后价)\s*[:：]?\s*$MONEY""")
    private val FOOTER_CHECKOUT_REGEX = Regex("""去结算|结算|选好了|去凑单|差.*起送""")
    private val FOOTER_NON_CART_PRICE_REGEX = Regex("""起送|配送|满\s*\d+|另需""")
    private val CART_LABEL_REGEX = Regex("""购物车""")

    private val SKU_CONFIRM_EXACT_REGEX = Regex("""^(?:选好了|确认选好了)$""")
    private val SKU_CONFIRM_CTA_REGEX = Regex("""选好了|加入购物车|立即购买|确定|确认|去结算""")
    private val SKU_REQUIRED_MARKER_REGEX = Regex("""必选""")
    private val SKU_SPEC_DIM_REGEX = Regex("""辣度|甜度|冰度|温度|份量|加料|杯型|糖度|请选择|已选规格|规格[:：]""")
    private val SKU_GROUP_HEADER_REGEX = Regex("""必选|规格|杯型|温度|冰度|甜度|糖度|辣度|口味|份量|包装|尺码|颜色分类|套餐|加料""")
    private val SKU_CHOICE_REGEX = Regex("""^(?:少冰|正常冰|去冰|多冰|全糖|半糖|无糖|少糖|微糖|热|常温|大杯|中杯|小杯|微辣|中辣|不辣|原味|招牌)$""")
    private val OVERLAY_CLOSE_REGEX = Regex("""^(?:关闭|取消|返回|×|✕|✖|close|dismiss)$""", RegexOption.IGNORE_CASE)
    private val CHECKOUT_OR_AUTH_OVERLAY_REGEX = Regex("""确认订单|订单确认|立即支付|确认支付|收银台|输入密码|请输入密码|支付密码|短信验证码|获取验证码|始终允许|仅在使用中允许""")
    private val CART_DRAWER_HEADER_REGEX = Regex("""已加购商品|已选商品|清空购物车|装入口袋\d*""")
    private val CART_DRAWER_CLEAR_REGEX = Regex("""^清空$""")
    private val CART_DRAWER_DETAIL_REGEX = Regex("""另需打包费|减少，已添加|增加，已添加|选用后，加购商品将自动放入""")
    private val OVERLAY_PRIORITY_CUE_REGEX = Regex("""已加购商品|已选商品|清空购物车|装入口袋\d*|^清空$|另需打包费|减少，已添加|增加，已添加|选好了|确认选好了|必选|份量|已选规格|关闭选规格|规格[:：]|辣度|甜度|冰度|温度|杯型|糖度|确认订单|订单确认|立即支付|确认支付|收银台""")

    private val PRIORITY_TAGS = listOf(
        "广告", "推广", "赞助",
        "微辣", "中辣", "特辣", "不辣", "辣",
        "招牌", "店长推荐", "热销", "单人", "双人", "套餐", "新品", "无糖", "自营", "冰", "热",
    )
    private val TAG_ANY_REGEX = Regex(PRIORITY_TAGS.joinToString("|") { Regex.escape(it) })
}
