package org.mobileagent.v2.app.chat

internal object SoulDocumentPartitioner {
    const val USER_EDITABLE_START = "<!-- USER_EDITABLE_START -->"
    const val USER_EDITABLE_END = "<!-- USER_EDITABLE_END -->"
    const val AUTO_MEMORY_START = "<!-- AUTO_MEMORY_START -->"
    const val AUTO_MEMORY_END = "<!-- AUTO_MEMORY_END -->"
    const val MAX_USER_EDITABLE_CHARS = 1_500

    data class Document(
        val systemBaseline: String,
        val userEditable: String,
        val autoMemory: List<String>,
    )

    data class TextStats(val characters: Int, val estimatedTokens: Int)

    private data class Sections(
        val baselineEnd: Int,
        val userStart: Int,
        val userEnd: Int,
        val memoryStart: Int,
        val memoryEnd: Int,
    )

    private data class MemoryEntry(val text: String, val range: IntRange)

    fun parse(markdown: String): Document {
        val sections = sections(markdown)
        if (sections == null) {
            val memoryStart = legacyMemoryStart(markdown)
            val memory = memoryEntries(markdown.substring(memoryStart)).map(MemoryEntry::text)
            return Document(markdown.substring(0, memoryStart), "", memory)
        }
        return Document(
            systemBaseline = markdown.substring(0, sections.baselineEnd),
            userEditable = cleanUserText(markdown.substring(sections.userStart, sections.userEnd)),
            autoMemory = memoryEntries(markdown.substring(sections.memoryStart, sections.memoryEnd)).map(MemoryEntry::text),
        )
    }

    fun migrate(markdown: String): String {
        if (sections(markdown) != null) return markdown
        val lineBreak = lineBreakOf(markdown)
        val memoryStart = legacyMemoryStart(markdown)
        return buildString {
            append(markdown, 0, memoryStart)
            if (isNotEmpty() && last() != '\n') append(lineBreak)
            append(USER_EDITABLE_START).append(lineBreak)
            append(USER_EDITABLE_END).append(lineBreak)
            append(AUTO_MEMORY_START).append(lineBreak)
            if (memoryStart < markdown.length) {
                append(markdown, memoryStart, markdown.length)
                if (last() != '\n') append(lineBreak)
            }
            append(AUTO_MEMORY_END).append(lineBreak)
        }
    }

    fun updateUserEditable(markdown: String, text: String): String {
        val migrated = migrate(markdown)
        val sections = checkNotNull(sections(migrated))
        val lineBreak = if (migrated[sections.userStart - 2] == '\r') "\r\n" else "\n"
        val cleaned = cleanUserText(text, lineBreak)
        val body = if (cleaned.isEmpty()) "" else cleaned + lineBreak
        return migrated.replaceRange(sections.userStart, sections.userEnd, body)
    }

    /** Removes the entry at a zero-based index. */
    fun deleteAutoMemoryAt(markdown: String, index: Int): String =
        deleteMemory(markdown) { entries -> entries.getOrNull(index) }

    /** Removes the first entry equal to [text] in [Document.autoMemory]. */
    fun deleteAutoMemory(markdown: String, text: String): String =
        deleteMemory(markdown) { entries -> entries.firstOrNull { it.text == text } }

    private fun deleteMemory(markdown: String, select: (List<MemoryEntry>) -> MemoryEntry?): String {
        val migrated = migrate(markdown)
        val sections = checkNotNull(sections(migrated))
        val memory = migrated.substring(sections.memoryStart, sections.memoryEnd)
        val entry = select(memoryEntries(memory)) ?: return markdown
        return migrated.removeRange(sections.memoryStart + entry.range.first, sections.memoryStart + entry.range.last + 1)
    }

    /** Approximates four non-whitespace ASCII characters or one other code point per token. */
    fun stats(text: String): TextStats {
        var weight = 0L
        for (character in text) {
            if (!character.isWhitespace() && !character.isLowSurrogate()) {
                weight += if (character.code < 0x80) 1 else 4
            }
        }
        return TextStats(text.length, ((weight + 3) / 4).toInt())
    }

