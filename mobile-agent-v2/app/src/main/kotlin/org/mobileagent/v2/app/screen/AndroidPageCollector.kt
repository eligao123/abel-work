package org.mobileagent.v2.app.screen

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.GuiExecutionLease
import org.mobileagent.v2.app.InterruptibleWait
import org.mobileagent.v2.app.Mode1AccessibilityService
import org.mobileagent.v2.app.ScreenRiskInspector
import org.mobileagent.v2.app.TaskRuntime

internal fun awaitPageScrollSettle(
    active: () -> Boolean,
    stepDelayMs: Long = 100L,
    steps: Int = 6,
): Boolean {
    repeat(steps) {
        if (!InterruptibleWait.sleep(stepDelayMs, isCancelled = { !active() })) return false
        if (!active()) return false
    }
    return true
}

/** Opt-in forward scrolling is separate from the read-only capture bridge. Never scroll by coordinates. */
internal object AndroidPageCollector {
    fun collect(context: Context, current: () -> Boolean): List<ScreenRepresentation>? {
        val service = Mode1AccessibilityService.current ?: return null
        val runtime = TaskRuntime.get(context)
        val generation = EmergencyStopBus.GLOBAL.dispatchGeneration() ?: return null
        val lease = runtime.guiLease
        val token = lease.tryAcquire(GuiExecutionLease.Owner.SCREEN_STITCH, "edge-stitch") ?: return null
        try {
            val observer = service.screenObserver
            val window = observer.screenRiskWindowId() ?: return null
            fun active() = current() && service.isBound && lease.isHeld(token) && !runtime.elderCare &&
                !runtime.guiTeachingRecorder.isRecording && observer.screenRiskWindowId() == window &&
                EmergencyStopBus.GLOBAL.dispatchGeneration() === generation
            val pages = mutableListOf<ScreenRepresentation>()
            while (active() && pages.size < MultiScreenStitcher.MAX_SCREENS) {
                val read = observer.observeForRisk(::active, setOf(context.packageName)) as? ScreenRiskInspector.Capture.Readable
                    ?: return null
                val pkg = read.capture.surface.packageName
                if (pages.isNotEmpty() && pages.first().packageName != pkg) return null
                val page = AndroidScreenCaptureBridge.captureRepresentation(service) ?: return null
                if (!active() || page.packageName != pkg || page.passwordRedactedCount > 0) return null
                if (pages.lastOrNull()?.pseudoJsx == page.pseudoJsx) break
                pages += page
                if (pages.size == MultiScreenStitcher.MAX_SCREENS) break
                val root = service.rootInActiveWindow ?: return null
                if (root.windowId != window || root.packageName?.toString() != pkg) return null
                val target = scrollTarget(root) ?: break
                var scrolled = false
                EmergencyStopBus.GLOBAL.withSyncDispatchGuard(generation) {
                    if (active() && target.refresh() && target.windowId == window && target.packageName?.toString() == pkg) {
                        scrolled = target.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    }
                }
                if (!scrolled) break
                if (!awaitPageScrollSettle(::active)) return null
            }
            return pages.takeIf { active() }
        } finally {
            lease.release(token)
        }
    }

    private fun scrollTarget(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        repeat(256) {
            val node = queue.removeFirstOrNull() ?: return null
            if (node.isVisibleToUser && node.isEnabled && node.isScrollable && !node.isEditable &&
                node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)) return node
            for (index in 0 until node.childCount.coerceAtMost(64)) node.getChild(index)?.let(queue::add)
        }
        return null
    }
}
