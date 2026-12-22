package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.ByteArrayInputStream

class StreamingChatRequestTest {
    @Test
    fun reasoningContentAndReasoningDeltasArePublishedAlongsideContentAndToolCalls() {
        val reasoningContent = mutableListOf<String>()
        val text = mutableListOf<String>()
        var firstDelta = 0
        val request = StreamingChatRequest(
            """{"model":"m","messages":[],"reasoning_effort":"high"}""",
            onFirstDelta = { firstDelta++ },
            onTextDelta = text::add,
            onReasoningDelta = reasoningContent::add,
        )
        val sse = """
            data: {"choices":[{"delta":{"reasoning_content":"先检查"}}],"usage":null}

            data: {"choices":[{"delta":{"reasoning":"状态，","content":"执行"}}],"usage":null}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"read_file","arguments":"{\"path\":"}}]}}],"usage":null}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"a.py\"}"}}]},"finish_reason":"tool_calls"}],"usage":null}

            data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}

            data: [DONE]
        """.trimIndent()

        val envelope = request.read(ByteArrayInputStream(sse.toByteArray()))

        assertEquals(1, firstDelta)
        assertEquals(listOf("先检查", "状态，"), reasoningContent)
        assertEquals(listOf("执行"), text)
        val root = StrictJsonCodec().parseObject(envelope)
        val message = ((root["choices"] as List<*>).single() as Map<*, *>)["message"] as Map<*, *>
        assertEquals("执行", message["content"])
        assertEquals("先检查状态，", message["reasoning_content"])
        val call = (message["tool_calls"] as List<*>).single() as Map<*, *>
        assertEquals("read_file", (call["function"] as Map<*, *>)["name"])
        assertEquals("{\"path\":\"a.py\"}", (call["function"] as Map<*, *>)["arguments"])
        assertEquals(15, ((root["usage"] as Map<*, *>)["total_tokens"] as StrictJsonCodec.JsonNumber).asIntOrNull())
    }

    @Test
    fun removingReasoningEffortRebuildsTheStreamingBodyWithoutThatField() {
        val request = StreamingChatRequest(
            """{"model":"m","messages":[],"reasoning_effort":"medium","stream":false}""",
        )
        assertTrue(request.body(includeUsage = true).toString(Charsets.UTF_8).contains("reasoning_effort"))
        request.removeExtension("reasoning_effort")
        val body = request.body(includeUsage = false).toString(Charsets.UTF_8)
        assertFalse(body.contains("reasoning_effort"))
        assertTrue(body.contains("\"stream\":true"))
    }
}
