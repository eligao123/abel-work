package org.mobileagent.v2.app.remote.tunnel

/** Presentation-only copy and redaction helpers for the Abel Work tunnel UI. */
internal object AbelWorkTunnelCopy {
    const val ENTRY_TITLE = "电脑工作台（Abel Work 直连）"
    const val DIALOG_TITLE = "电脑工作台（Abel Work 直连）"
    const val ENTRY_SUBTITLE = "电脑工作台（Abel Work 直连）"
    const val UNPAIRED_SUMMARY = "未配对电脑"
    const val PAIRED_SECTION_TITLE = "已配对电脑"
    const val PAIRING_SECTION_TITLE = "配对电脑"
    const val TICKET_LABEL = "粘贴电脑端显示的一次性配对链接或配对码"
    const val TICKET_HINT = "粘贴 abel://p1/... 配对链接或原始配对码"
    const val DEVICE_LABEL = "本机名称（可选，供电脑端识别）"
    const val DEFAULT_DEVICE_LABEL = "Abel Android"
    const val PAIR_ACTION = "立即配对"
    const val SCAN_ACTION = "扫码配对"
    const val SCAN_GUIDE = "将电脑终端中的配对二维码置于框内"
    const val SCAN_CANCEL_ACTION = "取消"
    const val SCAN_RETURN_ACTION = "返回"
    const val SCAN_PERMISSION_MESSAGE = "需要相机权限才能扫码，也可以返回粘贴配对链接。"
    const val SCAN_CAMERA_UNAVAILABLE_MESSAGE = "当前设备无法使用后置相机，请返回粘贴配对链接。"
    const val SCAN_INVALID_MESSAGE = "未识别到有效的电脑配对码，请重新扫码或粘贴配对链接。"
    const val SCAN_CONFIRM_TITLE = "确认配对电脑"
    const val SCAN_CONFIRM_HOST_PREFIX = "主机名："
    const val SCAN_CONFIRM_FINGERPRINT_PREFIX = "8 位指纹："
    const val SCAN_CONFIRM_FINGERPRINT_HINT = "请核对电脑终端显示的 8 位指纹一致后再确认"
    const val SCAN_CONFIRM_POSITIVE = "确认配对"
    const val SCAN_CONFIRM_CANCEL = "取消"
    const val SCAN_UNKNOWN_HOST = "未命名电脑"
    const val ESTOP_ACTION = "紧急停止"
    const val ESTOP_CONFIRM_TITLE = "紧急停止全部电脑任务"
    const val ESTOP_CONFIRM_MESSAGE = "将立即强制终止电脑上所有正在运行的任务及子进程，是否继续？"
    const val ESTOP_CONFIRM_POSITIVE = "确认停止"
    const val ESTOP_CONFIRM_CANCEL = "取消"
    const val PENDING_NOTICE_DISMISS_ACTION = "知道了"
    const val PROBE_ACTION = "连通检查"
    const val REVOKE_ACTION = "解除配对"
    const val SET_ACTIVE_ACTION = "设为当前"
    const val ACTIVE_HOST_BADGE = "当前默认"
    const val CLOSE_ACTION = "关闭"
    const val PAIRING_GUIDE = "在电脑终端运行 abel-hostd up 后，扫描二维码或复制单独一行的配对链接粘贴到上方；也可运行 abel-hostd --pair --json 获取配对码。"
    const val EMPTY_HOST_HINT = "尚未配对电脑，可在下方粘贴电脑端生成的一次性配对码。"
    const val BACKEND_NOT_READY_NOTICE = "当前设备暂时无法使用电脑直连，请稍后重试。"

    private val WHITESPACE = Regex("\\s+")

    fun entrySummary(hosts: List<PairedHostRecord>, developerMode: Boolean): String {
        val active = hosts.filter { !it.revoked }
        if (active.isEmpty()) return UNPAIRED_SUMMARY
        val first = active.first()
        val base = if (active.size == 1) {
            "已配对 1 台 · ${displayName(first)}"
        } else {
            "已配对 ${active.size} 台 · ${displayName(first)} 等"
        }
        if (!developerMode) return base
        return "$base · 节点 ${hostPrefix(first)}…"
    }

    fun dialogHeadline(hosts: List<PairedHostRecord>, developerMode: Boolean): String {
        val active = hosts.filter { !it.revoked }
        if (active.isEmpty()) return UNPAIRED_SUMMARY
        val first = active.first()
        val base = if (active.size == 1) {
            "已配对 · ${displayName(first)}"
        } else {
            "已配对 ${active.size} 台 · ${displayName(first)} 等"
        }
        if (!developerMode) return base
        return "$base · 节点 ${hostPrefix(first)}…"
    }

