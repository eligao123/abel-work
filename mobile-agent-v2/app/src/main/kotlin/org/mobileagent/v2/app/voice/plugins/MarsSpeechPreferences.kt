package org.mobileagent.v2.app.voice.plugins

import android.content.Context
import org.mobileagent.v2.app.LanguageMode
import org.mobileagent.v2.app.MarsLanguageSupport
import java.util.Locale

/** Language and voice settings contain no provider credentials. Recent input languages are session memory. */
class MarsSpeechPreferences(context: Context) {
    private val store = context.applicationContext.getSharedPreferences("mars_speech", Context.MODE_PRIVATE)
    private val recent = object : LinkedHashMap<String?, Locale>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String?, Locale>): Boolean = size > 16
    }

    fun languageMode(): LanguageMode = LanguageMode.fromStoredValue(store.getString("language", null))

    fun setLanguageMode(mode: LanguageMode) {
        store.edit().putString("language", mode.storedValue()).apply()
    }

    @Synchronized
    fun locale(sessionId: String? = null, text: String = ""): Locale {
        val mode = languageMode()
        val fallback = mode.resolve(recent[sessionId])
        return if (mode == LanguageMode.AUTO) MarsLanguageSupport.detect(text, fallback) else fallback
    }

    @Synchronized
    fun observe(text: String, sessionId: String? = null) {
        MarsLanguageSupport.identify(text, recent[sessionId] ?: Locale.getDefault())?.let { recent[sessionId] = it }
    }

    internal fun legacyVoiceBinding(): TtsVoiceBinding? =
        if (store.contains("provider")) readLegacyVoiceBinding() else null

    private fun readLegacyVoiceBinding(): TtsVoiceBinding = TtsVoiceBinding.fromStoredValues(
        store.getString("provider", null), store.getString("voiceId", null),
        store.getFloat("speechRate", 1f), store.getFloat("pitch", 1f), store.getString("personaId", null),
    )

}
