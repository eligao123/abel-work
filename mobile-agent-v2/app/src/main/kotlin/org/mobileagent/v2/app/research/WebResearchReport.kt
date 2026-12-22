package org.mobileagent.v2.app.research

import java.text.Normalizer
import org.mobileagent.v2.app.ui.timeline.HumanReadableCopyMapper
import java.util.Locale
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber

internal data class WebResearchFinding(
    val subject: String,
    val dimension: String,
    val finding: String,
    /** Zero denotes the bundled Mars architecture. Positive numbers refer to fetched sources. */
    val source: Int? = null,
) {
    fun toFields() = mapOf("subject" to subject, "dimension" to dimension, "finding" to finding, "source" to source)
}

internal data class WebResearchReport(
    val title: String,
    val findings: List<WebResearchFinding>,
    val sources: List<String>,
    val notes: List<String>,
    val taintedSourcesBlocked: Int,
) {
    fun toJson(): String = StrictJsonCodec.encode(mapOf(
        "title" to title, "findings" to findings.map(WebResearchFinding::toFields),
        "sources" to sources, "notes" to notes, "taintedSourcesBlocked" to taintedSourcesBlocked,
    ))

    fun detailText(developerMode: Boolean = false, locale: Locale = Locale.CHINA): String = buildList {
        for (row in findings) {
            val citation = when (val source = row.source) {
                null -> ""
                0 -> "［内置架构］"
                else -> "［$source］"
            }
            add("${row.subject} · ${row.dimension}$citation\n${row.finding}")
        }
        addAll(notes.map { HumanReadableCopyMapper.formatWebResearchNote(it, developerMode, locale) }.distinct())
        if (sources.isNotEmpty()) {
            add(sources.mapIndexed { index, url -> "［${index + 1}］$url" }.joinToString("\n"))
        }
        if (taintedSourcesBlocked > 0) {
            add(HumanReadableCopyMapper.formatWebResearchNote("Gate 1 已拦截 $taintedSourcesBlocked 个污染来源", developerMode))
        }
    }.joinToString("\n\n")

    companion object {
        const val NO_PUBLIC_EVIDENCE = "公开来源暂无足够证据支持结论。"
        private val SHOPPING_DIMENSION = Regex("""到\s*手\s*差\s*价|到手价|商品比价|电商报价|购物渠道|(?i:\b(?:price\s+spread|price\s+comparison|checkout\s+price)\b)""")

        fun isShoppingDimension(text: String): Boolean =
            SHOPPING_DIMENSION.containsMatchIn(Normalizer.normalize(text, Normalizer.Form.NFKC))

        fun fromJson(json: String): WebResearchReport {
            val fields = StrictJsonCodec().parseObject(json)
            fun strings(key: String) = (fields.getValue(key) as List<*>).map { it as String }
            val findings = (fields.getValue("findings") as List<*>).map {
                val row = it as Map<*, *>
                WebResearchFinding(
                    row["subject"] as String, row["dimension"] as String,
                    row["finding"] as String, (row["source"] as? JsonNumber)?.asIntOrNull(),
                )
            }
            return WebResearchReport(
                fields.getValue("title") as String, findings, strings("sources"), strings("notes"),
                checkNotNull((fields.getValue("taintedSourcesBlocked") as JsonNumber).asIntOrNull()),
            )
        }
    }
}

internal object MarsResearchBaseline {
    const val TITLE = "Mars 架构与评测对照"
    const val BENCHMARK_NOTE = "内置资料暂无可核验的同口径实测分数、成功率、延迟或榜单名次。"
    val findings = listOf(
        WebResearchFinding("Mars", "任务路由", "FastBrain 用本地规则和应用目录处理已覆盖的零 Token 快路径。SlowBrain 使用云模型做语义分流和任务规划。", 0),
        WebResearchFinding("Mars", "设备操作", "Mode 1 通过 Android 无障碍观测界面并执行动作。覆盖范围取决于无障碍服务和目标应用呈现的控件。", 0),
        WebResearchFinding("Mars", "安全与可控性", "Gate 1 脱敏并拦截注入。Gate 2 独立核验动作，L2 敏感动作须人工确认。提供全局急停。", 0),
        WebResearchFinding("Mars", "交互与研究", "支持文字和实时语音，含 Gemini Live、OpenAI Realtime 兼容及 ASR → LLM → TTS 回退。公开网页研究走只读通道。", 0),
    )

    fun summary(): String = findings.joinToString("\n") { "${it.dimension} · ${it.finding}" } + "\n\n" + BENCHMARK_NOTE
}
