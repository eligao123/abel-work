package org.mobileagent.v2.app.chat

import org.mobileagent.v2.app.terminal.containsRemoteSecret
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec

/**
 * Pure Kotlin generator / sanitizer for Option A async follow-up suggestion pills.
 *
 * Runs strictly after a normal assistant reply has been persisted; never blocks streaming,
 * filters unsafe/tainted items, and classifies execution-style suggestions so taps prefill
 * instead of auto-dispatching sensitive device or coding actions.
 */
internal object FollowUpSuggestionGenerator {
    private const val MIN_REPLY_CHARS = 10
    private const val MAX_USER_CHARS = 240
    private const val MAX_REPLY_CHARS = 480
    private const val MAX_WELLNESS_CHARS = 140
    private const val MIN_SUGGESTION_CHARS = 2
    private const val MAX_SUGGESTION_CHARS = 22
    private const val MAX_SUGGESTIONS = 3

    private val jsonCodec = StrictJsonCodec()
    private val LEADING_BULLET = Regex("""^(?:\d+[.、)\]]\s*|[-*•·]\s*|["“‘']+|["”’']+$)""")
    private val TRAILING_QUOTE = Regex("""["”’']+$""")
    private val UNSAFE_SUGGESTION_REGEX = Regex(
        """支付|付款|转账|提现|密码|验证码|删除|清空|卸载|格式化|提交订单|允许下单|授权付款""",
    )
    private val ACTION_SUGGESTION_REGEX = Regex(
        """^(?:/|打开|帮我点|帮我买|帮我下单|去美团|去淘宝|下单|加购|运行|编译|部署|执行|重启)""",
    )

    fun shouldGenerate(
        userText: String,
        assistantReply: String?,
        turnFailed: Boolean,
        blocked: Boolean,
        zeroToken: Boolean,
        emergencyKilled: Boolean,
    ): Boolean {
        if (turnFailed || blocked || zeroToken || emergencyKilled) return false
        val cleanUser = userText.trim()
        val cleanReply = assistantReply?.trim().orEmpty()
        if (cleanUser.isEmpty() || cleanReply.length < MIN_REPLY_CHARS) return false
        if (Gate1TaintScanner.containsTaint(cleanUser) || containsRemoteSecret(cleanUser, null)) return false
        return true
    }

    fun buildRequest(
        userText: String,
        assistantReply: String,
        hasImage: Boolean,
        wellnessSummary: String? = null,
    ): Pair<String, String> {
        val system =
            "根据用户刚问的问题与助手回答，预测用户接下来最可能继续问的 2 到 3 个简短追问。" +
                "仅输出一行 JSON：{\"suggestions\":[\"...\",\"...\"]}。" +
                "要求：与用户语言一致、每条不超过 18 字、紧扣当前话题、贴合用户饮食与生活偏好（若有）、" +
                "绝不生成涉及支付/付款/转账/密码/验证码/删除数据/提交订单的建议。"
        val safeUser = ChatHistoryStore.clean(userText).take(MAX_USER_CHARS)
        val safeReply = ChatHistoryStore.clean(assistantReply).take(MAX_REPLY_CHARS)
        val data = buildString {
            append("USER_MESSAGE: ").append(safeUser).append('\n')
            append("ASSISTANT_REPLY: ").append(safeReply).append('\n')
            append("HAS_IMAGE: ").append(hasImage)
            wellnessSummary?.takeIf { it.isNotBlank() }?.let { pref ->
                append("\nUSER_PREFERENCE: ").append(ChatHistoryStore.clean(pref).take(MAX_WELLNESS_CHARS))
            }
        }
        return system to data
    }

    fun parseAndSanitize(raw: String): List<String> {
        val trimmed = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val jsonSlice = if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            trimmed
        } else {
            val start = trimmed.indexOf('{')
            val end = trimmed.lastIndexOf('}')
            if (start >= 0 && end > start) trimmed.substring(start, end + 1) else return emptyList()
        }
        val parsed = runCatching { jsonCodec.parseObject(jsonSlice) }.getOrNull() ?: return emptyList()
        val items = parsed["suggestions"] as? List<*> ?: return emptyList()
        val seen = HashSet<String>()
        val result = mutableListOf<String>()
        for (rawItem in items) {
            val cleaned = (rawItem as? String)
                ?.replace(Regex("[\\r\\n]+"), " ")
                ?.trim()
                ?.replace(LEADING_BULLET, "")
                ?.replace(TRAILING_QUOTE, "")
                ?.trim()
                .orEmpty()
            if (cleaned.length !in MIN_SUGGESTION_CHARS..MAX_SUGGESTION_CHARS) continue
            if (Gate1TaintScanner.containsTaint(cleaned) || UNSAFE_SUGGESTION_REGEX.containsMatchIn(cleaned)) continue
            val key = cleaned.lowercase()
            if (!seen.add(key)) continue
            result += cleaned
            if (result.size >= MAX_SUGGESTIONS) break
        }
        return result
    }

    fun isActionSuggestion(text: String): Boolean =
        ACTION_SUGGESTION_REGEX.containsMatchIn(text.trim())
}
