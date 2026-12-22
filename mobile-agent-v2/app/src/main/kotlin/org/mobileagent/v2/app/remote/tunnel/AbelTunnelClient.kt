package org.mobileagent.v2.app.remote.tunnel

import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Fail-closed client facade around [AbelTunnelTransport]: local protocol and preview-token gates,
 * bounded transient retries (never for gated operations), in-flight tracking, and paired-host state.
 */
internal class AbelTunnelClient(
    private val transport: AbelTunnelTransport = UnlinkedAbelTunnelTransport(),
    private val pairedHostStore: PairedHostStore = PairedHostStore(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val delayMs: (Long) -> Unit = { millis -> if (millis > 0L) Thread.sleep(millis) },
    private val developerMode: () -> Boolean = { false },
    private val maxRetries: Int = AbelTunnelErrorPolicy.DEFAULT_MAX_RETRIES,
) : AutoCloseable {
    private val stateLock = Any()
    private val reconnectLock = Any()
    private val reconnectGeneration = AtomicLong(0L)
    @Volatile
    private var activeHost: String? = null
    private val inFlight = ConcurrentHashMap<String, InFlightRequest>()

    private data class InFlightRequest(
        val requestId: String,
        val effectTier: EffectTier,
        val startedAtMs: Long,
    )

    val inFlightRequestIds: List<String> get() = inFlight.keys.sorted()
    val inFlightCount: Int get() = inFlight.size

    fun activeHostNodeId(): String? = activeHost

    fun pair(
        ticket: AbelPairingTicket,
        deviceLabel: String,
        displayLabel: String? = null,
    ): AbelPairingResult {
        val now = nowMs()
        if (ticket.isExpiredAt(now)) {
            return pairingError(AbelTunnelErrors.PAIR_CODE_EXPIRED)
        }
        val safeDeviceLabel = deviceLabel.trim().take(MAX_DEVICE_LABEL_CHARS).ifBlank { "android" }
        val endpoint = AbelTunnelEndpoint(ticket.hostNodeId, ticket.addr, ticket.relayHint)
        try {
            transport.connect(endpoint)
        } catch (e: AbelTunnelException) {
            return pairingError(e.errorCode)
        } catch (e: Exception) {
            return pairingError(AbelTunnelErrors.TRANSPORT_UNAVAILABLE)
        }
        val request = AbelPairRequest(
            protocolVersion = AbelTunnelProtocol.PROTOCOL_VERSION,
            pairToken = ticket.pairToken,
            deviceLabel = safeDeviceLabel,
        )
        val response = try {
            transport.pair(request)
        } catch (e: AbelTunnelException) {
            return pairingError(e.errorCode)
        } catch (e: Exception) {
            return pairingError(AbelTunnelErrors.TRANSPORT_UNAVAILABLE)
        }
        if (response.protocolVersion != AbelTunnelProtocol.PROTOCOL_VERSION) {
            return pairingError(AbelTunnelErrors.PROTOCOL_MISMATCH)
        }
        if (!response.ok) {
            return pairingError(response.errorCode ?: AbelTunnelErrors.INVALID_REQUEST)
        }
        val hostNodeId = response.hostNodeId
        val clientNodeId = response.clientNodeId
        val capabilities = response.hostCapabilities
        if (hostNodeId.isNullOrBlank() || clientNodeId.isNullOrBlank() || capabilities == null) {
            return pairingError(AbelTunnelErrors.INVALID_REQUEST)
        }
        if (hostNodeId != ticket.hostNodeId) {
            return pairingError(AbelTunnelErrors.INVALID_REQUEST)
        }
        val resolvedDisplayLabel = sanitizeHostLabel(response.hostLabel)
            ?: sanitizeHostLabel(ticket.hostLabel)
            ?: sanitizeHostLabel(displayLabel)
            ?: "我的电脑 · ${ticket.fingerprint.take(4)}"
        try {
            pairedHostStore.recordPairedHost(
                hostNodeId = hostNodeId,
                displayLabel = resolvedDisplayLabel,
                fingerprint = ticket.fingerprint,
                pairedAtEpochMs = nowMs(),
                capabilities = capabilities,
                addr = ticket.addr,
                relayHint = ticket.relayHint,
            )
        } catch (e: AbelTunnelException) {
            return pairingError(e.errorCode)
        } catch (e: Exception) {
            return pairingError(AbelTunnelErrors.PAIR_PERSIST_FAILED)
        }
        synchronized(stateLock) { activeHost = null }
        val reconnected = runCatching { transport.connect(endpoint) }.isSuccess
        if (reconnected) {
            synchronized(stateLock) { activeHost = hostNodeId }
        }
        return response
    }

    /** Reconnects to an already paired host without requesting or resending a pairing code. */
    fun connectPairedHost(hostNodeId: String) {
        val record = pairedHostStore.find(hostNodeId)
        if (record == null || record.revoked) {
            throw AbelTunnelException(
                AbelTunnelErrors.PEER_UNAUTHORIZED,
                AbelTunnelErrorPolicy.describe(AbelTunnelErrors.PEER_UNAUTHORIZED, developerMode()),
            )
        }
        try {
            transport.connect(
                AbelTunnelEndpoint(
                    hostNodeId = record.hostNodeId,
                    addr = record.addr,
                    relayHint = record.relayHint,
                ),
            )
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(
                AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                AbelTunnelErrorPolicy.describe(AbelTunnelErrors.TRANSPORT_UNAVAILABLE, developerMode()),
                e,
            )
        }
        synchronized(stateLock) { activeHost = record.hostNodeId }
    }

    fun call(request: AbelRpcRequest): AbelRpcResponse {
        val guardFailure = localGuardFailure(request)
        if (guardFailure != null) return errorResponse(request, guardFailure)
        val activeHostNodeId = activeHost
        if (activeHostNodeId == null || !pairedHostStore.isAuthorized(activeHostNodeId)) {
            return errorResponse(request, AbelTunnelErrors.PEER_UNAUTHORIZED)
        }
        val marker = InFlightRequest(request.requestId, request.effectTier, nowMs())
        if (inFlight.putIfAbsent(request.requestId, marker) != null) {
            return errorResponse(request, AbelTunnelErrors.INVALID_REQUEST)
        }
        try {
            var retryIndex = 0
            while (true) {
                val observedGeneration = reconnectGeneration.get()
                val raw = executeOnce(request)
                val response = if (raw.protocolVersion != AbelTunnelProtocol.PROTOCOL_VERSION) {
                    errorResponse(request, AbelTunnelErrors.PROTOCOL_MISMATCH)
                } else {
                    raw
                }
                val failureCode = failureCodeOf(response)
                if (failureCode == null) return response
                if (retryIndex < maxRetries &&
                    AbelTunnelErrorPolicy.isRetryable(failureCode, request.effectTier)
                ) {
                    val waitMs = AbelTunnelErrorPolicy.retryDelayMs(retryIndex)
                    try {
                        if (waitMs > 0L) delayMs(waitMs)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return errorResponse(request, AbelTunnelErrors.CANCELLED)
                    }
                    val reconnectFailure = reconnectBeforeRetry(request, observedGeneration)
                    if (reconnectFailure != null) return reconnectFailure
                    retryIndex++
                    continue
                }
                return response
            }
        } finally {
            inFlight.remove(request.requestId)
        }
    }

    fun cancel(requestId: String): AbelControlResult {
        val id = requestId.trim()
        if (id.isEmpty()) return controlError(AbelTunnelErrors.INVALID_REQUEST, null)
        val result = try {
            transport.cancel(id)
        } catch (e: AbelTunnelException) {
            return controlError(e.errorCode, id)
        } catch (e: Exception) {
            return controlError(AbelTunnelErrors.TRANSPORT_UNAVAILABLE, id)
        }
        if (result.protocolVersion != AbelTunnelProtocol.PROTOCOL_VERSION) {
            return controlError(AbelTunnelErrors.PROTOCOL_MISMATCH, id)
        }
        if (result.ok && result.status == AbelRpcStatus.CANCELLED) {
            inFlight.remove(id)
        }
        return result
    }

    fun estop(): AbelControlResult {
        val result = try {
            transport.estop()
        } catch (e: AbelTunnelException) {
            return controlError(e.errorCode, null)
        } catch (e: Exception) {
            return controlError(AbelTunnelErrors.TRANSPORT_UNAVAILABLE, null)
        }
        if (result.protocolVersion != AbelTunnelProtocol.PROTOCOL_VERSION) {
            return controlError(AbelTunnelErrors.PROTOCOL_MISMATCH, null)
        }
        if (result.ok && result.status == AbelRpcStatus.ESTOP_TRIGGERED) {
            inFlight.clear()
        }
        return result
    }

    /** Revokes a host locally and clears the active host if it was selected. */
    fun revokeHost(hostNodeId: String): Boolean {
        val revoked = pairedHostStore.revoke(hostNodeId)
        if (revoked) {
            synchronized(stateLock) {
                if (activeHost == hostNodeId) activeHost = null
            }
        }
        return revoked
    }

    /** Revokes all hosts locally and clears the active host selection. */
    fun revokeAllHosts(): Int {
        val count = pairedHostStore.revokeAll()
        synchronized(stateLock) { activeHost = null }
        return count
    }

    override fun close() {
        inFlight.clear()
        synchronized(stateLock) { activeHost = null }
        try {
            transport.close()
        } catch (_: Exception) {
            // Closing is best effort; fail-closed state has already been cleared.
        }
    }

    private fun reconnectBeforeRetry(
        request: AbelRpcRequest,
        expectedGeneration: Long,
    ): AbelRpcResponse? = synchronized(reconnectLock) {
        val hostNodeId = activeHost
        if (hostNodeId == null || !pairedHostStore.isAuthorized(hostNodeId)) {
            return@synchronized errorResponse(request, AbelTunnelErrors.PEER_UNAUTHORIZED)
        }
        if (reconnectGeneration.get() > expectedGeneration) {
            return@synchronized null
        }
        try {
            connectPairedHost(hostNodeId)
            reconnectGeneration.incrementAndGet()
            null
        } catch (e: AbelTunnelException) {
            errorResponse(request, e.errorCode)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            errorResponse(request, AbelTunnelErrors.CANCELLED)
        } catch (_: Exception) {
            errorResponse(request, AbelTunnelErrors.TRANSPORT_UNAVAILABLE)
        }
    }

    private fun localGuardFailure(request: AbelRpcRequest): String? {
        if (request.protocolVersion != AbelTunnelProtocol.PROTOCOL_VERSION) {
            return AbelTunnelErrors.PROTOCOL_MISMATCH
        }
        if (request.requestId.isBlank() || request.requestId.length > MAX_REQUEST_ID_CHARS) {
            return AbelTunnelErrors.INVALID_REQUEST
        }
        if (request.toolId.isBlank()) return AbelTunnelErrors.INVALID_REQUEST
        if (request.deadlineMs < 0L) return AbelTunnelErrors.INVALID_REQUEST
        if (request.effectTier == EffectTier.GATED && request.previewToken.isNullOrBlank()) {
            return AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED
        }
        return null
    }

    private fun executeOnce(request: AbelRpcRequest): AbelRpcResponse = try {
        transport.call(request)
    } catch (e: AbelTunnelException) {
        errorResponse(request, e.errorCode)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        errorResponse(request, AbelTunnelErrors.CANCELLED)
    } catch (e: CancellationException) {
        errorResponse(request, AbelTunnelErrors.CANCELLED)
    } catch (e: Exception) {
        errorResponse(request, AbelTunnelErrors.TRANSPORT_UNAVAILABLE)
    }

    private fun failureCodeOf(response: AbelRpcResponse): String? {
        if (response.ok && response.status == AbelRpcStatus.OK) return null
        return response.errorCode?.takeIf { it.isNotBlank() } ?: when (response.status) {
            AbelRpcStatus.CANCELLED -> AbelTunnelErrors.CANCELLED
            AbelRpcStatus.ESTOP_TRIGGERED -> AbelTunnelErrors.ESTOP_TRIGGERED
            else -> AbelTunnelErrors.INVALID_REQUEST
        }
    }

    private fun errorResponse(
        request: AbelRpcRequest,
        errorCode: String,
    ): AbelRpcResponse = AbelRpcResponse.error(
        requestId = request.requestId,
        errorCode = errorCode,
        message = AbelTunnelErrorPolicy.describe(errorCode, developerMode()),
    )

    private fun pairingError(errorCode: String): AbelPairingResult = AbelPairingResult.error(
        errorCode = errorCode,
        message = AbelTunnelErrorPolicy.describe(errorCode, developerMode()),
    )

    private fun controlError(errorCode: String, requestId: String?): AbelControlResult = AbelControlResult.error(
        errorCode = errorCode,
        message = AbelTunnelErrorPolicy.describe(errorCode, developerMode()),
        requestId = requestId,
    )

    companion object {
        private const val MAX_DEVICE_LABEL_CHARS = 120
        private const val MAX_REQUEST_ID_CHARS = 128
    }
}
