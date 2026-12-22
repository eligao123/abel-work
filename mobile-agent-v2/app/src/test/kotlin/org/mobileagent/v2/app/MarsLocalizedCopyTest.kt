package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.MarsLocalizedCopy.Line
import org.mobileagent.v2.app.ui.timeline.HumanReadableCopyMapper
import org.mobileagent.v2.app.voice.VoicePromptPolicy
import java.util.Locale

class MarsLocalizedCopyTest {
    @Test
    fun localizesActualPaymentWebHandoffAndMilestoneEntryPoints() {
        val paymentCode = "L2_PAYMENT_CONFIRMATION_REQUIRED"
        val networkCode = "目标解析到非公网 IP（NON_PUBLIC_IP）。"
        val samples = mapOf(
            "zh" to listOf("付款", "网络", "登录", "打开"),
            "en" to listOf("payment", "network", "Sign in", "app"),
            "ja" to listOf("お支払い", "ネットワーク", "ログイン", "アプリ"),
            "ko" to listOf("결제", "네트워크", "로그인", "앱"),
            "es" to listOf("pago", "consulta", "sesión", "App"),
            "fr" to listOf("paiement", "réseau", "Connectez", "Appli"),
            "de" to listOf("Zahlung", "Netzwerk", "Melde", "App"),
            "ar" to listOf("الدفع", "الشبكة", "الدخول", "التطبيق"),
            "ru" to listOf("оплату", "Сеть", "аккаунт", "приложении"),
            "pt" to listOf("pagamento", "consulta", "conta", "app"),
        )
        for ((tag, words) in samples) {
            val locale = Locale.forLanguageTag(tag)
            val payment = HumanReadableCopyMapper.formatPaymentApproval(paymentCode, false, locale)
            val network = HumanReadableCopyMapper.formatWebResearchNote(networkCode, false, locale)
            val login = HumanHandoffBlockerDetector.Type.LOGIN_WALL.message(locale)
            val heartbeat = TaskMilestoneHeartbeat(false, locale) { 0L }
            val milestone = checkNotNull(heartbeat.onTaskEvent(Mode1TaskEvent.TargetAppEntered(0, "example"), { true }))
            for ((word, line) in words.zip(listOf(payment, network, login, milestone))) {
                assertTrue(line.contains(word, ignoreCase = true), line)
                assertFalse(paymentCode in line || "NON_PUBLIC_IP" in line || "LOGIN_REQUIRED" in line)
            }
            assertEquals(login, VoicePromptPolicy.text(VoicePromptPolicy.Kind.BLOCKER, login, locale = locale))
            assertEquals(milestone, VoicePromptPolicy.text(VoicePromptPolicy.Kind.MILESTONE, milestone, locale = locale))
        }
        assertEquals(paymentCode, HumanReadableCopyMapper.formatPaymentApproval(paymentCode, true, Locale.FRANCE))
        assertEquals(networkCode, HumanReadableCopyMapper.formatWebResearchNote(networkCode, true, Locale.FRANCE))
    }

    @Test
    fun unsupportedCopyFallsBackToEnglishAndChoicesUseTheUserLanguage() {
        val locale = Locale.forLanguageTag("is-IS")
        for (line in Line.entries) assertEquals(MarsLocalizedCopy.text(line, Locale.US), MarsLocalizedCopy.text(line, locale))
        assertEquals("¿Café o té?", VoicePromptPolicy.text(VoicePromptPolicy.Kind.CLARIFY,
            "¿Qué prefieres?", listOf("Café", "té"), Locale.forLanguageTag("es")))
        assertEquals("Tee oder Kaffee?", VoicePromptPolicy.text(VoicePromptPolicy.Kind.CLARIFY,
            options = listOf("Tee", "Kaffee"), locale = Locale.GERMAN))
    }
}
