package org.mobileagent.v2.app.voice.plugins

import android.speech.RecognizerIntent
import java.io.BufferedReader
import java.text.Normalizer
import java.util.Locale

interface CascadeAsrBridge {
    fun startListening(
        canListen: () -> Boolean,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    ): Boolean

    fun startListeningWithConfidence(
        canListen: () -> Boolean,
        onPartial: (String) -> Unit,
        onFinal: (String, Float?) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit = {},
    ): Boolean = startListening(canListen, onPartial, { onFinal(it, null) }, onError)

    fun startListeningWithResult(
        canListen: () -> Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit = {},
    ): Boolean = startListeningWithConfidence(
        canListen, onPartial, { text, confidence -> onFinal(CascadeRecognition(text, confidence)) }, onError, onSpeechStarted,
    )

    fun startListeningWithResult(
        canListen: () -> Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit = {},
        onStatusHint: (String) -> Unit,
    ): Boolean = startListeningWithResult(canListen, onPartial, onFinal, onError, onSpeechStarted)

    fun startListeningWithResult(
        canListen: () -> Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit = {},
        onStatusHint: (String) -> Unit,
        onAudioLevel: (Float) -> Unit = {},
    ): Boolean = startListeningWithResult(canListen, onPartial, onFinal, onError, onSpeechStarted, onStatusHint)

    /** Cancels and releases the current recognizer before returning. */
    fun stopListening()

    /** Optional connectivity hint used only for user-facing offline/weak-network degradation notices. */
    fun isNetworkAvailable(): Boolean? = null

    /** Optional offline voice pack capability snapshot (defaults to zero-footprint contract). */
    fun offlineCapability(locale: Locale): OfflineVoiceCapabilitySnapshot? = null
}

data class CascadeRecognition(val text: String, val confidence: Float?, val requiresConfirmation: Boolean = false)

internal object CascadeAsrConfig {
    fun languageExtras(locale: Locale): Map<String, String> {
        val tag = locale.toLanguageTag()
        return mapOf(RecognizerIntent.EXTRA_LANGUAGE to tag, RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE to tag)
    }

    /**
     * System SpeechRecognizer (Google Speech Services) reads silence-length extras as Int via
     * Bundle.getInt(), throwing ClassCastException and ignoring Long values. Always emit Int.
     */
    fun silenceTimeoutExtras(elderCare: Boolean): Map<String, Int> = mapOf(
        RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS to
            (if (elderCare) ELDER_COMPLETE_SILENCE_MS else COMPLETE_SILENCE_MS).toInt(),
        RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS to
            (if (elderCare) ELDER_POSSIBLY_COMPLETE_SILENCE_MS else POSSIBLY_COMPLETE_SILENCE_MS).toInt(),
        RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS to
            (if (elderCare) ELDER_MINIMUM_INPUT_MS else MINIMUM_INPUT_MS).toInt(),
    )

    const val MAX_RESULTS = 5
    const val COMPLETE_SILENCE_MS = 2_000L
    const val POSSIBLY_COMPLETE_SILENCE_MS = 1_000L
    const val MINIMUM_INPUT_MS = 1_200L
    const val ELDER_COMPLETE_SILENCE_MS = 3_000L
    const val ELDER_POSSIBLY_COMPLETE_SILENCE_MS = 2_500L
    const val ELDER_MINIMUM_INPUT_MS = 3_000L
    const val ELDER_CONFIRM_BELOW = 0.72f
    const val STANDARD_DEVICE_CONFIRM_BELOW = 0.60f
}

internal class HanPinyin private constructor(private val readings: Array<String?>) {
    fun transliterate(text: String): String = text.codePoints().toArray().joinToString(" ") { codePoint ->
        readings.getOrNull(codePoint - FIRST) ?: String(Character.toChars(codePoint))
    }

    companion object {
        private const val FIRST = 0x3400
        private const val LAST = 0x9fff

        fun load(input: BufferedReader): HanPinyin {
            val readings = arrayOfNulls<String>(LAST - FIRST + 1)
            input.forEachLine { row ->
                val separator = row.indexOf(' ')
                if (!row.startsWith('#') && separator > 0) {
                    val syllable = row.substring(0, separator)
                    for (character in row.substring(separator + 1)) {
                        if (character.code in FIRST..LAST) readings[character.code - FIRST] = syllable
                    }
                }
            }
            return HanPinyin(readings)
        }
    }
}

