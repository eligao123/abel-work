package org.mobileagent.v2.app.managed

import org.mobileagent.v2.app.DynamicIslandNotification
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet

/** Deterministic first-pass notification classes produced locally on device. */
enum class ManagedNotificationCategory(val labelZh: String, val localOnly: Boolean, val priority: Int) {
    OTP_AUTHENTICATOR("验证码/2FA", localOnly = true, priority = 100),
    FINANCIAL("金融/支付", localOnly = true, priority = 95),
    HUMAN_CHECK("人机校验", localOnly = true, priority = 90),
    SECURE_REDACTED("敏感内容", localOnly = true, priority = 80),
    MESSAGING("消息", localOnly = false, priority = 60),
    RIDE("出行", localOnly = false, priority = 50),
    REMINDER("日程提醒", localOnly = false, priority = 45),
    DELIVERY("快递物流", localOnly = false, priority = 40),
    SYSTEM("系统", localOnly = false, priority = 20),
    OTHER("其他", localOnly = false, priority = 10),
}

/**
 * Sanitized triage record. It deliberately carries no raw title/body; `summaryZh` is a
 * fixed category template so OTP codes, balances, or chat copy never leave the device.
 */
data class ManagedTriageResult(
    val category: ManagedNotificationCategory,
    val packageName: String,
    val appLabel: String,
    val summaryZh: String,
    val localOnly: Boolean,
    val cloudAllowed: Boolean,
    val requiresHumanApproval: Boolean,
    val priority: Int,
    val timestampMs: Long,
    val notificationKeyHash: String,
)

/** The only cloud-eligible shape; local-only categories never produce one. */
data class ManagedCloudSafePayload(
    val category: ManagedNotificationCategory,
    val appLabel: String,
    val summaryZh: String,
)

/**
 * Deterministic, local-first notification triage strictly over sanitized
 * [DynamicIslandNotification] items. OTP / banking / payment / human-check / sensitive
 * notifications are marked local-only and can never yield a cloud payload.
 */
