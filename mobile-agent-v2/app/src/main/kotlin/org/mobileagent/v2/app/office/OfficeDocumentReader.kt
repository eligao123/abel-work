package org.mobileagent.v2.app.office

import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.TerminalHaltReason
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.Inflater
import java.util.zip.ZipInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

enum class OfficeFileFormat(val extension: String, val labelZh: String) {
    DOCX("docx", "Word 文档"),
    XLSX("xlsx", "Excel 表格"),
    PPTX("pptx", "PPT 演示稿"),
    PDF("pdf", "PDF 文档"),
    CSV("csv", "CSV 表格"),
    TSV("tsv", "TSV 表格");

    companion object {
        fun fromFileName(name: String): OfficeFileFormat? {
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return entries.firstOrNull { it.extension == ext }
        }
    }
}

sealed interface OfficeReadResult {
    data class Success(
        val format: OfficeFileFormat,
        val text: String,
        val summaryLine: String,
        val truncated: Boolean = false,
        val tainted: Boolean = false,
        val needsVisualFallback: Boolean = false,
    ) : OfficeReadResult

    data class Error(
        val code: String,
        val message: String,
    ) : OfficeReadResult
}

/**
 * Zero-dependency, pure-Kotlin Office document reader supporting `.docx`, `.xlsx`, `.pptx`,
 * `.csv`/`.tsv`, and text-layer `.pdf` files with strict Zip-Bomb limits, XXE disabled XML parsing,
 * and [Gate1TaintScanner] indirect prompt-injection inspection.
 */
object OfficeDocumentReader {
    const val MAX_COMPRESSED_BYTES = 10 * 1024 * 1024 // 10 MiB input cap
    const val MAX_UNZIPPED_TOTAL_BYTES = 8 * 1024 * 1024 // 8 MiB zip-bomb cap
    const val MAX_ZIP_ENTRIES = 200
    const val MAX_EXTRACTED_CHARS = 24_000
    private const val MAX_SHEETS = 5
    private const val MAX_ROWS_PER_SHEET = 200
    private const val MAX_SLIDES = 80

    fun isOfficeDocument(fileName: String): Boolean = OfficeFileFormat.fromFileName(fileName) != null

    fun read(
        fileName: String,
        input: InputStream,
        maxChars: Int = MAX_EXTRACTED_CHARS,
    ): OfficeReadResult {
        val format = OfficeFileFormat.fromFileName(fileName)
            ?: return OfficeReadResult.Error("UNSUPPORTED_FORMAT", "不支持该办公文档格式：$fileName")
        val bytes = try {
            readBounded(input, MAX_COMPRESSED_BYTES)
        } catch (e: TooLargeException) {
            return OfficeReadResult.Error("FILE_TOO_LARGE", "文件超过 10 MB 大小上限，请拆分后导入。")
        } catch (_: Exception) {
            return OfficeReadResult.Error("READ_FAILED", "无法读取文档内容，请确认文件完整。")
        }
        return readBytes(fileName, bytes, maxChars)
    }

    fun readBytes(
        fileName: String,
        bytes: ByteArray,
        maxChars: Int = MAX_EXTRACTED_CHARS,
    ): OfficeReadResult {
        val format = OfficeFileFormat.fromFileName(fileName)
            ?: return OfficeReadResult.Error("UNSUPPORTED_FORMAT", "不支持该办公文档格式：$fileName")
        if (bytes.isEmpty()) {
            return OfficeReadResult.Error("EMPTY_FILE", "文档内容为空。")
        }
        if (bytes.size > MAX_COMPRESSED_BYTES) {
            return OfficeReadResult.Error("FILE_TOO_LARGE", "文件超过 10 MB 大小上限。")
        }
        return try {
            val extracted = when (format) {
                OfficeFileFormat.DOCX -> extractDocx(bytes)
                OfficeFileFormat.XLSX -> extractXlsx(bytes)
                OfficeFileFormat.PPTX -> extractPptx(bytes)
                OfficeFileFormat.PDF -> extractPdf(bytes)
                OfficeFileFormat.CSV -> extractDelimited(bytes, ',')
                OfficeFileFormat.TSV -> extractDelimited(bytes, '\t')
            }
            val limit = maxChars.coerceIn(500, MAX_EXTRACTED_CHARS)
            val cleaned = ChatHistoryStore.clean(extracted.rawText)
            val truncated = cleaned.length > limit
            val bounded = if (truncated) cleaned.take(limit) + "\n[文档内容已截断]" else cleaned
            val taintDecision = Gate1TaintScanner().scanRawText(extracted.rawText)
            val tainted = taintDecision.terminalReason == TerminalHaltReason.BLOCKED_PROMPT_INJECTION
            OfficeReadResult.Success(
                format = format,
                text = bounded,
                summaryLine = extracted.summary,
                truncated = truncated,
                tainted = tainted,
                needsVisualFallback = extracted.needsVisualFallback,
            )
        } catch (e: ZipBombException) {
            OfficeReadResult.Error("ZIP_BOMB_REJECTED", e.message ?: "压缩文档超出安全解压上限，已拒绝解析。")
        } catch (e: Exception) {
            OfficeReadResult.Error("PARSE_ERROR", "文档解析失败：${e.message?.take(80) ?: format.labelZh}")
        }
    }

