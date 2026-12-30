package org.mobileagent.v2.app

import android.app.KeyguardManager
import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.mobileagent.v2.app.managed.ManagedPhoneNotificationBus
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore

/**
 * Route 2 system notification listener for the Dynamic Island capsule.
 * Feeds live One UI notification posts, progress updates, and removals into [Mode1AccessibilityService]
 * strictly in transient memory (zero DB persistence, zero logcat PII, never sent to cloud models).
 */
class DynamicIslandNotificationListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        current = this
    }

    override fun onListenerDisconnected() {
        if (current === this) current = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val config = MarsControlPrefsStore.load(applicationContext).dynamicIsland
        if (!config.notificationsEnabled) return
        if (EmergencyStopBus.GLOBAL.isKilled()) return
        val notification = sbn.notification ?: return
        // Skip silent group summary wrappers so only real notifications surface.
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
        val body = listOfNotNull(bigText, text, subText).firstOrNull { it.isNotBlank() }.orEmpty()

        val maxProgress = extras?.getInt(Notification.EXTRA_PROGRESS_MAX, 0) ?: 0
        val progress = extras?.getInt(Notification.EXTRA_PROGRESS, 0) ?: 0
        val indeterminate = extras?.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false) ?: false
        val progressPercent = if (maxProgress > 0 && !indeterminate) {
            ((progress.coerceIn(0, maxProgress) * 100) / maxProgress).coerceIn(0, 100)
        } else {
            null
        }

        val ongoing = sbn.isOngoing || (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0
        // Ignore pure background persistent foreground services unless they report live progress.
        if (ongoing && progressPercent == null) return

        val pkg = sbn.packageName.orEmpty()
        val appLabel = resolveAppLabel(pkg)
        val safeActions = notification.actions.orEmpty()
            .asSequence()
            .filter { it.remoteInputs.isNullOrEmpty() && !it.title.isNullOrBlank() && it.actionIntent != null }
            .take(2)
            .map { DynamicIslandNotificationAction(it.title.toString().trim().take(12), it.actionIntent) }
            .toList()

        val locked = runCatching {
            getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        }.getOrDefault(false)

        val raw = DynamicIslandNotification(
            key = sbn.key,
            packageName = pkg,
            appLabel = appLabel,
            title = title,
            body = body,
            progressPercent = progressPercent,
            ongoing = ongoing,
            sensitive = notification.visibility == Notification.VISIBILITY_PRIVATE ||
                notification.visibility == Notification.VISIBILITY_SECRET,
            timestampMs = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis(),
            contentIntent = notification.contentIntent,
            actions = safeActions,
        )
        val sanitized = NotificationPrivacyFilter.sanitize(
            raw = raw,
            ownPackageName = packageName,
            hideSensitiveBody = config.hideSensitiveBody,
            deviceLocked = locked,
        ) ?: return

        ManagedPhoneNotificationBus.dispatch(sanitized)
        Mode1AccessibilityService.current?.postIslandNotification(sanitized)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        Mode1AccessibilityService.current?.removeIslandNotification(key)
    }

    private fun resolveAppLabel(pkg: String): String = runCatching {
        val info = packageManager.getApplicationInfo(pkg, 0)
        packageManager.getApplicationLabel(info)?.toString()?.trim().orEmpty()
    }.getOrDefault("").ifBlank { pkg.substringAfterLast('.') }

    companion object {
        @Volatile
        private var current: DynamicIslandNotificationListenerService? = null

        fun dismissSystemNotification(key: String) {
            runCatching { current?.cancelNotification(key) }
        }

        fun isNotificationAccessEnabled(context: Context): Boolean {
            val enabled = runCatching {
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            }.getOrNull().orEmpty()
            val expected = ComponentName(context, DynamicIslandNotificationListenerService::class.java).flattenToString()
            val shortExpected = ComponentName(context, DynamicIslandNotificationListenerService::class.java).flattenToShortString()
            return enabled.split(':').any { it == expected || it == shortExpected }
        }
    }
}
