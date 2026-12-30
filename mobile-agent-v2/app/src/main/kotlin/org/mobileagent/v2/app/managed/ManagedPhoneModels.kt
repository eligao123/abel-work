package org.mobileagent.v2.app.managed

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Managed phone mode (L0 + L1 whitelist autonomy) shared models.
 *
 * Everything here is pure Kotlin so the gate, guard, triage engine, store and
 * orchestrator stay deterministic and unit-testable on the JVM. Nothing in this
 * package logs raw notification content or forwards OTP / financial data to cloud.
 */
enum class ManagedPhoneTier(val labelZh: String, val shortLabelZh: String) {
    OFF("已关闭", "关闭"),
    L0_READ_ONLY_BUTLER("L0 只读管家", "L0"),
    L1_WHITELIST_AGENT("L1 白名单代理", "L1"),
    ;

    val isActive: Boolean get() = this != OFF

    /** Everyday-Chinese label used by the selector and home settings row. */
    val plainLabelZh: String
        get() = when (this) {
            OFF -> "已关闭"
            L0_READ_ONLY_BUTLER -> "只看消息"
            L1_WHITELIST_AGENT -> "白名单代办"
        }

    companion object {
        fun fromStoredValue(value: String?): ManagedPhoneTier =
            entries.firstOrNull { it.name == value } ?: OFF
    }
}

enum class ManagedActionKind(
    val labelZh: String,
    val mutating: Boolean,
    val permanentlyProhibited: Boolean = false,
) {
    NOTIFICATION_TRIAGE("通知分拣", mutating = false),
    CROSS_APP_LOOKUP("跨应用查询", mutating = false),
    SPACE_SUMMARY("空间摘要", mutating = false),
    SEND_MESSAGE("发送消息", mutating = true),
    FILL_FORM("填写表单", mutating = true),
    BOOK_SERVICE("预约服务", mutating = true),
    SUBMIT_ORDER("提交订单", mutating = true),
    PAYMENT_TRANSFER("支付/转账", mutating = true, permanentlyProhibited = true),
    OTP_OR_2FA("验证码/二次验证", mutating = true, permanentlyProhibited = true),
    HUMAN_CHECK_BYPASS("人机校验绕过", mutating = true, permanentlyProhibited = true),
    INSTALL_OR_UNINSTALL_APP("安装/卸载应用", mutating = true, permanentlyProhibited = true),
    MANAGE_PERMISSION_OR_SECURITY("权限/安全设置", mutating = true, permanentlyProhibited = true),
    ;

    val readOnly: Boolean get() = !mutating

    companion object {
        val readOnlyKinds: Set<ManagedActionKind> = entries.filter { it.readOnly }.toSet()
        val whitelistableMutatingKinds: Set<ManagedActionKind> =
            entries.filter { it.mutating && !it.permanentlyProhibited }.toSet()

        fun fromStoredValue(value: String?): ManagedActionKind? =
            entries.firstOrNull { it.name == value }
    }
}

enum class ManagedTaskStatus {
    QUEUED,
    RUNNING,
    YIELDED,
    COMPLETED,
    FAILED,
    NEEDS_HUMAN_APPROVAL,
    BLOCKED,
    STOPPED,
}

enum class ManagedAuditEventType {
    CONFIG_CHANGED,
    TASK_QUEUED,
    TASK_STARTED,
    TASK_COMPLETED,
    TASK_FAILED,
    TASK_BLOCKED,
    HUMAN_APPROVAL_REQUIRED,
    YIELDED_TO_HUMAN,
    RESUMED_FROM_YIELD,
    HANDOVER_RECEIVED,
    EMERGENCY_STOP,
    ELDER_CARE_LOCKED,
    SESSION_EXPIRED,
    CIRCUIT_BREAKER_OPEN,
    CIRCUIT_BREAKER_RESET,
    NOTIFICATION_TRIAGED,
}

/** Persisted configuration. Defaults are fail-closed: OFF, no expiry, empty whitelist. */
data class ManagedPhoneConfig(
    val tier: ManagedPhoneTier = ManagedPhoneTier.OFF,
    val expiresAtMs: Long = 0L,
    val allowedPackages: Set<String> = emptySet(),
    val allowedActions: Set<ManagedActionKind> = emptySet(),
    /** Read-only actions stay on by default; users may switch individual ones off. */
    val enabledReadOnlyActions: Set<ManagedActionKind> = ManagedActionKind.readOnlyKinds,
) {
    fun normalized(): ManagedPhoneConfig = copy(
        expiresAtMs = if (tier == ManagedPhoneTier.OFF) 0L else expiresAtMs.coerceAtLeast(0L),
        allowedPackages = allowedPackages.mapNotNull(ManagedPackageClassifier::normalizePackageName).toSet(),
        allowedActions = allowedActions.filter { it in ManagedActionKind.whitelistableMutatingKinds }.toSet(),
        enabledReadOnlyActions = enabledReadOnlyActions.filter { it in ManagedActionKind.readOnlyKinds }.toSet(),
    )

    companion object {
        val SAFE_DEFAULT = ManagedPhoneConfig()
    }
}

