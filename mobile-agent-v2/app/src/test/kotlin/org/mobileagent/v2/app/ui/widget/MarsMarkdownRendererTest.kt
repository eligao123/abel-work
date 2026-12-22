package org.mobileagent.v2.app.ui.widget

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MarsMarkdownRendererTest {
    @Test
    fun parsesStandardGfmTableWithAlignmentAndInlineCells() {
        val raw = """
            | 名称 | 数值 | 备注 |
            | :--- | ---: | :---: |
            | 方案 A | **10** | `稳定` |
            | 方案 B | 20 | 含 \| 管道 |
        """.trimIndent()
        val blocks = MarsMarkdownParser.parse(raw)
        assertEquals(1, blocks.size)
        val table = blocks.single() as MarkdownBlock.Table
        assertEquals(listOf("名称", "数值", "备注"), table.headers)
        assertEquals(listOf("方案 A", "**10**", "`稳定`"), table.rows[0])
        assertEquals(listOf("方案 B", "20", "含 | 管道"), table.rows[1])
        assertTrue(MarsMarkdownParser.containsTable(raw))
        assertTrue(MarsMarkdownParser.hasRichMarkdown(raw))
    }

    @Test
    fun incompleteStreamingTableFallsBackToParagraphWithoutCrashing() {
        val incomplete = "| 名称 | 数值 |\n| --- |"
        val blocks = MarsMarkdownParser.parse(incomplete, isStreaming = true)
        assertTrue(blocks.none { it is MarkdownBlock.Table })
        assertEquals(1, blocks.size)
        assertTrue(blocks.single() is MarkdownBlock.Paragraph)
        assertFalse(MarsMarkdownParser.containsTable(incomplete))
    }

    @Test
    fun mixedParagraphListTableAndCodeBlockStayOrdered() {
        val raw = """
            # 周报

            本周进展 **三点**：
            - 完成 Markdown 表格
            - 支持朗读清洗

            | 项目 | 状态 |
            | --- | --- |
            | 表格 | 完成 |
            | 朗读 | 完成 |

            ```kotlin
            val ok = true
            println(ok)
            ```

            结尾说明。
        """.trimIndent()
        val blocks = MarsMarkdownParser.parse(raw)
        assertEquals(6, blocks.size)
        assertTrue(blocks[0] is MarkdownBlock.Heading)
        assertTrue(blocks[1] is MarkdownBlock.Paragraph)
        assertTrue(blocks[2] is MarkdownBlock.BulletList)
        val table = blocks[3] as MarkdownBlock.Table
        assertEquals(listOf("项目", "状态"), table.headers)
        assertEquals(2, table.rows.size)
        assertTrue(blocks[4] is MarkdownBlock.CodeBlock)
        assertTrue(blocks[5] is MarkdownBlock.Paragraph)
    }
}
