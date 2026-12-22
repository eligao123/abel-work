package org.mobileagent.v2.app.remote.tunnel

import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.io.File
import java.util.Locale

/**
 * [AbelTunnelTransport] backed by [AbelTunnelNativeBindings]. Native operations return a uniform
 * JSON envelope which is validated strictly before any model is constructed.
 */
internal class NativeAbelTunnelTransport(
    private val stateDir: File,
    private val bindings: AbelTunnelNativeBindings = AbelTunnelJniBridge,
) : AbelTunnelTransport {
    private val lock = Any()

    @Volatile
    private var closed: Boolean = false

    private var handle: Long? = null
    private var connectedEndpoint: AbelTunnelEndpoint? = null

    @Volatile
    private var localClientNodeIdValue: String? = null

    internal val clientNodeId: String? get() = localClientNodeIdValue

    override fun connect(endpoint: AbelTunnelEndpoint) {
        val activeHandle = ensureHandle()
        val fields = linkedMapOf<String, Any?>(
            "host_node_id" to endpoint.hostNodeId,
        )
        if (endpoint.addr != null) fields["addr"] = endpoint.addr
        if (endpoint.relayHint != null) fields["relay_hint"] = endpoint.relayHint
        val raw = invokeNative { bindings.connect(activeHandle, StrictJsonCodec.encode(fields)) }
        val data = requireEnvelopeDataObject(raw)
        if (data["connected"] != true) throw malformedEnvelope()
        synchronized(lock) {
            if (closed) throw transportClosed()
            connectedEndpoint = endpoint
        }
    }

    override fun pair(request: AbelPairRequest): AbelPairingResult {
        if (request.protocolVersion != AbelTunnelProtocol.PROTOCOL_VERSION) {
            throw AbelTunnelException(
                AbelTunnelErrors.PROTOCOL_MISMATCH,
                AbelTunnelErrorPolicy.friendlyMessage(AbelTunnelErrors.PROTOCOL_MISMATCH),
            )
        }
        if (request.pairToken.isBlank()) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "配对请求缺少配对码")
        }
        val activeHandle = ensureHandle()
        val endpoint = synchronized(lock) { connectedEndpoint } ?: throw transportUnavailable()
        val ticketContext = buildPairContext(endpoint, request)
        try {
            val raw = invokeNative { bindings.pair(activeHandle, ticketContext, request.deviceLabel) }
            val data = requireEnvelopeDataObject(raw)
            val result = AbelPairingResult.parse(StrictJsonCodec.encode(data))
            if (result.protocolVersion != AbelTunnelProtocol.PROTOCOL_VERSION) {
                throw AbelTunnelException(
                    AbelTunnelErrors.PROTOCOL_MISMATCH,
                    AbelTunnelErrorPolicy.friendlyMessage(AbelTunnelErrors.PROTOCOL_MISMATCH),
                )
            }
            if (result.ok && result.hostNodeId != endpoint.hostNodeId) {
                throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "配对响应与主机不匹配")
            }
            return result
        } catch (error: AbelTunnelException) {
            throw error.redactedFor(request.pairToken)
        }
    }

    override fun call(request: AbelRpcRequest): AbelRpcResponse {
        val activeHandle = ensureHandle()
        val raw = invokeNative { bindings.call(activeHandle, request.toJson()) }
        val data = requireEnvelopeDataObject(raw)
        val response = AbelRpcResponse.parse(StrictJsonCodec.encode(data))
        if (response.protocolVersion != AbelTunnelProtocol.PROTOCOL_VERSION) {
            throw AbelTunnelException(
                AbelTunnelErrors.PROTOCOL_MISMATCH,
                AbelTunnelErrorPolicy.friendlyMessage(AbelTunnelErrors.PROTOCOL_MISMATCH),
            )
        }
        if (response.requestId != request.requestId) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "响应标识不匹配")
        }
        return response
    }

    override fun cancel(requestId: String): AbelControlResult {
        val id = requestId.trim()
        if (id.isEmpty()) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "取消请求缺少任务标识")
        }
        val activeHandle = ensureHandle()
        val raw = invokeNative { bindings.cancel(activeHandle, id) }
        val data = requireEnvelopeDataObject(raw)
        val result = AbelControlResult.parse(StrictJsonCodec.encode(data))
        if (result.protocolVersion != AbelTunnelProtocol.PROTOCOL_VERSION) {
            throw AbelTunnelException(
                AbelTunnelErrors.PROTOCOL_MISMATCH,
                AbelTunnelErrorPolicy.friendlyMessage(AbelTunnelErrors.PROTOCOL_MISMATCH),
            )
        }
        if (result.requestId != null && result.requestId != id) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "控制响应标识不匹配")
        }
        return result
    }

    override fun estop(): AbelControlResult {
        val activeHandle = ensureHandle()
        val raw = invokeNative { bindings.estop(activeHandle) }
        val data = requireEnvelopeDataObject(raw)
        val result = AbelControlResult.parse(StrictJsonCodec.encode(data))
        if (result.protocolVersion != AbelTunnelProtocol.PROTOCOL_VERSION) {
            throw AbelTunnelException(
                AbelTunnelErrors.PROTOCOL_MISMATCH,
                AbelTunnelErrorPolicy.friendlyMessage(AbelTunnelErrors.PROTOCOL_MISMATCH),
            )
        }
        return result
    }

    override fun close() {
        val handleToClose: Long?
        synchronized(lock) {
            if (closed) return
            closed = true
            handleToClose = handle
            handle = null
            connectedEndpoint = null
        }
        if (handleToClose != null) {
            closeNativeQuietly(handleToClose)
        }
    }

    override fun toString(): String = synchronized(lock) {
        "NativeAbelTunnelTransport(closed=$closed, handlePresent=${handle != null}, linked=${bindings.isLinked()})"
    }

    private fun ensureHandle(): Long {
        synchronized(lock) {
            if (closed) throw transportClosed()
            handle?.let { return it }
            if (!bindings.isLinked()) throw backendNotLinked()
            val createdRaw = invokeNative { bindings.create(stateDir.absolutePath) }
            val created = requireEnvelopeDataObject(createdRaw)
            val newHandle = (created["handle"] as? JsonNumber)?.asLongOrNull()
                ?: throw malformedEnvelope()
            if (newHandle <= 0L) throw malformedEnvelope()
            val createdNodeId = (created["client_node_id"] as? String)?.takeIf { it.isNotBlank() }
                ?: throw malformedEnvelope()
            val confirmed = try {
                val confirmedRaw = invokeNative { bindings.clientNodeId(newHandle) }
                val confirmedData = requireEnvelopeDataObject(confirmedRaw)
                (confirmedData["client_node_id"] as? String)?.takeIf { it.isNotBlank() }
                    ?: throw malformedEnvelope()
            } catch (error: AbelTunnelException) {
                closeNativeQuietly(newHandle)
                throw error
            }
            if (confirmed != createdNodeId) {
                closeNativeQuietly(newHandle)
                throw malformedEnvelope()
            }
            localClientNodeIdValue = createdNodeId
            handle = newHandle
            return newHandle
        }
    }

    private fun buildPairContext(endpoint: AbelTunnelEndpoint, request: AbelPairRequest): String {
        val fields = linkedMapOf<String, Any?>(
            "schema" to AbelTunnelProtocol.PAIRING_SCHEMA,
            "type" to AbelTunnelProtocol.TYPE_PAIR,
            "protocol_version" to request.protocolVersion,
            "host_node_id" to endpoint.hostNodeId,
            "pair_token" to request.pairToken,
            "device_label" to request.deviceLabel,
        )
        if (endpoint.addr != null) fields["addr"] = endpoint.addr
        if (endpoint.relayHint != null) fields["relay_hint"] = endpoint.relayHint
        return StrictJsonCodec.encode(fields)
    }

    private fun closeNativeQuietly(targetHandle: Long) {
        if (!bindings.isLinked()) return
        try {
            bindings.close(targetHandle)
        } catch (_: AbelTunnelException) {
            // Best effort cleanup on close; closed state has already been recorded.
        } catch (_: UnsatisfiedLinkError) {
            // Native library disappeared; nothing else to release from Kotlin.
        } catch (_: SecurityException) {
            // Library access was revoked; nothing else to release from Kotlin.
        } catch (_: RuntimeException) {
            // Best effort cleanup must never mask the caller's outcome.
        }
    }

    private fun invokeNative(operation: () -> String): String = try {
        operation()
    } catch (error: AbelTunnelException) {
        throw error
    } catch (_: UnsatisfiedLinkError) {
        throw backendNotLinked()
    } catch (_: SecurityException) {
        throw backendNotLinked()
    } catch (_: Exception) {
        throw transportUnavailable()
    }
}

