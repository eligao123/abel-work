package org.mobileagent.v2.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import org.mobileagent.v2.kernel.FinancialActionRisk
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.InputActuator
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.RiskLevel
import org.mobileagent.v2.spi.WindowSecurityState
import java.text.Normalizer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Executes proposals against the exact capture verified by the session. */
class Mode1GestureActuator(
    private val service: AccessibilityService,
    private val observer: Mode1AccessibilityObserver,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val strictPolicy: () -> Boolean = { false },
) : InputActuator {
    private data class TargetDrift(val captureId: String, val generation: Any)

    // The service shares this actuator across callers. A refusal belongs to its executing worker.
    private val transientTargetDrift = ThreadLocal<TargetDrift>()
    private val actionVerifier = Gate2ActionVerifier(object : Clock {
        override fun monotonicNanos() = SystemClock.elapsedRealtimeNanos()
    })

    internal fun consumeTransientTargetDrift(): Boolean {
        val drift = transientTargetDrift.get() ?: return false
        transientTargetDrift.remove()
        val capture = observer.latestTargets ?: return false
        return capture.surface.captureId == drift.captureId && isDriftWindowActive(capture) &&
            observer.latestTargets === capture && emergencyStopBus.dispatchGeneration() === drift.generation &&
            !Thread.currentThread().isInterrupted
    }

    override fun execute(proposal: ActionProposal): ActionExecutionResult =
        execute(proposal, emergencyStopBus.dispatchGeneration())

    internal fun execute(proposal: ActionProposal, generation: Any?): ActionExecutionResult {
        transientTargetDrift.remove()
        var targetChange: String? = null
        val result = if (generation == null || emergencyStopBus.dispatchGeneration() !== generation) {
            halted()
        } else {
            runCatching { executeAgainstCapture(proposal, generation) { targetChange = it } }.getOrElse {
                ActionExecutionResult(false, "accessibility action failed")
            }
        }
        if (!result.executed) {
            val detail = result.detail ?: "input dispatch rejected"
            val label = targetChange?.let { " ($it)" }.orEmpty()
            Log.w("Mode1Actuator", "refused action=${proposal.actionKind} detail=$detail$label")
        } else if (proposal.actionKind == ActionKind.TYPE_TEXT && result.detail != null) {
            Log.d("Mode1Actuator", "action=TYPE_TEXT detail=" + result.detail)
        }
        return result
    }

    private fun executeAgainstCapture(
        proposal: ActionProposal,
        generation: Any,
        onTargetChanged: (String) -> Unit,
    ): ActionExecutionResult {
        val capture = observer.latestTargets
            ?: return ActionExecutionResult(false, "no current accessibility capture")
        val surface = capture.surface
        if (surface.captureId != proposal.captureId ||
            surface.surfaceFingerprint != proposal.expectedSurfaceFingerprint ||
            proposal.monotonicDeadlineNanos <= SystemClock.elapsedRealtimeNanos()
        ) {
            return ActionExecutionResult(false, "proposal no longer matches its capture")
        }
        if (!isActiveWindow(capture)) {
            return ActionExecutionResult(false, "active accessibility window changed")
        }

        val target = proposal.nodeId?.let { checkNotNull(surface.nodeById(it)) }
        val nativeNode = proposal.nodeId?.let { checkNotNull(capture.nodes[it]) }
        DeceptiveBillingGuard.evaluate(surface, proposal, strictPolicy())?.let {
            return DeceptiveBillingGuard.blockedResult(it)
        }
        val width = surface.viewportWidthPx
        val height = surface.viewportHeightPx
        var replacementWindowChanged = false
        return executeWithVerifiedTarget(
            nativeNode = nativeNode,
            refresh = AccessibilityNodeInfo::refresh,
            isVisible = { it.isVisibleToUser },
            matches = { target != null && it.matches(target, width, height) },
            findReplacement = { matches ->
                findActiveWindowTarget(capture, matches) { replacementWindowChanged = true }
            },
            onTargetChanged = { reason ->
                onTargetChanged(reason)
                if (!replacementWindowChanged && nativeNode?.windowId == capture.windowId &&
                    canReplanAfterTargetChange(capture, proposal, generation)
                ) {
                    transientTargetDrift.set(TargetDrift(surface.captureId, generation))
                }
            },
        ) { effectiveNativeNode ->
            when (proposal.actionKind) {
                ActionKind.TAP, ActionKind.LONG_PRESS, ActionKind.SWIPE, ActionKind.PAY, ActionKind.SEND,
                ActionKind.DELETE, ActionKind.SUBMIT -> {
                    if (surface.coverageIncomplete) {
                        ActionExecutionResult(false, "surface capture coverage is incomplete")
                    } else {
                        dispatchGesture(proposal, capture, target?.bounds, width, height, generation, effectiveNativeNode)
                    }
                }
                ActionKind.TYPE_TEXT -> setText(effectiveNativeNode, target, capture, proposal, generation)
                ActionKind.BACK, ActionKind.HOME, ActionKind.OPEN_QUICK_SETTINGS ->
                    executeGlobalAction(proposal.actionKind, emergencyStopBus, generation) { action ->
                        submitInput(navigation = true) { service.performGlobalAction(action) }
                    }
                else -> ActionExecutionResult(false, "unsupported action kind for mode 1")
            }
        }
    }

    private fun canReplanAfterTargetChange(
        capture: Mode1AccessibilityObserver.TargetSnapshot,
        proposal: ActionProposal,
        generation: Any,
    ): Boolean {
        if (proposal.actionKind !in NODE_ACTIONS ||
            capture.surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED
        ) return false
        val verified = actionVerifier.verify(capture.surface, proposal)
        return verified.accepted && verified.effectiveRiskLevel == RiskLevel.L1_LOW &&
            isDriftWindowActive(capture) && observer.latestTargets === capture &&
            emergencyStopBus.dispatchGeneration() === generation && !Thread.currentThread().isInterrupted
    }

    internal fun isDriftWindowActive(capture: Mode1AccessibilityObserver.TargetSnapshot): Boolean =
        runCatching { isActiveWindow(capture) }.getOrDefault(false)

    private fun dispatchGesture(
        proposal: ActionProposal,
        capture: Mode1AccessibilityObserver.TargetSnapshot,
        target: RectPx?,
        width: Int,
        height: Int,
        generation: Any,
        nativeTarget: AccessibilityNodeInfo?,
    ): ActionExecutionResult {
        @Suppress("DEPRECATION")
        val checked = nativeTarget?.let { it.isCheckable && it.isChecked }
        DeceptiveBillingGuard.evaluate(capture.surface, proposal, strictPolicy(), checked)?.let {
            return DeceptiveBillingGuard.blockedResult(it)
        }
        val (x, y) = proposal.gestureStart(target)
            ?: return ActionExecutionResult(false, "gesture target is outside its bounds")
        if (x !in 0 until width || y !in 0 until height ||
            (target != null && !target.contains(x, y))
        ) {
            return ActionExecutionResult(false, "gesture target is outside its bounds")
        }
        val planner = HumanizedGesturePlanner(
            width,
            height,
            longPressTimeoutMillis = ViewConfiguration.getLongPressTimeout(),
        )
        val gesture = when (proposal.actionKind) {
            ActionKind.LONG_PRESS -> planner.planLongPress(x, y)
            ActionKind.SWIPE -> {
                val swipe = validateSwipeEndpoints(proposal, target, width, height)
                    ?: return ActionExecutionResult(false, "swipe endpoint is outside the verified surface")
                planner.planSwipe(swipe.startX, swipe.startY, swipe.endX, swipe.endY)
            }
            else -> planner.planTap(x, y)
        }
        val path = Path()
        if (proposal.actionKind == ActionKind.SWIPE) {
            for ((index, point) in gesture.points.withIndex()) {
                val pointX = target?.let { point.x.coerceIn(it.left.toFloat(), (it.right - 1).toFloat()) } ?: point.x
                val pointY = target?.let { point.y.coerceIn(it.top.toFloat(), (it.bottom - 1).toFloat()) } ?: point.y
                if (index == 0) path.moveTo(pointX, pointY) else path.lineTo(pointX, pointY)
            }
        } else {
            // A stationary stroke hits the exact point evaluated by Gate 2, including at node edges.
            path.moveTo(x.toFloat(), y.toFloat())
        }
        // Android samples a single stroke by arc length over its total duration.
        val stroke = GestureDescription.StrokeDescription(path, 0L, gesture.durationMillis)
        val description = GestureDescription.Builder().addStroke(stroke).build()
        if (Looper.myLooper() === Looper.getMainLooper()) {
            return ActionExecutionResult(false, "gesture completion requires a worker thread")
        }
        val mode1 = service as? Mode1AccessibilityService
        val inject = {
            var marker: Mode1SyntheticInput.Gesture? = null
            var sent = false
            try {
                awaitGestureResult(
                    emergencyStopBus,
                    generation,
                    proposal.monotonicDeadlineNanos,
                    SystemClock::elapsedRealtimeNanos,
                    TimeUnit.MILLISECONDS.toNanos(gesture.durationMillis),
                ) { finish ->
                    submitInput {
                        marker = mode1?.beginSyntheticGesture(gesture.durationMillis)
                        service.dispatchGesture(description, object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription) = finish(true)
                            override fun onCancelled(gestureDescription: GestureDescription) = finish(false)
                        }, null).also { sent = it }
                    }
                }
            } finally {
                marker?.let { mode1?.finishSyntheticGesture(it, sent) }
            }
        }
        if (mode1 == null) return inject()
        return mode1.withBannerGesturePassThrough(x, y, proposal.monotonicDeadlineNanos) {
            EmergencyStopCapsule.withGesturePassThrough(
                target,
                proposal.monotonicDeadlineNanos,
                gestureStart = gesture.points.firstOrNull()?.let { it.x to it.y },
                gestureEnd = gesture.points.lastOrNull()?.let { it.x to it.y },
            ) {
                if (isActiveWindow(capture)) inject() else ActionExecutionResult(false, "active accessibility window changed")
            }
        }
            ?: ActionExecutionResult(false, "could not prepare the task banner for gesture delivery")
    }

    private fun findActiveWindowTarget(
        capture: Mode1AccessibilityObserver.TargetSnapshot,
        matches: (AccessibilityNodeInfo) -> Boolean,
        onWindowChanged: () -> Unit,
    ): AccessibilityNodeInfo? {
        val root = activeWindowRoot(capture)
        if (root == null) {
            onWindowChanged()
            return null
        }
        val replacement = findUniqueMatchingNode(
            root = root,
            isInWindow = { it.windowId == capture.windowId },
            childCount = { it.childCount },
            getChild = AccessibilityNodeInfo::getChild,
            matches = matches,
        )
        if (!isActiveWindow(capture) || (replacement != null && !replacement.isInCaptureWindow(capture))) {
            onWindowChanged()
            return null
        }
        return replacement
    }

    private fun isActiveWindow(capture: Mode1AccessibilityObserver.TargetSnapshot): Boolean =
        activeWindowRoot(capture) != null

    private fun activeWindowRoot(capture: Mode1AccessibilityObserver.TargetSnapshot): AccessibilityNodeInfo? =
        service.rootInActiveWindow?.takeIf { it.isInCaptureWindow(capture) }

    private fun AccessibilityNodeInfo.isInCaptureWindow(capture: Mode1AccessibilityObserver.TargetSnapshot): Boolean =
        windowId == capture.windowId && packageName?.toString() == capture.surface.packageName

    private fun setText(
        node: AccessibilityNodeInfo?,
        target: PrunedNode?,
        capture: Mode1AccessibilityObserver.TargetSnapshot,
        proposal: ActionProposal,
        generation: Any,
    ): ActionExecutionResult = executeTextAction(
        node = node?.let(::AndroidTextInputNode),
        text = proposal.text,
        windowId = capture.windowId,
        packageName = capture.surface.packageName,
        findInputFocus = { service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let(::AndroidTextInputNode) },
        canSubmitSearch = {
            observer.latestTargets === capture &&
                emergencyStopBus.dispatchGeneration() === generation &&
                actionVerifier.allowsSearchSubmit(capture.surface, proposal, target)
        },
    ) { action ->
        when {
            proposal.monotonicDeadlineNanos <= SystemClock.elapsedRealtimeNanos() ->
                ActionExecutionResult(false, "proposal no longer matches its capture")
            !isActiveWindow(capture) -> ActionExecutionResult(false, "active accessibility window changed")
            else -> dispatchSync(generation) { submitInput(action = action) }
        }
    }

    private fun submitInput(navigation: Boolean = false, action: () -> Boolean): Boolean =
        (service as? Mode1AccessibilityService)?.submitInput(navigation, action = action) ?: action()

    private inline fun dispatchSync(generation: Any, action: () -> Boolean): ActionExecutionResult {
        val outcome = emergencyStopBus.withSyncDispatchGuard(generation, action)
        if (!outcome.admitted) return halted()
        if (outcome.interruptedByStop) {
            return ActionExecutionResult(
                executed = false,
                detail = "sync action interrupted by emergency stop",
                outcomeUnknown = true,
            )
        }
        return ActionExecutionResult(outcome.value == true)
    }

    private fun AccessibilityNodeInfo.matches(target: PrunedNode, width: Int, height: Int): Boolean =
        rawBounds().clamp(width, height) == target.bounds &&
            AccessibilityTreePruner.retainedLabel(text?.toString()) == target.text &&
            AccessibilityTreePruner.retainedLabel(contentDescription?.toString()) == target.contentDescription &&
            className?.toString()?.take(AccessibilityTreePruner.DEFAULT_MAX_TEXT_LENGTH) == target.className &&
            isPassword == target.sensitive && isEditable == target.editable && isClickable == target.clickable

    private fun halted() = ActionExecutionResult(false, "halted by emergency stop")

    private companion object {
        val NODE_ACTIONS = setOf(
            ActionKind.TAP, ActionKind.LONG_PRESS, ActionKind.SWIPE, ActionKind.TYPE_TEXT,
            ActionKind.SEND, ActionKind.DELETE, ActionKind.SUBMIT,
        )
    }
}