internal class ManagedNotificationTriageEngine(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val maxRetained: Int = DEFAULT_MAX_RETAINED,
) {
    init {
        require(maxRetained >= 1) { "maxRetained must be positive" }
    }

    private val lock = Any()
    private val recentResults = ArrayDeque<ManagedTriageResult>()

    fun triage(notification: DynamicIslandNotification): ManagedTriageResult {
        val safePackage = notification.packageName.trim().take(MAX_PACKAGE_LENGTH)
        val safeAppLabel = sanitizeAppLabel(notification.appLabel)
        val combined = (notification.title + "\n" + notification.body).take(MAX_SCAN_CHARS)
        val category = classify(safePackage, combined, notification.sensitive)
        val localOnly = category.localOnly
        val summary = if (localOnly) {
            "$safeAppLabel · ${category.labelZh}（仅本机处理，内容不外发）"
        } else {
            "$safeAppLabel · ${category.labelZh}通知"
        }
        val timestamp = if (notification.timestampMs > 0L) notification.timestampMs else nowMs()
        val result = ManagedTriageResult(
            category = category,
            packageName = safePackage,
            appLabel = safeAppLabel,
            summaryZh = summary,
            localOnly = localOnly,
            cloudAllowed = !localOnly,
            requiresHumanApproval = localOnly || category == ManagedNotificationCategory.MESSAGING,
            priority = category.priority,
            timestampMs = timestamp,
            notificationKeyHash = hashKey(notification.key),
        )
        synchronized(lock) {
            recentResults.addLast(result)
            while (recentResults.size > maxRetained) recentResults.removeFirst()
        }
        return result
    }

    fun recent(limit: Int = maxRetained): List<ManagedTriageResult> = synchronized(lock) {
        val take = limit.coerceIn(0, recentResults.size)
        if (take == 0) emptyList() else recentResults.toList().takeLast(take).reversed()
    }

    fun clear() = synchronized(lock) { recentResults.clear() }

    /** Returns a cloud-safe summary only for non-local categories; local-only returns null. */
    fun cloudPayloadFor(result: ManagedTriageResult): ManagedCloudSafePayload? {
        if (!result.cloudAllowed || result.localOnly) return null
        return ManagedCloudSafePayload(result.category, result.appLabel, result.summaryZh)
    }

    private fun classify(packageName: String, copy: String, sensitive: Boolean): ManagedNotificationCategory {
        if (ManagedPackageClassifier.classify(packageName) == ManagedPackageClass.AUTHENTICATOR) {
            return ManagedNotificationCategory.OTP_AUTHENTICATOR
        }
        if (HUMAN_CHECK_COPY.containsMatchIn(copy)) return ManagedNotificationCategory.HUMAN_CHECK
        if (OTP_COPY.containsMatchIn(copy)) return ManagedNotificationCategory.OTP_AUTHENTICATOR
        if (ManagedPackageClassifier.classify(packageName) == ManagedPackageClass.FINANCIAL ||
            FINANCIAL_COPY.containsMatchIn(copy)
        ) {
            return ManagedNotificationCategory.FINANCIAL
        }
        if (sensitive) return ManagedNotificationCategory.SECURE_REDACTED
        if (MESSAGING_COPY.containsMatchIn(copy) || MESSAGING_TOKENS.containsMatchIn(packageName.lowercase())) {
            return ManagedNotificationCategory.MESSAGING
        }
        if (RIDE_COPY.containsMatchIn(copy)) return ManagedNotificationCategory.RIDE
        if (REMINDER_COPY.containsMatchIn(copy) || REMINDER_TOKENS.containsMatchIn(packageName.lowercase())) {
            return ManagedNotificationCategory.REMINDER
        }
        if (DELIVERY_COPY.containsMatchIn(copy)) return ManagedNotificationCategory.DELIVERY
        if (SYSTEM_COPY.containsMatchIn(copy) || SYSTEM_TOKENS.containsMatchIn(packageName.lowercase())) {
            return ManagedNotificationCategory.SYSTEM
        }
        return ManagedNotificationCategory.OTHER
    }

    private fun sanitizeAppLabel(raw: String): String {
        val cleaned = raw.filterNot { it.isISOControl() }.trim().take(MAX_APP_LABEL_CHARS)
        return cleaned.ifEmpty { "应用" }
    }

    private fun hashKey(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val builder = StringBuilder(16)
        for (index in 0 until 8) {
            val value = digest[index].toInt() and 0xFF
            builder.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
        return builder.toString()
    }

    companion object {
        const val DEFAULT_MAX_RETAINED = 40
        private const val MAX_SCAN_CHARS = 600
        private const val MAX_PACKAGE_LENGTH = 128
        private const val MAX_APP_LABEL_CHARS = 16
        private const val HEX = "0123456789abcdef"

        private val OTP_COPY = Regex(
            """(?:验证码|校验码|动态码|短信码|安全码|\botp\b|passcode|verification\s*code|one[- ]?time\s*(?:code|password)|login\s*code|two[- ]?factor|\b2fa\b)""",
            RegexOption.IGNORE_CASE,
        )
        private val FINANCIAL_COPY = Regex(
            """(?:银行|支付|付款|收款|转账|汇款|扣款|入账|余额|账单|取现|信用卡|借记卡|微信支付|支付宝|云闪付|银联|理财|贷款|还款|bank|payment|transfer|debit|credit|balance|invoice|wechat\s*pay|alipay|unionpay|paypal)""",
            RegexOption.IGNORE_CASE,
        )
        private val HUMAN_CHECK_COPY = Regex(
            """(?:人机验证|人机校验|滑块验证|拼图验证|安全验证|captcha|i'?m not a robot|not a robot|human\s*verification)""",
            RegexOption.IGNORE_CASE,
        )
        private val MESSAGING_COPY = Regex(
            """(?:发来|回复|消息|聊天|短信|未接来电|missed\s*call|new\s*message|sent\s*you|replied)""",
            RegexOption.IGNORE_CASE,
        )
        private val MESSAGING_TOKENS = Regex(
            """(?:^|[._])(?:sms|mms|messaging|messages|messenger|dialer|phone|wechat|mobileqq|whatsapp|telegram|signal|orca|line|kakaotalk)(?:[._]|$)""",
        )
        private val RIDE_COPY = Regex(
            """(?:行程|司机|打车|叫车|滴滴|高德|uber|lyft|didi|ride|trip|driver)""",
            RegexOption.IGNORE_CASE,
        )
        private val REMINDER_COPY = Regex(
            """(?:提醒|闹钟|日程|会议|待办|备忘|alarm|reminder|calendar|meeting|event|todo)""",
            RegexOption.IGNORE_CASE,
        )
        private val REMINDER_TOKENS = Regex(
            """(?:^|[._])(?:calendar|clock|alarm|reminder|notes)(?:[._]|$)""",
        )
        private val DELIVERY_COPY = Regex(
            """(?:快递|物流|包裹|派件|取件|驿站|菜鸟|丰巢|顺丰|中通|圆通|申通|韵达|京东物流|delivery|parcel|shipment|courier|pickup)""",
            RegexOption.IGNORE_CASE,
        )
        private val SYSTEM_COPY = Regex(
            """(?:系统更新|系统升级|软件更新|存储空间|电量|下载完成|正在运行|system\s*update|software\s*update|battery|storage)""",
            RegexOption.IGNORE_CASE,
        )
        private val SYSTEM_TOKENS = Regex(
            """^(?:android|com\.android\.(?:systemui|providers|server\.telecom)|com\.google\.android\.(?:gms|apps\.wellbeing))""",
        )
    }
}

/**
 * Lightweight in-process hand-off from [org.mobileagent.v2.app.DynamicIslandNotificationListenerService]
 * into managed-mode triage. When managed mode is OFF it is a pure no-op. It never logs, never
 * persists, and never forwards the notification object anywhere except registered local listeners.
 */
internal object ManagedPhoneNotificationBus {
    private val listeners = CopyOnWriteArraySet<(DynamicIslandNotification) -> Unit>()

    @Volatile
    private var active: Boolean = false

    fun setActive(active: Boolean) {
        this.active = active
    }

    fun isActive(): Boolean = active

    fun addListener(listener: (DynamicIslandNotification) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (DynamicIslandNotification) -> Unit) {
        listeners.remove(listener)
    }

    fun listenerCount(): Int = listeners.size

    /** Returns true when at least one local listener consumed the sanitized notification. */
    fun dispatch(notification: DynamicIslandNotification): Boolean {
        if (!active || listeners.isEmpty()) return false
        var delivered = false
        for (listener in listeners) {
            val ok = runCatching { listener(notification) }.isSuccess
            if (ok) delivered = true
        }
        return delivered
    }

    internal fun resetForTest() {
        active = false
        listeners.clear()
    }
}