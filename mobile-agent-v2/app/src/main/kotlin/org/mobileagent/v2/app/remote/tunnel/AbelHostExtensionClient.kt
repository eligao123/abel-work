package org.mobileagent.v2.app.remote.tunnel

import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Pure-Kotlin JSON object alias: keeps local JVM tests free of Android's stubbed org.json. */
internal typealias JSONObject = Map<String, Any?>

internal const val ABEL_DESKTOP_EYE_MAX_RAW_IMAGE_BYTES = 42 * 1024
internal const val ABEL_DESKTOP_EYE_REDACTED_TITLE = "[REDACTED_SENSITIVE_WINDOW]"

internal data class AbelExtensionPreview(
    val previewToken: String,
    val action: String,
    val argsSha256: String,
    val expiresAtMs: Long,
    val effectTier: EffectTier = EffectTier.GATED,
) {
    companion object {
        internal fun fromJsonObject(obj: Map<String, Any?>): AbelExtensionPreview {
            val token = (obj["preview_token"] as? String)?.trim().orEmpty()
            if (token.isEmpty()) throw IllegalArgumentException("missing preview_token")
            val action = (obj["action"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: AbelTunnelProtocol.TOOL_EXT_INVOKE
            val argsSha256 = (obj["args_sha256"] as? String)?.trim().orEmpty()
            val expiresAtMs = extensionLong(obj["expires_at_ms"])
                ?: throw IllegalArgumentException("missing expires_at_ms")
            val tier = EffectTier.fromWire(obj["effect_tier"] as? String) ?: EffectTier.GATED
            return AbelExtensionPreview(
                previewToken = token,
                action = action,
                argsSha256 = argsSha256,
                expiresAtMs = expiresAtMs,
                effectTier = tier,
            )
        }
    }
}

internal data class AbelExtensionInvokeResult(
    val ok: Boolean,
    val extId: String,
    val version: String,
    val exitCode: Int,
    val output: Map<String, Any?>,
    val stderrTruncated: Boolean = false,
) {
    companion object {
        internal fun fromJsonObject(obj: Map<String, Any?>): AbelExtensionInvokeResult {
            val ok = obj["ok"] as? Boolean ?: throw IllegalArgumentException("missing ok")
            val extId = (obj["ext_id"] as? String)?.trim().orEmpty()
            if (extId.isEmpty()) throw IllegalArgumentException("missing ext_id")
            val output = extensionObject(obj["output"]) ?: throw IllegalArgumentException("missing output")
            return AbelExtensionInvokeResult(
                ok = ok,
                extId = extId,
                version = (obj["version"] as? String).orEmpty(),
                exitCode = extensionInt(obj["exit_code"]) ?: 0,
                output = output,
                stderrTruncated = obj["stderr_truncated"] as? Boolean ?: false,
            )
        }
    }
}

internal data class DesktopEyeWindowSummary(
    val appName: String,
    val appClass: String,
    val title: String,
    val sensitive: Boolean,
    val captureAllowed: Boolean,
    val redactedReason: String?,
)

internal sealed interface DesktopEyeObservation {
    data class Summary(
        val backend: String,
        val activeWindow: DesktopEyeWindowSummary,
        val windowCount: Int,
        val sensitiveWindowCount: Int,
    ) : DesktopEyeObservation

    data class Capture(
        val backend: String,
        val mimeType: String,
        val width: Int,
        val height: Int,
        val byteLen: Int,
        val sha256: String,
        val imageBytes: ByteArray,
        val windowTitle: String,
    ) : DesktopEyeObservation {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Capture) return false
            return backend == other.backend &&
                mimeType == other.mimeType &&
                width == other.width &&
                height == other.height &&
                byteLen == other.byteLen &&
                sha256 == other.sha256 &&
                windowTitle == other.windowTitle &&
                imageBytes.contentEquals(other.imageBytes)
        }

        override fun hashCode(): Int {
            var result = backend.hashCode()
            result = 31 * result + mimeType.hashCode()
            result = 31 * result + width
            result = 31 * result + height
            result = 31 * result + byteLen
            result = 31 * result + sha256.hashCode()
            result = 31 * result + windowTitle.hashCode()
            result = 31 * result + imageBytes.contentHashCode()
            return result
        }
    }

    data class Denied(
        val errorCode: String,
        val deniedReason: String,
        val appName: String,
        val redactedTitle: String,
    ) : DesktopEyeObservation

    data class Unavailable(
        val errorCode: String,
        val message: String,
        val detectedSession: String,
    ) : DesktopEyeObservation

    data class Error(
        val errorCode: String,
        val message: String,
    ) : DesktopEyeObservation
}