/** Request evaluated by [ManagedPhoneGate]. Contains no free-form notification or user text. */
data class ManagedActionRequest(
    val actionKind: ManagedActionKind,
    val targetPackage: String,
    val scheduledAtMs: Long = 0L,
    val unknownContactOutbound: Boolean = false,
    val secureWindowActive: Boolean = false,
    val humanCheckRequired: Boolean = false,
    val otpOrAuthenticatorContext: Boolean = false,
)

enum class ManagedGateDecision {
    ALLOW,
    REQUIRE_HUMAN_APPROVAL,
    DENY,
}

enum class ManagedGateReason(val labelZh: String) {
    ALLOWED_READ_ONLY("只读放行"),
    ALLOWED_WHITELISTED("白名单放行"),
    TIER_OFF("托管未开启"),
    ELDER_CARE_LOCKED("关怀模式互斥锁定"),
    ESTOP_KILLED("急停已触发"),
    GATE1_TAINT_LOCKED("Gate1 污染锁定"),
    CIRCUIT_BREAKER_OPEN("连续失败熔断"),
    SESSION_EXPIRED("托管会话已过期"),
    PROHIBITED_ACTION_KIND("永久禁止的动作类型"),
    PROHIBITED_FINANCIAL_APP("金融/支付类应用禁止"),
    PROHIBITED_AUTHENTICATOR_APP("验证码/2FA 应用禁止"),
    PROHIBITED_SYSTEM_CONTROL_APP("系统安装/权限/安全设置禁止"),
    PROHIBITED_SECURE_WINDOW("安全窗口/支付页禁止"),
    PROHIBITED_HUMAN_CHECK("人机校验禁止绕过"),
    PROHIBITED_OTP_CONTEXT("验证码上下文禁止"),
    UNKNOWN_CONTACT_OUTBOUND("未知联系人外发消息需人工"),
    INVALID_TARGET_PACKAGE("目标应用无效"),
    L0_MUTATING_REQUIRES_HUMAN("L0 只读模式禁止写操作"),
    PACKAGE_NOT_IN_WHITELIST("目标应用未加入白名单"),
    ACTION_NOT_IN_WHITELIST("动作未加入白名单"),
}

data class ManagedGateResult(
    val decision: ManagedGateDecision,
    val reason: ManagedGateReason,
) {
    val allowed: Boolean get() = decision == ManagedGateDecision.ALLOW
    val requiresHumanApproval: Boolean get() = decision == ManagedGateDecision.REQUIRE_HUMAN_APPROVAL
    val denied: Boolean get() = decision == ManagedGateDecision.DENY
}

/** Persisted task row. Contains only structured codes and a validated package name (zero secrets). */
data class ManagedTaskRecord(
    val taskId: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val scheduledAtMs: Long,
    val tier: ManagedPhoneTier,
    val actionKind: ManagedActionKind,
    val targetPackage: String,
    val status: ManagedTaskStatus,
    val attempts: Int = 0,
    val tokensUsed: Int = 0,
    val errorCode: String? = null,
) {
    /** UI label derived from structured fields; never stores raw notification text. */
    fun displayLabel(): String {
        val shortPackage = targetPackage.substringAfterLast('.', targetPackage)
        return "${actionKind.labelZh} · $shortPackage"
    }
}

/** Persisted audit row. `reasonCode` must be an allow-listed code, never raw copy or notification text. */
data class ManagedAuditRecord(
    val id: Long = 0L,
    val timestampMs: Long,
    val eventType: ManagedAuditEventType,
    val tier: ManagedPhoneTier = ManagedPhoneTier.OFF,
    val taskId: String? = null,
    val actionKind: ManagedActionKind? = null,
    val targetPackage: String? = null,
    val reasonCode: String? = null,
)

data class ManagedWhitelistAppPreset(
    val labelZh: String,
    val packageName: String,
)

data class ManagedActionTogglePreset(
    val labelZh: String,
    val actionKind: ManagedActionKind,
)

/** Plain-Chinese starter sets for the managed-phone sheet (pure, deterministic, testable). */
object ManagedPhonePresets {
    const val DURATION_30M_MS: Long = 30L * 60_000L
    const val DURATION_2H_MS: Long = 2L * 60L * 60_000L
    const val DURATION_8H_MS: Long = 8L * 60L * 60_000L

