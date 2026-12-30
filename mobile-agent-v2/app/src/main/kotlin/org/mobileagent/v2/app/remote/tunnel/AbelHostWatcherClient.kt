package org.mobileagent.v2.app.remote.tunnel

import org.mobileagent.v2.app.proactive.ProactiveWatcherEngine
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.util.concurrent.atomic.AtomicLong

internal const val WATCHER_ID_PATTERN = "^[a-z0-9_-]{2,48}$"
internal const val WATCHER_MIN_ALERT_LIMIT = 1
internal const val WATCHER_MAX_ALERT_LIMIT = 50

// watcher.* has no host-side preview-token issuance endpoint. The phone UI performs the
// human confirmation before calling GATED watcher RPCs, and hostd only enforces a
// non-empty preview_token for these tools (see abel-hostd/src/rpc.rs).
private const val WATCHER_UI_CONFIRMATION_PREVIEW_TOKEN = "watcher-ui-confirmed"

internal data class AbelHostScheduledWatcher(
    val watcherId: String,
    val title: String,
    val intervalSecs: Long,
    val enabled: Boolean,
    val argv: List<String>,
    val cwd: String,
    val notifyOnChangeOnly: Boolean,
    val timeoutSecs: Long,
    val lastRunMs: Long? = null,
    val nextRunMs: Long,
    val lastOutputSha256: String? = null,
    val lastSummary: String,
    val lastExitCode: Int? = null,
    val runCount: Long,
    val consecutiveFailures: Int,
)

internal data class AbelHostWatcherAlert(
    val seq: Long,
    val watcherId: String,
    val title: String,
    val summary: String,
    val outputSha256: String,
    val exitCode: Int? = null,
    val changed: Boolean,
    val createdMs: Long,
)

internal data class AbelHostWatcherAlertsPage(
    val alerts: List<AbelHostWatcherAlert>,
    val latestSeq: Long,
    val estopTriggered: Boolean,
)

internal data class AbelHostWatcherRunOutcome(
    val watcherId: String,
    val skipped: Boolean,
    val changed: Boolean,
    val alerted: Boolean,
    val alertSeq: Long? = null,
    val exitCode: Int? = null,
    val outputSha256: String? = null,
    val summary: String,
    val timedOut: Boolean,
    val estopInterrupted: Boolean,
    val consecutiveFailures: Int,
    val runCount: Long,
    val nextRunMs: Long,
)

internal data class AbelHostWatcherUpsertInput(
    val watcherId: String,
    val title: String,
    val argv: List<String>,
    val cwd: String,
    val intervalSecs: Long? = null,
    val timeoutSecs: Long? = null,
    val enabled: Boolean? = null,
    val notifyOnChangeOnly: Boolean? = null,
)

/**
 * Strongly typed client for host-side `watcher.*` RPCs. All wire field names mirror
 * `abel-hostd/src/scheduler.rs` and `abel-hostd/src/rpc.rs` byte-for-byte.
 */
