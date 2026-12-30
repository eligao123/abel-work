package org.mobileagent.v2.app.remote.tunnel

import org.mobileagent.v2.app.ops.MarsOpsDiagnosticsUploader
import org.mobileagent.v2.app.ops.MarsOpsOtaClient
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

internal object AbelOpsErrors {
    const val OPS_UNAVAILABLE = "OPS_UNAVAILABLE"
    const val OPS_INVALID_REQUEST = "OPS_INVALID_REQUEST"
    const val OPS_UPSTREAM_ERROR = "OPS_UPSTREAM_ERROR"
}

internal data class AbelHostOpsHealth(
    val opsPort: Int,
    val healthy: Boolean,
    val summary: String,
)

/**
 * Strongly typed client for host-side `ops.*` RPCs proxied strictly to
 * `127.0.0.1:<ops_port>` inside the paired host over the encrypted Iroh tunnel.
 *
 * Zero Mars Ops tokens cross this boundary; the host fetches its loopback-only
 * credential in memory when executing `ops.upload_diagnostics`.
 */
internal class AbelHostOpsClient(
    private val tunnelClient: AbelTunnelClient,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val requestIdPrefix: String = "abel-ops",
) {
    private val requestSequence = AtomicLong(0L)

    fun checkHealth(hostNodeId: String): AbelHostOpsHealth {
        val host = requireHost(hostNodeId)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_OPS_HEALTH,
        )
        val payload = requireOkPayload(response, "电脑端运维后台健康检查响应无效。")
        val opsPort = opsInt(payload["ops_port"])?.takeIf { it in 1024..65535 }
            ?: throw invalidRequest("电脑端运维后台端口无效。")
        val healthy = payload["healthy"] as? Boolean
            ?: throw invalidRequest("电脑端运维后台健康状态无效。")
        val healthObj = payload["health"] as? Map<*, *>
        val service = (healthObj?.get("service") as? String)?.trim().orEmpty()
        val version = (healthObj?.get("version") as? String)?.trim().orEmpty()
        val summary = buildString {
            append(if (healthy) "运行正常" else "暂不可用")
            if (service.isNotEmpty()) append(" · ").append(service)
            if (version.isNotEmpty()) append(" ").append(version)
            append(" (端口 ").append(opsPort).append(")")
        }
        return AbelHostOpsHealth(
            opsPort = opsPort,
            healthy = healthy,
            summary = summary,
        )
    }

    fun checkLatestOta(
        hostNodeId: String,
        flavor: String,
        channel: String,
        installedApkSha256: String,
        installedVersionCode: Int,
    ): MarsOpsOtaClient.CheckResult {
        val host = hostNodeId.trim()
        if (host.isEmpty()) return MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.NETWORK_ERROR)
        val cleanFlavor = flavor.trim()
        val cleanChannel = channel.trim()
        if (!TARGET_REGEX.matches(cleanFlavor) || !TARGET_REGEX.matches(cleanChannel)) {
            return MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.INVALID_TARGET)
        }
        val response = try {
            callRpc(
                hostNodeId = host,
                effectTier = EffectTier.READ_ONLY,
                toolId = AbelTunnelProtocol.TOOL_OPS_OTA_LATEST,
                args = linkedMapOf(
                    "flavor" to cleanFlavor,
                    "channel" to cleanChannel,
                ),
            )
        } catch (_: AbelTunnelException) {
            return MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.NETWORK_ERROR)
        }
        if (!isOk(response)) {
            return MarsOpsOtaClient.CheckResult.Failure(mapOtaError(errorCodeOf(response)))
        }
        val payload = response.payloadObject()
            ?: return MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.INVALID_RESPONSE)
        val found = payload["found"] as? Boolean
            ?: return MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.INVALID_RESPONSE)
        if (!found) return MarsOpsOtaClient.CheckResult.NoRelease
        val release = parseRelease(payload["release"], cleanFlavor, cleanChannel)
            ?: return MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.INVALID_RESPONSE)
        val localSha256 = installedApkSha256.takeIf(SHA256_REGEX::matches)?.lowercase() ?: installedApkSha256
        return if (localSha256 == release.sha256) {
            MarsOpsOtaClient.CheckResult.UpToDate(release, localSha256)
        } else {
            MarsOpsOtaClient.CheckResult.UpdateAvailable(
                release = release,
                localSha256 = localSha256,
                isVersionCodeDowngrade = release.versionCode < installedVersionCode,
                pairedDownload = payload["paired_download"] == true,
            )
        }
    }

    fun downloadOtaRelease(
        hostNodeId: String,
        release: MarsOpsOtaClient.OtaRelease,
        otaCacheDir: File,
        isCancelled: () -> Boolean,
        onProgress: (Long, Long) -> Unit,
    ): MarsOpsOtaClient.DownloadResult =
        MarsOpsOtaClient().downloadFromSource(release, otaCacheDir, isCancelled, onProgress) {
            object : InputStream() {
                private var position = 0L
                private var chunk = ByteArray(0)
                private var chunkPosition = 0

                override fun read(): Int {
                    if (!hasByte()) return -1
                    position++
                    return chunk[chunkPosition++].toInt() and 0xff
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (offset < 0 || length < 0 || offset > buffer.size - length) throw IndexOutOfBoundsException()
                    if (length == 0) return 0
                    if (!hasByte()) return -1
                    val count = minOf(length, chunk.size - chunkPosition)
                    chunk.copyInto(buffer, offset, chunkPosition, chunkPosition + count)
                    chunkPosition += count
                    position += count
                    return count
                }

                private fun hasByte(): Boolean {
                    if (position == release.sizeBytes) return false
                    if (chunkPosition < chunk.size) return true
                    chunk = readOtaChunk(hostNodeId, release, position)
                    chunkPosition = 0
                    return true
                }
            }
        }

    private fun readOtaChunk(hostNodeId: String, release: MarsOpsOtaClient.OtaRelease, offset: Long): ByteArray {
        val payload = try {
            requireOkPayload(callRpc(
                hostNodeId = hostNodeId,
                effectTier = EffectTier.READ_ONLY,
                toolId = AbelTunnelProtocol.TOOL_OPS_OTA_CHUNK,
                args = mapOf("release_id" to release.id, "sha256" to release.sha256,
                    "size_bytes" to release.sizeBytes, "offset" to offset),
            ), "电脑返回的 APK 分段无效")
        } catch (error: AbelTunnelException) {
            throw IOException("OTA download through the paired host failed", error)
        }
        val expectedBytes = minOf(OTA_CHUNK_BYTES.toLong(), release.sizeBytes - offset).toInt()
        val data = payload["data"] as? String
        if (opsLong(payload["offset"]) != offset || data == null || data.length != (expectedBytes * 4 + 2) / 3) {
            throw IOException("Invalid OTA chunk")
        }
        val bytes = try {
            Base64.getUrlDecoder().decode(data)
        } catch (error: IllegalArgumentException) {
            throw IOException("Invalid OTA chunk encoding", error)
        }
        if (bytes.size != expectedBytes) throw IOException("Invalid OTA chunk size")
        return bytes
    }

    fun uploadDiagnostics(
        hostNodeId: String,
        snapshotPayload: Map<String, Any?>,
    ): MarsOpsDiagnosticsUploader.Result {
        val host = hostNodeId.trim()
        if (host.isEmpty()) {
            return MarsOpsDiagnosticsUploader.Result.Failure(MarsOpsDiagnosticsUploader.ErrorKind.NETWORK_ERROR)
        }
        val response = try {
            callRpc(
                hostNodeId = host,
                effectTier = EffectTier.GATED,
                toolId = AbelTunnelProtocol.TOOL_OPS_UPLOAD_DIAGNOSTICS,
                args = linkedMapOf("payload" to canonicalMap(snapshotPayload)),
            )
        } catch (_: AbelTunnelException) {
            return MarsOpsDiagnosticsUploader.Result.Failure(MarsOpsDiagnosticsUploader.ErrorKind.NETWORK_ERROR)
        }
        if (!isOk(response)) {
            return MarsOpsDiagnosticsUploader.Result.Failure(mapDiagnosticsError(errorCodeOf(response)))
        }
        val payload = response.payloadObject()
            ?: return MarsOpsDiagnosticsUploader.Result.Failure(MarsOpsDiagnosticsUploader.ErrorKind.INVALID_RESPONSE)
        if (payload["ok"] != true) {
            return MarsOpsDiagnosticsUploader.Result.Failure(MarsOpsDiagnosticsUploader.ErrorKind.INVALID_RESPONSE)
        }
        val report = payload["report"] as? Map<*, *>
            ?: return MarsOpsDiagnosticsUploader.Result.Failure(MarsOpsDiagnosticsUploader.ErrorKind.INVALID_RESPONSE)
        val reportId = (opsLong(report["report_id"]) ?: opsLong(report["id"]))?.takeIf { it > 0L }
            ?: return MarsOpsDiagnosticsUploader.Result.Failure(MarsOpsDiagnosticsUploader.ErrorKind.INVALID_RESPONSE)
        return MarsOpsDiagnosticsUploader.Result.Success(
            reportId = reportId,
            sessionCount = opsInt(report["session_count"])?.takeIf { it >= 0 }
                ?: return MarsOpsDiagnosticsUploader.Result.Failure(MarsOpsDiagnosticsUploader.ErrorKind.INVALID_RESPONSE),
            stepCount = opsInt(report["step_count"])?.takeIf { it >= 0 }
                ?: return MarsOpsDiagnosticsUploader.Result.Failure(MarsOpsDiagnosticsUploader.ErrorKind.INVALID_RESPONSE),
            transitionCount = opsInt(report["transition_count"])?.takeIf { it >= 0 }
                ?: return MarsOpsDiagnosticsUploader.Result.Failure(MarsOpsDiagnosticsUploader.ErrorKind.INVALID_RESPONSE),
            diagLineCount = opsInt(report["diag_line_count"])?.takeIf { it >= 0 }
                ?: return MarsOpsDiagnosticsUploader.Result.Failure(MarsOpsDiagnosticsUploader.ErrorKind.INVALID_RESPONSE),
        )
    }

    private fun parseRelease(raw: Any?, expectedFlavor: String, expectedChannel: String): MarsOpsOtaClient.OtaRelease? {
        val obj = raw as? Map<*, *> ?: return null
        val flavor = obj["flavor"] as? String ?: return null
        val channel = obj["channel"] as? String ?: return null
        if (flavor != expectedFlavor || channel != expectedChannel) return null
        val id = opsLong(obj["id"])?.takeIf { it > 0L } ?: return null
        val versionCode = opsInt(obj["version_code"])?.takeIf { it > 0 } ?: return null
        val versionName = (obj["version_name"] as? String)?.takeIf(String::isNotBlank) ?: return null
        val sha256 = (obj["sha256"] as? String)?.takeIf(SHA256_REGEX::matches)?.lowercase() ?: return null
        val sizeBytes = opsLong(obj["size_bytes"])?.takeIf { it in 1L..MAX_APK_BYTES } ?: return null
        val downloadPath = obj["download_path"] as? String ?: return null
        if (downloadPath != "/api/v1/ota/releases/$id/download") return null
        val filename = obj["filename"] as? String ?: return null
        val gitSha = (obj["git_sha"] ?: "") as? String ?: return null
        val changelog = (obj["changelog"] ?: "") as? String ?: return null
        val publishedAtMs = obj["published_at_ms"]?.let { opsLong(it) ?: return null }
        return MarsOpsOtaClient.OtaRelease(
            id = id,
            flavor = flavor,
            channel = channel,
            versionCode = versionCode,
            versionName = versionName,
            gitSha = gitSha,
            sha256 = sha256,
            sizeBytes = sizeBytes,
            filename = filename,
            changelog = changelog,
            publishedAtMs = publishedAtMs,
            downloadPath = downloadPath,
        )
    }

    private fun callRpc(
        hostNodeId: String,
        effectTier: EffectTier,
        toolId: String,
        args: Map<String, Any?> = emptyMap(),
    ): AbelRpcResponse {
        selectHost(hostNodeId)
        val requestId = "$requestIdPrefix-${requestSequence.incrementAndGet()}-${nowMs()}"
        return tunnelClient.call(
            AbelRpcRequest(
                requestId = requestId,
                effectTier = effectTier,
                toolId = toolId,
                args = canonicalMap(args),
                previewToken = if (effectTier == EffectTier.GATED) OPS_UI_CONFIRMATION_TOKEN else null,
            ),
        )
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

    private fun requireOkPayload(response: AbelRpcResponse, invalidMessage: String): Map<String, Any?> {
        if (!isOk(response)) {
            val code = errorCodeOf(response)
            throw AbelTunnelException(code, opsFriendlyMessage(code))
        }
        return response.payloadObject() ?: throw invalidRequest(invalidMessage)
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

    private fun mapOtaError(code: String): MarsOpsOtaClient.ErrorKind = when (code) {
        AbelTunnelErrors.PEER_UNAUTHORIZED -> MarsOpsOtaClient.ErrorKind.UNAUTHORIZED
        AbelTunnelErrors.DEADLINE_EXCEEDED -> MarsOpsOtaClient.ErrorKind.TIMEOUT
        AbelOpsErrors.OPS_INVALID_REQUEST -> MarsOpsOtaClient.ErrorKind.INVALID_TARGET
        AbelOpsErrors.OPS_UPSTREAM_ERROR -> MarsOpsOtaClient.ErrorKind.INVALID_RESPONSE
        AbelOpsErrors.OPS_UNAVAILABLE -> MarsOpsOtaClient.ErrorKind.NETWORK_ERROR
        else -> MarsOpsOtaClient.ErrorKind.NETWORK_ERROR
    }

    private fun mapDiagnosticsError(code: String): MarsOpsDiagnosticsUploader.ErrorKind = when (code) {
        AbelTunnelErrors.PEER_UNAUTHORIZED -> MarsOpsDiagnosticsUploader.ErrorKind.UNAUTHORIZED
        AbelTunnelErrors.DEADLINE_EXCEEDED -> MarsOpsDiagnosticsUploader.ErrorKind.TIMEOUT
        AbelTunnelErrors.FRAME_TOO_LARGE -> MarsOpsDiagnosticsUploader.ErrorKind.PAYLOAD_TOO_LARGE
        AbelOpsErrors.OPS_INVALID_REQUEST -> MarsOpsDiagnosticsUploader.ErrorKind.PAYLOAD_TOO_LARGE
        AbelOpsErrors.OPS_UPSTREAM_ERROR -> MarsOpsDiagnosticsUploader.ErrorKind.HTTP_ERROR
        AbelOpsErrors.OPS_UNAVAILABLE -> MarsOpsDiagnosticsUploader.ErrorKind.NETWORK_ERROR
        else -> MarsOpsDiagnosticsUploader.ErrorKind.NETWORK_ERROR
    }

    private fun invalidRequest(message: String): AbelTunnelException =
        AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, message)

    private fun canonicalMap(args: Map<String, Any?>): Map<String, Any?> {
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
                val stringKey = key as? String ?: return@forEach
                out[stringKey] = canonicalValue(item)
            }
            out
        }
        is Iterable<*> -> value.map { canonicalValue(it) }
        is Array<*> -> value.map { canonicalValue(it) }
        else -> value.toString()
    }

    private fun opsLong(value: Any?): Long? = when (value) {
        is JsonNumber -> value.asLongOrNull()
        is Byte -> value.toLong()
        is Short -> value.toLong()
        is Int -> value.toLong()
        is Long -> value
        is Number -> value.toLong()
        else -> null
    }

    private fun opsInt(value: Any?): Int? {
        val longValue = opsLong(value) ?: return null
        return if (longValue in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) longValue.toInt() else null
    }

    private companion object {
        const val OPS_UI_CONFIRMATION_TOKEN = "ops-tunnel-confirmed"
        const val MAX_APK_BYTES = 250L * 1024 * 1024
        const val OTA_CHUNK_BYTES = 180 * 1024
        val TARGET_REGEX = Regex("^[A-Za-z0-9_-]{1,32}$")
        val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")
    }
}

internal fun opsFriendlyMessage(errorCode: String): String = when (errorCode) {
    AbelOpsErrors.OPS_UNAVAILABLE -> "电脑上的 Mars Ops 运维后台未启动或暂不可达。"
    AbelOpsErrors.OPS_INVALID_REQUEST -> "运维代理请求参数无效或超出大小限制。"
    AbelOpsErrors.OPS_UPSTREAM_ERROR -> "电脑端 Mars Ops 返回了异常响应，请稍后重试。"
    else -> AbelTunnelErrorPolicy.friendlyMessage(errorCode)
}
