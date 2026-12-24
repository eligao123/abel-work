package org.mobileagent.v2.app.rag

import java.io.File
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WordPieceTokenizerTest {
    private fun vocabLines(): List<String> = listOf(
        "[PAD]", "[UNK]", "[CLS]", "[SEP]",
        "中", "文", "检", "索", "世", "界", "年",
        "，", "。", "！", "？", ",", ".", "!", "?",
        "hello", "world", "test", "##ing", "cafe", "##s",
        "query", ":", "a", "##b", "##c", "2026",
    )

    private fun tokenizer(maxSeqLen: Int = 512): WordPieceTokenizer =
        WordPieceTokenizer.fromLines(vocabLines(), maxSeqLen = maxSeqLen)

    @Test
    fun `pure Chinese is isolated per character and wrapped with CLS and SEP`() {
        val encoded = tokenizer().encode("中文检索")
        assertEquals(listOf("[CLS]", "中", "文", "检", "索", "[SEP]"), encoded.tokens)
        assertArrayEquals(longArrayOf(2L, 4L, 5L, 6L, 7L, 3L), encoded.inputIds)
        assertArrayEquals(LongArray(6) { 1L }, encoded.attentionMask)
        assertArrayEquals(LongArray(6) { 0L }, encoded.tokenTypeIds)
    }

    @Test
    fun `mixed Chinese English digits and punctuation are tokenized cleanly`() {
        val tokens = tokenizer().tokenize("Hello, 世界! 2026年。中文，检索？")
        assertEquals(
            listOf("hello", ",", "世", "界", "!", "2026", "年", "。", "中", "文", "，", "检", "索", "？"),
            tokens,
        )
    }

    @Test
    fun `uppercase accented Latin words are lowercased accent stripped and subword split`() {
        val tokenizer = tokenizer()
        assertEquals(listOf("cafe"), tokenizer.tokenize("Café"))
        assertEquals(listOf("cafe", "##s"), tokenizer.tokenize("CAFÉS"))
        assertEquals(listOf("test", "##ing"), tokenizer.tokenize("TESTING"))
        assertEquals(listOf("a", "##b", "##c"), tokenizer.tokenize("abc"))
    }

    @Test
    fun `overlong or unsegmentable words fall back to UNK`() {
        val tokenizer = tokenizer()
        assertEquals(listOf("[UNK]"), tokenizer.tokenize("a".repeat(101)))
        assertEquals(listOf("[UNK]"), tokenizer.tokenize("zzzz"))
        val encoded = tokenizer.encode("zzzz")
        assertEquals(listOf("[CLS]", "[UNK]", "[SEP]"), encoded.tokens)
        assertEquals(listOf(2L, 1L, 3L), encoded.inputIds.toList())
    }

    @Test
    fun `maxSeqLen truncates middle tokens while preserving CLS and trailing SEP`() {
        val encoded = tokenizer(maxSeqLen = 6).encode("中文检索中文检索")
        assertEquals(6, encoded.length)
        assertEquals(listOf("[CLS]", "中", "文", "检", "索", "[SEP]"), encoded.tokens)
        assertEquals(encoded.length, encoded.attentionMask.size)
        assertEquals(encoded.length, encoded.tokenTypeIds.size)
        assertTrue(encoded.attentionMask.all { it == 1L })
        assertTrue(encoded.tokenTypeIds.all { it == 0L })
    }

    @Test
    fun `empty and whitespace inputs produce legal CLS SEP pair`() {
        for (raw in listOf("", "   ", "\t\n\r ")) {
            val encoded = tokenizer().encode(raw)
            assertEquals(listOf("[CLS]", "[SEP]"), encoded.tokens)
            assertArrayEquals(longArrayOf(2L, 3L), encoded.inputIds)
            assertArrayEquals(longArrayOf(1L, 1L), encoded.attentionMask)
            assertArrayEquals(longArrayOf(0L, 0L), encoded.tokenTypeIds)
        }
    }

    @Test
    fun `control format and replacement characters are removed while tabs become spaces`() {
        val tokens = tokenizer().tokenize("中\u0000文\uFFFD\t\u0007检\u200B索")
        assertEquals(listOf("中", "文", "检", "索"), tokens)
    }

    @Test
    fun `corrupt vocabulary missing special tokens fails closed`() {
        val missingSep = assertThrows(IllegalArgumentException::class.java) {
            WordPieceTokenizer.fromLines(vocabLines().filterNot { it == "[SEP]" })
        }
        assertTrue(missingSep.message.orEmpty().contains("[SEP]"))
        assertThrows(IllegalArgumentException::class.java) {
            WordPieceTokenizer.fromLines(vocabLines().filterNot { it == "[UNK]" })
        }
        assertThrows(IllegalArgumentException::class.java) {
            WordPieceTokenizer.fromLines(vocabLines(), maxSeqLen = WordPieceTokenizer.MAX_SEQ_LEN + 1)
        }
    }

    @Test
    fun `loads from File InputStream and CRLF Sequence with stable line ids`(@TempDir tempDir: Path) {
        val file = File(tempDir.toFile(), "vocab.txt")
        file.writeText(vocabLines().joinToString("\r\n") + "\r\n")
        val fromFile = WordPieceTokenizer.fromFile(file)
        assertEquals(listOf("中", "文"), fromFile.tokenize("中文"))
        assertEquals(2L, fromFile.clsId.toLong())
        assertEquals(3L, fromFile.sepId.toLong())

        val fromStream = file.inputStream().use { WordPieceTokenizer.fromInputStream(it) }
        assertEquals(fromFile.encode("中文检索").tokens, fromStream.encode("中文检索").tokens)

        val crLines = vocabLines().map { "$it\r" }.asSequence()
        val fromSequence = WordPieceTokenizer.fromLines(crLines)
        assertEquals(listOf("[CLS]", "中", "文", "[SEP]"), fromSequence.encode("中文").tokens)
    }
}