    val durations: List<Pair<Long, String>> = listOf(
        DURATION_30M_MS to "30 分钟",
        DURATION_2H_MS to "2 小时",
        DURATION_8H_MS to "8 小时夜间",
    )

    val starterApps: List<ManagedWhitelistAppPreset> = listOf(
        ManagedWhitelistAppPreset("美团", "com.sankuai.meituan"),
        ManagedWhitelistAppPreset("淘宝", "com.taobao.taobao"),
        ManagedWhitelistAppPreset("高德地图", "com.autonavi.minimap"),
        ManagedWhitelistAppPreset("日历", "com.android.calendar"),
    )

    val actionToggles: List<ManagedActionTogglePreset> = listOf(
        ManagedActionTogglePreset("整理通知", ManagedActionKind.NOTIFICATION_TRIAGE),
        ManagedActionTogglePreset("跨应用查资料", ManagedActionKind.CROSS_APP_LOOKUP),
        ManagedActionTogglePreset("加购/选品（支付前停下）", ManagedActionKind.SUBMIT_ORDER),
        ManagedActionTogglePreset("白名单回复", ManagedActionKind.SEND_MESSAGE),
    )

    fun togglePackage(config: ManagedPhoneConfig, packageName: String): ManagedPhoneConfig {
        val normalized = ManagedPackageClassifier.normalizePackageName(packageName) ?: return config
        val packages = config.allowedPackages.toMutableSet()
        if (normalized in packages) {
            packages.remove(normalized)
        } else {
            if (ManagedPackageClassifier.classify(normalized) != ManagedPackageClass.NORMAL) return config
            packages.add(normalized)
        }
        return config.copy(allowedPackages = packages).normalized()
    }

    fun toggleAction(config: ManagedPhoneConfig, actionKind: ManagedActionKind): ManagedPhoneConfig {
        if (actionKind.readOnly) {
            val next = config.enabledReadOnlyActions.toMutableSet()
            if (actionKind in next) next.remove(actionKind) else next.add(actionKind)
            return config.copy(enabledReadOnlyActions = next).normalized()
        }
        if (actionKind !in ManagedActionKind.whitelistableMutatingKinds) return config
        val next = config.allowedActions.toMutableSet()
        if (actionKind in next) next.remove(actionKind) else next.add(actionKind)
        return config.copy(allowedActions = next).normalized()
    }

    fun withDuration(config: ManagedPhoneConfig, durationMs: Long, nowMs: Long): ManagedPhoneConfig {
        if (!config.tier.isActive || durationMs <= 0L) return config.normalized()
        return config.copy(expiresAtMs = nowMs + durationMs).normalized()
    }

    fun selectedDurationMs(remainingMs: Long): Long = when {
        remainingMs <= DURATION_30M_MS -> DURATION_30M_MS
        remainingMs <= DURATION_2H_MS -> DURATION_2H_MS
        else -> DURATION_8H_MS
    }
}

/** Shared UI/row copy helpers (pure, testable). */
object ManagedPhoneCopy {
    const val ENTRY_TITLE = "AI 全托管手机模式"
    const val ESTOP_LABEL = "立即急停并退出托管"
    const val HANDOVER_ACTION = "交给你办"
    const val ELDER_CARE_LOCK_SUMMARY = "关怀模式中已锁定（与全托管互斥）"
    const val OFF_SUMMARY = "已关闭 · 默认关闭，L0 只读 / L1 白名单代理"
    const val OFF_PLAIN_SUMMARY = "已关闭 · 需要时再开，急停随时可停"
    const val EMPTY_GUIDE = "还没有托管记录。选「只看消息」只帮你整理通知；选「白名单代办」才在允许的应用里动手。"
    const val SHEET_TITLE = "AI 全托管手机模式"
    const val SHEET_SUBTITLE = "只在你允许的应用里帮忙；支付、验证码、改系统设置永远不代办。"
    const val ESTOP_HINT = "急停会马上停下并清空队列；下次需要重新开启。"

    fun formatRemaining(remainingMs: Long): String {
        if (remainingMs <= 0L) return "已过期"
        val totalMinutes = (remainingMs + 59_999L) / 60_000L
        return if (totalMinutes >= 60L) {
            "剩 ${totalMinutes / 60L}h${(totalMinutes % 60L).toString().padStart(2, '0')}m"
        } else {
            "剩 ${totalMinutes}m"
        }
    }

    fun tierSummary(tier: ManagedPhoneTier, expiresAtMs: Long, nowMs: Long): String {
        if (tier == ManagedPhoneTier.OFF) return OFF_SUMMARY
        return "${tier.labelZh} · ${formatRemaining(expiresAtMs - nowMs)}"
    }

