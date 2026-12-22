package org.mobileagent.v2.app.remote.tunnel

import java.util.concurrent.atomic.AtomicLong

/** Outcome of reconciling a gated start whose acknowledgement may have been lost. */
internal sealed class ReconcileResult {
    data class Recovered(val status: JobStatusResult) : ReconcileResult()
    object NotCreated : ReconcileResult()
    data class Failed(val errorCode: String, val message: String) : ReconcileResult()
}

/** Redacted subset of host.doctor used only for read-only capability summaries. */
internal data class AbelHostDoctorSnapshot(
    val ok: Boolean,
    val version: String,
    val os: String,
    val arch: String,
) {
    companion object {
        internal fun fromJsonObject(obj: Map<String, Any?>): AbelHostDoctorSnapshot = AbelHostDoctorSnapshot(
            ok = obj["ok"] as? Boolean ?: throw IllegalArgumentException("invalid ok"),
            version = obj["version"] as? String ?: "",
            os = obj["os"] as? String ?: "",
            arch = obj["arch"] as? String ?: "",
        )
    }
}

/**
 * High-level coordinator for asynchronous host jobs. Reuses [AbelTunnelClient] so gated calls stay
 * fail-closed (never auto-retried), while read-only status/tail/list calls keep the existing
 * bounded reconnect behavior. Preview tokens, argv, and log chunks are never persisted or logged.
 */
