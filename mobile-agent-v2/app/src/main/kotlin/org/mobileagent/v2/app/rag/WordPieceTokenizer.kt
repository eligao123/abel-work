package org.mobileagent.v2.app.rag

import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.Locale

/**
 * Zero-dependency BERT/BGE uncased WordPiece tokenizer.
 *
 * Input is cleaned like BERT's BasicTokenizer (control characters stripped,
 * CJK Han characters and common Chinese punctuation isolated, Latin text
 * lowercased and accent-stripped with NFD + Mn removal, punctuation split),
 * then greedily matched against a vocab.txt loaded from [File], [InputStream]
 * or [Sequence]. Special tokens [PAD], [UNK], [CLS] and [SEP] are mandatory:
 * a corrupt or truncated vocabulary fails closed with [IllegalArgumentException].
 */
class WordPieceTokenizer private constructor(
    private val vocab: Map<String, Int>,
    val maxSeqLen: Int,
    val maxInputCharsPerWord: Int,
) {
    val vocabSize: Int get() = vocab.size
    val padId: Int = vocab.getValue("[PAD]")
    val unkId: Int = vocab.getValue("[UNK]")
    val clsId: Int = vocab.getValue("[CLS]")
    val sepId: Int = vocab.getValue("[SEP]")

    data class Encoded(
        val inputIds: LongArray,
        val attentionMask: LongArray,
        val tokenTypeIds: LongArray,
        val tokens: List<String>,
    ) {
        val length: Int get() = inputIds.size
    }

    /** Tokenizes text into WordPiece tokens without the leading/trailing special tokens. */
    fun tokenize(text: String): List<String> {
        val preTokens = preTokenize(cleanText(text))
        if (preTokens.isEmpty()) return emptyList()
        val out = ArrayList<String>(preTokens.size)
        for (raw in preTokens) {
            val normalized = normalizeToken(raw)
            if (normalized.isEmpty()) continue
            out.addAll(splitWordPiece(normalized))
        }
        return out
    }

    /** Encodes text into model-ready ids/masks, always bounded by [maxSeqLen]. */
    fun encode(text: String): Encoded {
        val pieces = tokenize(text)
        val budget = (maxSeqLen - 2).coerceAtLeast(0)
        val kept = if (pieces.size > budget) pieces.subList(0, budget) else pieces
        val tokens = ArrayList<String>(kept.size + 2)
        tokens.add("[CLS]")
        tokens.addAll(kept)
        tokens.add("[SEP]")
        val ids = LongArray(tokens.size)
        for (index in tokens.indices) {
            ids[index] = (vocab[tokens[index]] ?: unkId).toLong()
        }
        return Encoded(
            inputIds = ids,
            attentionMask = LongArray(ids.size) { 1L },
            tokenTypeIds = LongArray(ids.size) { 0L },
            tokens = tokens,
        )
    }

    private fun cleanText(input: String): String {
        val out = StringBuilder(input.length + 16)
        var index = 0
        while (index < input.length) {
            val cp = input.codePointAt(index)
            index += Character.charCount(cp)
            when {
                cp == 0 || cp == 0xFFFD -> Unit
                cp == '\t'.code || cp == '\n'.code || cp == '\r'.code -> out.append(' ')
                cp == 0x3000 || Character.isWhitespace(cp) -> out.append(' ')
                isControlOrFormat(cp) -> Unit
                isCjkHan(cp) || isChinesePunctuation(cp) -> {
                    out.append(' ')
                    out.appendCodePoint(cp)
                    out.append(' ')
                }
                else -> out.appendCodePoint(cp)
            }
        }
        return out.toString()
    }

    private fun preTokenize(cleaned: String): List<String> {
        val tokens = ArrayList<String>()
        val current = StringBuilder()
        fun flush() {
            if (current.isNotEmpty()) {
                tokens.add(current.toString())
                current.setLength(0)
            }
        }
        var index = 0
        while (index < cleaned.length) {
            val cp = cleaned.codePointAt(index)
            index += Character.charCount(cp)
            if (cp == 0x3000 || Character.isWhitespace(cp)) {
                flush()
                continue
            }
            if (isCjkHan(cp) || isChinesePunctuation(cp)) {
                flush()
                tokens.add(String(Character.toChars(cp)))
                continue
            }
            if (isPunctuation(cp)) {
                flush()
                tokens.add(String(Character.toChars(cp)))
                continue
            }
            current.appendCodePoint(cp)
        }
        flush()
        return tokens
    }

    private fun normalizeToken(raw: String): String {
        if (raw.codePointCount(0, raw.length) == 1) {
            val cp = raw.codePointAt(0)
            if (isCjkHan(cp) || isChinesePunctuation(cp) || isPunctuation(cp)) return raw
        }
        val lowered = raw.lowercase(Locale.ROOT)
        var hasLatin = false
        var index = 0
        while (index < lowered.length) {
            val cp = lowered.codePointAt(index)
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.LATIN) {
                hasLatin = true
                break
            }
            index += Character.charCount(cp)
        }
        if (!hasLatin) return lowered
        val decomposed = Normalizer.normalize(lowered, Normalizer.Form.NFD)
        val out = StringBuilder(decomposed.length)
        index = 0
        while (index < decomposed.length) {
            val cp = decomposed.codePointAt(index)
            index += Character.charCount(cp)
            if (Character.getType(cp).toInt() != Character.NON_SPACING_MARK.toInt()) {
                out.appendCodePoint(cp)
            }
        }
        return out.toString()
    }

    private fun splitWordPiece(token: String): List<String> {
        val cpCount = token.codePointCount(0, token.length)
        if (cpCount > maxInputCharsPerWord) return listOf("[UNK]")
        val boundaries = IntArray(cpCount + 1)
        var cpIndex = 0
        var charIndex = 0
        while (charIndex < token.length) {
            boundaries[cpIndex] = charIndex
            charIndex += Character.charCount(token.codePointAt(charIndex))
            cpIndex += 1
        }
        boundaries[cpCount] = token.length
        val pieces = ArrayList<String>()
        var start = 0
        while (start < cpCount) {
            var end = cpCount
            var matched: String? = null
            while (start < end) {
                val sub = token.substring(boundaries[start], boundaries[end])
                val candidate = if (start > 0) "##$sub" else sub
                if (vocab.containsKey(candidate)) {
                    matched = candidate
                    break
                }
                end -= 1
            }
            if (matched == null) return listOf("[UNK]")
            pieces.add(matched)
            start = end
        }
        return pieces
    }

    companion object {
        const val DEFAULT_MAX_SEQ_LEN = 512
        const val DEFAULT_MAX_INPUT_CHARS_PER_WORD = 100
        const val MAX_SEQ_LEN = NativeOrtEmbedderSession.MAX_SEQ_LEN

        fun fromFile(
            file: File,
            maxSeqLen: Int = DEFAULT_MAX_SEQ_LEN,
            maxInputCharsPerWord: Int = DEFAULT_MAX_INPUT_CHARS_PER_WORD,
        ): WordPieceTokenizer {
            require(file.isFile) { "vocab.txt does not exist: ${file.path}" }
            BufferedReader(InputStreamReader(file.inputStream(), StandardCharsets.UTF_8)).use { reader ->
                return fromLines(reader.lineSequence(), maxSeqLen, maxInputCharsPerWord)
            }
        }

        fun fromInputStream(
            input: InputStream,
            maxSeqLen: Int = DEFAULT_MAX_SEQ_LEN,
            maxInputCharsPerWord: Int = DEFAULT_MAX_INPUT_CHARS_PER_WORD,
        ): WordPieceTokenizer {
            val reader = BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8))
            return fromLines(reader.lineSequence(), maxSeqLen, maxInputCharsPerWord)
        }

        fun fromLines(
            lines: Sequence<String>,
            maxSeqLen: Int = DEFAULT_MAX_SEQ_LEN,
            maxInputCharsPerWord: Int = DEFAULT_MAX_INPUT_CHARS_PER_WORD,
        ): WordPieceTokenizer {
            require(maxSeqLen in 2..MAX_SEQ_LEN) { "maxSeqLen must be in 2..$MAX_SEQ_LEN, got $maxSeqLen" }
            require(maxInputCharsPerWord > 0) { "maxInputCharsPerWord must be positive" }
            val vocab = LinkedHashMap<String, Int>()
            var id = 0
            for (rawLine in lines) {
                val token = rawLine.trimEnd('\r', '\n')
                if (!vocab.containsKey(token)) vocab[token] = id
                id += 1
            }
            val required = listOf("[PAD]", "[UNK]", "[CLS]", "[SEP]")
            val missing = required.filterNot(vocab::containsKey)
            require(missing.isEmpty()) { "vocab.txt 缺少必需特殊 token：${missing.joinToString(", ")}" }
            return WordPieceTokenizer(vocab, maxSeqLen, maxInputCharsPerWord)
        }

        fun fromLines(
            lines: List<String>,
            maxSeqLen: Int = DEFAULT_MAX_SEQ_LEN,
            maxInputCharsPerWord: Int = DEFAULT_MAX_INPUT_CHARS_PER_WORD,
        ): WordPieceTokenizer = fromLines(lines.asSequence(), maxSeqLen, maxInputCharsPerWord)
    }
}

