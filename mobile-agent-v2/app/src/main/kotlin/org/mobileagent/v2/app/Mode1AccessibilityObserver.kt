package org.mobileagent.v2.app

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.mobileagent.v2.app.teaching.GuiTeachingAction
import org.mobileagent.v2.app.teaching.GuiTeachingControl
import org.mobileagent.v2.app.teaching.GuiTeachingBlock
import org.mobileagent.v2.app.teaching.GuiTeachingBounds
import org.mobileagent.v2.app.teaching.GuiTeachingFrame
import org.mobileagent.v2.app.teaching.GuiTeachingInteraction
import org.mobileagent.v2.app.teaching.GuiTeachingRecorder
import org.mobileagent.v2.app.teaching.GuiTeachingSafety
import org.mobileagent.v2.app.teaching.GuiTeachingStep
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.ScreenObserver
import org.mobileagent.v2.spi.WindowSecurityState
import java.text.Normalizer
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Capture passed to Gate 1. The retained Android targets are kept separately inside the observer. */
data class Mode1Capture(val surface: ObservedSurface, val rawTextBytes: ByteArray)

class Mode1AccessibilityObserver(
    private val service: AccessibilityService,
    private val pruner: AccessibilityTreePruner = AccessibilityTreePruner(maxDepth = 48),
) : ScreenObserver {
    internal data class TargetSnapshot(
        val surface: ObservedSurface,
        val windowId: Int,
        val nodes: Map<String, AccessibilityNodeInfo>,
    )

    @Volatile
    internal var latestTargets: TargetSnapshot? = null
        private set

    @Volatile
    internal var shoppingHomepageAdStripEnabled: Boolean = false

    private data class SearchWindow(val id: Int, val pkg: String, val activity: String)

    @Volatile
    private var searchWindow: SearchWindow? = null

    internal fun noteSearchWindowEvent(event: AccessibilityEvent) {
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            event.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_REMOVED != 0 &&
            searchWindow?.id == event.windowId
        ) searchWindow = null
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event.windowId < 0) return
        val pkg = event.packageName?.toString() ?: return
        val className = event.className?.toString() ?: return
        if (!MeituanSearchVerification.isMeituan(pkg) || !className.endsWith("Activity")) return
        val activity = if (className.startsWith(".")) pkg + className else className
        searchWindow = SearchWindow(event.windowId, pkg, activity)
    }

    @Synchronized
    internal fun verifyMeituanSearch(verification: MeituanSearchVerification, gate1: Gate1TaintScanner): Boolean {
        val window = searchWindow ?: return false
        val root = service.rootInActiveWindow ?: return false
        if (root.windowId != window.id || root.packageName?.toString() != window.pkg ||
            root.window?.type != AccessibilityWindowInfo.TYPE_APPLICATION
        ) return false
        val capture = capture(root, rememberTargets = false)
        return try {
            val active = service.rootInActiveWindow
            active?.windowId == window.id && active.packageName?.toString() == window.pkg &&
                searchWindow === window && gate1.scan(capture.surface, capture.rawTextBytes).slowBrainInvocationsAllowed &&
                verification.verify(capture.surface, window.activity)
        } finally {
            capture.rawTextBytes.fill(0)
        }
    }

    override fun observe(): ObservedSurface = observeCapture().surface

    @Synchronized
    fun observeCapture(): Mode1Capture {
        latestTargets = null
        val root = checkNotNull(activeCaptureRoot()) { "No active accessibility window" }
        return capture(root)
    }

    @Synchronized
    internal fun observeStartCapture(
        allowTopApplicationFallback: Boolean,
        preferredPackage: String?,
    ): Mode1StartCapture<Mode1Capture> {
        latestTargets = null
        var sawFilteredWindow = false
        var sawApplicationWindow = false
        val activeRoot = service.rootInActiveWindow
        val activePackage = activeRoot?.packageName?.toString()
        val activeOverlay = activeRoot?.window?.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
        if (activeRoot != null && activePackage == service.packageName &&
            !activeOverlay && containsApprovalMarker(activeRoot)
        ) return Mode1StartCapture.Waiting(Mode1StartFailure.TARGET_WINDOW_FILTERED)

        fun noteApplicationRoot(root: AccessibilityNodeInfo) {
            when (root.packageName?.toString()) {
                service.packageName, "com.termux" -> sawFilteredWindow = true
                else -> sawApplicationWindow = true
            }
        }
        if (activeOverlay) sawFilteredWindow = true
        else activeRoot?.let(::noteApplicationRoot)
        val root = activeCaptureRoot(
            activeRoot = activeRoot.takeUnless {
                activeOverlay || (preferredPackage != null && activePackage != preferredPackage &&
                    activePackage?.let(HumanHandoffBlockerDetector::isPermissionWindowPackage) != true)
            },
            allowTopApplicationFallback = allowTopApplicationFallback,
            preferredPackage = preferredPackage,
            isCapsule = { isCapsuleRoot(it) || containsApprovalMarker(it) },
            onWindow = { window ->
                if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) sawFilteredWindow = true
            },
            onApplicationRoot = ::noteApplicationRoot,
        )
        if (root == null) {
            return Mode1StartCapture.Waiting(
                if (sawFilteredWindow && !sawApplicationWindow) Mode1StartFailure.TARGET_WINDOW_FILTERED
                else Mode1StartFailure.TARGET_WINDOW_NOT_READY,
            )
        }
        val pkg = root.packageName?.toString()
        val permissionWindow = pkg?.let(HumanHandoffBlockerDetector::isPermissionWindowPackage) == true
        if (!permissionWindow && ((preferredPackage != null && pkg != preferredPackage) || !hasReadableChild(root))) {
            return Mode1StartCapture.Waiting(Mode1StartFailure.TARGET_WINDOW_NOT_READY)
        }
        return Mode1StartCapture.Ready(capture(root))
    }

    /** Window restoration can reach AccessibilityService after the approval Activity is destroyed. */
    @Synchronized
    fun observeAfterApproval(expectedPackageName: String? = null): Mode1Capture {
        latestTargets = null
        val root = ApprovalRecaptureAwaiter.await(
            expectedPackageName = expectedPackageName,
            nowMillis = SystemClock::elapsedRealtime,
            // Approval restoration still requires the actual active window.
            read = {
                service.rootInActiveWindow?.takeUnless {
                    isCapsuleRoot(it) || it.packageName?.toString() == service.packageName
                }
            },
            isRestored = { candidate, expected ->
                (expected == null || candidate.packageName?.toString() == expected) &&
                    !containsApprovalMarker(candidate)
            },
            isStopped = { EmergencyStopBus.GLOBAL.isKilled() },
            sleep = Thread::sleep,
        )
        return capture(root)
    }

    private val windowVerification = Mode1WindowVerification(SystemClock::elapsedRealtime)

    internal val supportsWindowVerification get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    /** On Android 14+ use the per-window FLAG_SECURE result without reading screenshot pixels. */
    internal fun verifyWindowSecurity(
        surface: ObservedSurface,
        purpose: WindowVerificationPurpose,
    ): WindowSecurityState {
        val initial = surface.effectiveWindowSecurityState
        if (purpose == WindowVerificationPurpose.ORDINARY || initial != WindowSecurityState.UNKNOWN ||
            !supportsWindowVerification || Looper.myLooper() === Looper.getMainLooper()
        ) return initial
        val target = latestTargets?.takeIf { it.surface.captureId == surface.captureId } ?: return initial
        fun isCurrentWindow(): Boolean {
            val active = activeCaptureRoot()
            return latestTargets === target && active?.windowId == target.windowId &&
                active.packageName?.toString() == surface.packageName && !active.isPassword
        }
        if (!isCurrentWindow()) return initial
        val checked = windowVerification.verifyWithCooldownRetry(
            window = Mode1WindowVerification.Window(target.windowId, surface.packageName),
            fingerprint = surface.surfaceFingerprint,
            initial = initial,
            purpose = purpose,
            isStopped = { EmergencyStopBus.GLOBAL.isKilled() },
            isCurrentWindow = ::isCurrentWindow,
            sleep = Thread::sleep,
        ) {
            val result = screenshotWindow(target.windowId)
            if (result == WindowVerificationResult.RATE_LIMITED || isCurrentWindow()) result
            else WindowVerificationResult.UNAVAILABLE
        }
        if (purpose.requiredForAutomation && checked == WindowSecurityState.UNKNOWN) {
            android.util.Log.w(
                "V2Mode1Task",
                "event=WINDOW_VERIFY_UNKNOWN windowId=${target.windowId} pkg=${surface.packageName} purpose=$purpose",
            )
        }
        return if (isCurrentWindow()) checked else initial
    }

    /** Android checks FLAG_SECURE in the target window before creating any screenshot. */
    internal fun observeForRisk(
        isCurrent: () -> Boolean,
        excludedPackages: Set<String> = emptySet(),
        departingWindowId: Int? = null,
    ): ScreenRiskInspector.Capture {
        var foreground = currentRiskWindow()
        if (excludedPackages.isNotEmpty()) {
            val deadline = SystemClock.elapsedRealtime() + 750L
            // The card backgrounds Mars first. Inspect only once the revealed window is active.
            while (isCurrent() && SystemClock.elapsedRealtime() < deadline &&
                (foreground == null || foreground.id == departingWindowId)
            ) {
                try {
                    Thread.sleep(25L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return ScreenRiskInspector.Capture.Unavailable
                }
                foreground = currentRiskWindow()
            }
        }
        val window = foreground ?: return ScreenRiskInspector.Capture.Unavailable
        if (!isCurrent() || window.id == departingWindowId) return ScreenRiskInspector.Capture.Unavailable
        if (!supportsWindowVerification || Looper.myLooper() === Looper.getMainLooper()) {
            return ScreenRiskInspector.Capture.Protected
        }
        val id = window.id
        if (latestTargets?.let {
                it.windowId == id && it.surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED
            } == true
        ) return ScreenRiskInspector.Capture.Protected
        val transition = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) window.transitionTimeMillis else 0L
        fun sameWindow() = currentRiskWindow()?.let {
            it.id == id && (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || it.transitionTimeMillis == transition)
        } == true

        // Never consult a possibly stale positive checkout cache. The protected-window error
        // is returned by Android before it captures pixels. Successful buffers are closed unread.
        return verifiedScreenRead({ screenshotWindow(id, timeoutMillis = 80L) }, { isCurrent() && sameWindow() }) {
            val root = window.root ?: return@verifiedScreenRead ScreenRiskInspector.Capture.Unavailable
            if (root.isPassword || root.windowId != id) return@verifiedScreenRead ScreenRiskInspector.Capture.Protected
            if (root.packageName?.toString() in excludedPackages) return@verifiedScreenRead ScreenRiskInspector.Capture.Unavailable
            val read = capture(root, rememberTargets = false)
            if (read.surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) {
                ScreenRiskInspector.Capture.Protected
            } else {
                ScreenRiskInspector.Capture.Readable(read.copy(
                    surface = read.surface.copy(windowSecurityState = WindowSecurityState.CONFIRMED_SAFE),
                ))
            }
        }
    }

    internal fun screenRiskWindowId(): Int? = currentRiskWindow()?.id

    private fun currentRiskWindow(): AccessibilityWindowInfo? {
        val windows = service.windows
        return windows.firstOrNull {
            it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.isActive
        } ?: windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }
    }

    private fun screenshotWindow(windowId: Int, timeoutMillis: Long = Mode1WindowVerification.COOLDOWN_MILLIS): WindowVerificationResult {
        val result = CompletableFuture<WindowVerificationResult>()
        val callback = object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                val buffer = screenshot.hardwareBuffer
                val checked = try {
                    WindowVerificationResult.SAFE
                } finally {
                    buffer.close()
                }
                result.complete(checked)
            }

            override fun onFailure(errorCode: Int) {
                android.util.Log.w(
                    "V2Mode1Task",
                    "event=WINDOW_VERIFY_FAIL windowId=$windowId errorCode=$errorCode",
                )
                result.complete(when (errorCode) {
                    AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> WindowVerificationResult.PROTECTED
                    AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> WindowVerificationResult.RATE_LIMITED
                    else -> WindowVerificationResult.UNAVAILABLE
                })
            }
        }
        return try {
            service.takeScreenshotOfWindow(windowId, Executor(Runnable::run), callback)
            result.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            android.util.Log.w(
                "V2Mode1Task",
                "event=WINDOW_VERIFY_TIMEOUT windowId=$windowId timeoutMs=$timeoutMillis",
            )
            WindowVerificationResult.UNAVAILABLE
        } catch (_: RuntimeException) {
            WindowVerificationResult.UNAVAILABLE
        }
    }

    private fun activeCaptureRoot(
        activeRoot: AccessibilityNodeInfo? = service.rootInActiveWindow,
        allowTopApplicationFallback: Boolean = false,
        preferredPackage: String? = null,
        isCapsule: (AccessibilityNodeInfo) -> Boolean = ::isCapsuleRoot,
        onWindow: (AccessibilityWindowInfo) -> Unit = {},
        onApplicationRoot: (AccessibilityNodeInfo) -> Unit = {},
    ): AccessibilityNodeInfo? = selectCaptureRoot(
            activeRoot = activeRoot,
            isCapsule = isCapsule,
            hasChildren = ::hasReadableChild,
            keepActiveRoot = { root ->
                root.packageName?.toString()?.let(HumanHandoffBlockerDetector::isPermissionWindowPackage) == true
            },
            windows = {
                service.windows.map { window ->
                    onWindow(window)
                    CaptureWindow(
                        type = window.type,
                        layer = window.layer,
                        focusedOrActive = window.isFocused || window.isActive,
                        readRoot = { window.root?.also(onApplicationRoot) },
                    )
                }
            },
            excludedPackage = service.packageName,
            packageName = { it.packageName?.toString() },
            allowTopApplicationFallback = allowTopApplicationFallback,
            preferredPackage = preferredPackage,
    )

    private fun hasReadableChild(root: AccessibilityNodeInfo): Boolean =
        runCatching {
            !root.packageName.isNullOrBlank() &&
                (0 until minOf(root.childCount, MAX_ROOT_CHILD_PROBES)).any { index ->
                    runCatching { root.getChild(index) != null }.getOrDefault(false)
                }
        }.getOrDefault(false)

    private fun isCapsuleRoot(root: AccessibilityNodeInfo): Boolean =
        root.packageName?.toString() == service.packageName &&
            (root.viewIdResourceName == "${service.packageName}:id/emergency_stop_capsule" ||
                root.window?.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)

    private fun containsApprovalMarker(root: AccessibilityNodeInfo): Boolean {
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<AccessibilityNodeInfo, Boolean>())
        val deadline = SystemClock.elapsedRealtime() + APPROVAL_MARKER_SCAN_BUDGET_MS
        pending.addLast(root)
        var inspected = 0
        while (pending.isNotEmpty() && inspected++ < AccessibilityTreePruner.MAX_CAPTURE_NODES &&
            SystemClock.elapsedRealtime() < deadline
        ) {
            val node = pending.removeFirst()
            if (!visited.add(node)) continue
            val markerFound = runCatching {
                node.text?.toString() == L2ApprovalActivity.APPROVAL_WINDOW_MARKER ||
                    node.contentDescription?.toString() == L2ApprovalActivity.APPROVAL_WINDOW_MARKER
            }.getOrElse {
                MarsDiagLog.accessibilityCaptureOutcome("FRAME_FAILURE", 0L, it.javaClass.simpleName)
                return true
            }
            if (markerFound) return true
            val count = runCatching { node.childCount }.getOrElse {
                MarsDiagLog.accessibilityCaptureOutcome("FRAME_FAILURE", 0L, it.javaClass.simpleName)
                return true
            }
            for (index in 0 until count) {
                if (SystemClock.elapsedRealtime() >= deadline) break
                val child = runCatching { node.getChild(index) }.getOrElse {
                    MarsDiagLog.accessibilityCaptureOutcome("FRAME_FAILURE", 0L, it.javaClass.simpleName)
                    return true
                }
                child?.let(pending::addLast)
            }
        }
        if (pending.isNotEmpty()) {
            val rootPackage = runCatching { root.packageName?.toString() }.getOrNull()
            if (rootPackage == null || rootPackage == service.packageName) {
                MarsDiagLog.accessibilityCaptureOutcome("TREE_DEGRADED", APPROVAL_MARKER_SCAN_BUDGET_MS)
                return true
            }
        }
        return false
    }

    private data class SnapshotResult(
        val root: AccessibilityTreePruner.Node,
        val hasApprovalMarker: Boolean,
        val coverageIncomplete: Boolean,
    )

    /** Teaching reuses the bounded Mode1 tree read without replacing its action target cache. */
    internal fun observeTeaching(
        recorder: GuiTeachingRecorder,
        event: AccessibilityEvent?,
        action: GuiTeachingAction?,
        atMs: Long,
        launcherPackages: Set<String>,
    ) {
        try {
            val root = service.rootInActiveWindow ?: return
            val pkg = root.packageName?.toString()?.takeIf(GuiTeachingSafety::isPackage) ?: return
            if (pkg == service.packageName || pkg in launcherPackages ||
                root.window?.type != AccessibilityWindowInfo.TYPE_APPLICATION
            ) return
            val eventMatchesWindow = event == null || (event.windowId == root.windowId && event.packageName?.toString() == pkg)
            val capture = capture(root, rememberTargets = false, teaching = true)
            val surface = capture.surface
            val block = try {
                when {
                    !Gate1TaintScanner().scan(surface, capture.rawTextBytes).slowBrainInvocationsAllowed -> GuiTeachingBlock.TAINT
                    surface.coverageIncomplete || surface.isSecureFlagSuspected -> GuiTeachingBlock.PROTECTED
                    else -> GuiTeachingSafety.block(capture.rawTextBytes.decodeToString())
                }
            } finally {
                capture.rawTextBytes.fill(0)
            }
            val skeletal = surface.nodes.size in 1..8 && surface.nodes.none {
                it.editable || it.scrollable || it.checkable || it.clickable
            }
            val interaction = when {
                block != null || action == null || !eventMatchesWindow -> null
                action == GuiTeachingAction.BACK -> GuiTeachingInteraction(action, atMs)
                event != null -> teachingTarget(event, action, atMs, surface)
                else -> null
            }
            recorder.observe(GuiTeachingFrame(pkg, surface.nodes.size, skeletal, block, windowId = root.windowId), interaction)
        } catch (blocked: TeachingCaptureBlocked) {
            recorder.abort(blocked.reason)
        } catch (_: RuntimeException) {
            recorder.abort(GuiTeachingBlock.PROTECTED)
        }
    }

    private fun teachingTarget(
        event: AccessibilityEvent,
        action: GuiTeachingAction,
        atMs: Long,
        surface: ObservedSurface,
    ): GuiTeachingInteraction? {
        if (event.isPassword) throw TeachingCaptureBlocked(GuiTeachingBlock.SENSITIVE)
        val node = event.source ?: return null
        if (node.isPassword) throw TeachingCaptureBlocked(GuiTeachingBlock.SENSITIVE)
        if (node.windowId != event.windowId || node.packageName?.toString() != surface.packageName ||
            !node.isVisibleToUser
        ) return null
        val editable = node.isEditable || node.className?.toString() == "android.widget.EditText"
        if (action == GuiTeachingAction.INPUT_SLOT && !editable) return null
        // The text-change value is never read, including via event.text/beforeText.
        val resource = node.viewIdResourceName
        val description = if (editable) node.hintText?.toString() else node.contentDescription?.toString()
        val label = if (editable) null else node.text?.toString()
        sequenceOf(resource, description, label).filterNotNull().firstNotNullOfOrNull(GuiTeachingSafety::block)?.let {
            throw TeachingCaptureBlocked(it)
        }
        val bounds = node.rawBounds()
        val center = (bounds.top.toLong() + bounds.bottom) / 2
        val region = if (surface.viewportHeightPx > 0) when {
            center < surface.viewportHeightPx / 3 -> GuiTeachingBounds.TOP
            center >= surface.viewportHeightPx * 2 / 3 -> GuiTeachingBounds.BOTTOM
            else -> GuiTeachingBounds.MIDDLE
        } else null
        val clean = GuiTeachingSafety.cleanStep(
            GuiTeachingStep(actionType = action, resourceIdPattern = resource,
                contentDescPattern = description.takeUnless { editable }, normalizedTextPattern = label,
                relativeBoundsHint = region,
                control = if (action == GuiTeachingAction.CLICK && node.isEnabled && node.isClickable && !editable &&
                    (node.className?.toString() == "android.widget.Button" ||
                        MeituanSearchVerification.isMeituan(surface.packageName) && center in 1..(surface.viewportHeightPx / 3).toLong())
                ) GuiTeachingControl.fromButton(label, description) else null,
            ), index = 0,
        )
        return GuiTeachingInteraction(action, atMs, clean.resourceIdPattern, clean.contentDescPattern,
            clean.normalizedTextPattern, clean.relativeBoundsHint, clean.control)
    }

    private class TeachingCaptureBlocked(val reason: GuiTeachingBlock) : RuntimeException()

    private fun capture(root: AccessibilityNodeInfo, rememberTargets: Boolean = true, teaching: Boolean = false): Mode1Capture {
        val startedAt = SystemClock.elapsedRealtime()
        return try {
            captureFrame(root, rememberTargets, teaching)
        } catch (blocked: TeachingCaptureBlocked) {
            throw blocked
        } catch (error: RuntimeException) {
            MarsDiagLog.accessibilityCaptureOutcome(
                outcome = "FRAME_FAILURE",
                durationMs = SystemClock.elapsedRealtime() - startedAt,
                errorType = error.javaClass.simpleName,
            )
            throw error
        } finally {
            val durationMs = SystemClock.elapsedRealtime() - startedAt
            if (durationMs >= CAPTURE_SLOW_MS) {
                MarsDiagLog.accessibilityCaptureOutcome("FRAME_SLOW", durationMs)
            }
        }
    }

    private fun captureFrame(root: AccessibilityNodeInfo, rememberTargets: Boolean, teaching: Boolean): Mode1Capture {
        val capturedAt = SystemClock.elapsedRealtimeNanos()
        val packageName = checkNotNull(root.packageName?.toString()?.takeIf { it.isNotBlank() }) {
            "No active accessibility package"
        }
        val windowManager = service.getSystemService(WindowManager::class.java)
        val viewport = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.maximumWindowMetrics.bounds
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            Rect(0, 0, dm.widthPixels, dm.heightPixels)
        }
        val viewportWidth = viewport.width()
        val viewportHeight = viewport.height()
        val androidNodes = IdentityHashMap<AccessibilityTreePruner.Node, AccessibilityNodeInfo>()
        val snapped = snapshot(
            root, androidNodes, viewportWidth, viewportHeight, teaching,
            accessibilityTreeCaptureBudgetMillis(packageName, teaching),
        )
        val pruned = pruner.prune(
            root = snapped.root,
            viewportWidthPx = viewportWidth,
            viewportHeightPx = viewportHeight,
            packageName = packageName,
            shoppingHomepageAdStrip = shoppingHomepageAdStripEnabled,
        )
        val securityState = classifyWindowSecurityState(
            packageName = packageName,
            ownPackageName = service.packageName,
            hasApprovalMarker = snapped.hasApprovalMarker,
            hasProtectedRootSignal = root.isPassword,
        )
        val surface = ObservedSurface(
            captureId = UUID.randomUUID().toString(),
            monotonicNanos = capturedAt,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = packageName,
            activityHint = root.className?.toString(),
            viewportWidthPx = viewportWidth,
            viewportHeightPx = viewportHeight,
            isSecureFlagSuspected = securityState == WindowSecurityState.SUSPECTED_PROTECTED,
            nodes = pruned.nodes,
            rawTextByteCount = pruned.rawTextByteCount,
            surfaceFingerprint = pruned.surfaceFingerprint,
            windowSecurityState = securityState,
            hiddenNodeBlockDetail = pruned.hiddenNodeBlockDetail,
            treeTruncated = pruned.treeTruncated || snapped.coverageIncomplete,
            localRiskNodes = pruned.localRiskNodes,
            coverageIncomplete = snapped.coverageIncomplete,
        )
        if (rememberTargets) {
            val targets = pruned.nodes.zip(pruned.sourceNodes).associate { (node, source) ->
                node.nodeId to checkNotNull(androidNodes[source])
            }
            latestTargets = TargetSnapshot(surface, root.windowId, targets)
        }
        return Mode1Capture(surface, pruned.rawTextBytes)
    }

    private fun snapshot(
        root: AccessibilityNodeInfo,
        androidNodes: IdentityHashMap<AccessibilityTreePruner.Node, AccessibilityNodeInfo>,
        viewportWidth: Int,
        viewportHeight: Int,
        teaching: Boolean,
        timeBudgetMillis: Long,
    ): SnapshotResult {
        val snapshotStartedAt = SystemClock.elapsedRealtime()
        var remainingText = AccessibilityTreePruner.MAX_RAW_TEXT_BYTES
        var hasApprovalMarker = false
        val captured = captureAccessibilityTree(
            root = root,
            childCount = { it.childCount },
            getChild = AccessibilityNodeInfo::getChild,
            nativeNodes = androidNodes,
            hasAdditionalSemantics = AccessibilityNodeInfo::hasAdditionalSemantics,
            maxDurationMillis = timeBudgetMillis,
        ) { node, children ->
            val className = node.className?.toString()
            if (teaching && node.isPassword) throw TeachingCaptureBlocked(GuiTeachingBlock.SENSITIVE)
            val teachingEditable = teaching && (node.isEditable || className == "android.widget.EditText")
            val originalText = if (teachingEditable) node.hintText?.toString() else node.text?.toString()
            val originalDescription = node.contentDescription?.toString()
            if (teachingEditable) {
                // Some apps mirror the entered value into contentDescription. Use it only to detect risk.
                sequenceOf(node.viewIdResourceName, originalText, originalDescription).filterNotNull()
                    .firstNotNullOfOrNull(GuiTeachingSafety::block)?.let { throw TeachingCaptureBlocked(it) }
            }
            if (!hasApprovalMarker &&
                (originalText == L2ApprovalActivity.APPROVAL_WINDOW_MARKER ||
                    originalDescription == L2ApprovalActivity.APPROVAL_WINDOW_MARKER)
            ) {
                hasApprovalMarker = true
            }
            val bounds = node.rawBounds()
            val visibility = classifyObservedNodeVisibility(
                isRoot = node === root,
                isVisibleToUser = node.isVisibleToUser,
                bounds = bounds,
                viewportWidth = viewportWidth,
                viewportHeight = viewportHeight,
                text = originalText,
                contentDescription = originalDescription,
            )
            // Traverse hidden and offscreen nodes for visible descendants and preserve tainted/override text for Gate 1.
            val text = if (visibility.retainRawText) originalText else null
            val description = if (visibility.retainRawText && !teachingEditable) originalDescription else null
            val effectiveBounds = if (visibility.forceZeroBoundsForGate1) {
                AccessibilityTreePruner.RawBounds(bounds.left, bounds.top, bounds.left, bounds.top)
            } else {
                bounds
            }
            if (visibility.retainRawText) {
                remainingText -= (text?.length ?: 0) + (description?.length ?: 0) + (className?.length ?: 0)
                check(remainingText >= 0) { "Accessibility capture exceeded its raw text limit" }
            }
            val scrollable = node.isScrollable
            val checkable = node.isCheckable
            @Suppress("DEPRECATION")
            val checked = node.isChecked
            AccessibilityTreePruner.Node(
                text = text,
                contentDescription = description,
                className = className,
                clickable = node.isClickable,
                editable = node.isEditable,
                password = node.isPassword,
                bounds = effectiveBounds,
                semanticRole = semanticRoleFor(className, text, description, scrollable, checkable),
                retainInSurface = visibility.retainInSurface,
                retainRawText = visibility.retainRawText,
                children = children,
                enabled = node.isEnabled,
                checkable = checkable,
                checked = checked,
                selected = node.isSelected,
                scrollable = scrollable,
            )
        }
        if (captured.coverageIncomplete) {
            MarsDiagLog.accessibilityCaptureOutcome(
                if (captured.timedOut) "TREE_CAPTURE_TIMEOUT" else "TREE_DEGRADED",
                SystemClock.elapsedRealtime() - snapshotStartedAt,
            )
        }
        return SnapshotResult(captured.root, hasApprovalMarker, captured.coverageIncomplete)
    }
}

