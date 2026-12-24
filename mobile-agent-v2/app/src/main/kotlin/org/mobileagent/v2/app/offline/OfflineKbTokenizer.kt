package org.mobileagent.v2.app.offline

data class ScoredDocMatch(
    val score: Double,
    val firstMatchOffset: Int,
) {
    val matchOffset: Int get() = firstMatchOffset
}

/**
 * Pure-JVM mirror of the Rust offline KB tokenizer and ranking rules.
 *
 * ``tokenizeForKb`` must stay byte-for-byte behavior-compatible with
 * ``mobile-agent-v2/native-rust/crates/mars-android/src/offline_kb.rs``:
 * overlapping CJK bigrams, ASCII word runs with trailing dots trimmed, a
 * two-character minimum, and ASCII-only lowercasing.
 */
object OfflineKbTokenizer {
    const val MAX_QUERY_CHARACTERS = 512
    private const val SNIPPET_CONTEXT_CODE_POINTS = 45

    private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    private val CODE_POINT_COMPARATOR = Comparator<String> { left, right ->
        var leftIndex = 0
        var rightIndex = 0
        while (leftIndex < left.length && rightIndex < right.length) {
            val leftCodePoint = left.codePointAt(leftIndex)
            val rightCodePoint = right.codePointAt(rightIndex)
            if (leftCodePoint != rightCodePoint) return@Comparator leftCodePoint.compareTo(rightCodePoint)
            leftIndex += Character.charCount(leftCodePoint)
            rightIndex += Character.charCount(rightCodePoint)
        }
        (left.length - leftIndex).compareTo(right.length - rightIndex)
    }

    fun tokenizeForKb(text: String): String {
        val output = StringBuilder()
        forEachToken(text) { _, token ->
            if (output.isNotEmpty()) output.append(' ')
            output.append(token)
        }
        return asciiLower(output.toString())
    }

    fun buildFts5MatchExpr(query: String): String? {
        val codePoints = query.codePointCount(0, query.length)
        require(codePoints <= MAX_QUERY_CHARACTERS) { "query exceeds 512 characters" }
        val terms = tokenizeForKb(query)
            .split(' ')
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedWith(CODE_POINT_COMPARATOR)
        if (terms.isEmpty()) return null
        return terms.joinToString(" OR ") { term -> "\"" + term.replace("\"", "\"\"") + "\"" }
    }

    /**
     * Extracts at most [maxChars] code points around [matchOffset] (a UTF-16
     * String index), mirroring the Rust ``make_snippet`` window and ellipses.
     */
    fun extractSnippet(body: String, matchOffset: Int, maxChars: Int = 140): String {
        val length = body.length
        var offset = matchOffset.coerceIn(0, length)
        if (offset in 1 until length &&
            body[offset - 1] in '\uD800'..'\uDBFF' &&
            body[offset] in '\uDC00'..'\uDFFF'
        ) {
            offset -= 1
        }
        var start = offset
        var back = 0
        while (back < SNIPPET_CONTEXT_CODE_POINTS && start > 0) {
            val codePoint = body.codePointBefore(start)
            start -= Character.charCount(codePoint)
            back += 1
        }
        var end = start
        var taken = 0
        val limit = maxChars.coerceAtLeast(0)
        while (taken < limit && end < length) {
            val codePoint = body.codePointAt(end)
            end += Character.charCount(codePoint)
            taken += 1
        }
        val snippet = body.substring(start, end).trim()
        return buildString {
            if (start > 0) append('…')
            append(snippet)
            if (end < length) append('…')
        }
    }

    /**
     * Scores one document using the Rust ranking formula: +2.0 per distinct
     * title term plus covered query terms / total query terms. Returns null
     * when none of the query terms occur in the title or body.
     */
    fun scoreDocument(queryTerms: Set<String>, title: String, body: String): ScoredDocMatch? {
        val terms = linkedSetOf<String>()
        for (term in queryTerms) {
            val normalized = tokenizeForKb(term)
            if (normalized.isNotEmpty()) terms.addAll(normalized.split(' '))
        }
        if (terms.isEmpty()) return null

        val titleMatches = mutableSetOf<String>()
        forEachToken(title) { _, token ->
            val key = asciiLower(token)
            if (key in terms) titleMatches.add(key)
        }
        val covered = titleMatches.toMutableSet()
        var firstMatch: Int? = null
        forEachToken(body) { offset, token ->
            val key = asciiLower(token)
            if (key in terms) {
                covered.add(key)
                if (firstMatch == null) firstMatch = offset
            }
        }
        if (covered.isEmpty()) return null
        val titleScore = 2.0 * titleMatches.size.toDouble()
        val coverageScore = covered.size.toDouble() / terms.size.toDouble()
        return ScoredDocMatch(
            score = titleScore + coverageScore,
            firstMatchOffset = firstMatch ?: 0,
        )
    }

    fun isValidSqliteHeader(header: ByteArray): Boolean {
        if (header.size < SQLITE_HEADER.size) return false
        for (index in SQLITE_HEADER.indices) {
            if (header[index] != SQLITE_HEADER[index]) return false
        }
        return true
    }

    private fun asciiLower(text: String): String {
        val chars = CharArray(text.length)
        for (index in text.indices) {
            val ch = text[index]
            chars[index] = if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch
        }
        return String(chars)
    }

    private fun forEachToken(text: String, emit: (offset: Int, token: String) -> Unit) {
        var index = 0
        val length = text.length
        while (index < length) {
            val codePoint = text.codePointAt(index)
            if (isCjk(codePoint)) {
                val start = index
                var first = index
                index += Character.charCount(codePoint)
                while (index < length) {
                    val nextCodePoint = text.codePointAt(index)
                    if (!isCjk(nextCodePoint)) break
                    val second = index
                    val end = index + Character.charCount(nextCodePoint)
                    emit(first, text.substring(first, end))
                    first = second
                    index = end
                }
                if (first == start) {
                    emit(start, text.substring(start, start + Character.charCount(codePoint)))
                }
            } else if (isWordChar(codePoint)) {
                val start = index
                index += Character.charCount(codePoint)
                while (index < length) {
                    val nextCodePoint = text.codePointAt(index)
                    if (!isWordChar(nextCodePoint)) break
                    index += Character.charCount(nextCodePoint)
                }
                var end = index
                while (end > start && text[end - 1] == '.') end -= 1
                val word = text.substring(start, end)
                if (word.length >= 2 && word.any { isAsciiAlphanumeric(it.code) }) {
                    emit(start, word)
                }
            } else {
                index += Character.charCount(codePoint)
            }
        }
    }

    private fun isCjk(codePoint: Int): Boolean = when (codePoint) {
        in 0x3400..0x4DBF,
        in 0x4E00..0x9FFF,
        in 0xF900..0xFAFF,
        in 0x20000..0x2A6DF,
        in 0x2A700..0x2EE5F,
        in 0x2F800..0x2FA1F,
        in 0x30000..0x323AF -> true
        else -> false
    }

    private fun isAsciiAlphanumeric(codePoint: Int): Boolean =
        codePoint in '0'.code..'9'.code || codePoint in 'A'.code..'Z'.code || codePoint in 'a'.code..'z'.code

    private fun isWordChar(codePoint: Int): Boolean = isAsciiAlphanumeric(codePoint) || when (codePoint) {
        '_'.code, '-'.code, '+'.code, '.'.code, '/'.code, '#'.code, '%'.code -> true
        else -> false
    }
}