package org.mobileagent.v2.app.offline

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File

class OfflineKbTokenizerParityTest {
    @TempDir lateinit var dir: File

    @Test fun `tokenizer matches Rust parity vectors`() {
        assertEquals(
            "北京 京市 水 aed-02 c++ 01 abc 中文 文𠀀 井",
            OfflineKbTokenizer.tokenizeForKb("北京市，水 AED-02 C++ x 01 abc中文𠀀 井"),
        )
        assertEquals("", OfflineKbTokenizer.tokenizeForKb(" A 🧭 +- ?\" "))
        assertEquals("read v1.2 water", OfflineKbTokenizer.tokenizeForKb("Read v1.2. Water."))
    }

    @Test fun `FTS5 match expression quotes literals and rejects oversized query`() {
        assertEquals(
            "\"and\" OR \"near\" OR \"not\" OR \"or\"",
            OfflineKbTokenizer.buildFts5MatchExpr("AND OR NOT NEAR"),
        )
        assertEquals("\"c++\"", OfflineKbTokenizer.buildFts5MatchExpr("C++"))
        assertEquals("\"cpr\"", OfflineKbTokenizer.buildFts5MatchExpr("\"CPR\""))
        assertNull(OfflineKbTokenizer.buildFts5MatchExpr("\" "))
        assertNull(OfflineKbTokenizer.buildFts5MatchExpr(""))
        assertNotNull(OfflineKbTokenizer.buildFts5MatchExpr("a".repeat(512)))
        assertThrows(IllegalArgumentException::class.java) {
            OfflineKbTokenizer.buildFts5MatchExpr("a".repeat(513))
        }
        // Supplementary CJK counts as one code point against the 512-code-point limit.
        assertNotNull(OfflineKbTokenizer.buildFts5MatchExpr("𠀀".repeat(512)))
    }

    @Test fun `snippet trims short body and adds ellipses around long window`() {
        assertEquals("紧急止血方法", OfflineKbTokenizer.extractSnippet("  紧急止血方法  ", 5))
        val longBody = "前文".repeat(80) + "止血" + "后文".repeat(80)
        val offset = longBody.indexOf("止血")
        val snippet = OfflineKbTokenizer.extractSnippet(longBody, offset, 140)
        assertTrue(snippet.startsWith("…"))
        assertTrue(snippet.endsWith("…"))
        assertTrue(snippet.contains("止血"))
        assertTrue(snippet.codePointCount(0, snippet.length) <= 142)
        assertFalse(snippet.contains("\uFFFD"))
    }

    @Test fun `title matches outrank body matches and missing terms return null`() {
        val titleMatch = OfflineKbTokenizer.scoreDocument(setOf("止血"), "止血指南", "无关内容")
        val bodyOnly = OfflineKbTokenizer.scoreDocument(setOf("止血"), "急救", "立即止血")
        assertNotNull(titleMatch)
        assertNotNull(bodyOnly)
        assertEquals(3.0, titleMatch!!.score, 1e-9)
        assertEquals(1.0, bodyOnly!!.score, 1e-9)
        assertEquals(2, bodyOnly.firstMatchOffset)
        assertTrue(titleMatch.score > bodyOnly.score)
        assertNull(OfflineKbTokenizer.scoreDocument(setOf("失温"), "急救", "立即止血"))
        assertNull(OfflineKbTokenizer.scoreDocument(emptySet(), "止血指南", "止血"))
    }

    @Test fun `SQLite header validation rejects corrupt files`() {
        val header = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        assertTrue(OfflineKbTokenizer.isValidSqliteHeader(header + byteArrayOf(1, 2, 3)))
        assertFalse(OfflineKbTokenizer.isValidSqliteHeader(ByteArray(8)))
        val corrupt = header.copyOf().also { it[3] = 'x'.code.toByte() }
        assertFalse(OfflineKbTokenizer.isValidSqliteHeader(corrupt))
    }

    @Test fun `seed bootstrap installs atomically and is idempotent without touching updates`() {
        val seed = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(512) { (it % 113).toByte() }
        val updates = File(dir, "offline/updates/kb_zh.db")
        updates.parentFile?.mkdirs()
        updates.writeText("existing-update")
        assertTrue(OfflineSeedKbBootstrap.ensureSeedInstalled(dir) { ByteArrayInputStream(seed) })
        val target = File(dir, "offline/kb_zh.db")
        assertTrue(target.isFile)
        assertArrayEquals(seed, target.readBytes())
        assertFalse(File(dir, "offline/.kb_zh.db.seed.tmp").exists())
        assertEquals("existing-update", updates.readText())

        var openCalls = 0
        assertFalse(
            OfflineSeedKbBootstrap.ensureSeedInstalled(dir) {
                openCalls += 1
                ByteArrayInputStream("invalid".toByteArray())
            }
        )
        assertEquals(0, openCalls)
        assertArrayEquals(seed, target.readBytes())
    }

    @Test fun `seed bootstrap fails closed for missing or non-SQLite assets`() {
        val missingDir = File(dir, "missing")
        assertFalse(OfflineSeedKbBootstrap.ensureSeedInstalled(missingDir) { null })
        assertFalse(File(missingDir, "offline/kb_zh.db").exists())

        val corruptDir = File(dir, "corrupt")
        assertFalse(
            OfflineSeedKbBootstrap.ensureSeedInstalled(corruptDir) {
                ByteArrayInputStream("not a sqlite database".toByteArray())
            }
        )
        assertFalse(File(corruptDir, "offline/kb_zh.db").exists())
        assertFalse(File(corruptDir, "offline/.kb_zh.db.seed.tmp").exists())
    }
}