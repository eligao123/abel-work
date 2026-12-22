package org.mobileagent.v2.app.remote.tunnel

import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import java.util.Locale

/** Wire-level constants and the complete protocol error alphabet shared with abel-hostd Batch 2A. */
internal object AbelTunnelProtocol {
    const val ALPN = "/abel/hostd/v1"
    const val PROTOCOL_VERSION = 1
    const val MAX_FRAME_BYTES = 256 * 1024
    const val PAIRING_SCHEMA = "abel-hostd.pairing.v1"
    const val TICKET_LINK_PREFIX = "abel://p1/"
    const val MAX_TICKET_INPUT_CHARS = 64 * 1024
    const val PAIRED_HOSTS_SCHEMA = "abel-tunnel.paired-hosts.v1"
    const val ACTIVE_HOST_JOBS_SCHEMA = "abel-tunnel.active-host-jobs.v1"
    const val TYPE_PAIR = "pair"
    const val TYPE_PAIR_RESULT = "pair_result"
    const val TYPE_RPC_RESPONSE = "rpc_response"
    const val TYPE_CONTROL_CANCEL = "CANCEL"
    const val TYPE_CONTROL_ESTOP = "ESTOP"
    const val TYPE_CONTROL_RESULT = "control_result"
    const val TOOL_PING = "host.ping"
    const val TOOL_DOCTOR = "host.doctor"
    const val TOOL_HOST_MANIFEST = "host.manifest"
    const val TOOL_SLEEP = "host.sleep"
    const val TOOL_JOB_PREVIEW = "job.preview"
    const val TOOL_JOB_START = "job.start"
    const val TOOL_JOB_STATUS = "job.status"
    const val TOOL_JOB_TAIL = "job.tail"
    const val TOOL_JOB_SUBSCRIBE = "job.subscribe"
    const val TOOL_JOB_CANCEL = "job.cancel"
    const val TOOL_JOB_LIST = "job.list"
    const val TOOL_EXT_LIST = "ext.list"
    const val TOOL_EXT_PREVIEW = "ext.preview"
    const val TOOL_EXT_INVOKE = "ext.invoke"
    const val EXT_ID_DESKTOP_EYE = "desktop-eye"
    const val EXT_CAPABILITY_DESKTOP_READ = "desktop_read"
    const val MAX_SLEEP_MS = 60_000L
    const val DEFAULT_DEADLINE_MS = 30_000L
    const val MAX_TTL_SECS = 3_600L
    val PAIR_TOKEN_REGEX = Regex("[0-9a-f]{64}")
    val FINGERPRINT_REGEX = Regex("[0-9a-f]{8}")
    val SUPPORTED_TIERS = listOf("read_only", "dry_run", "gated")

    fun normalizeTicketInput(raw: String): String = normalizePairingTicketInput(raw)
}

internal fun normalizeTicketInput(raw: String): String = normalizePairingTicketInput(raw)

private fun invalidTicketInput(cause: Throwable? = null): AbelTunnelException =
    AbelTunnelException(
        AbelTunnelErrors.PAIR_CODE_INVALID,
        "配对码格式不正确，请复制电脑端显示的完整配对链接或配对码后重试。",
        cause,
    )

private fun normalizePairingTicketInput(raw: String): String {
    if (raw.length > AbelTunnelProtocol.MAX_TICKET_INPUT_CHARS) throw invalidTicketInput()
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) throw invalidTicketInput()
    if (trimmed.startsWith("{")) return trimmed
    if (!trimmed.startsWith(AbelTunnelProtocol.TICKET_LINK_PREFIX, ignoreCase = true)) {
        throw invalidTicketInput()
    }
    val payload = trimmed.substring(AbelTunnelProtocol.TICKET_LINK_PREFIX.length)
    if (payload.isEmpty() || payload.contains('=')) throw invalidTicketInput()
    val bytes = try {
        Base64.getUrlDecoder().decode(payload)
    } catch (e: IllegalArgumentException) {
        throw invalidTicketInput(e)
    }
    val decoded = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
            .trim()
    } catch (e: CharacterCodingException) {
        throw invalidTicketInput(e)
    }
    if (decoded.isEmpty() || !decoded.startsWith("{")) throw invalidTicketInput()
    try {
        ABEL_JSON.parseObject(decoded)
    } catch (e: Exception) {
        throw invalidTicketInput(e)
    }
    return decoded
}

internal object AbelTunnelErrors {
    const val PROTOCOL_MISMATCH = "PROTOCOL_MISMATCH"
    const val PREVIEW_TOKEN_REQUIRED = "PREVIEW_TOKEN_REQUIRED"
    const val PEER_UNAUTHORIZED = "PEER_UNAUTHORIZED"
    const val PAIR_CODE_INVALID = "PAIR_CODE_INVALID"
    const val PAIR_CODE_EXPIRED = "PAIR_CODE_EXPIRED"
    const val PAIR_PERSIST_FAILED = "PAIR_PERSIST_FAILED"
    const val CANCELLED = "CANCELLED"
    const val ESTOP_TRIGGERED = "ESTOP_TRIGGERED"
    const val DEADLINE_EXCEEDED = "DEADLINE_EXCEEDED"
    const val TOOL_NOT_FOUND = "TOOL_NOT_FOUND"
    const val INVALID_REQUEST = "INVALID_REQUEST"
    const val FRAME_TOO_LARGE = "FRAME_TOO_LARGE"
    const val TRANSPORT_UNAVAILABLE = "TRANSPORT_UNAVAILABLE"
    const val CONNECT_TIMEOUT = "CONNECT_TIMEOUT"
    const val STREAM_RESET = "STREAM_RESET"
    const val STALE_CONNECTION = "STALE_CONNECTION"
    const val ARGV_DENIED = "ARGV_DENIED"
    const val BACKEND_NOT_LINKED = "BACKEND_NOT_LINKED"
    const val DOCTOR_FAILED = "DOCTOR_FAILED"
    const val JOB_NOT_FOUND = "JOB_NOT_FOUND"
    const val JOB_LIMIT_EXCEEDED = "JOB_LIMIT_EXCEEDED"
    const val JOB_CWD_DENIED = "JOB_CWD_DENIED"
    const val PREVIEW_MISMATCH = "PREVIEW_MISMATCH"
    const val JOB_DUPLICATE_CLIENT_KEY = "JOB_DUPLICATE_CLIENT_KEY"
    const val JOB_SPAWN_FAILED = "JOB_SPAWN_FAILED"
    const val JOB_INTERNAL_ERROR = "JOB_INTERNAL_ERROR"

    val PROTOCOL_ERROR_CODES: List<String> = listOf(
        PROTOCOL_MISMATCH,
        PREVIEW_TOKEN_REQUIRED,
        PEER_UNAUTHORIZED,
        PAIR_CODE_INVALID,
        PAIR_CODE_EXPIRED,
        PAIR_PERSIST_FAILED,
        CANCELLED,
        ESTOP_TRIGGERED,
        DEADLINE_EXCEEDED,
        TOOL_NOT_FOUND,
        INVALID_REQUEST,
        FRAME_TOO_LARGE,
        JOB_NOT_FOUND,
        JOB_LIMIT_EXCEEDED,
        JOB_CWD_DENIED,
        PREVIEW_MISMATCH,
        JOB_DUPLICATE_CLIENT_KEY,
        JOB_SPAWN_FAILED,
        JOB_INTERNAL_ERROR,
        ARGV_DENIED,
    )

