package org.mobileagent.v2.app

import java.util.Locale
import org.mobileagent.v2.kernel.SensitiveTextRedactor

internal const val MODE1_LLM_TIMEOUT_MESSAGE = "云端请求超时，任务已停止，请重试。"

/** Structured milestone events emitted by [Mode1TaskOrchestrator] for UI/voice feedback. */
sealed class Mode1TaskEvent {
    data class Started(val goal: String) : Mode1TaskEvent()
    data class PlanCreated(val plan: Mode1TaskPlan) : Mode1TaskEvent()
    data class PlanUpdated(val plan: Mode1TaskPlan) : Mode1TaskEvent()
    data class TargetAppEntered(val step: Int, val packageName: String) : Mode1TaskEvent()
    data class ClarificationRequested(val step: Int, val question: String, val options: List<String>) : Mode1TaskEvent()
    data class PaymentAuthRequired(val step: Int, val targetPackage: String, val reasonSummary: String) : Mode1TaskEvent()
    data class Completed(val steps: Int, val summary: String?) : Mode1TaskEvent()
    data class Halted(val steps: Int, val reason: String, val emergencyKilled: Boolean) : Mode1TaskEvent()
}

/**
 * Throttled one-way TTS reporter for voice-initiated Mode 1 tasks.
 * Never opens the microphone while an external app is foregrounded, silences immediately on
 * emergency stop, and restricts progress speech to phase transitions >= [minProgressIntervalMs].
 */
