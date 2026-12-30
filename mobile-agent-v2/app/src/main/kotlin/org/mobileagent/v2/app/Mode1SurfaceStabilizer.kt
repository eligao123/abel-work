package org.mobileagent.v2.app

import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.WindowSecurityState

internal data class Mode1WindowCapture(
    val capture: Mode1Capture,
    val windowId: Int?,
)

internal data class Mode1SurfaceChange(
    val step: Int,
    val action: ActionKind,
    val plannedSurface: ObservedSurface,
    val plannedWindowId: Int?,
    val refreshed: Mode1WindowCapture,
) {
    fun shouldSettle(): Boolean =
        plannedWindowId != null && plannedWindowId >= 0 && refreshed.matchesWindow(plannedSurface, plannedWindowId) &&
            plannedSurface.canWaitForStability() && refreshed.capture.surface.canWaitForStability()

    fun receipt(timedOut: Boolean = false): String {
        val actionLabel = when (action) {
            ActionKind.BACK -> "返回"
            ActionKind.SWIPE -> "滑动"
            ActionKind.TAP -> "点击"
            ActionKind.TYPE_TEXT -> "输入"
            else -> action.name
        }
        val nodeDelta = "${plannedSurface.nodes.size} → ${refreshed.capture.surface.nodes.size} 个节点"
        val reason = if (timedOut) "等待后页面仍未稳定" else "执行前页面发生变化"
        return "第 ${step} 步拟${actionLabel}，${reason}（${nodeDelta}），动作未执行。请在页面稳定后重试。"
    }
}

internal object Mode1SurfaceStabilizer {
    fun shouldSettleMeituanNavigation(previous: ObservedSurface?, current: Mode1WindowCapture): Boolean {
        val surface = current.capture.surface
        return surface.packageName in MEITUAN_PACKAGES && current.windowId != null && current.windowId >= 0 &&
            surface.canWaitForStability() &&
            (previous?.packageName != surface.packageName ||
                previous.surfaceFingerprint != surface.surfaceFingerprint ||
                PostActionSurfaceWaiter.isBodyPlaceholderSkeleton(surface))
    }

    fun shouldSettleMeituanNavigation(
        previous: ObservedSurface?,
        current: Mode1WindowCapture,
        lastActionKind: ActionKind?,
    ): Boolean {
        if (!shouldSettleMeituanNavigation(previous, current)) return false
        val surface = current.capture.surface
        val sameActivityNonNav = (lastActionKind == ActionKind.SWIPE || lastActionKind == ActionKind.TYPE_TEXT) &&
            previous != null &&
            previous.packageName == surface.packageName &&
            !previous.activityHint.isNullOrBlank() &&
            previous.activityHint == surface.activityHint &&
            !surface.coverageIncomplete &&
            !PostActionSurfaceWaiter.isSkeleton(previous, surface) &&
            !PostActionSurfaceWaiter.isBodyPlaceholderSkeleton(surface)
        return !sameActivityNonNav
    }

    /** Returns the latest capture, including any boundary that needs the normal window policy. */
    fun await(
        referenceSurface: ObservedSurface,
        windowId: Int?,
        read: () -> Mode1WindowCapture?,
        nowMillis: () -> Long,
        checkRunning: () -> Unit,
        sleep: (Long) -> Unit = Thread::sleep,
        onSearchFocusSettled: () -> Unit = {},
        initialSample: Mode1WindowCapture? = null,
    ): Mode1Capture? {
        // A stability check needs two complete frames. Keep the total wait bounded
        // even when reading either Meituan frame takes longer than the default wait.
        val waitMillis = if (referenceSurface.packageName in MEITUAN_PACKAGES) {
            maxOf(
                PostActionSurfaceWaiter.TOTAL_WAIT_MILLIS,
                MEITUAN_TREE_CAPTURE_BUDGET_MS * 2 + PostActionSurfaceWaiter.STABLE_MILLIS,
            )
        } else PostActionSurfaceWaiter.TOTAL_WAIT_MILLIS
        val deadline = nowMillis() + waitMillis
        var stableSample: StabilitySample? = null
        var stableSince = 0L
        if (initialSample != null) {
            val initSurface = initialSample.capture.surface
            if (!initialSample.matchesWindow(referenceSurface, windowId) || !initSurface.canWaitForStability()) {
                return initialSample.capture
            }
            if (!initSurface.coverageIncomplete && !PostActionSurfaceWaiter.isSkeleton(referenceSurface, initSurface)) {
                stableSample = StabilitySample(initSurface.surfaceFingerprint, initSurface.meituanSearchFocus())
                stableSince = nowMillis()
                val remaining = deadline - nowMillis()
                if (remaining > 0L) {
                    sleep(minOf(remaining, PostActionSurfaceWaiter.STABLE_MILLIS))
                }
            }
        }
        while (true) {
            checkRunning()
            if (nowMillis() > deadline) return null
            val sample = read()
            checkRunning()
            val sampledAt = nowMillis()
            if (sample != null) {
                val surface = sample.capture.surface
                if (!sample.matchesWindow(referenceSurface, windowId) ||
                    !surface.canWaitForStability()
                ) return sample.capture
                if (sampledAt > deadline) return null
                if (surface.coverageIncomplete || PostActionSurfaceWaiter.isSkeleton(referenceSurface, surface)) {
                    stableSample = null
                } else {
                    val focus = surface.meituanSearchFocus()
                    val previous = stableSample
                    if (previous == null || !previous.matches(surface, focus)) {
                        stableSample = StabilitySample(surface.surfaceFingerprint, focus)
                        stableSince = sampledAt
                    } else if (sampledAt - stableSince >= PostActionSurfaceWaiter.STABLE_MILLIS) {
                        if (focus != null && previous.fullFingerprint != surface.surfaceFingerprint) {
                            onSearchFocusSettled()
                        }
                        return sample.capture
                    }
                }
            } else {
                stableSample = null
            }
            val remaining = deadline - nowMillis()
            if (remaining <= 0L) return null
            sleep(minOf(remaining, PostActionSurfaceWaiter.POLL_MILLIS))
        }
    }

