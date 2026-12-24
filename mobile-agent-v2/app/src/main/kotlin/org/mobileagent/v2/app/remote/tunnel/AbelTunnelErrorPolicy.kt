package org.mobileagent.v2.app.remote.tunnel

import java.util.Locale

/**
 * Wave 5 fault-handling policy: retry matrix, user-facing copy, and 60-second diagnostic
 * deduplication keys. Non-developer copy stays natural Chinese and free of transport jargon.
 */
internal object AbelTunnelErrorPolicy {
    const val DEDUP_WINDOW_MS = 60_000L
    const val DEFAULT_MAX_RETRIES = 2

    val RETRYABLE_TRANSPORT_CODES: Set<String> = setOf(
        AbelTunnelErrors.CONNECT_TIMEOUT,
        AbelTunnelErrors.STREAM_RESET,
        AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
    )

    val BACKOFF_DELAYS_MS: List<Long> = listOf(400L, 900L)

    private val FRIENDLY_MESSAGES: Map<String, String> = mapOf(
        AbelTunnelErrors.PROTOCOL_MISMATCH to "手机与主机的版本不匹配，请先更新后重试。",
        AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED to "此操作需要先完成预览确认，请确认后再执行。",
        AbelTunnelErrors.PEER_UNAUTHORIZED to "当前设备尚未获得主机授权，请重新配对。",
        AbelTunnelErrors.PAIR_CODE_INVALID to "配对码无效或已使用，请在主机上重新生成。",
        AbelTunnelErrors.PAIR_CODE_EXPIRED to "配对码已过期，请在主机上重新生成。",
        AbelTunnelErrors.PAIR_PERSIST_FAILED to "主机保存配对信息失败，请检查主机状态后重试。",
        AbelTunnelErrors.CANCELLED to "操作已取消。",
        AbelTunnelErrors.ESTOP_TRIGGERED to "已触发紧急停止，所有进行中的操作均已中止。",
        AbelTunnelErrors.DEADLINE_EXCEEDED to "操作超时，请稍后重试。",
        AbelTunnelErrors.TOOL_NOT_FOUND to "主机暂不支持该操作。",
        AbelTunnelErrors.INVALID_REQUEST to "请求内容无效，请检查后重试。",
        AbelTunnelErrors.FRAME_TOO_LARGE to "传输内容过大，已停止本次操作。",
        AbelTunnelErrors.TRANSPORT_UNAVAILABLE to "暂时无法连接主机，请检查网络后重试。",
        AbelTunnelErrors.CONNECT_TIMEOUT to "连接主机超时，请检查网络后重试。",
        AbelTunnelErrors.STREAM_RESET to "与主机的连接已中断，请重试。",
        AbelTunnelErrors.STALE_CONNECTION to "连接已刷新，请重试刚才的操作。",
        AbelTunnelErrors.ARGV_DENIED to "该命令触发主机安全拦截，已拒绝执行。",
        AbelTunnelErrors.BACKEND_NOT_LINKED to "远程连接组件尚未启用，暂时无法连接主机。",
        AbelTunnelErrors.DOCTOR_FAILED to "主机自检未完成，请稍后重试。",
        AbelTunnelErrors.JOB_NOT_FOUND to "没有找到这项任务，它可能已结束或被清理。",
        AbelTunnelErrors.JOB_LIMIT_EXCEEDED to "同时运行的任务过多，请等待其他任务结束后再试。",
        AbelTunnelErrors.JOB_CWD_DENIED to "当前工作目录不在允许范围内，请更换目录后重试。",
        AbelTunnelErrors.PREVIEW_MISMATCH to "启动确认已失效或内容发生变化，请重新确认后再执行。",
        AbelTunnelErrors.JOB_DUPLICATE_CLIENT_KEY to "这项任务已经提交过，请先查看任务状态，避免重复启动。",
        AbelTunnelErrors.JOB_SPAWN_FAILED to "任务未能启动，请检查命令和目录后重试。",
        AbelTunnelErrors.JOB_INTERNAL_ERROR to "主机处理任务时出现异常，请稍后重试。",
        AbelMcpErrors.MCP_INVALID_REQUEST to "MCP 请求内容无效，请检查后重试。",
        AbelMcpErrors.MCP_SERVER_NOT_FOUND to "主机上没有配置这个 MCP 服务器。",
        AbelMcpErrors.MCP_TOOL_NOT_ALLOWED to "该 MCP 工具不在主机白名单内，已拒绝执行。",
        AbelMcpErrors.MCP_EXEC_FAILED to "MCP 服务器启动或执行失败，请稍后重试。",
        AbelMcpErrors.MCP_TIMEOUT to "MCP 工具执行超时，已终止本次操作。",
        AbelMcpErrors.MCP_FRAME_TOO_LARGE to "MCP 返回内容过大，已停止本次操作。",
        AbelMcpErrors.MCP_PROTOCOL_ERROR to "MCP 协议响应无效，已停止本次操作。",
        AbelMcpErrors.MCP_TOOL_ERROR to "MCP 工具报告执行失败。",
    )