    fun hostTitle(host: PairedHostRecord): String = "已配对 · ${displayName(host)}"

    fun hostSelectedMessage(host: PairedHostRecord): String =
        "已切换当前电脑：${hostTitle(host)}"

    fun displayName(host: PairedHostRecord): String =
        sanitizeDisplayText(host.displayLabel, 32).ifBlank { "已配对电脑" }

    fun hostPrefix(host: PairedHostRecord): String = host.hostNodeId.take(8)

    fun hostCapabilitySummary(host: PairedHostRecord, developerMode: Boolean): String {
        val os = sanitizeDisplayText(host.capabilities.os, 24).ifBlank { "未知系统" }
        val version = sanitizeDisplayText(host.capabilities.version, 24).ifBlank { "未知版本" }
        if (!developerMode) return "系统 $os · 版本 $version"
        val arch = sanitizeDisplayText(host.capabilities.arch, 24).ifBlank { "未知架构" }
        return "系统 $os/$arch · 版本 $version · 节点 ${hostPrefix(host)}… · 校验指纹 ${host.fingerprint.take(8)}"
    }

    fun pairSuccessMessage(host: PairedHostRecord, developerMode: Boolean): String {
        val base = "配对成功 · ${displayName(host)}"
        if (!developerMode) return base
        return "$base · 节点 ${hostPrefix(host)}… · 校验指纹 ${host.fingerprint.take(8)}"
    }

    fun probeSummary(result: AbelWorkTunnelProbeResult, developerMode: Boolean): String {
        val os = sanitizeDisplayText(result.hostOs, 24).ifBlank { "未知系统" }
        val version = sanitizeDisplayText(result.hostVersion, 24).ifBlank { "未知版本" }
        val latency = result.latencyMs.coerceAtLeast(0L)
        val health = if (result.healthy) "连通正常" else "主机自检未通过"
        val osSummary = if (developerMode) {
            val arch = sanitizeDisplayText(result.hostArch, 24).ifBlank { "未知架构" }
            "系统 $os/$arch"
        } else {
            "系统 $os"
        }
        val base = "$health · ${latency} ms · $osSummary · 版本 $version"
        if (!developerMode) return base
        val prefix = result.hostNodeId.take(8)
        return if (prefix.isBlank()) base else "$base · 节点 $prefix…"
    }

    fun estopSuccessMessage(cancelledCount: Int): String =
        if (cancelledCount > 0) {
            "已触发急停，已中止 $cancelledCount 项进行中的操作。"
        } else {
            "已触发急停。"
        }

    fun estopUnavailableMessage(): String = "请先完成配对并连接电脑，再触发急停。"

    fun busyMessage(action: AbelWorkTunnelBusyAction): String = when (action) {
        AbelWorkTunnelBusyAction.IDLE -> ""
        AbelWorkTunnelBusyAction.PAIRING -> "正在配对…"
        AbelWorkTunnelBusyAction.PROBING -> "正在检查连接…"
        AbelWorkTunnelBusyAction.REVOKING -> "正在解除配对…"
    }

    fun nativeBackendNotice(ready: Boolean): String = if (ready) "" else BACKEND_NOT_READY_NOTICE

    fun errorMessage(errorCode: String?, developerMode: Boolean): String {
        val code = sanitizeErrorCode(errorCode, AbelTunnelErrors.INVALID_REQUEST)
        return AbelTunnelErrorPolicy.describe(code, developerMode)
    }

    fun sanitizeErrorCode(raw: String?, fallback: String = AbelTunnelErrors.INVALID_REQUEST): String {
        if (raw.isNullOrBlank()) return fallback
        val cleaned = AbelTunnelErrorPolicy.sanitizeErrorCode(raw)
        return if (cleaned == "UNKNOWN_ERROR") fallback else cleaned
    }

    fun sanitizeDeviceLabel(raw: String): String = sanitizeDisplayText(raw, 48)

    fun sanitizeDisplayText(raw: String, maxChars: Int = 48): String {
        if (raw.isEmpty()) return ""
        val cleaned = raw.map { ch -> if (ch.isISOControl()) ' ' else ch }
            .joinToString("")
            .replace(WHITESPACE, " ")
            .trim()
        if (maxChars <= 0 || cleaned.length <= maxChars) return cleaned
        if (maxChars == 1) return "…"
        return cleaned.take(maxChars - 1) + "…"
    }
}
