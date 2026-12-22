package org.mobileagent.v2.app.chat

internal object ChatCopySanitizer {
    fun plainText(displayText: String): String {
        val body = displayText.lines().dropWhile(::isBlankOrMetadata).dropLastWhile(::isBlankOrMetadata)
        return body.mapIndexed { index, line ->
            val withoutHeader = if (index == 0) INLINE_HEADER.replaceFirst(line, "") else line
            if (index == body.lastIndex) INLINE_FOOTER.replaceFirst(withoutHeader, "") else withoutHeader
        }.joinToString("\n").takeUnless(String::isBlank).orEmpty()
    }

    fun shouldPersistCallSummary(finalizedTranscriptTurns: Int): Boolean = finalizedTranscriptTurns > 0

    private fun isBlankOrMetadata(line: String): Boolean = line.isBlank() || METADATA_LINE.matches(line)

    private const val TIME = """(?:[01]?\d|2[0-3]):[0-5]\d(?::[0-5]\d)?"""
    private const val VOICE = """(?:🎤\h*)?语音(?:时长)?\h*[:：]?\h*\d+:[0-5]\d"""
    private const val COUNT = """\d+(?:\.\d+)?[kKmM]?"""
    private const val USAGE = """(?:Mika\h+Tokens?\h*[:：]?\h*)?[~≈]?\h*↑\h*$COUNT\h*↓\h*$COUNT""" +
        """(?:\h*⚡\h*$COUNT)?(?:\h*·\h*$COUNT\h*tok)?"""
    private const val METADATA = """(?:$TIME|$VOICE|$USAGE)"""
    private const val BRACKETED = """(?:\[\h*$METADATA\h*]|\(\h*$METADATA\h*\)|【\h*$METADATA\h*】|（\h*$METADATA\h*）)"""
    private const val SEGMENT = """(?:$METADATA|$BRACKETED)"""
    private const val SEPARATOR = """\h*·\h*"""

    private val METADATA_LINE = Regex("""\h*$SEGMENT(?:(?:$SEPARATOR|\h+)$SEGMENT)*\h*""")
    private val INLINE_HEADER = Regex("""^\h*(?:(?:$BRACKETED(?:$SEPARATOR|\h*)|$VOICE$SEPARATOR))+""")
    private val INLINE_FOOTER = Regex(
        """(?:$SEPARATOR$SEGMENT|\h+(?:$USAGE|$BRACKETED))(?:(?:$SEPARATOR|\h+)$SEGMENT)*\h*$""",
    )
}