    private const val FALLBACK_MESSAGE = "操作未完成，请稍后重试。"

    fun isRetryable(errorCode: String, tier: EffectTier): Boolean =
        tier != EffectTier.GATED && errorCode in RETRYABLE_TRANSPORT_CODES

    fun retryDelayMs(retryIndex: Int): Long {
        if (retryIndex < 0) return 0L
        return BACKOFF_DELAYS_MS.getOrElse(retryIndex) { BACKOFF_DELAYS_MS.last() }
    }

    fun friendlyMessage(errorCode: String): String = FRIENDLY_MESSAGES[errorCode] ?: FALLBACK_MESSAGE

    fun describe(errorCode: String, developerMode: Boolean): String {
        val friendly = friendlyMessage(errorCode)
        if (!developerMode) return friendly
        return "$friendly（错误码：${sanitizeErrorCode(errorCode)}）"
    }

    fun sanitizeErrorCode(raw: String): String {
        val cleaned = raw.trim().uppercase(Locale.ROOT)
            .filter { it in 'A'..'Z' || it in '0'..'9' || it == '_' }
            .take(64)
        return cleaned.ifEmpty { "UNKNOWN_ERROR" }
    }

    /** Stable diagnostic key with no credential or full node identifier material. */
    fun dedupKey(errorCode: String, operation: String = "tunnel"): String {
        val safeOperation = operation.trim().lowercase(Locale.ROOT)
            .filter { it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }
            .take(32)
            .ifEmpty { "tunnel" }
        return "abel_tunnel:$safeOperation:${sanitizeErrorCode(errorCode)}"
    }

    fun isProtocolErrorCode(errorCode: String): Boolean = errorCode in AbelTunnelErrors.PROTOCOL_ERROR_CODES

    fun isLocalTransportErrorCode(errorCode: String): Boolean = errorCode in AbelTunnelErrors.LOCAL_TRANSPORT_ERROR_CODES
}

/** Suppresses repeated diagnostic emissions for the same stable key within the 60s window. */
internal class AbelTunnelDiagnosticDeduper(
    private val windowMs: Long = AbelTunnelErrorPolicy.DEDUP_WINDOW_MS,
    private val nowMs: () -> Long,
) {
    private val lastEmittedAtMs = HashMap<String, Long>()

    @Synchronized
    fun shouldEmit(key: String): Boolean {
        val now = nowMs()
        val last = lastEmittedAtMs[key]
        if (last != null && now >= last && now - last < windowMs) return false
        lastEmittedAtMs[key] = now
        val iterator = lastEmittedAtMs.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now >= entry.value && now - entry.value >= windowMs) iterator.remove()
        }
        return true
    }

    @Synchronized
    fun clear() = lastEmittedAtMs.clear()
}
