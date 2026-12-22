package org.mobileagent.v2.app.office

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.provider.CalendarContract
import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.chat.ChatAttachmentCodec
import java.io.ByteArrayOutputStream
import java.util.Calendar
import java.util.TimeZone

/**
 * Pure-Kotlin action-item & Chinese relative-time extractor + zero-permission Android system
 * Calendar/Email intent builders + Android SDK PdfDocument/PdfRenderer bridge.
 */
object CalendarActionBridge {
    private val ACTION_CUE = Regex(
        """(?i)(?:待办|提醒我|记得|安排|开会|会议|截止|DDL|TODO|Action|提交|汇报|发邮件|对接|跟进|评审|验收|周会|复盘)""",
    )
    private val TIME_CN_REGEX = Regex(
        """(今天|明天|后天|大后天|下周[一二三四五六日天]|本周[一二三四五六日天]|周[一二三四五六日天])?\s*(上午|早上|中午|下午|晚上)?\s*(\d{1,2})\s*(?:[:：点时])\s*(\d{1,2})?""",
    )

    fun extractActionItems(
        text: String,
        nowEpochMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): List<CalendarActionItem> {
        val items = mutableListOf<CalendarActionItem>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
                .removePrefix("- ").removePrefix("* ").removePrefix("• ")
                .replace(Regex("""^\d+[.)、]\s*"""), "")
                .replace("**", "")
                .trim()
            if (line.length < 4 || line.length > 140) continue
            if (!ACTION_CUE.containsMatchIn(line) && !TIME_CN_REGEX.containsMatchIn(line)) continue
            val startMs = parseChineseTimeOrDefault(line, nowEpochMs, timeZone)
            val endMs = startMs + 45L * 60L * 1_000L
            val owner = Regex("""(?:负责人|@)[\s:：]?([\p{IsHan}A-Za-z0-9_]{2,12})""").find(line)?.groupValues?.getOrNull(1)
            items += CalendarActionItem(
                title = line.take(64),
                startEpochMs = startMs,
                endEpochMs = endMs,
                notes = line,
                owner = owner,
            )
            if (items.size >= 8) break
        }
        return items
    }

    fun parseChineseTimeOrDefault(
        text: String,
        nowEpochMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Long {
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowEpochMs
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val m = TIME_CN_REGEX.find(text)
        if (m == null) {
            // Default: next whole hour at least 30 minutes ahead
            cal.add(Calendar.HOUR_OF_DAY, 1)
            cal.set(Calendar.MINUTE, 0)
            return cal.timeInMillis
        }
        val dayToken = m.groupValues[1]
        val period = m.groupValues[2]
        var hour = (m.groupValues[3].toIntOrNull() ?: 9).coerceIn(0, 23)
        val minute = (m.groupValues[4].toIntOrNull() ?: 0).coerceIn(0, 59)

        if ((period == "下午" || period == "晚上") && hour in 1..11) {
            hour += 12
        } else if (period == "中午" && hour in 1..6) {
            hour += 12
        }

        when {
            dayToken == "明天" -> cal.add(Calendar.DAY_OF_YEAR, 1)
            dayToken == "后天" -> cal.add(Calendar.DAY_OF_YEAR, 2)
            dayToken == "大后天" -> cal.add(Calendar.DAY_OF_YEAR, 3)
            dayToken.contains("周") -> {
                val targetDow = when (dayToken.last()) {
                    '一' -> Calendar.MONDAY
                    '二' -> Calendar.TUESDAY
                    '三' -> Calendar.WEDNESDAY
                    '四' -> Calendar.THURSDAY
                    '五' -> Calendar.FRIDAY
                    '六' -> Calendar.SATURDAY
                    else -> Calendar.SUNDAY
                }
                val currentDow = cal.get(Calendar.DAY_OF_WEEK)
                var delta = (targetDow - currentDow + 7) % 7
                if (dayToken.startsWith("下周")) delta += 7
                else if (delta == 0) delta = 7
                cal.add(Calendar.DAY_OF_YEAR, delta)
            }
        }
        cal.set(Calendar.HOUR_OF_DAY, hour)
        cal.set(Calendar.MINUTE, minute)
        if (dayToken.isEmpty() && cal.timeInMillis <= nowEpochMs) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }

    /** Zero-permission Android system calendar insert Intent. */
    fun buildInsertCalendarIntent(item: CalendarActionItem): Intent =
        Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, item.title)
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, item.startEpochMs)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, item.endEpochMs)
            putExtra(CalendarContract.Events.DESCRIPTION, item.notes)
        }

    /** Zero-permission system email draft Intent (`mailto:`). */
    fun buildEmailDraftIntent(subject: String, body: String, recipient: String = ""): Intent =
        Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("mailto:${Uri.encode(recipient)}")
            putExtra(Intent.EXTRA_SUBJECT, subject.take(120))
            putExtra(Intent.EXTRA_TEXT, body)
        }
}

