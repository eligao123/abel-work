package org.mobileagent.v2.app.rag

/**
 * Shadow tokenizer for SQLite FTS5 unicode61:
 * - ASCII letters/digits are lowercased and emitted as words.
 * - Contiguous CJK runs emit unigrams plus adjacent 2-grams (deduplicated).
 */
object CjkTokenizer {
    const val DEFAULT_MAX_TOKENS = 256

    fun tokenize(text: String, maxTokens: Int = DEFAULT_MAX_TOKENS): String =
        tokenizeTokens(text, maxTokens).joinToString(" ")

    fun tokenizeTokens(text: String, maxTokens: Int = DEFAULT_MAX_TOKENS): List<String> {
        if (text.isEmpty() || maxTokens <= 0) return emptyList()
        val output = LinkedHashSet<String>()
        val latin = StringBuilder()

        fun emit(token: String) {
            if (token.isNotEmpty() && output.size < maxTokens) output.add(token)
        }

        fun flushLatin() {
            if (latin.isNotEmpty()) {
                emit(latin.toString())
                latin.setLength(0)
            }
        }

        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            val charCount = Character.charCount(codePoint)
            if (isCjk(codePoint)) {
                flushLatin()
                val run = ArrayList<Int>()
                var cursor = index
                while (cursor < text.length) {
                    val next = text.codePointAt(cursor)
                    if (!isCjk(next)) break
                    run.add(next)
                    cursor += Character.charCount(next)
                }
                for (cp in run) {
                    if (output.size >= maxTokens) break
                    emit(String(Character.toChars(cp)))
                }
                for (i in 0 until run.size - 1) {
                    if (output.size >= maxTokens) break
                    val bigram = buildString {
                        appendCodePoint(run[i])
                        appendCodePoint(run[i + 1])
                    }
                    emit(bigram)
                }
                index = cursor
                continue
            }
            if (isAsciiAlphanumeric(codePoint)) {
                latin.append(codePoint.toChar().lowercaseChar())
            } else {
                flushLatin()
            }
            index += charCount
        }
        flushLatin()
        return output.toList()
    }

    private fun isAsciiAlphanumeric(codePoint: Int): Boolean =
        codePoint in 'a'.code..'z'.code ||
            codePoint in 'A'.code..'Z'.code ||
            codePoint in '0'.code..'9'.code

    private fun isCjk(codePoint: Int): Boolean =
        codePoint in 0x4E00..0x9FFF ||
            codePoint in 0x3400..0x4DBF ||
            codePoint in 0xF900..0xFAFF ||
            codePoint in 0x20000..0x2A6DF ||
            codePoint in 0x2A700..0x2B73F ||
            codePoint in 0x2B740..0x2B81F ||
            codePoint in 0x2B820..0x2CEAF ||
            codePoint in 0x2CEB0..0x2EBEF ||
            codePoint in 0x30000..0x3134F
}