    val LOCAL_TRANSPORT_ERROR_CODES: List<String> = listOf(
        TRANSPORT_UNAVAILABLE,
        CONNECT_TIMEOUT,
        STREAM_RESET,
        STALE_CONNECTION,
        BACKEND_NOT_LINKED,
    )

    val ALL_ERROR_CODES: List<String> = PROTOCOL_ERROR_CODES + LOCAL_TRANSPORT_ERROR_CODES
}

/** Separate extension error alphabet; keeps [AbelTunnelErrors.ALL_ERROR_CODES] unchanged. */
internal object AbelExtensionErrors {
    const val EXT_NOT_FOUND = "EXT_NOT_FOUND"
    const val EXT_INVALID = "EXT_INVALID"
    const val EXT_INTEGRITY_FAILED = "EXT_INTEGRITY_FAILED"
    const val EXT_EXEC_FAILED = "EXT_EXEC_FAILED"
    const val PREVIEW_TOKEN_REQUIRED = AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED
    const val PREVIEW_MISMATCH = AbelTunnelErrors.PREVIEW_MISMATCH
    const val DESKTOP_BACKEND_UNAVAILABLE = "DESKTOP_BACKEND_UNAVAILABLE"
    const val SENSITIVE_WINDOW_DENIED = "SENSITIVE_WINDOW_DENIED"
    const val CAPTURE_TOO_LARGE = "CAPTURE_TOO_LARGE"
    const val CAPTURE_INTEGRITY_FAILED = "CAPTURE_INTEGRITY_FAILED"
    const val INVALID_MODE = "INVALID_MODE"

    val ALL_ERROR_CODES: List<String> = listOf(
        EXT_NOT_FOUND,
        EXT_INVALID,
        EXT_INTEGRITY_FAILED,
        EXT_EXEC_FAILED,
    )

    val HOST_EXTENSION_ERROR_CODES: Set<String> = ALL_ERROR_CODES.toSet()
    val PASSTHROUGH_PREVIEW_ERROR_CODES: Set<String> = setOf(
        PREVIEW_TOKEN_REQUIRED,
        PREVIEW_MISMATCH,
    )
}

internal class AbelTunnelException(
    val errorCode: String,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    val code: String get() = errorCode
}

internal enum class EffectTier(val wire: String) {
    READ_ONLY("read_only"),
    DRY_RUN("dry_run"),
    GATED("gated");

    companion object {
        fun fromWire(raw: String?): EffectTier? = entries.firstOrNull { it.wire == raw }
    }
}

internal enum class AbelRpcStatus(val wire: String) {
    OK("OK"),
    ERROR("ERROR"),
    CANCELLED("CANCELLED"),
    ESTOP_TRIGGERED("ESTOP_TRIGGERED");

    companion object {
        fun fromWire(raw: String?): AbelRpcStatus? = entries.firstOrNull { it.wire == raw }
    }
}

private val ABEL_JSON = StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true)
internal const val MAX_HOST_LABEL_CHARS = 48
private val HOST_LABEL_WHITESPACE = Regex("\\s+")

/** Trims, drops control characters, collapses whitespace, and bounds a computer-provided display name. */
internal fun sanitizeHostLabel(raw: String?): String? {
    if (raw == null) return null
    val cleaned = raw.filterNot { it.isISOControl() }
        .trim()
        .replace(HOST_LABEL_WHITESPACE, " ")
    val bounded = cleaned.take(MAX_HOST_LABEL_CHARS).trim()
    return bounded.ifEmpty { null }
}

private fun requiredText(obj: Map<String, Any?>, key: String): String =
    (obj[key] as? String)?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("invalid $key")

private fun optionalText(obj: Map<String, Any?>, key: String): String? {
    if (!obj.containsKey(key) || obj[key] == null) return null
    return obj[key] as? String ?: throw IllegalArgumentException("invalid $key")
}

private fun requiredInt(obj: Map<String, Any?>, key: String): Int =
    (obj[key] as? JsonNumber)?.asIntOrNull() ?: throw IllegalArgumentException("invalid $key")

private fun optionalInt(obj: Map<String, Any?>, key: String): Int? {
    if (!obj.containsKey(key) || obj[key] == null) return null
    return (obj[key] as? JsonNumber)?.asIntOrNull() ?: throw IllegalArgumentException("invalid $key")
}

private fun requiredLong(obj: Map<String, Any?>, key: String): Long =
    (obj[key] as? JsonNumber)?.asLongOrNull() ?: throw IllegalArgumentException("invalid $key")

private fun optionalLong(obj: Map<String, Any?>, key: String): Long? {
    if (!obj.containsKey(key) || obj[key] == null) return null
    return (obj[key] as? JsonNumber)?.asLongOrNull() ?: throw IllegalArgumentException("invalid $key")
}

private fun requiredBool(obj: Map<String, Any?>, key: String): Boolean =
    obj[key] as? Boolean ?: throw IllegalArgumentException("invalid $key")

private fun canonicalJson(value: Any?): Any? = when (value) {
    null, is Boolean, is String, is JsonNumber -> value
    is Number -> {
        require(!(value is Double && !value.isFinite())) { "non-finite JSON number" }
        require(!(value is Float && !value.isFinite())) { "non-finite JSON number" }
        value
    }
    is Map<*, *> -> {
        val entries = value.entries.map { entry ->
            val key = entry.key as? String ?: throw IllegalArgumentException("JSON object keys must be strings")
            key to entry.value
        }.sortedBy { it.first }
        val out = LinkedHashMap<String, Any?>()
        for ((key, item) in entries) out[key] = canonicalJson(item)
        out
    }
    is Iterable<*> -> value.map(::canonicalJson)
    is Array<*> -> value.map(::canonicalJson)
    else -> throw IllegalArgumentException("unsupported JSON value")
}

internal data class HostCapabilities(
    val version: String,
    val os: String,
    val arch: String,
    val supportedTiers: List<String>,
) {
    init {
        if (version.isBlank() || os.isBlank() || arch.isBlank() ||
            supportedTiers.isEmpty() || supportedTiers.any { it.isBlank() }
        ) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "主机能力信息无效")
        }
    }

    internal fun toJsonObject(): Map<String, Any?> = linkedMapOf(
        "version" to version,
        "os" to os,
        "arch" to arch,
        "supported_tiers" to supportedTiers,
    )

    fun toJson(): String = StrictJsonCodec.encode(toJsonObject())

    companion object {
        fun parse(raw: String): HostCapabilities = try {
            fromJsonObject(ABEL_JSON.parseObject(raw))
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "主机能力信息格式无效", e)
        }

        internal fun fromJsonObject(obj: Map<String, Any?>): HostCapabilities {
            val rawTiers = obj["supported_tiers"] as? List<*>
                ?: throw IllegalArgumentException("invalid supported_tiers")
            val tiers = rawTiers.map { it as? String ?: throw IllegalArgumentException("invalid supported_tiers") }
            return HostCapabilities(
                version = requiredText(obj, "version"),
                os = requiredText(obj, "os"),
                arch = requiredText(obj, "arch"),
                supportedTiers = tiers,
            )
        }
    }
}

