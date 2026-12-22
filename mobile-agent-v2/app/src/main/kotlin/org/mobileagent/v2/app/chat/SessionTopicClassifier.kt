package org.mobileagent.v2.app.chat

import org.mobileagent.v2.kernel.SensitiveTextRedactor
import java.text.Normalizer

/**
 * Human-centered automatic conversation topic categories (zero geek jargon).
 * Kept to 5 intuitive everyday buckets so the sidebar stays calm and scannable.
 */
enum class ChatTopicCategory(val labelZh: String, val labelEn: String) {
    LIFE_ERRANDS("生活与出行", "Life & Errands"),
    ENGINEERING("工程与代码", "Engineering & Code"),
    RESEARCH("调研与资料", "Research & Docs"),
    DEVICE_SYSTEM("设备与系统", "Device & System"),
    GENERAL_CHAT("日常交流", "General Chat");

    companion object {
        fun parse(raw: String?): ChatTopicCategory =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: GENERAL_CHAT
    }
}

data class SessionTopicSummary(
    val title: String,
    val summary: String,
    val category: ChatTopicCategory,
)

/**
 * Zero-Token, PII-redacted instant conversation summarizer & topic classifier.
 * Runs locally on the first user turn (and refines when a task/reply lands) without blocking the UI.
 */
object SessionTopicClassifier {
    const val MAX_TITLE_CHARS = 18
    const val MAX_SUMMARY_CHARS = 34

    private val FILLER_PREFIX = Regex(
        """^(?:(?:你好|您好|嗨|hi|hello|请问|麻烦|帮我|帮忙|请帮我|给我|我想|我要|能不能|可以帮我|再帮我|先帮我|试着|请|\/plan|\/fast|\/deep|\/task|\/do|\/research)\s*[,，:：]?\s*)+""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_PUNCT = Regex("""[。！？!?，,；;、\s]+$""")

    private val LIFE_KEYWORDS = Regex(
        """(?i)(?:点外卖|外卖|奶茶|咖啡|瑞幸|星巴克|美团|饿了么|京东|淘宝|拼多多|买|下单|加购|打车|滴滴|高德|导航|路线|机票|火车|高铁|酒店|订餐|餐厅|电影票|快递|超市|菜谱|做饭|旅游|行程|天气)""",
    )
    private val ENGINEERING_KEYWORDS = Regex(
        """(?i)(?:代码|编程|脚本|项目|架构|重构|调试|报错|编译|单测|测试|回测|量化|策略|接口|数据库|sql|python|kotlin|java|rust|golang|typescript|javascript|gradle|git|commit|diff|patch|apk|bug|crash|api|docker|linux|bash|shell|termux|harness|agent|codex)""",
    )
    private val RESEARCH_KEYWORDS = Regex(
        """(?i)(?:比价|查价|价格|多少钱|参数|规格|评测|测评|对比|区别|对比一下|资料|调研|报告|新闻|论文|文档|原理|架构图|优缺点|总结一下|分析一下|搜一下|搜索|查一下|官网|行情|汇率|财报)""",
    )
    private val DEVICE_SYSTEM_KEYWORDS = Regex(
        """(?i)(?:无障碍|权限|蓝牙|wifi|无线网|音量|亮度|闹钟|日程|提醒|备忘录|短信|微信|发消息|打电话|联系人|相册|截图|截屏|设置|本机存储|磁盘|空间|电量|电池|手机|悬浮窗|语音播报|tts|asr|刷机|adb|打开\S{1,8}app|打开设置|切到)""",
    )

    fun classify(
        userText: String,
        assistantReply: String? = null,
        routeHint: String? = null,
    ): SessionTopicSummary {
        val cleanUser = sanitize(userText)
        val cleanReply = assistantReply?.let(::sanitize).orEmpty()
        val combined = "$cleanUser $cleanReply".trim()

        val category = classifyCategory(combined, routeHint)
        val title = buildTitle(cleanUser, category)
        val summary = buildSummary(cleanUser, cleanReply, category)
        return SessionTopicSummary(
            title = title,
            summary = summary,
            category = category,
        )
    }

    fun classifyCategory(text: String, routeHint: String? = null): ChatTopicCategory {
        val hint = routeHint?.trim()?.uppercase().orEmpty()
        when (hint) {
            "WORKSTATION", "QUANT" -> return ChatTopicCategory.ENGINEERING
            "WEB_RESEARCH", "PRICE_COMPARE" -> return ChatTopicCategory.RESEARCH
        }
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
        val explicitResearch = Regex("""(?:对比|比较|评测|测评|调研|优缺点|区别|比价|查价|搜一下|联网搜索|查资料)""").containsMatchIn(normalized)
        val explicitBuild = Regex("""(?i)(?:写一个|写个|重构|调试|报错|编译|单测|回测|脚本|修复|实现|patch|bug|crash|commit|gradle)""").containsMatchIn(normalized)
        return when {
            explicitResearch && !explicitBuild -> ChatTopicCategory.RESEARCH
            ENGINEERING_KEYWORDS.containsMatchIn(normalized) -> ChatTopicCategory.ENGINEERING
            LIFE_KEYWORDS.containsMatchIn(normalized) -> ChatTopicCategory.LIFE_ERRANDS
            RESEARCH_KEYWORDS.containsMatchIn(normalized) -> ChatTopicCategory.RESEARCH
            DEVICE_SYSTEM_KEYWORDS.containsMatchIn(normalized) || hint == "MODE1_GUI" -> ChatTopicCategory.DEVICE_SYSTEM
            else -> ChatTopicCategory.GENERAL_CHAT
        }
    }

    private fun buildTitle(cleanUser: String, category: ChatTopicCategory): String {
        val stripped = FILLER_PREFIX.replace(cleanUser, "")
            .let { TRAILING_PUNCT.replace(it, "") }
            .trim()
        val candidate = (if (stripped.length >= 2) stripped else cleanUser)
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (candidate.isEmpty()) return category.labelZh
        return if (candidate.length <= MAX_TITLE_CHARS) candidate
        else candidate.take(MAX_TITLE_CHARS - 1).trimEnd() + "…"
    }

    private fun buildSummary(cleanUser: String, cleanReply: String, category: ChatTopicCategory): String {
        val base = when {
            cleanReply.length >= 6 -> cleanReply.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()
            cleanUser.isNotBlank() -> cleanUser
            else -> category.labelZh
        }
        val compact = base.replace(Regex("""[#*`>\[\]]+"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (compact.isEmpty()) return category.labelZh
        return if (compact.length <= MAX_SUMMARY_CHARS) compact
        else compact.take(MAX_SUMMARY_CHARS - 1).trimEnd() + "…"
    }

    private fun sanitize(raw: String): String {
        val normalized = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
        val redacted = SensitiveTextRedactor.redact(normalized)
        return ChatHistoryStore.clean(redacted)
    }
}