    fun plainTierSummary(tier: ManagedPhoneTier, expiresAtMs: Long, nowMs: Long): String {
        if (tier == ManagedPhoneTier.OFF) return OFF_PLAIN_SUMMARY
        return "${tier.plainLabelZh} · ${formatRemaining(expiresAtMs - nowMs)}"
    }

    fun compactBadge(tier: ManagedPhoneTier, expiresAtMs: Long, nowMs: Long): String {
        if (tier == ManagedPhoneTier.OFF) return ""
        return "托管 ${tier.shortLabelZh} · ${formatRemaining(expiresAtMs - nowMs)}"
    }

    fun whitelistSummary(packages: Set<String>, actions: Set<ManagedActionKind>): String {
        if (packages.isEmpty() && actions.isEmpty()) return "白名单为空（L1 仅可执行只读动作）"
        return "白名单 ${packages.size} 个应用 · ${actions.size} 个动作"
    }

    fun plainWhitelistSummary(
        packages: Set<String>,
        actions: Set<ManagedActionKind>,
        readOnlyActions: Set<ManagedActionKind>,
    ): String {
        val appText = if (packages.isEmpty()) "还没选应用" else "已选 ${packages.size} 个应用"
        val actionText = "已开 ${(actions + readOnlyActions).size} 项动作"
        return "$appText · $actionText"
    }

    fun appAlias(packageName: String): String =
        ManagedPhonePresets.starterApps.firstOrNull { it.packageName == packageName }?.labelZh
            ?: packageName.substringAfterLast('.').ifBlank { packageName }

    fun actionAlias(actionKind: ManagedActionKind): String =
        ManagedPhonePresets.actionToggles.firstOrNull { it.actionKind == actionKind }?.labelZh
            ?: actionKind.labelZh

    fun taskLabel(task: ManagedTaskRecord): String =
        "${actionAlias(task.actionKind)} · ${appAlias(task.targetPackage)}"

    fun reasonLabel(reason: ManagedGateReason): String = when (reason) {
        ManagedGateReason.ELDER_CARE_LOCKED -> "关怀模式中，托管先停一停"
        ManagedGateReason.ESTOP_KILLED -> "已急停，托管停止"
        ManagedGateReason.CIRCUIT_BREAKER_OPEN -> "连续没办成，已暂停；重置后再试"
        ManagedGateReason.SESSION_EXPIRED -> "托管时间到了，请重新选时长"
        ManagedGateReason.GATE1_TAINT_LOCKED -> "检测到敏感内容，先交给你处理"
        else -> reason.labelZh
    }

    fun timelineEntry(record: ManagedAuditRecord): String {
        val time = runCatching {
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(record.timestampMs))
        }.getOrDefault("--:--")
        val target = record.targetPackage?.let(::appAlias)
        val action = record.actionKind?.let(::actionAlias)
        val detail = listOfNotNull(action, target).joinToString(" · ")
        val body = when (record.eventType) {
            ManagedAuditEventType.CONFIG_CHANGED ->
                if (record.reasonCode == ManagedPhoneTier.OFF.name) "已关闭托管"
                else "已开启${ManagedPhoneTier.fromStoredValue(record.reasonCode).plainLabelZh}"
            ManagedAuditEventType.TASK_QUEUED -> "收下一件事：$detail"
            ManagedAuditEventType.TASK_STARTED -> "开始办：$detail"
            ManagedAuditEventType.TASK_COMPLETED -> "办好了：$detail"
            ManagedAuditEventType.TASK_FAILED -> "没办成：$detail"
            ManagedAuditEventType.TASK_BLOCKED -> "已拦下：$detail"
            ManagedAuditEventType.HUMAN_APPROVAL_REQUIRED -> "等你确认：$detail"
            ManagedAuditEventType.YIELDED_TO_HUMAN -> "先让给你：$detail"
            ManagedAuditEventType.RESUMED_FROM_YIELD -> "继续代办：$detail"
            ManagedAuditEventType.HANDOVER_RECEIVED -> "你说「交给你办」，继续代办"
            ManagedAuditEventType.EMERGENCY_STOP -> "已急停并退出托管"
            ManagedAuditEventType.ELDER_CARE_LOCKED -> "关怀模式中，托管已锁定"
            ManagedAuditEventType.SESSION_EXPIRED -> "托管时间到了，已停止"
            ManagedAuditEventType.CIRCUIT_BREAKER_OPEN -> "连续没办成，已暂停代办"
            ManagedAuditEventType.CIRCUIT_BREAKER_RESET -> "已恢复代办"
            ManagedAuditEventType.NOTIFICATION_TRIAGED -> "整理了一条通知${target?.let { " · $it" }.orEmpty()}"
        }
        return "$time  $body"
    }

    fun countLabel(count: Int): String = if (count > 99) "99+" else count.toString()
}