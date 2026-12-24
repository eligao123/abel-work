package org.mobileagent.v2.app.ui.widget

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.chat.ChatCodeFence
import org.mobileagent.v2.app.chat.ChatGraphicSource
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsType

/** Pure-Kotlin Markdown block AST (zero Android imports, JVM-testable). */
sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
    data class BulletList(val items: List<String>) : MarkdownBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MarkdownBlock
    data class CodeBlock(val language: String, val code: String, val closed: Boolean = true) : MarkdownBlock
}

/** Lightweight, zero-dependency Markdown block parser for Mars Harness document-stream replies. */
object MarsMarkdownParser {
    private val HEADING_REGEX = Regex("""^(#{1,3})\s+(.+)$""")
    private val BULLET_REGEX = Regex(
        """^(?:[-*•]\s+|\d{1,2}\.\s+|\d{1,2}[、)）]\s*|\d{1,2}\.(?=[\u4e00-\u9fff（(])""" +
            """|[一二三四五六七八九十]{1,3}、\s*|[（(](?:\d{1,2}|[一二三四五六七八九十]{1,3})[)）]\s*)(.+)$""",
    )
    private val INLINE_BOUNDARY_CHARS = "。；：！？;!?，,：）)】」』”\"'、"
    private val CHINESE_NUMERALS = "一二三四五六七八九十"