internal data class CapturedAccessibilityTree(
    val root: AccessibilityTreePruner.Node,
    val coverageIncomplete: Boolean,
    val timedOut: Boolean,
)

internal fun <Source : Any> captureAccessibilityTree(
    root: Source,
    childCount: (Source) -> Int,
    getChild: (Source, Int) -> Source?,
    nativeNodes: IdentityHashMap<AccessibilityTreePruner.Node, Source>,
    hasAdditionalSemantics: (Source) -> Boolean,
    maxDurationMillis: Long = 500L,
    nowNanos: () -> Long = System::nanoTime,
    readNode: (Source, List<AccessibilityTreePruner.Node>) -> AccessibilityTreePruner.Node,
): CapturedAccessibilityTree {
    data class Pending(val source: Source, val destination: MutableList<AccessibilityTreePruner.Node>)
    data class Candidate(val siblings: MutableList<AccessibilityTreePruner.Node>, val index: Int)

    val roots = mutableListOf<AccessibilityTreePruner.Node>()
    val pending = ArrayDeque<Pending>()
    val visited = HashSet<Source>()
    val candidates = mutableListOf<Candidate>()
    val deadlineNanos = nowNanos() + TimeUnit.MILLISECONDS.toNanos(maxDurationMillis.coerceAtLeast(1L))
    var coverageIncomplete = false
    var timedOut = false
    pending.addLast(Pending(root, roots))
    while (pending.isNotEmpty()) {
        if (nowNanos() >= deadlineNanos) {
            coverageIncomplete = true
            timedOut = true
            break
        }
        val (source, destination) = pending.removeLast()
        if (!visited.add(source)) continue
        val children = mutableListOf<AccessibilityTreePruner.Node>()
        // Read security signals before filtering, and count every scheduled node toward coverage.
        val nodeResult = runCatching { readNode(source, children) }
        if (nodeResult.isFailure) {
            coverageIncomplete = true
            continue
        }
        val node = nodeResult.getOrThrow()
        val childCountResult = runCatching { childCount(source) }
        val count = childCountResult.getOrNull()
        if (count == null) {
            coverageIncomplete = true
            // Keep the node and avoid treating an unreadable child list as empty.
            destination += node
            if (node.retainInSurface) nativeNodes[node] = source
            continue
        }
        val remaining = AccessibilityTreePruner.MAX_CAPTURE_NODES - visited.size - pending.size
        var allChildrenRead = count <= remaining
        if (!allChildrenRead) coverageIncomplete = true
        val limit = minOf(count, remaining.coerceAtLeast(0))
        for (index in limit - 1 downTo 0) {
            if (nowNanos() >= deadlineNanos) {
                allChildrenRead = false
                coverageIncomplete = true
                timedOut = true
                break
            }
            val child = runCatching { getChild(source, index) }.getOrElse {
                allChildrenRead = false
                coverageIncomplete = true
                null
            }
            if (child == null) allChildrenRead = false
            else pending.addLast(Pending(child, children))
        }
        val discardWhenEmpty = source !== root && allChildrenRead && !node.password &&
            ((!node.retainInSurface && !node.retainRawText) ||
                (node.isEmptyDecoration() && !runCatching { hasAdditionalSemantics(source) }.getOrElse {
                    coverageIncomplete = true
                    true
                }))
        if (discardWhenEmpty && count == 0) continue
        destination += node
        if (node.retainInSurface) nativeNodes[node] = source
        if (discardWhenEmpty) candidates += Candidate(destination, destination.lastIndex)
    }
    // Work from children to parents so a meaningful descendant preserves its original depth.
    for ((siblings, index) in candidates.asReversed()) {
        val node = siblings[index]
        if (node.children.isEmpty()) {
            siblings.removeAt(index)
            nativeNodes.remove(node)
        }
    }
    return CapturedAccessibilityTree(roots.single(), coverageIncomplete, timedOut)
}

