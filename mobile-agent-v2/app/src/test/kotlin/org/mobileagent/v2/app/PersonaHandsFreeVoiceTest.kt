package org.mobileagent.v2.app

import org.mobileagent.v2.app.fastbrain.PurchasePreparation


import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.chat.SoulDocumentStore
import org.mobileagent.v2.app.voice.plugins.ExternalTtsAttempt
import org.mobileagent.v2.app.voice.plugins.ExternalTtsPlayback
import org.mobileagent.v2.app.voice.plugins.ExternalTtsProvider
import org.mobileagent.v2.app.voice.plugins.ExternalTtsRequest
import org.mobileagent.v2.app.voice.plugins.TtsVoiceBinding
import org.mobileagent.v2.app.voice.plugins.TtsVoiceRouting
import org.mobileagent.v2.kernel.JdbcSqliteStore
import java.nio.file.Path
import java.util.Locale

class PersonaHandsFreeVoiceTest {
    @Test
    fun personaSelectionAndSnapshotUseTheirOwnPersistedVoice(@TempDir dir: Path) {
        val path = dir.resolve("soul.db").toString()
        JdbcSqliteStore.open(path).use { db ->
            val soul = SoulDocumentStore(db, legacyVoiceBinding = { TtsVoiceBinding(voiceId = "legacy") })
            assertEquals("legacy", soul.configuration().voice.voiceId)
            soul.savePersona(PersonaStyle.RELAXED_FRIEND)
            assertNull(soul.configuration().voice.voiceId)
            soul.saveVoice(PersonaStyle.RELAXED_FRIEND, TtsVoiceBinding(voiceId = "local"))
            soul.savePersona(PersonaStyle.CUSTOM, "称呼我队长")
            soul.saveVoice(PersonaStyle.CUSTOM, TtsVoiceBinding(TtsVoiceBinding.Provider.BYOK_EXTERNAL, "external", 1.2f, 0.9f))
            val snapshot = PersonaConfigurationSnapshot(soul.configuration(), LanguageMode.Fixed(Locale.US))
            soul.savePersona(PersonaStyle.RELAXED_FRIEND)
            assertEquals("local", soul.configuration().voice.voiceId)
            soul.restoreConfiguration(snapshot.persona)
            assertEquals("external", soul.configuration().voice.voiceId)
            assertEquals("CUSTOM", soul.configuration().voice.personaId)
            assertEquals("称呼我队长", soul.persona().customText)
            assertEquals(Locale.US, snapshot.language.resolve())
        }
        JdbcSqliteStore.open(path).use { db ->
            val voice = SoulDocumentStore(db).configuration().voice
            assertEquals(TtsVoiceBinding.Provider.BYOK_EXTERNAL, voice.provider)
            assertEquals(1.2f, voice.speechRate)
            assertEquals(0.9f, voice.pitch)
        }
    }

    @Test
    fun speechPreservesFactsAndActionsWithinTheirBudgets() {
        for (locale in MarsLanguageSupport.quickTags.map(Locale::forLanguageTag)) {
            for (tone in ControlTone.entries) {
                for (line in MarsLocalizedCopy.Line.APP_OPENED.ordinal..MarsLocalizedCopy.Line.WORKING.ordinal) {
                    val text = MarsLocalizedCopy.milestone(MarsLocalizedCopy.Line.entries[line], locale, tone)
                    assertTrue(text.length in 1..12, text)
                    assertTrue(MarsLocalizedCopy.isMilestone(text))
                }
            }
        }
        for (tone in ControlTone.entries) {
            val fact = "星云商店20元，选这家吗？"
            val question = MarsLocalizedCopy.clarification(fact, Locale.CHINA, tone)
            assertTrue(question.length <= 25 && fact in question)
            val handoff = MarsLocalizedCopy.handoff(MarsLocalizedCopy.Line.CAPTCHA, Locale.CHINA, tone)
            assertTrue("安全验证" in handoff && "再点继续" in handoff)
            val stop = MarsLocalizedCopy.billingAdvice(DeceptiveBillingGuard.Risk.ADD_ON, Locale.CHINA, tone)
            assertTrue("搭售或延保" in stop && "取消" in stop && stop.count { it == '。' } == 1)
        }
        assertTrue(PurchasePreparation.executionConstraint.isNotBlank())
    }

    @Test
    fun checkoutSpeechKeepsTheAmountAndMerchantInTheSessionLanguage() {
        val summary = org.mobileagent.v2.app.order.CheckoutSummary(
            "¥27.50", "星云商店", "测试地址", "请确认支付",
        )
        val speech = checkoutVoiceCopy(summary, Locale.US)
        assertTrue("¥27.50" in speech && "星云商店" in speech && "confirm the payment" in speech)
        assertFalse("测试地址" in speech)
    }

    @Test
    fun urgentSpeechSkipsExternalAndTimeoutCancelsBeforeFallback() {
        val voice = TtsVoiceBinding(TtsVoiceBinding.Provider.BYOK_EXTERNAL, "fixture")
        assertFalse(TtsVoiceRouting.canTryExternal(voice, immediateLocal = true))
        assertTrue(TtsVoiceRouting.canTryExternal(voice, immediateLocal = false))
        assertEquals(TtsVoiceBinding.Provider.SYSTEM_LOCAL, voice.localFallback().provider)
        var completion: ((Boolean) -> Unit)? = null
        val events = mutableListOf<String>()
        val attempt = ExternalTtsAttempt({ it() }) { events += if (it) "external" else "local" }
        attempt.start(ExternalTtsProvider { _, _, onFinished ->
            completion = onFinished
            ExternalTtsPlayback { events += "cancel" }
        }, ExternalTtsRequest("fixture", Locale.US, voice)) { true }
        assertTrue(events.isEmpty())
        attempt.timeout()
        completion?.invoke(true)
        assertEquals(listOf("cancel", "local"), events)

        val unready = object : ExternalTtsProvider {
            override fun isReady() = false
            override fun speak(request: ExternalTtsRequest, canSpeak: () -> Boolean, onFinished: (Boolean) -> Unit) =
                error("unready provider started")
        }
        ExternalTtsAttempt({ it() }) { events += if (it) "external" else "local" }
            .start(unready, ExternalTtsRequest("fixture", Locale.US, voice)) { true }
        assertEquals("local", events.last())
    }
}