/**
 * Strongly typed `ext.*` RPC client. All host-facing JSON field names mirror
 * abel-hostd/src/rpc.rs and abel-hostd/src/ext.rs byte-for-byte.
 */
internal class AbelHostExtensionClient(
    private val tunnelClient: AbelTunnelClient,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val requestIdPrefix: String = "abel-ext",
) {
    private val requestSequence = AtomicLong(0L)

    fun listExtensions(hostNodeId: String): List<AbelHostExtensionSummary> {
        val host = requireHost(hostNodeId)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_EXT_LIST,
        )
        val payload = requireOkPayload(response)
        val raw = payload["extensions"] as? List<*>
            ?: throw invalidRequest("扩展列表响应格式无效")
        return raw.mapNotNull { parseAbelHostExtensionSummaryMap(it as? Map<*, *>) }
    }

    fun previewExtensionInvoke(
        hostNodeId: String,
        extId: String,
        input: JSONObject,
    ): AbelExtensionPreview {
        val host = requireHost(hostNodeId)
        val id = requireExtId(extId)
        val args = linkedMapOf<String, Any?>(
            "action" to AbelTunnelProtocol.TOOL_EXT_INVOKE,
            "ext_id" to id,
            "input" to input,
        )
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.DRY_RUN,
            toolId = AbelTunnelProtocol.TOOL_EXT_PREVIEW,
            args = args,
        )
        val payload = requireOkPayload(response)
        return parsePayload("扩展预览响应格式无效") {
            AbelExtensionPreview.fromJsonObject(payload)
        }
    }

    fun invokeExtension(
        hostNodeId: String,
        extId: String,
        input: JSONObject,
        previewToken: String?,
        effectTier: EffectTier = EffectTier.GATED,
    ): AbelExtensionInvokeResult {
        val host = requireHost(hostNodeId)
        val id = requireExtId(extId)
        val token = previewToken?.trim().orEmpty()
        if (effectTier == EffectTier.GATED && token.isEmpty()) {
            throw AbelTunnelException(
                AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED,
                extensionFriendlyMessage(AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED),
            )
        }
        val args = linkedMapOf<String, Any?>(
            "ext_id" to id,
            "input" to input,
        )
        val response = callRpc(
            hostNodeId = host,
            effectTier = effectTier,
            toolId = AbelTunnelProtocol.TOOL_EXT_INVOKE,
            args = args,
            previewToken = token.takeIf { it.isNotEmpty() },
        )
        val payload = requireOkPayload(response)
        val result = parsePayload("扩展执行响应格式无效") {
            AbelExtensionInvokeResult.fromJsonObject(payload)
        }
        if (result.extId != id) throw invalidRequest("扩展执行响应格式无效")
        return result
    }

    fun previewDesktopEyeInvoke(hostNodeId: String, input: JSONObject): AbelExtensionPreview =
        previewExtensionInvoke(hostNodeId, AbelTunnelProtocol.EXT_ID_DESKTOP_EYE, input)

    fun invokeDesktopEye(
        hostNodeId: String,
        input: JSONObject,
        previewToken: String?,
        effectTier: EffectTier = EffectTier.GATED,
    ): AbelExtensionInvokeResult = invokeExtension(
        hostNodeId = hostNodeId,
        extId = AbelTunnelProtocol.EXT_ID_DESKTOP_EYE,
        input = input,
        previewToken = previewToken,
        effectTier = effectTier,
    )

    private fun callRpc(
        hostNodeId: String,
        effectTier: EffectTier,
        toolId: String,
        args: Map<String, Any?> = emptyMap(),
        previewToken: String? = null,
    ): AbelRpcResponse {
        selectHost(hostNodeId)
        return tunnelClient.call(
            AbelRpcRequest(
                requestId = nextRequestId(effectTier.wire),
                effectTier = effectTier,
                toolId = toolId,
                args = canonicalArgs(args),
                previewToken = previewToken,
            ),
        )
    }

    private fun canonicalArgs(args: Map<String, Any?>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        args.forEach { (key, value) -> out[key] = canonicalValue(value) }
        return out
    }

    private fun canonicalValue(value: Any?): Any? = when (value) {
        null, is Boolean, is String -> value
        is Number -> value
        is Map<*, *> -> {
            val out = LinkedHashMap<String, Any?>()
            value.forEach { (key, item) ->
                val stringKey = key as? String ?: throw invalidRequest("扩展参数格式无效")
                out[stringKey] = canonicalValue(item)
            }
            out
        }
        is Iterable<*> -> value.map { canonicalValue(it) }
        is Array<*> -> value.map { canonicalValue(it) }
        else -> throw invalidRequest("扩展参数格式无效")
    }

    private fun selectHost(hostNodeId: String) {
        if (tunnelClient.activeHostNodeId() != hostNodeId) {
            tunnelClient.connectPairedHost(hostNodeId)
        }
    }

    private fun requireHost(hostNodeId: String): String {
        val host = hostNodeId.trim()
        if (host.isEmpty()) throw invalidRequest("请先连接已配对的电脑主机。")
        return host
    }

    private fun requireExtId(extId: String): String {
        val id = extId.trim()
        if (id.isEmpty()) throw invalidRequest("扩展标识不能为空。")
        return id
    }

    private fun isOk(response: AbelRpcResponse): Boolean =
        response.ok && response.status == AbelRpcStatus.OK

    private fun errorCodeOf(response: AbelRpcResponse): String {
        val raw = response.errorCode?.trim()
        if (!raw.isNullOrEmpty()) return raw
        return when (response.status) {
            AbelRpcStatus.CANCELLED -> AbelTunnelErrors.CANCELLED
            AbelRpcStatus.ESTOP_TRIGGERED -> AbelTunnelErrors.ESTOP_TRIGGERED
            else -> AbelTunnelErrors.INVALID_REQUEST
        }
    }

    private fun requireOkPayload(response: AbelRpcResponse): Map<String, Any?> {
        if (!isOk(response)) {
            val code = errorCodeOf(response)
            throw AbelTunnelException(code, extensionFriendlyMessage(code))
        }
        return response.payloadObject() ?: throw invalidRequest("扩展响应载荷格式无效")
    }

    private fun invalidRequest(message: String): AbelTunnelException =
        AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, message)

    private inline fun <T> parsePayload(invalidMessage: String, block: () -> T): T = try {
        block()
    } catch (e: AbelTunnelException) {
        throw e
    } catch (_: Exception) {
        throw invalidRequest(invalidMessage)
    }

    private fun nextRequestId(operation: String): String =
        "$requestIdPrefix-$operation-${requestSequence.incrementAndGet()}"

    companion object {
        internal fun parseDesktopEyeOutput(output: JSONObject): DesktopEyeObservation =
            parseDesktopEyeOutputInternal(output)

        internal fun supportsDesktopEye(manifest: AbelHostManifestSnapshot?): Boolean =
            supportsDesktopEyeManifest(manifest)
    }
}

