package org.mobileagent.v2.app.chat

import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.LanguageMode
import org.mobileagent.v2.app.PersonaPreference
import org.mobileagent.v2.app.PromptBudgetPolicy
import org.mobileagent.v2.app.chat.tool.ChatToolSpec
import org.mobileagent.v2.app.variant.VariantToolPolicy
import java.util.Locale

/**
 * 「顺便问」只读旁路对话的全部策略：
 * 1. [SideConversationToolPolicy] 显式正向只读工具白名单（Fail-Closed）；
 * 2. [SideConversationPolicy] 触发词与写操作/控机意图识别、带回主线摘要格式化；
 * 3. [SideConversationContextBuilder] 快照上下文构造（主线最近消息 + 活动板 + 任务标题/状态）。
 *
 * 旁路回合绝不继承主线写权限：白名单之外的一切工具、任何未知/未来新增工具一律拒绝。
 */
object SideConversationToolPolicy {
    /**
     * 显式正向白名单：只放行纯只读查询/观测/计算工具。
     * 明确排除：`record_language_note`（会写语言笔记）、`recall_memory` / `upsert_workstream` /
     * `record_tactical_lesson`（记忆写入闭环）、`activate_specialist` / `discover_tools`（元工具）、
     * `run_audited_node_command` 及全部 `*_PROPOSAL_TOOLS` / `*_SAFE_WRITE_TOOLS` / `*_SAFE_OPEN_TOOLS`。
     */
    val ALLOWED_READ_ONLY_TOOLS: Set<String> = setOf(
        VariantToolPolicy.TOOL_INSPECT_CURRENT_SCREEN,
        VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES,
        VariantToolPolicy.TOOL_SEARCH_KNOWLEDGE_BASE,
        VariantToolPolicy.TOOL_READ_WORKSPACE_DOCUMENT,
        VariantToolPolicy.TOOL_LIST_GUI_PLAYBOOKS,
        VariantToolPolicy.TOOL_MEMORY_SEARCH,
        VariantToolPolicy.TOOL_HOST_RAG_SEARCH,
        VariantToolPolicy.TOOL_PROACTIVE_WATCHER_LIST,
        VariantToolPolicy.TOOL_SPACE_BOARD_READ,
        VariantToolPolicy.TOOL_MANAGED_PHONE_STATUS,
        VariantToolPolicy.TOOL_HOST_AGENT_LIST,
        VariantToolPolicy.TOOL_HOST_AGENT_STATUS,
        VariantToolPolicy.TOOL_VIDEO_STUDIO_DIRECTOR_GUIDE,
        VariantToolPolicy.TOOL_VIDEO_STUDIO_PREVIEW_CHECK,
        VariantToolPolicy.TOOL_VIDEO_STUDIO_LIST_ASSETS,
        VariantToolPolicy.TOOL_VIDEO_STUDIO_LIST,
        VariantToolPolicy.TOOL_VIDEO_STUDIO_STATUS,
        VariantToolPolicy.TOOL_PHONE_CAPABILITY_DISCOVER,
    )

    fun isToolAllowed(toolName: String, specReadOnly: Boolean = true): Boolean =
        specReadOnly && toolName in ALLOWED_READ_ONLY_TOOLS

    fun filterSpecs(specs: List<ChatToolSpec>): List<ChatToolSpec> =
        specs.filter { isToolAllowed(it.name, it.readOnly) }
}

/** 旁路写操作被拦截后，用户二选一的方向。 */
enum class SideActionDecision(val labelZh: String) {
    QUEUE_AFTER_MAIN("排到主线后面"),
    PAUSE_MAIN_AND_RUN("暂停主线再做"),
}

object SideConversationPolicy {
    /** 带回主线摘要的固定标题。 */
    const val BRING_BACK_HEADER = "【顺便问结论】"
    const val MAX_BRING_BACK_CHARS = 400
    private const val MAX_QUESTION_CHARS = 80
    private const val MAX_ANSWER_CHARS = 140