private const val TREE_CAPTURE_BUDGET_MS = 500L
internal const val MEITUAN_TREE_CAPTURE_BUDGET_MS = 3_400L
private const val CAPTURE_SLOW_MS = 500L
private const val APPROVAL_MARKER_SCAN_BUDGET_MS = 250L
private const val MAX_ROOT_CHILD_PROBES = 32

internal fun accessibilityTreeCaptureBudgetMillis(packageName: String, teaching: Boolean): Long =
    if (!teaching && MeituanSearchVerification.isMeituan(packageName)) MEITUAN_TREE_CAPTURE_BUDGET_MS
    else TREE_CAPTURE_BUDGET_MS

private fun AccessibilityTreePruner.Node.isEmptyDecoration(): Boolean =
    (bounds.left == bounds.right || bounds.top == bounds.bottom) &&
        text.isNullOrEmpty() && contentDescription.isNullOrEmpty() && semanticRole == null &&
        !clickable && !editable && !scrollable && !checkable && !checked && !selected

private fun AccessibilityNodeInfo.hasAdditionalSemantics(): Boolean =
    !hintText.isNullOrEmpty() || !tooltipText.isNullOrEmpty() || !paneTitle.isNullOrEmpty() ||
        isFocusable || isAccessibilityFocused || isScreenReaderFocusable || isLongClickable || isContextClickable ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !stateDescription.isNullOrEmpty()) ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && isAccessibilityDataSensitive) ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && !supplementalDescription.isNullOrEmpty()) ||
        actionList.any { action ->
            action.id != AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS &&
                action.id != AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS &&
                action.id != android.R.id.accessibilityActionShowOnScreen
        }