internal class AbelHostWatcherClient(
    private val tunnelClient: AbelTunnelClient,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val requestIdPrefix: String = "abel-watcher",
) {
    private val requestSequence = AtomicLong(0L)

    fun listWatchers(hostNodeId: String): Pair<List<AbelHostScheduledWatcher>, Boolean> {
        val host = requireHost(hostNodeId)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_WATCHER_LIST,
        )
        val payload = requireOkPayload(response, "宿主机守望列表响应格式无效")
        val rawWatchers = payload["watchers"] as? List<*>
            ?: throw invalidRequest("宿主机守望列表响应格式无效")
        val watchers = rawWatchers.map { raw ->
            parseWatcher(raw, "宿主机守望列表响应格式无效")
        }.distinctBy { it.watcherId }
        val estopTriggered = payload["estop_triggered"] as? Boolean
            ?: throw invalidRequest("宿主机守望列表响应格式无效")
        return watchers to estopTriggered
    }

    fun fetchAlerts(
        hostNodeId: String,
        sinceSeq: Long = 0L,
        limit: Int = WATCHER_MAX_ALERT_LIMIT,
    ): AbelHostWatcherAlertsPage {
        val host = requireHost(hostNodeId)
        val boundedSinceSeq = sinceSeq.coerceAtLeast(0L)
        val boundedLimit = limit.coerceIn(WATCHER_MIN_ALERT_LIMIT, WATCHER_MAX_ALERT_LIMIT)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_WATCHER_ALERTS,
            args = linkedMapOf(
                "since_seq" to boundedSinceSeq,
                "limit" to boundedLimit,
            ),
        )
        val payload = requireOkPayload(response, "宿主机守望告警响应格式无效")
        val rawAlerts = payload["alerts"] as? List<*>
            ?: throw invalidRequest("宿主机守望告警响应格式无效")
        val alerts = rawAlerts.map { raw ->
            parseAlert(raw, "宿主机守望告警响应格式无效")
        }
        val latestSeq = requireNonNegativeLong(
            payload,
            "latest_seq",
            "宿主机守望告警响应格式无效",
        )
        val estopTriggered = payload["estop_triggered"] as? Boolean
            ?: throw invalidRequest("宿主机守望告警响应格式无效")
        return AbelHostWatcherAlertsPage(
            alerts = alerts,
            latestSeq = latestSeq,
            estopTriggered = estopTriggered,
        )
    }

    fun upsertWatcher(
        hostNodeId: String,
        input: AbelHostWatcherUpsertInput,
    ): AbelHostScheduledWatcher {
        val host = requireHost(hostNodeId)
        val watcherId = requireWatcherId(input.watcherId)
        val title = input.title.trim()
        if (title.isEmpty()) throw invalidRequest("宿主机守望名称不能为空。")
        val argv = input.argv
        if (argv.isEmpty() || argv.first().isBlank()) {
            throw invalidRequest("宿主机守望需要填写可执行命令。")
        }
        val cwd = input.cwd.trim()
        if (cwd.isEmpty()) throw invalidRequest("宿主机守望需要填写工作目录。")
        val args = linkedMapOf<String, Any?>(
            "watcher_id" to watcherId,
            "title" to title,
            "argv" to argv.toList(),
            "cwd" to cwd,
        )
        input.intervalSecs?.let { value ->
            if (value < 0L) throw invalidRequest("宿主机守望间隔无效。")
            args["interval_secs"] = value
        }
        input.timeoutSecs?.let { value ->
            if (value < 0L) throw invalidRequest("宿主机守望超时无效。")
            args["timeout_secs"] = value
        }
        input.enabled?.let { args["enabled"] = it }
        input.notifyOnChangeOnly?.let { args["notify_on_change_only"] = it }
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.GATED,
            toolId = AbelTunnelProtocol.TOOL_WATCHER_UPSERT,
            args = args,
        )
        val payload = requireOkPayload(response, "宿主机守望保存响应格式无效")
        val watcher = parseWatcher(payload["watcher"], "宿主机守望保存响应格式无效")
        if (watcher.watcherId != watcherId) {
            throw invalidRequest("宿主机守望保存响应与请求不匹配。")
        }
        return watcher
    }

    fun deleteWatcher(hostNodeId: String, watcherId: String): Boolean {
        val host = requireHost(hostNodeId)
        val id = requireWatcherId(watcherId)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.GATED,
            toolId = AbelTunnelProtocol.TOOL_WATCHER_DELETE,
            args = linkedMapOf("watcher_id" to id),
        )
        val payload = requireOkPayload(response, "宿主机守望删除响应格式无效")
        val echoed = payload["watcher_id"] as? String
            ?: throw invalidRequest("宿主机守望删除响应格式无效")
        if (echoed.trim() != id) {
            throw invalidRequest("宿主机守望删除响应与请求不匹配。")
        }
        return payload["deleted"] as? Boolean
            ?: throw invalidRequest("宿主机守望删除响应格式无效")
    }

    fun runNow(hostNodeId: String, watcherId: String): AbelHostWatcherRunOutcome {
        val host = requireHost(hostNodeId)
        val id = requireWatcherId(watcherId)
        val response = callRpc(
            hostNodeId = host,
            effectTier = EffectTier.GATED,
            toolId = AbelTunnelProtocol.TOOL_WATCHER_RUN_NOW,
            args = linkedMapOf("watcher_id" to id),
        )
        val payload = requireOkPayload(response, "宿主机守望执行响应格式无效")
        val outcome = parseRunOutcome(payload, "宿主机守望执行响应格式无效")
        if (outcome.watcherId != id) {
            throw invalidRequest("宿主机守望执行响应与请求不匹配。")
        }
        return outcome
    }

    private fun parseWatcher(raw: Any?, message: String): AbelHostScheduledWatcher {
        val obj = raw as? Map<*, *> ?: throw invalidRequest(message)
        val watcherIdRaw = obj["watcher_id"] as? String ?: throw invalidRequest(message)
        val watcherId = watcherIdRaw.trim()
        if (!isValidWatcherId(watcherId)) throw invalidRequest(message)
        val title = obj["title"] as? String ?: throw invalidRequest(message)
        val intervalSecs = requireNonNegativeLong(obj, "interval_secs", message)
        val enabled = obj["enabled"] as? Boolean ?: throw invalidRequest(message)
        val rawArgv = obj["argv"] as? List<*> ?: throw invalidRequest(message)
        val argv = rawArgv.map { item ->
            item as? String ?: throw invalidRequest(message)
        }
        val cwd = obj["cwd"] as? String ?: throw invalidRequest(message)
        val notifyOnChangeOnly = obj["notify_on_change_only"] as? Boolean
            ?: throw invalidRequest(message)
        val timeoutSecs = requireNonNegativeLong(obj, "timeout_secs", message)
        val lastRunMs = optionalNonNegativeLong(obj, "last_run_ms", message)
        val nextRunMs = requireNonNegativeLong(obj, "next_run_ms", message)
        val lastOutputSha256 = optionalString(obj, "last_output_sha256", message)
        val lastSummary = obj["last_summary"] as? String ?: throw invalidRequest(message)
        val lastExitCode = optionalInt(obj, "last_exit_code", message)
        val runCount = requireNonNegativeLong(obj, "run_count", message)
        val consecutiveFailures = requireNonNegativeInt(obj, "consecutive_failures", message)
        return AbelHostScheduledWatcher(
            watcherId = watcherId,
            title = title,
            intervalSecs = intervalSecs,
            enabled = enabled,
            argv = argv,
            cwd = cwd,
            notifyOnChangeOnly = notifyOnChangeOnly,
            timeoutSecs = timeoutSecs,
            lastRunMs = lastRunMs,
            nextRunMs = nextRunMs,
            lastOutputSha256 = lastOutputSha256,
            lastSummary = lastSummary,
            lastExitCode = lastExitCode,
            runCount = runCount,
            consecutiveFailures = consecutiveFailures,
        )
    }

    private fun parseAlert(raw: Any?, message: String): AbelHostWatcherAlert {
        val obj = raw as? Map<*, *> ?: throw invalidRequest(message)
        val seq = requireNonNegativeLong(obj, "seq", message)
        val watcherIdRaw = obj["watcher_id"] as? String ?: throw invalidRequest(message)
        val watcherId = watcherIdRaw.trim()
        if (!isValidWatcherId(watcherId)) throw invalidRequest(message)
        val title = obj["title"] as? String ?: throw invalidRequest(message)
        val summary = obj["summary"] as? String ?: throw invalidRequest(message)
        val outputSha256 = obj["output_sha256"] as? String ?: throw invalidRequest(message)
        val exitCode = optionalInt(obj, "exit_code", message)
        val changed = obj["changed"] as? Boolean ?: throw invalidRequest(message)
        val createdMs = requireNonNegativeLong(obj, "created_ms", message)
        return AbelHostWatcherAlert(
            seq = seq,
            watcherId = watcherId,
            title = title,
            summary = summary,
            outputSha256 = outputSha256,
            exitCode = exitCode,
            changed = changed,
            createdMs = createdMs,
        )
    }

    private fun parseRunOutcome(obj: Map<String, Any?>, message: String): AbelHostWatcherRunOutcome {
        val watcherIdRaw = obj["watcher_id"] as? String ?: throw invalidRequest(message)
        val watcherId = watcherIdRaw.trim()
        if (!isValidWatcherId(watcherId)) throw invalidRequest(message)
        val skipped = obj["skipped"] as? Boolean ?: throw invalidRequest(message)
        val changed = obj["changed"] as? Boolean ?: throw invalidRequest(message)
        val alerted = obj["alerted"] as? Boolean ?: throw invalidRequest(message)
        val alertSeq = optionalNonNegativeLong(obj, "alert_seq", message)
        val exitCode = optionalInt(obj, "exit_code", message)
        val outputSha256 = optionalString(obj, "output_sha256", message)
        val summary = obj["summary"] as? String ?: throw invalidRequest(message)
        val timedOut = obj["timed_out"] as? Boolean ?: throw invalidRequest(message)
        val estopInterrupted = obj["estop_interrupted"] as? Boolean
            ?: throw invalidRequest(message)
        val consecutiveFailures = requireNonNegativeInt(obj, "consecutive_failures", message)
        val runCount = requireNonNegativeLong(obj, "run_count", message)
        val nextRunMs = requireNonNegativeLong(obj, "next_run_ms", message)
        return AbelHostWatcherRunOutcome(
            watcherId = watcherId,
            skipped = skipped,
            changed = changed,
            alerted = alerted,
            alertSeq = alertSeq,
            exitCode = exitCode,
            outputSha256 = outputSha256,
            summary = summary,
            timedOut = timedOut,
            estopInterrupted = estopInterrupted,
            consecutiveFailures = consecutiveFailures,
            runCount = runCount,
            nextRunMs = nextRunMs,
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
                args = canonicalMap(args),
                previewToken = if (effectTier == EffectTier.GATED) {
                    WATCHER_UI_CONFIRMATION_PREVIEW_TOKEN
                } else {
                    null
                },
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

    private fun requireWatcherId(raw: String): String {
        val id = raw.trim()
        if (!isValidWatcherId(id)) throw invalidRequest("宿主机守望标识无效。")
        return id
    }

    private fun requireOkPayload(response: AbelRpcResponse, invalidMessage: String): Map<String, Any?> {
        if (!isOk(response)) {
            val code = errorCodeOf(response)
            throw AbelTunnelException(code, watcherFriendlyMessage(code))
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

    private fun invalidRequest(message: String): AbelTunnelException =
        AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, message)

    private fun nextRequestId(operation: String): String =
        "$requestIdPrefix-$operation-${requestSequence.incrementAndGet()}"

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
                val stringKey = key as? String
                    ?: throw invalidRequest("宿主机守望参数格式无效。")
                out[stringKey] = canonicalValue(item)
            }
            out
        }
        is Iterable<*> -> value.map { canonicalValue(it) }
        is Array<*> -> value.map { canonicalValue(it) }
        else -> throw invalidRequest("宿主机守望参数格式无效。")
    }
}

