package org.mobileagent.v2.app.remote.tunnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

private val PC_FORBIDDEN_TERMS = listOf(
    "ALPN", "QUIC", "iroh", "JNI", "RPC", "CAS", "daemon", "node_id",
    "preview_token", "client_job_key", "cwd", "argv", "ACK", "offset", "EOF",
    "exit_code", "STREAM_RESET", "BACKEND_NOT_LINKED",
)

class AbelHostJobChatCommandPolicyTest {
    @Test
    fun `isPcDirective matches only exact pc prefix with whitespace or end`() {
        assertTrue(AbelHostJobChatCommandPolicy.isPcDirective("/pc"))
        assertTrue(AbelHostJobChatCommandPolicy.isPcDirective("/pc help"))
        assertTrue(AbelHostJobChatCommandPolicy.isPcDirective("  /pc run --dir /tmp echo hi"))
        assertTrue(AbelHostJobChatCommandPolicy.isPcDirective("/pc\tlist"))
        assertFalse(AbelHostJobChatCommandPolicy.isPcDirective("/pcs"))
        assertFalse(AbelHostJobChatCommandPolicy.isPcDirective("/pcx run"))
        assertFalse(AbelHostJobChatCommandPolicy.isPcDirective("/PC help"))
        assertFalse(AbelHostJobChatCommandPolicy.isPcDirective("普通中文 /pc"))
        assertFalse(AbelHostJobChatCommandPolicy.isPcDirective("/remote 任务"))
        assertFalse(AbelHostJobChatCommandPolicy.isPcDirective(""))
    }

    @Test
    fun `help list and unknown subcommands map to concise chinese decisions`() {
        assertEquals(AbelHostJobChatDecision.Help, AbelHostJobChatCommandPolicy.parse("/pc"))
        assertEquals(AbelHostJobChatDecision.Help, AbelHostJobChatCommandPolicy.parse("/pc help"))
        assertEquals(AbelHostJobChatDecision.OpenTaskList, AbelHostJobChatCommandPolicy.parse("/pc list"))
        assertEquals(AbelHostJobChatDecision.OpenTaskList, AbelHostJobChatCommandPolicy.parse("/pc 状态"))
        assertNull(AbelHostJobChatCommandPolicy.parse("/remote 任务"))
        assertNull(AbelHostJobChatCommandPolicy.parse("普通聊天"))

        val unknown = AbelHostJobChatCommandPolicy.parse("/pc status")
        assertInstanceOf(AbelHostJobChatDecision.Invalid::class.java, unknown)
        assertTrue((unknown as AbelHostJobChatDecision.Invalid).message.contains("/pc run"))
        val extraHelp = AbelHostJobChatCommandPolicy.parse("/pc help me")
        assertInstanceOf(AbelHostJobChatDecision.Invalid::class.java, extraHelp)
    }

    @Test
    fun `run parses defaults title timeout and explicit separator`() {
        val basic = AbelHostJobChatCommandPolicy.parse("/pc run --dir /tmp echo hi")
        val basicPrepare = assertInstanceOf(AbelHostJobChatDecision.Prepare::class.java, basic)
        assertEquals(AbelHostJobCopy.DEFAULT_JOB_NAME, basicPrepare.label)
        assertEquals(listOf("echo", "hi"), basicPrepare.argv)
        assertEquals("/tmp", basicPrepare.cwd)
        assertEquals(AbelHostJobChatCommandPolicy.DEFAULT_TIMEOUT_SEC, basicPrepare.maxRuntimeSec)

        val titled = AbelHostJobChatCommandPolicy.parse(
            "/pc run --dir=/tmp --title 编译依赖与中文日志测试 --timeout=60 cargo test",
        )
        val titledPrepare = assertInstanceOf(AbelHostJobChatDecision.Prepare::class.java, titled)
        assertEquals("编译依赖与中文日志测试", titledPrepare.label)
        assertEquals(60, titledPrepare.maxRuntimeSec)
        assertEquals(listOf("cargo", "test"), titledPrepare.argv)

        val separated = AbelHostJobChatCommandPolicy.parse(
            "/pc run --dir /tmp --timeout 10 -- echo --flag value --dir not-an-option",
        )
        val separatedPrepare = assertInstanceOf(AbelHostJobChatDecision.Prepare::class.java, separated)
        assertEquals(10, separatedPrepare.maxRuntimeSec)
        assertEquals(listOf("echo", "--flag", "value", "--dir", "not-an-option"), separatedPrepare.argv)

        val maxTimeout = AbelHostJobChatCommandPolicy.parse("/pc run --dir /tmp --timeout 86400 true")
        assertEquals(
            86_400,
            assertInstanceOf(AbelHostJobChatDecision.Prepare::class.java, maxTimeout).maxRuntimeSec,
        )
    }

