package org.mobileagent.v2.app.memory

import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.chat.SoulDocumentPartitioner
import org.mobileagent.v2.app.rag.HybridRagStore
import org.mobileagent.v2.app.rag.RagChunk
import org.mobileagent.v2.app.rag.RagEngine
import org.mobileagent.v2.app.rag.RagHit
import org.mobileagent.v2.app.rag.RagPromptFormatter
import org.mobileagent.v2.app.rag.RagSourceType
import org.mobileagent.v2.app.voice.VoiceMemoryTurn
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.StrictJsonCodec

class PromptTimelineFormatterTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")

    private fun ms(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        ZonedDateTime.of(year, month, day, hour, minute, second, 0, shanghai).toInstant().toEpochMilli()

    @Test
    fun formatsCurrentTimeAnchorWithoutSecondsAndGuardsSyntheticEpochs() {
        val now = ms(2026, 12, 25, 17, 44, 59)
        val anchor = PromptTimelineFormatter.formatCurrentTimeAnchor(now, shanghai)
        assertTrue(anchor.contains("CURRENT_TIME 2026-12-25 周五 17:44 Asia/Shanghai"))
        assertFalse(anchor.contains(":59"))
        assertEquals("", PromptTimelineFormatter.formatCurrentTimeAnchor(1_000L, shanghai))
        assertEquals("", PromptTimelineFormatter.formatDateTag(1_000L, shanghai))
        assertEquals("2026-12-25", PromptTimelineFormatter.formatDateTag(now, shanghai))
    }

    @Test
    fun formatsRelativeAgeAndClockLabels() {
        val now = ms(2026, 12, 25, 17, 44)
        assertEquals("", PromptTimelineFormatter.formatRelativeAgeOrClock(5L, now, shanghai))
        assertEquals("", PromptTimelineFormatter.formatRelativeAgeOrClock(now, 5L, shanghai))
        assertEquals("刚刚", PromptTimelineFormatter.formatRelativeAgeOrClock(now - 20_000L, now, shanghai))
        assertEquals("5分钟前", PromptTimelineFormatter.formatRelativeAgeOrClock(now - 5 * 60_000L, now, shanghai))
        assertEquals("今天 14:10", PromptTimelineFormatter.formatRelativeAgeOrClock(ms(2026, 12, 25, 14, 10), now, shanghai))
        assertEquals("昨天 22:05", PromptTimelineFormatter.formatRelativeAgeOrClock(ms(2026, 12, 24, 22, 5), now, shanghai))
        assertEquals("2026-12-20 09:30", PromptTimelineFormatter.formatRelativeAgeOrClock(ms(2026, 12, 20, 9, 30), now, shanghai))
    }

    @Test
    fun historyTimeBreaksOnlyTriggerAtGapsOrCrossDayWithoutChangingRoles() {
        val synthetic = listOf(
            VoiceMemoryTurn("user", "hi", 10L),
            VoiceMemoryTurn("assistant", "hello", 20L),
        )
        assertEquals(synthetic, PromptTimelineFormatter.formatHistoryWithTimeBreaks(synthetic, shanghai))

        val closeTurns = listOf(
            VoiceMemoryTurn("user", "第一句", ms(2026, 12, 25, 17, 0)),
            VoiceMemoryTurn("assistant", "第二句", ms(2026, 12, 25, 17, 10)),
            VoiceMemoryTurn("user", "第三句", ms(2026, 12, 25, 17, 25)),
        )
        assertEquals(closeTurns, PromptTimelineFormatter.formatHistoryWithTimeBreaks(closeTurns, shanghai))

        val gapped = listOf(
            VoiceMemoryTurn("user", "昨天的话", ms(2026, 12, 24, 23, 50)),
            VoiceMemoryTurn("assistant", "回复", ms(2026, 12, 24, 23, 55)),
            VoiceMemoryTurn("user", "跨天新句", ms(2026, 12, 25, 0, 5)),
            VoiceMemoryTurn("assistant", "同段回复", ms(2026, 12, 25, 0, 10)),
            VoiceMemoryTurn("user", "隔了一小时", ms(2026, 12, 25, 1, 20)),
        )
        val formatted = PromptTimelineFormatter.formatHistoryWithTimeBreaks(gapped, shanghai)
        assertEquals(gapped.map { it.role }, formatted.map { it.role })
        assertEquals("[12-24 23:50] 昨天的话", formatted[0].content)
        assertEquals("回复", formatted[1].content)
        assertEquals("[12-25 00:05] 跨天新句", formatted[2].content)
        assertEquals("同段回复", formatted[3].content)
        assertEquals("[12-25 01:20] 隔了一小时", formatted[4].content)
    }

    @Test
    fun tailTemporalAnchorPreservesSystemAndHistoryPrefixBytes() {
        val history = listOf(
            VoiceMemoryTurn("user", "帮我记下周五开会", ms(2026, 12, 25, 10, 0)),
            VoiceMemoryTurn("assistant", "好的，已记录。", ms(2026, 12, 25, 10, 1)),
        )
        val anchor1 = PromptTimelineFormatter.formatCurrentTimeAnchor(ms(2026, 12, 25, 17, 44), shanghai)
        val anchor2 = PromptTimelineFormatter.formatCurrentTimeAnchor(ms(2026, 12, 25, 17, 49), shanghai)
        val codec = StrictJsonCodec()

        val req1 = codec.parseObject(
            CloudSlowBrainProtocol.buildVoiceConversationRequestJson(
                model = "test-model",
                utterance = "明天几点提醒我？",
                reasoningEffort = ReasoningEffort.DEFAULT,
                endpointHost = "api.example.test",
                history = history,
                spokenReply = false,
                temporalAnchor = anchor1,
            ),
        )["messages"] as List<*>
        val req2 = codec.parseObject(
            CloudSlowBrainProtocol.buildVoiceConversationRequestJson(
                model = "test-model",
                utterance = "明天几点提醒我？",
                reasoningEffort = ReasoningEffort.DEFAULT,
                endpointHost = "api.example.test",
                history = history,
                spokenReply = false,
                temporalAnchor = anchor2,
            ),
        )["messages"] as List<*>

        // System prefix and every historical turn remain byte-for-byte identical.
        assertEquals(req1[0], req2[0])
        assertEquals(req1[1], req2[1])
        assertEquals(req1[2], req2[2])
        assertFalse((req1[0] as Map<*, *>)["content"].toString().contains("CURRENT_TIME"))

        // Anchor sits strictly after history and immediately before the final user utterance.
        assertEquals(5, req1.size)
        assertEquals("user", (req1[3] as Map<*, *>)["role"])
        assertEquals(anchor1, (req1[3] as Map<*, *>)["content"])
        assertEquals(anchor2, (req2[3] as Map<*, *>)["content"])
        assertEquals("明天几点提醒我？", (req1[4] as Map<*, *>)["content"])

        // Semantic route request also places anchor strictly before final utterance.
        val semantic = codec.parseObject(
            CloudSlowBrainProtocol.buildSemanticRouteRequestJson(
                model = "test-model",
                utterance = "半小时后提醒我",
                history = history,
                temporalAnchor = anchor1,
            ),
        )["messages"] as List<*>
        assertEquals(anchor1, (semantic[semantic.size - 2] as Map<*, *>)["content"])
        assertFalse((semantic[0] as Map<*, *>)["content"].toString().contains("CURRENT_TIME"))
    }

    @Test
    fun memoryActivityLessonAndRagFormattersEmitDateTagsForRealEpochsOnly() {
        val now = ms(2026, 12, 25, 17, 44)
        var clock = now - 5 * 60_000L
        val board = CrossModuleActivityBoard { clock }
        board.record(CrossModuleActivityBoard.Module.WORKSTATION, CrossModuleActivityBoard.Status.SUCCEEDED, "跑单测", "全绿")
        clock = now
        val boardText = checkNotNull(board.promptData(null)).text
        assertTrue(boardText.contains("[5分钟前]"))

        val workstream = WorkstreamState(
            workstreamId = "ws_trip",
            title = "东京行程",
            status = WorkstreamStatus.ACTIVE,
            pinned = true,
            goalSummary = "规划五日游",
            currentCheckpoint = "机票已订",
            nextAction = "订酒店",
            hardConstraints = "",
            memoryNamespace = "ns_general",
            createdAtMs = now - 86_400_000L,
            updatedAtMs = now - 86_400_000L,
        )
        val doc = SoulDocumentPartitioner.Document("S", "", emptyList())
        val expectedDate = PromptTimelineFormatter.formatDateTag(workstream.updatedAtMs)
        val coldBlock = CoreMemoryAssembler().buildColdStartBlock(doc, listOf(workstream))
        assertTrue(coldBlock.contains("($expectedDate)"))
        val resumeBlock = CoreMemoryAssembler().buildWorkstreamResumeContext(workstream, "", "")
        assertTrue(resumeBlock.contains("更新于 $expectedDate"))

        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val lessons = AgentLessonStore(sqlite, nowMs = { now })
            val saved = lessons.upsert(
                AgentLessonDraft(
                    scope = LessonScope.CHAT,
                    appPackage = "",
                    triggerPattern = "时间推算",
                    pitfallSummary = "未带日期容易混淆",
                    resolutionAdvice = "先看尾部时间锚点",
                    source = LessonSource.MANUAL,
                ),
            ) as LessonWriteResult.Accepted
            assertTrue(lessons.rendered(saved.lesson).startsWith("- [${PromptTimelineFormatter.formatDateTag(now)}] "))

            val ragStore = HybridRagStore(sqlite)
            val realTs = ms(2026, 12, 23, 12, 0)
            ragStore.upsertChunks(
                listOf(
                    RagChunk(
                        chunkKey = "c1",
                        sourceType = RagSourceType.WORKSTREAM,
                        sourceId = "ws_trip",
                        title = "酒店笔记",
                        text = "东京新宿酒店靠近地铁站",
                        updatedAt = realTs,
                    ),
                ),
            )
            val hits = ragStore.search("东京新宿酒店", provider = null, topK = 3).hits
            assertEquals(realTs, hits.single().updatedAtMs)
            val formatted = RagPromptFormatter.formatHitsForPrompt(hits)
            assertTrue(formatted.contains("updated=${PromptTimelineFormatter.formatDateTag(realTs)}"))

            val noDateHit = RagHit(
                sourceType = RagSourceType.KB,
                docId = "kb_1",
                titleOrPath = "百科",
                snippet = "内容",
                score = 1.0,
                engine = RagEngine.FTS5,
                updatedAtMs = 0L,
            )
            assertFalse(RagPromptFormatter.formatHitsForPrompt(listOf(noDateHit)).contains("updated="))
        }
    }

    @Test
    fun httpsCloudSlowBrainWiresTemporalAnchorAtAllThreeCallSites() {
        val root = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app"),
            File("app/src/main/kotlin/org/mobileagent/v2/app"),
        ).first(File::isDirectory)
        val source = File(root, "HttpsCloudSlowBrain.kt").readText()
        val count = source.split("temporalAnchor = PromptTimelineFormatter.formatCurrentTimeAnchor()").size - 1
        assertEquals(3, count, "expected plain chat, tool-calling chat, and semantic route to attach tail temporalAnchor")
    }
}