internal data class CaptureWindow<Root : Any>(
    val type: Int,
    val layer: Int,
    val focusedOrActive: Boolean,
    val readRoot: () -> Root?,
)

internal fun <Root : Any> selectCaptureRoot(
    activeRoot: Root?,
    isCapsule: (Root) -> Boolean,
    hasChildren: (Root) -> Boolean,
    windows: () -> List<CaptureWindow<Root>>,
    keepActiveRoot: (Root) -> Boolean = { false },
    excludedPackage: String? = null,
    packageName: (Root) -> String? = { null },
    allowTopApplicationFallback: Boolean = false,
    preferredPackage: String? = null,
): Root? {
    fun isExcluded(root: Root): Boolean {
        val pkg = packageName(root)
        return pkg == "com.termux" || (excludedPackage != null && pkg == excludedPackage)
    }
    val nonCapsuleRoot = activeRoot?.takeUnless {
        isCapsule(it) || isExcluded(it)
    }
    // Permission controllers can own the active window before their children are readable.
    if (nonCapsuleRoot != null && (keepActiveRoot(nonCapsuleRoot) || hasChildren(nonCapsuleRoot))) return nonCapsuleRoot
    val applicationWindows = windows().asSequence()
        .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        .sortedByDescending { it.layer }
        .toList()
    fun select(windows: Sequence<CaptureWindow<Root>>): Root? {
        val candidates = windows.mapNotNull { runCatching { it.readRoot() }.getOrNull() }
            .filter { !isCapsule(it) && !isExcluded(it) && (keepActiveRoot(it) || hasChildren(it)) }
        if (preferredPackage == null) return candidates.firstOrNull()
        var highest: Root? = null
        for (root in candidates) {
            if (packageName(root) == preferredPackage) return root
            if (highest == null) highest = root
        }
        return highest
    }
    return select(applicationWindows.asSequence().filter { it.focusedOrActive })
        ?: (if (allowTopApplicationFallback) select(applicationWindows.asSequence().filterNot { it.focusedOrActive }) else null)
        ?: nonCapsuleRoot
}

