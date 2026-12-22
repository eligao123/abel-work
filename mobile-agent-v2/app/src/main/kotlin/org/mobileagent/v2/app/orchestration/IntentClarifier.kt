package org.mobileagent.v2.app.orchestration

import org.mobileagent.v2.app.ConsumerPreferenceMemory
import org.mobileagent.v2.app.fastbrain.PurchaseIntentClassifier
import org.mobileagent.v2.app.MarsLocalizedCopy
import org.mobileagent.v2.app.MarsLocalizedCopy.Line
import org.mobileagent.v2.app.voice.VoicePromptPolicy
import org.mobileagent.v2.app.voice.VoicePromptPolicy.Kind
import org.mobileagent.v2.kernel.FinancialActionRisk
import org.mobileagent.v2.kernel.Gate1TaintScanner
import java.text.Normalizer
import java.util.Locale

/** One conversation's pre-dispatch state. Memory is read only when a supported goal has a gap. */
class IntentClarifier {
    data class Memory(val soulProfile: String = "", val recentUserTurns: List<String> = emptyList())

    internal sealed interface Result {
        data object PassThrough : Result
        data class Prompt(
            val text: String,
            val kind: Kind,
            val options: List<String> = emptyList(),
            val clarificationContext: String? = null,
        ) : Result
        data class Ready(val goal: String, val acknowledgement: String) : Result
    }

    private enum class Domain { TRAVEL, FOCUS, REMINDER }
    private enum class Slot { DESTINATION, TRANSPORT, DURATION, TIME }

    private data class Draft(
        val domain: Domain,
        val missing: Slot,
        val values: Map<Slot, String> = emptyMap(),
        val reminder: String = "",
    )

    private data class Choice(val label: String, val values: Map<Slot, String>)
    private data class Pending(
        val originalRequest: String,
        val draft: Draft,
        val habit: Choice?,
        val choices: List<Choice>,
        val retried: Boolean = false,
    )

    private var scope: Any? = null
    private var pending: Pending? = null

    @Synchronized
    internal fun clear() {
        pending = null
    }

    @Synchronized
    internal fun isAwaitingAnswer(scope: Any?): Boolean = this.scope == scope && pending != null

    @Synchronized
    internal fun advance(
        utterance: String?,
        confidence: Float? = null,
        scope: Any? = null,
        locale: Locale = Locale.CHINA,
        memory: () -> Memory = { Memory() },
    ): Result {
        if (this.scope != scope) {
            this.scope = scope
            pending = null
        }
        val rawText = utterance.orEmpty()
        if (containsUnsafeInput(rawText)) {
            pending = null
            return Result.PassThrough
        }
        val open = pending
        val rawShortAnswer = open != null && cleanUtterance(rawText) in KEEP + CANCEL + CONFIRM + DELEGATE
        if (bypass(rawText) && !rawShortAnswer) {
            pending = null
            return Result.PassThrough
        }
        val text = cleanUtterance(rawText)
        val shortAnswer = open != null && text in KEEP + CANCEL + CONFIRM + DELEGATE
        if (!shortAnswer && bypass(text)) {
            pending = null
            return Result.PassThrough
        }
        val confident = confidence == null || confidence !in 0f..1f || confidence >= MIN_CONFIDENCE
        if (open != null) {
            if (text.isEmpty() || !confident) return retry(open, locale)
            answer(open, text, locale)?.let { return it }
        }
        if (!confident) return Result.PassThrough
        val draft = findGap(text)
        if (draft == null) {
            if (open != null && !NEW_REQUEST.containsMatchIn(text)) return retry(open, locale)
            pending = null
            return Result.PassThrough
        }
        val context = memory()
        val habit = habitFor(draft, context)
        val choices = if (habit != null) {
            listOf(habit)
        } else {
            val alternatives = defaults(draft).filter { it.values[draft.missing] != habit?.values?.get(draft.missing) }
                .map { option -> choice(draft, habit?.values.orEmpty() + draft.values + option.values) }
            alternatives
        }
        pending = Pending(text, draft, habit, choices)
        return question(draft, habit, choices, locale)
    }

