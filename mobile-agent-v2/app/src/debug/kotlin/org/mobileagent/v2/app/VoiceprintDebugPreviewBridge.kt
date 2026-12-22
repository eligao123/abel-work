package org.mobileagent.v2.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.ui.widget.VoiceprintMorph
import org.mobileagent.v2.app.ui.widget.VoiceprintVisualState
import java.util.WeakHashMap

internal object VoiceprintDebugPreviewBridge {
    private const val ACTION_PREVIEW = "org.mobileagent.v2.app.DEBUG_VOICEPRINT_PREVIEW"
    private const val TAG = "MarsVoiceprintPreview"
    private val receivers = WeakHashMap<MainActivity, BroadcastReceiver>()

    fun onCreate(activity: MainActivity, intent: Intent?) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, recvIntent: Intent?) {
                if (activity.isDestroyed) return
                applyIntent(activity, recvIntent)
            }
        }
        val filter = IntentFilter(ACTION_PREVIEW)
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            activity.registerReceiver(receiver, filter)
        }
        receivers[activity] = receiver
        applyIntent(activity, intent)
    }

    fun onNewIntent(activity: MainActivity, intent: Intent?) {
        applyIntent(activity, intent)
    }

    fun onDestroy(activity: MainActivity) {
        receivers.remove(activity)?.let { rec ->
            runCatching { activity.unregisterReceiver(rec) }
        }
    }

    private fun applyIntent(activity: MainActivity, intent: Intent?) {
        if (intent == null) return
        val hasAction = intent.hasExtra("vp_action") ||
            intent.hasExtra("vp_state") ||
            intent.hasExtra("vp_morph") ||
            intent.hasExtra("vp_theme")
        if (!hasAction) return

        val host = activity.asVoiceprintDebugHost()
        val action = intent.getStringExtra("vp_action")
        val theme = intent.getStringExtra("vp_theme")
        val state = VoiceprintVisualState.fromWire(intent.getStringExtra("vp_state"))
        val morph = intent.getStringExtra("vp_morph")?.let(VoiceprintMorph::fromWire)
        val muted = if (intent.hasExtra("vp_muted")) intent.getBooleanExtra("vp_muted", false) else null
        val rms = if (intent.hasExtra("vp_rms")) intent.getFloatExtra("vp_rms", 0f).toDouble() else null
        val steps = if (intent.hasExtra("vp_steps")) intent.getIntExtra("vp_steps", 0) else null
        val scrollY = if (intent.hasExtra("vp_scroll_y")) intent.getIntExtra("vp_scroll_y", 0) else 420

        when (action) {
            "seed_chat_and_scroll" -> {
                val now = System.currentTimeMillis()
                val sid = "preview-voiceprint-session"
                val sample = (1..14).map { idx ->
                    ChatMessage(
                        messageId = "pv-$idx",
                        sessionId = sid,
                        role = if (idx % 2 == 1) ChatRole.USER else ChatRole.ASSISTANT,
                        kind = ChatMessageKind.TEXT,
                        content = if (idx % 2 == 1) "第 $idx 条消息：切回打字时保留通话与当前滚动位置。" else "收到第 $idx 条：方案 C 统一独立单环家族，静音为 16 段虚环，急停双实环四向断口并归 0 fps。",
                        cardJson = null,
                        createdAtMs = now + idx * 1000L,
                    )
                }
                host.renderPreviewMessagesAndScroll(sid, sample, scrollY)
                Log.i(TAG, "SEEDED_CHAT scrollTarget=$scrollY")
            }
            "dismiss_to_typing" -> {
                host.dismissVoiceprintPreviewToTyping()
                Log.i(TAG, "DISMISSED_TO_TYPING scrollY=${host.currentTimelineScrollYForPreview()}")
            }
            "return_to_voice" -> {
                host.returnVoiceprintPreviewFromTyping()
            }
            "hangup" -> {
                host.hangupVoiceprintPreview()
                Log.i(TAG, "HANGUP_RESTORED scrollY=${host.currentTimelineScrollYForPreview()}")
            }
            "log_scroll" -> {
                Log.i(TAG, "CURRENT_SCROLL_Y=${host.currentTimelineScrollYForPreview()}")
            }
            "clear" -> {
                host.clearVoiceprintPreview()
            }
            else -> {
                host.applyVoiceprintPreview(
                    theme = theme,
                    state = state,
                    morph = morph,
                    muted = muted,
                    rms = rms,
                    steps = steps,
                )
            }
        }
    }
}