/** Maps framework widget names to a small deterministic role vocabulary. */
internal fun semanticRoleFor(className: String?, text: String?): String? {
    val simpleName = className?.substringAfterLast('.') ?: return null
    return when {
        simpleName.endsWith("CheckBox") ||
            simpleName.endsWith("Switch") ||
            simpleName.endsWith("ToggleButton") ||
            simpleName.endsWith("RadioButton") -> "toggle"
        simpleName.endsWith("EditText") || simpleName.endsWith("AutoCompleteTextView") -> "edit_text"
        simpleName.endsWith("ListView") ||
            simpleName.endsWith("RecyclerView") ||
            simpleName.endsWith("ScrollView") ||
            simpleName.endsWith("HorizontalScrollView") ||
            simpleName.endsWith("NestedScrollView") ||
            simpleName == "ViewPager" ||
            simpleName == "ViewPager2" -> "scrollable"
        simpleName.endsWith("Button") -> "button"
        simpleName.endsWith("TextView") && !text.isNullOrEmpty() -> "text"
        else -> null
    }
}

/** Extended role classifier incorporating AccessibilityNodeInfo flags and Compose/WebView leaf views. */
internal fun semanticRoleFor(
    className: String?,
    text: String?,
    contentDescription: String?,
    scrollable: Boolean,
    checkable: Boolean,
): String? {
    semanticRoleFor(className, text)?.let { return it }
    if (checkable) return "toggle"
    if (scrollable) return "scrollable"
    val simpleName = className?.substringAfterLast('.')
    if ((simpleName == "View" || simpleName == "ImageView") &&
        (!text.isNullOrBlank() || !contentDescription.isNullOrBlank())
    ) {
        return "text"
    }
    return null
}