internal fun isValidWatcherId(raw: String): Boolean =
    raw.isNotEmpty() && Regex(WATCHER_ID_PATTERN).matches(raw)

internal fun watcherFriendlyMessage(errorCode: String): String = when (errorCode) {
    AbelWatcherErrors.WATCHER_UNAVAILABLE -> "主机上的守望调度器尚未启用，暂时无法使用宿主机守望。"
    AbelWatcherErrors.WATCHER_INVALID_REQUEST -> "宿主机守望请求内容无效，请检查后重试。"
    AbelWatcherErrors.WATCHER_DENIED -> "主机拒绝了该守望操作，请检查命令和工作目录是否允许。"
    AbelWatcherErrors.WATCHER_NOT_FOUND -> "主机上没有找到这个守望项。"
    AbelWatcherErrors.WATCHER_LIMIT_EXCEEDED -> "主机上的守望项数量已达上限，请先删除不再需要的守望项。"
    AbelWatcherErrors.WATCHER_BUSY -> "宿主机守望正在运行，请稍后重试。"
    AbelWatcherErrors.WATCHER_INTERNAL_ERROR -> "主机处理守望请求时出现异常，请稍后重试。"
    else -> AbelTunnelErrorPolicy.friendlyMessage(errorCode)
}

private fun requireNonNegativeLong(obj: Map<*, *>, key: String, message: String): Long {
    val value = watcherLong(obj[key]) ?: throw invalidRequestStatic(message)
    if (value < 0L) throw invalidRequestStatic(message)
    return value
}

