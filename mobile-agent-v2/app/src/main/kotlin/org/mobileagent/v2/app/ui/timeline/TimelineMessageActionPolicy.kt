package org.mobileagent.v2.app.ui.timeline

import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.terminal.SemanticRouteRetry
import org.mobileagent.v2.app.terminal.TimelineFailureCopy

/** Pure action-bar policy for assistant timeline bubbles, including failed/degraded replies. */
data class TimelineMessageActions(
    val showCopy: Boolean,
    val showRetry: Boolean,
    val showOfficeActions: Boolean,
    val showReadAloud: Boolean,
)

object TimelineMessageActionPolicy {
    private val failurePrefixes = listOf(
        "云端文本回复超时",
        "云端模型鉴权失败",
        "云端模型请求触发限流",
        "云端服务请求过于频繁",
        "云端模型服务暂时波动",
        "语义路由超时",
        "语义路由暂不可用",
        "云端文本模型没有返回可用的回复",
        "远端受审节点暂不可达",
        "无法连接云端模型服务",
        "云端文本回复暂不可用",
        "文字回复或任务分流暂不可用",
        "文本回复暂时无法调度",
        "模型返回格式异常",
        "语义路由结果无效",
        "云端返回的语义路由结果无效",
        "当前角色槽位模型均不可用",
        "当前云端模型不支持图片",
        "请求失败，HTTP ",
    )

    private val failureFragments = listOf(
        "的模型档案暂时不可用",
        "的可用模型档案均处于冷却期",
        "的模型档案均处于冷却期",
        "的所有候选模型档案均请求失败",
        "暂无满足能力或已配置的可用模型档案",
        "请检查当前 API Key 与网络连接",
    )

    fun isErrorOrDegradedReply(message: ChatMessage): Boolean {
        if (message.role != ChatRole.ASSISTANT || message.kind != ChatMessageKind.TEXT || message.isStreaming) return false
        val content = message.content.trim()
        if (content.isEmpty()) return false
        if (content == TimelineFailureCopy.SEMANTIC_MESSAGE ||
            TimelineFailureCopy.historicalSemantic(content) ||
            SemanticRouteRetry.decode(message.cardJson) != null
        ) return true
        if (failurePrefixes.any { content.startsWith(it) || content == it }) return true
        if (failureFragments.any { it in content }) return true
        val httpFailure = Regex("""\bHTTP\s+(?:401|403|429|5\d\d)\b""").containsMatchIn(content)
        return httpFailure && (content.length < 120 || "重试" in content || "检查" in content)
    }

    fun actions(message: ChatMessage): TimelineMessageActions {
        val assistantText = message.role == ChatRole.ASSISTANT && message.kind == ChatMessageKind.TEXT
        if (!assistantText) {
            return TimelineMessageActions(
                showCopy = !message.isStreaming,
                showRetry = false,
                showOfficeActions = false,
                showReadAloud = false,
            )
        }
        if (isErrorOrDegradedReply(message)) {
            return TimelineMessageActions(
                showCopy = true,
                showRetry = true,
                showOfficeActions = false,
                showReadAloud = false,
            )
        }
        val canUseReplyActions = !message.isStreaming && message.content.isNotBlank()
        return TimelineMessageActions(
            showCopy = !message.isStreaming,
            showRetry = false,
            showOfficeActions = canUseReplyActions,
            showReadAloud = !message.isStreaming,
        )
    }
}