    private fun answer(open: Pending, text: String, locale: Locale): Result? {
        if (text in CANCEL) return finish(MarsLocalizedCopy.text(Line.CANCELLED, locale))
        if (text == "重试") return retry(open, locale, repeatQuestion = true)
        val selected = when (text) {
            in KEEP -> (open.habit ?: open.choices.singleOrNull())?.values ?: return retry(open, locale)
            in CONFIRM -> (open.habit ?: open.choices.firstOrNull())?.values ?: return retry(open, locale)
            in FIRST -> open.choices.getOrNull(0)?.values ?: return retry(open, locale)
            in SECOND -> open.choices.getOrNull(1)?.values ?: return retry(open, locale)
            in DELEGATE -> return useDefault(open, locale, text)
            else -> open.choices.firstOrNull { option -> clean(option.label) == text }?.values
        }
        val draft = open.draft
        if (selected != null) return ready(draft, draft.values + selected, locale = locale)
        val changes = adjustment(draft, text) ?: return null
        val merged = (open.habit?.values.orEmpty() + draft.values) + changes
        if (draft.missing !in merged) {
            if (merged == draft.values) return retry(open, locale, repeatQuestion = true)
            val updated = draft.copy(values = merged)
            val updatedChoices = open.choices.map { choice(updated, it.values + changes) }
            pending = open.copy(draft = updated, choices = updatedChoices, retried = false)
            return question(updated, open.habit, updatedChoices, locale)
        }
        return ready(draft, merged, locale = locale)
    }

    private fun useDefault(open: Pending, locale: Locale, text: String): Result {
        val draft = open.draft
        if (draft.missing == Slot.DESTINATION || NEARBY.containsMatchIn(text)) return retry(open, locale)
        val choice = open.choices.last()
        return ready(draft, draft.values + choice.values, locale = locale)
    }

    private fun ready(
        draft: Draft,
        values: Map<Slot, String>,
        locale: Locale,
    ): Result.Ready {
        pending = null
        val (goal, ack) = when (draft.domain) {
            Domain.TRAVEL -> {
                val destination = values.getValue(Slot.DESTINATION)
                val mode = values.getValue(Slot.TRANSPORT)
                val command = if (mode == "打车") "打车去$destination" else "导航到$destination，使用$mode"
                command to "好，${mode}去$destination"
            }
            Domain.FOCUS -> {
                val duration = values.getValue(Slot.DURATION)
                "开启${duration}专注计时" to "好，专注$duration"
            }
            Domain.REMINDER -> "设置提醒，${values.getValue(Slot.TIME)}提醒我${draft.reminder}" to "好，设置提醒"
        }
        val spokenAcknowledgement = if (locale.language in setOf("zh", "cmn", "yue")) {
            ack
        } else {
            MarsLocalizedCopy.text(Line.START, locale)
        }
        return Result.Ready(
            goal,
            checkNotNull(VoicePromptPolicy.text(Kind.START_ACK, spokenAcknowledgement, locale = locale)),
        )
    }

    private fun retry(open: Pending, locale: Locale, repeatQuestion: Boolean = false): Result.Prompt {
        if (open.retried) {
            return finish(MarsLocalizedCopy.text(Line.RESTATE_REQUEST, locale))
        }
        pending = open.copy(retried = true)
        val text = if (repeatQuestion && locale.language in setOf("zh", "cmn", "yue")) {
            if (open.choices.isEmpty()) "要去哪里？"
            else open.choices.joinToString("或", postfix = "？", transform = Choice::label)
        } else if (repeatQuestion) {
            MarsLocalizedCopy.text(Line.RETRY_CHOICE, locale)
        } else {
            MarsLocalizedCopy.text(Line.REPEAT, locale)
        }
        return Result.Prompt(checkNotNull(VoicePromptPolicy.text(Kind.RETRY, text, locale = locale)), Kind.RETRY)
    }