internal fun Gate2ActionVerifier.allowsSearchSubmit(
    surface: ObservedSurface,
    proposal: ActionProposal,
    target: PrunedNode?,
): Boolean {
    if (target?.editable != true || target.sensitive ||
        surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED ||
        PaymentAuthSurfaceDetector.isPaymentFlowSurface(surface)
    ) return false
    // Enter submits the field, so the existing submit and payment-context checks also apply.
    val verified = verify(surface, proposal.copy(actionKind = ActionKind.SUBMIT, text = null))
    return verified.accepted && verified.effectiveRiskLevel == RiskLevel.L1_LOW
}

internal fun <Node : Any> executeWithVerifiedTarget(
    nativeNode: Node?,
    refresh: (Node) -> Boolean,
    isVisible: (Node) -> Boolean,
    matches: (Node) -> Boolean,
    findReplacement: ((Node) -> Boolean) -> Node?,
    onTargetChanged: (String) -> Unit,
    dispatch: (Node?) -> ActionExecutionResult,
): ActionExecutionResult {
    if (nativeNode == null) return dispatch(null)
    val reason = when {
        !refresh(nativeNode) -> {
            val replacement = findReplacement { isVisible(it) && matches(it) }
            if (replacement != null) return dispatch(replacement)
            "refresh_failed_unresolved"
        }
        !isVisible(nativeNode) -> "not_visible"
        !matches(nativeNode) -> "mismatch"
        else -> return dispatch(nativeNode)
    }
    onTargetChanged(reason)
    return ActionExecutionResult(false, "accessibility target changed")
}