class ThrottledMode1VoiceReporter(
    private val speak: (String) -> Unit,
    private val canSpeak: () -> Boolean,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val minProgressIntervalMs: Long = DEFAULT_MIN_PROGRESS_INTERVAL_MS,
    private val suppressInitialStartedAnnouncement: Boolean = true,
    private val appDisplayName: (String) -> String = ::defaultDisplayName,
) {
    private val lock = Any()
    private var lastProgressSpokenAtMs: Long = Long.MIN_VALUE / 4
    private var lastEnteredPackage: String? = null

    fun onEvent(event: Mode1TaskEvent) {
        if (!canSpeak()) return
        val announcement: String? = when (event) {
            is Mode1TaskEvent.Started -> synchronized(lock) {
                val now = nowMillis()
                if (suppressInitialStartedAnnouncement) {
                    lastProgressSpokenAtMs = now
                    null
                } else {
                    lastProgressSpokenAtMs = now
                    "正在为您执行任务。"
                }
            }
            is Mode1TaskEvent.PlanCreated -> synchronized(lock) {
                lastProgressSpokenAtMs = nowMillis()
                sanitizeSpeech(event.plan.formatVoiceSummary(), MAX_PLAN_SPEECH_CHARS)
            }
            is Mode1TaskEvent.PlanUpdated -> null
            is Mode1TaskEvent.TargetAppEntered -> synchronized(lock) {
                val pkg = event.packageName.trim()
                val now = nowMillis()
                if (pkg.isEmpty() ||
                    pkg == lastEnteredPackage ||
                    now - lastProgressSpokenAtMs < minProgressIntervalMs
                ) {
                    null
                } else {
                    lastEnteredPackage = pkg
                    lastProgressSpokenAtMs = now
                    "已进入 ${appDisplayName(pkg)}，正在继续操作。"
                }
            }
            is Mode1TaskEvent.ClarificationRequested -> {
                val cleanQ = sanitizeSpeech(event.question, MAX_QUESTION_CHARS)
                val cleanOpts = event.options
                    .mapNotNull { opt -> sanitizeSpeech(opt, MAX_OPTION_CHARS).takeIf { it.isNotEmpty() } }
                    .take(MAX_SPOKEN_OPTIONS)
                if (cleanOpts.isNotEmpty()) {
                    "需要您确认：$cleanQ。可选项：${cleanOpts.joinToString("，")}。"
                } else {
                    "需要您确认：$cleanQ。"
                }
            }
            is Mode1TaskEvent.PaymentAuthRequired ->
                "已到达支付或身份认证界面，已暂停自动点击，请您本人完成指纹或密码验证。"
            is Mode1TaskEvent.Completed -> {
                val cleanSummary = event.summary?.let { sanitizeSpeech(it, MAX_SUMMARY_CHARS) }.orEmpty()
                if (cleanSummary.isNotEmpty()) "任务已完成：$cleanSummary" else "任务已完成。"
            }
            is Mode1TaskEvent.Halted -> {
                if (event.emergencyKilled) {
                    null
                } else {
                    val reason = event.reason.trim()
                    when {
                        reason == MODE1_LLM_TIMEOUT -> MODE1_LLM_TIMEOUT_MESSAGE
                        reason.startsWith(Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT) ->
                            "等待您确认超时，任务已安全暂停。"
                        reason.startsWith(Mode1HumanIntervention.STATUS_PAYMENT_AUTH_PENDING) ->
                            "页面仍停留在支付验证环节，任务已安全暂停。"
                        reason.startsWith(Mode1HumanIntervention.STATUS_CANCELLED_BY_USER) || reason == "ENDED_BY_USER" ->
                            "任务已取消。"
                        reason.startsWith(TaskLoopPause.STATUS) ->
                            "任务连续未推进，已暂停等待您的确认。"
                        else -> "任务已中止，请在屏幕查看详情。"
                    }
                }
            }
        }
        if (announcement != null && canSpeak()) {
            speak(announcement)
        }
    }

    companion object {
        const val DEFAULT_MIN_PROGRESS_INTERVAL_MS = 5_000L
        private const val MAX_QUESTION_CHARS = 56
        private const val MAX_OPTION_CHARS = 16
        private const val MAX_SUMMARY_CHARS = 48
        private const val MAX_PLAN_SPEECH_CHARS = 110
        private const val MAX_SPOKEN_OPTIONS = 3

        private val SPEECH_REDACTION = SensitiveTextRedactor.Policy(
            secretReplacement = "[已脱敏]",
            pii = SensitiveTextRedactor.PiiPlaceholders(
                otp = "[验证码]",
                id = "[身份证号]",
                card = "[卡号]",
                phone = "[手机号]",
            ),
        )

        internal fun sanitizeSpeech(raw: String, maxChars: Int = 100): String {
            val singleLine = SensitiveTextRedactor.stripSurfaceMarkup(raw, "[已脱敏界面数据]")
                .replace(Regex("[\\u0000-\\u001F\\u007F]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            return SensitiveTextRedactor.redact(singleLine, SPEECH_REDACTION).take(maxChars)
        }

        private val KNOWN_APPS = mapOf(
            "com.sankuai.meituan" to "美团",
            "com.tencent.mm" to "微信",
            "com.eg.android.AlipayGphone" to "支付宝",
            "com.taobao.taobao" to "淘宝",
            "com.jingdong.app.mall" to "京东",
            "com.ss.android.ugc.aweme" to "抖音",
            "com.android.settings" to "设置",
            "com.android.contacts" to "联系人",
            "com.samsung.android.app.contacts" to "联系人",
            "com.miui.contacts" to "联系人",
            "com.oplus.contacts" to "联系人",
            "com.coloros.contacts" to "联系人",
            "com.vivo.contacts" to "联系人",
            "com.huawei.contacts" to "联系人",
            "com.hihonor.contacts" to "联系人",
            "com.sec.android.app.camera" to "相机",
            "com.android.camera2" to "相机",
            "com.miui.camera" to "相机",
            "com.oplus.camera" to "相机",
            "com.vivo.camera" to "相机",
            "com.huawei.camera" to "相机",
            "com.hihonor.camera" to "相机",
        )

        fun defaultDisplayName(packageName: String): String {
            val trimmed = packageName.trim()
            if (trimmed.isEmpty()) return "目标应用"
            KNOWN_APPS[trimmed]?.let { return it }
            return trimmed.substringAfterLast('.')
                .takeIf { it.isNotBlank() }
                ?.replaceFirstChar { ch -> ch.titlecase(Locale.ROOT) }
                ?: trimmed
        }
    }
}
