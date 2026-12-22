package org.mobileagent.v2.app.voice

import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.LanguageMode
import org.mobileagent.v2.app.voice.plugins.CascadeAsrConfig
import org.mobileagent.v2.app.voice.plugins.ExternalTtsAttempt
import org.mobileagent.v2.app.voice.plugins.ExternalTtsPlayback
import org.mobileagent.v2.app.voice.plugins.ExternalTtsProvider
import org.mobileagent.v2.app.voice.plugins.ExternalTtsRequest
import org.mobileagent.v2.app.voice.plugins.SystemTtsVoice
import org.mobileagent.v2.app.voice.plugins.TtsVoiceBinding
import org.mobileagent.v2.app.voice.plugins.TtsVoiceBinding.Provider.BYOK_EXTERNAL
import org.mobileagent.v2.app.voice.plugins.TtsVoiceRouting
import java.util.Locale

class CascadeSpeechRoutingTest {
    @Test
    fun asrLanguageExtrasTrackFixedDeviceAndRecentLocales() {
        val device = Locale.CANADA_FRENCH
        val fixed = LanguageMode.fromStoredValue("es-MX").resolve(Locale.KOREA, device)
        for ((locale, tag) in listOf(
            fixed to "es-MX", LanguageMode.AUTO.resolve(device = device) to "fr-CA",
            LanguageMode.AUTO.resolve(Locale.KOREA, device) to "ko-KR",
        )) {
            val extras = CascadeAsrConfig.languageExtras(locale)
            assertEquals(tag, extras[RecognizerIntent.EXTRA_LANGUAGE])
            assertEquals(tag, extras[RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE])
        }
    }

    @Test
    fun ttsDetectsEachSentenceAndSupportsExplicitLocaleHints() {
        val reply = "Bonjour, je peux vous aider ! こんにちは、どうしましたか？"
        val chunks = TtsVoiceRouting.chunks(reply, Locale.US, null, 900)
        assertEquals(listOf("fr", "ja"), chunks.map { it.locale.language })
        for (chunk in chunks) assertEquals(chunk.text, reply.substring(chunk.start, chunk.start + chunk.text.length))
        assertTrue(TtsVoiceRouting.chunks(reply, Locale.US, Locale.KOREA, 900).all { it.locale == Locale.KOREA })
        assertEquals(listOf("abc", "😀d"), TtsVoiceRouting.chunks("abc😀d", Locale.US, null, 4).map { it.text })
    }

    @Test
    fun ttsMissingPackTriesBaseThenDeviceThenUsWithSetterFailureHandled() {
        val checks = mutableListOf<Locale>()
        val target = Locale.forLanguageTag("es-MX")
        val base = Locale.forLanguageTag("es")
        val result = TtsVoiceRouting.selectLocale(target, Locale.JAPAN, available = {
            checks += it
            val status = when (it) {
                target -> TextToSpeech.LANG_MISSING_DATA
                base -> TextToSpeech.LANG_NOT_SUPPORTED
                else -> TextToSpeech.LANG_AVAILABLE
            }
            status >= TextToSpeech.LANG_AVAILABLE
        }, select = {
            if (it == Locale.JAPAN) error("engine rejected locale")
            true
        })
        assertEquals(Locale.US, result)
        assertEquals(listOf(target, base, Locale.JAPAN, Locale.US), checks)
        assertEquals(base, TtsVoiceRouting.selectLocale(target, Locale.JAPAN, { it != target }, { true }))
        assertNull(TtsVoiceRouting.selectLocale(target, Locale.JAPAN, { false }, { error("must not set unsupported locale") }))
    }

    @Test
    fun bindingsClampFiniteParametersAndOnlySelectCompatibleInstalledVoices() {
        val a = TtsVoiceBinding(voiceId = "fr-ca-voice_2", speechRate = 3f, pitch = 0.1f, personaId = "warm-2")
        assertEquals("fr-ca-voice_2", a.voiceId)
        assertEquals("warm-2", a.personaId)
        assertEquals(1.5f, a.speechRate)
        assertEquals(0.7f, a.pitch)
        val invalid = TtsVoiceBinding(voiceId = "bad\"}\n", speechRate = -2f, pitch = Float.POSITIVE_INFINITY)
        assertNull(invalid.voiceId)
        assertNull(TtsVoiceBinding(voiceId = "a".repeat(129)).voiceId)
        assertEquals(0.6f, invalid.speechRate)
        assertEquals(1.3f, invalid.pitch)
        assertEquals(1f, TtsVoiceBinding(speechRate = Float.NaN).speechRate)

        val requested = SystemTtsVoice("fr-ca-voice_2", Locale.CANADA_FRENCH, false)
        val other = SystemTtsVoice("fr-fr-loc", Locale.FRANCE, false)
        val voices = listOf(other, requested, requested.copy(id = "online", requiresNetwork = true),
            SystemTtsVoice("en-us", Locale.US, false))
        assertEquals(listOf(requested, other), TtsVoiceRouting.systemVoices(voices, Locale.CANADA_FRENCH))
        assertEquals(requested, TtsVoiceRouting.boundSystemVoice(a, voices, Locale.CANADA_FRENCH))
        assertNull(TtsVoiceRouting.boundSystemVoice(a, voices, Locale.US))
        assertNull(TtsVoiceRouting.boundSystemVoice(TtsVoiceBinding(BYOK_EXTERNAL, a.voiceId), voices, Locale.FRANCE))
    }

    @Test
    fun externalCannotStrandPlaybackAndCancelledCallbacksCannotStartLocalAudio() {
        val request = ExternalTtsRequest("Bonjour.", Locale.FRANCE, TtsVoiceBinding(BYOK_EXTERNAL, "external-id"))
        for (provider in listOf(null, ExternalTtsProvider { _, _, _ -> error("unavailable") }, ExternalTtsProvider { _, _, _ -> null })) {
            val completed = mutableListOf<Boolean>()
            ExternalTtsAttempt({ it() }, completed::add).start(provider, request) { true }
            assertEquals(listOf(false), completed)
        }

        for (outcome in listOf(true, false, null)) {
            val callbacks = ArrayDeque<() -> Unit>()
            val completed = mutableListOf<Boolean>()
            var cancelled = false
            lateinit var externalFinished: (Boolean) -> Unit
            val provider = ExternalTtsProvider { actual, _, finish ->
                assertEquals(request, actual)
                externalFinished = finish
                ExternalTtsPlayback { cancelled = true }
            }
            val attempt = ExternalTtsAttempt(callbacks::addLast, completed::add)
            attempt.start(provider, request) { true }
            if (outcome == null) attempt.timeout() else externalFinished(outcome)
            while (callbacks.isNotEmpty()) callbacks.removeFirst()()
            assertEquals(listOf(outcome == true), completed)
            assertEquals(outcome != true, cancelled)
            externalFinished(true)
            callbacks.removeFirst()()
            assertEquals(1, completed.size)
        }

        val completed = mutableListOf<Boolean>()
        val callbacks = ArrayDeque<() -> Unit>()
        val attempt = ExternalTtsAttempt(callbacks::addLast, completed::add)
        attempt.start(ExternalTtsProvider { _, _, finish ->
            finish(false)
            ExternalTtsPlayback { }
        }, request) { true }
        attempt.cancel()
        callbacks.removeFirst()()
        assertFalse(completed.isNotEmpty())
    }
}