internal data class AbelHostSoftParam(
    val effective: Long,
    val default: Long,
    val min: Long,
    val max: Long,
    val clamped: Boolean,
    val unit: String = "",
) {
    /** Converts the effective value to milliseconds using the declared unit; never assumes raw seconds. */
    fun effectiveInMillis(): Long? {
        val factor = when (unit.lowercase(Locale.ROOT)) {
            "ms", "millisecond", "milliseconds" -> 1L
            "s", "sec", "secs", "second", "seconds" -> 1_000L
            "m", "min", "mins", "minute", "minutes" -> 60_000L
            "h", "hr", "hrs", "hour", "hours" -> 3_600_000L
            "d", "day", "days" -> 86_400_000L
            else -> return null
        }
        return if (effective > Long.MAX_VALUE / factor) Long.MAX_VALUE else effective * factor
    }

    fun effectiveInSeconds(): Double? = effectiveInMillis()?.div(1_000.0)
}

internal data class AbelHostRpcDescriptor(
    val toolId: String,
    val effectTier: String,
)

internal data class AbelResolvedHostPaths(
    val stateDir: String = "",
    val dataDir: String = "",
    val configDir: String = "",
    val workspaceDir: String = "",
    val doctorCacheDir: String = "",
    val allowedRootsCount: Int = 0,
    val bindAddr: String = "",
)

internal data class AbelHostExtensionSummary(
    val extId: String,
    val version: String,
    val effectTier: String,
    val capabilities: List<String>,
    val description: String,
)

internal fun parseAbelHostExtensionSummaryMap(fields: Map<*, *>?): AbelHostExtensionSummary? {
    if (fields == null) return null
    val extId = (fields["ext_id"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val version = (fields["version"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        ?: (fields["active_version"] as? String)?.trim().orEmpty()
    val capabilities = (fields["capabilities"] as? List<*>)?.mapNotNull { rawCapability ->
        (rawCapability as? String)?.trim()?.takeIf { it.isNotEmpty() }
    }.orEmpty()
    return AbelHostExtensionSummary(
        extId = extId,
        version = version,
        effectTier = (fields["effect_tier"] as? String).orEmpty(),
        capabilities = capabilities,
        description = (fields["description"] as? String).orEmpty(),
    )
}

/** Read-only, forward-compatible view of the abel-hostd host.manifest payload. */
internal data class AbelHostManifestSnapshot(
    val schema: String,
    val schemaVersion: Int,
    val hostdVersion: String,
    val hostLabel: String,
    val os: String,
    val arch: String,
    val tools: Map<String, Boolean>,
    val rpcs: List<AbelHostRpcDescriptor>,
    val softParams: Map<String, AbelHostSoftParam>,
    val securityInvariants: Map<String, Boolean>,
    val resolvedPaths: AbelResolvedHostPaths,
    val extensions: List<AbelHostExtensionSummary> = emptyList(),
) {
    fun installedTools(): List<String> = tools.filterValues { it }.keys.sorted()

    fun missingTools(): List<String> = tools.filterValues { !it }.keys.sorted()

    fun clampedParams(): List<String> = softParams.filterValues { it.clamped }.keys.sorted()

    fun toRedactedSummary(pendingCount: Int, healthOk: Boolean? = null): String = buildString {
        append("电脑状态：\n")
        append("- 主机：").append(hostLabel.ifBlank { "已配对电脑" }).append('\n')
        append("- 系统与架构：").append(os).append(" · ").append(arch).append('\n')
        if (healthOk != null) {
            append("- 健康检查：").append(if (healthOk) "正常" else "需要留意").append('\n')
        }
        val installed = installedTools()
        append("- 已安装工具（").append(installed.size).append(" 项）：")
            .append(if (installed.isEmpty()) "暂未检测到常用工具" else installed.joinToString("、"))
            .append('\n')
        val missing = missingTools()
        if (missing.isNotEmpty()) {
            append("- 未检测到的工具：").append(missing.joinToString("、")).append('\n')
        }
        append("- 运行限制：").append(softParamStatements().joinToString("；").ifBlank { "未提供" }).append('\n')
        val clamped = clampedParams()
        append("- 参数夹钳：").append(
            if (clamped.isEmpty()) "当前无需收敛"
            else "已自动收敛（${clamped.joinToString("、") { friendlyParamName(it) }}）",
        ).append('\n')
        append("- 待恢复任务：").append(pendingCount.coerceAtLeast(0)).append(" 项")
    }

    private fun softParamStatements(): List<String> = softParams.mapNotNull { (key, param) ->
        when (key) {
            "default_max_runtime_sec" -> "单任务最长运行 ${formatDurationSeconds(param.effective)}"
            "max_active_jobs" -> "同时运行任务最多 ${param.effective} 个"
            "max_log_bytes" -> "单任务日志上限 ${formatBytes(param.effective)}"
            "default_tail_bytes" -> "默认读取日志尾部 ${formatBytes(param.effective)}"
            "job_gc_max_age_ms" -> param.effectiveInMillis()?.let {
                "任务记录保留 ${formatDurationSeconds(it / 1_000L)}"
            } ?: "任务记录保留 ${param.effective} ${param.unit}".trim()
            "job_gc_max_total_bytes" -> "任务记录总占用上限 ${formatBytes(param.effective)}"
            else -> null
        }
    }

    private fun friendlyParamName(key: String): String = when (key) {
        "default_max_runtime_sec" -> "单任务时长"
        "max_active_jobs" -> "同时任务数"
        "max_log_bytes" -> "单任务日志上限"
        "default_tail_bytes" -> "日志尾部长度"
        "job_gc_max_age_ms" -> "任务记录保留时长"
        "job_gc_max_total_bytes" -> "任务记录总占用"
        else -> "运行限制"
    }

    private fun formatDurationSeconds(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0L)
        return when {
            safe > 0L && safe % 86_400L == 0L -> "${safe / 86_400L} 天"
            safe > 0L && safe % 3_600L == 0L -> "${safe / 3_600L} 小时"
            safe > 0L && safe % 60L == 0L -> "${safe / 60L} 分钟"
            else -> "$safe 秒"
        }
    }

    private fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe > 0L && safe % (1_024L * 1_024L * 1_024L) == 0L -> "${safe / (1_024L * 1_024L * 1_024L)} GB"
            safe > 0L && safe % (1_024L * 1_024L) == 0L -> "${safe / (1_024L * 1_024L)} MB"
            safe > 0L && safe % 1_024L == 0L -> "${safe / 1_024L} KB"
            else -> "$safe 字节"
        }
    }

    companion object {
        fun parse(raw: String): AbelHostManifestSnapshot = try {
            fromJsonObject(ABEL_JSON.parseObject(raw))
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "主机能力信息格式无效", e)
        }

        internal fun fromJsonObject(obj: Map<String, Any?>): AbelHostManifestSnapshot {
            val rawTools = obj["tools"] as? Map<*, *> ?: emptyMap<String, Any?>()
            val tools = LinkedHashMap<String, Boolean>()
            rawTools.forEach { (key, value) ->
                val name = key as? String ?: return@forEach
                if (value is Boolean && name.isNotBlank()) tools[name] = value
            }
            val rpcs = (obj["rpcs"] as? List<*>)?.mapNotNull { item ->
                val fields = item as? Map<*, *> ?: return@mapNotNull null
                val toolId = fields["tool_id"] as? String ?: return@mapNotNull null
                if (toolId.isBlank()) return@mapNotNull null
                AbelHostRpcDescriptor(
                    toolId = toolId,
                    effectTier = fields["effect_tier"] as? String ?: "",
                )
            }.orEmpty()
            val softParams = LinkedHashMap<String, AbelHostSoftParam>()
            (obj["soft_params"] as? Map<*, *>)?.forEach { (rawKey, rawValue) ->
                val key = rawKey as? String ?: return@forEach
                val fields = rawValue as? Map<*, *> ?: return@forEach
                val effective = manifestLongValue(fields["effective"]) ?: return@forEach
                val default = manifestLongValue(fields["default"]) ?: return@forEach
                val min = manifestLongValue(fields["min"]) ?: return@forEach
                val max = manifestLongValue(fields["max"]) ?: return@forEach
                softParams[key] = AbelHostSoftParam(
                    effective = effective,
                    default = default,
                    min = min,
                    max = max,
                    clamped = fields["clamped"] as? Boolean ?: false,
                    unit = manifestUnit(key, fields["unit"] as? String),
                )
            }
            val invariants = LinkedHashMap<String, Boolean>()
            (obj["security_invariants"] as? Map<*, *>)?.forEach { (rawKey, rawValue) ->
                val key = rawKey as? String ?: return@forEach
                if (rawValue is Boolean && key.isNotBlank()) invariants[key] = rawValue
            }
            val extensions = (obj["extensions"] as? List<*>)?.mapNotNull { item ->
                parseAbelHostExtensionSummaryMap(item as? Map<*, *>)
            }.orEmpty()
            val rawPaths = obj["resolved_paths"] as? Map<*, *> ?: emptyMap<String, Any?>()
            val allowedRootsCount = manifestLongValue(rawPaths["allowed_roots_count"])
                ?: manifestLongValue(rawPaths["allowed_roots"])
                ?: 0L
            return AbelHostManifestSnapshot(
                schema = requiredText(obj, "schema"),
                schemaVersion = manifestIntValue(obj["schema_version"]) ?: 1,
                hostdVersion = (obj["hostd_version"] as? String)?.takeIf { it.isNotBlank() }
                    ?: (obj["version"] as? String).orEmpty(),
                hostLabel = sanitizeHostLabel(obj["host_label"] as? String).orEmpty(),
                os = requiredText(obj, "os"),
                arch = requiredText(obj, "arch"),
                tools = tools,
                rpcs = rpcs,
                softParams = softParams,
                securityInvariants = invariants,
                resolvedPaths = AbelResolvedHostPaths(
                    stateDir = (rawPaths["state_dir"] as? String).orEmpty(),
                    dataDir = (rawPaths["data_dir"] as? String).orEmpty(),
                    configDir = (rawPaths["config_dir"] as? String).orEmpty(),
                    workspaceDir = (rawPaths["workspace_dir"] as? String).orEmpty(),
                    doctorCacheDir = (rawPaths["doctor_cache_dir"] as? String).orEmpty(),
                    allowedRootsCount = allowedRootsCount.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                    bindAddr = (rawPaths["bind_addr"] as? String).orEmpty(),
                ),
                extensions = extensions,
            )
        }

        private fun manifestLongValue(value: Any?): Long? = when (value) {
            is JsonNumber -> value.asLongOrNull()
            is Byte -> value.toLong()
            is Short -> value.toLong()
            is Int -> value.toLong()
            is Long -> value
            else -> null
        }

        private fun manifestIntValue(value: Any?): Int? = when (val long = manifestLongValue(value)) {
            null -> null
            in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() -> long.toInt()
            else -> null
        }

        private fun manifestUnit(key: String, raw: String?): String {
            val explicit = raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            if (explicit != null) return explicit
            return when {
                key.endsWith("_ms") -> "ms"
                key.endsWith("_sec") || key.endsWith("_secs") -> "s"
                key.endsWith("_bytes") -> "bytes"
                else -> ""
            }
        }
    }
}