internal fun <Node : Any> findUniqueMatchingNode(
    root: Node,
    isInWindow: (Node) -> Boolean,
    childCount: (Node) -> Int,
    getChild: (Node, Int) -> Node?,
    matches: (Node) -> Boolean,
): Node? {
    val pending = ArrayDeque<Node>()
    val visited = hashSetOf<Node>()
    pending.addLast(root)
    var remaining = AccessibilityTreePruner.MAX_CAPTURE_NODES - 1
    var match: Node? = null
    while (pending.isNotEmpty()) {
        val node = pending.removeLast()
        if (!isInWindow(node) || !visited.add(node)) continue
        if (matches(node)) {
            if (match != null) return null
            match = node
        }
        // An incomplete traversal cannot establish uniqueness.
        val count = childCount(node)
        if (count > remaining) return null
        remaining -= count
        for (index in 0 until count) {
            pending.addLast(getChild(node, index) ?: return null)
        }
    }
    return match
}

internal interface TextInputNode {
    val windowId: Int
    val packageName: String?
    val isVisibleToUser: Boolean
    val isEditable: Boolean
    val isFocused: Boolean
    val isPassword: Boolean
    val isMultiLine: Boolean
    val isDataSensitive: Boolean
    val inputType: Int
    val hintText: String?
    val viewIdResourceName: String?
    val contentDescription: String?
    val childCount: Int