private sealed class NativeEnvelope {
    data class Success(val data: Any?) : NativeEnvelope()
    class Failure(val errorCode: String, val message: String) : NativeEnvelope()
}

private const val MAX_NATIVE_MESSAGE_CHARS = 240

private val ENVELOPE_JSON = StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true)

private val ALLOWED_NATIVE_ERROR_CODES: Set<String> =
    (AbelTunnelErrors.ALL_ERROR_CODES + AbelTunnelErrors.DOCTOR_FAILED).toSet()

private fun malformedEnvelope(): AbelTunnelException =
    AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "原生桥接响应格式无效")

private fun backendNotLinked(): AbelTunnelException = AbelTunnelException(
    AbelTunnelErrors.BACKEND_NOT_LINKED,
    AbelTunnelErrorPolicy.friendlyMessage(AbelTunnelErrors.BACKEND_NOT_LINKED),
)

private fun transportUnavailable(): AbelTunnelException = AbelTunnelException(
    AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
    AbelTunnelErrorPolicy.friendlyMessage(AbelTunnelErrors.TRANSPORT_UNAVAILABLE),
)

private fun transportClosed(): AbelTunnelException =
    AbelTunnelException(AbelTunnelErrors.TRANSPORT_UNAVAILABLE, "原生连接句柄已关闭")

