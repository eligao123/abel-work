package org.mobileagent.v2.app.agent

import org.mobileagent.v2.app.agent.contracts.ScreenDecisionAdvisor
import org.mobileagent.v2.app.agent.contracts.ScreenDecisionProposal
import org.mobileagent.v2.app.agent.contracts.ScreenOption
import org.mobileagent.v2.app.agent.contracts.TransitionRisk
import org.mobileagent.v2.app.agent.contracts.WorldModelAdvice
import org.mobileagent.v2.app.voice.VoicePromptPolicy
import java.text.Normalizer
import java.util.Locale

/** Builds a local proposal from the compact node rows emitted by DehydrationFirewall. */
class DefaultScreenDecisionAdvisor : ScreenDecisionAdvisor {
    override fun propose(
        dehydratedScreenText: String,
        habitHints: List<String>,
        worldAdvice: WorldModelAdvice?,
    ): ScreenDecisionProposal? {
        if (worldAdvice?.isDeterministicSkip == true) return null

        val payload = dehydratedScreenText.trim()
        val body = SURFACE_FENCE.matchEntire(payload)?.groupValues?.get(2) ?: payload
        val candidates = body.lineSequence()
            .mapNotNull(::parseCandidate)
            .distinctBy(Candidate::nodeId)
            .toList()
        if (candidates.size < MIN_OPTIONS) return null

        val habit = matchHabit(candidates, habitHints)
        val firstOptions = candidates.take(MAX_OPTIONS)
        val selected = if (habit != null && habit !in firstOptions) {
            firstOptions.dropLast(1) + habit
        } else {
            firstOptions
        }
        val options = selected.mapIndexed { index, candidate ->
            ScreenOption(index = index + 1, label = candidate.label, nodeId = candidate.nodeId)
        }
        val recommended = options.firstOrNull { it.nodeId == habit?.nodeId }
        return ScreenDecisionProposal(
            screenSummary = "屏幕上有${options.size}个候选操作",
            options = options,
            recommendedIndex = recommended?.index,
            spokenQuestion = question(options, recommended, worldAdvice?.predictedRisk),
        )
    }

    private data class Candidate(val nodeId: String, val label: String)

    private fun parseCandidate(row: String): Candidate? {
        val columns = row.split(" | ").map(String::trim)
        val nodeId = columns.first()
        if (columns.size < 4 || !NODE_ID.matches(nodeId) || !BOUNDS.matches(columns.last())) return null

        val fields = columns.subList(1, columns.lastIndex)
        // The producer puts roles, classes and state after any text and description.
        val metadata = fields.takeLastWhile { INTERACTIVE_FIELD.matches(it) || OTHER_METADATA.matches(it) }
        if ("disabled" in metadata || metadata.none(INTERACTIVE_FIELD::matches)) return null

        val labels = fields.dropLast(metadata.size).filter(String::isNotBlank)
        val label = labels.firstOrNull() ?: return null
        if (labels.any { "[REDACTED_SENSITIVE]" in it }) return null
        if (normalize(label) !in AD_DISMISS_ACTIONS && labels.any { NOISE.containsMatchIn(normalize(it)) }) return null
        return Candidate(nodeId, label)
    }

    private fun matchHabit(candidates: List<Candidate>, hints: List<String>): Candidate? {
        val labels = candidates.associateWith { normalize(it.label) }
        for (hint in hints) {
            val key = normalize(hint)
            if (key.isEmpty()) continue

            val exact = labels.filterValues { it == key }.keys
            if (exact.isNotEmpty()) {
                exact.singleOrNull()?.let { return it }
                continue
            }
            if (key.length < 2) continue
            labels.entries.singleOrNull { (_, label) ->
                label.length >= 2 && (key.contains(label) || label.contains(key))
            }?.let { return it.key }
        }
        return null
    }

    private fun question(
        options: List<ScreenOption>,
        recommended: ScreenOption?,
        risk: TransitionRisk?,
    ): String {
        val prefix = when (risk) {
            TransitionRisk.HIGH_RISK_GATE2 -> "操作有风险，"
            TransitionRisk.UNEXPECTED_POPUP -> "有弹窗，可先返回。"
            TransitionRisk.LOW, null -> ""
        }
        val fallback = if (recommended == null) "选第几项？" else "按习惯选第${recommended.index}项吗？"
        val withLabels = when {
            recommended != null -> spokenLabel(recommended.label)?.let { "按习惯选${it}吗？" }
            options.size == 2 -> {
                val labels = options.mapNotNull { spokenLabel(it.label) }.distinct()
                if (labels.size == 2) "${labels[0]}还是${labels[1]}？" else null
            }
            else -> null
        }
        // Measure the full sentence, including the risk prefix and punctuation.
        return withLabels?.let { prefix + it }?.takeIf { it.length <= MAX_QUESTION_LENGTH }
            ?: prefix + fallback
    }

    private fun spokenLabel(label: String): String? {
        val normalized = Normalizer.normalize(label, Normalizer.Form.NFKC)
        return label.takeIf {
            SPOKEN_LABEL.matches(normalized) && !TECHNICAL_LABEL.containsMatchIn(normalized) &&
                VoicePromptPolicy.text(VoicePromptPolicy.Kind.CLARIFY, it) == it
        }
    }

    private fun normalize(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT)

    private companion object {
        const val MIN_OPTIONS = 2
        const val MAX_OPTIONS = 4
        const val MAX_QUESTION_LENGTH = 25
        val SURFACE_FENCE = Regex("""<SURFACE_DATA_([A-Za-z0-9_-]+)>([\s\S]*)</SURFACE_DATA_\1>""")
        val NODE_ID = Regex("""[A-Za-z0-9_][\w.#:/-]*""")
        val BOUNDS = Regex("""\[-?\d+,-?\d+,-?\d+,-?\d+]""")
        val INTERACTIVE_FIELD = Regex(
            """button|toggle|edit_text|link|tab|menu_item|clickable=true|editable=true|checked=(?:true|false)|""" +
                """(?:[\w$]+\.)*(?:[A-Z]\w*)?(?:Button|CheckBox|Switch(?:Compat)?|EditText|Spinner|Chip)""",
        )
        val OTHER_METADATA = Regex(
            """text|container|disabled|selected|scrollable|(?:[\w$]+\.)+[A-Z][\w$]*|(?:[A-Z]\w*)?(?:View|Layout)""",
        )
        val NOISE = Regex("""广告|廣告|赞助|贊助|推广|推廣|[凑湊][单單]|猜你喜欢|\b(?:ads?|sponsored|promoted)\b""")
        val AD_DISMISS_ACTIONS = setOf("关闭广告", "關閉廣告", "跳过广告", "跳過廣告", "close ad", "skip ad")
        val SPOKEN_LABEL = Regex("""[\p{L}\p{N}]+(?: [\p{L}\p{N}]+)*""")
        val TECHNICAL_LABEL = Regex(
            """错误|报错|异常|崩溃|失败|超时|状态码|堆栈|空指针|\b(?:https?|www|gate\d+|fatal|segfault|panic)\b""",
            RegexOption.IGNORE_CASE,
        )
    }
}
