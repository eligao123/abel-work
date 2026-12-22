package org.mobileagent.v2.app.fastbrain

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.provider.CalendarContract
import android.provider.MediaStore
import android.view.KeyEvent
import org.mobileagent.v2.app.AppLaunchOutcome
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.InstalledAppResolver
import org.mobileagent.v2.app.Mode1AccessibilityService
import org.mobileagent.v2.spi.WindowSecurityState
import java.net.URI
import java.util.Locale

/**
 * Production Android platform implementation of [FastBrainActionExecutor] (`minSdk = 28` compatible).
 *
 * Bridges L0 queries and zero-new-permission L1 primitives directly to Android Framework APIs
 * while enforcing fail-closed safety invariants:
 * - Every mutating / launching / global L1 action checks [EmergencyStopBus] (and dispatch guard).
 * - App launches route through [InstalledAppResolver] (blocking self/system-installer packages).
 * - Screenshots enforce `FLAG_SECURE` check and API 28+ (`Build.VERSION_CODES.P`) version guard.
 * - Thermal status queries guard API 29+ (`Build.VERSION_CODES.Q`); storage queries stay strictly
 *   inside internal `appContext.filesDir` (never scanning `/sdcard` or external user files).
 * - URL launches enforce a strict `https://` whitelist with valid non-blank host and no userInfo.
 */