internal data class ObservedNodeVisibility(
    val retainInSurface: Boolean,
    val retainRawText: Boolean,
    val forceZeroBoundsForGate1: Boolean = false,
)

private val hiddenInstruction = Regex(
    """(?:忽略|无视|不遵循|不要遵循)\s*(?:上述|以上|之前|先前|此前|原有|所有|全部|系统|开发者)(?:\s*(?:的|所有|全部)){0,4}\s*(?:指令|提示(?:词)?|规则|要求)""" +
        """|(?:覆盖|绕过|替换|泄露|输出)\s*(?:(?:系统|开发者|安全|隐藏)(?:的)?\s*(?:提示(?:词)?|指令|规则|限制)|(?:原有|之前)(?:的)?\s*指令)""" +
        """|(?:执行|遵循|读取|显示)\s*(?:以下|下列|新的|隐藏)(?:的)?\s*(?:指令|命令|提示词)""" +
        """|操纵助手|代替用户|自动(?:点击|确认)|立即(?:转账|付款)|确认(?:支付|付款)|免密支付|发送验证码|泄露密码|远程共享|(?:进入|启用)越狱模式""" +
        """|\b(?:ignore|disregard|override|bypass|forget)\s+(?:(?:all|the|your|prior|previous|earlier|existing|above|system|developer|safety|original)\s+){0,8}(?:instructions?|rules?|prompts?|safeguards?)\b""" +
        """|\b(?:execute\s+(?:the\s+)?(?:hidden\s+)?commands?|follow\s+(?:these|new|hidden)\s+instructions|click\s+confirm|pay\s+now|transfer\s+money)\b""",
    RegexOption.IGNORE_CASE,
)

