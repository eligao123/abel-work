package org.mobileagent.v2.app.voice.plugins

import java.io.File
import java.security.MessageDigest
import java.util.Locale

data class CorrectionRule(val source: String, val target: String)

data class PhoneticCorrectionResult(val text: String, val corrected: Boolean)

/** Removes SenseVoice metadata and normalizes whitespace without interpreting user text as a pattern. */
internal object AsrTextPostProcessor {
    private val controlTag = Regex("<\\|[^|]*\\|>")

    fun stripControlTags(text: String): String = text
        .replace(controlTag, " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    fun parseCorrectionRules(raw: String): List<CorrectionRule> {
        val separators = listOf("=>", "->", "=", "：")
        val seen = HashSet<String>()
        val parsed = mutableListOf<Pair<Int, CorrectionRule>>()
        for ((index, line) in raw.lineSequence().withIndex()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith('#')) continue
            val separatorMatch = separators.mapNotNull { separator ->
                trimmed.indexOf(separator).takeIf { it >= 0 }?.let { it to separator }
            }.minWithOrNull(compareBy<Pair<Int, String>> { it.first }.thenByDescending { it.second.length }) ?: continue
            val (splitAt, separator) = separatorMatch
            val source = trimmed.substring(0, splitAt).trim()
            val target = trimmed.substring(splitAt + separator.length).trim()
            if (source.isEmpty() || source == target || !seen.add(source)) continue
            parsed += index to CorrectionRule(source, target)
        }
        return parsed.sortedWith(compareByDescending<Pair<Int, CorrectionRule>> { it.second.source.length }
            .thenBy { it.first })
            .take(MAX_RULES)
            .map { it.second }
    }

    /** Literal, single-pass replacement. Replacement output is never scanned again. */
    fun applyCorrections(text: String, rules: List<CorrectionRule>): String {
        if (text.isEmpty() || rules.isEmpty()) return text
        val output = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val match = rules.firstOrNull { it.source.isNotEmpty() && text.startsWith(it.source, index) }
            if (match == null) {
                output.append(text[index])
                index++
            } else {
                output.append(match.target)
                index += match.source.length
            }
        }
        return output.toString()
    }

    fun finalizeText(primaryText: String, fallbackText: String, rules: List<CorrectionRule>): String {
        val primary = stripControlTags(primaryText)
        if (primary.isNotEmpty() && AsrCandidateSelector.hasSpeech(primary)) {
            return applyCorrections(primary, rules)
        }
        val fallback = stripControlTags(fallbackText)
        return if (fallback.isNotEmpty()) applyCorrections(fallback, rules) else ""
    }

    fun extractTargetTerms(rules: List<CorrectionRule>): List<String> =
        rules.mapNotNull { it.target.trim().takeIf { target -> target.length >= 2 } }.distinct()

    /** Single-pass, longest-match fuzzy-pinyin phrase replacement on >= 2-Han-char domain terms. */
    fun applyPhoneticTerms(
        text: String,
        explicitTerms: List<String>,
        appAndCommonTerms: List<String> = emptyList(),
        fuzzyPinyin: (String) -> List<String>,
    ): PhoneticCorrectionResult {
        if (text.isEmpty()) return PhoneticCorrectionResult(text, corrected = false)

        data class TermEntry(val term: String, val priority: Int, val syllables: List<String>)

        val seen = HashSet<String>()
        val candidates = mutableListOf<TermEntry>()

        fun addTerms(rawTerms: List<String>, priority: Int, filterGeneric: Boolean) {
            for (raw in rawTerms) {
                val term = raw.trim()
                if (!HAN_PHRASE.matches(term)) continue
                if (filterGeneric && term in GENERIC_EXCLUDED_TERMS) continue
                if (!seen.add(term)) continue
                val syllables = term.map { ch ->
                    fuzzyPinyin(ch.toString()).singleOrNull()?.takeIf(String::isNotEmpty)
                }
                if (syllables.any { it == null }) continue
                candidates += TermEntry(term, priority, syllables.filterNotNull())
            }
        }

        addTerms(explicitTerms, priority = 0, filterGeneric = false)
        addTerms(appAndCommonTerms, priority = 1, filterGeneric = true)
        if (candidates.isEmpty()) return PhoneticCorrectionResult(text, corrected = false)

        val sorted = candidates
            .sortedWith(compareByDescending<TermEntry> { it.term.length }.thenBy { it.priority })
            .take(MAX_RULES)

        val output = StringBuilder(text.length)
        var corrected = false
        var pos = 0
        for (match in HAN_RUN.findAll(text)) {
            if (match.range.first > pos) {
                output.append(text, pos, match.range.first)
            }
            val run = match.value
            if (run.length < 2) {
                output.append(run)
                pos = match.range.last + 1
                continue
            }
            val runSyllables = Array(run.length) { idx ->
                fuzzyPinyin(run[idx].toString()).singleOrNull()?.takeIf(String::isNotEmpty)
            }
            var i = 0
            while (i < run.length) {
                var matched: TermEntry? = null
                for (entry in sorted) {
                    val len = entry.term.length
                    if (i + len > run.length) continue
                    var allMatch = true
                    for (k in 0 until len) {
                        if (runSyllables[i + k] != entry.syllables[k]) {
                            allMatch = false
                            break
                        }
                    }
                    if (allMatch) {
                        matched = entry
                        break
                    }
                }
                if (matched != null) {
                    val len = matched.term.length
                    val currentSlice = run.substring(i, i + len)
                    if (currentSlice != matched.term) {
                        corrected = true
                    }
                    output.append(matched.term)
                    i += len
                } else {
                    output.append(run[i])
                    i++
                }
            }
            pos = match.range.last + 1
        }
        if (pos < text.length) {
            output.append(text, pos, text.length)
        }
        return PhoneticCorrectionResult(output.toString(), corrected)
    }

    internal val COMMON_COMMAND_TERMS = listOf(
        "美团", "淘宝", "京东", "拼多多", "微信", "支付宝", "饿了么",
        "高德地图", "高德", "滴滴出行", "滴滴", "瑞幸", "星巴克",
        "小红书", "抖音", "快手", "携程", "盒马", "叮咚买菜",
        "哔哩哔哩", "飞书", "钉钉", "企业微信", "手电筒", "比价",
    )

    private val GENERIC_EXCLUDED_TERMS = setOf(
        "信息", "文件", "设置", "日历", "时钟", "电话", "相册", "相机",
        "音乐", "视频", "天气", "计算", "备忘", "录音", "指南", "联系",
        "通讯", "浏览器", "应用", "商店", "下载", "管理", "助手", "安全",
        "服务", "中心", "系统", "工具", "游戏", "地图",
    )

    internal val HAN_PHRASE = Regex("""^\p{IsHan}{2,12}$""")
    private val HAN_RUN = Regex("""\p{IsHan}+""")
    private const val MAX_RULES = 100
}