    private fun sections(markdown: String): Sections? {
        val matches = MARKER_LINE.findAll(markdown).toList()
        if (matches.isEmpty()) return null
        require(matches.map { it.groupValues[1] } == MARKERS) { "SOUL.md 分区标记缺失、重复或顺序错误。" }
        val (userStart, userEnd, memoryStart, memoryEnd) = matches
        require(markdown.substring(userEnd.range.last + 1, memoryStart.range.first).isBlank() &&
            markdown.substring(memoryEnd.range.last + 1).isBlank()
        ) { "SOUL.md 分区标记之间或末尾含有未分区文本。" }
        return Sections(
            userStart.range.first,
            userStart.range.last + 1,
            userEnd.range.first,
            memoryStart.range.last + 1,
            memoryEnd.range.first,
        )
    }

    private fun legacyMemoryStart(markdown: String): Int =
        LEGACY_HEADING_LINE.find(markdown)?.range?.first ?: markdown.length

    private fun lineBreakOf(markdown: String): String {
        val first = markdown.indexOf('\n')
        return if (first > 0 && markdown[first - 1] == '\r') "\r\n" else "\n"
    }

    // Legacy exports store one memory per Markdown list line. Keep the original line spans for deletion.
    private fun memoryEntries(memory: String): List<MemoryEntry> = MEMORY_LINE.findAll(memory).mapNotNull { line ->
        if (line.value.trim() == LEGACY_MEMORY_HEADING) return@mapNotNull null
        val text = LIST_MARKER.replaceFirst(line.value.trimStart(), "").trim()
        text.takeIf(String::isNotEmpty)?.let { MemoryEntry(it, line.range) }
    }.toList()

    private fun cleanUserText(text: String, lineBreak: String = "\n"): String {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val withoutControls = CONTROL_CHARACTER.replace(normalized, "")
        val withoutComments = HTML_COMMENT.replace(withoutControls, " ").replace("-->", " ")
        val withoutTags = PROMPT_TAG.replace(withoutComments, " ")
        val cleaned = SEPARATOR_LINE.replace(withoutTags, "").trim().replace("\n", lineBreak)
        if (cleaned.length <= MAX_USER_EDITABLE_CHARS) return cleaned
        val end = if (cleaned[MAX_USER_EDITABLE_CHARS - 1].isHighSurrogate()) {
            MAX_USER_EDITABLE_CHARS - 1
        } else {
            MAX_USER_EDITABLE_CHARS
        }
        return SEPARATOR_LINE.replace(cleaned.take(end), "").trimEnd()
    }

    private const val LEGACY_MEMORY_HEADING = "## Evolving Profile & Habits"
    private val MARKERS = listOf(USER_EDITABLE_START, USER_EDITABLE_END, AUTO_MEMORY_START, AUTO_MEMORY_END)
    private val MARKER_ALTERNATIVES = MARKERS.joinToString("|", transform = Regex::escape)
    private val MARKER_LINE = Regex("""(?m)^($MARKER_ALTERNATIVES)[ \t]*(?:\r?\n|\z)""")
    private val LEGACY_HEADING_LINE = Regex("""(?m)^$LEGACY_MEMORY_HEADING[ \t]*(?:\r?\n|\z)""")
    private val MEMORY_LINE = Regex("""[^\r\n]+(?:\r\n|\r|\n)?""")
    private val LIST_MARKER = Regex("""^[-*+][ \t]+""")
    private val CONTROL_CHARACTER = Regex("""[\p{Cc}\p{Cf}&&[^\n\t]]""")
    private val HTML_COMMENT = Regex("""<!--[\s\S]*?(?:-->|\z)""")
    private val PROMPT_TAG = Regex(
        """<\|[^<>\n]*\|>|<</?SYS>>|\[/?(?:INST|SYSTEM|DEVELOPER|ASSISTANT|USER(?:_MEMORY)?|""" +
            """SKILL_PREFIX_V[\d.]+|TIER0_SKILL_CATALOG)]|""" +
            """<\h*/?\h*(?:system(?:_prompt|_baseline)?|developer|assistant|user(?:_editable(?:_start|_end)?)?|""" +
            """auto_memory(?:_start|_end)?|(?:untrusted_)?(?:prompt|instructions)|surface_data(?:_[\w-]+)?|""" +
            """tool(?:_call|_result)?)\b[^<>\n]*>""",
        RegexOption.IGNORE_CASE,
    )
    private val SEPARATOR_LINE = Regex(
        """(?m)^[ \t]*(?:\u0060{3,}[^\r\n]*|~{3,}[^\r\n]*|(?:-[ \t]*){3,}|""" +
            """(?:\*[ \t]*){3,}|(?:_[ \t]*){3,})(?:\r?\n|\z)""",
    )
}