    fun getChild(index: Int): TextInputNode?
    fun requestFocus(): Boolean
    fun setText(text: String): Boolean
    fun refresh(): Boolean
    fun imeEnterAction(): (() -> Boolean)?
    fun adjacentSearchButtonAction(): (() -> Boolean)? = null
    val screenBounds: RectPx? get() = null
}

private data class AndroidTextInputNode(private val node: AccessibilityNodeInfo) : TextInputNode {
    override val windowId get() = node.windowId
    override val packageName get() = node.packageName?.toString()
    override val isVisibleToUser get() = node.isVisibleToUser
    override val isEditable get() = node.isEditable
    override val isFocused get() = node.isFocused
    override val isPassword get() = node.isPassword
    override val isMultiLine get() = node.isMultiLine
    override val isDataSensitive get() =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && node.isAccessibilityDataSensitive
    override val inputType get() = node.inputType
    override val hintText get() = node.hintText?.toString()
    override val viewIdResourceName get() = node.viewIdResourceName
    override val contentDescription get() = node.contentDescription?.toString()
    override val childCount get() = node.childCount
    override val screenBounds: RectPx?
        get() {
            val r = android.graphics.Rect()
            node.getBoundsInScreen(r)
            return if (r.right > r.left && r.bottom > r.top) RectPx(r.left, r.top, r.right, r.bottom) else null
        }

