package org.mobileagent.v2.app

import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.WindowSecurityState

internal object PostActionSurfaceWaiter {
    const val POLL_MILLIS = 100L
    private const val CHANGE_WAIT_MILLIS = 1_000L
    const val STABLE_MILLIS = 250L
    const val TOTAL_WAIT_MILLIS = 2_200L

    fun await(
        before: ObservedSurface,
        read: () -> ObservedSurface?,
        nowMillis: () -> Long,
        checkRunning: () -> Unit,
        sleep: (Long) -> Unit,
    ): Boolean {
        val startedAt = nowMillis()
        var deadline = startedAt + CHANGE_WAIT_MILLIS
        var changed = false
        var stableSample: ObservedSurface? = null
        var stableSince = startedAt
        checkRunning()
        while (true) {
            val remaining = deadline - nowMillis()
            if (remaining <= 0L) return false
            sleep(minOf(POLL_MILLIS, remaining))
            checkRunning()
            if (nowMillis() > deadline) return false
            val current = read()
            checkRunning()
            val sampledAt = nowMillis()
            if (sampledAt > deadline) return false

            if (!changed) {
                if (current == null || current.hasSameSurfaceAs(before)) continue
                changed = true
                deadline = startedAt + TOTAL_WAIT_MILLIS
            }
            if (current == null || isSkeleton(before, current)) {
                stableSample = null
                continue
            }
            val previous = stableSample
            if (previous != null && current.hasSameSurfaceAs(previous)) {
                if (sampledAt - stableSince >= STABLE_MILLIS) return true
            } else {
                stableSample = current
                stableSince = sampledAt
            }
        }
    }

    fun isBodyPlaceholderSkeleton(surface: ObservedSurface): Boolean {
        if (surface.viewportWidthPx <= 0 || surface.viewportHeightPx <= 0) return false
        if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) return false
        if (surface.nodes.any { node ->
                listOfNotNull(node.text, node.contentDescription).any { label ->
                    label.isNotBlank() && MODAL_OR_AUTH_GUARD_TERMS.containsMatchIn(label)
                }
            }
        ) return false
        val chromeBottom = surface.viewportHeightPx / 5
        val bodyNodes = surface.nodes.filter { node ->
            val bounds = node.bounds
            val viewportWrapper = bounds.width >= surface.viewportWidthPx * 9 / 10 &&
                bounds.height >= surface.viewportHeightPx * 7 / 10
            node.enabled && bounds.width > 0 && bounds.height > 0 &&
                (bounds.top + bounds.height / 2) > chromeBottom &&
                !viewportWrapper && !node.scrollable
        }
        if (bodyNodes.size < 6) return false
        if (bodyNodes.any { it.clickable || it.editable || it.checkable || it.checked || it.sensitive }) {
            return false
        }
        return bodyNodes.none { node ->
            val text = node.text?.trim().orEmpty()
            val desc = node.contentDescription?.trim().orEmpty()
            (text.isNotEmpty() && !LOADING_LABEL.matches(text)) ||
                (desc.isNotEmpty() && !LOADING_LABEL.matches(desc))
        }
    }

    fun isSkeleton(before: ObservedSurface, current: ObservedSurface): Boolean {
        if (current.nodes.size <= 1) return true
        if (isBodyPlaceholderSkeleton(current)) return true
        if (before.packageName != current.packageName || before.nodes.size < 30 || current.nodes.size > 8) return false
        if (current.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) return false
        val chromeBottom = current.viewportHeightPx / 4
        return current.nodes.none { node ->
            val bounds = node.bounds
            val viewportWrapper = bounds.width >= current.viewportWidthPx * 9 / 10 &&
                bounds.height >= current.viewportHeightPx * 3 / 4
            val hasLabel = !node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank()
            val meaningfulBody = bounds.top + bounds.height / 2 > chromeBottom &&
                (hasLabel || node.clickable || node.checkable) &&
                !LOADING_LABEL.matches((node.text ?: node.contentDescription).orEmpty().trim())
            node.enabled && bounds.width > 0 && bounds.height > 0 &&
                (node.editable || node.sensitive || node.checkable || (!viewportWrapper && meaningfulBody))
        }
    }

    private val MODAL_OR_AUTH_GUARD_TERMS = Regex(
        """允许|拒绝|始终允许|确认订单|立即支付|确认支付|收银台|验证码|密码|我知道了|关闭|取消|确定|登录""",
    )
    private val LOADING_LABEL = Regex("加载中[.…]*|正在加载[.…]*|loading[.…]*", RegexOption.IGNORE_CASE)

    private fun ObservedSurface.hasSameSurfaceAs(other: ObservedSurface): Boolean =
        packageName == other.packageName && surfaceFingerprint == other.surfaceFingerprint
}
