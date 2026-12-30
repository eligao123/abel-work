package org.mobileagent.v2.app.proactive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.MainActivity
import org.mobileagent.v2.app.Mode1AccessibilityService

/**
 * Delivers proactive watcher alerts: prefers the dynamic island via
 * [Mode1AccessibilityService.postMarsAlertToIsland], and falls back to a low-disturbance
 * notification channel when the island is unavailable (or while emergency stop is active).
 */
class ProactiveAlertNotifier(
    private val context: Context,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val islandPoster: (key: String, title: String, body: String, openIntent: Intent) -> Boolean = { key, title, body, intent ->
        Mode1AccessibilityService.postMarsAlertToIsland(key, title, body, intent)
    },
    private val notificationManagerProvider: (Context) -> NotificationManager? = { ctx ->
        ctx.getSystemService(NotificationManager::class.java)
    },
) {
    fun notifyAlert(alert: ProactiveAlert): Boolean {
        if (emergencyStopBus.isKilled()) return false
        val title = ProactiveWatcherStore.sanitizeAlertTitle(alert.title)
        val body = ProactiveWatcherStore.sanitizeSummary(alert.summary).ifEmpty { "有新的主动守望提醒" }
        val openIntent = Intent(context, MainActivity::class.java).apply {
            action = "${context.packageName}.OPEN_PROACTIVE_WATCHER"
            putExtra(EXTRA_WATCHER_ID, alert.watcherId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val islandPosted = runCatching {
            islandPoster(ISLAND_KEY, title, body, openIntent)
        }.getOrDefault(false)
        if (islandPosted) return true
        return try {
            val manager = notificationManagerProvider(context) ?: return false
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
            val pendingIntent = PendingIntent.getActivity(
                context,
                REQUEST_CODE,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setTimeoutAfter(NOTIFICATION_TIMEOUT_MS)
                .build()
            manager.notify(NOTIFICATION_ID_BASE + (alert.watcherId.hashCode() and 0x0FFF), notification)
            true
        } catch (_: SecurityException) {
            // Missing POST_NOTIFICATIONS must never crash the caller.
            false
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        const val CHANNEL_ID = "abel_proactive_watchers"
        const val CHANNEL_NAME = "Abel 主动守望"
        const val ISLAND_KEY = "proactive-watcher"
        const val EXTRA_WATCHER_ID = "watcher_id"
        const val NOTIFICATION_ID_BASE = 0x6100
        const val REQUEST_CODE = 0x6100
        const val NOTIFICATION_TIMEOUT_MS = 12_000L
    }
}