internal object AsrHotwordsFormatter {
    fun loadTokenSet(tokensFile: File): Set<String> {
        if (!tokensFile.isFile) return emptySet()
        return runCatching {
            tokensFile.useLines(Charsets.UTF_8) { lines ->
                lines.mapNotNull { line ->
                    line.trim().takeIf(String::isNotEmpty)?.split(Regex("\\s+"), limit = 2)?.firstOrNull()
                }.toHashSet()
            }
        }.getOrDefault(emptySet())
    }

    fun formatForTokenSet(
        terms: List<String>,
        validTokens: Set<String>,
        score: Float = 2.0f,
        maxTerms: Int = 100,
    ): String {
        if (terms.isEmpty() || validTokens.isEmpty()) return ""
        val seen = HashSet<String>()
        val formattedScore = "%.1f".format(Locale.US, score)
        val lines = mutableListOf<String>()
        for (raw in terms) {
            val phrase = raw.trim()
            if (!AsrTextPostProcessor.HAN_PHRASE.matches(phrase)) continue
            if (!seen.add(phrase)) continue
            if (phrase.any { ch -> ch.toString() !in validTokens }) continue
            lines += "${phrase.toCharArray().joinToString(" ")} :$formattedScore"
            if (lines.size >= maxTerms) break
        }
        return lines.joinToString("\n")
    }

    fun digestFor(formatted: String): String {
        if (formatted.isBlank()) return "empty"
        val digest = MessageDigest.getInstance("SHA-256").digest(formatted.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
