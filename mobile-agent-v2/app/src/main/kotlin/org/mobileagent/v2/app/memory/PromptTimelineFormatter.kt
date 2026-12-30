package org.mobileagent.v2.app.memory

import org.mobileagent.v2.app.voice.VoiceMemoryTurn
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Lightweight, prefix-cache-friendly temporal context formatter.
 *
 * - Current time anchors use minute precision (no seconds) and belong strictly at the
 *   tail of the prompt — never inside the frozen system prefix.
 * - Memory/RAG tags use coarse calendar dates (`yyyy-MM-dd`) so intra-day cache keys stay stable.
 * - Synthetic test timestamps below [MIN_REAL_EPOCH_MS] (year 2000) produce empty tags so
 *   deterministic fixture tests remain untouched.
 */
object PromptTimelineFormatter {
    const val MIN_REAL_EPOCH_MS = 946_684_800_000L // 2000-01-01T00:00:00Z
    const val HISTORY_GAP_THRESHOLD_MS = 30L * 60_000L

    private val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
    private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
    private val MONTH_DAY_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)
    private val FULL_DATE_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

    fun formatCurrentTimeAnchor(
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        if (nowMs < MIN_REAL_EPOCH_MS) return ""
        val zdt = Instant.ofEpochMilli(nowMs).atZone(zoneId)
        val date = DATE_FORMAT.format(zdt)
        val time = TIME_FORMAT.format(zdt)
        val weekday = chineseWeekday(zdt.dayOfWeek)
        return "CURRENT_TIME $date $weekday $time ${zoneId.id}（仅作时间基准，历史记录若带更早日期以最新事实为准）"
    }

    fun formatDateTag(
        timestampMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        if (timestampMs < MIN_REAL_EPOCH_MS) return ""
        return DATE_FORMAT.format(Instant.ofEpochMilli(timestampMs).atZone(zoneId))
    }

    fun formatRelativeAgeOrClock(
        timestampMs: Long,
        nowMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        if (timestampMs < MIN_REAL_EPOCH_MS || nowMs < MIN_REAL_EPOCH_MS) return ""
        val deltaMs = (nowMs - timestampMs).coerceAtLeast(0L)
        if (deltaMs < 60_000L) return "刚刚"
        if (deltaMs < 3_600_000L) return "${deltaMs / 60_000L}分钟前"
        val then = Instant.ofEpochMilli(timestampMs).atZone(zoneId)
        val now = Instant.ofEpochMilli(nowMs).atZone(zoneId)
        val thenDate = then.toLocalDate()
        val nowDate = now.toLocalDate()
        return when (thenDate) {
            nowDate -> "今天 ${TIME_FORMAT.format(then)}"
            nowDate.minusDays(1) -> "昨天 ${TIME_FORMAT.format(then)}"
            else -> FULL_DATE_TIME_FORMAT.format(then)
        }
    }

    fun formatHistoryWithTimeBreaks(
        turns: List<VoiceMemoryTurn>,
        zoneId: ZoneId = ZoneId.systemDefault(),
        gapThresholdMs: Long = HISTORY_GAP_THRESHOLD_MS,
    ): List<VoiceMemoryTurn> {
        if (turns.isEmpty()) return turns
        val timestampedIndices = turns.indices.filter { turns[it].createdAtMs >= MIN_REAL_EPOCH_MS }
        if (timestampedIndices.isEmpty()) return turns

        val threshold = gapThresholdMs.coerceAtLeast(1L)
        val hasBreak = run {
            var prevZdt = Instant.ofEpochMilli(turns[timestampedIndices.first()].createdAtMs).atZone(zoneId)
            var prevMs = turns[timestampedIndices.first()].createdAtMs
            for (i in 1 until timestampedIndices.size) {
                val curMs = turns[timestampedIndices[i]].createdAtMs
                val curZdt = Instant.ofEpochMilli(curMs).atZone(zoneId)
                if (curZdt.toLocalDate() != prevZdt.toLocalDate() || curMs - prevMs >= threshold) {
                    return@run true
                }
                prevZdt = curZdt
                prevMs = curMs
            }
            false
        }
        if (!hasBreak) return turns

        val firstTimestampedIdx = timestampedIndices.first()
        var prevZdt = Instant.ofEpochMilli(turns[firstTimestampedIdx].createdAtMs).atZone(zoneId)
        var prevMs = turns[firstTimestampedIdx].createdAtMs

        return turns.mapIndexed { idx, turn ->
            if (turn.createdAtMs < MIN_REAL_EPOCH_MS) return@mapIndexed turn
            val curZdt = Instant.ofEpochMilli(turn.createdAtMs).atZone(zoneId)
            val needsLabel = idx == firstTimestampedIdx ||
                curZdt.toLocalDate() != prevZdt.toLocalDate() ||
                turn.createdAtMs - prevMs >= threshold
            val prefix = if (needsLabel) {
                val label = if (idx != firstTimestampedIdx && curZdt.year != prevZdt.year) {
                    FULL_DATE_TIME_FORMAT.format(curZdt)
                } else {
                    MONTH_DAY_TIME_FORMAT.format(curZdt)
                }
                "[$label] "
            } else {
                ""
            }
            prevZdt = curZdt
            prevMs = turn.createdAtMs
            if (prefix.isEmpty() || turn.content.startsWith(prefix)) turn
            else turn.copy(content = prefix + turn.content)
        }
    }

    private fun chineseWeekday(dayOfWeek: DayOfWeek): String = when (dayOfWeek) {
        DayOfWeek.MONDAY -> "周一"
        DayOfWeek.TUESDAY -> "周二"
        DayOfWeek.WEDNESDAY -> "周三"
        DayOfWeek.THURSDAY -> "周四"
        DayOfWeek.FRIDAY -> "周五"
        DayOfWeek.SATURDAY -> "周六"
        DayOfWeek.SUNDAY -> "周日"
    }
}