/**
 * One-time pairing ticket emitted by abel-hostd. The pair token is kept in memory only;
 * neither [toString] nor [redactedSummary] may expose it.
 */
internal data class AbelPairingTicket(
    val schema: String,
    val hostNodeId: String,
    val addr: String?,
    val relayHint: String?,
    val pairToken: String,
    val fingerprint: String,
    val expiresAt: String,
    val ttlSecs: Long,
    val hostLabel: String? = null,
) {
    val expiresAtEpochMs: Long = try {
        Instant.parse(expiresAt).toEpochMilli()
    } catch (e: Exception) {
        throw AbelTunnelException(AbelTunnelErrors.PAIR_CODE_INVALID, "配对票据有效期无效", e)
    }

    init {
        if (schema != AbelTunnelProtocol.PAIRING_SCHEMA ||
            hostNodeId.isBlank() ||
            !AbelTunnelProtocol.PAIR_TOKEN_REGEX.matches(pairToken) ||
            !AbelTunnelProtocol.FINGERPRINT_REGEX.matches(fingerprint) ||
            ttlSecs <= 0L ||
            addr?.isBlank() == true ||
            relayHint?.isBlank() == true
        ) {
            throw AbelTunnelException(AbelTunnelErrors.PAIR_CODE_INVALID, "配对票据格式无效")
        }
    }

    fun isExpiredAt(nowMs: Long): Boolean = nowMs >= expiresAtEpochMs

    fun hostPrefix(): String = hostNodeId.take(8)

    override fun toString(): String =
        "AbelPairingTicket(host=${hostPrefix()}, fingerprint=$fingerprint, expiresAt=$expiresAt, ttlSecs=$ttlSecs)"

    fun redactedSummary(): String = "主机 ${hostPrefix()}… · 校验码 $fingerprint · 有效期 ${ttlSecs} 秒"

    companion object {
        fun parse(raw: String): AbelPairingTicket = try {
            val obj = ABEL_JSON.parseObject(raw)
            AbelPairingTicket(
                schema = requiredText(obj, "schema"),
                hostNodeId = requiredText(obj, "host_node_id"),
                addr = optionalText(obj, "addr"),
                relayHint = optionalText(obj, "relay_hint"),
                pairToken = requiredText(obj, "pair_token"),
                fingerprint = requiredText(obj, "fingerprint"),
                expiresAt = requiredText(obj, "expires_at"),
                ttlSecs = requiredLong(obj, "ttl_secs"),
                hostLabel = sanitizeHostLabel(optionalText(obj, "host_label")),
            )
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.PAIR_CODE_INVALID, "配对票据格式无效", e)
        }
    }
}

internal data class AbelPairRequest(
    val protocolVersion: Int = AbelTunnelProtocol.PROTOCOL_VERSION,
    val pairToken: String,
    val deviceLabel: String = "",
) {
    fun toJson(): String = StrictJsonCodec.encode(
        linkedMapOf(
            "type" to AbelTunnelProtocol.TYPE_PAIR,
            "protocol_version" to protocolVersion,
            "pair_token" to pairToken,
            "device_label" to deviceLabel,
        ),
    )

    override fun toString(): String =
        "AbelPairRequest(protocolVersion=$protocolVersion, deviceLabel=$deviceLabel, pairTokenPresent=${pairToken.isNotEmpty()})"

    companion object {
        fun parse(raw: String): AbelPairRequest = try {
            val obj = ABEL_JSON.parseObject(raw)
            if (requiredText(obj, "type") != AbelTunnelProtocol.TYPE_PAIR) {
                throw IllegalArgumentException("invalid type")
            }
            AbelPairRequest(
                protocolVersion = requiredInt(obj, "protocol_version"),
                pairToken = requiredText(obj, "pair_token"),
                deviceLabel = optionalText(obj, "device_label") ?: "",
            )
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "配对请求格式无效", e)
        }
    }
}