internal fun parseDesktopEyeOutput(output: JSONObject): DesktopEyeObservation =
    parseDesktopEyeOutputInternal(output)

internal fun supportsDesktopEye(manifest: AbelHostManifestSnapshot?): Boolean =
    supportsDesktopEyeManifest(manifest)

private fun supportsDesktopEyeManifest(manifest: AbelHostManifestSnapshot?): Boolean =
    manifest?.extensions?.any {
        it.extId == AbelTunnelProtocol.EXT_ID_DESKTOP_EYE &&
            it.capabilities.contains(AbelTunnelProtocol.EXT_CAPABILITY_DESKTOP_READ)
    } == true

private fun parseDesktopEyeOutputInternal(output: JSONObject): DesktopEyeObservation = try {
    when (val status = (output["status"] as? String)?.trim()?.lowercase(Locale.ROOT)) {
        "ok" -> {
            val mode = (output["mode"] as? String)?.trim()?.lowercase(Locale.ROOT)
            if (mode == "capture" || output.containsKey("image_base64")) {
                parseDesktopEyeCapture(output)
            } else if (mode == "summary" || output.containsKey("active_window")) {
                parseDesktopEyeSummary(output)
            } else {
                DesktopEyeObservation.Error(
                    AbelTunnelErrors.INVALID_REQUEST,
                    "无法识别的桌面观测模式。",
                )
            }
        }
        "denied" -> parseDesktopEyeDenied(output)
        "unavailable" -> DesktopEyeObservation.Unavailable(
            errorCode = extensionString(output["error_code"])
                ?.ifEmpty { AbelExtensionErrors.DESKTOP_BACKEND_UNAVAILABLE }
                ?: AbelExtensionErrors.DESKTOP_BACKEND_UNAVAILABLE,
            message = extensionString(output["message"]).orEmpty(),
            detectedSession = extensionString(output["detected_session"])?.ifEmpty { "none" } ?: "none",
        )
        "error" -> {
            val code = extensionString(output["error_code"])?.ifEmpty { AbelTunnelErrors.INVALID_REQUEST }
                ?: AbelTunnelErrors.INVALID_REQUEST
            val message = extensionString(output["message"])?.ifEmpty { "桌面观测失败（$code）" }
                ?: "桌面观测失败（$code）"
            DesktopEyeObservation.Error(code, message)
        }
        else -> DesktopEyeObservation.Error(
            extensionString(output["error_code"]) ?: AbelTunnelErrors.INVALID_REQUEST,
            extensionString(output["message"])?.ifEmpty { "无法识别的桌面观测响应（status=$status）。" }
                ?: "无法识别的桌面观测响应（status=$status）。",
        )
    }
} catch (_: Exception) {
    DesktopEyeObservation.Error(AbelTunnelErrors.INVALID_REQUEST, "桌面观测响应格式无效。")
}

