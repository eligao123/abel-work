package org.mobileagent.v2.app.remote.tunnel

/** Target host endpoint used when a transport establishes its tunnel. */
internal data class AbelTunnelEndpoint(
    val hostNodeId: String,
    val addr: String? = null,
    val relayHint: String? = null,
) {
    init {
        if (hostNodeId.isBlank()) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "主机标识不能为空")
        }
        if (addr?.isBlank() == true || relayHint?.isBlank() == true) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "主机地址提示无效")
        }
    }
}

/**
 * Pluggable tunnel transport contract. Implementations map these typed frames onto the real
 * transport or a test double; protocol-level failures are returned as structured results.
 */
internal interface AbelTunnelTransport {
    fun connect(endpoint: AbelTunnelEndpoint)
    fun pair(request: AbelPairRequest): AbelPairingResult
    fun call(request: AbelRpcRequest): AbelRpcResponse
    fun cancel(requestId: String): AbelControlResult
    fun estop(): AbelControlResult
    fun close()

    /** Opens a pull-based streaming RPC. Transports without streaming support fail closed. */
    fun openStream(request: AbelRpcRequest): AbelStreamOpenResult =
        AbelStreamOpenResult.Failure(ABEL_STREAM_ERR_UNSUPPORTED, "streaming not supported")

    /** Pulls the next stream event, waiting up to [timeoutMs]. */
    fun pollStream(streamHandle: Long, timeoutMs: Long): AbelStreamPollEvent =
        AbelStreamPollEvent.Error(ABEL_STREAM_ERR_UNSUPPORTED, "streaming not supported")

    /** Closes a stream handle; must be idempotent. */
    fun closeStream(streamHandle: Long) = Unit
}

/**
 * Default fail-closed transport used until the Android tunnel backend is linked. It never throws
 * for missing backend operations and consistently reports BACKEND_NOT_LINKED.
 */
internal open class UnlinkedAbelTunnelTransport : AbelTunnelTransport {
    override fun connect(endpoint: AbelTunnelEndpoint) = Unit

    override fun pair(request: AbelPairRequest): AbelPairingResult = AbelPairingResult.error(
        errorCode = AbelTunnelErrors.BACKEND_NOT_LINKED,
        message = AbelTunnelErrorPolicy.describe(AbelTunnelErrors.BACKEND_NOT_LINKED, developerMode = false),
    )

    override fun call(request: AbelRpcRequest): AbelRpcResponse = AbelRpcResponse.error(
        requestId = request.requestId,
        errorCode = AbelTunnelErrors.BACKEND_NOT_LINKED,
        message = AbelTunnelErrorPolicy.describe(AbelTunnelErrors.BACKEND_NOT_LINKED, developerMode = false),
    )

    override fun cancel(requestId: String): AbelControlResult = AbelControlResult.error(
        errorCode = AbelTunnelErrors.BACKEND_NOT_LINKED,
        message = AbelTunnelErrorPolicy.describe(AbelTunnelErrors.BACKEND_NOT_LINKED, developerMode = false),
        requestId = requestId,
    )

    override fun estop(): AbelControlResult = AbelControlResult.error(
        errorCode = AbelTunnelErrors.BACKEND_NOT_LINKED,
        message = AbelTunnelErrorPolicy.describe(AbelTunnelErrors.BACKEND_NOT_LINKED, developerMode = false),
    )

    override fun close() = Unit
}

internal class StubAbelTunnelTransport : AbelTunnelTransport by UnlinkedAbelTunnelTransport()
