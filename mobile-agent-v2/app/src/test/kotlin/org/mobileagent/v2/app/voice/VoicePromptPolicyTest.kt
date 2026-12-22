package org.mobileagent.v2.app.voice

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mobileagent.v2.app.voice.VoicePromptPolicy.Kind

class VoicePromptPolicyTest {
    @Test
    fun clarificationReceiptAndBlockerHaveHardLimits() {
        val limits = mapOf(Kind.CLARIFY to 25, Kind.START_ACK to 10, Kind.BLOCKER to 38, Kind.RETRY to 15)
        for ((kind, limit) in limits) {
            val exactly = "字".repeat(limit)
            assertEquals(exactly, VoicePromptPolicy.text(kind, exactly))
            assertTrue(checkNotNull(VoicePromptPolicy.text(kind, exactly + "字")).length <= limit)
        }
        assertEquals("好，去美团看瑞幸", VoicePromptPolicy.text(Kind.START_ACK, "好，去美团看瑞幸"))
        assertEquals("美式还是拿铁？", VoicePromptPolicy.text(Kind.CLARIFY, options = listOf("美式", "拿铁", "摩卡")))
        val fallback = VoicePromptPolicy.text(Kind.CLARIFY, options = listOf("非常长的店铺名".repeat(5), "拿铁"))
        assertEquals("你在屏幕上点一下吧", fallback)
        assertTrue(checkNotNull(fallback).length <= 15)
        assertEquals("没听清，你想选哪个？", VoicePromptPolicy.text(Kind.RETRY))
        assertEquals("这步卡住了，你看下屏幕", VoicePromptPolicy.text(Kind.BLOCKER))
    }

    @Test
    fun clarificationKeepsExistingQuestionsAndUsesNaturalWordingForMissingChoices() {
        val options = listOf("美式", "拿铁", "摩卡")
        for (question in listOf("喝咖啡还是喝茶？", "咖啡或者茶？", "你想选哪个？", "你想要哪一个？", "美式、拿铁，你想喝什么？")) {
            assertEquals(question, VoicePromptPolicy.clarificationDisplayText(question, options))
            assertEquals(question, VoicePromptPolicy.text(Kind.CLARIFY, question, options))
        }
        assertEquals("想喝什么？ 美式还是拿铁？",
            VoicePromptPolicy.clarificationDisplayText("想喝什么？", options.take(2)))
        assertEquals("美式还是拿铁？", VoicePromptPolicy.text(Kind.CLARIFY, "想喝什么？", options))
    }

    @Test
    fun routineEventsAndCompleteListsAreSilent() {
        assertNull(VoicePromptPolicy.text(Kind.PROGRESS, "执行第一步"))
        assertNull(VoicePromptPolicy.text(Kind.LIST, "完整结果"))
        for (text in listOf(
            "正在向下滑屏", "向下滑动屏幕", "页面正在加载", "正在规划后面的操作",
            "查询结果如下\n1. 中杯美式\n2. 奶茶\n3. 拿铁\n4. 盖饭",
            "完整列表：美式、拿铁、摩卡、奶茶",
            "本地目录已索引 12 个应用（如：美团、地图、相机）",
            "找到了 1、盖饭 2、奶茶 3、拿铁 4、面条",
        )) {
            assertNull(VoicePromptPolicy.text(Kind.REPLY, text), text)
        }
        assertEquals("试试美式或拿铁。", VoicePromptPolicy.text(Kind.REPLY, "试试美式或拿铁。"))
    }