    private val CHINESE_TRIGGER_PREFIXES = listOf(
        "顺便问", "顺便查", "顺便帮我算", "顺便算一下", "顺便帮我看",
    )
    private val ENGLISH_TRIGGER_PREFIXES = listOf(
        "btw", "quick question", "by the way",
    )

    private val WRITE_OR_CONTROL_KEYWORDS = listOf(
        "帮我点", "帮我按", "帮我买", "帮我下单", "帮我付款", "帮我支付", "帮我订", "帮我发",
        "帮我关", "帮我打开", "帮我操作", "帮我设置", "帮我拍", "帮我叫", "帮我切换",
        "下单", "点击", "打开", "改代码", "修改代码", "执行", "渲染", "发消息", "切换设置",
        "删除", "修改", "写入", "保存", "提交", "购买", "付款", "支付", "控制手机", "操作手机",
        "导航到", "打电话", "启动", "运行", "安装", "卸载", "关掉", "重启", "设置一下",
    )

    private val WHITESPACE = Regex("[\\s\\p{Z}\\p{Cc}]+")
    private val SECRET_LIKE = Regex("""(?i)\b(?:sk|ak|pk)-[A-Za-z0-9_-]{8,}\b|\bAIza[0-9A-Za-z_-]{16,}\b|\bgh[pousr]_[A-Za-z0-9]{16,}\b""")
    private val JARGON_REPLACEMENTS = listOf(
        "endpoint" to "接口地址",
        "token" to "额度",
        "SHA-256" to "校验值",
        "描述符" to "说明",
        "签发" to "出具",
        "置信度" to "把握",
    )

    /** 识别「顺便问」显式前缀（trim、忽略大小写）。 */
    fun isSideQuestionTrigger(utterance: String): Boolean {
        val text = utterance.trim().lowercase(Locale.ROOT)
        if (text.isEmpty()) return false
        if (CHINESE_TRIGGER_PREFIXES.any { text.startsWith(it) }) return true
        for (prefix in ENGLISH_TRIGGER_PREFIXES) {
            if (text == prefix) return true
            if (text.startsWith(prefix)) {
                val next = text[prefix.length]
                if (!next.isLetterOrDigit()) return true
            }
        }
        return false
    }

    /** 识别旁路内要求动手操作 / 控机 / 修改 / 执行的请求（Fail-Closed：命中即转二选一）。 */
    fun detectWriteOrControlIntent(utterance: String): Boolean {
        val text = utterance.trim().lowercase(Locale.ROOT)
        if (text.isEmpty()) return false
        return WRITE_OR_CONTROL_KEYWORDS.any { text.contains(it) }
    }

    /** 带回主线摘要：简洁中文、上限 400 字、无密钥无工程术语。 */
    fun buildBringBackSummary(turns: List<Pair<String, String>>): String {
        val lines = mutableListOf<String>()
        for ((rawQuestion, rawAnswer) in turns) {
            val question = plainCopy(rawQuestion).take(MAX_QUESTION_CHARS)
            val answer = plainCopy(rawAnswer).take(MAX_ANSWER_CHARS)
            if (question.isEmpty() && answer.isEmpty()) continue
            val line = buildString {
                append(lines.size + 1).append(". ")
                if (question.isNotEmpty()) append("问：").append(question)
                if (answer.isNotEmpty()) {
                    if (question.isNotEmpty()) append(' ')
                    append("答：").append(answer)
                }
            }
            lines += line
        }
        if (lines.isEmpty()) return ""
        val header = BRING_BACK_HEADER
        val sb = StringBuilder(header)
        for (line in lines) {
            if (sb.length + 1 + line.length > MAX_BRING_BACK_CHARS) break
            sb.append('\n').append(line)
        }
        if (sb.length == header.length) {
            val room = MAX_BRING_BACK_CHARS - header.length - 1
            if (room > 1) sb.append('\n').append(lines.first().take(room - 1).trimEnd()).append('…')
        }
        return sb.toString().take(MAX_BRING_BACK_CHARS)
    }