    @Test
    fun `quotes and backslash escapes preserve literal arguments without shell interpretation`() {
        val quoted = AbelHostJobChatCommandPolicy.parse(
            "/pc run --dir \"/home/user/my project\" --title '中文 任务' echo \"hello world\" 'a b' c\\ d",
        )
        val prepare = assertInstanceOf(AbelHostJobChatDecision.Prepare::class.java, quoted)
        assertEquals("/home/user/my project", prepare.cwd)
        assertEquals("中文 任务", prepare.label)
        assertEquals(listOf("echo", "hello world", "a b", "c d"), prepare.argv)

        val escaped = AbelHostJobChatCommandPolicy.parse(
            "/pc run --dir /tmp --title \"含 \\\"引号\\\" 的标题\" printf '%s' a\\ b",
        )
        val escapedPrepare = assertInstanceOf(AbelHostJobChatDecision.Prepare::class.java, escaped)
        assertEquals("含 \"引号\" 的标题", escapedPrepare.label)
        assertEquals(listOf("printf", "%s", "a b"), escapedPrepare.argv)

        val shellLike = AbelHostJobChatCommandPolicy.parse(
            "/pc run --dir /tmp echo \$(touch /tmp/pwn) `id` | cat ; rm -rf /",
        )
        val shellPrepare = assertInstanceOf(AbelHostJobChatDecision.Prepare::class.java, shellLike)
        assertTrue("\$(touch" in shellPrepare.argv)
        assertTrue("/tmp/pwn)" in shellPrepare.argv)
        assertTrue("`id`" in shellPrepare.argv)
        assertTrue("|" in shellPrepare.argv)
        assertTrue(";" in shellPrepare.argv)
        assertTrue("rm" in shellPrepare.argv)
        assertTrue("-rf" in shellPrepare.argv)
    }

    @Test
    fun `invalid run forms are rejected with natural chinese guidance`() {
        fun invalidMessage(text: String): String {
            val decision = AbelHostJobChatCommandPolicy.parse(text)
            assertInstanceOf(AbelHostJobChatDecision.Invalid::class.java, decision)
            return (decision as AbelHostJobChatDecision.Invalid).message
        }
        assertTrue(invalidMessage("/pc run --title 测试 echo hi").contains("--dir"))
        assertTrue(invalidMessage("/pc run --dir").contains("--dir"))
        assertTrue(invalidMessage("/pc run --dir /tmp").contains("命令"))
        assertTrue(invalidMessage("/pc run --dir /tmp --timeout 9 echo hi").contains("10"))
        assertTrue(invalidMessage("/pc run --dir /tmp --timeout 86401 echo hi").contains("86400"))
        assertTrue(invalidMessage("/pc run --dir /tmp --timeout abc echo hi").contains("整数"))
        assertTrue(invalidMessage("/pc run --dir /tmp --unknown echo hi").contains("选项"))
        assertTrue(invalidMessage("/pc run --dir /tmp echo \"unterminated").contains("引号"))
        assertTrue(invalidMessage("/pc run --dir /tmp echo trailing\\").contains("转义"))
        assertTrue(invalidMessage("/pc run --dir /tmp --title --timeout 30 echo hi").contains("--title"))
    }

    @Test
    fun `all new user-facing copy contains zero internal terms`() {
        val texts = mutableListOf<String>()
        fun collectStrings(target: Any) {
            target.javaClass.declaredFields.forEach { field ->
                field.isAccessible = true
                val value = runCatching { field.get(target) }.getOrNull()
                if (value is String && value.isNotBlank()) texts += value
            }
        }
        collectStrings(AbelHostJobChatCommandPolicy)
        collectStrings(AbelHostJobCapsuleCopy)
        collectStrings(AbelChatHostJobCardCopy)
        texts += AbelHostJobChatCommandPolicy.helpText()
        listOf(
            "/pc run",
            "/pc run --dir /tmp",
            "/pc run --title x echo hi",
            "/pc run --dir /tmp --timeout 1 echo hi",
            "/pc run --dir /tmp --timeout nope echo hi",
            "/pc run --dir /tmp --unknown echo hi",
            "/pc run --dir /tmp echo \"oops",
            "/pc help extra",
            "/pc list extra",
            "/pc bogus",
        ).forEach { command ->
            val decision = AbelHostJobChatCommandPolicy.parse(command)
            if (decision is AbelHostJobChatDecision.Invalid) texts += decision.message
        }
        val checked = texts.filter { it.any { ch -> ch.code in 0x4E00..0x9FFF } }
        assertTrue(checked.isNotEmpty())
        for (text in checked) {
            for (term in PC_FORBIDDEN_TERMS) {
                assertFalse(
                    text.contains(term, ignoreCase = true),
                    "copy leaked $term: $text",
                )
            }
        }
    }

    @Test
    fun `new main sources keep chinese user copy free of internal terms`() {
        val root = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app/remote/tunnel"),
            File("app/src/main/kotlin/org/mobileagent/v2/app/remote/tunnel"),
        ).first(File::isDirectory)
        val files = listOf(
            "AbelHostJobChatCommandPolicy.kt",
            "AbelHostJobCapsuleView.kt",
            "AbelChatHostJobCardView.kt",
        ).map { File(root, it) }
        val literalRegex = Regex(""""((?:\\.|[^"\\])*)"""")
        files.forEach { file ->
            assertTrue(file.isFile, "missing ${file.path}")
            literalRegex.findAll(file.readText())
                .map { it.groupValues[1] }
                .filter { literal -> literal.any { ch -> ch.code in 0x4E00..0x9FFF } }
                .forEach { literal ->
                    for (term in PC_FORBIDDEN_TERMS) {
                        assertFalse(
                            literal.contains(term, ignoreCase = true),
                            "${file.name} leaked $term: $literal",
                        )
                    }
                }
        }
    }
}