internal class AbelHostJobClient(
    private val tunnelClient: AbelTunnelClient,
    private val jobStore: ActiveHostJobStore = ActiveHostJobStore(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val requestIdPrefix: String = "abel-job",
    private val streamTransport: AbelTunnelTransport? = null,
) {
    private val requestSequence = AtomicLong(0L)

    fun previewJob(
        hostNodeId: String,
        argv: List<String>,
        cwd: String,
        maxRuntimeSec: Long? = null,
        label: String? = null,
    ): JobPreviewResult {
        val request = try {
            JobPreviewRequest(
                argv = argv,
                cwd = cwd,
                maxRuntimeSec = maxRuntimeSec,
                label = label,
            )
        } catch (_: Exception) {
            throw invalidRequest()
        }
        return previewJob(hostNodeId, request)
    }

    fun previewJob(hostNodeId: String, request: JobPreviewRequest): JobPreviewResult {
        val host = requireHost(hostNodeId)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.DRY_RUN,
            toolId = AbelTunnelProtocol.TOOL_JOB_PREVIEW,
            args = request.toArgs(),
        )
        val payload = requireOkPayload(response)
        return parsePayload("任务预览响应格式无效") {
            JobPreviewResult.fromJsonObject(payload)
        }
    }

    fun startJob(
        hostNodeId: String,
        previewToken: String,
        clientJobKey: String,
        argv: List<String>,
        cwd: String,
        maxRuntimeSec: Long? = null,
        label: String? = null,
    ): JobStartResult {
        if (previewToken.isBlank()) {
            throw AbelTunnelException(
                AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED,
                friendly(AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED),
            )
        }
        val request = try {
            JobStartRequest(
                clientJobKey = clientJobKey,
                argv = argv,
                cwd = cwd,
                maxRuntimeSec = maxRuntimeSec,
                label = label,
            )
        } catch (_: Exception) {
            throw invalidRequest()
        }
        return startJob(hostNodeId, previewToken, request)
    }

    fun startJob(
        hostNodeId: String,
        previewToken: String,
        request: JobStartRequest,
    ): JobStartResult {
        val host = requireHost(hostNodeId)
        val token = previewToken.trim()
        if (token.isEmpty()) {
            throw AbelTunnelException(
                AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED,
                friendly(AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED),
            )
        }
        val clientJobKey = request.clientJobKey.trim()
        if (clientJobKey.isEmpty()) throw invalidRequest()
        if (jobStore.findByClientJobKey(host, clientJobKey) != null) {
            throw AbelTunnelException(
                AbelTunnelErrors.JOB_DUPLICATE_CLIENT_KEY,
                friendly(AbelTunnelErrors.JOB_DUPLICATE_CLIENT_KEY),
            )
        }
        selectHost(host)
        val response = tunnelClient.call(
            AbelRpcRequest(
                requestId = nextRequestId("start"),
                effectTier = EffectTier.GATED,
                toolId = AbelTunnelProtocol.TOOL_JOB_START,
                args = request.toArgs(),
                previewToken = token,
            ),
        )
        val payload = requireOkPayload(response)
        val started = parsePayload("任务启动响应格式无效") {
            JobStartResult.fromJsonObject(payload)
        }
        if (started.clientJobKey != clientJobKey) throw invalidRequest()
        val updatedAt = maxOf(started.startedAtMs, nowMs())
        val record = ActiveHostJobRecord(
            jobId = started.jobId,
            clientJobKey = started.clientJobKey,
            hostNodeId = host,
            label = request.label,
            state = started.state,
            nextOffset = 0L,
            startedAtMs = started.startedAtMs,
            updatedAtMs = updatedAt,
            endedAtMs = null,
            exitCode = null,
            terminationReason = null,
            logTruncated = false,
        )
        jobStore.upsert(record)
        return started
    }

    /**
     * Read-only reconciliation after a gated start may have lost its acknowledgement. Never
     * resends job.start; the existing read-only retry/reconnect policy applies.
     */
    fun reconcileStartByClientJobKey(
        hostNodeId: String,
        clientJobKey: String,
        label: String? = null,
    ): ReconcileResult {
        val host = hostNodeId.trim()
        val key = clientJobKey.trim()
        if (host.isEmpty() || key.isEmpty()) return reconcileFailed(AbelTunnelErrors.INVALID_REQUEST)
        return try {
            selectHost(host)
            val response = tunnelClient.call(
                AbelRpcRequest(
                    requestId = nextRequestId("reconcile"),
                    effectTier = EffectTier.READ_ONLY,
                    toolId = AbelTunnelProtocol.TOOL_JOB_STATUS,
                    args = linkedMapOf("client_job_key" to key),
                ),
            )
            if (!isOk(response)) {
                val code = errorCodeOf(response)
                if (code == AbelTunnelErrors.JOB_NOT_FOUND) {
                    return ReconcileResult.NotCreated
                }
                return reconcileFailed(code)
            }
            val payload = response.payloadObject()
                ?: return reconcileFailed(AbelTunnelErrors.INVALID_REQUEST)
            val status = try {
                JobStatusResult.fromJsonObject(payload)
            } catch (_: Exception) {
                return reconcileFailed(AbelTunnelErrors.INVALID_REQUEST)
            }
            if (status.clientJobKey != key) {
                return reconcileFailed(AbelTunnelErrors.INVALID_REQUEST)
            }
            syncStatusRecord(host, status, label)
            ReconcileResult.Recovered(status)
        } catch (e: AbelTunnelException) {
            if (e.errorCode == AbelTunnelErrors.JOB_NOT_FOUND) {
                ReconcileResult.NotCreated
            } else {
                reconcileFailed(e.errorCode)
            }
        } catch (_: Exception) {
            reconcileFailed(AbelTunnelErrors.TRANSPORT_UNAVAILABLE)
        }
    }

    fun pollStatus(hostNodeId: String, jobId: String): JobStatusResult {
        val host = requireHost(hostNodeId)
        val id = requireJobId(jobId)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_JOB_STATUS,
            args = linkedMapOf("job_id" to id),
        )
        val payload = requireOkPayload(response)
        val status = parsePayload("任务状态响应格式无效") {
            JobStatusResult.fromJsonObject(payload)
        }
        if (status.jobId != id) throw invalidRequest()
        syncStatusRecord(host, status, label = null)
        return status
    }

    fun tailJob(
        hostNodeId: String,
        jobId: String,
        maxBytes: Int = DEFAULT_TAIL_MAX_BYTES,
        offset: Long? = null,
    ): JobTailResult {
        val host = requireHost(hostNodeId)
        val id = requireJobId(jobId)
        val existing = jobStore.findByJobId(id)
        val requestedOffset = when {
            offset != null && offset < 0L -> throw invalidRequest()
            offset != null -> offset
            else -> existing?.nextOffset ?: 0L
        }
        val boundedMaxBytes = maxBytes.coerceIn(MIN_TAIL_MAX_BYTES, MAX_TAIL_MAX_BYTES)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_JOB_TAIL,
            args = linkedMapOf(
                "job_id" to id,
                "offset" to requestedOffset,
                "max_bytes" to boundedMaxBytes,
            ),
        )
        val payload = requireOkPayload(response)
        val tail = parsePayload("任务日志响应格式无效") {
            JobTailResult.fromJsonObject(payload)
        }
        if (tail.jobId != id) throw invalidRequest()
        jobStore.advanceOffset(
            jobId = id,
            nextOffset = tail.nextOffset,
            state = tail.state,
            logTruncated = tail.logTruncated,
            updatedAtMs = maxOf(nowMs(), existing?.updatedAtMs ?: 0L),
        )
        return tail
    }

    /** Checks whether the host manifest advertises the streaming `job.subscribe` capability. */
    fun supportsJobSubscribe(manifest: AbelHostManifestSnapshot?): Boolean =
        manifest?.rpcs?.any { it.toolId == AbelTunnelProtocol.TOOL_JOB_SUBSCRIBE } == true

    /**
     * Opens a read-only `job.subscribe` stream for [jobId] starting at the saved ledger cursor.
     * Returns the native stream handle used by [pollJobSubscribeStream] and [closeJobSubscribeStream].
     */
    fun openJobSubscribeStream(
        hostNodeId: String,
        jobId: String,
        offset: Long? = null,
        maxBytes: Int = DEFAULT_SUBSCRIBE_MAX_BYTES,
        batchMs: Long = DEFAULT_SUBSCRIBE_BATCH_MS,
    ): Long {
        val host = requireHost(hostNodeId)
        val id = requireJobId(jobId)
        val resolvedOffset = offset ?: jobStore.findByJobId(id)?.nextOffset ?: 0L
        if (resolvedOffset < 0L) throw invalidRequest()
        val boundedMaxBytes = maxBytes.coerceIn(MIN_SUBSCRIBE_MAX_BYTES, MAX_SUBSCRIBE_MAX_BYTES)
        val boundedBatchMs = batchMs.coerceIn(MIN_SUBSCRIBE_BATCH_MS, MAX_SUBSCRIBE_BATCH_MS)
        val transport = streamTransport ?: throw AbelTunnelException(
            ABEL_STREAM_ERR_UNSUPPORTED,
            "streaming not supported",
        )
        val request = AbelRpcRequest(
            requestId = nextRequestId("subscribe"),
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_JOB_SUBSCRIBE,
            args = linkedMapOf(
                "job_id" to id,
                "offset" to resolvedOffset,
                "max_bytes" to boundedMaxBytes,
                "batch_ms" to boundedBatchMs,
            ),
        )
        selectHost(host)
        return when (val result = transport.openStream(request)) {
            is AbelStreamOpenResult.Opened -> result.streamHandle
            is AbelStreamOpenResult.Failure -> throw AbelTunnelException(
                result.errorCode,
                result.message.ifBlank { friendly(result.errorCode) },
            )
        }
    }

    /**
     * Pulls the next stream event and keeps the persisted read cursor monotonic when a valid
     * frame arrives.
     */
    fun pollJobSubscribeStream(
        streamHandle: Long,
        timeoutMs: Long = DEFAULT_SUBSCRIBE_POLL_TIMEOUT_MS,
    ): AbelStreamPollEvent {
        val transport = streamTransport ?: return AbelStreamPollEvent.Error(
            ABEL_STREAM_ERR_UNSUPPORTED,
            "streaming not supported",
        )
        val event = try {
            transport.pollStream(streamHandle, timeoutMs)
        } catch (e: AbelTunnelException) {
            return AbelStreamPollEvent.Error(e.errorCode, e.message ?: friendly(e.errorCode))
        } catch (_: Exception) {
            return AbelStreamPollEvent.Error(
                AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                friendly(AbelTunnelErrors.TRANSPORT_UNAVAILABLE),
            )
        }
        if (event is AbelStreamPollEvent.Frame) {
            val tail = event.tail
            val existing = jobStore.findByJobId(tail.jobId)
            jobStore.advanceOffset(
                jobId = tail.jobId,
                nextOffset = tail.nextOffset,
                state = tail.state,
                logTruncated = tail.logTruncated,
                updatedAtMs = maxOf(nowMs(), existing?.updatedAtMs ?: 0L),
            )
        }
        return event
    }

    /** Idempotently closes a stream handle opened by [openJobSubscribeStream]. */
    fun closeJobSubscribeStream(streamHandle: Long) {
        if (streamHandle <= 0L) return
        val transport = streamTransport ?: return
        try {
            transport.closeStream(streamHandle)
        } catch (_: Exception) {
            // Closing is best effort.
        }
    }

    fun cancelJob(hostNodeId: String, jobId: String, reason: String? = null): JobCancelResult {
        val host = requireHost(hostNodeId)
        val id = requireJobId(jobId)
        val args = linkedMapOf<String, Any?>("job_id" to id)
        val safeReason = reason?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_REASON_CHARS)
        if (safeReason != null) args["reason"] = safeReason
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.DRY_RUN,
            toolId = AbelTunnelProtocol.TOOL_JOB_CANCEL,
            args = args,
        )
        val payload = requireOkPayload(response)
        val cancelled = parsePayload("任务取消响应格式无效") {
            JobCancelResult.fromJsonObject(payload)
        }
        if (cancelled.jobId != id) throw invalidRequest()
        val existing = jobStore.findByJobId(cancelled.jobId)
        if (existing != null) {
            jobStore.upsert(
                existing.copy(
                    state = cancelled.state,
                    updatedAtMs = maxOf(existing.updatedAtMs, nowMs()),
                    endedAtMs = cancelled.endedAtMs ?: existing.endedAtMs,
                ),
            )
        }
        return cancelled
    }

    fun listJobs(hostNodeId: String, limit: Int = DEFAULT_LIST_LIMIT): List<JobSummary> {
        val host = requireHost(hostNodeId)
        val boundedLimit = when {
            limit <= 0 -> DEFAULT_LIST_LIMIT
            limit > MAX_LIST_LIMIT -> MAX_LIST_LIMIT
            else -> limit
        }
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_JOB_LIST,
            args = linkedMapOf("limit" to boundedLimit),
        )
        val payload = requireOkPayload(response)
        return parsePayload("任务列表响应格式无效") {
            parseJobSummaries(payload)
        }
    }

    /** Read-only host manifest fetch. Never requires a preview token or triggers approval. */
    fun fetchHostManifest(hostNodeId: String): AbelHostManifestSnapshot {
        val host = requireHost(hostNodeId)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_HOST_MANIFEST,
        )
        val payload = requireOkPayload(response)
        return parsePayload("主机能力信息格式无效") {
            AbelHostManifestSnapshot.fromJsonObject(payload)
        }
    }

    /** Read-only health summary fetch. The returned model drops raw paths, checks and diagnostics. */
    fun fetchHostDoctor(hostNodeId: String): AbelHostDoctorSnapshot {
        val host = requireHost(hostNodeId)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_DOCTOR,
        )
        val payload = requireOkPayload(response)
        return parsePayload("主机状态信息格式无效") {
            AbelHostDoctorSnapshot.fromJsonObject(payload)
        }
    }

    private fun syncStatusRecord(hostNodeId: String, status: JobStatusResult, label: String?) {
        val existing = jobStore.findByJobId(status.jobId)
            ?: jobStore.findByClientJobKey(hostNodeId, status.clientJobKey)
        jobStore.upsert(
            ActiveHostJobRecord(
                jobId = status.jobId,
                clientJobKey = status.clientJobKey,
                hostNodeId = hostNodeId,
                label = label ?: existing?.label,
                state = status.state,
                nextOffset = existing?.nextOffset ?: 0L,
                startedAtMs = status.startedAtMs,
                updatedAtMs = status.updatedAtMs,
                endedAtMs = status.endedAtMs,
                exitCode = status.exitCode,
                terminationReason = status.terminationReason,
                logTruncated = status.logTruncated,
            ),
        )
    }

    private fun callRpc(
        hostNodeId: String,
        effectTier: EffectTier,
        toolId: String,
        args: Map<String, Any?> = emptyMap(),
    ): AbelRpcResponse {
        selectHost(hostNodeId)
        return tunnelClient.call(
            AbelRpcRequest(
                requestId = nextRequestId(effectTier.wire),
                effectTier = effectTier,
                toolId = toolId,
                args = args,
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
        if (host.isEmpty()) throw invalidRequest()
        return host
    }

    private fun requireJobId(jobId: String): String {
        val id = jobId.trim()
        if (id.isEmpty()) throw invalidRequest()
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
            throw AbelTunnelException(code, friendly(code))
        }
        return response.payloadObject() ?: throw invalidRequest()
    }

    private fun reconcileFailed(errorCode: String): ReconcileResult.Failed =
        ReconcileResult.Failed(errorCode, friendly(errorCode))

    private fun friendly(errorCode: String): String =
        AbelTunnelErrorPolicy.friendlyMessage(errorCode)

    private fun invalidRequest(): AbelTunnelException = AbelTunnelException(
        AbelTunnelErrors.INVALID_REQUEST,
        friendly(AbelTunnelErrors.INVALID_REQUEST),
    )

    private inline fun <T> parsePayload(invalidMessage: String, block: () -> T): T = try {
        block()
    } catch (_: Exception) {
        throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, invalidMessage)
    }

    private fun nextRequestId(operation: String): String =
        "$requestIdPrefix-$operation-${requestSequence.incrementAndGet()}"

    companion object {
        const val DEFAULT_TAIL_MAX_BYTES = 16_384
        const val MIN_TAIL_MAX_BYTES = 1_024
        const val MAX_TAIL_MAX_BYTES = 32_768
        const val DEFAULT_LIST_LIMIT = 20
        const val MAX_LIST_LIMIT = 100
        const val DEFAULT_SUBSCRIBE_MAX_BYTES = 16_384
        const val MIN_SUBSCRIBE_MAX_BYTES = 1
        const val MAX_SUBSCRIBE_MAX_BYTES = 32_768
        const val DEFAULT_SUBSCRIBE_BATCH_MS = 100L
        const val MIN_SUBSCRIBE_BATCH_MS = 20L
        const val MAX_SUBSCRIBE_BATCH_MS = 500L
        const val DEFAULT_SUBSCRIBE_POLL_TIMEOUT_MS = 1_000L
        private const val MAX_REASON_CHARS = 200
    }
}
