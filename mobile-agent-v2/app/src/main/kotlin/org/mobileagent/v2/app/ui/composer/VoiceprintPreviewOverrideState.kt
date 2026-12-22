package org.mobileagent.v2.app.ui.composer

import org.mobileagent.v2.app.ui.widget.VoiceprintVisualState

/**
 * Debug-preview overrides layered on top of the real voice UI state.
 *
 * Real calls must never write a mute override here: mute truth always comes from
 * [org.mobileagent.v2.app.voice.VoiceUiState.isMuted]. Only [VoiceprintDebugHost] preview
 * entry points may set [visual]/[muted]/[forceConnecting].
 */
class VoiceprintPreviewOverrideState {
    var visual: VoiceprintVisualState? = null
        private set
    var muted: Boolean? = null
        private set
    var forceConnecting: Boolean = false
        private set

    val isPreviewActive: Boolean get() = visual != null || forceConnecting

    fun applyPreview(visual: VoiceprintVisualState?, muted: Boolean?) {
        this.visual = visual
        this.muted = muted
    }

    fun setForceConnecting(enabled: Boolean) {
        forceConnecting = enabled
    }

    fun resolveMuted(realMuted: Boolean): Boolean = muted ?: realMuted

    /** Real user returned to the voice stage: drop any stale preview mute override. */
    fun onReturnToVoice() = clearStaleMute()

    /** Real user toggled mute: drop any stale preview mute override before the session updates. */
    fun onUserToggleMute() = clearStaleMute()

    /** Real dismiss-to-typing only clears the preview visual snapshot; mute stays owned by the session. */
    fun onDismissToTyping() {
        if (!forceConnecting) visual = null
    }

    private fun clearStaleMute() {
        if (!isPreviewActive) muted = null
    }

    fun clear() {
        visual = null
        muted = null
        forceConnecting = false
    }
}
