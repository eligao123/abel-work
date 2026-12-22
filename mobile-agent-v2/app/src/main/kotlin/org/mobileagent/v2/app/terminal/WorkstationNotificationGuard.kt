package org.mobileagent.v2.app.terminal

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings

enum class NotificationPermissionState {
    ENABLED,
    REQUESTABLE_RUNTIME,
    DISABLED_OPEN_SETTINGS,
}

/**
 * Notification permission status detector and settings redirector.
 *
 * Addresses the Android 13-15 behavior for apps targeting API <= 32 (including the
 * `workstation` flavor with `targetSdk = 28`): if the user dismisses or denies the system's
 * one-time notification dialog, Android will not show a second runtime prompt, so the UI must
 * inspect `NotificationManager.areNotificationsEnabled()` and route the user directly to the
 * system notification settings screen using `context.packageName`.
 */
object WorkstationNotificationGuard {
    const val RUNTIME_NOTIFICATION_API: Int = 33

    fun areNotificationsEnabled(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return manager.areNotificationsEnabled()
    }

    fun inspect(context: Context): NotificationPermissionState {
        val enabled = areNotificationsEnabled(context)
        val targetSdk = context.applicationInfo?.targetSdkVersion ?: Build.VERSION.SDK_INT
        val runtimeGranted = if (Build.VERSION.SDK_INT >= RUNTIME_NOTIFICATION_API) {
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return resolveState(
            sdkInt = Build.VERSION.SDK_INT,
            targetSdkVersion = targetSdk,
            notificationsEnabled = enabled,
            runtimePermissionGranted = runtimeGranted,
        )
    }

    internal fun resolveState(
        sdkInt: Int,
        targetSdkVersion: Int,
        notificationsEnabled: Boolean,
        runtimePermissionGranted: Boolean,
    ): NotificationPermissionState {
        if (notificationsEnabled && (sdkInt < RUNTIME_NOTIFICATION_API || runtimePermissionGranted)) {
            return NotificationPermissionState.ENABLED
        }
        if (sdkInt >= RUNTIME_NOTIFICATION_API &&
            targetSdkVersion >= RUNTIME_NOTIFICATION_API &&
            !runtimePermissionGranted
        ) {
            return NotificationPermissionState.REQUESTABLE_RUNTIME
        }
        return NotificationPermissionState.DISABLED_OPEN_SETTINGS
    }

    fun buildAppNotificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
}
