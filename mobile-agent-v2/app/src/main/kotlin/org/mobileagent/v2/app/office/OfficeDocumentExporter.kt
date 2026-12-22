package org.mobileagent.v2.app.office

import org.mobileagent.v2.app.ui.widget.MarkdownBlock
import org.mobileagent.v2.app.ui.widget.MarsMarkdownParser
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class CalendarActionItem(
    val title: String,
    val startEpochMs: Long,
    val endEpochMs: Long,
    val notes: String = "",
    val owner: String? = null,
)

/**
 * Pure-Kotlin, zero-dependency Office deliverable generator producing real Microsoft/WPS-compatible
 * `.docx` (Word), `.xlsx` (Excel), and `.ics` (iCalendar) bytes directly on device.
 */
object OfficeDocumentExporter {

    /** Exports Markdown/plain text into a clean, styled OOXML Word document (`.docx`). */
    fun exportDocx(title: String, markdownContent: String): ByteArray {
        val blocks = MarsMarkdownParser.parse(markdownContent)
        val bodyXml = buildString {
            val cleanTitle = title.trim()
            if (cleanTitle.isNotEmpty()) {
                append(wordParagraphXml(cleanTitle, bold = true, fontSizeHalfPt = 34, spaceAfter = 200))
            }
            for (block in blocks) {
                when (block) {
                    is MarkdownBlock.Heading -> {
                        val size = when (block.level) {
                            1 -> 30
                            2 -> 26
                            else -> 24
                        }
                        append(wordParagraphXml(stripInlineMarkers(block.text), bold = true, fontSizeHalfPt = size, spaceAfter = 140))
                    }
                    is MarkdownBlock.Paragraph -> {
                        val maybeTable = parseMarkdownTable(block.text)
                        if (maybeTable != null) {
                            append(wordTableXml(maybeTable))
                        } else {
                            block.text.lines().forEach { line ->
                                append(wordParagraphXml(stripInlineMarkers(line), bold = false, fontSizeHalfPt = 22, spaceAfter = 100))
                            }
                        }
                    }
                    is MarkdownBlock.BulletList -> {
                        block.items.forEach { item ->
                            append(wordParagraphXml("• ${stripInlineMarkers(item)}", bold = false, fontSizeHalfPt = 22, spaceAfter = 80))
                        }
                    }
                    is MarkdownBlock.Table -> {
                        append(wordTableXml(listOf(block.headers) + block.rows))
                    }
                    is MarkdownBlock.CodeBlock -> {
                        if (block.language.isNotBlank()) {
                            append(wordParagraphXml("[${block.language}]", bold = true, fontSizeHalfPt = 18, spaceAfter = 40))
                        }
                        block.code.lines().forEach { line ->
                            append(wordParagraphXml(line, bold = false, fontSizeHalfPt = 18, spaceAfter = 20, monospace = true))
                        }
                    }
                }
            }
        }

        val documentXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:body>
    $bodyXml
    <w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>
  </w:body>
</w:document>"""

        val contentTypes = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>"""

        val rels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"""

        return packZip(
            linkedMapOf(
                "[Content_Types].xml" to contentTypes,
                "_rels/.rels" to rels,
                "word/document.xml" to documentXml,
            ),
        )
    }

    /**
     * Extracts Markdown tables (or bullet/line data as fallback) into a valid OOXML Excel workbook (`.xlsx`).
     */
    fun exportXlsx(sheetName: String, rows: List<List<String>>): ByteArray {
        val safeSheet = sheetName.replace(Regex("""[:\\/?*\[\]]"""), " ").trim().take(28).ifBlank { "Abel数据表" }
        val effectiveRows = if (rows.isEmpty()) listOf(listOf("内容"), listOf("（无数据）")) else rows

        val sharedStrings = mutableListOf<String>()
        val stringIndex = linkedMapOf<String, Int>()
        fun intern(value: String): Int = stringIndex.getOrPut(value) {
            sharedStrings.add(value)
            sharedStrings.lastIndex
        }

        val sheetRowsXml = buildString {
            effectiveRows.forEachIndexed { rIdx, row ->
                val rowNum = rIdx + 1
                append("<row r=\"").append(rowNum).append("\">")
                row.forEachIndexed { cIdx, cellText ->
                    val ref = indexToColumnRef(cIdx) + rowNum
                    val trimmed = cellText.trim()
                    val numVal = if (rIdx > 0) trimmed.toDoubleOrNull() else null
                    val styleAttr = if (rIdx == 0) " s=\"1\"" else ""
                    if (numVal != null && numVal.isFinite() && !trimmed.startsWith("0") || trimmed == "0") {
                        append("<c r=\"").append(ref).append("\"").append(styleAttr).append("><v>")
                            .append(xmlEscape(trimmed)).append("</v></c>")
                    } else {
                        val sIdx = intern(trimmed)
                        append("<c r=\"").append(ref).append("\" t=\"s\"").append(styleAttr).append("><v>")
                            .append(sIdx).append("</v></c>")
                    }
                }
                append("</row>")
            }
        }

        val sharedStringsXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="${sharedStrings.size}" uniqueCount="${sharedStrings.size}">""")
            sharedStrings.forEach { s ->
                append("<si><t xml:space=\"preserve\">").append(xmlEscape(s)).append("</t></si>")
            }
            append("</sst>")
        }

        val sheetXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
  <sheetData>$sheetRowsXml</sheetData>