    /** 摘要用白话改写：先走 ChatHistoryStore.clean 脱敏，再抹掉常见工程术语与密钥形态。 */
    internal fun plainCopy(raw: String): String {
        var text = ChatHistoryStore.clean(raw)
        text = SECRET_LIKE.replace(text, "[已隐藏]")
        for ((term, plain) in JARGON_REPLACEMENTS) {
            text = text.replace(term, plain, ignoreCase = true)
        }
        return WHITESPACE.replace(text, " ").trim()
    }
}

/** 旁路快照上下文构造器。 */
internal object SideConversationContextBuilder {
    const val DEFAULT_MAX_MESSAGES = 6
    const val DEFAULT_CHAR_BUDGET = 2400
    const val MAX_MESSAGE_CHARS = 300
    const val MAX_ACTIVITY_CHARS = 600
    const val READ_ONLY_BOUNDARY = "当前为只读旁路对话：只回答、查询、计算或解读当前状态，严禁调用控机或写操作。"

    private const val SIDE_PROTOCOL = "只回答、查询、计算或解读当前状态，不执行任何操作。"
    private const val SIDE_MODE = "用简洁自然的中文回答旁路小问题，不用 Markdown 列表和代码块。"
    private const val ACTIVITY_DATA_NAME = "RECENT_MODULE_ACTIVITY"
    private val WHITESPACE = Regex("[\\s\\p{Z}\\p{Cc}]+")

    data class BuiltContext(
        val systemPrompt: String,
        val contextText: String,
        val includedMessages: Int,
        val usedChars: Int,
        val truncated: Boolean,
    )

    private data class MessageLine(val line: String)

    /** 与主线一致的稳定系统前缀（IMMUTABLE_CORE）+ 极简只读边界。 */
    fun buildSystemPrompt(): String {
        val base = CloudSlowBrainProtocol.systemPrompt(
            entry = PromptBudgetPolicy.Entry.TEXT,
            protocol = SIDE_PROTOCOL,
            mode = SIDE_MODE,
            languageMode = LanguageMode.AUTO,
            persona = PersonaPreference.DEFAULT,
        )
        return "$base\n$READ_ONLY_BOUNDARY"
    }

