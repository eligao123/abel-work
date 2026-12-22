package org.mobileagent.v2.app.acp

import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.InputStream
import java.net.URI

internal class AgyAcpBridgeSettings private constructor(
    val baseUrl: String,
    val token: String,
    val enabled: Boolean,
    val model: String = "",
) {
    val configured: Boolean get() = baseUrl.isNotEmpty() && token.isNotEmpty()

    fun sameConnection(other: AgyAcpBridgeSettings): Boolean = baseUrl == other.baseUrl && token == other.token

    fun sameConfiguration(other: AgyAcpBridgeSettings): Boolean = sameConnection(other) && model == other.model

    override fun toString() = "AgyAcpBridgeSettings(enabled=$enabled, configured=$configured)"

    companion object {
        val DEFAULT = AgyAcpBridgeSettings("", "", false)
        private val bearer = Regex("[A-Za-z0-9._~+/-]+=*")

        fun create(address: String, credential: String, enabled: Boolean): AgyAcpBridgeSettings =
            create(address, credential, enabled, "")

        fun create(address: String, credential: String, enabled: Boolean, model: String): AgyAcpBridgeSettings {
            val url = address.trim().takeIf(String::isNotEmpty)?.let(::requireEndpoint).orEmpty()
            val token = credential.trim()
            require(token.isEmpty() || (token.length <= 2048 && bearer.matches(token))) { "Bearer Token 格式无效。" }
            require(token.isEmpty() || (!url.contains(token) && URI(url).path?.contains(token) != true)) {
                "桥接地址不能包含凭据。"
            }
            val cleanModel = model.trim()
            require(cleanModel.isEmpty() || (cleanModel.length <= 256 && Regex("[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,255}").matches(cleanModel))) { "ACP 模型 ID 无效。" }
            require(token.isEmpty() || !cleanModel.contains(token)) { "ACP 模型 ID 无效。" }
            require(!enabled || (url.isNotEmpty() && token.isNotEmpty())) { "启用前请填写 HTTPS 地址和 Bearer Token。" }
            return AgyAcpBridgeSettings(url, token, enabled, cleanModel)
        }

        internal fun requireEndpoint(address: String): String {
            val uri = runCatching { URI(address) }.getOrNull()
            require(uri != null && uri.scheme.equals("https", true) && !uri.host.isNullOrEmpty() &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                !uri.rawAuthority.endsWith(':') && (uri.port == -1 || uri.port in 1..65535) && address.length <= 2048 &&
                !uri.path.orEmpty().any(Char::isISOControl)
            ) { "请输入不含用户信息、查询参数或片段的 HTTPS 桥接地址。" }
            return uri.toASCIIString().trimEnd('/')
        }
    }
}

internal enum class AgyAcpFailure(val message: String) {
    HTTP("桥接请求被拒绝，请检查地址和连接设置。"),
    MODEL_CONFIG("ACP 模型配置失败，请检查模型 ID 与桥接端支持情况。"),
    AUTH("桥接认证失败，请检查 Bearer Token。"),
    CONNECTION("无法连接 ACP 桥接，请检查网络和 HTTPS 证书。"),
    PROTOCOL("ACP 桥接响应无效或流式回复提前中断。"),
    REMOTE("ACP 桥接未能完成这次回复。"),
    PERMISSION("只读聊天已结束。桥接请求了权限，Abel 未授权。"),
}

internal class AgyAcpException(val failure: AgyAcpFailure) : Exception(failure.message)

internal sealed interface AgyAcpHealth {
    data class Connected(val allowedDirectories: List<String>) : AgyAcpHealth {
        override fun toString() = "Connected(directoryCount=${allowedDirectories.size})"
    }
    data class Failed(val failure: AgyAcpFailure) : AgyAcpHealth
}

internal sealed interface AgyAcpTurnResult {
    data class Done(val usage: TokenUsageSnapshot?) : AgyAcpTurnResult
    data class Failed(val failure: AgyAcpFailure) : AgyAcpTurnResult
    data object Stopped : AgyAcpTurnResult
}

internal object AgyAcpTurnPresentation {
    const val EMPTY_REPLY = "ACP 桥接已完成本轮，但未返回文本分片。请重试，或新建会话/切换模型后再试。"
    fun replyOrNotice(reply: String): String = reply.ifBlank { EMPTY_REPLY }
}

internal object AgyAcpComposerPolicy {
    fun shouldOverride(
        manualComposer: Boolean,
        duringLiveCall: Boolean,
        activeChat: Boolean,
        text: String,
    ): Boolean = manualComposer && !duringLiveCall && activeChat &&
        text.isNotBlank() && !text.trimStart().startsWith('/')
}

