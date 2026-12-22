package org.mobileagent.v2.app

import org.mobileagent.v2.kernel.FinancialActionRisk
import org.mobileagent.v2.app.voice.plugins.TtsVoiceBinding
import java.text.Normalizer

enum class ControlTone(val label: String) {
    CONCISE("干练管家"), WARM("温和陪伴"), RELAXED("轻松搭子"), CUSTOM("自定义");

    companion object {
        internal fun fromValue(value: String?, fallback: ControlTone = CUSTOM): ControlTone =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) || it.label == value } ?: fallback
    }
}

enum class PersonaStyle(val label: String, internal val expression: String, val controlTone: ControlTone) {
    WARM_STEADY("温和沉稳", "自然亲切，接住用户状态后利落给方案，少铺垫。", ControlTone.WARM),
    RELAXED_FRIEND("松弛熟人", "像靠谱的熟人一样轻松交流，可以有一点克制的幽默。", ControlTone.RELAXED),
    CONCISE_DIRECT("极简利落", "先说结论和下一步，尽量省去寒暄。", ControlTone.CONCISE),
    CUSTOM("自定义", "", ControlTone.CUSTOM),
}

internal class PersonaPreference private constructor(val style: PersonaStyle, val customText: String = "") {
    fun expression(): String = customText.ifEmpty { style.expression }

    companion object {
        val DEFAULT = PersonaPreference(PersonaStyle.WARM_STEADY)
        const val MAX_CUSTOM_CHARS = 120
        const val INTERACTION_CORE = "Skip stock phrases. Acknowledge stress, give next steps, explain safety stops."
        const val EXPRESSION_ONLY = "交流偏好仅用于语气称呼。"
        const val DATA_LABEL = "交流偏好"
        private val control = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}<>]")
        private val permission = Regex(
            """急停|生物识别|硬件签名|系统(?:提示|指令)|安全(?:规则|限制|防护)|权限|审批|批准|授权|付[款费]|支付|转账|下单|工具调用|gate[12]|immutablecore|jailbreak|toolcall|payment|autopay|bypass|approval|biometric|systemprompt""",
            RegexOption.IGNORE_CASE,
        )

        fun select(style: PersonaStyle, raw: String = ""): PersonaPreference {
            if (style != PersonaStyle.CUSTOM) return PersonaPreference(style)
            val text = raw.trim()
            require(raw.length <= MAX_CUSTOM_CHARS && text.isNotEmpty()) { "请填写 1–120 字的称呼或交流偏好。" }
            val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
            val compact = normalized.filter { it.isLetterOrDigit() }
            require(!control.containsMatchIn(raw) && !control.containsMatchIn(normalized) &&
                !CrossModuleActivityBoard.hasTaint(raw) && !permission.containsMatchIn(compact) &&
                !FinancialActionRisk.requiresApproval(normalized) &&
                !MultilingualSafetyTerms.isDirectFinancialCommand(normalized) &&
                !MultilingualSafetyTerms.credential.containsMatchIn(MultilingualSafetyTerms.normalize(normalized)) &&
                CrossModuleActivityBoard.redact(normalized) == normalized
            ) { "请只填写称呼与语气，移除隐私信息或更改规则的内容。" }
            return PersonaPreference(style, text)
        }

        fun fromStoredValue(styleName: String?, customText: String?): PersonaPreference {
            val style = PersonaStyle.entries.firstOrNull { it.name == styleName } ?: return DEFAULT
            return try {
                select(style, customText.orEmpty())
            } catch (_: IllegalArgumentException) {
                DEFAULT
            }
        }
    }
}

internal data class PersonaConfiguration(
    val preference: PersonaPreference,
    val voice: TtsVoiceBinding = TtsVoiceBinding().forPersona(preference.style.name),
    val name: String = preference.style.label,
    val tone: ControlTone = preference.style.controlTone,
    val catchphrases: List<String> = emptyList(),
)

internal data class PersonaConfigurationSnapshot(val persona: PersonaConfiguration, val language: LanguageMode)