private fun optionalNonNegativeLong(obj: Map<*, *>, key: String, message: String): Long? {
    if (!obj.containsKey(key) || obj[key] == null) return null
    val value = watcherLong(obj[key]) ?: throw invalidRequestStatic(message)
    if (value < 0L) throw invalidRequestStatic(message)
    return value
}

private fun requireNonNegativeInt(obj: Map<*, *>, key: String, message: String): Int {
    val value = watcherInt(obj[key]) ?: throw invalidRequestStatic(message)
    if (value < 0) throw invalidRequestStatic(message)
    return value
}

private fun optionalInt(obj: Map<*, *>, key: String, message: String): Int? {
    if (!obj.containsKey(key) || obj[key] == null) return null
    return watcherInt(obj[key]) ?: throw invalidRequestStatic(message)
}

private fun optionalString(obj: Map<*, *>, key: String, message: String): String? {
    if (!obj.containsKey(key) || obj[key] == null) return null
    return obj[key] as? String ?: throw invalidRequestStatic(message)
}

private fun invalidRequestStatic(message: String): AbelTunnelException =
    AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, message)

private fun watcherLong(value: Any?): Long? = when (value) {
    is JsonNumber -> value.asLongOrNull()
    is Byte -> value.toLong()
    is Short -> value.toLong()
    is Int -> value.toLong()
    is Long -> value
    is Number -> value.toLong()
    else -> null
}

private fun watcherInt(value: Any?): Int? {
    val longValue = watcherLong(value) ?: return null
    return if (longValue in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) longValue.toInt() else null
}

/** Process-local bridge between the paired-host controller and the proactive watcher engine. */
internal object AbelHostWatcherBridge {
    @Volatile
    private var controller: AbelWorkTunnelController? = null

    fun install(controller: AbelWorkTunnelController) {
        this.controller = controller
    }

    fun uninstall(controller: AbelWorkTunnelController) {
        if (this.controller === controller) this.controller = null
    }

    fun syncHostAlertsIfConnected(engine: ProactiveWatcherEngine): Int {
        val current = controller ?: return 0
        return runCatching { current.syncHostWatcherAlerts(engine) }.getOrDefault(0)
    }
}