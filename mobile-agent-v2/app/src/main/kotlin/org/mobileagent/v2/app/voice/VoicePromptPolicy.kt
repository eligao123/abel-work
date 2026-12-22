package org.mobileagent.v2.app.voice

import org.mobileagent.v2.app.MarsLanguageSupport
import org.mobileagent.v2.app.MarsLocalizedCopy
import org.mobileagent.v2.app.MarsLocalizedCopy.Line
import java.text.Normalizer
import java.util.Locale

/** Produces speech from display text without changing the text saved to the conversation. */
object VoicePromptPolicy {
    enum class Kind {
        CLARIFY, START_ACK, BLOCKER, RETRY, REPLY, PROGRESS, LIST, MILESTONE, SAFETY_ALERT;

        internal val requiresImmediateLocal: Boolean get() = this == SAFETY_ALERT
    }

    internal const val ASR_INSTRUCTION =
        "听写错字或残句结合近1–2轮纠偏。存疑用用户语种极简请复述，不列选项、不调工具、不猜付款转账。"

    fun text(
        kind: Kind, raw: String = "", options: List<String> = emptyList(),
        locale: Locale = Locale.CHINA,
    ): String? {
        if (kind == Kind.PROGRESS || kind == Kind.LIST) return null
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        if (kind == Kind.REPLY && (isCompleteList(normalized) || PROGRESS.containsMatchIn(normalized.trim()))) return null
        val line = singleLine(raw)
        if (kind == Kind.MILESTONE) return line.takeIf(MarsLocalizedCopy::isMilestone)
        if (kind == Kind.SAFETY_ALERT) return line.takeIf(String::isNotBlank)
        val allChoices = cleanChoices(options)
        val choices = allChoices.take(2)
        fun copy(id: Line) = MarsLocalizedCopy.text(id, locale)
        if (kind == Kind.BLOCKER && AUTHORIZATION.containsMatchIn(normalized)) return copy(Line.PAYMENT)
        if (technical(normalized) || choices.any { technical(Normalizer.normalize(it, Normalizer.Form.NFKC)) }) {
            return when {
                kind == Kind.START_ACK -> copy(Line.START)
                kind == Kind.CLARIFY -> copy(Line.CHOOSE_ON_SCREEN)
                NETWORK.containsMatchIn(normalized) -> copy(Line.NETWORK)
                else -> copy(Line.CHECK_SCREEN)
            }
        }
        if (kind == Kind.BLOCKER) {
            if ("占用屏幕" in normalized) return copy(Line.SCREEN_BUSY)
            if ("控机通道未就绪" in normalized) return copy(Line.CHANNEL_UNAVAILABLE)
            if (line == copy(Line.PAYMENT) || line in listOf(Line.PERMISSION, Line.CAPTCHA, Line.LOGIN).map(::copy)) return line
        }
        val compact = locale.language in COMPACT_LANGUAGES
        return when (kind) {
            Kind.CLARIFY -> {
                val question = if (choices.isEmpty() || hasChoiceQuestion(line, allChoices)) line
                    else MarsLocalizedCopy.choices(choices, locale)
                bounded(question, if (compact) 25 else 120)
                    ?.takeIf { it.count { ch -> ch in "？?؟" } <= 1 } ?: copy(Line.CHOOSE_ON_SCREEN)
            }
            Kind.START_ACK -> bounded(line, if (compact) 10 else 50) ?: copy(Line.START)
            Kind.BLOCKER -> bounded(line, if (compact) 38 else 115) ?: copy(Line.CHECK_SCREEN)
            Kind.RETRY -> bounded(line, if (compact) 15 else 95) ?: copy(Line.RETRY_CHOICE)
            Kind.REPLY -> {
                val spokenLine = if (REPLY_STRUCTURE.containsMatchIn(normalized)) {
                    singleLine(markdownToReadable(raw))
                } else {
                    stripInlineMarkdown(line)
                }
                briefReply(spokenLine, locale)
            }
            Kind.PROGRESS, Kind.LIST, Kind.MILESTONE, Kind.SAFETY_ALERT -> null
        }
    }

    internal fun clarificationDisplayText(raw: String, options: List<String>, locale: Locale = Locale.CHINA): String {
        val choices = cleanChoices(options)
        if (choices.isEmpty() || hasChoiceQuestion(raw, choices)) return raw
        return listOf(raw, MarsLocalizedCopy.choices(choices, locale)).filter(String::isNotBlank).joinToString(" ")
    }

    private fun hasChoiceQuestion(raw: String, choices: List<String>): Boolean {
        val line = Normalizer.normalize(singleLine(raw), Normalizer.Form.NFKC)
        return CHOICE_CUES.any { it in line } ||
            choices.count { Normalizer.normalize(it, Normalizer.Form.NFKC) in line } > choices.size / 2
    }

    private fun cleanChoices(options: List<String>): List<String> =
        options.map(::singleLine).filter(String::isNotEmpty).distinct()

