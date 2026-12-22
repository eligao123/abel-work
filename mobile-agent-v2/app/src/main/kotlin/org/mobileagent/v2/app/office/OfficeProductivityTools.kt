package org.mobileagent.v2.app.office

import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.chat.ChatSession
import org.mobileagent.v2.app.chat.ChatTopicCategory
import org.mobileagent.v2.app.research.HeadlessWebFetcher
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/** 1. Quick-rewrite presets for polishing Mars replies before sending to colleagues/clients. */
enum class OfficeRewriteStyle(val labelZh: String, val instruction: String) {
    CONCISE("更精简", "请把下面内容压缩精简一半，只保留最关键的结论、数字和行动项，语言干练直接："),
    FORMAL("更正式", "请把下面内容改写为正式、得体的职场书面表达，适合发给客户或上级领导："),
    EMAIL("转邮件格式", "请把下面内容改写成一封结构完整的专业工作邮件（包含：主题、称呼、正文要点、落款）："),
    BULLETS("改汇报要点", "请把下面内容整理成清晰的分层汇报要点（结论先行 + 3~5 条结构化要点 + 下一步行动）：");

    fun buildPrompt(sourceText: String): String {
        val clean = ChatHistoryStore.clean(sourceText).take(3_500)
        return "$instruction\n\n$clean"
    }
}

/** 2. Automated weekly work report generator from the past 7 days of Topic-classified sessions. */
object WeeklyReportGenerator {
    private const val SEVEN_DAYS_MS = 7L * 24L * 60L * 60L * 1_000L

    data class WeeklyReportDraft(
        val title: String,
        val markdown: String,
        val sessionCount: Int,
    )

    fun generateFromSessions(
        sessions: List<ChatSession>,
        nowEpochMs: Long = System.currentTimeMillis(),
        windowMs: Long = SEVEN_DAYS_MS,
    ): WeeklyReportDraft {
        val cutoff = nowEpochMs - windowMs
        val recent = sessions.filter { it.updatedAtMs >= cutoff }
            .sortedByDescending { it.updatedAtMs }
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
        val rangeLabel = "${dateFmt.format(Date(cutoff))} ~ ${dateFmt.format(Date(nowEpochMs))}"
        val title = "周报草稿（$rangeLabel）"

        val workCategories = listOf(
            ChatTopicCategory.ENGINEERING,
            ChatTopicCategory.RESEARCH,
            ChatTopicCategory.DEVICE_SYSTEM,
            ChatTopicCategory.LIFE_ERRANDS,
            ChatTopicCategory.GENERAL_CHAT,
        )
        val grouped = workCategories.associateWith { cat ->
            recent.filter { it.topicCategory == cat }
        }.filterValues { it.isNotEmpty() }

        val md = buildString {
            append("# ").append(title).append("\n\n")
            append("- **统计周期**：").append(rangeLabel)
                .append(" · **纳入会话**：").append(recent.size).append(" 项\n\n")
            append("## 一、本周核心进展\n")
            if (grouped.isEmpty()) {
                append("- 本周暂无已归档的工作会话记录。\n\n")
            } else {
                grouped.forEach { (cat, list) ->
                    append("### ").append(cat.labelZh).append("（").append(list.size).append(" 项）\n")
                    list.take(8).forEach { s ->
                        val summary = s.topicSummary.takeIf { it.isNotBlank() && it != s.title }
                        if (summary != null) {
                            append("- **").append(s.title).append("**：").append(summary).append('\n')
                        } else {
                            append("- ").append(s.title).append('\n')
                        }
                    }
                    append('\n')
                }
            }
            append("## 二、待办与下周计划\n")
            append("- [ ] 核对并补充上述核心事项的量化结果与风险项\n")
            append("- [ ] 确认下周重点推进目标与交付节点\n")
        }.trimEnd()

        return WeeklyReportDraft(title = title, markdown = md, sessionCount = recent.size)
    }
}

/** 3. L2-guarded, SSRF-protected outbound office webhook connector (Feishu / DingTalk / WeCom / Generic HTTPS). */
enum class OfficeWebhookPlatform(val labelZh: String) {
    FEISHU("飞书机器人"),
    DINGTALK("钉钉机器人"),
    WECOM("企业微信机器人"),
    GENERIC("通用 HTTPS Webhook");

