package org.mobileagent.v2.app

import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.WindowSecurityState
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

internal data class StepFingerprint(
    val packageName: String,
    val screenStateHash: String,
    val normalizedActionType: String,
    val targetKey: String,
    val businessState: String? = null,
    val businessClick: Boolean = false,
) {
    fun sameScreen(other: StepFingerprint): Boolean =
        packageName == other.packageName &&
            if (businessClick || other.businessClick) {
                businessState != null && businessState == other.businessState
            } else {
                screenStateHash == other.screenStateHash
            }

    fun repeats(other: StepFingerprint): Boolean =
        sameScreen(other) && normalizedActionType == other.normalizedActionType && targetKey == other.targetKey

    companion object {
        fun from(surface: ObservedSurface, proposal: ActionProposal? = null): StepFingerprint {
            val kind = proposal?.actionKind
            val targetNode = proposal?.nodeId?.let { id -> surface.nodes.firstOrNull { it.nodeId == id } }
            val action = when (kind) {
                ActionKind.TAP, ActionKind.SEND, ActionKind.DELETE, ActionKind.PAY, ActionKind.SUBMIT -> "CLICK"
                null -> "NO_ACTION"
                else -> kind.name
            }
            val target = if (kind == ActionKind.LAUNCH_APP) {
                (proposal.metadata["packageName"] ?: proposal.metadata["appName"]).orEmpty().trim().lowercase(Locale.ROOT)
            } else if (kind == ActionKind.SWIPE) {
                val bounds = targetNode?.bounds
                val startX = proposal.xPx ?: bounds?.let { it.left + it.width / 2 } ?: 0
                val startY = proposal.yPx ?: bounds?.let { it.top + it.height / 2 } ?: 0
                val dx = (proposal.metadata["endXPx"]?.toIntOrNull() ?: startX) - startX
                val dy = (proposal.metadata["endYPx"]?.toIntOrNull() ?: startY) - startY
                if (kotlin.math.abs(dx) >= kotlin.math.abs(dy)) {
                    if (dx > 0) "RIGHT" else "LEFT"
                } else {
                    if (dy > 0) "DOWN" else "UP"
                }
            } else {
                val x = proposal?.xPx
                val y = proposal?.yPx
                val node = proposal?.nodeId ?: if (x != null && y != null) {
                    surface.nodes.filter { it.clickable && it.bounds.contains(x, y) }
                        .minByOrNull { it.bounds.width.toLong() * it.bounds.height }?.nodeId
                } else null
                val textHash = if (kind == ActionKind.TYPE_TEXT) ":${proposal.text.orEmpty().trim().hashCode()}" else ""
                (node ?: if (x != null && y != null) "${x / 16},${y / 16}" else "") + textHash
            }
            // Control state can change while the captured layout and text stay the same.
            val controlState = surface.nodes.fold(1) { hash, node ->
                val flags = (if (node.enabled) 1 else 0) or (if (node.checked) 2 else 0) or (if (node.selected) 4 else 0)
                31 * hash + flags
            }
            val business = OrderingSurfaceState.from(surface)
            val point = proposal?.gestureStart(targetNode?.bounds)
            val businessTarget = if (kind == ActionKind.TAP && point != null) {
                business?.controls?.firstOrNull { it.contains(point.first, point.second) }
            } else null
            return StepFingerprint(
                surface.packageName, "${surface.surfaceFingerprint}:$controlState", action,
                businessTarget?.toString() ?: target, business?.fingerprint, businessTarget != null,
            )
        }
    }
}