    internal fun readAloud(body: String, locale: Locale = MarsLanguageSupport.detect(body, Locale.CHINA)): String? {
        if (body.isBlank()) return null
        val firstLine = body.lineSequence().first().trim()
        val options = body.lineSequence().drop(1)
            .mapNotNull { line -> BULLET.matchEntire(line)?.groupValues?.get(1) }
            .toList()
        if (options.size in 1..2 && firstLine.lastOrNull()?.let { it in "？?؟" } == true) {
            return text(Kind.CLARIFY, firstLine, options, locale)
        }
        val direct = if (body.contains("```") || body.contains("~~~")) {
            null
        } else {
            text(Kind.REPLY, body, locale = locale)
        }
        if (direct != null) return direct
        val cleaned = markdownToReadable(body)
        val hadStructure = cleaned != singleLine(body)
        if (cleaned.isBlank()) {
            return if (hadStructure) MarsLocalizedCopy.text(Line.READ_SCREEN, locale) else null
        }
        return text(Kind.REPLY, cleaned, locale = locale)
            ?: if (hadStructure) MarsLocalizedCopy.text(Line.READ_SCREEN, locale) else null
    }

    internal fun cleanMarkdown(body: String): String = markdownToReadable(body)

    private fun markdownToReadable(raw: String): String {
        val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val summary = mutableListOf<String>()
        var inFence = false
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence
                continue
            }
            if (inFence || trimmed.isEmpty() || isTableSeparator(trimmed)) continue
            var body = trimmed
            while (body.startsWith(">")) body = body.substring(1).trimStart()
            body = stripHeadingMarker(body)
            body = stripListMarker(body)
            if (body.contains('|')) {
                body = body.split('|').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("，")
            }
            body = stripInlineMarkdown(body).trim()
            if (body.isNotEmpty()) {
                val last = body.last()
                summary += if (last in "。！？!?；;，,.:：") body else "$body。"
            }
        }
        return summary.joinToString("")
    }

    private fun isTableSeparator(line: String): Boolean {
        if (!line.contains('|')) return false
        val cells = line.trim().trim('|').split('|')
        return cells.isNotEmpty() && cells.all { cell ->
            val core = cell.trim().trim(':')
            core.isNotEmpty() && core.all { it == '-' }
        }
    }

    private fun stripHeadingMarker(line: String): String {
        var i = 0
        while (i < line.length && i < 6 && line[i] == '#') i++
        if (i > 0 && i < line.length && line[i].isWhitespace()) return line.substring(i).trimStart()
        return line
    }

    private fun stripListMarker(line: String): String {
        if (line.length >= 2 && line[0] in "-*•·" && line[1].isWhitespace()) return line.substring(2).trimStart()
        var i = 0
        while (i < line.length && i < 4 && line[i].isDigit()) i++
        if (i > 0 && i < line.length && line[i] in ".)、") return line.substring(i + 1).trimStart()
        if (line.length >= 2 && line[0] in "一二三四五六七八九十" && line[1] == '、') {
            return line.substring(2).trimStart()
        }
        return line
    }

    private fun stripInlineMarkdown(input: String): String {
        var text = input
        var guard = 0
        while (guard++ < 24) {
            val open = text.indexOf('[')
            if (open < 0) break
            val middle = text.indexOf("](", open + 1)
            if (middle < 0) break
            val close = text.indexOf(')', middle + 2)
            if (close < 0) break
            val start = if (open > 0 && text[open - 1] == '!') open - 1 else open
            val label = text.substring(open + 1, middle)
            text = text.substring(0, start) + label + text.substring(close + 1)
        }
        return text.replace("**", "").replace("__", "").replace("`", "")
    }

    private fun briefReply(line: String, locale: Locale): String? {
        if (line.isEmpty()) return null
        val limit = if (locale.language in COMPACT_LANGUAGES) 130 else 420
        if (line.length <= limit) return line
        val sentenceEnd = SENTENCE_END.findAll(line).lastOrNull { it.range.last < limit }
        if (sentenceEnd != null) return line.substring(0, sentenceEnd.range.last + 1)
        val clauseEnd = CLAUSE_END.findAll(line).lastOrNull { it.range.last < limit }
        if (clauseEnd != null) return line.substring(0, clauseEnd.range.last + 1)
        return line.take(limit).trimEnd()
    }

    private fun bounded(text: String, limit: Int): String? = text.takeIf { it.isNotEmpty() && it.length <= limit }

    private fun singleLine(text: String): String = text.replace(CONTROL, "").replace(WHITESPACE, " ").trim()

    private fun technical(text: String): Boolean {
        val clean = text.replace(CONTROL, "")
        return TECHNICAL.containsMatchIn(clean) || HTTP_STATUS.containsMatchIn(clean) || NETWORK.containsMatchIn(clean)
    }

    private fun isCompleteList(text: String): Boolean =
        LIST_ROW.findAll(text).take(4).count() == 4 ||
            LIST_NUMBER.findAll(text).take(4).count() == 4 ||
            (LIST_HEADER.containsMatchIn(text) && LIST_SEPARATOR.findAll(text).take(2).count() == 2)

    private val COMPACT_LANGUAGES = setOf("zh", "ja", "cmn", "yue")
    private val CHOICE_CUES = listOf("还是", "或者", "选哪个", "哪一个")
    private val CONTROL = Regex("""[\p{Cf}\p{Cc}&&[^\t\r\n]]""")
    private val WHITESPACE = Regex("""[\s\p{Z}]+""")
    private val SENTENCE_END = Regex("""[。！？!?؟](?!\S*\d)|\.(?=\s|$)""")
    private val CLAUSE_END = Regex("""[；;，,：:]""")
    private val REPLY_STRUCTURE = Regex(
        """(?m)^\h*(?:#{1,6}\h|[-*•·]\h|\d{1,3}[.)、]\h*|>|\|)|\*\*|__|~~|`|\]\(""",
    )
    private val PROGRESS = Regex(
        """^(?:(?:正在|开始|继续|已)(?:向[上下左右])?(?:滑屏|滑动|上滑|下滑|滚动|加载|刷新页面|等待页面|规划|拆解任务|执行第)|""" +
            """向[上下左右](?:滑屏|滑动)|页面(?:正在)?加载|(?:中间|下一步)规划|(?:scrolling|loading|planning)\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val LIST_ROW = Regex("""(?m)^\h*(?:[-*•·]\h+|\d{1,3}[.)、．]\h*|[一二三四五六七八九十]+、|\|[^\n]+\|)\S*""")
    private val LIST_NUMBER = Regex("""(?:^|[\s:：；;])\d{1,3}[、)]\s*(?=\p{L})""")
    private val BULLET = Regex("""\h*[-*•·]\h+(.+)""")
    private val LIST_HEADER = Regex("""完整(?:长)?列表|清单\s*[:：]|列表如下|以下(?:是|为).{0,8}(?:列表|清单)|^本地目录已索引 \d+ 个应用""")
    private val LIST_SEPARATOR = Regex("""[、,;\n]|\s\d{1,3}[.)、]""")
    private val HTTP_STATUS = Regex(
        """\b(?:HTTP(?:/\d(?:\.\d)?)?|status(?:\s*code)?|code)\h*[:=]?\h*[1-5]\d{2}\b|""" +
            """(?:状态码|错误码|接口返回|请求失败[：:])\s*[：:]?\s*[1-5]\d{2}\b|""" +
            """^\s*[1-5]\d{2}\s*(?:$|Bad |Not Found|Forbidden|Unauthorized|Too Many |Service |Internal |Gateway )""",
        RegexOption.IGNORE_CASE,
    )
    private val AUTHORIZATION = Regex("""L2|硬件签名|生物识别|指纹验证""")
    private val NETWORK = Regex(
        """网络(?:连接)?(?:超时|错误|异常|失败|不可用)|(?:云端请求|连接)超时|""" +
            """\b(?:timed?\s*out|timeout|connection reset|connection refused|broken pipe|unknown host|DNS|TLS|SSL)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val TECHNICAL = Regex(
        """[\w+.-]+://\S+|www\.\S+|[\w-]+\.(?:com|cn|net|org|io|dev|app|edu|gov|co)(?![a-z])|""" +
            """[\[\{]\s*(?:["'\{\[]|[-\d]|true\b|false\b|null\b)|\{\s*[\w.-]+\s*:|\{\s*\}|\[\s*\]|""" +
            """```|(?<![\w$])(?:Stack\s*Trace|[\w.$]*(?:Exception|Error|Throwable)|Traceback)(?![\w$])|""" +
            """(?m:^\s*(?:at |Caused by:|Suppressed:)\s*\S+)|\b\w+\.(?:kt|java|py):\d+\b|""" +
            """\b(?:ASR_ERR_\d+|[A-Z]{2,}(?:_[A-Z0-9]+){1,})\b|<\/?(?:hierarchy|node|screen)[\s>/]""",
        RegexOption.IGNORE_CASE,
    )

    internal const val REALTIME_INSTRUCTION =
        "语音澄清只讲一个问题和至多两个选项。启动、受阻、重试各一句短句。" +
            "常规滑屏、加载、规划及完整列表保持安静。网页研究追问按工具返回的最新状态与原因回答，其他工具只读简短 speechHint。" +
            "URL、JSON、堆栈、状态码和异常只留给文本界面，禁止朗读。" +
            "普通答复用2–3句自然口语（约60–120字），先给核心结论再补1–2个关键点；禁用 Markdown、列表符和代码块。" +
            "控机工具传入用户原话，保留尚未指定的选项。CLARIFICATION_REQUIRED 或 CLARIFICATION_RETRY 时只转述 speechHint，" +
            "等待用户回答再用任务工具传入原话（含老样子、算了、重试等）。CLARIFICATION_ENDED 时只读提示，结束该任务的澄清。" +
            ASR_INSTRUCTION
}