    fun parse(raw: String, isStreaming: Boolean = false): List<MarkdownBlock> {
        val text = normalizeInlineLists(raw)
        if (text.isEmpty()) return emptyList()
        val lines = text.split('\n')
        val blocks = mutableListOf<MarkdownBlock>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                i++
                continue
            }
            val fence = ChatCodeFence.open(line)
            if (fence != null) {
                val codeLines = mutableListOf<String>()
                i++
                while (i < lines.size && !fence.closes(lines[i])) {
                    codeLines += lines[i]
                    i++
                }
                // A fence at the end of a streaming chunk may still acquire a non-whitespace suffix.
                val closed = i < lines.size && (!isStreaming || i < lines.lastIndex)
                if (i < lines.size) i++
                blocks += MarkdownBlock.CodeBlock(fence.language, codeLines.joinToString("\n"), closed)
                continue
            }
            val heading = HEADING_REGEX.matchEntire(trimmed)
            if (heading != null) {
                blocks += MarkdownBlock.Heading(
                    level = heading.groupValues[1].length,
                    text = heading.groupValues[2].trim(),
                )
                i++
                continue
            }
            val table = parseTableAt(lines, i)
            if (table != null) {
                blocks += table.first
                i = table.second
                continue
            }
            if (BULLET_REGEX.matches(trimmed)) {
                val items = mutableListOf<String>()
                while (i < lines.size) {
                    val m = BULLET_REGEX.matchEntire(lines[i].trim()) ?: break
                    items += m.groupValues[1].trim()
                    i++
                }
                blocks += MarkdownBlock.BulletList(items)
                continue
            }
            val para = mutableListOf<String>()
            while (i < lines.size) {
                val cur = lines[i].trim()
                if (cur.isEmpty() || ChatCodeFence.open(lines[i]) != null || HEADING_REGEX.matches(cur) ||
                    BULLET_REGEX.matches(cur) || parseTableAt(lines, i) != null
                ) {
                    break
                }
                para += lines[i].trimEnd()
                i++
            }
            if (para.isNotEmpty()) {
                blocks += MarkdownBlock.Paragraph(para.joinToString("\n"))
            }
        }
        return blocks
    }

    fun hasRichMarkdown(raw: String): Boolean {
        if (raw.isBlank()) return false
        val normalized = normalizeInlineLists(raw)
        return hasCodeFence(normalized) ||
            containsTable(normalized) ||
            normalized.contains("**") ||
            normalized.contains('`') ||
            normalized.lineSequence().any {
                val t = it.trim()
                HEADING_REGEX.matches(t) || BULLET_REGEX.matches(t)
            }
    }

    /**
     * Splits list markers that some models (notably semantic-router replies) inline into one
     * paragraph, e.g. "安排：1. 上午；2. 下午 - 晚上". Existing line breaks, fenced code blocks,
     * inline code spans, tables, headings, decimals, and time ranges are left untouched.
     */
    internal fun normalizeInlineLists(raw: String): String {
        if (raw.isEmpty()) return raw
        val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val output = mutableListOf<String>()
        var fence: ChatCodeFence? = null
        for (line in lines) {
            if (fence != null) {
                output += line
                if (fence.closes(line)) fence = null
                continue
            }
            val opened = ChatCodeFence.open(line)
            if (opened != null) {
                fence = opened
                output += line
                continue
            }
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("|") || HEADING_REGEX.matches(trimmed)) {
                output += line
                continue
            }
            output += splitInlineListLine(line)
        }
        return output.joinToString("\n")
    }

    private fun splitInlineListLine(line: String): List<String> {
        val firstNonSpace = line.indexOfFirst { !it.isWhitespace() }
        if (firstNonSpace < 0) return listOf(line)
        val leadingMarkerEnd = listMarkerEnd(line, firstNonSpace) ?: -1
        val leading = if (leadingMarkerEnd >= 0) line.substring(firstNonSpace, leadingMarkerEnd).trim() else ""
        val onlyBulletPrefix = leading in setOf("-", "*", "•")
        val parts = mutableListOf<String>()
        var segmentStart = 0
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (ch == '`') {
                var ticks = 1
                while (i + ticks < line.length && line[i + ticks] == '`') ticks++
                val close = findClosingTicks(line, i + ticks, ticks)
                i = if (close >= 0) close + ticks else i + ticks
                continue
            }
            if (i > firstNonSpace && i > leadingMarkerEnd && isInlineBoundary(line[i - 1])) {
                val markerEnd = listMarkerEnd(line, i)
                if (markerEnd != null) {
                    val before = line.substring(segmentStart, i).trim()
                    val beforeIsMarkerOnly = before.isEmpty() || (listMarkerEnd(before, 0)?.let { it == before.length } == true) ||
                        before in setOf("-", "*", "•")
                    if (!beforeIsMarkerOnly && !(onlyBulletPrefix && segmentStart == 0 && i <= leadingMarkerEnd)) {
                        parts += line.substring(segmentStart, i).trimEnd()
                        segmentStart = i
                    }
                }
            }
            i++
        }
        if (parts.isEmpty()) return listOf(line)
        parts += line.substring(segmentStart).trimStart()
        return parts
    }

    private fun findClosingTicks(line: String, from: Int, ticks: Int): Int {
        var i = from
        while (i < line.length) {
            if (line[i] == '`') {
                var run = 1
                while (i + run < line.length && line[i + run] == '`') run++
                if (run == ticks) return i
                i += run
            } else {
                i++
            }
        }
        return -1
    }

    private fun isInlineBoundary(ch: Char): Boolean =
        ch.isWhitespace() || ch in INLINE_BOUNDARY_CHARS

    /** Returns the exclusive end index of a list marker starting at [start], or null. */
    private fun listMarkerEnd(line: String, start: Int): Int? {
        val ch = line[start]
        if (ch == '-' || ch == '*' || ch == '•') {
            val next = line.getOrNull(start + 1) ?: return null
            if (!next.isWhitespace()) return null
            val contentStart = (start + 2).coerceAtMost(line.length)
            if (line.substring(contentStart).isBlank()) return null
            if (start > 0) {
                val prevNonSpace = line.substring(0, start).trimEnd().lastOrNull()
                val firstAfter = line.substring(contentStart).trimStart().firstOrNull()
                // Avoid splitting arithmetic or time ranges such as "10:45 - 12:00".
                if (prevNonSpace?.isDigit() == true && firstAfter?.isDigit() == true) return null
            }
            return start + 2
        }
        if (ch.isDigit()) {
            var end = start
            while (end < line.length && line[end].isDigit() && end - start < 2) end++
            if (end - start !in 1..2) return null
            val sep = line.getOrNull(end) ?: return null
            val next = line.getOrNull(end + 1) ?: return null
            return when (sep) {
                '.' -> when {
                    next.isWhitespace() && line.substring(end + 2).isNotBlank() -> end + 1
                    !next.isDigit() && next.code >= 0x3400 && sep == '.' -> end + 1
                    else -> null
                }
                ')', '）' -> when {
                    next.isWhitespace() && line.substring(end + 2).isNotBlank() -> end + 1
                    !next.isWhitespace() -> end + 1
                    else -> null
                }
                '、' -> if (next.isWhitespace() && line.substring(end + 2).isNotBlank()) end + 1 else end + 1
                else -> null
            }
        }
        if (ch == '（' || ch == '(') {
            val closeChars = if (ch == '（') "）" else ")"
            var end = start + 1
            while (end < line.length && end - start <= 3) {
                val c = line[end]
                if (c in closeChars) {
                    val after = line.getOrNull(end + 1) ?: return null
                    if (after.isWhitespace()) {
                        return if (line.substring((end + 2).coerceAtMost(line.length)).isNotBlank()) end + 1 else null
                    }
                    return end + 1
                }
                if (!c.isDigit() && c !in CHINESE_NUMERALS) return null
                end++
            }
            return null
        }
        if (ch in CHINESE_NUMERALS) {
            var end = start
            while (end < line.length && line[end] in CHINESE_NUMERALS && end - start < 3) end++
            if (line.getOrNull(end) != '、') return null
            val next = line.getOrNull(end + 1) ?: return null
            if (!next.isWhitespace()) return end + 1
            return if (line.substring((end + 2).coerceAtMost(line.length)).isNotBlank()) end + 1 else null
        }
        return null
    }

    fun hasCodeFence(raw: String): Boolean = raw.lineSequence().any { ChatCodeFence.open(it) != null }

    /** Detects a complete GFM table header + separator pair without requiring rows yet. */
    fun containsTable(raw: String): Boolean {
        if (raw.isBlank()) return false
        val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        for (i in 0 until lines.lastIndex) {
            if (parseTableHeader(lines, i) != null) return true
        }
        return false
    }

    private fun parseTableAt(lines: List<String>, start: Int): Pair<MarkdownBlock.Table, Int>? {
        val headers = parseTableHeader(lines, start) ?: return null
        val rows = mutableListOf<List<String>>()
        var i = start + 2
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.isEmpty() || ChatCodeFence.open(line) != null || HEADING_REGEX.matches(trimmed) ||
                BULLET_REGEX.matches(trimmed) || !trimmed.contains('|')
            ) {
                break
            }
            val cells = splitTableRow(trimmed) ?: break
            if (isSeparatorRow(cells)) break
            rows += normalizeCells(cells, headers.size)
            i++
        }
        return MarkdownBlock.Table(headers, rows) to i
    }

    private fun parseTableHeader(lines: List<String>, start: Int): List<String>? {
        if (start + 1 >= lines.size) return null
        val headerLine = lines[start].trim()
        if (!headerLine.contains('|') || BULLET_REGEX.matches(headerLine) || HEADING_REGEX.matches(headerLine)) return null
        val headers = splitTableRow(headerLine) ?: return null
        if (headers.isEmpty() || isSeparatorRow(headers)) return null
        val separatorLine = lines[start + 1].trim()
        if (!separatorLine.contains('|')) return null
        val separator = splitTableRow(separatorLine) ?: return null
        if (separator.size != headers.size || !isSeparatorRow(separator)) return null
        return headers
    }

    private fun splitTableRow(trimmedLine: String): List<String>? {
        if (!trimmedLine.contains('|')) return null
        var body = trimmedLine
        if (body.startsWith("|")) body = body.substring(1)
        if (body.endsWith("|") && !body.endsWith("\\|")) body = body.dropLast(1)
        val cells = mutableListOf<String>()
        val current = StringBuilder()
        var i = 0
        while (i < body.length) {
            val ch = body[i]
            if (ch == '\\' && i + 1 < body.length && body[i + 1] == '|') {
                current.append('|')
                i += 2
                continue
            }
            if (ch == '|') {
                cells += current.toString().trim()
                current.clear()
                i++
                continue
            }
            current.append(ch)
            i++
        }
        cells += current.toString().trim()
        return cells
    }

    private fun isSeparatorRow(cells: List<String>): Boolean = cells.isNotEmpty() && cells.all { cell ->
        val core = cell.trim().let { if (it.startsWith(':')) it.drop(1) else it }
            .let { if (it.endsWith(':')) it.dropLast(1) else it }
        core.isNotEmpty() && core.all { it == '-' }
    }

    private fun normalizeCells(cells: List<String>, count: Int): List<String> =
        List(count) { idx -> cells.getOrElse(idx) { "" }.trim() }
}

