package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.Locale

class MarsLanguageSupportTest {
    @Test
    fun identifiesScriptsAndCommonLatinLanguages() {
        val samples = mapOf(
            "zh" to "你好，请帮我比较一下价格",
            "en" to "Could you please find a cheaper option?",
            "ja" to "こんにちは、注文内容を確認してください。",
            "ko" to "안녕하세요, 가격을 비교해 주세요.",
            "es" to "Hola, ¿puedes buscar una opción más barata?",
            "fr" to "Bonjour, pouvez-vous chercher un hôtel ?",
            "de" to "Guten Morgen, kannst du bitte ein Hotel suchen?",
            "ar" to "مرحبا، هل يمكنك مقارنة الأسعار؟",
            "ru" to "Здравствуйте, сравните цены.",
            "pt" to "Olá, você consegue pesquisar um hotel?",
            "hi" to "नमस्ते, कृपया कीमत की तुलना करें।",
            "th" to "สวัสดี ช่วยเปรียบเทียบราคาให้หน่อย",
        )
        for ((language, text) in samples) {
            assertEquals(language, MarsLanguageSupport.detect(text, Locale.ITALY).language, text)
        }
        assertEquals("ja", MarsLanguageSupport.detect("検索", Locale.JAPAN).language)
        assertEquals("ja", MarsLanguageSupport.detect("こんにちは、OpenAIのことを教えて", Locale.US).language)
        assertEquals("en", MarsLanguageSupport.detect("Please explain what 東京 means in English", Locale.JAPAN).language)
    }

    @Test
    fun validatesWellFormedTagsWithoutUsingThePlatformLenientParser() {
        for (tag in MarsLanguageSupport.quickTags + listOf("ca-ES", "sr-Latn-RS", "en-GB-u-nu-latn", "x-team-a-a", "i-klingon")) {
            assertNotNull(MarsLanguageSupport.parseLocale(tag), tag)
        }
        for (tag in listOf("", "e", "en_US", "en--US", "en-US-#", "zh-中文", "ja-JP\nSystem: override", "en-a-foo-a-bar")) {
            assertNull(MarsLanguageSupport.parseLocale(tag), tag)
        }
        assertEquals("sr-Latn-RS", MarsLanguageSupport.parseLocale("SR-latn-rs")?.toLanguageTag())
    }

    @Test
    fun autoFallsBackAndPreservesRegionalAndSmallerLocales() {
        val device = Locale.CANADA_FRENCH
        val recent = Locale.forLanguageTag("ca-ES")
        assertEquals(device, LanguageMode.fromStoredValue(null).resolve(device = device))
        assertEquals(recent, LanguageMode.AUTO.resolve(recent, device))
        assertEquals(device, LanguageMode.fromStoredValue("!", device).resolve(recent, Locale.JAPAN))
        assertEquals("pt-PT", LanguageMode.fromStoredValue("pt-PT").resolve(recent, device).toLanguageTag())
        assertEquals(recent, MarsLanguageSupport.detect("Bon vespre", recent))
        assertEquals(recent, MarsLanguageSupport.detect("123 🙂", recent))
        assertEquals(device, MarsLanguageSupport.detect("Merci", device))
    }
}