/** Scores only returned hypotheses. Phonetic evidence must also appear in the leading hypothesis. */
internal class DialectCandidateReranker(
    familyTerms: List<String>,
    private val toPinyin: (String) -> String,
) {
    private data class Term(val text: String, val syllables: List<String>, val weight: Float)
    private data class Candidate(val index: Int, val text: String, val confidence: Float?)

    private val terms = (familyTerms.distinct().map { it to 2f } + ACTION_TERMS.map { it to 1f })
        .distinctBy { it.first }.map { (text, weight) -> Term(normalize(text), fuzzyPinyin(text), weight) }

    fun select(candidates: List<String>, scores: FloatArray?): CascadeRecognition {
        val options = candidates.take(TOP_N).mapIndexedNotNull { index, text ->
            text.trim().takeIf(AsrCandidateSelector::hasSpeech)?.let {
                Candidate(index, it, scores?.getOrNull(index)?.takeIf { confidence -> confidence in 0f..1f })
            }
        }
        val first = options.firstOrNull() ?: return CascadeRecognition("", null)
        val leadingSyllables = fuzzyPinyin(first.text)
        val relevant = terms.filter { leadingSyllables.containsTerm(it.syllables) }
        val best = if (relevant.isEmpty()) first else options.maxBy { candidate ->
            val text = normalize(candidate.text)
            val pinyin = fuzzyPinyin(candidate.text)
            val context = relevant.sumOf {
                when {
                    text.contains(it.text) -> it.weight.toDouble()
                    pinyin.containsTerm(it.syllables) -> it.weight * 0.25
                    else -> 0.0
                }
            }
            context - 0.15 * candidate.index - ((first.confidence ?: 0f) - (candidate.confidence ?: 0f)).coerceAtLeast(0f)
        }
        return CascadeRecognition(
            best.text, best.confidence,
            requiresConfirmation = best.index != first.index ||
                (first.confidence ?: 1f) < CascadeAsrConfig.ELDER_CONFIRM_BELOW,
        )
    }

    internal fun fuzzyPinyin(text: String): List<String> = normalizeFuzzySyllables(text, toPinyin)

    private fun List<String>.containsTerm(term: List<String>): Boolean =
        term.isNotEmpty() && (0..size - term.size).any { start ->
            term.indices.all { this[start + it] == term[it] }
        }

    private fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKD)
        .replace(MARKS, "").lowercase(Locale.ROOT)

    companion object {
        const val TOP_N = 3
        private val ACTION_TERMS = listOf("打车", "买菜", "买药", "查查", "靠不靠谱", "找家人")
        private val HAN = Regex("""\p{IsHan}+""")
        private val MARKS = Regex("""\p{M}+""")
        private val TOKENS = Regex("""[\p{L}\p{Nd}]+""")
        private val INITIAL = Regex("^(zh|ch|sh|n|f)")
        private val FINAL = Regex("(in|en)g$")

        internal fun normalizeFuzzySyllables(text: String, toPinyin: (String) -> String): List<String> {
            val normalizedInput = Normalizer.normalize(text, Normalizer.Form.NFKD)
                .replace(MARKS, "").lowercase(Locale.ROOT)
            val pinyin = HAN.replace(normalizedInput) { " " + toPinyin(it.value) + " " }
            val normalizedPinyin = Normalizer.normalize(pinyin, Normalizer.Form.NFKD)
                .replace(MARKS, "").lowercase(Locale.ROOT)
            return TOKENS.findAll(normalizedPinyin).map { token ->
                token.value.replace(INITIAL) {
                    when (it.value) {
                        "n" -> "l"
                        "f" -> "h"
                        else -> it.value.first().toString()
                    }
                }.replace(FINAL, "$1")
            }.toList()
        }
    }
}

internal object AsrCandidateSelector {
    data class Recognition(val text: String, val confidence: Float?)

    private const val MAX_UNSCORED_RESULTS = 3
    private const val MAX_CONFIDENCE_DROP = 0.20f
    private const val RANK_PENALTY = 0.05f
    private const val KEYWORD_BONUS = 0.25f
    private val COMMAND_TERMS = setOf("美团", "淘宝", "京东", "拼多多", "微信", "支付宝", "手电筒", "比价", "对比价格")

    fun selectBest(
        candidates: List<String>,
        confidenceScores: FloatArray? = null,
        knownAppAliases: Set<String> = emptySet(),
    ): String = selectRecognition(candidates, confidenceScores, knownAppAliases).text