/** Native Android View renderer for [MarkdownBlock] inside Mars Harness assistant turns. */
object MarsMarkdownRenderer {
    private data class BoundBlock(val block: MarkdownBlock, val palette: MarsPalette, val elderCare: Boolean)

    fun renderInto(
        container: LinearLayout,
        markdown: String,
        palette: MarsPalette,
        isStreaming: Boolean = false,
        elderCare: Boolean = false,
        allowGraphics: Boolean = true,
    ) {
        val context = container.context
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()

        val blocks = MarsMarkdownParser.parse(markdown, isStreaming)
        // Keep the unchanged prefix attached. Completed graphic cards retain their render and source toggle.
        var start = 0
        while (start < minOf(blocks.size, container.childCount) &&
            container.getChildAt(start).tag == BoundBlock(blocks[start], palette, elderCare)
        ) start++
        if (start < container.childCount) container.removeViews(start, container.childCount - start)
        for (idx in start until blocks.size) {
            val block = blocks[idx]
            val topGap = if (idx == 0) 0 else dp(8)
            when (block) {
                is MarkdownBlock.Heading -> {
                    val tv = TextView(context).apply {
                        text = formatInline(block.text, palette)
                        textSize = when (block.level) {
                            1 -> 17f
                            2 -> 16f
                            else -> 15f
                        }
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(palette.textPrimary)
                        setLineSpacing(0f, 1.25f)
                        setTextIsSelectable(true)
                    }
                    container.addView(
                        tv,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = if (idx == 0) 0 else dp(12) },
                    )
                }
                is MarkdownBlock.Paragraph -> {
                    val tv = TextView(context).apply {
                        text = formatInline(block.text, palette)
                        textSize = MarsType.BODY_SP
                        setTextColor(palette.textPrimary)
                        setLineSpacing(0f, 1.35f)
                        setTextIsSelectable(true)
                    }
                    container.addView(
                        tv,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = topGap },
                    )
                }
                is MarkdownBlock.BulletList -> {
                    val listBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                    block.items.forEachIndexed { itemIdx, item ->
                        val row = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.TOP
                        }
                        val bullet = TextView(context).apply {
                            text = "•"
                            textSize = MarsType.BODY_SP
                            setTextColor(palette.textHint)
                            setPadding(dp(4), 0, dp(8), 0)
                        }
                        val body = TextView(context).apply {
                            text = formatInline(item, palette)
                            textSize = MarsType.BODY_SP
                            setTextColor(palette.textPrimary)
                            setLineSpacing(0f, 1.32f)
                            setTextIsSelectable(true)
                        }
                        row.addView(bullet)
                        row.addView(
                            body,
                            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                        )
                        listBox.addView(
                            row,
                            LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply { if (itemIdx > 0) topMargin = dp(4) },
                        )
                    }
                    container.addView(
                        listBox,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = topGap },
                    )
                }
                is MarkdownBlock.Table -> {
                    val presentation = MarkdownTableLayoutPolicy.resolve(block.headers, block.rows) { displayLength(it) }
                    val colCount = presentation.columnWidthsDp.size
                    val widths = IntArray(colCount) { dp(presentation.columnWidthsDp[it]) }
                    val table = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        background = MarsDrawables.roundedRect(
                            context,
                            MarsColorMath.withAlpha(palette.bgSurface, 255),
                            palette.borderSubtle,
                            radiusDp = MarkdownTableLayoutPolicy.FRAME_RADIUS_DP,
                        )
                        clipToOutline = true
                    }
                    fun addRow(cells: List<String>, header: Boolean) {
                        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                        for (col in 0 until colCount) {
                            val cellFill = MarsColorMath.withAlpha(
                                if (header) palette.bgSurfaceAlt else palette.bgSurface,
                                255,
                            )
                            val cell = TextView(context).apply {
                                text = formatInline(cells.getOrElse(col) { "" }, palette)
                                textSize = MarsType.TABLE_SP
                                typeface = if (header) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                                setTextColor(palette.textPrimary)
                                setLineSpacing(0f, 1.25f)
                                setPadding(dp(8), dp(7), dp(8), dp(7))
                                setTextIsSelectable(true)
                                background = MarsDrawables.roundedRect(context, cellFill, palette.borderSubtle, radiusDp = 0)
                            }
                            row.addView(
                                cell,
                                LinearLayout.LayoutParams(widths[col], LinearLayout.LayoutParams.WRAP_CONTENT),
                            )
                        }
                        table.addView(
                            row,
                            LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ),
                        )
                    }
                    addRow(block.headers, header = true)
                    block.rows.forEach { addRow(it, header = false) }
                    val scroll = HorizontalScrollView(context).apply {
                        isHorizontalScrollBarEnabled = false
                        isFillViewport = false
                    }
                    scroll.addView(table)
                    container.addView(
                        scroll,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = topGap },
                    )
                }
                is MarkdownBlock.CodeBlock -> {
                    val kind = if (allowGraphics) ChatGraphicSource.kind(block.language, block.code, block.closed) else null
                    container.addView(
                        MarsGraphicCodeBlockView(context, block, kind, palette, elderCare),
                        LinearLayout.LayoutParams(-1, -2).apply { topMargin = topGap },
                    )
                }
            }
            container.getChildAt(idx).tag = BoundBlock(block, palette, elderCare)
        }
    }

    private fun displayLength(text: String): Int {
        var total = 0
        for (ch in text) total += if (ch.code > 0x2E80) 2 else 1
        return total
    }

    private fun formatInline(text: String, palette: MarsPalette): CharSequence {
        val sb = SpannableStringBuilder()
        var i = 0
        while (i < text.length) {
            if (text.startsWith("**", i)) {
                val end = text.indexOf("**", i + 2)
                if (end > i + 2) {
                    val start = sb.length
                    sb.append(text.substring(i + 2, end))
                    sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 2
                    continue
                }
            }
            if (text[i] == '`') {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    val start = sb.length
                    sb.append(' ').append(text.substring(i + 1, end)).append(' ')
                    sb.setSpan(TypefaceSpan("monospace"), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(BackgroundColorSpan(palette.bgSurfaceAlt), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 1
                    continue
                }
            }
            sb.append(text[i])
            i++
        }
        return sb
    }
}