    private data class ExtractedPayload(
        val rawText: String,
        val summary: String,
        val needsVisualFallback: Boolean = false,
    )

    private fun extractDocx(bytes: ByteArray): ExtractedPayload {
        val entries = unzipFiltered(bytes) { it == "word/document.xml" || it.startsWith("word/header") || it.startsWith("word/footer") }
        val docBytes = entries["word/document.xml"]
            ?: throw IllegalArgumentException("未找到 word/document.xml")
        val doc = parseXmlSecure(docBytes)
        val out = StringBuilder()
        var paragraphs = 0
        var tables = 0
        val body = doc.getElementsByTagNameNS("*", "body").item(0) ?: doc.documentElement
        for (i in 0 until body.childNodes.length) {
            val child = body.childNodes.item(i)
            if (child.nodeType != Node.ELEMENT_NODE) continue
            when (localName(child)) {
                "p" -> {
                    val line = collectWordText(child).trim()
                    if (line.isNotEmpty()) {
                        paragraphs++
                        val headingLevel = detectWordHeadingLevel(child as Element)
                        if (headingLevel > 0) {
                            out.append("#".repeat(headingLevel.coerceAtMost(3))).append(' ').append(line).append("\n\n")
                        } else {
                            out.append(line).append('\n')
                        }
                    }
                }
                "tbl" -> {
                    val mdTable = renderWordTable(child as Element)
                    if (mdTable.isNotEmpty()) {
                        tables++
                        out.append('\n').append(mdTable).append("\n\n")
                    }
                }
            }
        }
        return ExtractedPayload(
            rawText = out.toString().trim(),
            summary = "Word 文档 · $paragraphs 段" + if (tables > 0) " · $tables 张表格" else "",
        )
    }

    private fun detectWordHeadingLevel(paragraph: Element): Int {
        val styles = paragraph.getElementsByTagNameNS("*", "pStyle")
        if (styles.length == 0) return 0
        val elem = styles.item(0) as? Element ?: return 0
        val valAttr = elem.getAttribute("w:val").ifBlank { elem.getAttribute("val") }
        val match = Regex("""(?i)(?:heading|标题)\s*([1-6])""").find(valAttr)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    }

    private fun collectWordText(node: Node): String {
        val sb = StringBuilder()
        fun walk(n: Node) {
            if (n.nodeType == Node.ELEMENT_NODE) {
                when (localName(n)) {
                    "t" -> sb.append(n.textContent.orEmpty())
                    "tab" -> sb.append('\t')
                    "br", "cr" -> sb.append('\n')
                }
            }
            for (i in 0 until n.childNodes.length) walk(n.childNodes.item(i))
        }
        walk(node)
        return sb.toString()
    }

    private fun renderWordTable(table: Element): String {
        val rows = mutableListOf<List<String>>()
        for (i in 0 until table.childNodes.length) {
            val tr = table.childNodes.item(i)
            if (tr.nodeType != Node.ELEMENT_NODE || localName(tr) != "tr") continue
            val cells = mutableListOf<String>()
            for (j in 0 until tr.childNodes.length) {
                val tc = tr.childNodes.item(j)
                if (tc.nodeType != Node.ELEMENT_NODE || localName(tc) != "tc") continue
                cells += collectWordText(tc).replace(Regex("""\s+"""), " ").replace("|", "\\|").trim()
            }
            if (cells.isNotEmpty()) rows += cells
        }
        return formatMarkdownTable(rows)
    }

