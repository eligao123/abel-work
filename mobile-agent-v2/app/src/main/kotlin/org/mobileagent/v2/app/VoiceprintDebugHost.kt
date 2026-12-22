package org.mobileagent.v2.app

import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.ui.widget.VoiceprintMorph
import org.mobileagent.v2.app.ui.widget.VoiceprintVisualState

/** Host abstraction implemented by MainActivity; debug-only receiver lives strictly in app/src/debug/. */
internal interface VoiceprintDebugHost {
    fun applyVoiceprintPreview(
        theme: String?,
        state: VoiceprintVisualState?,
        morph: VoiceprintMorph?,
        muted: Boolean?,
        rms: Double?,
        steps: Int?,
    )

    fun dismissVoiceprintPreviewToTyping()
    fun returnVoiceprintPreviewFromTyping()
    fun hangupVoiceprintPreview()
    fun renderPreviewMessagesAndScroll(sessionId: String, messages: List<ChatMessage>, scrollY: Int)
    fun currentTimelineScrollYForPreview(): Int
    fun clearVoiceprintPreview()
}