private fun isControlOrFormat(cp: Int): Boolean {
    val type = Character.getType(cp).toInt()
    return type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt()
}

private fun isCjkHan(cp: Int): Boolean =
    cp in 0x4E00..0x9FFF ||
        cp in 0x3400..0x4DBF ||
        cp in 0x20000..0x2A6DF ||
        cp in 0x2A700..0x2B73F ||
        cp in 0x2B740..0x2B81F ||
        cp in 0x2B820..0x2CEAF ||
        cp in 0xF900..0xFAFF ||
        cp in 0x2F800..0x2FA1F

private fun isChinesePunctuation(cp: Int): Boolean =
    cp in 0x3001..0x303F ||
        cp in 0xFF01..0xFF0F ||
        cp in 0xFF1A..0xFF20 ||
        cp in 0xFF3B..0xFF40 ||
        cp in 0xFF5B..0xFF65 ||
        cp == 0x00B7 ||
        cp == 0x2014 ||
        cp == 0x2018 ||
        cp == 0x2019 ||
        cp == 0x201C ||
        cp == 0x201D ||
        cp == 0x2026

private fun isPunctuation(cp: Int): Boolean {
    if (cp in 33..47 || cp in 58..64 || cp in 91..96 || cp in 123..126) return true
    val type = Character.getType(cp).toInt()
    return type == Character.CONNECTOR_PUNCTUATION.toInt() ||
        type == Character.DASH_PUNCTUATION.toInt() ||
        type == Character.START_PUNCTUATION.toInt() ||
        type == Character.END_PUNCTUATION.toInt() ||
        type == Character.INITIAL_QUOTE_PUNCTUATION.toInt() ||
        type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
        type == Character.OTHER_PUNCTUATION.toInt()
}