internal data class AbelPairingResult(
    val protocolVersion: Int = AbelTunnelProtocol.PROTOCOL_VERSION,
    val ok: Boolean,
    val errorCode: String? = null,
    val message: String? = null,
    val hostNodeId: String? = null,
    val clientNodeId: String? = null,
    val hostCapabilities: HostCapabilities? = null,
    val hostLabel: String? = null,
) {
    fun toJson(): String {
        val fields = linkedMapOf<String, Any?>(
            "type" to AbelTunnelProtocol.TYPE_PAIR_RESULT,
            "protocol_version" to protocolVersion,
            "ok" to ok,
        )
        if (!errorCode.isNullOrBlank()) fields["error_code"] = errorCode
        if (message != null) fields["message"] = message
        if (hostNodeId != null) fields["host_node_id"] = hostNodeId
        if (clientNodeId != null) fields["client_node_id"] = clientNodeId
        if (hostCapabilities != null) fields["host_capabilities"] = hostCapabilities.toJsonObject()
        if (hostLabel != null) fields["host_label"] = hostLabel
        return StrictJsonCodec.encode(fields)
    }

    companion object {
        fun success(
            hostNodeId: String,
            clientNodeId: String,
            hostCapabilities: HostCapabilities,
            protocolVersion: Int = AbelTunnelProtocol.PROTOCOL_VERSION,
            hostLabel: String? = null,
        ): AbelPairingResult = AbelPairingResult(
            protocolVersion = protocolVersion,
            ok = true,
            hostNodeId = hostNodeId,
            clientNodeId = clientNodeId,
            hostCapabilities = hostCapabilities,
            hostLabel = sanitizeHostLabel(hostLabel),
        )

        fun error(
            errorCode: String,
            message: String? = null,
            protocolVersion: Int = AbelTunnelProtocol.PROTOCOL_VERSION,
        ): AbelPairingResult = AbelPairingResult(
            protocolVersion = protocolVersion,
            ok = false,
            errorCode = errorCode,
            message = message,
        )

        fun parse(raw: String): AbelPairingResult = try {
            val obj = ABEL_JSON.parseObject(raw)
            if (requiredText(obj, "type") != AbelTunnelProtocol.TYPE_PAIR_RESULT) {
                throw IllegalArgumentException("invalid type")
            }
            val protocolVersion = requiredInt(obj, "protocol_version")
            val ok = requiredBool(obj, "ok")
            val errorCode = optionalText(obj, "error_code")
            val message = optionalText(obj, "message")
            if (!ok) {
                if (errorCode.isNullOrBlank()) throw IllegalArgumentException("missing error_code")
                AbelPairingResult(
                    protocolVersion = protocolVersion,
                    ok = false,
                    errorCode = errorCode,
                    message = message,
                )
            } else {
                if (!errorCode.isNullOrBlank()) throw IllegalArgumentException("unexpected error_code")
                val capabilities = obj["host_capabilities"] as? Map<*, *>
                    ?: throw IllegalArgumentException("missing host_capabilities")
                @Suppress("UNCHECKED_CAST")
                val caps = HostCapabilities.fromJsonObject(capabilities as Map<String, Any?>)
                AbelPairingResult(
                    protocolVersion = protocolVersion,
                    ok = true,
                    message = message,
                    hostNodeId = requiredText(obj, "host_node_id"),
                    clientNodeId = requiredText(obj, "client_node_id"),
                    hostCapabilities = caps,
                    hostLabel = sanitizeHostLabel(optionalText(obj, "host_label")),
                )
            }
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "配对响应格式无效", e)
        }
    }
}

internal data class AbelRpcRequest(
    val protocolVersion: Int = AbelTunnelProtocol.PROTOCOL_VERSION,
    val requestId: String,
    val effectTier: EffectTier,
    val toolId: String,
    val args: Map<String, Any?> = emptyMap(),
    val deadlineMs: Long = AbelTunnelProtocol.DEFAULT_DEADLINE_MS,
    val previewToken: String? = null,
) {
    fun toJson(): String {
        val fields = linkedMapOf<String, Any?>(
            "protocol_version" to protocolVersion,
            "request_id" to requestId,
            "effect_tier" to effectTier.wire,
            "tool_id" to toolId,
            "args" to canonicalJson(args),
            "deadline_ms" to deadlineMs,
        )
        if (previewToken != null) fields["preview_token"] = previewToken
        return StrictJsonCodec.encode(fields)
    }

    companion object {
        fun parse(raw: String): AbelRpcRequest = try {
            val obj = ABEL_JSON.parseObject(raw)
            val tierWire = requiredText(obj, "effect_tier")
            val tier = EffectTier.fromWire(tierWire) ?: throw IllegalArgumentException("invalid effect_tier")
            val rawArgs = obj["args"]
            val args: Map<String, Any?> = when (rawArgs) {
                null -> emptyMap()
                is Map<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    rawArgs as Map<String, Any?>
                }
                else -> throw IllegalArgumentException("invalid args")
            }
            val deadlineMs = optionalLong(obj, "deadline_ms") ?: 0L
            if (deadlineMs < 0L) throw IllegalArgumentException("invalid deadline_ms")
            AbelRpcRequest(
                protocolVersion = requiredInt(obj, "protocol_version"),
                requestId = requiredText(obj, "request_id"),
                effectTier = tier,
                toolId = requiredText(obj, "tool_id"),
                args = args,
                deadlineMs = deadlineMs,
                previewToken = optionalText(obj, "preview_token"),
            )
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "请求格式无效", e)
        }
    }
}

internal data class AbelRpcResponse(
    val protocolVersion: Int = AbelTunnelProtocol.PROTOCOL_VERSION,
    val requestId: String,
    val ok: Boolean,
    val status: AbelRpcStatus,
    val errorCode: String? = null,
    val message: String? = null,
    val payload: Any? = null,
) {
    fun toJson(): String {
        val fields = linkedMapOf<String, Any?>(
            "type" to AbelTunnelProtocol.TYPE_RPC_RESPONSE,
            "protocol_version" to protocolVersion,
            "request_id" to requestId,
            "ok" to ok,
            "status" to status.wire,
        )
        if (!errorCode.isNullOrBlank()) fields["error_code"] = errorCode
        if (message != null) fields["message"] = message
        fields["payload"] = canonicalJson(payload)
        return StrictJsonCodec.encode(fields)
    }

    fun payloadObject(): Map<String, Any?>? {
        val map = payload as? Map<*, *> ?: return null
        @Suppress("UNCHECKED_CAST")
        return map as Map<String, Any?>
    }

    companion object {
        fun ok(
            requestId: String,
            payload: Any? = null,
            protocolVersion: Int = AbelTunnelProtocol.PROTOCOL_VERSION,
        ): AbelRpcResponse = AbelRpcResponse(
            protocolVersion = protocolVersion,
            requestId = requestId,
            ok = true,
            status = AbelRpcStatus.OK,
            payload = payload,
        )

        fun error(
            requestId: String,
            errorCode: String,
            message: String? = null,
            status: AbelRpcStatus = statusFor(errorCode),
            protocolVersion: Int = AbelTunnelProtocol.PROTOCOL_VERSION,
        ): AbelRpcResponse = AbelRpcResponse(
            protocolVersion = protocolVersion,
            requestId = requestId,
            ok = false,
            status = status,
            errorCode = errorCode,
            message = message,
        )

        private fun statusFor(errorCode: String): AbelRpcStatus = when (errorCode) {
            AbelTunnelErrors.CANCELLED -> AbelRpcStatus.CANCELLED
            AbelTunnelErrors.ESTOP_TRIGGERED -> AbelRpcStatus.ESTOP_TRIGGERED
            else -> AbelRpcStatus.ERROR
        }

        fun parse(raw: String): AbelRpcResponse = try {
            val obj = ABEL_JSON.parseObject(raw)
            if (requiredText(obj, "type") != AbelTunnelProtocol.TYPE_RPC_RESPONSE) {
                throw IllegalArgumentException("invalid type")
            }
            val ok = requiredBool(obj, "ok")
            val status = AbelRpcStatus.fromWire(requiredText(obj, "status"))
                ?: throw IllegalArgumentException("invalid status")
            val errorCode = optionalText(obj, "error_code")
            if (ok) {
                if (status != AbelRpcStatus.OK || !errorCode.isNullOrBlank()) {
                    throw IllegalArgumentException("inconsistent ok response")
                }
            } else {
                if (status == AbelRpcStatus.OK || errorCode.isNullOrBlank()) {
                    throw IllegalArgumentException("inconsistent error response")
                }
            }
            AbelRpcResponse(
                protocolVersion = requiredInt(obj, "protocol_version"),
                requestId = requiredText(obj, "request_id"),
                ok = ok,
                status = status,
                errorCode = errorCode,
                message = optionalText(obj, "message"),
                payload = obj["payload"],
            )
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "响应格式无效", e)
        }
    }
}