    fun build(
        recentMessages: List<ChatMessage>,
        activity: CrossModuleActivityBoard.PromptData?,
        mainTaskTitle: String,
        mainTaskStatus: String,
        allowedToolNames: List<String> = SideConversationToolPolicy.ALLOWED_READ_ONLY_TOOLS.toList(),
        maxMessages: Int = DEFAULT_MAX_MESSAGES,
        charBudget: Int = DEFAULT_CHAR_BUDGET,
    ): BuiltContext {
        val budget = charBudget.coerceAtLeast(0)
        val truncated = booleanArrayOf(false)

        val meta = StringBuilder()
        fun appendMeta(rawLine: String) {
            val line = rawLine.replace(WHITESPACE, " ").trim()
            if (line.isEmpty()) return
            val separator = if (meta.isEmpty()) 0 else 1
            if (meta.length + separator + line.length <= budget) {
                if (meta.isNotEmpty()) meta.append('\n')
                meta.append(line)
                return
            }
            val room = budget - meta.length - separator
            if (room >= 12) {
                if (meta.isNotEmpty()) meta.append('\n')
                meta.append(line.take(room - 1)).append('…')
            }
            truncated[0] = true
        }

        safeLine(mainTaskTitle, 60).takeIf(String::isNotEmpty)?.let { appendMeta("主线任务：$it") }
        safeLine(mainTaskStatus, 40).takeIf(String::isNotEmpty)?.let { appendMeta("主线状态：$it") }
        val tools = allowedToolNames
            .map { it.trim() }
            .filter { SideConversationToolPolicy.isToolAllowed(it) }
            .distinct()
            .take(12)
        if (tools.isNotEmpty()) appendMeta("可用只读能力：${tools.joinToString("、")}")
        safeActivity(activity)?.let { appendMeta("最近动态：$it") }

        // 只保留 USER / ASSISTANT 且未污染的最近消息，从最新往回装入预算。
        val candidates = mutableListOf<MessageLine>()
        val limited = recentMessages.takeLast(maxMessages.coerceAtLeast(0))
        for (message in limited) {
            if (message.role != ChatRole.USER && message.role != ChatRole.ASSISTANT) continue
            val raw = message.content
            if (raw.isBlank() || CrossModuleActivityBoard.hasTaint(raw)) continue
            val cleaned = ChatHistoryStore.clean(raw).replace(WHITESPACE, " ").trim()
            if (cleaned.isEmpty() || CrossModuleActivityBoard.hasTaint(cleaned)) continue
            val label = if (message.role == ChatRole.USER) "用户" else "助手"
            val text = cleaned.take(MAX_MESSAGE_CHARS)
            candidates += MessageLine("$label：$text")
        }

        val keptReversed = mutableListOf<String>()
        val available = (budget - meta.length).coerceAtLeast(0)
        var usedInside = 0
        if (candidates.isNotEmpty() && available > 0) {
            val header = "主线最近对话："
            var remaining = available
            if (remaining < header.length) {
                truncated[0] = true
            } else {
                remaining -= header.length
                var firstLine = true
                for (candidate in candidates.asReversed()) {
                    val separator = 1
                    val cost = separator + candidate.line.length
                    if (cost <= remaining) {
                        keptReversed += candidate.line
                        remaining -= cost
                        usedInside += cost
                        firstLine = false
                    } else {
                        val room = remaining - separator
                        if (room >= 24) {
                            keptReversed += candidate.line.take(room - 1).trimEnd() + "…"
                            remaining = 0
                            usedInside += separator + keptReversed.last().length
                        }
                        truncated[0] = true
                        break
                    }
                }
                if (keptReversed.isNotEmpty()) {
                    usedInside += header.length
                } else {
                    // 只够放下标题但没有任何消息，则整体不展示标题。
                    usedInside = 0
                    truncated[0] = true
                }
            }
        }

        val context = buildString {
            append(meta)
            if (keptReversed.isNotEmpty()) {
                if (isNotEmpty()) append('\n')
                append("主线最近对话：")
                for (line in keptReversed.asReversed()) {
                    append('\n').append(line)
                }
            }
        }
        return BuiltContext(
            systemPrompt = buildSystemPrompt(),
            contextText = context.take(budget),
            includedMessages = keptReversed.size,
            usedChars = context.take(budget).length,
            truncated = truncated[0],
        )
    }

    private fun safeLine(raw: String, maxChars: Int): String {
        if (raw.isBlank() || CrossModuleActivityBoard.hasTaint(raw)) return ""
        val cleaned = ChatHistoryStore.clean(raw).replace(WHITESPACE, " ").trim()
        if (cleaned.isEmpty() || CrossModuleActivityBoard.hasTaint(cleaned)) return ""
        return cleaned.take(maxChars)
    }

    private fun safeActivity(activity: CrossModuleActivityBoard.PromptData?): String? {
        val raw = activity?.text ?: return null
        val safeLines = raw.split('\n').asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { line ->
                // 活动板固定头里的数据名不是指令，先替换成普通白话再做污染检查。
                val display = line.replace(ACTIVITY_DATA_NAME, "最近动态")
                if (CrossModuleActivityBoard.hasTaint(display)) null else ChatHistoryStore.clean(display)
            }
            .filterNotNull()
            .filter { it.isNotBlank() }
            .map { it.replace(WHITESPACE, " ") }
            .toList()
        if (safeLines.isEmpty()) return null
        val joined = safeLines.joinToString(" ").trim()
        return joined.take(MAX_ACTIVITY_CHARS).takeIf(String::isNotEmpty)
    }
}