package org.mobileagent.v2.app.terminal

import java.io.File
import java.nio.charset.StandardCharsets
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WorkstationWorkspaceFileToolsTest {

    @Test
    fun globToRegexMatchesGlobsWithAnchorsAndSegmentAwareWildcards() {
        val kotlinGlob = WorkstationWorkspaceFileTools.globToRegex("*.kt")
        assertTrue(kotlinGlob.matches("Main.kt"))
        assertFalse(kotlinGlob.matches("src/Main.kt"))
        assertFalse(kotlinGlob.matches("Main.kt.bak"))

        val recursiveKotlin = WorkstationWorkspaceFileTools.globToRegex("**/*.kt")
        assertTrue(recursiveKotlin.matches("Main.kt"))
        assertTrue(recursiveKotlin.matches("src/Main.kt"))
        assertTrue(recursiveKotlin.matches("src/deep/Main.kt"))

        val srcRecursive = WorkstationWorkspaceFileTools.globToRegex("src/**")
        assertTrue(srcRecursive.matches("src/a/b.txt"))
        assertFalse(srcRecursive.matches("src2/file.txt"))

        val singleChar = WorkstationWorkspaceFileTools.globToRegex("a?c.txt")
        assertTrue(singleChar.matches("abc.txt"))
        assertFalse(singleChar.matches("a/c.txt"))

        val literalSpecial = WorkstationWorkspaceFileTools.globToRegex("a+b[1].txt")
        assertTrue(literalSpecial.matches("a+b[1].txt"))
        assertFalse(literalSpecial.matches("aab1.txt"))
    }

    @Test
    fun parsePatchEditsAcceptsValidJsonArray() {
        val parsed = WorkstationWorkspaceFileTools.parsePatchEdits(
            """
            [
              {"old_text": "old1", "new_text": "new1", "extra": "ignored"},
              {"old_text": "old2", "new_text": "new2"}
            ]
            """.trimIndent(),
        )

        assertEquals(
            listOf(PatchEdit("old1", "new1"), PatchEdit("old2", "new2")),
            parsed,
        )
    }

    @Test
    fun parsePatchEditsRejectsMalformedOrIncompleteJson() {
        assertNull(WorkstationWorkspaceFileTools.parsePatchEdits("{not json"))
        assertNull(WorkstationWorkspaceFileTools.parsePatchEdits("{}"))
        assertNull(WorkstationWorkspaceFileTools.parsePatchEdits("[]"))
        assertNull(WorkstationWorkspaceFileTools.parsePatchEdits("[{\"old_text\":\"a\"}]"))
        assertNull(WorkstationWorkspaceFileTools.parsePatchEdits("[{\"old_text\":1,\"new_text\":\"b\"}]"))
        assertNull(WorkstationWorkspaceFileTools.parsePatchEdits("[{\"old_text\":\"a\",\"new_text\":\"b\"}, \"bad\"]"))
        assertNull(WorkstationWorkspaceFileTools.parsePatchEdits("null"))
    }

    @Test
    fun truncateCommandOutputReturnsShortAndExactBudgetTextUnchanged() {
        val shortText = "short output\nline 2"
        assertSame(shortText, WorkstationWorkspaceFileTools.truncateCommandOutput(shortText))

        val exactBudget = "a".repeat(WorkstationWorkspaceFileTools.OUTPUT_HEAD_BYTES) +
            "b".repeat(WorkstationWorkspaceFileTools.OUTPUT_TAIL_BYTES)
        assertSame(exactBudget, WorkstationWorkspaceFileTools.truncateCommandOutput(exactBudget))
    }

    @Test
    fun truncateCommandOutputRespectsUtf8CodePointBoundaries() {
        val raw = "中文abc中文"
        val result = WorkstationWorkspaceFileTools.truncateCommandOutput(raw, headBytes = 5, tailBytes = 5)

        // "中" is 3 bytes (fits head=5), "文" is the next code point and would exceed 5.
        // Tail=5 keeps the final "文" (3 bytes), and stops before the preceding "中" (3+3 > 5).
        val expected = "中\n... [输出已截断：省略约 1 行 / 9 字节] ...\n文"
        assertEquals(expected, result)
        assertTrue(result.startsWith("中\n"))
        assertTrue(result.endsWith("\n文"))
        assertEquals(
            "中\n... [输出已截断：省略约 1 行 / 9 字节] ...\n文".toByteArray(StandardCharsets.UTF_8).size,
            result.toByteArray(StandardCharsets.UTF_8).size,
        )
    }

    @Test
    fun truncateCommandOutputCountsOmittedLinesAndBytes() {
        val raw = buildString {
            append("HEAD_MARKER_START\n")
            repeat(20) { idx -> append("line_$idx 中文内容_0123456789\n") }
            append("TAIL_MARKER_END")
        }
        val result = WorkstationWorkspaceFileTools.truncateCommandOutput(raw, headBytes = 20, tailBytes = 20)

        assertTrue(result.startsWith("HEAD_MARKER_START"))
        assertTrue(result.endsWith("TAIL_MARKER_END"))
        assertTrue(result.contains("[输出已截断：省略约 "))
        assertTrue(result.toByteArray(StandardCharsets.UTF_8).size < raw.toByteArray(StandardCharsets.UTF_8).size)
    }

    @Test
    fun isLikelyBinaryFileMatchesExtensionCaseInsensitively() {
        assertTrue(WorkstationWorkspaceFileTools.isLikelyBinaryFile(File("image.PNG")))
        assertTrue(WorkstationWorkspaceFileTools.isLikelyBinaryFile(File("app.apk")))
        assertTrue(WorkstationWorkspaceFileTools.isLikelyBinaryFile(File("cache.db-wal")))
        assertTrue(WorkstationWorkspaceFileTools.isLikelyBinaryFile(File("report.docx")))
        assertFalse(WorkstationWorkspaceFileTools.isLikelyBinaryFile(File("Main.kt")))
        assertFalse(WorkstationWorkspaceFileTools.isLikelyBinaryFile(File("README")))
    }

    @Test
    fun utf8ByteLengthMatchesUtf8EncodingWidths() {
        assertEquals(1, WorkstationWorkspaceFileTools.utf8ByteLength('a'.code))
        assertEquals(2, WorkstationWorkspaceFileTools.utf8ByteLength('é'.code))
        assertEquals(3, WorkstationWorkspaceFileTools.utf8ByteLength('中'.code))
        assertEquals(4, WorkstationWorkspaceFileTools.utf8ByteLength(0x1F600))
    }

    @Test
    fun constantsKeepLegacyValues() {
        assertEquals(300, WorkstationWorkspaceFileTools.MAX_READ_LINES)
        assertEquals(512L * 1024L, WorkstationWorkspaceFileTools.MAX_SEARCH_FILE_BYTES)
        assertEquals(600, WorkstationWorkspaceFileTools.RG_SEARCH_MAX_FILES)
        assertEquals(6L, WorkstationWorkspaceFileTools.RG_SEARCH_BUDGET_SECONDS)
    }
}
