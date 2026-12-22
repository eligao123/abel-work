package org.mobileagent.v2.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.voice.JdkWssWebSocketClient
import org.mobileagent.v2.app.voice.VoiceUserSettings
import org.mobileagent.v2.app.voice.plugins.CascadeAsrConfig
import org.mobileagent.v2.app.voice.plugins.CascadeRecognition
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.CompletableFuture

internal enum class MarsExperienceMode(val strictPolicy: Boolean) {
    STANDARD(strictPolicy = false),
    ELDER_CARE(strictPolicy = true);

    // Keep the saved snapshot as the standard profile. Only effective playback gets the care rate.
    fun configuration(saved: PersonaConfigurationSnapshot): PersonaConfigurationSnapshot {
        if (this == STANDARD) return saved
        val persona = saved.persona
        return saved.copy(persona = persona.copy(voice = persona.voice.withProsody(0.82f, persona.voice.pitch)))
    }

    fun voiceSettings(saved: VoiceUserSettings, dialectAudio: Boolean): VoiceUserSettings {
        if (this == STANDARD) return saved
        val order = if (dialectAudio) {
            (saved.priorityOrder + VoiceUserSettings.DEFAULT_PRIORITY_ORDER).distinct().filter { kind ->
                when (kind) {
                    VoiceEngineKind.CASCADE_FALLBACK -> false
                    VoiceEngineKind.GEMINI_LIVE -> configured(saved.geminiWsUrl, saved.geminiApiKey)
                    VoiceEngineKind.OPENAI_REALTIME_COMPAT -> configured(saved.openAiWsUrl, saved.openAiApiKey)
                }
            }
        } else emptyList()
        return saved.copy(priorityOrder = order + VoiceEngineKind.CASCADE_FALLBACK)
    }

    companion object {
        const val TOOLS_UNAVAILABLE = "关怀模式下可继续语音、对话和查网页。此功能请在标准模式中使用。"

        fun fromStoredValue(value: String?): MarsExperienceMode = entries.firstOrNull { it.name == value } ?: STANDARD

        private fun configured(url: String, key: String): Boolean =
            key.isNotBlank() && key.none { it.isWhitespace() || it.isISOControl() } &&
                runCatching { JdkWssWebSocketClient.validateWssUri(url) }.getOrNull()?.let {
                    it.port in -1..65535 && it.port != 0 && it.fragment == null
                } == true
    }
}

internal class MarsExperiencePreferences(private val store: SharedPreferences) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("mars_experience", Context.MODE_PRIVATE),
    )

    val mode: MarsExperienceMode
        get() = MarsExperienceMode.fromStoredValue(store.getString("mode", null))

    var dialectAudio: Boolean
        get() = store.getBoolean("dialect_audio", false)
        set(value) { store.edit().putBoolean("dialect_audio", value).apply() }

    var handsFreeAutoListen: Boolean
        get() = store.getBoolean("hands_free_auto_listen", true)
        set(value) { store.edit().putBoolean("hands_free_auto_listen", value).apply() }

    fun setMode(mode: MarsExperienceMode) {
        store.edit().putString("mode", mode.name).apply()
    }
}

