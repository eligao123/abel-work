package org.mobileagent.v2.app

import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.app.cloud.CanonicalJsonSerializer
import java.io.InputStream
import java.io.InputStreamReader
import java.io.PushbackInputStream
import java.net.SocketTimeoutException
import java.util.Locale

internal data class StreamReadResult(val rawJson: String, val usedSse: Boolean, val ttftNanos: Long?)

/** Converts a bounded chat SSE stream into the existing completion envelope. */
internal class StreamingChatRequest(
    raw: String,
    val hasImage: Boolean = false,
    private val onFirstDelta: (() -> Unit)? = null,
    private val isCancelled: () -> Boolean = { false },
    private val onTextDelta: (String) -> Unit = {},
    private val onReasoningDelta: (String) -> Unit = {},
) {
    private val json = StrictJsonCodec()
    private val fields = json.parseObject(raw).toMutableMap()
    private var streamOptionsRejected = false
    var publishedText = false
        private set

    fun body(includeUsage: Boolean): ByteArray = CanonicalJsonSerializer.encode(
        fields + buildMap<String, Any> {
            put("stream", true)
            if (includeUsage && !streamOptionsRejected) put("stream_options", mapOf("include_usage" to true))
        },
    ).toByteArray(Charsets.UTF_8)

    fun removeExtension(field: String) {
        when (field) {
            "stream_options" -> { fields.remove("stream_options"); streamOptionsRejected = true }
            "prompt_cache_key" -> fields.remove("prompt_cache_key")
            "response_format" -> fields.remove("response_format")
            "reasoning_effort" -> fields.remove("reasoning_effort")
            "enable_search", "web_search_options", "google" -> fields.remove(field)
            "cache_control" -> removeNestedField(fields, field)
        }
    }

    private fun removeNestedField(value: Any?, key: String) {
        when (value) {
            is MutableMap<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                val map = value as MutableMap<String, Any?>
                map.remove(key)
                map.values.forEach { removeNestedField(it, key) }
            }
            is List<*> -> value.forEach { removeNestedField(it, key) }
        }
    }

    fun read(input: InputStream): String = readSse(input, { System.nanoTime() }, System.nanoTime()).rawJson

    fun readAutoDetect(
        input: InputStream,
        contentType: String?,
        clockNanos: () -> Long,
        startNanos: Long,
        readFallbackJson: (InputStream) -> String,
    ): StreamReadResult {
        if (contentType?.trim()?.startsWith("text/event-stream", true) == true) {
            return readSse(input, clockNanos, startNanos)
        }
        val pushed = PushbackInputStream(input, 64)
        val peek = ByteArray(64)
        var count = 0
        while (count < peek.size) {
            val next = pushed.read()
            if (next < 0) break
            peek[count++] = next.toByte()
            if (next.toChar() == '\n' || (count >= 12 && peek.take(count).toByteArray().toString(Charsets.UTF_8).trimStart().startsWith("{"))) break
        }
        val prefix = peek.copyOf(count).toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        pushed.unread(peek, 0, count)
        val sse = prefix.startsWith("data:") || prefix.startsWith("event:") || prefix.startsWith(":")
        if (sse) return readSse(pushed, clockNanos, startNanos)
        return StreamReadResult(readFallbackJson(pushed), false, null)
    }

    private fun readSse(input: InputStream, clockNanos: () -> Long, startNanos: Long): StreamReadResult {
        val text = StringBuilder()
        val reasoning = StringBuilder()
        val data = StringBuilder()
        val toolCalls = sortedMapOf<Int, MutableMap<String, Any?>>()
        var usage: Any? = null
        var finish: String? = null
        var refused = false
        var done = false
        var ttft: Long? = null
        var firstDelta = false

        fun notifyFirst() {
            if (!firstDelta) {
                firstDelta = true
                ttft = (clockNanos() - startNanos).coerceAtLeast(0L)
                onFirstDelta?.invoke()
            }
        }

        fun acceptEvent(): Boolean {
            if (data.isEmpty()) return false
            val event = data.toString()
            data.clear()
            if (event == "[DONE]") { done = true; return true }
            val frame = json.parseObject(event)
            frame["error"]?.let { error ->
                if (hasImage && unsupportedImage(StrictJsonCodec.encode(error))) throw ChatImageUnsupported()
                throw IllegalArgumentException("cloud chat stream failed")
            }
            if (frame["usage"] != null) usage = frame["usage"]
            val choice = (frame["choices"] as? List<*>)?.firstOrNull() as? Map<*, *> ?: return false
            (choice["finish_reason"] as? String)?.let { finish = it }
            val delta = choice["delta"] as? Map<*, *> ?: return false
            if (delta["refusal"] != null || delta["function_call"] != null) refused = true
            val reasoningDelta = (delta["reasoning_content"] as? String)?.takeIf(String::isNotEmpty)
                ?: (delta["reasoning"] as? String)?.takeIf(String::isNotEmpty)
            reasoningDelta?.let {
                notifyFirst()
                reasoning.append(it)
                publishedText = true
                onReasoningDelta(it)
            }
            (delta["content"] as? String)?.takeIf(String::isNotEmpty)?.let {
                notifyFirst()
                text.append(it)
                publishedText = true
                onTextDelta(it)
            }
            (delta["tool_calls"] as? List<*>)?.forEach { item ->
                val part = item as? Map<*, *> ?: return@forEach
                val index = part["index"]?.toString()?.toIntOrNull() ?: 0
                val assembled = toolCalls.getOrPut(index) { linkedMapOf("index" to index, "function" to linkedMapOf<String, Any?>()) }
                (part["id"] as? String)?.let { assembled["id"] = (assembled["id"] as? String).orEmpty() + it }
                (part["type"] as? String)?.let { assembled["type"] = it }
                val function = part["function"] as? Map<*, *>
                if (function != null) {
                    @Suppress("UNCHECKED_CAST")
                    val target = assembled["function"] as MutableMap<String, Any?>
                    (function["name"] as? String)?.let { target["name"] = (target["name"] as? String).orEmpty() + it }
                    (function["arguments"] as? String)?.let { target["arguments"] = (target["arguments"] as? String).orEmpty() + it }
                }
                notifyFirst()
                publishedText = true
            }
            return false
        }

        val reader = InputStreamReader(input, Charsets.UTF_8).buffered()
        while (true) {
            if (isCancelled()) throw SocketTimeoutException("cloud request stopped")
            val line = reader.readLine() ?: break
            if (line.isEmpty()) {
                if (acceptEvent()) break
            } else if (line.startsWith("data:")) {
                if (data.isNotEmpty()) data.append('\n')
                data.append(line.drop(5).removePrefix(" "))
            }
        }
        if (!done) {
            acceptEvent()
        } else {
            // Drain chunked EOF terminator / trailing blank lines so HttpURLConnection can keep-alive.
            var drained = 0
            while (!isCancelled() && drained < 8) {
                reader.readLine() ?: break
                drained++
            }
        }
        if (isCancelled()) throw SocketTimeoutException("cloud request stopped")
        val resultFinish = finish ?: "incomplete"
        val message = linkedMapOf<String, Any?>("role" to "assistant", "content" to text.toString(), "refusal" to if (refused) true else null)
        if (reasoning.isNotEmpty()) message["reasoning_content"] = reasoning.toString()
        if (toolCalls.isNotEmpty()) message["tool_calls"] = toolCalls.values.toList()
        return StreamReadResult(
            StrictJsonCodec.encode(mapOf("usage" to usage, "choices" to listOf(mapOf("finish_reason" to resultFinish, "message" to message)))),
            true,
            ttft,
        )
    }

    companion object {
        fun unsupportedImage(errorBody: String): Boolean {
            val text = errorBody.lowercase(Locale.ROOT)
            return listOf("image", "vision", "multimodal", "图片", "图像").any(text::contains) &&
                listOf("unsupported", "not support", "only supported by", "not allowed", "only supports text", "text only", "text-only", "不支持", "仅支持文本").any(text::contains)
        }

        fun unsupportedUsageOption(errorBody: String): Boolean {
            val text = errorBody.lowercase(Locale.ROOT)
            return ("stream_options" in text || "include_usage" in text) &&
                listOf("unsupported", "not supported", "unknown", "unrecognized", "unexpected", "not allowed", "invalid", "extra_forbidden", "extra inputs", "不支持", "未知").any(text::contains)
        }
    }
}