private fun normalizeNativeErrorCode(raw: String?): String? {
    val cleaned = raw?.trim()?.uppercase(Locale.ROOT) ?: return null
    if (cleaned.isEmpty()) return null
    return if (cleaned in ALLOWED_NATIVE_ERROR_CODES) cleaned else null
}

private fun sanitizeNativeMessage(raw: String?): String? {
    if (raw == null) return null
    val builder = StringBuilder()
    for (ch in raw) {
        val normalized = if (ch.isISOControl()) ' ' else ch
        if (builder.length >= MAX_NATIVE_MESSAGE_CHARS) break
        builder.append(normalized)
    }
    return builder.toString().trim().takeIf { it.isNotEmpty() }
}

private fun parseEnvelope(raw: String): NativeEnvelope {
    val root = try {
        ENVELOPE_JSON.parseObject(raw)
    } catch (_: Exception) {
        throw malformedEnvelope()
    }
    val ok = root["ok"] as? Boolean ?: throw malformedEnvelope()
    if (ok) {
        if (!root.containsKey("data")) throw malformedEnvelope()
        return NativeEnvelope.Success(root["data"])
    }
    val code = normalizeNativeErrorCode(root["error_code"] as? String) ?: throw malformedEnvelope()
    val message = sanitizeNativeMessage(root["message"] as? String)
        ?: AbelTunnelErrorPolicy.friendlyMessage(code)
    return NativeEnvelope.Failure(code, message)
}

private fun requireEnvelopeDataObject(raw: String): Map<String, Any?> {
    val data = when (val envelope = parseEnvelope(raw)) {
        is NativeEnvelope.Success -> envelope.data
        is NativeEnvelope.Failure -> throw AbelTunnelException(envelope.errorCode, envelope.message)
    }
    val map = data as? Map<*, *> ?: throw malformedEnvelope()
    @Suppress("UNCHECKED_CAST")
    return map as Map<String, Any?>
}

private fun AbelTunnelException.redactedFor(secret: String): AbelTunnelException {
    if (secret.isEmpty()) return this
    val current = message ?: return this
    if (!current.contains(secret)) return this
    return AbelTunnelException(errorCode, current.replace(secret, "<redacted>"))
}