internal class ElderCareConfirmation(
    val text: String,
    val answer: CompletableFuture<Boolean>,
    private val isCurrent: () -> Boolean,
    private val abandon: () -> Unit,
) {
    fun respond(accepted: Boolean) { answer.complete(accepted && isCurrent()) }
    fun cancel() { abandon() }

    companion object {
        private val amount = Regex("""(?:[¥￥$]\s*\d|[\d零一二两三四五六七八九十百千.]+\s*(?:元|块钱|美元|人民币)|amount|fare)""", RegexOption.IGNORE_CASE)
        private val destination = Regex(
            """打车|叫车|滴滴|目的地|导航到|^(?:(?:帮我|请|我想|我要|现在)\s*)*去\p{IsHan}{2,}|taxi|ride to|destination""",
            RegexOption.IGNORE_CASE,
        )
        private val medicine = Regex(
            """买药|药店|药品|[\p{IsHan}]{2,}(?:胶囊|颗粒|口服液|滴眼液|感冒药)|medicine|pharmacy""",
            RegexOption.IGNORE_CASE,
        )

        private val LEADING_FILLER = Regex("^(?:(?:呃+|额+|嗯+|啊+|哦+|喔+|那个|就是)[\\s,，、]*)+")
        private val NEGATIVE_EXACT = setOf(
            "不对", "不是", "不是的", "错了", "说错了", "听错了", "不对不对",
            "不要", "不用", "不用了", "算了", "取消", "停", "停下", "停止",
            "重说", "重新说", "不", "不行", "不好", "别", "没有", "no", "cancel", "stop",
        )
        private val NEGATIVE_PREFIX = listOf(
            "不对", "不是", "错了", "说错", "听错", "不要", "不用", "算了",
            "取消", "重说", "重新说", "不行", "不好", "别",
        )
        private val AFFIRMATIVE_EXACT = setOf(
            "对", "对的", "对呀", "对啊", "对对", "对对对", "是的", "是", "是啊",
            "没错", "正确", "好", "好的", "好呀", "好吧", "行", "行吧",
            "可以", "可以的", "没问题", "就这样", "就这个", "就按这个", "确认",
            "继续", "嗯", "嗯对", "嗯好", "嗯嗯", "ok", "okay", "yes",
        )
        private val QUICK_ACTION_CANCELS = setOf(
            "取消", "算了", "不要", "不要了", "不用", "不用了", "停", "停下", "停止",
            "不去了", "不买了", "不找了", "cancel", "stop",
        )

        private fun cleanPhrase(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .trim()
            .trimEnd('.', '。', '！', '!', '？', '?', '～', '~', '，', ',')
            .trim()

        fun containsKeyField(text: String): Boolean =
            amount.containsMatchIn(text) || destination.containsMatchIn(text) || medicine.containsMatchIn(text)

        fun requiresRecognitionReview(result: CascadeRecognition, controlsApp: Boolean = false): Boolean =
            result.requiresConfirmation || (result.confidence ?: 1f) < CascadeAsrConfig.ELDER_CONFIRM_BELOW ||
                containsKeyField(result.text) || controlsApp

        fun reviewText(text: String): String? {
            if (Gate1TaintScanner.containsTaint(text) || HumanHandoffBlockerDetector.isCredentialField(text) ||
                text.length > 200
            ) return null
            return ChatHistoryStore.clean(text).takeIf { it == text.trim() && it.isNotBlank() }
        }

        fun readback(text: String, voiceReplyEnabled: Boolean = true): String =
            if (voiceReplyEnabled) "我听到的是，$text。对吗？直接说对或不对，也可以点屏幕。"
            else "我听到的是，$text。请在屏幕上点对或不对。"

        /** Classifies spoken confirmation answers fail-closed (`true` = confirm, `false` = reject, `null` = retry). */
        fun classifyVoiceAnswer(raw: String): Boolean? {
            if (Gate1TaintScanner.containsTaint(raw) || HumanHandoffBlockerDetector.isCredentialField(raw)) {
                return false
            }
            val base = cleanPhrase(raw)
            if (base.isEmpty()) return null
            if (base in NEGATIVE_EXACT || NEGATIVE_PREFIX.any(base::startsWith)) return false
            if (base in AFFIRMATIVE_EXACT) return true
            val stripped = cleanPhrase(LEADING_FILLER.replace(base, ""))
            if (stripped.isEmpty()) return null
            if (stripped in NEGATIVE_EXACT || NEGATIVE_PREFIX.any(stripped::startsWith)) return false
            if (stripped in AFFIRMATIVE_EXACT) return true
            return null
        }

        fun isQuickActionCancel(raw: String): Boolean {
            val base = cleanPhrase(raw)
            if (base.isEmpty()) return false
            if (base in QUICK_ACTION_CANCELS) return true
            val stripped = cleanPhrase(LEADING_FILLER.replace(base, ""))
            return stripped.isNotEmpty() && stripped in QUICK_ACTION_CANCELS
        }
    }
}

internal object ElderHandsFreeAutoListenGate {
    enum class Decision { AUTO_START, NEEDS_MIC_PERMISSION, SKIP }

    fun evaluate(
        elderCare: Boolean,
        autoListenEnabled: Boolean,
        emergencyStopped: Boolean,
        hasMicPermission: Boolean,
        voiceActiveOrConnecting: Boolean,
        taskRunning: Boolean,
        showingTextChat: Boolean,
        confirmationOrQuickPromptActive: Boolean,
        alreadyAttemptedThisForeground: Boolean,
        suppressedByUserHangup: Boolean,
    ): Decision {
        if (!elderCare || !autoListenEnabled || emergencyStopped || voiceActiveOrConnecting ||
            taskRunning || showingTextChat || confirmationOrQuickPromptActive ||
            alreadyAttemptedThisForeground || suppressedByUserHangup
        ) {
            return Decision.SKIP
        }
        return if (hasMicPermission) Decision.AUTO_START else Decision.NEEDS_MIC_PERMISSION
    }
}

/** Short-lived same-generation cache so a voice-confirmed goal is not prompted twice across ASR -> tool handoff. */
internal class RecentCareConfirmationCache(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = DEFAULT_TTL_MS,
) {
    private data class Entry(val normalizedGoal: String, val generation: Any, val confirmedAtMs: Long)

    @Volatile
    private var latest: Entry? = null

    fun record(goal: String, generation: Any) {
        val normalized = normalize(goal)
        if (normalized.isEmpty()) return
        latest = Entry(normalized, generation, nowMs())
    }

    fun matches(goal: String, generation: Any): Boolean {
        val entry = latest ?: return false
        if (entry.generation !== generation) return false
        val elapsed = nowMs() - entry.confirmedAtMs
        if (elapsed < 0L || elapsed > ttlMs) return false
        return entry.normalizedGoal == normalize(goal)
    }

    fun clear() {
        latest = null
    }

    private fun normalize(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC).trim()

    companion object {
        const val DEFAULT_TTL_MS = 20_000L
    }
}

internal object ElderCareHandoffCopy {
    fun instruction(type: HumanHandoffBlockerDetector.Type): String = when (type) {
        HumanHandoffBlockerDetector.Type.SYSTEM_PERMISSION -> "请在弹窗里亲自选择是否允许。"
        HumanHandoffBlockerDetector.Type.CAPTCHA_VERIFICATION -> "请在当前页面完成验证。"
        HumanHandoffBlockerDetector.Type.LOGIN_WALL -> "请在当前应用亲自登录。"
    }

    fun forFamily(type: HumanHandoffBlockerDetector.Type): String =
        "手机助手已暂停，需要你帮我操作手机。${instruction(type)}"

    fun copyToClipboard(context: Context, type: HumanHandoffBlockerDetector.Type) {
        val copied = runCatching {
            context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("请家人帮忙", forFamily(type)))
        }.isSuccess
        Toast.makeText(context, if (copied) "已复制，可以发给家人" else "暂时无法复制，请返回 Abel 重试。", Toast.LENGTH_SHORT).show()
    }
}
