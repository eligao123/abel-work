package org.mobileagent.v2.app

import android.app.PendingIntent

/** Safe, non-remote-input action exposed inside an expanded Dynamic Island notification card. */
internal data class DynamicIslandNotificationAction(
    val label: String,
    val intent: PendingIntent? = null,
)

/**
 * Transient in-memory notification model rendered by the Dynamic Island overlay.
 * Never persisted to SQLite, never logged to logcat, and never forwarded to cloud models.
 */
internal data class DynamicIslandNotification(
    val key: String,
    val packageName: String,
    val appLabel: String,
    val title: String,
    val body: String,
    val progressPercent: Int? = null,
    val ongoing: Boolean = false,
    val sensitive: Boolean = false,
    val timestampMs: Long = 0L,
    val contentIntent: PendingIntent? = null,
    val actions: List<DynamicIslandNotificationAction> = emptyList(),
    val openMarsAlert: (() -> Boolean)? = null,
) {
    val isMarsAlert: Boolean get() = openMarsAlert != null

    fun open(): Boolean = runCatching {
        openMarsAlert?.let { return@runCatching it() }
        val intent = contentIntent ?: return@runCatching false
        intent.send()
        true
    }.getOrDefault(false)
}

internal fun canPresentMarsAlert(
    preferred: Boolean,
    connected: Boolean,
    emergencyStopped: Boolean,
    mode1OccupiesIsland: Boolean,
    previewEnabled: Boolean,
    deviceLocked: Boolean,
): Boolean = preferred && connected && !emergencyStopped && !mode1OccupiesIsland && !previewEnabled && !deviceLocked

internal object NotificationPrivacyFilter {
    const val REDACTED_BODY = "收到一条敏感通知（点击查看）"
    private const val DEDUPE_WINDOW_MS = 1_500L

    private val IGNORED_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.adbkeyboard",
    ) + OemSystemPackages.IME_PACKAGES

    private val SENSITIVE_COPY = Regex(
        "(?:验证码|校验码|动态码|短信码|安全码|口令|密码|银行|支付|付款|转账|扣款|入账|余额|账单|取现|信用卡|" +
            "\\b(?:otp|passcode|password|verification\\s*code|pin\\s*code|bank|payment|transfer)\\b)",
        RegexOption.IGNORE_CASE,
    )

    private val SENSITIVE_PACKAGES = Regex(
        "(?i)(?:bank|alipay|wallet|unionpay|icbc|cmb|ccb|abc|boc|psbc|spdb|citic|pingan|paypal)",
    )

    fun isIgnoredPackage(packageName: String, ownPackageName: String): Boolean =
        packageName.isBlank() || packageName == ownPackageName || packageName in IGNORED_PACKAGES

    fun isSensitive(
        packageName: String,
        title: String,
        body: String,
        deviceLocked: Boolean,
    ): Boolean = deviceLocked ||
        SENSITIVE_PACKAGES.containsMatchIn(packageName) ||
        SENSITIVE_COPY.containsMatchIn(title) ||
        SENSITIVE_COPY.containsMatchIn(body)

    fun sanitize(
        raw: DynamicIslandNotification,
        ownPackageName: String,
        hideSensitiveBody: Boolean,
        deviceLocked: Boolean,
    ): DynamicIslandNotification? {
        if (isIgnoredPackage(raw.packageName, ownPackageName)) return null
        val cleanTitle = raw.title.trim().take(48)
        val cleanBody = raw.body.trim().take(160)
        if (cleanTitle.isEmpty() && cleanBody.isEmpty() && raw.progressPercent == null) return null
        val sensitive = raw.sensitive || isSensitive(raw.packageName, cleanTitle, cleanBody, deviceLocked)
        return if (sensitive && hideSensitiveBody) {
            raw.copy(
                title = raw.appLabel.ifBlank { cleanTitle.ifBlank { "新通知" } },
                body = REDACTED_BODY,
                sensitive = true,
                actions = emptyList(),
            )
        } else {
            raw.copy(
                title = cleanTitle.ifBlank { raw.appLabel.ifBlank { "新通知" } },
                body = cleanBody,
                sensitive = sensitive,
            )
        }
    }

    fun marsAlertBody(item: DynamicIslandNotification, hideSensitiveBody: Boolean): String =
        if (hideSensitiveBody && isSensitive(item.packageName, item.title, item.body, deviceLocked = false)) {
            REDACTED_BODY
        } else {
            item.body
        }

    fun isDuplicateBurst(
        previous: DynamicIslandNotification?,
        incoming: DynamicIslandNotification,
    ): Boolean {
        if (previous == null) return false
        if (previous.packageName != incoming.packageName) return false
        if (previous.title != incoming.title || previous.body != incoming.body) return false
        if (previous.progressPercent != incoming.progressPercent) return false
        val delta = incoming.timestampMs - previous.timestampMs
        return delta in 0L..DEDUPE_WINDOW_MS
    }
}

/**
 * Bounded in-memory queue for Dynamic Island notifications.
 * Updates with the same system notification key replace in-place (enabling live progress updates
 * for takeout, ride-hailing, downloads, and media without duplicating cards).
 */
internal class DynamicIslandNotificationQueue(private val maxSize: Int = 3) {
    private val items = ArrayDeque<DynamicIslandNotification>()
    private var lastAccepted: DynamicIslandNotification? = null

    val current: DynamicIslandNotification? get() = items.firstOrNull()
    val size: Int get() = items.size

    fun enqueue(incoming: DynamicIslandNotification): Boolean {
        val existingIdx = items.indexOfFirst { it.key == incoming.key }
        if (existingIdx >= 0) {
            val existing = items[existingIdx]
            if (NotificationPrivacyFilter.isDuplicateBurst(existing, incoming)) return false
            items[existingIdx] = incoming
            lastAccepted = incoming
            return true
        }
        if (NotificationPrivacyFilter.isDuplicateBurst(lastAccepted, incoming)) return false
        // Promote brand-new notifications to the front of the island so they surface immediately.
        items.addFirst(incoming)
        while (items.size > maxSize) items.removeLast()
        lastAccepted = incoming
        return true
    }

    /** Mars events dedupe by route key and only enter the queue when the front card can be shown. */
    fun offerMarsAlert(incoming: DynamicIslandNotification, confirm: () -> Boolean): Boolean {
        val previous = items.toList()
        items.removeAll { it.key == incoming.key }
        items.addFirst(incoming)
        while (items.size > maxSize) items.removeLast()
        var accepted = false
        try {
            accepted = confirm()
            return accepted
        } finally {
            if (!accepted) {
                items.clear()
                items.addAll(previous)
            }
        }
    }

    fun removeByKey(key: String): Boolean = items.removeAll { it.key == key }

    fun removeMarsAlerts(): Boolean = items.removeAll { it.isMarsAlert }

    fun removeMirroredNotifications() {
        items.removeAll { !it.isMarsAlert }
        lastAccepted = null
    }

    fun dismissCurrent(): DynamicIslandNotification? = if (items.isEmpty()) null else items.removeFirst()

    fun clear() {
        items.clear()
        lastAccepted = null
    }
}