/**
 * Android SDK native PDF generator (`PdfDocument`) and scanned-PDF visual fallback renderer (`PdfRenderer`).
 * Zero external dependencies, zero extra permissions.
 */
object AndroidOfficePdfBridge {
    /** Renders Markdown/plain text into a clean multi-page A4 PDF using Android's built-in `PdfDocument`. */
    fun exportPdfBytes(title: String, bodyText: String): ByteArray {
        val pdf = PdfDocument()
        val pageWidth = 595 // A4 @ 72dpi
        val pageHeight = 842
        val marginX = 48f
        val marginTop = 54f
        val marginBottom = 50f
        val maxLineWidth = pageWidth - marginX * 2

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(30, 30, 30)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(44, 44, 44)
            textSize = 11f
            typeface = Typeface.DEFAULT
        }
        val lineHeight = 17f

        val wrappedLines = mutableListOf<Pair<String, Boolean>>()
        if (title.isNotBlank()) {
            wrapText(title.trim(), titlePaint, maxLineWidth).forEach { wrappedLines += it to true }
            wrappedLines += "" to false
        }
        bodyText.replace("\r\n", "\n").lines().forEach { raw ->
            val clean = raw.replace("**", "").replace("`", "")
            val isHeading = clean.trimStart().startsWith("#")
            val display = if (isHeading) clean.trimStart('#', ' ') else clean
            val paint = if (isHeading) titlePaint else bodyPaint
            if (display.isBlank()) {
                wrappedLines += "" to false
            } else {
                wrapText(display, paint, maxLineWidth).forEach { wrappedLines += it to isHeading }
            }
        }

        var pageNum = 1
        var page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create())
        var y = marginTop
        for ((line, bold) in wrappedLines) {
            val step = if (bold) 22f else lineHeight
            if (y + step > pageHeight - marginBottom) {
                pdf.finishPage(page)
                pageNum++
                page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create())
                y = marginTop
            }
            if (line.isNotEmpty()) {
                page.canvas.drawText(line, marginX, y, if (bold) titlePaint else bodyPaint)
            }
            y += step
        }
        pdf.finishPage(page)

        val out = ByteArrayOutputStream()
        pdf.writeTo(out)
        pdf.close()
        return out.toByteArray()
    }

    /**
     * Renders the first page of a scanned PDF URI to a compressed JPEG [ChatAttachment.Image]
     * so existing multimodal vision models can read scanned contracts/receipts with zero OCR bloat.
     */
    fun renderScannedPdfFirstPage(context: Context, uri: Uri, displayName: String): ChatAttachment.Image? {
        val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull() ?: return null
        return pfd.use { fd ->
            runCatching {
                PdfRenderer(fd).use { renderer ->
                    if (renderer.pageCount <= 0) return null
                    renderer.openPage(0).use { page ->
                        val scaled = ChatAttachmentCodec.scaledImageSize(page.width * 2, page.height * 2, 1_280)
                        val bmp = Bitmap.createBitmap(scaled.width, scaled.height, Bitmap.Config.ARGB_8888)
                        try {
                            Canvas(bmp).drawColor(Color.rgb(247, 247, 245))
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val jpegOut = ByteArrayOutputStream()
                            bmp.compress(Bitmap.CompressFormat.JPEG, 82, jpegOut)
                            val thumbScaled = ChatAttachmentCodec.scaledImageSize(scaled.width, scaled.height, 240)
                            val thumb = Bitmap.createScaledBitmap(bmp, thumbScaled.width, thumbScaled.height, true)
                            val thumbOut = ByteArrayOutputStream()
                            try {
                                thumb.compress(Bitmap.CompressFormat.JPEG, 70, thumbOut)
                            } finally {
                                if (thumb !== bmp) thumb.recycle()
                            }
                            ChatAttachment.Image(
                                name = "$displayName (第1页扫描件)",
                                jpeg = jpegOut.toByteArray(),
                                thumbnail = thumbOut.toByteArray(),
                            )
                        } finally {
                            bmp.recycle()
                        }
                    }
                }
            }.getOrNull()
        }
    }

    private fun wrapText(text: String, paint: Paint, maxWidth: Float): List<String> {
        val result = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            val count = paint.breakText(text, start, text.length, true, maxWidth, null).coerceAtLeast(1)
            result += text.substring(start, start + count)
            start += count
        }
        return result
    }
}