    private fun extractXlsx(bytes: ByteArray): ExtractedPayload {
        val entries = unzipFiltered(bytes) {
            it == "xl/sharedStrings.xml" ||
                it == "xl/workbook.xml" ||
                (it.startsWith("xl/worksheets/sheet") && it.endsWith(".xml"))
        }
        val sharedStrings = entries["xl/sharedStrings.xml"]?.let(::parseSharedStrings).orEmpty()
        val sheetNames = entries["xl/workbook.xml"]?.let(::parseWorkbookSheetNames).orEmpty()
        val sheetFiles = entries.keys
            .filter { it.startsWith("xl/worksheets/sheet") && it.endsWith(".xml") }
            .sortedBy { Regex("""sheet(\d+)\.xml""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 999 }
            .take(MAX_SHEETS)
        if (sheetFiles.isEmpty()) throw IllegalArgumentException("未找到 Excel 工作表")

        val out = StringBuilder()
        var totalRows = 0
        sheetFiles.forEachIndexed { idx, path ->
            val sheetTitle = sheetNames.getOrNull(idx) ?: "Sheet${idx + 1}"
            val rows = parseWorksheetRows(entries.getValue(path), sharedStrings)
            totalRows += rows.size
            if (rows.isNotEmpty()) {
                out.append("## ").append(sheetTitle).append('\n')
                out.append(formatMarkdownTable(rows)).append("\n\n")
            }
        }
        return ExtractedPayload(
            rawText = out.toString().trim(),
            summary = "Excel 表格 · ${sheetFiles.size} 个工作表 · 共 $totalRows 行",
        )
    }

    private fun parseSharedStrings(xmlBytes: ByteArray): List<String> {
        val doc = parseXmlSecure(xmlBytes)
        val sis = doc.getElementsByTagNameNS("*", "si")
        val list = ArrayList<String>(sis.length)
        for (i in 0 until sis.length) {
            val sb = StringBuilder()
            val tNodes = (sis.item(i) as Element).getElementsByTagNameNS("*", "t")
            for (j in 0 until tNodes.length) sb.append(tNodes.item(j).textContent.orEmpty())
            list += sb.toString()
        }
        return list
    }

    private fun parseWorkbookSheetNames(xmlBytes: ByteArray): List<String> {
        val doc = parseXmlSecure(xmlBytes)
        val sheets = doc.getElementsByTagNameNS("*", "sheet")
        return (0 until sheets.length).mapNotNull { i ->
            (sheets.item(i) as? Element)?.getAttribute("name")?.takeIf { it.isNotBlank() }
        }
    }

    private fun parseWorksheetRows(xmlBytes: ByteArray, sharedStrings: List<String>): List<List<String>> {
        val doc = parseXmlSecure(xmlBytes)
        val rowNodes = doc.getElementsByTagNameNS("*", "row")
        val rows = mutableListOf<List<String>>()
        for (i in 0 until minOf(rowNodes.length, MAX_ROWS_PER_SHEET)) {
            val rowEl = rowNodes.item(i) as? Element ?: continue
            val cellNodes = rowEl.getElementsByTagNameNS("*", "c")
            val rowMap = linkedMapOf<Int, String>()
            var maxCol = -1
            for (j in 0 until cellNodes.length) {
                val cell = cellNodes.item(j) as? Element ?: continue
                val ref = cell.getAttribute("r")
                val colIdx = columnRefToIndex(ref).takeIf { it >= 0 } ?: (maxCol + 1)
                val type = cell.getAttribute("t")
                val value = when (type) {
                    "s" -> {
                        val idx = firstChildText(cell, "v")?.trim()?.toIntOrNull()
                        if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else ""
                    }
                    "inlineStr" -> {
                        val tNodes = cell.getElementsByTagNameNS("*", "t")
                        buildString { for (k in 0 until tNodes.length) append(tNodes.item(k).textContent.orEmpty()) }
                    }
                    else -> firstChildText(cell, "v").orEmpty()
                }.replace(Regex("""\s+"""), " ").replace("|", "\\|").trim()
                if (colIdx < 40) {
                    rowMap[colIdx] = value
                    if (colIdx > maxCol) maxCol = colIdx
                }
            }
            if (maxCol >= 0) {
                val cells = (0..maxCol).map { rowMap[it].orEmpty() }
                if (cells.any { it.isNotEmpty() }) rows += cells
            }
        }
        return rows
    }

    private fun extractPptx(bytes: ByteArray): ExtractedPayload {
        val entries = unzipFiltered(bytes) { it.startsWith("ppt/slides/slide") && it.endsWith(".xml") }
        val slideFiles = entries.keys
            .sortedBy { Regex("""slide(\d+)\.xml""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 999 }
            .take(MAX_SLIDES)
        if (slideFiles.isEmpty()) throw IllegalArgumentException("未找到 PPT 幻灯片页面")

        val out = StringBuilder()
        slideFiles.forEachIndexed { idx, path ->
            val doc = parseXmlSecure(entries.getValue(path))
            val textNodes = doc.getElementsByTagNameNS("*", "t")
            val lines = mutableListOf<String>()
            for (i in 0 until textNodes.length) {
                val t = textNodes.item(i).textContent?.trim().orEmpty()
                if (t.isNotEmpty()) lines += t
            }
            if (lines.isNotEmpty()) {
                out.append("### 第 ").append(idx + 1).append(" 页\n")
                out.append(lines.joinToString("\n")).append("\n\n")
            }
        }
        return ExtractedPayload(
            rawText = out.toString().trim(),
            summary = "PPT 演示稿 · 共 ${slideFiles.size} 页",
        )
    }

    private fun extractDelimited(bytes: ByteArray, delimiter: Char): ExtractedPayload {
        val text = bytes.toString(StandardCharsets.UTF_8).removePrefix("\uFEFF")
        val rows = text.lineSequence()
            .filter { it.isNotBlank() }
            .take(MAX_ROWS_PER_SHEET)
            .map { parseCsvLine(it, delimiter) }
            .toList()
        return ExtractedPayload(
            rawText = formatMarkdownTable(rows),
            summary = "数据表格 · ${rows.size} 行",
        )
    }

    /**
     * Pure-Kotlin PDF text-layer extractor (handles plain and FlateDecode content streams with
     * `(...) Tj` / `[...] TJ` operators). Flags scanned/image-only PDFs with `needsVisualFallback = true`.
     */
    private fun extractPdf(bytes: ByteArray): ExtractedPayload {
        val latin = String(bytes, StandardCharsets.ISO_8859_1)
        if (!latin.startsWith("%PDF-")) {
            throw IllegalArgumentException("不是有效的 PDF 文件头")
        }
        val chunks = mutableListOf<String>()
        val streamRegex = Regex("""stream\r?\n(.*?)\r?\nendstream""", setOf(RegexOption.DOT_MATCHES_ALL))
        for (match in streamRegex.findAll(latin)) {
            val rawStreamBytes = match.groupValues[1].toByteArray(StandardCharsets.ISO_8859_1)
            val decoded = inflateFlateOrRaw(rawStreamBytes)
            val streamText = String(decoded, StandardCharsets.ISO_8859_1)
            if (streamText.contains("BT") && (streamText.contains("Tj") || streamText.contains("TJ"))) {
                extractPdfTextOperators(streamText, chunks)
            }
            if (chunks.sumOf { it.length } > MAX_EXTRACTED_CHARS * 2) break
        }
        val combined = chunks.joinToString(" ")
            .replace(Regex("""[ \t]+"""), " ")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
        val readableChars = combined.count { it.isLetterOrDigit() || it in '\u4E00'..'\u9FFF' }
        val scanned = readableChars < 24
        return ExtractedPayload(
            rawText = if (scanned) "（检测到扫描版或纯图片 PDF，文字层内容极少，已建议启用视觉页面识别）" else combined,
            summary = if (scanned) "PDF 文档（扫描件，建议视觉识别）" else "PDF 文档 · 已提取文字层",
            needsVisualFallback = scanned,
        )
    }

    private fun inflateFlateOrRaw(data: ByteArray): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n <= 0) break
                total += n
                if (total > 2 * 1024 * 1024) break
                out.write(buf, 0, n)
            }
            val result = out.toByteArray()
            if (result.isNotEmpty()) result else data
        } catch (_: Exception) {
            data
        } finally {
            inflater.end()
        }
    }

    private fun extractPdfTextOperators(content: String, out: MutableList<String>) {
        // Match literal PDF string tokens `(...)` inside Tj / TJ expressions
        val tjRegex = Regex("""\(([^()\\]*(?:\\.[^()\\]*)*)\)\s*Tj|\[(.*?)\]\s*TJ""", RegexOption.DOT_MATCHES_ALL)
        val innerStr = Regex("""\(([^()\\]*(?:\\.[^()\\]*)*)\)""")
        for (m in tjRegex.findAll(content)) {
            val single = m.groupValues[1]
            if (single.isNotEmpty()) {
                val decoded = unescapePdfString(single)
                if (decoded.isNotBlank()) out += decoded
            } else {
                val arr = m.groupValues[2]
                val joined = buildString {
                    for (part in innerStr.findAll(arr)) {
                        append(unescapePdfString(part.groupValues[1]))
                    }
                }
                if (joined.isNotBlank()) out += joined
            }
        }
    }

    private fun unescapePdfString(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    '(', ')', '\\' -> sb.append(next)
                    else -> sb.append(next)
                }
                i += 2
            } else {
                if (c.code >= 0x20 || c == '\n' || c == '\t') sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private fun unzipFiltered(
        zipBytes: ByteArray,
        predicate: (String) -> Boolean,
    ): Map<String, ByteArray> {
        val result = linkedMapOf<String, ByteArray>()
        var totalBytes = 0L
        var entryCount = 0
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw ZipBombException("压缩包条目数超过安全上限 ($MAX_ZIP_ENTRIES)")
                }
                val name = entry.name.replace('\\', '/')
                if (name.contains("..") || name.startsWith("/")) {
                    throw ZipBombException("压缩包包含非法路径：$name")
                }
                if (!entry.isDirectory && predicate(name)) {
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(4096)
                    while (true) {
                        val n = zis.read(buf)
                        if (n < 0) break
                        totalBytes += n
                        if (totalBytes > MAX_UNZIPPED_TOTAL_BYTES) {
                            throw ZipBombException("文档解压后超过 8 MB 安全上限（疑似 Zip Bomb）")
                        }
                        out.write(buf, 0, n)
                    }
                    result[name] = out.toByteArray()
                }
                zis.closeEntry()
            }
        }
        return result
    }

    private fun parseXmlSecure(xmlBytes: ByteArray): org.w3c.dom.Document {
        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            isExpandEntityReferences = false
        }
        return dbf.newDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
    }

    private fun formatMarkdownTable(rows: List<List<String>>): String {
        if (rows.isEmpty()) return ""
        val colCount = rows.maxOf { it.size }.coerceAtLeast(1)
        val normalized = rows.map { row ->
            List(colCount) { idx -> row.getOrElse(idx) { "" }.replace("|", "\\|").trim() }
        }
        return buildString {
            append("| ").append(normalized.first().joinToString(" | ")).append(" |\n")
            append("| ").append(List(colCount) { "---" }.joinToString(" | ")).append(" |\n")
            normalized.drop(1).forEach { r ->
                append("| ").append(r.joinToString(" | ")).append(" |\n")
            }
        }.trimEnd()
    }

    private fun parseCsvLine(line: String, delimiter: Char): List<String> {
        val cells = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' -> {
                    if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                        cur.append('"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                ch == delimiter && !inQuotes -> {
                    cells += cur.toString().trim()
                    cur.setLength(0)
                }
                else -> cur.append(ch)
            }
            i++
        }
        cells += cur.toString().trim()
        return cells
    }

    private fun firstChildText(element: Element, local: String): String? {
        val list = element.getElementsByTagNameNS("*", local)
        return if (list.length > 0) list.item(0).textContent else null
    }

    private fun localName(node: Node): String = node.localName ?: node.nodeName.substringAfter(':')

    private fun columnRefToIndex(ref: String): Int {
        var acc = 0
        var hasLetters = false
        for (ch in ref) {
            if (ch in 'A'..'Z') {
                hasLetters = true
                acc = acc * 26 + (ch - 'A' + 1)
            } else if (ch in 'a'..'z') {
                hasLetters = true
                acc = acc * 26 + (ch - 'a' + 1)
            } else break
        }
        return if (hasLetters) acc - 1 else -1
    }

    private fun readBounded(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        input.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                total += n
                if (total > limit) throw TooLargeException()
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    private class TooLargeException : RuntimeException()
    private class ZipBombException(message: String) : RuntimeException(message)
}
