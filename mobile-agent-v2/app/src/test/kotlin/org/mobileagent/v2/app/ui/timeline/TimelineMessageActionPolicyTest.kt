package org.mobileagent.v2.app.ui.timeline

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.terminal.SemanticRouteRetry
import org.mobileagent.v2.app.terminal.TimelineFailureCopy

class TimelineMessageActionPolicyTest {
    private fun assistant(content: String, cardJson: String? = null, streaming: Boolean = false) =
        ChatMessage("m-1", "s-1", ChatRole.ASSISTANT, ChatMessageKind.TEXT, content, cardJson, 0L, isStreaming = streaming)

    @Test
    fun degradedRepliesHideOfficeActionsAndOfferRetry() {
        val contents = listOf(
            "云端文本回复超时，请重试。",
            "云端模型鉴权失败（HTTP 401/403），请检查 API Key 是否有效。",
            "云端模型鉴权失败，请检查 API Key 或服务商配置。",
            "云端服务请求过于频繁，请稍后重试。",
            "云端模型服务暂时波动，请稍后重试。",
            "语义路由超时，请稍后再试。",
            "语义路由暂不可用，请稍后再试。",
            "请求失败，HTTP 500，请稍后再试。",
            "无法连接云端模型服务，请检查网络或服务地址。",
            "槽位 主力 的模型档案暂时不可用，请稍后重试，或检查当前 API Key 与网络连接。",
            "槽位 主力 的可用模型档案均处于冷却期，请稍后重试或切换备选 Key。",
            TimelineFailureCopy.SEMANTIC_MESSAGE,
        )
        for (content in contents) {
            val message = assistant(content)
            assertTrue(TimelineMessageActionPolicy.isErrorOrDegradedReply(message), content)
            val actions = TimelineMessageActionPolicy.actions(message)
            assertTrue(actions.showRetry, content)
            assertTrue(actions.showCopy, content)
            assertFalse(actions.showOfficeActions, content)
            assertFalse(actions.showReadAloud, content)
        }
        val semantic = assistant("旧语义文案", SemanticRouteRetry("帮我整理会议纪要").encode())
        assertTrue(TimelineMessageActionPolicy.isErrorOrDegradedReply(semantic))
    }

    @Test
    fun normalRepliesKeepOfficeAndReadAloudActions() {
        val normal = assistant("这是正常回答。\n1. 第一条\n2. 第二条\n3. 第三条")
        assertFalse(TimelineMessageActionPolicy.isErrorOrDegradedReply(normal))
        val actions = TimelineMessageActionPolicy.actions(normal)
        assertTrue(actions.showCopy)
        assertTrue(actions.showOfficeActions)
        assertTrue(actions.showReadAloud)
        assertFalse(actions.showRetry)

        val nonErrorMention = assistant("这次失败总结成了三条经验，供后面参考。")
        assertFalse(TimelineMessageActionPolicy.isErrorOrDegradedReply(nonErrorMention))
    }
}