</worksheet>"""

        val workbookXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <sheets><sheet name="${xmlEscape(safeSheet)}" sheetId="1" r:id="rId1"/></sheets>
</workbook>"""

        val stylesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
  <fonts count="2">
    <font><sz val="11"/><name val="Calibri"/></font>
    <font><b/><sz val="11"/><name val="Calibri"/></font>
  </fonts>
  <fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills>
  <borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>
  <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
  <cellXfs count="2">
    <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
    <xf numFmtId="0" fontId="1" fillId="0" borderId="0" xfId="0" applyFont="1"/>
  </cellXfs>
</styleSheet>"""

        val contentTypes = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
  <Override PartName="/xl/sharedStrings.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sharedStrings+xml"/>
  <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
</Types>"""

        val rootRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>"""

        val wbRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings" Target="sharedStrings.xml"/>
  <Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
</Relationships>"""

        return packZip(
            linkedMapOf(
                "[Content_Types].xml" to contentTypes,
                "_rels/.rels" to rootRels,
                "xl/workbook.xml" to workbookXml,
                "xl/_rels/workbook.xml.rels" to wbRels,
                "xl/worksheets/sheet1.xml" to sheetXml,
                "xl/sharedStrings.xml" to sharedStringsXml,
                "xl/styles.xml" to stylesXml,
            ),
        )
    }

    /** Convenience: converts any Markdown text (tables or bullet lines) directly to `.xlsx` bytes. */
    fun exportMarkdownToXlsx(sheetName: String, markdownContent: String): ByteArray {
        val rows = extractBestTableRows(markdownContent)
        return exportXlsx(sheetName, rows)
    }

    /** Generates an RFC 5545 iCalendar (`.ics`) file containing one or more calendar events. */
    fun exportIcs(items: List<CalendarActionItem>): ByteArray {
        val utcFmt = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val nowStamp = utcFmt.format(Date())
        val body = buildString {
            append("BEGIN:VCALENDAR\r\n")
            append("VERSION:2.0\r\n")
            append("PRODID:-//Mars Mobile Agent//Office Copilot//CN\r\n")
            items.forEach { item ->
                append("BEGIN:VEVENT\r\n")
                append("UID:").append(UUID.randomUUID()).append("@mars.local\r\n")
                append("DTSTAMP:").append(nowStamp).append("\r\n")
                append("DTSTART:").append(utcFmt.format(Date(item.startEpochMs))).append("\r\n")
                append("DTEND:").append(utcFmt.format(Date(item.endEpochMs))).append("\r\n")
                append("SUMMARY:").append(escapeIcs(item.title)).append("\r\n")
                val desc = listOfNotNull(
                    item.owner?.takeIf { it.isNotBlank() }?.let { "负责人：$it" },
                    item.notes.takeIf { it.isNotBlank() },
                ).joinToString("\\n")
                if (desc.isNotBlank()) {
                    append("DESCRIPTION:").append(escapeIcs(desc)).append("\r\n")
                }
                append("END:VEVENT\r\n")
            }
            append("END:VCALENDAR\r\n")
        }
        return body.toByteArray(StandardCharsets.UTF_8)
    }

    /** Extracts rows from the first Markdown table in [markdown], or falls back to key/value or line rows. */
    fun extractBestTableRows(markdown: String): List<List<String>> {
        val lines = markdown.replace("\r\n", "\n").lines()
        val tableRows = mutableListOf<List<String>>()
        var inTable = false
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("|") && trimmed.endsWith("|") && trimmed.count { it == '|' } >= 2) {
                val rawCells = trimmed.removePrefix("|").removeSuffix("|").split("|").map { it.trim() }
                val isDivider = rawCells.all { Regex("""^:?-{2,}:?$""").matches(it) }
                if (!isDivider) {
                    tableRows += rawCells.map(::stripInlineMarkers)
                }
                inTable = true
            } else if (inTable) {
                break
            }
        }
        if (tableRows.size >= 2) return tableRows

        // Fallback: structured bullet/text lines into 2-column summary table
        val fallback = mutableListOf(listOf("序号", "内容要点"))
        lines.map { stripInlineMarkers(it.trim().removePrefix("- ").removePrefix("* ").removePrefix("• ")) }
            .filter { it.isNotBlank() && !it.startsWith("```") }
            .take(100)
            .forEachIndexed { idx, line ->
                fallback += listOf((idx + 1).toString(), line)
            }
        return fallback
    }

    private fun parseMarkdownTable(blockText: String): List<List<String>>? {
        val lines = blockText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size < 2 || !lines.all { it.startsWith("|") && it.endsWith("|") }) return null
        val rows = lines.map { line ->
            line.removePrefix("|").removeSuffix("|").split("|").map { it.trim() }
        }.filterNot { cells -> cells.all { Regex("""^:?-{2,}:?$""").matches(it) } }
        return rows.takeIf { it.size >= 2 }
    }

    private fun wordParagraphXml(
        text: String,
        bold: Boolean,
        fontSizeHalfPt: Int,
        spaceAfter: Int,
        monospace: Boolean = false,
    ): String {
        val rPr = buildString {
            append("<w:rPr>")
            if (bold) append("<w:b/>")
            if (monospace) append("""<w:rFonts w:ascii="Courier New" w:hAnsi="Courier New"/>""")
            append("""<w:sz w:val="$fontSizeHalfPt"/><w:szCs w:val="$fontSizeHalfPt"/>""")
            append("</w:rPr>")
        }
        return """<w:p><w:pPr><w:spacing w:after="$spaceAfter"/></w:pPr><w:r>$rPr<w:t xml:space="preserve">${xmlEscape(text)}</w:t></w:r></w:p>"""
    }

    private fun wordTableXml(rows: List<List<String>>): String = buildString {
        append("""<w:tbl><w:tblPr><w:tblBorders>""")
        append("""<w:top w:val="single" w:sz="4" w:color="CCCCCC"/>""")
        append("""<w:bottom w:val="single" w:sz="4" w:color="CCCCCC"/>""")
        append("""<w:left w:val="single" w:sz="4" w:color="CCCCCC"/>""")
        append("""<w:right w:val="single" w:sz="4" w:color="CCCCCC"/>""")
        append("""<w:insideH w:val="single" w:sz="4" w:color="DDDDDD"/>""")
        append("""<w:insideV w:val="single" w:sz="4" w:color="DDDDDD"/>""")
        append("""</w:tblBorders></w:tblPr>""")
        rows.forEachIndexed { rIdx, row ->
            append("<w:tr>")
            row.forEach { cell ->
                append("<w:tc>")
                append(wordParagraphXml(stripInlineMarkers(cell), bold = rIdx == 0, fontSizeHalfPt = 20, spaceAfter = 40))
                append("</w:tc>")
            }
            append("</w:tr>")
        }
        append("</w:tbl>")
    }

    private fun packZip(entries: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            entries.forEach { (name, content) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun indexToColumnRef(index: Int): String {
        var n = index + 1
        val sb = StringBuilder()
        while (n > 0) {
            val rem = (n - 1) % 26
            sb.append(('A'.code + rem).toChar())
            n = (n - 1) / 26
        }
        return sb.reverse().toString()
    }

    private fun stripInlineMarkers(text: String): String =
        text.replace("**", "").replace("`", "").trim()

    private fun xmlEscape(raw: String): String = buildString(raw.length + 16) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> if (ch.code >= 0x20 || ch == '\n' || ch == '\r' || ch == '\t') append(ch)
            }
        }
    }

    private fun escapeIcs(raw: String): String =
        raw.replace("\\", "\\\\")
            .replace(";", "\\;")
            .replace(",", "\\,")
            .replace("\r\n", "\\n")
            .replace("\n", "\\n")
}
