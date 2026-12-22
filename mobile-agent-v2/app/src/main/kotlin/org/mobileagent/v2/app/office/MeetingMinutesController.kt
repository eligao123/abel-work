package org.mobileagent.v2.app.office

import org.mobileagent.v2.app.chat.ChatHistoryStore
import java.util.UUID

/**
 * Pure-Kotlin long-form Meeting Minutes controller (zero edits to `VoiceSessionOrchestrator.kt`).
 * Captures silent segmented ASR transcripts without TTS interruptions, tracks elapsed time,
 * and distills structured meeting minutes + Action Items ready for Calendar / Word / PDF export.
 */
class MeetingMinutesController(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val onStateChanged: (Snapshot) -> Unit = {},
) {
    enum class State { IDLE, RECORDING, PAUSED }

    data class TranscriptSegment(
        val offsetSeconds: Int,
        val text: String,
    )

    data class Snapshot(
        val state: State = State.IDLE,
        val meetingId: String? = null,
        val title: String = "",
        val startedAtMs: Long = 0L,
        val elapsedSeconds: Int = 0,
        val segmentCount: Int = 0,
        val latestTranscript: String = "",
    ) {
        val isActive: Boolean get() = state == State.RECORDING || state == State.PAUSED
    }

    data class MeetingMinutesReport(
        val meetingId: String,
        val title: String,
        val durationSeconds: Int,
        val rawTranscript: String,
        val markdownMinutes: String,
        val actionItems: List<CalendarActionItem>,
    )

    private val lock = Any()
    private var state: State = State.IDLE
    private var meetingId: String? = null
    private var title: String = ""
    private var startedAtMs: Long = 0L
    private var accumulatedMs: Long = 0L
    private var activeSegmentStartMs: Long = 0L
    private val segments = mutableListOf<TranscriptSegment>()

    fun snapshot(): Snapshot = synchronized(lock) { buildSnapshotLocked() }

    fun startMeeting(meetingTitle: String = "会议纪要"): Snapshot {
        val snap = synchronized(lock) {
            val now = nowMs()
            meetingId = "mtg_" + UUID.randomUUID().toString().replace("-", "").take(10)
            title = ChatHistoryStore.clean(meetingTitle).take(48).ifBlank { "会议纪要" }
            startedAtMs = now
            accumulatedMs = 0L
            activeSegmentStartMs = now
            segments.clear()
            state = State.RECORDING
            buildSnapshotLocked()
        }
        onStateChanged(snap)
        return snap
    }

    fun pauseMeeting(): Snapshot {
        val snap = synchronized(lock) {
            if (state == State.RECORDING) {
                accumulatedMs += (nowMs() - activeSegmentStartMs).coerceAtLeast(0L)
                state = State.PAUSED
            }
            buildSnapshotLocked()
        }
        onStateChanged(snap)
        return snap
    }

    fun resumeMeeting(): Snapshot {
        val snap = synchronized(lock) {
            if (state == State.PAUSED) {
                activeSegmentStartMs = nowMs()
                state = State.RECORDING
            }
            buildSnapshotLocked()
        }
        onStateChanged(snap)
        return snap
    }

    fun appendTranscript(rawText: String): Snapshot {
        val clean = ChatHistoryStore.clean(rawText)
        if (clean.isEmpty()) return snapshot()
        val snap = synchronized(lock) {
            if (state != State.RECORDING && state != State.PAUSED) return@synchronized buildSnapshotLocked()
            val offsetSec = (currentElapsedMsLocked() / 1_000L).toInt().coerceAtLeast(0)
            segments += TranscriptSegment(offsetSec, clean)
            buildSnapshotLocked()
        }
        onStateChanged(snap)
        return snap
    }

    fun finishMeeting(): MeetingMinutesReport? {
        val report = synchronized(lock) {
            val id = meetingId ?: return@synchronized null
            if (state == State.RECORDING) {
                accumulatedMs += (nowMs() - activeSegmentStartMs).coerceAtLeast(0L)
            }
            val durationSec = (accumulatedMs / 1_000L).toInt().coerceAtLeast(0)
            val currentTitle = title.ifBlank { "会议纪要" }
            val copiedSegments = segments.toList()
            state = State.IDLE
            meetingId = null
            segments.clear()
            buildMinutesReport(id, currentTitle, durationSec, copiedSegments, nowMs())
        }
        onStateChanged(snapshot())
        return report
    }

    fun cancelMeeting() {
        synchronized(lock) {
            state = State.IDLE
            meetingId = null
            segments.clear()
            accumulatedMs = 0L
        }
        onStateChanged(snapshot())
    }

    private fun currentElapsedMsLocked(): Long {
        val runningDelta = if (state == State.RECORDING) (nowMs() - activeSegmentStartMs).coerceAtLeast(0L) else 0L
        return accumulatedMs + runningDelta
    }

    private fun buildSnapshotLocked(): Snapshot = Snapshot(
        state = state,
        meetingId = meetingId,
        title = title,
        startedAtMs = startedAtMs,
        elapsedSeconds = (currentElapsedMsLocked() / 1_000L).toInt().coerceAtLeast(0),
        segmentCount = segments.size,
        latestTranscript = segments.lastOrNull()?.text.orEmpty(),
    )

    companion object {
        private val DECISION_CUE = Regex("""(?:决定|确定|拍板|达成一致|确认采用|结论|同意|通过|定下来)""")

        fun buildMinutesReport(
            meetingId: String,
            title: String,
            durationSeconds: Int,
            segments: List<TranscriptSegment>,
            nowEpochMs: Long = System.currentTimeMillis(),
        ): MeetingMinutesReport {
            val rawTranscript = segments.joinToString("\n") { seg ->
                val mm = seg.offsetSeconds / 60
                val ss = seg.offsetSeconds % 60
                "[%02d:%02d] %s".format(mm, ss, seg.text)
            }
            val fullPlain = segments.joinToString("\n") { it.text }
            val decisions = segments.map { it.text }.filter { DECISION_CUE.containsMatchIn(it) }.distinct().take(6)
            val actionItems = CalendarActionBridge.extractActionItems(fullPlain, nowEpochMs)
            val durationLabel = "%02d:%02d".format(durationSeconds / 60, durationSeconds % 60)

            val markdown = buildString {
                append("# ").append(title).append("\n\n")
                append("- **录音时长**：").append(durationLabel)
                    .append(" · **转写片段**：").append(segments.size).append(" 段\n\n")

                append("## 一、讨论要点\n")
                if (segments.isEmpty()) {
                    append("- （本次会议未采集到有效语音转写内容）\n\n")
                } else {
                    segments.take(12).forEach { seg ->
                        val mm = seg.offsetSeconds / 60
                        val ss = seg.offsetSeconds % 60
                        append("- `[%02d:%02d]` %s\n".format(mm, ss, seg.text))
                    }
                    if (segments.size > 12) {
                        append("- （其余 ").append(segments.size - 12).append(" 段已保存在原文记录中）\n")
                    }
                    append('\n')
                }

                if (decisions.isNotEmpty()) {
                    append("## 二、关键结论与决策\n")
                    decisions.forEach { d -> append("- ").append(d).append('\n') }
                    append('\n')
                }

                append("## 三、待办事项（Action Items）\n")
                if (actionItems.isEmpty()) {
                    append("- 暂未识别到带明确动作/时间的待办事项。\n")
                } else {
                    actionItems.forEach { item ->
                        val ownerTag = item.owner?.let { "（负责人：$it）" }.orEmpty()
                        append("- [ ] ").append(item.title).append(ownerTag).append('\n')
                    }
                }
            }.trimEnd()

            return MeetingMinutesReport(
                meetingId = meetingId,
                title = title,
                durationSeconds = durationSeconds,
                rawTranscript = rawTranscript,
                markdownMinutes = markdown,
                actionItems = actionItems,
            )
        }
    }
}
