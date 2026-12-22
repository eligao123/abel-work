package org.mobileagent.v2.app.ui.widget

import org.mobileagent.v2.app.terminal.AuditedNodeChatTool
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.spi.voice.VoiceSessionState

internal object HorizonInteraction {
    fun touch(elder: Boolean) = if (elder) 56 else MarsDimens.MIN_TOUCH_TARGET_DP

    fun sceneHeight(availableDp: Int, voice: Boolean): Int = if (voice) availableDp.coerceIn(260, 600)
        else (availableDp.coerceAtMost(420) + MarsShape.COMPOSER_RADIUS_DP).coerceIn(190, 420)

    fun adaptiveSceneHeight(availableDp: Int, copyHeightDp: Int, voice: Boolean, cramped: Boolean): Int {
        val minNormal = if (voice) 260 else 190
        if (!cramped && availableDp >= minNormal) return sceneHeight(availableDp, voice)
        val cap = if (voice) 600 else 420
        val floor = (copyHeightDp + 20).coerceAtMost(cap)
        return availableDp.coerceAtLeast(floor).coerceAtMost(cap)
    }

    fun toolColumns(widthDp: Int, fontScale: Float): Int = when {
        widthDp < 280 || fontScale >= 1.8f -> 1
        widthDp < 345 || fontScale > 1.35f -> 2
        else -> 3
    }

    fun remoteContext(typing: Boolean, plusOpen: Boolean, slashOpen: Boolean, draft: String): Boolean =
        typing && !slashOpen && (plusOpen || AuditedNodeChatTool.offerForChat(draft))

    const val REPORT = "/swarm 请查资料并交叉核实，写一份深度研报，主题是： "
    const val SEARCH = "联网搜索 "
    const val REMOTE = "帮我看看远端工作区，最近有哪些改动？"
    private val prefixes = listOf(REPORT, SEARCH, "/plan ", "/deep ", "/fast ", "/swarm ")

    fun missingSubject(input: String) = prefixes.any { input.trim() == it.trim() }

    fun draft(existing: String, prefix: String): String {
        if (existing.isBlank() || existing.trim() == "/") return prefix
        if (prefix == REMOTE || existing == REMOTE) return existing
        val oldPrefix = prefixes.firstOrNull { existing.startsWith(it) || existing.trim() == it.trim() }
        val body = when {
            oldPrefix == null -> existing
            existing.trim() == oldPrefix.trim() -> ""
            else -> existing.removePrefix(oldPrefix)
        }
        if (body.trimStart().startsWith('/')) return existing
        return if (prefix.endsWith(' ') || body.isBlank()) prefix + body else "$prefix\n$body"
    }

    fun voiceLabel(state: VoiceSessionState, muted: Boolean): String? = when (state) {
        VoiceSessionState.IDLE, VoiceSessionState.STOPPED, VoiceSessionState.ERROR -> null
        VoiceSessionState.CONNECTING -> "正在连接语音…"
        VoiceSessionState.FAILOVER_SWITCHING -> "正在切换语音线路…"
        else -> when {
            muted -> "麦克风已静音"
            state == VoiceSessionState.SPEAKING -> "Abel 正在回答"
            state == VoiceSessionState.THINKING -> "正在整理思路…"
            else -> "我在听"
        }
    }

    /**
     * Non-elder mode routes live voice through the immersive stage and top return pill; the legacy
     * bottom voice horizon stays suppressed so the empty home scene keeps its centered ball layout.
     */
    fun timelineVoiceLabel(state: VoiceSessionState, muted: Boolean, elderCare: Boolean): String? =
        if (elderCare) voiceLabel(state, muted) else null
}