private fun parseDesktopEyeSummary(output: JSONObject): DesktopEyeObservation {
    val active = extensionObject(output["active_window"])
        ?: return DesktopEyeObservation.Error(AbelTunnelErrors.INVALID_REQUEST, "窗口摘要缺少活动窗口。")
    val sensitive = active["sensitive"] as? Boolean ?: false
    val captureAllowed = active["capture_allowed"] as? Boolean ?: !sensitive
    val activeWindow = DesktopEyeWindowSummary(
        appName = extensionString(active["app_name"]).orEmpty(),
        appClass = extensionString(active["app_class"]).orEmpty(),
        title = extensionString(active["title"]).orEmpty(),
        sensitive = sensitive,
        captureAllowed = captureAllowed,
        redactedReason = extensionString(active["redacted_reason"]),
    )
    return DesktopEyeObservation.Summary(
        backend = extensionString(output["backend"])?.ifEmpty { "unknown" } ?: "unknown",
        activeWindow = activeWindow,
        windowCount = extensionInt(output["window_count"]) ?: 1,
        sensitiveWindowCount = extensionInt(output["sensitive_window_count"])
            ?: if (sensitive) 1 else 0,
    )
}

private fun parseDesktopEyeCapture(output: JSONObject): DesktopEyeObservation {
    val mimeType = extensionString(output["mime_type"]).orEmpty()
    if (mimeType != "image/png" && mimeType != "image/jpeg") {
        return integrityFailed("不支持的截图类型，已拒绝显示。")
    }
    val encoded = extensionString(output["image_base64"]).orEmpty()
    if (encoded.isEmpty()) return integrityFailed("截图缺少图像数据，已拒绝显示。")
    val decoded = try {
        Base64.getDecoder().decode(encoded)
    } catch (_: IllegalArgumentException) {
        return integrityFailed("截图 Base64 数据无效，已拒绝显示。")
    }
    if (decoded.isEmpty() || decoded.size > ABEL_DESKTOP_EYE_MAX_RAW_IMAGE_BYTES) {
        return integrityFailed("截图大小超出安全上限，已拒绝显示。")
    }
    val expectedSha = extensionString(output["sha256"])?.lowercase(Locale.ROOT).orEmpty()
    if (expectedSha.isEmpty()) return integrityFailed("截图缺少 SHA-256 校验值，已拒绝显示。")
    val actualSha = sha256Hex(decoded)
    if (expectedSha != actualSha) return integrityFailed("截图 SHA-256 校验失败，已拒绝显示。")
    val declaredByteLen = extensionLong(output["byte_len"])
    if (declaredByteLen != null && declaredByteLen != decoded.size.toLong()) {
        return integrityFailed("截图长度校验失败，已拒绝显示。")
    }
    val window = extensionObject(output["window"])
    return DesktopEyeObservation.Capture(
        backend = extensionString(output["backend"])?.ifEmpty { "unknown" } ?: "unknown",
        mimeType = mimeType,
        width = extensionInt(output["width"]) ?: 0,
        height = extensionInt(output["height"]) ?: 0,
        byteLen = decoded.size,
        sha256 = actualSha,
        imageBytes = decoded,
        windowTitle = extensionString(window?.get("title")).orEmpty(),
    )
}