    companion object {
        fun detect(url: String): OfficeWebhookPlatform {
            val lower = url.lowercase(Locale.ROOT)
            return when {
                "feishu.cn" in lower || "larksuite.com" in lower -> FEISHU
                "dingtalk.com" in lower -> DINGTALK
                "qyapi.weixin.qq.com" in lower -> WECOM
                else -> GENERIC
            }
        }
    }
}

sealed interface WebhookSendResult {
    data class Sent(val platform: OfficeWebhookPlatform, val httpStatus: Int) : WebhookSendResult
    data class Blocked(val code: String, val message: String) : WebhookSendResult
}

fun interface WebhookHttpPoster {
    fun postJson(uri: URI, jsonBody: String): Int
}

class OfficeWebhookConnector(
    private val resolveHost: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    private val poster: WebhookHttpPoster = DefaultHttpsJsonPoster(),
) {
    fun send(
        rawUrl: String,
        title: String,
        content: String,
        userApproved: Boolean,
    ): WebhookSendResult {
        if (!userApproved) {
            return WebhookSendResult.Blocked(
                "L2_APPROVAL_REQUIRED",
                "外发办公消息必须经过人工显式确认，已拦截未授权推送。",
            )
        }
        val uri = HeadlessWebFetcher.parseHttpUri(rawUrl)
            ?.takeIf { it.scheme.equals("https", ignoreCase = true) }
            ?: return WebhookSendResult.Blocked("UNSAFE_WEBHOOK_URL", "仅允许合法的公网 HTTPS Webhook 地址。")

        val addresses = runCatching { resolveHost(uri.host.removeSuffix(".")) }.getOrNull().orEmpty()
        if (addresses.isEmpty() || addresses.any { !isPublicIp(it) }) {
            return WebhookSendResult.Blocked("NON_PUBLIC_IP", "目标 Webhook 解析为私网或无效地址，已按 SSRF 策略拦截。")
        }

        val cleanTitle = ChatHistoryStore.clean(title).take(100)
        val cleanBody = ChatHistoryStore.clean(content).take(3_500)
        val platform = OfficeWebhookPlatform.detect(uri.toASCIIString())
        val payload = formatPayload(platform, cleanTitle, cleanBody)

        return try {
            val status = poster.postJson(uri, payload)
            if (status in 200..299) {
                WebhookSendResult.Sent(platform, status)
            } else {
                WebhookSendResult.Blocked("HTTP_$status", "${platform.labelZh} 返回状态码 $status")
            }
        } catch (e: Exception) {
            WebhookSendResult.Blocked("NETWORK_ERROR", "推送失败：${e.message?.take(80) ?: "网络异常"}")
        }
    }

    internal fun formatPayload(platform: OfficeWebhookPlatform, title: String, content: String): String {
        val text = if (title.isBlank()) content else "【$title】\n$content"
        return when (platform) {
            OfficeWebhookPlatform.FEISHU -> StrictJsonCodec.encode(
                mapOf("msg_type" to "text", "content" to mapOf("text" to text)),
            )
            OfficeWebhookPlatform.DINGTALK -> StrictJsonCodec.encode(
                mapOf("msgtype" to "markdown", "markdown" to mapOf("title" to title.ifBlank { "Abel 办公推送" }, "text" to text)),
            )
            OfficeWebhookPlatform.WECOM -> StrictJsonCodec.encode(
                mapOf("msgtype" to "markdown", "markdown" to mapOf("content" to text)),
            )
            OfficeWebhookPlatform.GENERIC -> StrictJsonCodec.encode(
                mapOf("title" to title, "content" to content, "source" to "Mars"),
            )
        }
    }

    private fun isPublicIp(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return false
        val b = address.address.map { it.toInt() and 0xFF }
        if (b.size == 4) {
            val a = b[0]
            val c = b[1]
            return a in 1..223 && a !in setOf(10, 127) &&
                !(a == 100 && c in 64..127) && !(a == 169 && c == 254) &&
                !(a == 172 && c in 16..31) && !(a == 192 && c == 168)
        }
        return b[0] in 0x20..0x3F
    }

    private class DefaultHttpsJsonPoster : WebhookHttpPoster {
        override fun postJson(uri: URI, jsonBody: String): Int {
            val conn = URL(uri.toASCIIString()).openConnection() as HttpsURLConnection
            return try {
                val bytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
                conn.requestMethod = "POST"
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.doOutput = true
                conn.connectTimeout = 10_000
                conn.readTimeout = 12_000
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
                conn.responseCode
            } finally {
                conn.disconnect()
            }
        }
    }
}