    override fun getChild(index: Int) = node.getChild(index)?.let(::AndroidTextInputNode)

    override fun requestFocus() = node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

    override fun setText(text: String): Boolean {
        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
    }

    override fun refresh() = node.refresh()

    override fun imeEnterAction(): (() -> Boolean)? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val actionId = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
        if (node.actionList.none { it.id == actionId }) return null
        return { node.performAction(actionId) }
    }

    override fun adjacentSearchButtonAction(): (() -> Boolean)? {
        val targetRect = android.graphics.Rect()
        node.getBoundsInScreen(targetRect)
        val targetCenterY = targetRect.centerY()
        var ancestor = node.parent ?: return null
        var candidate: AccessibilityNodeInfo? = null
        // Walk up to 6 ancestor layers (covering Amap/JD nested search headers) while restricting
        // strictly to the same window and same search header band (|Δy| <= 220px).
        repeat(6) {
            val found = findUniqueAdjacentSearchButton(ancestor, node.windowId, targetCenterY)
            if (found != null) {
                candidate = found
                return@repeat
            }
            ancestor = ancestor.parent ?: return@repeat
        }
        val submitButton = candidate ?: return null
        return { submitButton.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
    }
}

private fun findUniqueAdjacentSearchButton(
    container: AccessibilityNodeInfo,
    windowId: Int,
    targetCenterY: Int,
): AccessibilityNodeInfo? {
    val pending = ArrayDeque<AccessibilityNodeInfo>()
    pending.addLast(container)
    var inspected = 0
    var match: AccessibilityNodeInfo? = null
    val rect = android.graphics.Rect()
    while (pending.isNotEmpty() && inspected++ < 160) {
        val cur = pending.removeFirst()
        if (cur.windowId != windowId) continue
        if (cur.isVisibleToUser && cur.isClickable && !cur.isEditable && !cur.isPassword) {
            val label = listOfNotNull(cur.text?.toString(), cur.contentDescription?.toString())
                .map { normalizeSearchSignal(it).trim() }
                .firstOrNull { it.isNotEmpty() }
            if (label != null && SAFE_SEARCH_SUBMIT_BUTTON.matches(label)) {
                cur.getBoundsInScreen(rect)
                if (kotlin.math.abs(rect.centerY() - targetCenterY) <= 220) {
                    if (match != null && match != cur) return null
                    match = cur
                }
            }
        }
        for (i in 0 until cur.childCount) {
            cur.getChild(i)?.let(pending::addLast)
        }
    }
    return match
}

private const val EDITABLE_TARGET_AND_TEXT_REQUIRED = "editable target and text are required"
private val SAFE_SEARCH_SUBMIT_BUTTON = Regex("^(?:搜索|搜尋|search)$", RegexOption.IGNORE_CASE)
private val SEARCH_FIELD = Regex(
    "(?<![a-z0-9])(?:search(?:bar|box|field|input|view|query|edittext|edit|keyword|text)?|et_search|keyword|query)(?![a-z0-9])|" +
        "搜索|搜尋|搜一下|搜(?:美食|商家|商品|外卖|店|地点|周边)|找(?:店|美食|商家|商品|地点|路线)|查(?:找|地点|公交|路线)|" +
        "输入(?:商家|商品|关键词|目的地|地点)",
    RegexOption.IGNORE_CASE,
)
private val NON_SEARCH_FIELD = Regex(
    "聊天|发送|傳送|回复|回覆|评论|評論|留言|消息|私信|金额|金額|支付|付款|转账|密[码碼]|验证码|驗證碼|" +
        "手机号|手機號|地址|邮箱|郵箱|chat|message|send|reply|comment|amount|pay|checkout|transfer|" +
        "password|passcode|verify|verification|otp|phone|mobile[_ -]?number|address|e[_ -]?mail",
    RegexOption.IGNORE_CASE,
)
private val FINANCIAL_SEARCH_TEXT = Regex(
    "资金|資金|支付|付款|付钱|付費|付费|[转轉][账帳款]|[汇匯]款|收款|打款|扣款|充值|提现|提現|结算|結算|买单|下单|" +
        """\b(?:pay|payments?|transfer|wire|funds?|remit|remittance|checkout|purchase|withdraw|recharge|top[ -]?up)\b""",
    RegexOption.IGNORE_CASE,
)
private val SEARCH_TEXT_LINE_BREAK = Regex("[\r\n\u000B\u000C\u0085\u2028\u2029]")
private val SEARCH_FORMAT_CONTROLS = Regex("\\p{Cf}")
private val CAMEL_CASE_BOUNDARY = Regex("(?<=[a-z0-9])(?=[A-Z])")