internal enum class AbelJobState(val wire: String) {
    STARTING("STARTING"),
    RUNNING("RUNNING"),
    CANCELING("CANCELING"),
    SUCCEEDED("SUCCEEDED"),
    FAILED("FAILED"),
    CANCELED("CANCELED"),
    TIMED_OUT("TIMED_OUT"),
    KILLED_BY_ESTOP("KILLED_BY_ESTOP"),
    HOSTD_RESTARTED("HOSTD_RESTARTED");

    val isTerminal: Boolean
        get() = this == SUCCEEDED ||
            this == FAILED ||
            this == CANCELED ||
            this == TIMED_OUT ||
            this == KILLED_BY_ESTOP ||
            this == HOSTD_RESTARTED

    companion object {
        fun fromWire(raw: String?): AbelJobState? = entries.firstOrNull { it.wire == raw }
    }
}

private fun requiredJobState(obj: Map<String, Any?>, key: String): AbelJobState =
    AbelJobState.fromWire(requiredText(obj, key)) ?: throw IllegalArgumentException("invalid $key")

private fun requiredAnyString(obj: Map<String, Any?>, key: String): String =
    obj[key] as? String ?: throw IllegalArgumentException("invalid $key")

private fun jobLong(obj: Map<String, Any?>, key: String): Long = when (val value = obj[key]) {
    is JsonNumber -> value.asLongOrNull()
    is Byte -> value.toLong()
    is Short -> value.toLong()
    is Int -> value.toLong()
    is Long -> value
    else -> null
} ?: throw IllegalArgumentException("invalid $key")

private fun jobOptionalLong(obj: Map<String, Any?>, key: String): Long? {
    if (!obj.containsKey(key) || obj[key] == null) return null
    return jobLong(obj, key)
}

private fun jobOptionalInt(obj: Map<String, Any?>, key: String): Int? {
    if (!obj.containsKey(key) || obj[key] == null) return null
    return when (val value = obj[key]) {
        is JsonNumber -> value.asIntOrNull()
        is Byte -> value.toInt()
        is Short -> value.toInt()
        is Int -> value
        is Long -> value.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
        else -> null
    } ?: throw IllegalArgumentException("invalid $key")
}

internal data class JobPreviewRequest(
    val argv: List<String>,
    val cwd: String,
    val maxRuntimeSec: Long? = null,
    val label: String? = null,
) {
    init {
        if (argv.isEmpty() || argv.first().isBlank()) {
            throw IllegalArgumentException("argv must be a non-empty array")
        }
        if (cwd.isBlank()) throw IllegalArgumentException("cwd must be a non-empty string")
        if (maxRuntimeSec != null && maxRuntimeSec < 0L) {
            throw IllegalArgumentException("max_runtime_sec must be non-negative")
        }
    }

    internal fun toArgs(): Map<String, Any?> {
        val fields = linkedMapOf<String, Any?>(
            "argv" to argv.toList(),
            "cwd" to cwd,
        )
        if (maxRuntimeSec != null) fields["max_runtime_sec"] = maxRuntimeSec
        if (label != null) fields["label"] = label
        return fields
    }

    override fun toString(): String =
        "JobPreviewRequest(argvSize=${argv.size}, cwdPresent=true, maxRuntimeSec=$maxRuntimeSec, labelPresent=${label != null})"
}

internal data class JobPreviewResult(
    val previewToken: String,
    val argsSha256: String,
    val cwd: String,
    val maxRuntimeSec: Long,
    val expiresAtMs: Long,
) {
    internal fun toJsonObject(): Map<String, Any?> = linkedMapOf(
        "preview_token" to previewToken,
        "args_sha256" to argsSha256,
        "cwd" to cwd,
        "max_runtime_sec" to maxRuntimeSec,
        "expires_at_ms" to expiresAtMs,
    )

    fun toJson(): String = StrictJsonCodec.encode(toJsonObject())

    override fun toString(): String =
        "JobPreviewResult(previewTokenPresent=${previewToken.isNotBlank()}, argsSha256=$argsSha256, cwd=$cwd, maxRuntimeSec=$maxRuntimeSec, expiresAtMs=$expiresAtMs)"

    companion object {
        fun parse(raw: String): JobPreviewResult = try {
            fromJsonObject(ABEL_JSON.parseObject(raw))
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "任务预览响应格式无效", e)
        }

        internal fun fromJsonObject(obj: Map<String, Any?>): JobPreviewResult = JobPreviewResult(
            previewToken = requiredText(obj, "preview_token"),
            argsSha256 = requiredText(obj, "args_sha256"),
            cwd = requiredText(obj, "cwd"),
            maxRuntimeSec = jobLong(obj, "max_runtime_sec"),
            expiresAtMs = jobLong(obj, "expires_at_ms"),
        )
    }
}

internal data class JobStartRequest(
    val clientJobKey: String,
    val argv: List<String>,
    val cwd: String,
    val maxRuntimeSec: Long? = null,
    val label: String? = null,
) {
    init {
        if (clientJobKey.isBlank()) throw IllegalArgumentException("client_job_key must be non-empty")
        if (argv.isEmpty() || argv.first().isBlank()) {
            throw IllegalArgumentException("argv must be a non-empty array")
        }
        if (cwd.isBlank()) throw IllegalArgumentException("cwd must be a non-empty string")
        if (maxRuntimeSec != null && maxRuntimeSec < 0L) {
            throw IllegalArgumentException("max_runtime_sec must be non-negative")
        }
    }

    internal fun toArgs(): Map<String, Any?> {
        val fields = linkedMapOf<String, Any?>(
            "client_job_key" to clientJobKey,
            "argv" to argv.toList(),
            "cwd" to cwd,
        )
        if (maxRuntimeSec != null) fields["max_runtime_sec"] = maxRuntimeSec
        if (label != null) fields["label"] = label
        return fields
    }

    fun toPreviewRequest(): JobPreviewRequest = JobPreviewRequest(
        argv = argv,
        cwd = cwd,
        maxRuntimeSec = maxRuntimeSec,
        label = label,
    )

    override fun toString(): String =
        "JobStartRequest(clientJobKeyPresent=true, argvSize=${argv.size}, cwdPresent=true, maxRuntimeSec=$maxRuntimeSec, labelPresent=${label != null})"
}