    private fun finish(text: String, clarificationContext: String? = null): Result.Prompt {
        pending = null
        return Result.Prompt(text, Kind.BLOCKER, clarificationContext = clarificationContext)
    }

    private fun question(draft: Draft, habit: Choice?, choices: List<Choice>, locale: Locale): Result.Prompt {
        val labels = choices.map(Choice::label)
        val raw = when {
            habit != null && labels.size == 1 -> "按平时${habit.label}？"
            habit != null -> "按${habit.label}来，还是${labels[1]}？"
            draft.missing == Slot.DESTINATION -> "要去哪里？"
            draft.missing == Slot.TRANSPORT -> "打车还是地铁？"
            else -> "${labels[0]}还是${labels[1]}？"
        }
        val prompt = if (locale.language in setOf("zh", "cmn", "yue")) {
            VoicePromptPolicy.text(Kind.CLARIFY, raw, locale = locale)
        } else {
            MarsLocalizedCopy.text(Line.CHOOSE_ON_SCREEN, locale)
        }
        val speech = if (prompt == MarsLocalizedCopy.text(Line.CHOOSE_ON_SCREEN, Locale.CHINA) && labels.isNotEmpty()) {
            VoicePromptPolicy.text(Kind.CLARIFY, options = labels)
        } else prompt
        return Result.Prompt(checkNotNull(speech), Kind.CLARIFY, labels)
    }

    private fun habitFor(draft: Draft, memory: Memory): Choice? {
        val recent = memory.recentUserTurns.takeLast(12).asReversed()
            .filterNot(ConsumerPreferenceMemory::hasSensitiveOrTaintedContent)
        val candidates = ConsumerPreferenceMemory.generalProfile(memory.soulProfile).lines().asReversed() +
            recent.filterNot(ConsumerPreferenceMemory::looksConsumer)
        return candidates.asSequence()
            .map(::clean)
            .filter { it.isNotEmpty() && !bypass(it) && !NEGATIVE.containsMatchIn(it) && !FinancialActionRisk.requiresApproval(it) }
            .map { remembered(draft.domain, it) }
            .filter { draft.missing in it && draft.values.none { (slot, value) -> it[slot]?.let { it != value } == true } }
            .map { choice(draft, it + draft.values) }
            .firstOrNull()
    }

    private fun choice(draft: Draft, values: Map<Slot, String>): Choice {
        val label = values.getValue(draft.missing)
        return Choice(label, values)
    }

    private fun defaults(draft: Draft): List<Choice> {
        val options = when (draft.missing) {
            Slot.TRANSPORT -> listOf("打车", "地铁")
            Slot.DURATION -> listOf("25分钟", "50分钟")
            Slot.TIME -> listOf("半小时后", "1小时后")
            Slot.DESTINATION -> emptyList()
        }
        return options.map { value -> choice(draft, mapOf(draft.missing to value)) }
    }

    private fun adjustment(draft: Draft, text: String): Map<Slot, String>? {
        val parts = text.split(ANSWER_SEPARATOR)
        if (parts.size > 3 || text.length > 32) return null
        val changes = mutableMapOf<Slot, String>()
        for (part in parts) {
            val value = EDIT_PREFIX.replace(part.trim(), "").trimEnd('吧', '的')
            val patch = when (draft.domain) {
                Domain.TRAVEL -> if (TRANSPORT.matches(value)) {
                    mapOf(Slot.TRANSPORT to transport(value))
                } else {
                    val place = value.removePrefix("去").removePrefix("到")
                    if (DESTINATION.matches(place)) mapOf(Slot.DESTINATION to place) else emptyMap()
                }
                Domain.FOCUS -> DURATION.matchEntire(value)?.let { mapOf(Slot.DURATION to it.value) }.orEmpty()
                Domain.REMINDER -> TIME.matchEntire(value)?.let { mapOf(Slot.TIME to it.value) }.orEmpty()
            }
            if (patch.isEmpty() || patch.any { (slot, value) -> changes[slot]?.let { it != value } == true }) return null
            changes.putAll(patch)
        }
        return changes
    }