private fun TextInputNode.isSafeForSearchSubmit(): Boolean {
    if (isPassword || isMultiLine || isDataSensitive) return false
    val type = inputType
    if (type != InputType.TYPE_NULL && (type and InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) return false
    if (type and (InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE) != 0) return false
    when (type and InputType.TYPE_MASK_VARIATION) {
        InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
        InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT,
        InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS, InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE,
        InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE -> return false
    }
    val labels = listOfNotNull(hintText, contentDescription).map(::normalizeSearchSignal)
    val resourceId = viewIdResourceName?.let(::normalizeSearchSignal)
    val resourceName = resourceId?.substringAfterLast('/')?.replace(CAMEL_CASE_BOUNDARY, " ")
    if (labels.any(NON_SEARCH_FIELD::containsMatchIn) || resourceId?.let(NON_SEARCH_FIELD::containsMatchIn) == true ||
        (labels + listOfNotNull(resourceName)).any {
            val label = MultilingualSafetyTerms.normalize(it.replace('_', ' '))
            MultilingualSafetyTerms.nonSearch.containsMatchIn(label) ||
                MultilingualSafetyTerms.credential.containsMatchIn(label) ||
                MultilingualSafetyTerms.financeField.containsMatchIn(label) ||
                MultilingualSafetyTerms.checkout.containsMatchIn(label)
        }
    ) return false
    return true
}

private fun TextInputNode.isSearchField(): Boolean {
    if (!isSafeForSearchSubmit()) return false
    val labels = listOfNotNull(hintText, contentDescription).map(::normalizeSearchSignal)
    val resourceId = viewIdResourceName?.let(::normalizeSearchSignal)
    val resourceName = resourceId?.substringAfterLast('/')?.replace(CAMEL_CASE_BOUNDARY, " ")?.replace('_', ' ')
    return (labels + listOfNotNull(resourceName)).any {
        SEARCH_FIELD.containsMatchIn(it) || MultilingualSafetyTerms.search.containsMatchIn(MultilingualSafetyTerms.normalize(it))
    }
}

private fun isSearchText(text: String): Boolean {
    val normalized = normalizeSearchSignal(text)
    return normalized.isNotBlank() && !SEARCH_TEXT_LINE_BREAK.containsMatchIn(normalized) &&
        !FINANCIAL_SEARCH_TEXT.containsMatchIn(normalized) && !FinancialActionRisk.requiresApproval(normalized) &&
        !MultilingualSafetyTerms.isDirectFinancialCommand(normalized) &&
        !MultilingualSafetyTerms.credential.containsMatchIn(MultilingualSafetyTerms.normalize(normalized))
}

private fun normalizeSearchSignal(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFKC).replace(SEARCH_FORMAT_CONTROLS, "")

internal fun executeTextAction(
    node: TextInputNode?,
    text: String?,
    windowId: Int,
    packageName: String,
    findInputFocus: () -> TextInputNode?,
    canSubmitSearch: () -> Boolean,
    dispatch: (() -> Boolean) -> ActionExecutionResult,
): ActionExecutionResult {
    if (text == null) return ActionExecutionResult(false, EDITABLE_TARGET_AND_TEXT_REQUIRED)
    val target = when {
        node == null -> findInputFocus()?.takeIf {
            it.isInWindow(windowId, packageName) && it.isVisibleToUser && it.isEditable
        }
        !node.isInWindow(windowId, packageName) -> null
        node.isEditable -> node.takeIf { it.isVisibleToUser }
        else -> findUniqueEditableDescendant(node, windowId, packageName)
    } ?: return ActionExecutionResult(false, EDITABLE_TARGET_AND_TEXT_REQUIRED)

    var effectiveTarget = target
    if (!effectiveTarget.isFocused) {
        val focus = dispatch(effectiveTarget::requestFocus)
        // A framework focus refusal has no detail and still permits ACTION_SET_TEXT.
        if (!focus.executed && focus.detail != null) return focus
        if (!effectiveTarget.isFocused) {
            resolveOverlappingFocusedTarget(effectiveTarget, windowId, packageName, findInputFocus)?.let {
                effectiveTarget = it
            }
        }
    }
    val preVerifiedAdjacentSearch = isSearchText(text) &&
        target.isSafeForSearchSubmit() && effectiveTarget.isSafeForSearchSubmit() &&
        (effectiveTarget.adjacentSearchButtonAction() != null || target.adjacentSearchButtonAction() != null)
    val wasSearchField = isSearchText(text) &&
        effectiveTarget.isSafeForSearchSubmit() &&
        (target.isSearchField() || effectiveTarget.isSearchField() || preVerifiedAdjacentSearch)
    var written = dispatch { effectiveTarget.setText(text) }
    if (!written.executed && written.detail == null) {
        val sibling = resolveOverlappingFocusedTarget(effectiveTarget, windowId, packageName, findInputFocus)
        if (sibling != null) {
            effectiveTarget = sibling
            written = dispatch { effectiveTarget.setText(text) }
        }
    }
    if (!written.executed) return written

    val detail = try {
        // Re-verify target safety after setText+refresh; allow pre-verified search identity when apps clear hintText upon typing.
        val readyForSubmit = wasSearchField && effectiveTarget.refresh() &&
            effectiveTarget.isInWindow(windowId, packageName) && effectiveTarget.isVisibleToUser &&
            effectiveTarget.isEditable && effectiveTarget.isFocused && effectiveTarget.isSafeForSearchSubmit() && canSubmitSearch()
        val enter = if (readyForSubmit) effectiveTarget.imeEnterAction() else null
        var submitted = if (enter != null) dispatch(enter) else null
        if (readyForSubmit && (submitted == null || (!submitted.executed && !submitted.outcomeUnknown))) {
            val adjacentBtn = effectiveTarget.adjacentSearchButtonAction() ?: target.adjacentSearchButtonAction()
            if (adjacentBtn != null) {
                submitted = dispatch(adjacentBtn)
            }
        }
        when {
            submitted?.executed == true -> "search_submit_succeeded"
            submitted?.outcomeUnknown == true -> "search_submit_unconfirmed"
            submitted != null && submitted.detail == null -> "search_submit_rejected"
            else -> "search_submit_skipped"
        }
    } catch (_: RuntimeException) {
        "search_submit_failed"
    }
    return written.copy(detail = detail)
}

private const val OVERLAPPING_EDIT_TEXT_MIN_IOU = 0.85

private fun resolveOverlappingFocusedTarget(
    target: TextInputNode,
    windowId: Int,
    packageName: String,
    findInputFocus: () -> TextInputNode?,
): TextInputNode? {
    val targetBounds = target.screenBounds ?: return null
    val focused = findInputFocus() ?: return null
    if (focused === target || focused == target) return null
    if (!focused.isInWindow(windowId, packageName) || !focused.isVisibleToUser ||
        !focused.isEditable || !focused.isFocused || focused.isPassword || focused.isDataSensitive
    ) return null
    return focused.takeIf { overlapsStrongly(targetBounds, focused.screenBounds) }
}

private fun overlapsStrongly(a: RectPx?, b: RectPx?): Boolean {
    if (a == null || b == null) return false
    val interLeft = maxOf(a.left, b.left)
    val interTop = maxOf(a.top, b.top)
    val interRight = minOf(a.right, b.right)
    val interBottom = minOf(a.bottom, b.bottom)
    val interW = (interRight - interLeft).coerceAtLeast(0).toLong()
    val interH = (interBottom - interTop).coerceAtLeast(0).toLong()
    val interArea = interW * interH
    if (interArea <= 0L) return false
    val areaA = a.width.toLong() * a.height.toLong()
    val areaB = b.width.toLong() * b.height.toLong()
    val unionArea = areaA + areaB - interArea
    return unionArea > 0L && interArea.toDouble() / unionArea.toDouble() >= OVERLAPPING_EDIT_TEXT_MIN_IOU
}

private fun TextInputNode.isInWindow(windowId: Int, packageName: String): Boolean =
    this.windowId == windowId && this.packageName == packageName

private fun findUniqueEditableDescendant(
    wrapper: TextInputNode,
    windowId: Int,
    packageName: String,
): TextInputNode? {
    val pending = ArrayDeque<TextInputNode>()
    val visited = hashSetOf(wrapper)
    pending.addLast(wrapper)
    var remaining = AccessibilityTreePruner.MAX_CAPTURE_NODES - 1
    var editable: TextInputNode? = null
    while (pending.isNotEmpty()) {
        val parent = pending.removeLast()
        val childCount = parent.childCount
        if (childCount > remaining) return null
        remaining -= childCount
        for (index in 0 until childCount) {
            // A missing child leaves the uniqueness check incomplete.
            val child = parent.getChild(index) ?: return null
            if (!child.isInWindow(windowId, packageName) || !visited.add(child)) continue
            pending.addLast(child)
            if (child.isVisibleToUser && child.isEditable) {
                if (editable != null) return null
                editable = child
            }
        }
    }
    return editable
}

internal data class SwipeEndpoints(
    val startX: Int,
    val startY: Int,
    val endX: Int,
    val endY: Int,
)

internal fun validateSwipeEndpoints(
    proposal: ActionProposal,
    target: RectPx?,
    viewportWidth: Int,
    viewportHeight: Int,
): SwipeEndpoints? {
    if (viewportWidth <= 0 || viewportHeight <= 0) return null
    val (startX, startY) = proposal.gestureStart(target) ?: return null
    val endX = proposal.metadata["endXPx"]?.toIntOrNull() ?: return null
    val endY = proposal.metadata["endYPx"]?.toIntOrNull() ?: return null
    if (startX !in 0 until viewportWidth || startY !in 0 until viewportHeight) return null
    if (endX !in 0 until viewportWidth || endY !in 0 until viewportHeight) return null
    if (target != null && (!target.contains(startX, startY) || !target.contains(endX, endY))) return null
    if (startX == endX && startY == endY) return null
    return SwipeEndpoints(startX, startY, endX, endY)
}

internal fun globalActionIdFor(kind: ActionKind): Int? = when (kind) {
    ActionKind.BACK -> AccessibilityService.GLOBAL_ACTION_BACK
    ActionKind.HOME -> AccessibilityService.GLOBAL_ACTION_HOME
    ActionKind.OPEN_QUICK_SETTINGS -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
    else -> null
}

internal fun executeGlobalAction(
    kind: ActionKind,
    emergencyStopBus: EmergencyStopBus,
    generation: Any,
    performGlobalAction: (Int) -> Boolean,
): ActionExecutionResult {
    val actionId = globalActionIdFor(kind)
        ?: return ActionExecutionResult(false, "unsupported action kind for mode 1")
    val outcome = emergencyStopBus.withSyncDispatchGuard(generation) {
        performGlobalAction(actionId)
    }
    if (!outcome.admitted) return ActionExecutionResult(false, "halted by emergency stop")
    if (outcome.interruptedByStop) {
        return ActionExecutionResult(
            executed = false,
            detail = "sync action interrupted by emergency stop",
            outcomeUnknown = true,
        )
    }
    return ActionExecutionResult(outcome.value == true)
}

private enum class GestureWaitOutcome {
    COMPLETED,
    CANCELLED,
    STOPPED,
}

internal fun awaitGestureResult(
    bus: EmergencyStopBus,
    generation: Any,
    deadlineNanos: Long,
    now: () -> Long,
    gestureDurationNanos: Long = 0L,
    submit: ((Boolean) -> Unit) -> Boolean,
): ActionExecutionResult {
    val result = CompletableFuture<GestureWaitOutcome>()
    val onStop: () -> Unit = {
        if (bus.dispatchGeneration() !== generation) result.complete(GestureWaitOutcome.STOPPED)
    }
    bus.addListener(onStop)
    var submitted = false
    try {
        val dispatched = bus.withDispatchGuard(generation) {
            if (deadlineNanos - now() <= gestureDurationNanos) {
                null
            } else {
                submit { completed ->
                    result.complete(
                        if (completed) GestureWaitOutcome.COMPLETED else GestureWaitOutcome.CANCELLED,
                    )
                }
            }
        }
        when (dispatched) {
            null -> return ActionExecutionResult(false, "gesture stopped before dispatch")
            false -> return ActionExecutionResult(false, "gesture dispatch rejected")
            true -> submitted = true
        }
        // Strictly outside the dispatch lock: await completion callback without blocking triggerKill().
        val outcome = result.get((deadlineNanos - now()).coerceAtLeast(0L), TimeUnit.NANOSECONDS)
        if (outcome == GestureWaitOutcome.STOPPED ||
            Thread.currentThread().isInterrupted ||
            bus.dispatchGeneration() !== generation ||
            now() >= deadlineNanos
        ) {
            return ActionExecutionResult(
                executed = false,
                detail = "gesture stopped before confirmation",
                outcomeUnknown = true,
            )
        }
        return when (outcome) {
            GestureWaitOutcome.COMPLETED -> ActionExecutionResult(true, "gesture completed")
            // Once dispatchGesture returns true, the OS accepted the stroke and partial touch
            // delivery (for example a long press or down event) may already have taken effect.
            GestureWaitOutcome.CANCELLED -> ActionExecutionResult(false, "gesture cancelled after system acceptance", outcomeUnknown = true)
            GestureWaitOutcome.STOPPED -> ActionExecutionResult(false, "gesture stopped before confirmation", outcomeUnknown = true)
        }
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        return ActionExecutionResult(false, "gesture interrupted", outcomeUnknown = submitted)
    } catch (_: TimeoutException) {
        return ActionExecutionResult(false, "gesture completion deadline exceeded", outcomeUnknown = submitted)
    } finally {
        bus.removeListener(onStop)
    }
}