    @Test
    fun regexLiteralsEscapeBracesAndBracketsForIcu() {
        val path = "src/main/kotlin/org/mobileagent/v2/app/voice/VoicePromptPolicy.kt"
        val source = sequenceOf(File(path), File("app", path)).first(File::isFile).readText()
        val tripleQuote = "\"\"\""
        val rawString = "$tripleQuote((?:(?!$tripleQuote).)*)$tripleQuote"
        val rawLiteral = Regex(rawString, RegexOption.DOT_MATCHES_ALL)
        val patternArgument = Regex(
            """($rawString(?:\s*\+\s*$rawString)*)\s*[,)]""",
            RegexOption.DOT_MATCHES_ALL,
        )
        val calls = Regex("""\bRegex\s*\(\s*""").findAll(source).toList()
        assertTrue(calls.isNotEmpty(), "Expected Regex calls in VoicePromptPolicy.kt")

        // Consume escapes, Unicode properties and quantifiers before checking bracket tokens.
        val tokens = Regex(
            """\\(?:[pP]\{[^\{\}]+\}|.)|\{[0-9]+(?:,[0-9]*)?\}|[\{\}\[\]]""",
            RegexOption.DOT_MATCHES_ALL,
        )
        for (call in calls) {
            val argument = checkNotNull(patternArgument.matchAt(source, call.range.last + 1)) {
                "Expected a raw string regex at source offset ${call.range.first}"
            }.groupValues[1]
            val pattern = rawLiteral.findAll(argument).joinToString("") { it.groupValues[1] }

            var classDepth = 0
            for (token in tokens.findAll(pattern)) {
                when (val char = token.value.first()) {
                    '[' -> classDepth++
                    ']' -> {
                        assertTrue(classDepth > 0) { "Unescaped ] at ${token.range.first} in $pattern" }
                        classDepth--
                    }
                    '{', '}' -> assertTrue(classDepth == 0 && token.value.length > 1) {
                        "Unescaped $char at ${token.range.first} in $pattern"
                    }
                }
            }
            assertEquals(0, classDepth, "Unclosed character class in $pattern")
        }
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "java.lang.IllegalStateException: raw message",
        "java.net.SocketTimeoutException\n\tat mars.Agent.open(Agent.kt:42)",
        "StackTrace\nCaused by: unexpected state",
        "502 Bad Gateway",
        "请求失败，HTTP/1.1 503",
        "HTTP 状态码：429",
        "接口返回 500",
        """服务错误 {"type":"unavailable","detail":"internal"}""",
        """["some", "values"]""",
        "服务错误 { }",
        "服务返回 [ ]",
        "请访问 https://example.net/path",
        "打开https://localhost:8080",
        "遇到NullPointerException异常",
        "打开 www.example.cn",
        "应用错误 NET_CONNECT_FAILED",
    ])
    fun technicalDetailsNeverReachAnySpeechCategory(raw: String) {
        for (kind in listOf(Kind.CLARIFY, Kind.START_ACK, Kind.BLOCKER, Kind.RETRY, Kind.REPLY)) {
            val speech = checkNotNull(VoicePromptPolicy.text(kind, raw))
            assertFalse(speech.contains(raw), kind.name)
            assertTrue(speech.all { it in '一'..'龥' || it in "，。" }, speech)
        }
    }

    @Test
    fun regularReplyUsesAWholeShortSentence() {
        val first = "今天适合散步。"
        assertEquals(first, VoicePromptPolicy.text(Kind.REPLY, first + "很长的附加说明".repeat(25)))
        val longUnpunctuated = "很长的附加说明".repeat(25)
        val spoken = checkNotNull(VoicePromptPolicy.text(Kind.REPLY, longUnpunctuated))
        assertTrue(spoken.length in 60..130, "length=${spoken.length}")
        assertFalse(spoken.contains("请看屏幕"))
    }

    @Test
    fun longUnpunctuatedAndMultiParagraphRepliesStayWithinTheSpokenBudgetWithoutReadScreen() {
        val hundred = "这是一段没有句号但仍然包含所有关键信息的说明文字".repeat(4)
        assertTrue(hundred.length in 60..130)
        assertEquals(hundred, VoicePromptPolicy.text(Kind.REPLY, hundred))
        assertEquals(hundred, VoicePromptPolicy.readAloud(hundred))

        val multi = "第一段先说明核心结论和背景信息".repeat(5) + "\n" + "第二段补充具体做法和注意事项".repeat(6)
        val spoken = checkNotNull(VoicePromptPolicy.readAloud(multi))
        assertTrue(spoken.length in 60..130, "length=${spoken.length}")
        assertFalse(spoken.contains("请看屏幕"))
        assertTrue(spoken.startsWith("第一段"))
    }

    @Test
    fun normalLengthBlockersAreReadDirectlyInsteadOfCheckScreen() {
        val blocker = "系统没有拿到必要权限，请先在设置里打开后再继续"
        assertTrue(blocker.length in 17..35, "length=${blocker.length}")
        assertEquals(blocker, VoicePromptPolicy.text(Kind.BLOCKER, blocker))
        assertFalse(VoicePromptPolicy.text(Kind.BLOCKER, blocker)!!.contains("屏幕"))
        assertNull(VoicePromptPolicy.text(Kind.REPLY, "正在向下滑屏"))
    }

    @Test
    fun lightMarkdownEmphasisAndRegularBulletsAreNotMutedOrReplacedByReadScreen() {
        val reply = "**结论**：可以按下面三个要点考虑：\n- 第一项要点\n- 第二项要点\n- 第三项要点"
        val direct = checkNotNull(VoicePromptPolicy.text(Kind.REPLY, reply))
        assertFalse(direct.contains("**"), direct)
        assertFalse(direct.contains("- "), direct)
        assertTrue(direct.contains("第一项要点"), direct)
        val spoken = checkNotNull(VoicePromptPolicy.readAloud(reply))
        assertFalse(spoken.contains("请看屏幕"), spoken)
        assertFalse(spoken.contains("**"), spoken)
        assertEquals("这步卡住了，你看下屏幕", VoicePromptPolicy.readAloud("请求失败，HTTP 503"))
        assertEquals("详细内容请看屏幕", VoicePromptPolicy.readAloud("```\nval secret = 1\n```"))
        assertNull(VoicePromptPolicy.text(Kind.REPLY, "正在加载页面"))
    }

    @Test
    fun readAloudCleansMarkdownListsTablesAndCodeBlocks() {
        val listReply = "**整理结果**：\n- 第一项要点\n- 第二项要点\n- 第三项要点"
        val directList = checkNotNull(VoicePromptPolicy.text(Kind.REPLY, listReply))
        assertTrue(directList.contains("第一项要点"), directList)
        assertFalse(directList.contains("**"), directList)
        assertFalse(directList.contains("- "), directList)
        val spokenList = checkNotNull(VoicePromptPolicy.readAloud(listReply))
        assertTrue(spokenList.contains("第一项要点"), spokenList)
        assertFalse(spokenList.contains("- "), spokenList)
        assertFalse(spokenList.contains("**"), spokenList)

        val tableReply = "## 对比\n| 方案 | 说明 |\n| --- | --- |\n| A | **稳妥** |\n| B | `快速` |"
        val spokenTable = checkNotNull(VoicePromptPolicy.readAloud(tableReply))
        assertTrue(spokenTable.contains("方案") && spokenTable.contains("稳妥"), spokenTable)
        assertFalse(spokenTable.contains("|"), spokenTable)
        assertFalse(spokenTable.contains("#"), spokenTable)

        val codeReply = "先看下面代码：\n```kotlin\nval secret = 1\nprintln(secret)\n```\n这段代码会输出结果。"
        val spokenCode = checkNotNull(VoicePromptPolicy.readAloud(codeReply))
        assertTrue(spokenCode.contains("这段代码会输出结果"), spokenCode)
        assertFalse(spokenCode.contains("secret"), spokenCode)

        val codeOnly = "```\nval secret = 1\n```"
        assertFalse(VoicePromptPolicy.readAloud(codeOnly).isNullOrBlank())
        assertNull(VoicePromptPolicy.readAloud("   "))
        assertEquals(
            "这步卡住了，你看下屏幕",
            VoicePromptPolicy.readAloud("请求失败，HTTP 503，详情 https://example.net/error"),
        )
    }
}
