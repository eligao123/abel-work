package org.mobileagent.v2.app

import java.lang.Character.UnicodeScript
import java.lang.Character.UnicodeScript.*
import java.text.Normalizer
import java.util.IllformedLocaleException
import java.util.Locale

sealed interface LanguageMode {
    data object AUTO : LanguageMode
    data class Fixed(val locale: Locale) : LanguageMode

    fun storedValue(): String = when (this) {
        AUTO -> "AUTO"
        is Fixed -> locale.toLanguageTag()
    }

    fun resolve(recent: Locale? = null, device: Locale = Locale.getDefault()): Locale =
        when (this) {
            AUTO -> recent ?: device
            is Fixed -> locale
        }

    companion object {
        fun fromStoredValue(value: String?, device: Locale = Locale.getDefault()): LanguageMode =
            when (value) {
                null, "AUTO" -> AUTO
                else -> Fixed(MarsLanguageSupport.parseLocale(value) ?: device)
            }
    }
}

/** Script and small word lists only. Ambiguous text inherits the session or device language. */
object MarsLanguageSupport {
    val quickTags = listOf(
        "zh-CN", "zh-TW", "en-US", "ja-JP", "ko-KR", "es-ES", "fr-FR", "de-DE",
        "ar", "ru-RU", "pt-BR", "hi-IN", "th-TH",
    )

    fun parseLocale(tag: String): Locale? {
        val value = tag.trim()
        if (value.isEmpty()) return null
        return try {
            val parsed = Locale.Builder().setLanguageTag(value).build()
            // Locale.Builder accepts and discards repeated extensions on some runtimes.
            val subtags = value.lowercase(Locale.ROOT).split('-')
            val extensions = subtags.takeWhile { it != "x" }.drop(1).filter { it.length == 1 }
            parsed.takeIf {
                extensions.size == extensions.distinct().size &&
                    it.variant.split('_').filter(String::isNotEmpty).let { bits ->
                        bits.size == bits.distinctBy { bit -> bit.lowercase(Locale.ROOT) }.size
                    }
            }
        } catch (_: IllformedLocaleException) {
            null
        }
    }

    fun detect(text: String, fallback: Locale = Locale.getDefault()): Locale = identify(text, fallback) ?: fallback

    internal fun identify(text: String, fallback: Locale): Locale? {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
        val counts = linkedMapOf<UnicodeScript, Int>()
        normalized.codePoints().forEach { cp ->
            if (Character.isLetter(cp)) {
                val script = UnicodeScript.of(cp)
                val group = if (script == KATAKANA) HIRAGANA else script
                if (group != COMMON && group != INHERITED) counts[group] = (counts[group] ?: 0) + 1
            }
        }
        // Han characters are shared by Chinese and Japanese, and may appear in Korean.
        val hanOwner = when {
            HIRAGANA in counts -> HIRAGANA
            HANGUL in counts -> HANGUL
            else -> null
        }
        if (hanOwner != null) counts.remove(HAN)?.let { counts[hanOwner] = counts.getValue(hanOwner) + it }
        val script = counts.maxByOrNull { it.value }?.key ?: return null
        val language = when (script) {
            LATIN -> latinLanguage(normalized, fallback.language)
            HAN -> fallback.language.takeIf { it in setOf("zh", "ja", "yue", "cmn") } ?: "zh"
            else -> SCRIPT_LANGUAGES[script]?.let { languages ->
                fallback.language.takeIf { it in languages } ?: languages.first()
            }
        } ?: return null
        return if (language == fallback.language) fallback else Locale.forLanguageTag(language)
    }

    private fun latinLanguage(text: String, fallback: String): String? {
        val lower = text.lowercase(Locale.ROOT)
        val tokens = WORD.findAll(lower).map { it.value }.toSet()
        val scores = LATIN_WORDS.mapValues { (language, dictionary) ->
            tokens.sumOf { dictionary[it] ?: 0 } + when (language) {
                "es" -> if (lower.any { it in "¿¡ñ" }) 3 else 0
                "pt" -> if (lower.any { it in "ãõ" }) 3 else 0
                "fr" -> if ('œ' in lower) 3 else 0
                "de" -> if ('ß' in lower) 3 else 0
                else -> 0
            }
        }
        val best = scores.values.max()
        if (best < 2) return null
        val winners = scores.filterValues { it == best }.keys
        return if (fallback in winners) fallback else winners.singleOrNull()
    }

    private fun words(common: String, distinct: String): Map<String, Int> =
        common.split(' ').associateWith { 1 } + distinct.split(' ').associateWith { 3 }

    private val WORD = Regex("""[\p{IsLatin}\p{M}]+""")
    private val LATIN_WORDS = mapOf(
        "en" to words(
            "a an and the of to it in for on my is this these no can do we be i help book",
            "hello hi hey thanks thank please would should could with which english what when where how you your good morning yes repeat look search find cheaper explain confirm order",
        ),
        "es" to words(
            "el la los las un una de en con y para por que es tu hoy bien tengo",
            "hola gracias buenos buenas días favor puedes podría quiero gustaría eres dónde cuándo cómo español busca buscar encuentra repite confirmar pagar ahora vale mañana",
        ),
        "fr" to words(
            "le la les un une des de du et dans pour pas je avec tu est bon très nous",
            "bonjour salut merci français pourquoi comment où quand vous peux pouvez veuillez voudrais plaît cherche rechercher répétez répéter payer maintenant oui daccord aujourd demain",
        ),
        "de" to words(
            "der die das ein eine den und es dem ist im am in zu auf für mit von",
            "hallo guten morgen danke bitte deutsch können kannst möchte ich du sie nicht warum wann wo wie suchen suche nochmal wiederholen bezahlen jetzt ja weiter heute günstig",
        ),
        "pt" to words(
            "o a os as um uma do da de em para por que com e favor você bom",
            "olá obrigado obrigada português não manhã hoje agora preciso consegue gostaria cadê onde quando como pesquisar pesquise procura repetir pagamento pagar sim conta",
        ),
    )
    private val SCRIPT_LANGUAGES = mapOf(
        HIRAGANA to listOf("ja"),
        HANGUL to listOf("ko"),
        ARABIC to listOf("ar", "fa", "ur", "ps", "sd", "ug", "ku"),
        CYRILLIC to listOf("ru", "uk", "be", "bg", "sr", "mk", "kk", "ky", "mn"),
        DEVANAGARI to listOf("hi", "mr", "ne", "sa", "kok"),
        THAI to listOf("th"),
        HEBREW to listOf("he", "iw", "yi", "ji"),
        GREEK to listOf("el"),
        BENGALI to listOf("bn", "as"),
        TAMIL to listOf("ta"),
        TELUGU to listOf("te"),
        GUJARATI to listOf("gu"),
        GURMUKHI to listOf("pa"),
        MALAYALAM to listOf("ml"),
        KANNADA to listOf("kn"),
        MYANMAR to listOf("my"),
        GEORGIAN to listOf("ka"),
        ARMENIAN to listOf("hy"),
        ETHIOPIC to listOf("am", "ti"),
        KHMER to listOf("km"),
        LAO to listOf("lo"),
    )
}