private fun parseDesktopEyeDenied(output: JSONObject): DesktopEyeObservation {
    val errorCode = extensionString(output["error_code"])
        ?.ifEmpty { AbelExtensionErrors.SENSITIVE_WINDOW_DENIED }
        ?: AbelExtensionErrors.SENSITIVE_WINDOW_DENIED
    if (errorCode != AbelExtensionErrors.SENSITIVE_WINDOW_DENIED) {
        return DesktopEyeObservation.Error(
            errorCode,
            extensionString(output["message"])?.ifEmpty { "桌面观测请求被拒绝（$errorCode）。" }
                ?: "桌面观测请求被拒绝（$errorCode）。",
        )
    }
    val window = extensionObject(output["window"])
    return DesktopEyeObservation.Denied(
        errorCode = errorCode,
        deniedReason = extensionString(output["denied_reason"])?.ifEmpty { "sensitive_window" }
            ?: "sensitive_window",
        appName = extensionString(window?.get("app_name")).orEmpty(),
        redactedTitle = extensionString(window?.get("title"))?.ifEmpty { ABEL_DESKTOP_EYE_REDACTED_TITLE }
            ?: ABEL_DESKTOP_EYE_REDACTED_TITLE,
    )
}

private fun integrityFailed(message: String): DesktopEyeObservation.Error =
    DesktopEyeObservation.Error(AbelExtensionErrors.CAPTURE_INTEGRITY_FAILED, message)

private fun extensionString(value: Any?): String? =
    (value as? String)?.trim()?.takeIf { it.isNotEmpty() }

private fun extensionObject(value: Any?): Map<String, Any?>? {
    val raw = value as? Map<*, *> ?: return null
    val result = LinkedHashMap<String, Any?>()
    raw.forEach { (key, item) ->
        val stringKey = key as? String ?: return null
        result[stringKey] = item
    }
    return result
}

private fun extensionLong(value: Any?): Long? = when (value) {
    is JsonNumber -> value.asLongOrNull()
    is Byte -> value.toLong()
    is Short -> value.toLong()
    is Int -> value.toLong()
    is Long -> value
    is Number -> value.toLong()
    else -> null
}

private fun extensionInt(value: Any?): Int? {
    val longValue = extensionLong(value) ?: return null
    return if (longValue in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) longValue.toInt() else null
}

private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { byte ->
        (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
    }

internal fun extensionFriendlyMessage(errorCode: String): String = when (errorCode) {
    AbelExtensionErrors.EXT_NOT_FOUND -> "主机上没有找到这个扩展。"
    AbelExtensionErrors.EXT_INVALID -> "扩展配置或请求参数无效。"
    AbelExtensionErrors.EXT_INTEGRITY_FAILED -> "扩展文件完整性校验失败，已拒绝执行。"
    AbelExtensionErrors.EXT_EXEC_FAILED -> "扩展执行失败或超时，请稍后重试。"
    else -> AbelTunnelErrorPolicy.friendlyMessage(errorCode)
}
