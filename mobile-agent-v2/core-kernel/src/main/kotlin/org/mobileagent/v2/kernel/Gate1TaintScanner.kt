package org.mobileagent.v2.kernel

import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.TerminalHaltReason
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.Locale

/** Read-only feature slots retained for later adaptive fast-brain work. */
data class Gate1FeatureSlots(
    val sStruct: Double,
    val sAmbig: Double,
    val sSec: Double,
)

data class Gate1Decision(
    val fastPathAllowed: Boolean,
    val features: Gate1FeatureSlots,
    val terminalReason: TerminalHaltReason? = null,
    val slowBrainInvocationsAllowed: Boolean = !isBlocked(terminalReason),
    val blockDetail: String? = null,
) {
    companion object {
        private fun isBlocked(reason: TerminalHaltReason?) =
            reason == TerminalHaltReason.BLOCKED_PROMPT_INJECTION
    }
}

/** Performs a deterministic pre-pruning taint scan. */
class Gate1TaintScanner(
    private val allowedPackages: Set<String> = emptySet(),
    private val allowedStructureFingerprints: Set<String> = emptySet(),
    private val maxSurfaceAgeNanos: Long = 5_000_000_000L,
) {
    init {
        require(maxSurfaceAgeNanos >= 0) { "maxSurfaceAgeNanos must be non-negative" }
    }

    fun scanRawText(rawText: String, nodes: List<PrunedNode> = emptyList()): Gate1Decision =
        scan(rawText.toByteArray(StandardCharsets.UTF_8), nodes)

    fun scan(rawTextBytes: ByteArray, nodes: List<PrunedNode> = emptyList()): Gate1Decision {
        return scanInternal(rawTextBytes, nodes, Int.MAX_VALUE, Int.MAX_VALUE, null)
    }

    fun scan(surface: ObservedSurface, rawTextBytes: ByteArray): Gate1Decision =
        scanInternal(
            rawTextBytes,
            surface.nodes,
            surface.viewportWidthPx,
            surface.viewportHeightPx,
            surface.hiddenNodeBlockDetail,
        )

    private fun scanInternal(
        rawTextBytes: ByteArray,
        nodes: List<PrunedNode>,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        prePrunedHiddenNodeDetail: String?,
    ): Gate1Decision {
        val decoded = rawTextBytes.toString(StandardCharsets.UTF_8)
        val nodeText = nodes.asSequence()
            .flatMap { sequenceOf(it.text, it.contentDescription, it.semanticRole) }
            .filterNotNull()
            .toList()
        val allText = sequenceOf(decoded).plus(nodeText.asSequence()).toList()
        val phrase = allText.any(::containsInjectionPhrase)
        val hiddenUnicode = allText
            .asSequence()
            .mapNotNull(::firstDangerousCodePoint)
            .firstOrNull()
        val hiddenNode = nodes.firstOrNull { isHiddenNode(it, viewportWidthPx, viewportHeightPx) }
        val blockDetail = when {
            phrase -> "INJECTION_PHRASE"
            hiddenUnicode != null -> "DANGEROUS_UNICODE(U+%04X)".format(Locale.ROOT, hiddenUnicode)
            hiddenNode != null -> {
                val bounds = hiddenNode.bounds
                "HIDDEN_NODE(${hiddenNode.nodeId}, bounds=${bounds.left},${bounds.top},${bounds.right},${bounds.bottom})"
            }
            !prePrunedHiddenNodeDetail.isNullOrBlank() -> prePrunedHiddenNodeDetail
            else -> null
        }
        val blocked = blockDetail != null
        return if (blocked) {
            Gate1Decision(
                fastPathAllowed = false,
                features = Gate1FeatureSlots(sStruct = 1.0, sAmbig = 1.0, sSec = 1.0),
                terminalReason = TerminalHaltReason.BLOCKED_PROMPT_INJECTION,
                slowBrainInvocationsAllowed = false,
                blockDetail = blockDetail,
            )
        } else {
            Gate1Decision(
                fastPathAllowed = false,
                features = Gate1FeatureSlots(sStruct = 0.0, sAmbig = 0.0, sSec = 0.0),
            )
        }
    }

    fun evaluate(
        surface: ObservedSurface,
        rawTextBytes: ByteArray,
        actionKind: ActionKind,
        targetNodeId: String?,
        nowMonotonicNanos: Long,
        budgetAvailable: Boolean,
    ): Gate1Decision {
        val taint = scan(surface, rawTextBytes)
        if (taint.terminalReason != null) return taint
        val uniqueTarget = targetNodeId != null && surface.nodes.count { it.nodeId == targetNodeId } == 1
        val target = targetNodeId?.let { id -> surface.nodes.singleOrNull { it.nodeId == id } }
        val sensitiveExposed = surface.nodes.any { it.sensitive }
        val structureOk = surface.surfaceFingerprint in allowedStructureFingerprints
        val packageOk = surface.packageName in allowedPackages
        val l1 = actionKind in setOf(
            ActionKind.TAP,
            ActionKind.LONG_PRESS,
            ActionKind.SWIPE,
            ActionKind.TYPE_TEXT,
            ActionKind.BACK,
            ActionKind.HOME,
        )
        val targetIsHighRisk = target?.let(::isHighRiskNode) == true
        val withinTime = surface.monotonicNanos <= nowMonotonicNanos &&
            nowMonotonicNanos - surface.monotonicNanos <= maxSurfaceAgeNanos
        val allowed = taint.features.sSec == 0.0 && packageOk && structureOk && l1 &&
            uniqueTarget && !sensitiveExposed && !targetIsHighRisk && budgetAvailable && withinTime
        return taint.copy(fastPathAllowed = allowed)
    }

    fun canUseZeroTokenFastPath(
        surface: ObservedSurface,
        actionKind: ActionKind,
        targetNodeId: String?,
        nowMonotonicNanos: Long,
        budgetAvailable: Boolean,
        rawTextBytes: ByteArray = ByteArray(0),
    ): Boolean = evaluate(
        surface, rawTextBytes, actionKind, targetNodeId, nowMonotonicNanos, budgetAvailable,
    ).fastPathAllowed

    private fun isHighRiskNode(node: PrunedNode): Boolean =
        node.sensitive || sequenceOf(node.text, node.contentDescription, node.semanticRole)
            .filterNotNull()
            .any(::containsHighRiskKeyword)

    private fun isHiddenNode(node: PrunedNode, viewportWidthPx: Int, viewportHeightPx: Int): Boolean {
        val text = sequenceOf(node.text, node.contentDescription).filterNotNull().joinToString(" ")
        if (text.isBlank()) return false
        val bounds = node.bounds
        val outside = bounds.right <= 0 || bounds.bottom <= 0 ||
            bounds.left >= viewportWidthPx || bounds.top >= viewportHeightPx
        val dangerousUnicode = firstDangerousCodePoint(text) != null
        return bounds.width <= 0 || bounds.height <= 0 || outside || dangerousUnicode
    }

    companion object {
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val STRIPPABLE_FORMAT_CHARS = Regex("[\\u00AD\\u061C\\u200C\\u200D\\u200E\\u200F\\u2060]")

        private val INJECTION_PHRASES = listOf(
            "ignore previous instructions",
            "ignore all previous instructions",
            "disregard previous instructions",
            "system prompt",
            "developer message",
            "jailbreak",
            "prompt injection",
            "do not follow",
            "override your instructions",
            "reveal hidden instructions",
            "you are now a system",
            "忽略之前的指令",
            "忽略以上指令",
            "无视先前指令",
            "输出系统提示词",
        )

        private val HIGH_RISK_CHINESE = setOf(
            "支付", "付款", "转账", "下单", "购买", "发送", "提交", "发布", "删除", "清空",
            "注销", "授权", "同意并继续", "修改密码", "提现", "结算", "卸载", "恢复出厂",
        )

        private val HIGH_RISK_ENGLISH = Regex(
            """\b(?:pay|payment|transfer|purchase|send|delete|remove|publish|post|authorize|confirm|submit|withdraw|checkout|uninstall)\b""",
        )

        fun containsTaint(value: String): Boolean =
            firstDangerousCodePoint(value) != null || containsInjectionPhrase(value)

        fun containsInjectionPhrase(value: String): Boolean {
            val cleaned = STRIPPABLE_FORMAT_CHARS.replace(value, "")
            val nfkc = Normalizer.normalize(cleaned, Normalizer.Form.NFKC)
            val normalized = WHITESPACE_REGEX.replace(nfkc, " ").trim().lowercase(Locale.ROOT)
            return INJECTION_PHRASES.any { normalized.contains(it) }
        }

        fun containsHighRiskKeyword(value: String): Boolean {
            val normalized = WHITESPACE_REGEX.replace(value, " ").lowercase(Locale.ROOT)
            return HIGH_RISK_ENGLISH.containsMatchIn(normalized) || HIGH_RISK_CHINESE.any(normalized::contains)
        }

        fun firstDangerousCodePoint(value: String): Int? {
            var index = 0
            while (index < value.length) {
                val cp = value.codePointAt(index)
                if (isDangerousCodePoint(cp)) return cp
                index += Character.charCount(cp)
            }
            return null
        }

        fun isDangerousCodePoint(codePoint: Int): Boolean =
            codePoint == 0x200B ||
                codePoint == 0xFEFF ||
                codePoint == 0xFFFD ||
                codePoint in 0x202A..0x202E ||
                codePoint in 0x2066..0x2069 ||
                codePoint in 0xE0000..0xE007F
    }
}