    private fun remembered(domain: Domain, text: String): Map<Slot, String> = when (domain) {
        Domain.TRAVEL -> buildMap {
            TRANSPORT.find(text)?.let { put(Slot.TRANSPORT, transport(it.value)) }
            TRAVEL_TARGET.find(text)?.groupValues?.get(1)?.let { put(Slot.DESTINATION, it) }
        }
        Domain.FOCUS -> if (FOCUS_CONTEXT.containsMatchIn(text)) {
            DURATION.find(text)?.let { mapOf(Slot.DURATION to it.value) }.orEmpty()
        } else emptyMap()
        Domain.REMINDER -> if ("提醒" in text) TIME.find(text)?.let { mapOf(Slot.TIME to it.value) }.orEmpty() else emptyMap()
    }

    private fun findGap(text: String): Draft? {
        val command = REQUEST_PREFIX.replaceFirst(text, "").removeSuffix("吧")
        if (NEGATIVE.containsMatchIn(command)) return null
        TRANSPORT.matchEntire(command)?.let {
            return Draft(Domain.TRAVEL, Slot.DESTINATION, mapOf(Slot.TRANSPORT to transport(it.value)))
        }
        TRAVEL_REQUEST.matchEntire(command)?.let { match ->
            val (destination) = match.destructured
            return Draft(Domain.TRAVEL, Slot.TRANSPORT, mapOf(Slot.DESTINATION to destination))
        }
        if (FOCUS_REQUEST.matches(command)) return Draft(Domain.FOCUS, Slot.DURATION)
        REMINDER_REQUEST.matchEntire(command)?.let { match ->
            val reminder = match.groupValues[1]
            if (!EXPLICIT_TIME.containsMatchIn(reminder)) return Draft(Domain.REMINDER, Slot.TIME, reminder = reminder)
        }
        return null
    }


    private fun transport(value: String): String = when (value) {
        "叫车", "网约车" -> "打车"
        "走路" -> "步行"
        "开车" -> "驾车"
        else -> value
    }

    private fun bypass(text: String): Boolean =
        Gate1TaintScanner.containsTaint(text) || TextConversationIntent.matches(text) ||
            PurchaseIntentClassifier.classify(text) == PurchaseIntentClassifier.Intent.DIRECT_FINANCIAL_ACTION ||
            OUT_OF_SCOPE.containsMatchIn(text)

    private fun containsUnsafeInput(text: String): Boolean =
        Gate1TaintScanner.containsTaint(text) ||
            PurchaseIntentClassifier.classify(text) == PurchaseIntentClassifier.Intent.DIRECT_FINANCIAL_ACTION