    private data class StabilitySample(val fullFingerprint: String, val focus: SearchFocus?) {
        fun matches(surface: ObservedSurface, currentFocus: SearchFocus?): Boolean =
            if (focus == null && currentFocus == null) {
                fullFingerprint == surface.surfaceFingerprint
            } else {
                focus == currentFocus
            }
    }

    private data class SearchFocus(
        val activity: String?,
        val viewportWidth: Int,
        val viewportHeight: Int,
        val controls: List<PrunedNode>,
    )

    /** Evaluates stability around the search field while returning the complete capture. */
    private fun ObservedSurface.meituanSearchFocus(): SearchFocus? {
        if (packageName !in MEITUAN_PACKAGES) return null
        val searchBand = viewportHeightPx / 3
        val capturedNodes = nodes + localRiskNodes
        val topControls = capturedNodes.filter { it.enabled && it.bounds.height > 0 && it.bounds.bottom <= searchBand }
        val submit = topControls.singleOrNull { it.clickable && !it.editable && it.hasLabel("搜索") }
            ?: return null
        val anchors = topControls.filter {
            it.bounds.left < submit.bounds.left && it.bounds.width > 0 &&
                it.bounds.right <= submit.bounds.right &&
                it.bounds.top < submit.bounds.bottom && submit.bounds.top < it.bounds.bottom
        }
        val fields = anchors.filter {
            (it.editable || it.clickable && it.hasLabel("搜索框")) && it.bounds.width >= viewportWidthPx / 4
        }
        val field = fields.singleOrNull() ?: if (fields.isEmpty()) {
            // Meituan also exposes Search as an icon inside a clickable search bar.
            anchors.singleOrNull {
                it.className == "android.widget.ImageView" && it.contentDescription?.trim() == "搜索框" &&
                    it.bounds.right <= submit.bounds.left && it.bounds.width <= viewportWidthPx / 8 &&
                    it.bounds.left <= viewportWidthPx / 4 && it.bounds.top >= submit.bounds.top &&
                    it.bounds.bottom <= submit.bounds.bottom
            }
        } else null
        if (field == null) return null
        val searchArea = RectPx(
            0, minOf(field.bounds.top, submit.bounds.top),
            submit.bounds.right, maxOf(field.bounds.bottom, submit.bounds.bottom),
        )
        val controls = capturedNodes.asSequence()
            .filter { it.bounds.overlaps(searchArea) }
            .map { node ->
                // Meituan rotates suggestions inside its collapsed search field.
                // Keep typed queries and labels on actionable controls verbatim.
                val suggestion = !field.editable && !node.editable && !node.clickable &&
                    node.bounds.left >= field.bounds.right && node.bounds.right <= submit.bounds.left
                node.copy(
                    nodeId = "",
                    text = node.text?.let { label ->
                        if (suggestion && AccessibilityTreePruner.isRotatingTopSearchHotword(
                                node, label, viewportWidthPx, viewportHeightPx, capturedNodes.size,
                            )
                        ) "<SEARCH_HOTWORD>" else label
                    },
                )
            }
            .toList()
        return SearchFocus(activityHint, viewportWidthPx, viewportHeightPx, controls)
    }

    private fun PrunedNode.hasLabel(label: String): Boolean =
        text?.trim() == label || contentDescription?.trim() == label

    private fun RectPx.overlaps(other: RectPx): Boolean =
        width > 0 && height > 0 && left < other.right && other.left < right &&
            top < other.bottom && other.top < bottom

    private val MEITUAN_PACKAGES = setOf("com.sankuai.meituan", "com.sankuai.meituan.takeoutnew")
}

private fun Mode1WindowCapture.matchesWindow(surface: ObservedSurface, expectedWindowId: Int?): Boolean =
    windowId == expectedWindowId && capture.surface.packageName == surface.packageName

private fun ObservedSurface.canWaitForStability(): Boolean =
    effectiveWindowSecurityState != WindowSecurityState.SUSPECTED_PROTECTED &&
        WindowVerificationPurpose.forSurface(this) == WindowVerificationPurpose.ORDINARY &&
        HumanHandoffBlockerDetector.detect(this) == null
