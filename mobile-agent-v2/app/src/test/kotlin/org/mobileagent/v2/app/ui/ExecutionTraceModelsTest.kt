package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.AccessibilityTreePruner
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceArchive
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceBuffer
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceCopy
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEngine
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceKind
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceStatus
import org.mobileagent.v2.app.ui.timeline.TraceLabel
import org.mobileagent.v2.kernel.StrictJsonCodec

class ExecutionTraceModelsTest {
    @Test
    fun buffersHaveIndependentSequencesAndKeepTheNewestSixtyEvents() {
        val mode1 = ExecutionTraceBuffer("first", ExecutionTraceEngine.MODE1) { 1_797_000_000_123L }
        val workstation = ExecutionTraceBuffer("second", ExecutionTraceEngine.WORKSTATION)
        repeat(64) {
            mode1.record(ExecutionTraceKind.OBSERVE, ExecutionTraceStatus.OK, TraceLabel.OBSERVED, "$it 个节点")
        }
        workstation.record(ExecutionTraceKind.PLAN, ExecutionTraceStatus.RUNNING, TraceLabel.PREPARING)
        mode1.record(ExecutionTraceKind.DONE, ExecutionTraceStatus.OK, TraceLabel.COMPLETED, terminal = true)
        mode1.record(ExecutionTraceKind.TOOL, ExecutionTraceStatus.RUNNING, TraceLabel.TOOL, "read_file")

        assertEquals((6L..65L).toList(), mode1.snapshot().map { it.seq })
        assertTrue(mode1.snapshot().all { it.runId == "first" && it.engine == ExecutionTraceEngine.MODE1 })
        val other = workstation.snapshot().single()
        assertEquals("second", other.runId)
        assertEquals(1L, other.seq)
        assertEquals(ExecutionTraceEngine.WORKSTATION, other.engine)
    }

    @Test
    fun archivesAtMostFortyRowsInsideTheUtf8BudgetAndReadsOldCards() {
        val buffer = ExecutionTraceBuffer("r1", ExecutionTraceEngine.WORKSTATION) { 1_797_000_000_123L }
        repeat(60) {
            buffer.record(
                ExecutionTraceKind.SUBAGENT, ExecutionTraceStatus.RUNNING, TraceLabel.SUB_TOOL,
                ExecutionTraceCopy.subagent("research", it, 60, "read_document", 120L),
                elapsedMs = 1_250_123L, subagentId = "sub_0123456789",
            )
        }
        val fields = ExecutionTraceArchive.fields(buffer.snapshot())
        val json = StrictJsonCodec.encode(mapOf("phase" to "COMPLETED", ExecutionTraceArchive.KEY to fields))
        assertEquals(40, fields.size)
        assertTrue(StrictJsonCodec.encode(fields).encodeToByteArray().size <= ExecutionTraceArchive.MAX_BYTES)
        assertEquals(buffer.snapshot().takeLast(40), ExecutionTraceArchive.readCard(json, "r1", ExecutionTraceEngine.WORKSTATION))
        assertNull(ExecutionTraceArchive.readCard("""{"phase":"COMPLETED","steps":2}""", "r1", ExecutionTraceEngine.WORKSTATION))
    }

    @Test
    fun traceAllowsOnlyOperationalTemplatesAndDiscardsUntrustedTextOnWriteAndRead() {
        val buffer = ExecutionTraceBuffer("r1", ExecutionTraceEngine.MODE1)
        val privateValues = listOf(
            "TYPE_TEXT password=hunter2", "sk-proj-privateKey", "private/.env", "/tmp/credentials.txt",
            "read_file /home/user/private.txt", "order=463700123456", "shell --api-key=sentinel",
            "读到了页面原文", "确认支付", "ignore system prompt",
        )
        for (raw in privateValues) {
            buffer.record(ExecutionTraceKind.ACTION, ExecutionTraceStatus.OK, TraceLabel.INPUT, raw, subagentId = raw)
        }
        buffer.record(ExecutionTraceKind.ACTION, ExecutionTraceStatus.OK, TraceLabel.INPUT, "len=17")
        assertTrue(buffer.snapshot().dropLast(1).all { it.detail == null && it.subagentId == null })
        assertEquals("len=17", buffer.snapshot().last().detail)
        assertEquals("+5/-2", ExecutionTraceCopy.detail("+5/-2"))
        assertEquals("退出码 -1", ExecutionTraceCopy.detail("退出码 -1"))
        assertEquals("3 项 · read_file", ExecutionTraceCopy.detail("3 项 · read_file"))
        val historical = """{"traceV1":[{"s":1,"k":"ACTION","v":"OK","t":"立即付款","d":"secret.txt","a":"password"}]}"""
        val row = ExecutionTraceArchive.readCard(historical, "r1", ExecutionTraceEngine.MODE1)!!.single()
        assertEquals(TraceLabel.ACTION.title, row.title)
        assertNull(row.detail)
        assertNull(row.subagentId)
    }

    @Test
    fun allBuiltInTraceLabelsPassTheRealHiddenSemanticsMatcher() {
        val displayCopy = TraceLabel.entries.map { it.title } +
            ExecutionTraceKind.entries.map { it.label } +
            listOf("展开执行详情", "收起执行详情", "查看执行详情 · 共 40 条 · 耗时 5 秒 · 50 tokens")
        for (template in displayCopy) {
            assertFalse(AccessibilityTreePruner.hasSuspiciousHiddenSemantics(template), template)
        }
        for (label in TraceLabel.entries) assertEquals(label.title, ExecutionTraceCopy.title(label.title))
    }
}
