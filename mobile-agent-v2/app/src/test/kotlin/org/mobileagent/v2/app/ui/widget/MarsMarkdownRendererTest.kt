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
    fun inlineNumberedAndDashListsSplitIntoReadableBlocks() {
        val raw = "今天这样安排：1. 10:45–12:00 散步；2. 12:00–13:30 午餐；- 13:30–14:00 休息"
        assertTrue(MarsMarkdownParser.hasRichMarkdown(raw))
        val blocks = MarsMarkdownParser.parse(raw)
        assertEquals(2, blocks.size)
        assertEquals("今天这样安排：", (blocks[0] as MarkdownBlock.Paragraph).text)
        val list = blocks[1] as MarkdownBlock.BulletList
        assertEquals(listOf("10:45–12:00 散步；", "12:00–13:30 午餐；", "13:30–14:00 休息"), list.items)

        val singleBullet = "- 上午 10:45–12:00 散步 2. 下午 13:00 午餐"
        val bulletList = MarsMarkdownParser.parse(singleBullet).single() as MarkdownBlock.BulletList
        assertEquals(listOf("上午 10:45–12:00 散步", "下午 13:00 午餐"), bulletList.items)

        // Shape captured from LIVE-E2E-3 semantic replies: single-line dash list with full stops.
        val semanticDash = "- 9:00–9:15｜定优先级：确定上午最重要的产出，列出第一步。 - 9:15–10:45｜专注推进：先处理验收项。 - 10:45–12:00｜验证与收尾。"
        val semanticList = MarsMarkdownParser.parse(semanticDash).single() as MarkdownBlock.BulletList
        assertEquals(3, semanticList.items.size)
        assertEquals("9:00–9:15｜定优先级：确定上午最重要的产出，列出第一步。", semanticList.items[0])
    }

    @Test
    fun inlineChineseNumberedListsSplitWithoutBreakingDecimalsOrTimeRanges() {
        val chinese = "安排如下：一、上午散步；二、下午午餐；三、晚上休息"
        val blocks = MarsMarkdownParser.parse(chinese)
        assertEquals(2, blocks.size)
        assertEquals("安排如下：", (blocks[0] as MarkdownBlock.Paragraph).text)
        assertEquals(listOf("上午散步；", "下午午餐；", "晚上休息"), (blocks[1] as MarkdownBlock.BulletList).items)

        val prose = "圆周率约 3.14，开放时间 10:45–12:00 不变。"
        val paragraph = MarsMarkdownParser.parse(prose).single() as MarkdownBlock.Paragraph
        assertEquals(prose, paragraph.text)
    }

    @Test
    fun inlineListNormalizationLeavesFencedAndInlineCodeUntouched() {
        val raw = """
            说明：
            ```text
            1. keep 2. keep
            - keep
            ```
            行内示例 `1. keep - 2. keep` 保持原样。
        """.trimIndent()
        val blocks = MarsMarkdownParser.parse(raw)
        assertEquals(3, blocks.size)
        val code = blocks[1] as MarkdownBlock.CodeBlock
        assertEquals("1. keep 2. keep\n- keep", code.code)
        val paragraph = blocks[2] as MarkdownBlock.Paragraph
        assertEquals("行内示例 `1. keep - 2. keep` 保持原样。", paragraph.text)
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

    @Test
    fun hyphenBulletAndNumberedListsKeepOneItemPerLine() {
        val bulletBlocks = MarsMarkdownParser.parse("- **晨间简报**: 先看邮件\n- **日程规划**: 十点评审")
        val bullets = bulletBlocks.single() as MarkdownBlock.BulletList
        assertEquals(listOf("**晨间简报**: 先看邮件", "**日程规划**: 十点评审"), bullets.items)

        val numberedBlocks = MarsMarkdownParser.parse("1. 重点项目复盘\n2. 截止时间核对\n3. 今日行动排序")
        val numbered = numberedBlocks.single() as MarkdownBlock.BulletList
        assertEquals(3, numbered.items.size)
        assertEquals("重点项目复盘", numbered.items[0])
    }
}