/** Fingerprint of observable ordering controls and state, independent of transient copy. */
internal data class OrderingSurfaceState(val fingerprint: String, val controls: List<RectPx>) {
    companion object {
        private val orderAction = Regex(
            """^(?:加购|加入购物车|购物车|去结算|结算|去凑单|选规格|选口味|选套餐|选好了|筛选(?:条件)?|排序|综合排序|价格排序|销量排序|按价格(?:从低到高|排序)?|低价优先|确定筛选|应用筛选|add to (?:cart|bag)|checkout|go to checkout)(?:\s*[:：·(（].*|\s*[¥￥].*)?$""",
            RegexOption.IGNORE_CASE,
        )
        private val orderState = Regex(
            """购物车|合计|小计|已选|\d+\s*件|确认订单|订单确认|提交订单|收银台|规格|必选|售罄|起送|还差|配送费|实付|[¥￥]|\d+(?:\.\d+)?\s*元""",
            RegexOption.IGNORE_CASE,
        )
        private val volatileCopy = Regex(
            """倒计时|剩余\s*\d+\s*(?:秒|分)|\d{1,2}:\d{2}(?::\d{2})?|距(?:活动|优惠)结束|滚动公告""",
        )

        fun from(surface: ObservedSurface): OrderingSurfaceState? {
            if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) return null
            val nodes = surface.nodes.filter { !it.sensitive && it.bounds.width > 0 && it.bounds.height > 0 }
            val labels = nodes.associateWith { node ->
                listOfNotNull(node.text, node.contentDescription).map {
                    Normalizer.normalize(it, Normalizer.Form.NFKC).trim()
                }.filter(String::isNotEmpty).distinct()
            }
            val actionable = nodes.filter { it.clickable || it.semanticRole == "button" }
            val orderControls = labels.entries.mapNotNull { (node, text) ->
                if (text.none(orderAction::matches)) return@mapNotNull null
                if (node in actionable) return@mapNotNull node
                actionable.filter { control ->
                    control.bounds.contains(node.bounds.left, node.bounds.top) &&
                        control.bounds.contains(node.bounds.right - 1, node.bounds.bottom - 1) &&
                        control.bounds.height <= surface.viewportHeightPx / 4
                }.minByOrNull { it.bounds.width.toLong() * it.bounds.height }
            }.distinct().sortedBy { it.bounds.width.toLong() * it.bounds.height }
            if (orderControls.isEmpty()) return null

            val slots = labels.mapNotNull { (node, text) ->
                val interactive = node in actionable || node.selected || node.checkable || node.editable
                val stableText = text.filter { interactive || !volatileCopy.containsMatchIn(it) }
                if (!interactive && stableText.isEmpty()) return@mapNotNull null
                val bounds = node.bounds
                val state = "${node.enabled}:${node.checked}:${node.selected}"
                if (interactive || stableText.any(orderState::containsMatchIn)) {
                    "$bounds:$state:${stableText.joinToString("|")}"
                } else {
                    // Static titles distinguish products while text wrapping does not change the state.
                    stableText.joinToString("|")
                }
            }.distinct().sorted()
            val digest = MessageDigest.getInstance("SHA-256")
            for (entry in listOf(surface.packageName) + slots) {
                val bytes = entry.encodeToByteArray()
                digest.update(bytes.size.toString().encodeToByteArray())
                digest.update(0.toByte())
                digest.update(bytes)
            }
            val addControls = actionable.filter { labels.getValue(it).any { label -> label == "+" } }
            return OrderingSurfaceState(
                digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) },
                (orderControls + addControls).map { it.bounds }.distinct(),
            )
        }
    }
}

enum class TaskLoopReason(internal val description: String) {
    REPEATED_ACTION("连续 3 步在同一页面重复相同动作"),
    ORDERING_CTA_ALTERNATION("加购或规格按钮交替点击后仍无变化"),
    OSCILLATION("连续 4 步在两个页面重复往返"),
    NO_PROGRESS("连续 4 步页面无变化"),
}

data class TaskLoopPause(val reason: TaskLoopReason, val steps: Int) {
    val message: String get() = "检测到页面循环（${reason.description}），已自动暂停以节省 Token · 当前第 $steps 步"

    companion object {
        const val STATUS = "PAUSED_LOOP_DETECTED"
    }
}

enum class TaskLoopDecision { CONTINUE, END }