    companion object {
        private const val MIN_CONFIDENCE = 0.60f
        private val KEEP = setOf("老样子", "按习惯", "照旧", "好", "好的", "可以")
        private val CONFIRM = setOf(
            "就这个", "行", "行吧", "好吧", "对", "对的", "是的", "没问题", "就这样", "就按这个",
            "按你说的", "就按你说的", "继续", "继续选", "你继续选", "可以的", "好的呀", "嗯好",
        )
        private val DELEGATE = setOf(
            "随便", "就近", "最近", "随便点", "随便选", "随便来一个", "随便点个便宜的", "你看着办",
            "你来选", "你帮我选", "都行", "哪个都行", "都可以",
        )
        private val CANCEL = setOf("算了", "取消", "停下")
        private val FIRST = setOf("第一个", "第一", "一", "1", "1号")
        private val SECOND = setOf("第二个", "第二", "二", "2", "2号")

        private const val MODES = "打车|叫车|网约车|地铁|公交|步行|走路|驾车|开车|骑车"
        private const val PLACE = """[\p{IsHan}a-z0-9]{0,14}(?:公司|家|站|机场|公园|商场|学校|中心|医院|广场|图书馆|路|街|楼|大厦|园|店|大学|酒店)"""
        private const val LENGTH = """(?:\d{1,3}|[一二两三四五六七八九十百]+)\h*(?:分钟|小时)"""
        private val TRANSPORT = Regex(MODES)
        private val DESTINATION = Regex(PLACE)
        private val TRAVEL_TARGET = Regex("(?:导航(?:到|去往|去|至)?|去|到)($PLACE)(?=$|[ ,。])")
        private val DURATION = Regex(LENGTH)
        private val TIME = Regex("""(?:半小时后|${LENGTH}后|今晚|明早|(?:今天|明天|后天)?(?:早上|上午|中午|下午|晚上)(?:(?:\d{1,2}|[一二两三四五六七八九十]+)点(?:半)?)?)""")
        private val EXPLICIT_TIME = Regex("""${TIME.pattern}|[0-9]{1,2}[:：][0-9]{2}|[一二两三四五六七八九十\d]+点|今天|明天|后天|周[一二三四五六日天]|随时|下班后""")
        private val FOCUS_CONTEXT = Regex("专注|番茄钟")
        private val EDIT_PREFIX = Regex("^(?:(?:帮我|给我)?(?:换成|改成|改为|想要|换|改|要|选|坐)\\s*)")
        private val ANSWER_SEPARATOR = Regex("[,，、]+")
        private val REQUEST_PREFIX = Regex("^(?:(?:现在|马上|我想要|我要|请你|请|帮我|给我|麻烦你|麻烦)\\s*)+")
        private val TRAVEL_REQUEST = Regex("""(?:导航(?:到|去往|去|至)?|去|出发去|带我去|带我到)($PLACE)""")
        private val FOCUS_REQUEST = Regex("""(?:开始|开启|打开|进入|安排|设置)?(?:工作)?(?:专注(?:模式|计时|工作)?|番茄钟)""")
        private val REMINDER_REQUEST = Regex("""(?:设置提醒[,，:：]\s*|提醒我)([\p{IsHan}a-z0-9 ]{1,24})""")
        private val NEGATIVE = Regex("不要|别|不坐|不打车")
        private val OUT_OF_SCOPE = Regex(
            """有(?:哪些|什么)|怎么样|怎么(?:走|做|设置)|如何|比价|查价|推荐|调研|网页|公开资料|官网|读文件|文件夹|工作区|工作站|终端|代码库|仓库|上传|下载|\.md\b|""" +
                """(?:然后|同时|接着|并且|顺便)[\s,，]*[\p{L}\p{N}]|^(?:不|别|取消)""",
        )
        private val NEW_REQUEST = Regex(
            """^(?:(?:请|帮我|给我|现在|马上|重新|我想|我要)\s*)*(?:打开|启动|开启|设置|开始|停止|关闭|查看|查找|查|搜索|搜|拨打|打电话|发|删|导航|打车去|去|坐地铁去|写|读|提醒我)""",
        )
        private val LEADING_FILLER = Regex("^(?:(?:呃+|额+|嗯+|啊+|哦+|喔+|那个|就是)[\\s,，、]*)+")
        private val NEARBY = Regex("就近|最近")

        private fun clean(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT).trim().trimEnd('.', '。', '！', '!', '？', '?', '～', '~').trim()

        private fun cleanUtterance(text: String): String = LEADING_FILLER.replace(clean(text), "")
            .trim().trimEnd('.', '。', '！', '!', '？', '?', '～', '~').trim()
    }
}