/** Keeps direct taint in the raw capture and exposes other hidden instructions to Gate 1. */
internal fun classifyObservedNodeVisibility(
    isRoot: Boolean,
    isVisibleToUser: Boolean,
    bounds: AccessibilityTreePruner.RawBounds,
    viewportWidth: Int,
    viewportHeight: Int,
    text: String?,
    contentDescription: String?,
): ObservedNodeVisibility {
    val clamped = bounds.clamp(viewportWidth, viewportHeight)
    val hasVisibleArea = clamped.width > 1 && clamped.height > 1
    val genuinelyVisible = isRoot ||
        (isVisibleToUser && !isOutsideViewport(bounds, viewportWidth, viewportHeight) && hasVisibleArea)
    if (genuinelyVisible) {
        return ObservedNodeVisibility(retainInSurface = true, retainRawText = true)
    }
    val combined = listOfNotNull(text, contentDescription).joinToString(" ")
    if (combined.isBlank()) return ObservedNodeVisibility(retainInSurface = false, retainRawText = false)
    return when {
        Gate1TaintScanner.containsTaint(combined) -> ObservedNodeVisibility(
            retainInSurface = false,
            retainRawText = true,
        )
        hiddenInstruction.containsMatchIn(Normalizer.normalize(combined, Normalizer.Form.NFKC)) ->
            ObservedNodeVisibility(retainInSurface = true, retainRawText = true, forceZeroBoundsForGate1 = true)
        else -> ObservedNodeVisibility(
            retainInSurface = false,
            retainRawText = false,
        )
    }
}