    fun selectRecognition(
        candidates: List<String>,
        confidenceScores: FloatArray?,
        knownAppAliases: Set<String>,
    ): Recognition {
        val first = candidates.indexOfFirst(::hasSpeech)
        if (first < 0) return Recognition("", null)

        val contextTerms = knownAppAliases.mapNotNullTo(COMMAND_TERMS.toMutableSet()) { alias ->
            normalize(alias).takeIf(::hasSpeech)
        }
        val topConfidence = confidenceScores.validAt(first)
        var best = first
        var bestScore = Float.NEGATIVE_INFINITY
        for (index in first until minOf(candidates.size, CascadeAsrConfig.MAX_RESULTS)) {
            val text = candidates[index]
            if (!hasSpeech(text)) continue
            val confidence = confidenceScores.validAt(index)
            val confidenceDrop = if (confidence != null && topConfidence != null) {
                (topConfidence - confidence).coerceAtLeast(0f)
            } else {
                null
            }
            val eligibleForBoost = confidenceDrop?.let { it <= MAX_CONFIDENCE_DROP } ?: (index < MAX_UNSCORED_RESULTS)
            val score = -index * RANK_PENALTY + if (eligibleForBoost && matchesContext(text, contextTerms)) {
                KEYWORD_BONUS - (confidenceDrop ?: 0f)
            } else {
                0f
            }
            if (score > bestScore) {
                best = index
                bestScore = score
            }
        }
        return Recognition(candidates[best].trim(), confidenceScores.validAt(best))
    }

    internal const val EXTRA_UNSTABLE_TEXT = "android.speech.extra.UNSTABLE_TEXT"

    internal fun extractPartialText(
        stableCandidates: List<String>,
        unstableCandidates: List<String> = emptyList(),
    ): String? {
        val stable = stableCandidates.firstOrNull(::hasSpeech)?.trim().orEmpty()
        val unstable = unstableCandidates.firstOrNull(::hasSpeech)?.trim().orEmpty()
        return when {
            stable.isEmpty() && unstable.isEmpty() -> null
            stable.isEmpty() -> unstable
            unstable.isEmpty() -> stable
            stable.endsWith(unstable) -> stable
            unstable.startsWith(stable) -> unstable
            stable.last().isLatinOrDigit() && unstable.first().isLatinOrDigit() -> "$stable $unstable"
            else -> "$stable$unstable"
        }
    }

    internal fun resolveFinalWithPartialFallback(
        primary: CascadeRecognition,
        unstableCandidates: List<String>,
        lastPartial: String?,
        elderCare: Boolean,
    ): Pair<CascadeRecognition, Boolean> {
        if (primary.text.isNotBlank() && hasSpeech(primary.text)) {
            return primary to false
        }
        val rescued = unstableCandidates.firstOrNull(::hasSpeech)?.trim()
            ?: lastPartial?.trim()?.takeIf(::hasSpeech)
            ?: return primary to false
        return CascadeRecognition(
            text = rescued,
            confidence = null,
            requiresConfirmation = elderCare,
        ) to true
    }

    internal fun hasSpeech(text: String): Boolean = text.codePoints().anyMatch(Character::isLetterOrDigit)

    private fun FloatArray?.validAt(index: Int): Float? = this?.getOrNull(index)?.takeIf { it in 0f..1f }

    private fun normalize(text: String): String = Normalizer.normalize(text.trim(), Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)

    private fun matchesContext(text: String, terms: Set<String>): Boolean {
        val normalized = normalize(text)
        return terms.any { containsTerm(normalized, it) }
    }

    private fun containsTerm(text: String, term: String): Boolean {
        var start = text.indexOf(term)
        while (start >= 0) {
            val end = start + term.length
            val startsAtWordBoundary = !term.first().isLatinOrDigit() || start == 0 || !text[start - 1].isLatinOrDigit()
            val endsAtWordBoundary = !term.last().isLatinOrDigit() || end == text.length || !text[end].isLatinOrDigit()
            if (startsAtWordBoundary && endsAtWordBoundary) return true
            start = text.indexOf(term, start + 1)
        }
        return false
    }

    private fun Char.isLatinOrDigit(): Boolean = isDigit() || Character.UnicodeScript.of(code) == Character.UnicodeScript.LATIN
}