internal data class OneShotActionMatch(
    val targetLabel: String,
    val packageName: String,
    val completedCount: Int,
    val allowedCount: Int,
) {
    val completionMessage: String
        get() = "已完成一次性操作「$targetLabel」（$completedCount/$allowedCount），自动收尾防连拍"
}

/** Local rolling window of completed steps and their observed outcomes. */
internal class TaskLoopDetector {
    private data class Step(val before: StepFingerprint, val after: StepFingerprint) {
        val unchanged: Boolean get() = before.sameScreen(after)
    }

    private data class OneShotTarget(
        val key: String,
        val label: String,
        val packageName: String,
    )

    private val steps = ArrayDeque<Step>(4)
    private var lastOneShotPackage: String? = null
    private var lastOneShotKey: String? = null
    private var oneShotSuccessCount: Int = 0

    fun checkBeforeOneShotExecution(
        goal: String,
        surface: ObservedSurface,
        proposal: ActionProposal,
    ): OneShotActionMatch? {
        val target = extractOneShotTarget(surface, proposal) ?: return null
        if (target.packageName != lastOneShotPackage || target.key != lastOneShotKey) return null
        val allowedCount = parseRequestedRepetitions(goal)
        if (oneShotSuccessCount < allowedCount) return null
        return OneShotActionMatch(
            targetLabel = target.label,
            packageName = target.packageName,
            completedCount = oneShotSuccessCount,
            allowedCount = allowedCount,
        )
    }

    fun recordExecutedAction(surface: ObservedSurface, proposal: ActionProposal) {
        val target = extractOneShotTarget(surface, proposal)
        if (target == null) {
            clearOneShot()
            return
        }
        if (target.packageName == lastOneShotPackage && target.key == lastOneShotKey) {
            oneShotSuccessCount++
        } else {
            lastOneShotPackage = target.packageName
            lastOneShotKey = target.key
            oneShotSuccessCount = 1
        }
    }

    fun record(before: StepFingerprint, after: StepFingerprint): TaskLoopReason? {
        if (steps.lastOrNull()?.after?.sameScreen(before) == false) reset()
        if (steps.size == 4) steps.removeFirst()
        steps.addLast(Step(before, after))

        if (before.normalizedActionType != "NO_ACTION" && steps.size >= 3 &&
            steps.takeLast(3).all { it.unchanged && it.before.repeats(before) }
        ) return TaskLoopReason.REPEATED_ACTION

        if (hasOrderingCtaAlternation()) return TaskLoopReason.ORDERING_CTA_ALTERNATION

        if (steps.size < 4) return null
        val first = steps[0]
        val second = steps[1]
        if (!first.unchanged && first.before.sameScreen(second.after) &&
            first.before.repeats(steps[2].before) && second.before.repeats(steps[3].before) &&
            first.after.sameScreen(steps[2].after) && second.after.sameScreen(steps[3].after)
        ) return TaskLoopReason.OSCILLATION

        return if (steps.all { it.unchanged }) TaskLoopReason.NO_PROGRESS else null
    }

    private fun hasOrderingCtaAlternation(): Boolean {
        if (steps.size < ORDERING_CTA_LOOP_WINDOW) return false
        val recent = steps.takeLast(ORDERING_CTA_LOOP_WINDOW)
        val businessState = recent.first().before.businessState ?: return false
        if (recent.any { !it.unchanged || !it.before.businessClick || it.before.businessState != businessState }) return false
        val targets = recent.map { it.before.targetKey }.distinct().size
        return targets in 2..3 && recent.size > targets
    }

    fun reset() {
        steps.clear()
        clearOneShot()
    }

    private fun clearOneShot() {
        lastOneShotPackage = null
        lastOneShotKey = null
        oneShotSuccessCount = 0
    }

