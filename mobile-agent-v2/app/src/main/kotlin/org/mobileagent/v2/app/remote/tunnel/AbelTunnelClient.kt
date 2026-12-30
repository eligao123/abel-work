package org.mobileagent.v2.app.remote.tunnel

import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Typed approval stream event carried by `approval.subscribe`. */
internal sealed class HostApprovalStreamEvent {
    data class Pending(val event: HostApprovalPendingEvent) : HostApprovalStreamEvent()
    data class Resolved(val event: HostApprovalResolvedEvent) : HostApprovalStreamEvent()
}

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
    private val requestSequence = AtomicLong(0L)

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
        strongboxPubkeySpkiB64: String? = null,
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
            strongboxPubkeySpkiB64 = strongboxPubkeySpkiB64?.trim()?.takeIf { it.isNotEmpty() },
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

    fun planStart(request: HostPlanStartRequest): HostPlanStartResponse {
        val response = call(
            AbelRpcRequest(
                requestId = nextRequestId("plan-start"),
                effectTier = EffectTier.GATED,
                toolId = AbelTunnelProtocol.TOOL_PLAN_START,
                args = request.toJsonObject(),
            ),
        )
        return HostPlanStartResponse.fromJsonObject(requireOkPayload(response, "规划启动失败"))
    }

    fun planApprove(request: HostPlanApproveRequest): HostPlanApproveResponse {
        val response = call(
            AbelRpcRequest(
                requestId = nextRequestId("plan-approve"),
                effectTier = EffectTier.GATED,
                toolId = AbelTunnelProtocol.TOOL_PLAN_APPROVE,
                args = request.toJsonObject(),
            ),
        )
        return HostPlanApproveResponse.fromJsonObject(requireOkPayload(response, "规划审批失败"))
    }

    fun approvalDecide(request: HostApprovalDecideRequest): HostApprovalDecideResponse {
        val response = call(
            AbelRpcRequest(
                requestId = nextRequestId("approval-decide"),
                effectTier = EffectTier.GATED,
                toolId = AbelTunnelProtocol.TOOL_APPROVAL_DECIDE,
                args = request.toJsonObject(),
            ),
        )
        return HostApprovalDecideResponse.fromJsonObject(requireOkPayload(response, "审批决定失败"))
    }

    /**
     * Pulls `plan.event` frames from the host `plan.subscribe` stream until a terminal stage
     * (`FROZEN` / `BLOCKED` / `FAILED`), cancellation, or stream close. Returns true when a
     * terminal stage was observed.
     */
    fun planSubscribe(
        planId: String,
        onEvent: (HostPlanStreamEvent) -> Unit,
        isCancelled: () -> Boolean = { false },
        pollTimeoutMs: Long = DEFAULT_STREAM_POLL_TIMEOUT_MS,
    ): Boolean {
        val id = planId.trim()
        if (id.isEmpty()) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "规划编号无效")
        }
        return pullStream(
            toolId = AbelTunnelProtocol.TOOL_PLAN_SUBSCRIBE,
            args = linkedMapOf("plan_id" to id),
            requestId = nextRequestId("plan-sub"),
            pollTimeoutMs = pollTimeoutMs,
            isCancelled = isCancelled,
        ) { tail ->
            val event = decodePlanEvent(tail)
            if (event.planId != id) {
                throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "规划事件与当前计划不匹配")
            }
            onEvent(event)
            if (event.stage == PlanStage.FROZEN ||
                event.stage == PlanStage.BLOCKED ||
                event.stage == PlanStage.FAILED
            ) {
                PullFrameResult.TERMINAL
            } else {
                PullFrameResult.CONTINUE
            }
        }
    }

    fun approvalSubscribe(
        onEvent: (HostApprovalStreamEvent) -> Unit,
        approvalId: String? = null,
        isCancelled: () -> Boolean = { false },
        pollTimeoutMs: Long = DEFAULT_STREAM_POLL_TIMEOUT_MS,
    ): Boolean {
        val args = linkedMapOf<String, Any?>()
        approvalId?.trim()?.takeIf { it.isNotEmpty() }?.let { args["approval_id"] = it }
        return pullStream(
            toolId = AbelTunnelProtocol.TOOL_APPROVAL_SUBSCRIBE,
            args = args,
            requestId = nextRequestId("approval-sub"),
            pollTimeoutMs = pollTimeoutMs,
            isCancelled = isCancelled,
        ) { tail ->
            onEvent(decodeApprovalEvent(tail))
            PullFrameResult.CONTINUE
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
        // MCP has no host preview-token endpoint in H5b: phone-side L2 human approval is
        // enforced by HostMcpToolCatalogAdapter, while the host still requires paired peer +
        // effect_tier=gated + strict server/tool allowlists for mcp.call_tool.
        // agent.run / agent.cancel follow abel-hostd/src/rpc.rs: no host preview_token is issued;
        // paired peer + effect_tier=gated + explicit phone confirmation dialog gate them.
        if (request.effectTier == EffectTier.GATED &&
            request.previewToken.isNullOrBlank() &&
            request.toolId != AbelTunnelProtocol.TOOL_MCP_CALL_TOOL &&
            request.toolId != AbelTunnelProtocol.TOOL_AGENT_RUN &&
            request.toolId != AbelTunnelProtocol.TOOL_AGENT_CANCEL &&
            request.toolId !in SIGNATURE_AUTHORIZED_GATED_TOOLS
        ) {
            return AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED
        }
        return null
    }

    private enum class PullFrameResult { CONTINUE, TERMINAL }

    private fun requireOkPayload(
        response: AbelRpcResponse,
        fallbackMessage: String,
    ): Map<String, Any?> {
        if (!response.ok || response.status != AbelRpcStatus.OK) {
            val code = response.errorCode?.takeIf { it.isNotBlank() }
                ?: AbelTunnelErrors.INVALID_REQUEST
            val message = response.message?.takeIf { it.isNotBlank() } ?: fallbackMessage
            throw AbelTunnelException(code, message)
        }
        return response.payloadObject()
            ?: throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "响应数据格式无效")
    }

    private fun pullStream(
        toolId: String,
        args: Map<String, Any?>,
        requestId: String,
        pollTimeoutMs: Long,
        isCancelled: () -> Boolean,
        onFrame: (JobTailResult) -> PullFrameResult,
    ): Boolean {
        val hostNodeId = activeHost
        if (hostNodeId == null || !pairedHostStore.isAuthorized(hostNodeId)) {
            throw AbelTunnelException(
                AbelTunnelErrors.PEER_UNAUTHORIZED,
                AbelTunnelErrorPolicy.describe(AbelTunnelErrors.PEER_UNAUTHORIZED, developerMode()),
            )
        }
        val request = AbelRpcRequest(
            requestId = requestId,
            effectTier = EffectTier.READ_ONLY,
            toolId = toolId,
            args = args,
        )
        val opened = try {
            transport.openStream(request)
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(
                AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                AbelTunnelErrorPolicy.describe(AbelTunnelErrors.TRANSPORT_UNAVAILABLE, developerMode()),
                e,
            )
        }
        val handle = when (opened) {
            is AbelStreamOpenResult.Opened -> opened.streamHandle
            is AbelStreamOpenResult.Failure -> throw AbelTunnelException(
                opened.errorCode,
                opened.message.ifBlank {
                    AbelTunnelErrorPolicy.describe(opened.errorCode, developerMode())
                },
            )
        }
        try {
            val timeout = pollTimeoutMs.coerceAtLeast(1L)
            while (true) {
                if (isCancelled()) return false
                val event = try {
                    transport.pollStream(handle, timeout)
                } catch (e: AbelTunnelException) {
                    throw e
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                } catch (e: Exception) {
                    throw AbelTunnelException(
                        AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                        AbelTunnelErrorPolicy.describe(
                            AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                            developerMode(),
                        ),
                        e,
                    )
                }
                when (event) {
                    is AbelStreamPollEvent.Frame -> {
                        if (onFrame(event.tail) == PullFrameResult.TERMINAL) return true
                    }
                    is AbelStreamPollEvent.Lagged -> Unit
                    AbelStreamPollEvent.Timeout -> Unit
                    AbelStreamPollEvent.Closed -> return false
                    is AbelStreamPollEvent.Error -> throw AbelTunnelException(
                        event.code,
                        event.message.ifBlank {
                            AbelTunnelErrorPolicy.describe(event.code, developerMode())
                        },
                    )
                }
            }
        } finally {
            try {
                transport.closeStream(handle)
            } catch (_: Exception) {
                // Closing a finished stream handle is best effort.
            }
        }
    }

    private fun decodePlanEvent(tail: JobTailResult): HostPlanStreamEvent {
        tail.streamPayload?.let { payload ->
            return try {
                HostPlanStreamEvent.fromJsonObject(payload)
            } catch (e: AbelTunnelException) {
                throw e
            } catch (e: Exception) {
                throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "规划进度事件格式无效", e)
            }
        }
        val chunk = tail.chunk.trim()
        if (chunk.startsWith("{")) return HostPlanStreamEvent.parse(chunk)
        throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "规划进度事件格式无效")
    }

    private fun decodeApprovalEvent(tail: JobTailResult): HostApprovalStreamEvent {
        val payload = tail.streamPayload
        if (payload != null) {
            return when (payload["event"] as? String) {
                AbelTunnelProtocol.EVENT_APPROVAL_PENDING ->
                    HostApprovalStreamEvent.Pending(HostApprovalPendingEvent.fromJsonObject(payload))
                AbelTunnelProtocol.EVENT_APPROVAL_RESOLVED ->
                    HostApprovalStreamEvent.Resolved(HostApprovalResolvedEvent.fromJsonObject(payload))
                else -> throw AbelTunnelException(
                    AbelTunnelErrors.INVALID_REQUEST,
                    "审批流事件格式无效",
                )
            }
        }
        val chunk = tail.chunk.trim()
        if (chunk.startsWith("{")) {
            val resolved = runCatching { HostApprovalResolvedEvent.parse(chunk) }.getOrNull()
            if (resolved != null) return HostApprovalStreamEvent.Resolved(resolved)
            return HostApprovalStreamEvent.Pending(HostApprovalPendingEvent.parse(chunk))
        }
        throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "审批流事件格式无效")
    }

    private fun nextRequestId(prefix: String): String =
        "abel-w1-$prefix-${requestSequence.incrementAndGet()}"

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
        private const val DEFAULT_STREAM_POLL_TIMEOUT_MS = 250L
        private val SIGNATURE_AUTHORIZED_GATED_TOOLS = setOf(
            AbelTunnelProtocol.TOOL_PLAN_START,
            AbelTunnelProtocol.TOOL_PLAN_APPROVE,
            AbelTunnelProtocol.TOOL_APPROVAL_DECIDE,
        )
    }
}