internal class MarkdownTablePresentation(
    val columnWidthsDp: IntArray,
    val compactFrame: Boolean,
    val stretchAllColumns: Boolean,
    val totalWidthDp: Int,
    val requiresHorizontalScroll: Boolean,
)

/**
 * Pure table layout decisions, kept free of Android views so JVM tests can verify both narrow
 * 2-3 column tables (frame hugs content) and wide multi-column tables (horizontal scroll remains).
 */
internal object MarkdownTableLayoutPolicy {
    const val FRAME_RADIUS_DP: Int = 8
    const val MIN_COLUMN_WIDTH_DP: Int = 72
    const val MAX_COLUMN_WIDTH_DP: Int = 180
    const val DEFAULT_VIEWPORT_WIDTH_DP: Int = 360

    fun resolve(
        headers: List<String>,
        rows: List<List<String>>,
        viewportWidthDp: Int = DEFAULT_VIEWPORT_WIDTH_DP,
        displayLength: (String) -> Int = ::defaultDisplayLength,
    ): MarkdownTablePresentation {
        val rowWidth = rows.maxOfOrNull { it.size } ?: 0
        val colCount = maxOf(headers.size, rowWidth, 1)
        val widths = IntArray(colCount) { idx ->
            val maxLen = maxOf(
                displayLength(headers.getOrElse(idx) { "" }),
                rows.maxOfOrNull { displayLength(it.getOrElse(idx) { "" }) } ?: 0,
            )
            (maxLen.coerceIn(4, 16) * 9 + 30).coerceIn(MIN_COLUMN_WIDTH_DP, MAX_COLUMN_WIDTH_DP)
        }
        val total = widths.sum()
        return MarkdownTablePresentation(
            columnWidthsDp = widths,
            compactFrame = true,
            stretchAllColumns = false,
            totalWidthDp = total,
            requiresHorizontalScroll = total > viewportWidthDp.coerceAtLeast(1),
        )
    }

    private fun defaultDisplayLength(text: String): Int {
        var total = 0
        for (ch in text) total += if (ch.code > 0x2E80) 2 else 1
        return total
    }
}