internal data class JobStartResult(
    val jobId: String,
    val clientJobKey: String,
    val state: AbelJobState,
    val startedAtMs: Long,
    val maxRuntimeSec: Long,
) {
    internal fun toJsonObject(): Map<String, Any?> = linkedMapOf(
        "job_id" to jobId,
        "client_job_key" to clientJobKey,
        "state" to state.wire,
        "started_at_ms" to startedAtMs,
        "max_runtime_sec" to maxRuntimeSec,
    )

    fun toJson(): String = StrictJsonCodec.encode(toJsonObject())

    companion object {
        fun parse(raw: String): JobStartResult = try {
            fromJsonObject(ABEL_JSON.parseObject(raw))
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "任务启动响应格式无效", e)
        }

        internal fun fromJsonObject(obj: Map<String, Any?>): JobStartResult = JobStartResult(
            jobId = requiredText(obj, "job_id"),
            clientJobKey = requiredText(obj, "client_job_key"),
            state = requiredJobState(obj, "state"),
            startedAtMs = jobLong(obj, "started_at_ms"),
            maxRuntimeSec = jobLong(obj, "max_runtime_sec"),
        )
    }
}

internal data class JobStatusResult(
    val jobId: String,
    val clientJobKey: String,
    val state: AbelJobState,
    val startedAtMs: Long,
    val updatedAtMs: Long,
    val endedAtMs: Long? = null,
    val exitCode: Int? = null,
    val terminationReason: String? = null,
    val logBytes: Long,
    val logTruncated: Boolean,
) {
    internal fun toJsonObject(): Map<String, Any?> = linkedMapOf(
        "job_id" to jobId,
        "client_job_key" to clientJobKey,
        "state" to state.wire,
        "started_at_ms" to startedAtMs,
        "updated_at_ms" to updatedAtMs,
        "ended_at_ms" to endedAtMs,
        "exit_code" to exitCode,
        "termination_reason" to terminationReason,
        "log_bytes" to logBytes,
        "log_truncated" to logTruncated,
    )

    fun toJson(): String = StrictJsonCodec.encode(toJsonObject())

    companion object {
        fun parse(raw: String): JobStatusResult = try {
            fromJsonObject(ABEL_JSON.parseObject(raw))
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "任务状态响应格式无效", e)
        }

        internal fun fromJsonObject(obj: Map<String, Any?>): JobStatusResult = JobStatusResult(
            jobId = requiredText(obj, "job_id"),
            clientJobKey = requiredText(obj, "client_job_key"),
            state = requiredJobState(obj, "state"),
            startedAtMs = jobLong(obj, "started_at_ms"),
            updatedAtMs = jobLong(obj, "updated_at_ms"),
            endedAtMs = jobOptionalLong(obj, "ended_at_ms"),
            exitCode = jobOptionalInt(obj, "exit_code"),
            terminationReason = optionalText(obj, "termination_reason"),
            logBytes = jobLong(obj, "log_bytes"),
            logTruncated = requiredBool(obj, "log_truncated"),
        )
    }
}

internal data class JobTailResult(
    val jobId: String,
    val state: AbelJobState,
    val offset: Long,
    val nextOffset: Long,
    val chunk: String,
    val eof: Boolean,
    val logTruncated: Boolean,
) {
    internal fun toJsonObject(): Map<String, Any?> = linkedMapOf(
        "job_id" to jobId,
        "state" to state.wire,
        "offset" to offset,
        "next_offset" to nextOffset,
        "chunk" to chunk,
        "eof" to eof,
        "log_truncated" to logTruncated,
    )

    fun toJson(): String = StrictJsonCodec.encode(toJsonObject())

    override fun toString(): String =
        "JobTailResult(jobId=$jobId, state=$state, offset=$offset, nextOffset=$nextOffset, chunkChars=${chunk.length}, eof=$eof, logTruncated=$logTruncated)"

    companion object {
        fun parse(raw: String): JobTailResult = try {
            fromJsonObject(ABEL_JSON.parseObject(raw))
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "任务日志响应格式无效", e)
        }

        internal fun fromJsonObject(obj: Map<String, Any?>): JobTailResult {
            val offset = jobLong(obj, "offset")
            val nextOffset = jobLong(obj, "next_offset")
            if (offset < 0L || nextOffset < offset) {
                throw IllegalArgumentException("invalid tail offsets")
            }
            return JobTailResult(
                jobId = requiredText(obj, "job_id"),
                state = requiredJobState(obj, "state"),
                offset = offset,
                nextOffset = nextOffset,
                chunk = requiredAnyString(obj, "chunk"),
                eof = requiredBool(obj, "eof"),
                logTruncated = requiredBool(obj, "log_truncated"),
            )
        }
    }
}

internal data class JobCancelResult(
    val jobId: String,
    val state: AbelJobState,
    val alreadyTerminal: Boolean,
    val endedAtMs: Long? = null,
) {
    internal fun toJsonObject(): Map<String, Any?> = linkedMapOf(
        "job_id" to jobId,
        "state" to state.wire,
        "already_terminal" to alreadyTerminal,
        "ended_at_ms" to endedAtMs,
    )

    fun toJson(): String = StrictJsonCodec.encode(toJsonObject())

    companion object {
        fun parse(raw: String): JobCancelResult = try {
            fromJsonObject(ABEL_JSON.parseObject(raw))
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "任务取消响应格式无效", e)
        }

        internal fun fromJsonObject(obj: Map<String, Any?>): JobCancelResult = JobCancelResult(
            jobId = requiredText(obj, "job_id"),
            state = requiredJobState(obj, "state"),
            alreadyTerminal = requiredBool(obj, "already_terminal"),
            endedAtMs = jobOptionalLong(obj, "ended_at_ms"),
        )
    }
}

internal data class JobSummary(
    val jobId: String,
    val clientJobKey: String,
    val state: AbelJobState,
    val label: String? = null,
    val startedAtMs: Long,
    val updatedAtMs: Long,
    val endedAtMs: Long? = null,
    val exitCode: Int? = null,
    val terminationReason: String? = null,
    val maxRuntimeSec: Long,
    val logBytes: Long,
    val logTruncated: Boolean,
) {
    internal fun toJsonObject(): Map<String, Any?> = linkedMapOf(
        "job_id" to jobId,
        "client_job_key" to clientJobKey,
        "state" to state.wire,
        "label" to label,
        "started_at_ms" to startedAtMs,
        "updated_at_ms" to updatedAtMs,
        "ended_at_ms" to endedAtMs,
        "exit_code" to exitCode,
        "termination_reason" to terminationReason,
        "max_runtime_sec" to maxRuntimeSec,
        "log_bytes" to logBytes,
        "log_truncated" to logTruncated,
    )

    fun toJson(): String = StrictJsonCodec.encode(toJsonObject())

    companion object {
        fun parse(raw: String): JobSummary = try {
            fromJsonObject(ABEL_JSON.parseObject(raw))
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "任务列表响应格式无效", e)
        }

        internal fun fromJsonObject(obj: Map<String, Any?>): JobSummary = JobSummary(
            jobId = requiredText(obj, "job_id"),
            clientJobKey = requiredText(obj, "client_job_key"),
            state = requiredJobState(obj, "state"),
            label = optionalText(obj, "label"),
            startedAtMs = jobLong(obj, "started_at_ms"),
            updatedAtMs = jobLong(obj, "updated_at_ms"),
            endedAtMs = jobOptionalLong(obj, "ended_at_ms"),
            exitCode = jobOptionalInt(obj, "exit_code"),
            terminationReason = optionalText(obj, "termination_reason"),
            maxRuntimeSec = jobLong(obj, "max_runtime_sec"),
            logBytes = jobLong(obj, "log_bytes"),
            logTruncated = requiredBool(obj, "log_truncated"),
        )
    }
}