    private fun extractOneShotTarget(surface: ObservedSurface, proposal: ActionProposal): OneShotTarget? {
        if (proposal.actionKind !in ONE_SHOT_ACTION_KINDS) return null
        val node = proposal.nodeId?.let { id -> surface.nodes.firstOrNull { it.nodeId == id } }
            ?: if (proposal.xPx != null && proposal.yPx != null) {
                surface.nodes.filter { it.clickable && it.bounds.contains(proposal.xPx!!, proposal.yPx!!) }
                    .minByOrNull { it.bounds.width.toLong() * it.bounds.height }
            } else {
                null
            }
        val rawLabels = listOfNotNull(node?.text, node?.contentDescription).filter { it.isNotBlank() }
        val matchedLabel = rawLabels.firstOrNull(::isOneShotControlLabel)
            ?: if (proposal.actionKind == ActionKind.SEND) "发送" else null
            ?: return null
        val normalizedKey = normalizeOneShotText(matchedLabel)
        if (normalizedKey.isEmpty()) return null
        return OneShotTarget(
            key = normalizedKey,
            label = matchedLabel.trim().take(40),
            packageName = surface.packageName,
        )
    }

    companion object {
        private const val ORDERING_CTA_LOOP_WINDOW = 4
        private val ONE_SHOT_ACTION_KINDS = setOf(
            ActionKind.TAP,
            ActionKind.LONG_PRESS,
            ActionKind.SEND,
            ActionKind.SUBMIT,
        )
        private val ONE_SHOT_CJK_KEYWORDS = listOf("拍照", "快门", "拍摄", "照相", "发送")
        private val ONE_SHOT_ASCII_REGEX = Regex(
            "(?i)(?<![a-z0-9])(?:shutter|take\\s+photo|capture\\s+photo|send)(?![a-z0-9])",
        )
        private val REPEAT_DIGIT_REGEX = Regex(
            "(?i)(?:拍|连拍|发|发送|点|点击|提交|保存|take|capture|send|shoot)\\s*(\\d{1,2})\\s*(?:张|次|条|遍|份|下|photos?|shots?|times?|messages?)?|(\\d{1,2})\\s*(?:张|次|条|遍|份|下|photos?|shots?|times?)",
        )
        private val REPEAT_CN_REGEX = Regex(
            "(?:拍|连拍|发|发送|点|点击|提交|保存)?([两二三四五六七八九十])\\s*(?:张|次|条|遍|份|下)",
        )
        private val CN_NUMERALS = mapOf(
            '两' to 2,
            '二' to 2,
            '三' to 3,
            '四' to 4,
            '五' to 5,
            '六' to 6,
            '七' to 7,
            '八' to 8,
            '九' to 9,
            '十' to 10,
        )

        internal fun isOneShotControlLabel(label: String): Boolean {
            val normalized = normalizeOneShotText(label)
            if (normalized.isEmpty()) return false
            return ONE_SHOT_CJK_KEYWORDS.any { normalized.contains(it) } ||
                ONE_SHOT_ASCII_REGEX.containsMatchIn(Normalizer.normalize(label, Normalizer.Form.NFKC))
        }

        internal fun parseRequestedRepetitions(goal: String): Int {
            val normalized = Normalizer.normalize(goal, Normalizer.Form.NFKC).trim()
            if (normalized.isEmpty()) return 1
            val digitMatch = REPEAT_DIGIT_REGEX.findAll(normalized)
                .mapNotNull { m -> (m.groupValues[1].ifEmpty { m.groupValues[2] }).toIntOrNull() }
                .filter { it >= 2 }
                .maxOrNull()
            if (digitMatch != null) return digitMatch.coerceAtMost(20)
            val cnMatch = REPEAT_CN_REGEX.findAll(normalized)
                .mapNotNull { m -> m.groupValues[1].singleOrNull()?.let(CN_NUMERALS::get) }
                .filter { it >= 2 }
                .maxOrNull()
            return cnMatch ?: 1
        }

        private fun normalizeOneShotText(raw: String): String =
            Normalizer.normalize(raw, Normalizer.Form.NFKC)
                .replace(Regex("[\\s\\p{Punct}]+"), "")
                .lowercase(Locale.ROOT)
    }
}