internal object AgyAcpBridgeProtocol {
    private val json = StrictJsonCodec()
    private val sessionSegment = Regex("[A-Za-z0-9_-][A-Za-z0-9._~-]{0,255}")
    private const val MAX_FRAME_CHARS = 128 * 1024

    fun createSessionBody() = StrictJsonCodec.encode(mapOf("profile" to "chat"))

    fun promptBody(text: String) = StrictJsonCodec.encode(mapOf("text" to text))

    fun modelConfigBody(model: String) = StrictJsonCodec.encode(mapOf("configId" to "model", "value" to model))

    fun sessionId(body: Map<String, Any?>): String {
        val sid = (body["sessionId"] ?: body["sid"] ?: body["session_id"]) as? String
        return sid?.takeIf(sessionSegment::matches) ?: throw AgyAcpException(AgyAcpFailure.PROTOCOL)
    }

    fun parseObject(raw: String): Map<String, Any?> = try {
        json.parseObject(raw)
    } catch (_: IllegalArgumentException) {
        throw AgyAcpException(AgyAcpFailure.PROTOCOL)
    }

    fun readStream(input: InputStream, checkActive: () -> Unit, onText: (String) -> Unit): TokenUsageSnapshot? {
        val reader = input.reader(Charsets.UTF_8).buffered()
        val data = StringBuilder()
        var event = ""
        var usage: TokenUsageSnapshot? = null
        var skipLf = false
        var firstChar = true
        val line = StringBuilder()
        while (true) {
            checkActive()
            line.clear()
            while (true) {
                if ((line.length and 1023) == 0) checkActive()
                val next = reader.read()
                if (next < 0) throw AgyAcpException(AgyAcpFailure.PROTOCOL)
                val char = next.toChar()
                if (firstChar) {
                    firstChar = false
                    if (char == '\uFEFF') continue
                }
                if (skipLf) {
                    skipLf = false
                    if (char == '\n') continue
                }
                if (char == '\r' || char == '\n') {
                    skipLf = char == '\r'
                    break
                }
                if (line.length >= MAX_FRAME_CHARS) throw AgyAcpException(AgyAcpFailure.PROTOCOL)
                line.append(char)
            }
            if (line.isEmpty()) {
                checkActive()
                when (event) {
                    "chunk" -> {
                        val content = parseObject(data.toString())["content"] as? Map<*, *>
                        val delta = content?.get("text") as? String
                        if (content?.get("type").let { it == null || it == "text" }) {
                            delta?.takeIf(String::isNotEmpty)?.let(onText)
                        }
                    }
                    "usage" -> {
                        val meta = parseObject(data.toString())["_meta"] as? Map<*, *>
                        val antigravity = meta?.get("antigravity") as? Map<*, *>
                        usage = parseUsage(antigravity?.get("turnUsage")) ?: usage
                    }
                    "done" -> return if (data.isEmpty()) usage else parseUsage(parseObject(data.toString())["usage"]) ?: usage
                    "permission" -> throw AgyAcpException(AgyAcpFailure.PERMISSION)
                    "error" -> throw AgyAcpException(AgyAcpFailure.REMOTE)
                    "update" -> {
                        val update = runCatching { parseObject(data.toString()) }.getOrNull()
                        val content = update?.get("content") as? Map<*, *>
                        val delta = (content?.get("text") ?: update?.get("text") ?: update?.get("delta")) as? String
                        if (delta != null && content?.get("type").let { it == null || it == "text" }) {
                            delta.takeIf(String::isNotEmpty)?.let(onText)
                        }
                    }
                    "ping" -> Unit
                }
                data.clear()
                event = ""
                continue
            }
            val separator = line.indexOf(":")
            val field = if (separator < 0) line.toString() else line.substring(0, separator)
            val start = separator + 1
            val value = if (separator < 0) "" else line.substring(if (line.getOrNull(start) == ' ') start + 1 else start)
            when (field) {
                "event" -> event = value
                "data" -> {
                    if (data.length + value.length >= MAX_FRAME_CHARS) throw AgyAcpException(AgyAcpFailure.PROTOCOL)
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(value)
                }
            }
        }
    }

    private fun parseUsage(raw: Any?): TokenUsageSnapshot? {
        val fields = raw as? Map<*, *> ?: return null
        return TokenUsageSnapshot.fromFields(fields) ?: TokenUsageSnapshot.fromProvider(fields)
            ?: TokenUsageSnapshot.fromFields(mapOf(
                "promptTokens" to (fields["inputTokens"] ?: fields["promptTokenCount"]),
                "completionTokens" to (fields["outputTokens"] ?: fields["outputTokenCount"]),
                "cachedTokens" to (fields["cachedInputTokens"] ?: fields["cachedTokens"]),
            ))
    }
}