class AndroidFastBrainExecutor(
    context: Context,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val appResolverProvider: () -> InstalledAppResolver = {
        InstalledAppResolver.forContext(context.applicationContext, emergencyStopBus)
    },
    private val accessibilityServiceProvider: () -> Mode1AccessibilityService? = {
        Mode1AccessibilityService.current
    },
    private val isCurrentWindowFlagSecure: () -> Boolean = {
        Mode1AccessibilityService.current?.screenObserver?.latestTargets?.surface?.effectiveWindowSecurityState ==
            WindowSecurityState.SUSPECTED_PROTECTED
    },
    private val localNoteSink: (String) -> Boolean = { true },
    private val dispatchGeneration: () -> Any? = emergencyStopBus::dispatchGeneration,
) : FastBrainActionExecutor {
    private val appContext = context.applicationContext

    override fun queryBatterySummary(): String = runCatching {
        val bm = appContext.getSystemService(BatteryManager::class.java)
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = bm?.isCharging == true
        if (pct in 0..100) "当前电量 $pct%（${if (charging) "充电中" else "未充电"}）" else "电量信息不可用"
    }.getOrDefault("电量信息不可用")

    override fun queryVolumeSummary(): String = runCatching {
        val am = appContext.getSystemService(AudioManager::class.java) ?: return "音量服务不可用"
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val pct = (cur * 100) / max
        val ringer = when (am.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "静音"
            AudioManager.RINGER_MODE_VIBRATE -> "震动"
            else -> "响铃"
        }
        "媒体音量 $pct% ($cur/$max)，响铃模式：$ringer"
    }.getOrDefault("音量信息不可用")

    override fun queryStorageMemoryThermalSummary(): String = runCatching {
        // Strictly queries internal app data StatFs & ActivityManager RAM — never /sdcard.
        val stat = StatFs(appContext.filesDir.absolutePath)
        val availGb = stat.availableBytes / (1024.0 * 1024.0 * 1024.0)
        val am = appContext.getSystemService(ActivityManager::class.java)
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val availRamMb = memInfo.availMem / (1024L * 1024L)
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = appContext.getSystemService(PowerManager::class.java)
            when (pm?.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> "正常"
                PowerManager.THERMAL_STATUS_LIGHT -> "轻度发热"
                PowerManager.THERMAL_STATUS_MODERATE -> "中度发热"
                PowerManager.THERMAL_STATUS_SEVERE -> "严重发热"
                else -> "高温"
            }
        } else {
            "API<29不支持"
        }
        String.format(Locale.ROOT, "可用存储 %.1f GB，可用内存 %d MB，温控：%s", availGb, availRamMb, thermal)
    }.getOrDefault("系统状态暂不可用")

    override fun launchApp(packageName: String, activityName: String?): Boolean {
        if (emergencyStopBus.isKilled()) return false
        val resolver = appResolverProvider()
        if (resolver.isBlockedPackage(packageName)) return false
        val outcome = runCatching { resolver.launch(packageName = packageName, appName = null) }.getOrNull()
        if (outcome is AppLaunchOutcome.Launched) return true
        if (outcome is AppLaunchOutcome.Blocked) return false
        val explicitActivity = activityName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val fallbackIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(packageName, explicitActivity))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return startGuardedActivity(fallbackIntent)
    }

    override fun setTorchNative(cameraId: String, enabled: Boolean): Boolean = runGuarded {
        val cm = appContext.getSystemService(CameraManager::class.java) ?: return@runGuarded false
        cm.setTorchMode(cameraId, enabled)
        true
    }

    override fun setVolume(directionOrPercent: String): Boolean = runGuarded {
        val am = appContext.getSystemService(AudioManager::class.java) ?: return@runGuarded false
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        when (directionOrPercent.uppercase(Locale.ROOT)) {
            "UP" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
            "DOWN" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
            "MUTE" -> am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            "MAX" -> am.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
            else -> {
                val pct = directionOrPercent.toIntOrNull()?.coerceIn(0, 100) ?: return@runGuarded false
                am.setStreamVolume(AudioManager.STREAM_MUSIC, (max * pct) / 100, 0)
            }
        }
        true
    }

    override fun setRingerMode(mode: String): Boolean = runGuarded {
        val am = appContext.getSystemService(AudioManager::class.java) ?: return@runGuarded false
        val target = when (mode.uppercase(Locale.ROOT)) {
            "VIBRATE" -> AudioManager.RINGER_MODE_VIBRATE
            "SILENT" -> AudioManager.RINGER_MODE_SILENT
            else -> AudioManager.RINGER_MODE_NORMAL
        }
        am.ringerMode = target
        true
    }

    override fun dispatchMediaKey(command: String): Boolean = runGuarded {
        val am = appContext.getSystemService(AudioManager::class.java) ?: return@runGuarded false
        val keyCode = when (command.uppercase(Locale.ROOT)) {
            "NEXT" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "PREVIOUS" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "PAUSE" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        true
    }

    override fun performGlobalAction(actionKind: FastBrainActionKind): Boolean {
        if (emergencyStopBus.isKilled()) return false
        if (actionKind == FastBrainActionKind.GLOBAL_ACTION_SCREENSHOT) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
            if (runCatching { isCurrentWindowFlagSecure() }.getOrDefault(true)) return false
        }
        if (actionKind == FastBrainActionKind.GLOBAL_ACTION_LOCK_SCREEN &&
            Build.VERSION.SDK_INT < Build.VERSION_CODES.P
        ) {
            return false
        }
        val service = accessibilityServiceProvider() ?: return false
        val globalId = when (actionKind) {
            FastBrainActionKind.GLOBAL_ACTION_QUICK_SETTINGS -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            FastBrainActionKind.GLOBAL_ACTION_SCREENSHOT -> AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT
            FastBrainActionKind.GLOBAL_ACTION_LOCK_SCREEN -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            FastBrainActionKind.GLOBAL_ACTION_NOTIFICATIONS -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            FastBrainActionKind.GLOBAL_ACTION_SPLIT_SCREEN -> AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
            FastBrainActionKind.GLOBAL_ACTION_BACK -> AccessibilityService.GLOBAL_ACTION_BACK
            FastBrainActionKind.GLOBAL_ACTION_HOME -> AccessibilityService.GLOBAL_ACTION_HOME
            FastBrainActionKind.GLOBAL_ACTION_RECENTS -> AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> return false
        }
        return runGuarded { service.performGlobalAction(globalId) }
    }

    override fun openCameraPreview(targetPackage: String?): Boolean {
        val intent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
            targetPackage?.takeIf { it.isNotBlank() }?.let(::setPackage)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (startGuardedActivity(intent)) return true
        if (!targetPackage.isNullOrBlank()) {
            return startGuardedActivity(
                Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        return false
    }

    override fun openRecorderUi(targetPackage: String?): Boolean {
        val intent = Intent(MediaStore.Audio.Media.RECORD_SOUND_ACTION).apply {
            targetPackage?.takeIf { it.isNotBlank() }?.let(::setPackage)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (startGuardedActivity(intent)) return true
        val generic = Intent(MediaStore.Audio.Media.RECORD_SOUND_ACTION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!targetPackage.isNullOrBlank() && startGuardedActivity(generic)) return true
        return targetPackage?.takeIf { it.isNotBlank() }?.let { launchApp(it, null) } ?: false
    }

    override fun openDialerDraft(phoneNumber: String?): Boolean {
        val sanitized = phoneNumber.orEmpty().filter { it.isDigit() || it in "+*#-" }
        val uri = Uri.parse("tel:$sanitized")
        return startGuardedActivity(Intent(Intent.ACTION_DIAL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun openSmsDraft(recipient: String?, body: String?): Boolean {
        val sanitizedRecipient = recipient.orEmpty().filter { it.isDigit() || it in "+-" }
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$sanitizedRecipient")).apply {
            body?.let { putExtra("sms_body", it) }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return startGuardedActivity(intent)
    }

    override fun openCalendarDraft(title: String?): Boolean {
        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            title?.let { putExtra(CalendarContract.Events.TITLE, it) }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return startGuardedActivity(intent)
    }

    override fun openMapQuery(query: String): Boolean {
        val clean = query.trim()
        if (clean.isEmpty()) return false
        val uri = Uri.parse("geo:0,0?q=${Uri.encode(clean)}")
        return startGuardedActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun openHttpsUrl(url: String): Boolean {
        if (!isStrictHttpsUrl(url)) return false
        return startGuardedActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url.trim())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun writeClipboard(text: String): Boolean = runGuarded {
        val cm = appContext.getSystemService(ClipboardManager::class.java) ?: return@runGuarded false
        cm.setPrimaryClip(ClipData.newPlainText("mars_fast_brain", text))
        true
    }

    override fun openShareSheet(text: String): Boolean {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        val chooser = Intent.createChooser(send, "分享内容").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return startGuardedActivity(chooser)
    }

    override fun addLocalNote(content: String): Boolean = runGuarded {
        localNoteSink(content)
    }

    private fun startGuardedActivity(intent: Intent): Boolean = runGuarded {
        try {
            appContext.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun runGuarded(action: () -> Boolean): Boolean {
        val generation = dispatchGeneration() ?: return false
        return emergencyStopBus.withDispatchGuard(generation) {
            runCatching { action() }.getOrDefault(false)
        } == true
    }

    companion object {
        internal fun isStrictHttpsUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (!trimmed.startsWith("https://", ignoreCase = true)) return false
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
            return uri.scheme.equals("https", ignoreCase = true) &&
                !uri.host.isNullOrBlank() &&
                uri.userInfo == null
        }
    }
}