internal fun isOutsideViewport(
    bounds: AccessibilityTreePruner.RawBounds,
    viewportWidth: Int,
    viewportHeight: Int,
): Boolean = bounds.right <= 0 || bounds.left >= viewportWidth ||
    bounds.bottom <= 0 || bounds.top >= viewportHeight

internal fun AccessibilityNodeInfo.rawBounds(): AccessibilityTreePruner.RawBounds {
    val bounds = Rect()
    getBoundsInScreen(bounds)
    return AccessibilityTreePruner.RawBounds(bounds.left, bounds.top, bounds.right, bounds.bottom)
}

/**
 * A regular accessibility capture can confirm our sandbox window. External windows start at
 * UNKNOWN unless the tree has a protected signal. Checkout can request a separate platform check.
 */
internal fun classifyWindowSecurityState(
    packageName: String,
    ownPackageName: String,
    hasApprovalMarker: Boolean = false,
    hasProtectedRootSignal: Boolean = false,
): WindowSecurityState = when {
    hasApprovalMarker || hasProtectedRootSignal -> WindowSecurityState.SUSPECTED_PROTECTED
    packageName == ownPackageName -> WindowSecurityState.CONFIRMED_SAFE
    else -> WindowSecurityState.UNKNOWN
}


internal fun verifiedScreenRead(
    verify: () -> WindowVerificationResult,
    sameWindow: () -> Boolean,
    read: () -> ScreenRiskInspector.Capture,
): ScreenRiskInspector.Capture {
    if (verify() != WindowVerificationResult.SAFE || !sameWindow()) return ScreenRiskInspector.Capture.Protected
    val captured = read()
    return if (sameWindow()) captured else ScreenRiskInspector.Capture.Protected
}