internal fun parseJobSummaries(payload: Map<String, Any?>): List<JobSummary> {
    val rawJobs = payload["jobs"] as? List<*> ?: throw IllegalArgumentException("missing jobs")
    return rawJobs.map { item ->
        val fields = item as? Map<*, *> ?: throw IllegalArgumentException("invalid job item")
        @Suppress("UNCHECKED_CAST")
        JobSummary.fromJsonObject(fields as Map<String, Any?>)
    }
}

internal sealed class AbelControlFrame {
    abstract val protocolVersion: Int
    abstract fun toJson(): String

    data class Cancel(
        val requestId: String,
        override val protocolVersion: Int = AbelTunnelProtocol.PROTOCOL_VERSION,
    ) : AbelControlFrame() {
        init {
            if (requestId.isBlank()) {
                throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "取消请求缺少任务标识")
            }
        }

        override fun toJson(): String = StrictJsonCodec.encode(
            linkedMapOf(
                "type" to AbelTunnelProtocol.TYPE_CONTROL_CANCEL,
                "protocol_version" to protocolVersion,
                "request_id" to requestId,
            ),
        )
    }

    data class Estop(
        override val protocolVersion: Int = AbelTunnelProtocol.PROTOCOL_VERSION,
    ) : AbelControlFrame() {
        override fun toJson(): String = StrictJsonCodec.encode(
            linkedMapOf(
                "type" to AbelTunnelProtocol.TYPE_CONTROL_ESTOP,
                "protocol_version" to protocolVersion,
                "request_id" to null,
            ),
        )
    }

    companion object {
        fun parse(raw: String): AbelControlFrame = try {
            val obj = ABEL_JSON.parseObject(raw)
            val type = requiredText(obj, "type")
            val version = optionalInt(obj, "protocol_version") ?: AbelTunnelProtocol.PROTOCOL_VERSION
            when (type) {
                AbelTunnelProtocol.TYPE_CONTROL_CANCEL -> Cancel(
                    requestId = requiredText(obj, "request_id"),
                    protocolVersion = version,
                )
                AbelTunnelProtocol.TYPE_CONTROL_ESTOP -> Estop(protocolVersion = version)
                else -> throw IllegalArgumentException("invalid control type")
            }
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "控制帧格式无效", e)
        }
    }
}

internal data class AbelControlResult(
    val protocolVersion: Int = AbelTunnelProtocol.PROTOCOL_VERSION,
    val ok: Boolean,
    val status: AbelRpcStatus,
    val errorCode: String? = null,
    val message: String? = null,
    val requestId: String? = null,
    val cancelledCount: Int = 0,
) {
    fun toJson(): String {
        val fields = linkedMapOf<String, Any?>(
            "type" to AbelTunnelProtocol.TYPE_CONTROL_RESULT,
            "protocol_version" to protocolVersion,
            "ok" to ok,
            "status" to status.wire,
        )
        if (!errorCode.isNullOrBlank()) fields["error_code"] = errorCode
        if (message != null) fields["message"] = message
        if (requestId != null) fields["request_id"] = requestId
        fields["cancelled_count"] = cancelledCount
        return StrictJsonCodec.encode(fields)
    }

    companion object {
        fun cancelled(
            requestId: String,
            cancelledCount: Int,
            protocolVersion: Int = AbelTunnelProtocol.PROTOCOL_VERSION,
        ): AbelControlResult = AbelControlResult(
            protocolVersion = protocolVersion,
            ok = true,
            status = AbelRpcStatus.CANCELLED,
            message = "cancel dispatched",
            requestId = requestId,
            cancelledCount = cancelledCount.coerceAtLeast(0),
        )

        fun estopTriggered(
            cancelledCount: Int,
            protocolVersion: Int = AbelTunnelProtocol.PROTOCOL_VERSION,
        ): AbelControlResult = AbelControlResult(
            protocolVersion = protocolVersion,
            ok = true,
            status = AbelRpcStatus.ESTOP_TRIGGERED,
            message = "emergency stop dispatched",
            requestId = null,
            cancelledCount = cancelledCount.coerceAtLeast(0),
        )

        fun error(
            errorCode: String,
            message: String? = null,
            requestId: String? = null,
            protocolVersion: Int = AbelTunnelProtocol.PROTOCOL_VERSION,
        ): AbelControlResult = AbelControlResult(
            protocolVersion = protocolVersion,
            ok = false,
            status = AbelRpcStatus.ERROR,
            errorCode = errorCode,
            message = message,
            requestId = requestId,
            cancelledCount = 0,
        )

        fun parse(raw: String): AbelControlResult = try {
            val obj = ABEL_JSON.parseObject(raw)
            if (requiredText(obj, "type") != AbelTunnelProtocol.TYPE_CONTROL_RESULT) {
                throw IllegalArgumentException("invalid type")
            }
            val ok = requiredBool(obj, "ok")
            val status = AbelRpcStatus.fromWire(requiredText(obj, "status"))
                ?: throw IllegalArgumentException("invalid status")
            val errorCode = optionalText(obj, "error_code")
            if (ok) {
                if (status == AbelRpcStatus.ERROR || !errorCode.isNullOrBlank()) {
                    throw IllegalArgumentException("inconsistent ok control response")
                }
            } else {
                if (status != AbelRpcStatus.ERROR || errorCode.isNullOrBlank()) {
                    throw IllegalArgumentException("inconsistent error control response")
                }
            }
            val cancelledCountValue = requiredLong(obj, "cancelled_count")
            if (cancelledCountValue < 0L || cancelledCountValue > Int.MAX_VALUE) {
                throw IllegalArgumentException("invalid cancelled_count")
            }
            AbelControlResult(
                protocolVersion = requiredInt(obj, "protocol_version"),
                ok = ok,
                status = status,
                errorCode = errorCode,
                message = optionalText(obj, "message"),
                requestId = optionalText(obj, "request_id"),
                cancelledCount = cancelledCountValue.toInt(),
            )
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "控制响应格式无效", e)
        }
    }
}

internal const val ABEL_STREAM_ERR_UNSUPPORTED = "UNSUPPORTED"
internal const val ABEL_STREAM_ERR_INVALID_HANDLE = "INVALID_HANDLE"

/** Result of opening a pull-based host stream (for example `job.subscribe`). */
internal sealed class AbelStreamOpenResult {
    data class Opened(val streamHandle: Long) : AbelStreamOpenResult()
    data class Failure(val errorCode: String, val message: String) : AbelStreamOpenResult()
}

/** One event pulled from a host stream handle. */
internal sealed class AbelStreamPollEvent {
    data class Frame(val tail: JobTailResult) : AbelStreamPollEvent()
    data class Lagged(val nextOffset: Long?) : AbelStreamPollEvent()
    object Closed : AbelStreamPollEvent()
    data class Error(val code: String, val message: String) : AbelStreamPollEvent()
    object Timeout : AbelStreamPollEvent()
}
