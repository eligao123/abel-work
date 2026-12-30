package org.mobileagent.v2.app.fastbrain

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.MediaStore
import android.provider.Settings
import java.util.Locale

enum class PhoneCapabilityCategory(val wire: String, val labelZh: String) {
    NETWORK("network", "网络与连接"),
    DISPLAY_SOUND("display_sound", "显示与声音"),
    DEVICE_HEALTH("device_health", "电池与存储"),
    APPS_PRIVACY("apps_privacy", "应用与隐私"),
    SYSTEM("system", "系统设置"),
    NATIVE_TOOLS("native_tools", "原生工具");

    companion object {
        fun parse(raw: String?): PhoneCapabilityCategory? =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) || it.name.equals(raw?.trim(), ignoreCase = true) }
    }
}

data class PhoneCapabilitySpec(
    val id: String,
    val category: PhoneCapabilityCategory,
    val labelZh: String,
    val descriptionZh: String,
    val action: String,
    val fallbackId: String? = "system_settings_root",
    val aliases: List<String> = emptyList(),
    val elderCareBlocked: Boolean = false,
    val acceptsQuery: Boolean = false,
    val acceptsUriPrefix: String? = null,
    val packageScoped: Boolean = false,
)

data class InstalledAppSummary(
    val label: String,
    val packageName: String,
)

data class PhoneCapabilityMatch(
    val spec: PhoneCapabilitySpec,
    val supportedOnDevice: Boolean,
    val effectiveSupported: Boolean,
    val fallbackIdUsed: String?,
    val score: Int,
)

data class PhoneCapabilityDiscoveryResult(
    val query: String,
    val matches: List<PhoneCapabilityMatch>,
    val matchedApps: List<InstalledAppSummary>,
)

data class PhoneCapabilityLaunchResult(
    val opened: Boolean,
    val openedId: String?,
    val usedFallback: Boolean,
    val message: String,
)

interface PhoneCapabilityProbe {
    fun isSupported(spec: PhoneCapabilitySpec): Boolean
    fun installedApps(): List<InstalledAppSummary>
}

interface PhoneCapabilityLauncher {
    fun openCapability(spec: PhoneCapabilitySpec, query: String? = null): PhoneCapabilityLaunchResult
    fun openInstalledApp(packageName: String): PhoneCapabilityLaunchResult
}

/**
 * Curated allowlist of safe, read-only navigation & native tool intents so the text model
 * can discover what the user's phone actually supports (via PackageManager probe) and jump
 * straight there in 1 call instead of wasting multi-step accessibility loops.
 */
object PhoneCapabilityCatalog {
    val CATALOG: List<PhoneCapabilitySpec> = listOf(
        // Network
        PhoneCapabilitySpec("wifi_settings", PhoneCapabilityCategory.NETWORK, "Wi-Fi 与无线网", "打开 Wi-Fi 网络连接与开关设置", Settings.ACTION_WIFI_SETTINGS, aliases = listOf("wifi", "wi-fi", "无线网", "联网", "局域网", "wlan")),
        PhoneCapabilitySpec("bluetooth_settings", PhoneCapabilityCategory.NETWORK, "蓝牙", "打开蓝牙配对与设备列表", Settings.ACTION_BLUETOOTH_SETTINGS, aliases = listOf("bluetooth", "bt", "耳机", "配对", "蓝牙")),
        PhoneCapabilitySpec("nfc_settings", PhoneCapabilityCategory.NETWORK, "NFC 与门禁卡", "打开 NFC 开关与非接触付款设置", Settings.ACTION_NFC_SETTINGS, fallbackId = "wireless_settings", aliases = listOf("nfc", "门禁卡", "刷卡", "公交卡", "触碰")),
        PhoneCapabilitySpec("airplane_mode_settings", PhoneCapabilityCategory.NETWORK, "飞行模式", "打开飞行模式设置页", Settings.ACTION_AIRPLANE_MODE_SETTINGS, fallbackId = "wireless_settings", aliases = listOf("飞行模式", "airplane", "flight")),
        PhoneCapabilitySpec("mobile_network_settings", PhoneCapabilityCategory.NETWORK, "移动网络与流量", "打开 SIM 卡、流量与蜂窝网络设置", Settings.ACTION_DATA_ROAMING_SETTINGS, fallbackId = "wireless_settings", aliases = listOf("流量", "移动网络", "漫游", "5g", "sim", "data", "热点")),
        PhoneCapabilitySpec("vpn_settings", PhoneCapabilityCategory.NETWORK, "VPN", "打开 VPN 连接配置页", Settings.ACTION_VPN_SETTINGS, fallbackId = "wireless_settings", aliases = listOf("vpn", "代理", "专网")),
        PhoneCapabilitySpec("wireless_settings", PhoneCapabilityCategory.NETWORK, "网络与连接总页", "打开无线和网络总设置", Settings.ACTION_WIRELESS_SETTINGS, aliases = listOf("热点", "共享", "无线", "网络", "hotspot", "tethering")),

        // Display & Sound
        PhoneCapabilitySpec("display_settings", PhoneCapabilityCategory.DISPLAY_SOUND, "显示与字体", "调节亮度、字体大小、深色模式与息屏时间", Settings.ACTION_DISPLAY_SETTINGS, aliases = listOf("显示", "屏幕", "亮度", "字体", "字太小", "字号", "深色", "熄屏", "刷新率", "display", "font")),
        PhoneCapabilitySpec("sound_settings", PhoneCapabilityCategory.DISPLAY_SOUND, "声音与振动", "调节铃声、媒体音量、勿扰与振动", Settings.ACTION_SOUND_SETTINGS, aliases = listOf("声音", "音量", "铃声", "静音", "振动", "响铃", "sound", "volume", "ringtone")),
        PhoneCapabilitySpec("night_display_settings", PhoneCapabilityCategory.DISPLAY_SOUND, "护眼模式", "打开夜间护眼 / 过滤蓝光显示设置", Settings.ACTION_NIGHT_DISPLAY_SETTINGS, fallbackId = "display_settings", aliases = listOf("护眼", "夜览", "蓝光", "夜间模式", "night")),
        PhoneCapabilitySpec("cast_settings", PhoneCapabilityCategory.DISPLAY_SOUND, "无线投屏", "打开投屏与无线显示连接页", Settings.ACTION_CAST_SETTINGS, fallbackId = "display_settings", aliases = listOf("投屏", "无线显示", "cast", "miracast", "电视")),
        PhoneCapabilitySpec("accessibility_settings", PhoneCapabilityCategory.DISPLAY_SOUND, "无障碍与辅助功能", "打开无障碍服务列表与放大/朗读选项", Settings.ACTION_ACCESSIBILITY_SETTINGS, aliases = listOf("无障碍", "辅助功能", "字太小", "放大", "朗读", "accessibility")),

        // Device Health
        PhoneCapabilitySpec("battery_saver_settings", PhoneCapabilityCategory.DEVICE_HEALTH, "省电与电池", "打开电池用量与省电模式设置", Settings.ACTION_BATTERY_SAVER_SETTINGS, aliases = listOf("省电", "电池", "续航", "掉电", "battery", "power")),
        PhoneCapabilitySpec("battery_optimization_settings", PhoneCapabilityCategory.DEVICE_HEALTH, "后台耗电管理", "调整应用后台运行限制与电池优化", Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, fallbackId = "battery_saver_settings", aliases = listOf("后台", "耗电", "杀后台", "自启动", "不受限制", "battery optimization", "后台省电")),
        PhoneCapabilitySpec("storage_settings", PhoneCapabilityCategory.DEVICE_HEALTH, "存储空间与清理", "查看手机容量分布与存储清理入口", Settings.ACTION_INTERNAL_STORAGE_SETTINGS, aliases = listOf("存储", "空间", "内存不足", "清理", "缓存", "storage", "space")),
        PhoneCapabilitySpec("device_info_settings", PhoneCapabilityCategory.DEVICE_HEALTH, "关于手机", "查看型号、系统版本与存储/硬件信息", Settings.ACTION_DEVICE_INFO_SETTINGS, aliases = listOf("关于手机", "型号", "系统版本", "安卓版本", "device info", "version")),

        // Apps & Privacy
        PhoneCapabilitySpec("notification_settings", PhoneCapabilityCategory.APPS_PRIVACY, "通知管理", "管理应用通知开关与提醒方式", Settings.ACTION_APP_NOTIFICATION_SETTINGS, fallbackId = "all_apps_settings", aliases = listOf("通知", "推送", "提醒权限", "notification"), packageScoped = true),
        PhoneCapabilitySpec("all_apps_settings", PhoneCapabilityCategory.APPS_PRIVACY, "全部应用", "打开已安装应用管理列表", Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS, aliases = listOf("应用", "软件", "卸载", "权限", "apps")),
        PhoneCapabilitySpec("default_apps_settings", PhoneCapabilityCategory.APPS_PRIVACY, "默认应用", "修改默认浏览器、桌面、拨号或短信应用", Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS, fallbackId = "all_apps_settings", aliases = listOf("默认应用", "默认浏览器", "桌面", "default app", "browser")),
        PhoneCapabilitySpec("overlay_permission_settings", PhoneCapabilityCategory.APPS_PRIVACY, "悬浮窗权限", "管理显示在其他应用上层的权限", Settings.ACTION_MANAGE_OVERLAY_PERMISSION, fallbackId = "all_apps_settings", aliases = listOf("悬浮窗", "灵动岛", "画中画", "上层显示", "overlay"), packageScoped = true),
        PhoneCapabilitySpec("privacy_settings", PhoneCapabilityCategory.APPS_PRIVACY, "隐私权限", "管理相机、麦克风、剪贴板等隐私开关", Settings.ACTION_PRIVACY_SETTINGS, aliases = listOf("隐私", "权限", "麦克风", "剪贴板", "privacy")),
        PhoneCapabilitySpec("location_settings", PhoneCapabilityCategory.APPS_PRIVACY, "定位与位置信息", "打开 GPS 定位开关与应用位置权限", Settings.ACTION_LOCATION_SOURCE_SETTINGS, aliases = listOf("定位", "位置", "gps", "location")),
        PhoneCapabilitySpec("security_settings", PhoneCapabilityCategory.APPS_PRIVACY, "安全与锁屏", "打开锁屏密码与设备安全设置", Settings.ACTION_SECURITY_SETTINGS, aliases = listOf("安全", "锁屏", "密码", "security", "lock")),
        PhoneCapabilitySpec("biometric_enroll", PhoneCapabilityCategory.APPS_PRIVACY, "指纹与面容录入", "打开生物识别录入与管理页面", Settings.ACTION_BIOMETRIC_ENROLL, fallbackId = "security_settings", aliases = listOf("指纹", "面容", "人脸", "生物识别", "biometric", "fingerprint")),

        // System
        PhoneCapabilitySpec("locale_settings", PhoneCapabilityCategory.SYSTEM, "语言与地区", "切换系统语言与区域格式", Settings.ACTION_LOCALE_SETTINGS, aliases = listOf("语言", "英文", "中文", "地区", "language", "locale")),
        PhoneCapabilitySpec("input_method_settings", PhoneCapabilityCategory.SYSTEM, "输入法与键盘", "切换或管理手机键盘输入法", Settings.ACTION_INPUT_METHOD_SETTINGS, aliases = listOf("输入法", "键盘", "拼音", "手写", "keyboard", "ime")),
        PhoneCapabilitySpec("date_settings", PhoneCapabilityCategory.SYSTEM, "日期与时间", "设置时区、24 小时制或自动对时", Settings.ACTION_DATE_SETTINGS, aliases = listOf("日期", "时间", "时区", "24小时", "date", "time")),
        PhoneCapabilitySpec("developer_settings", PhoneCapabilityCategory.SYSTEM, "开发者选项", "打开 USB/无线调试等开发者选项", Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, aliases = listOf("开发者", "调试", "usb调试", "无线调试", "adb", "developer"), elderCareBlocked = true),
        PhoneCapabilitySpec("system_settings_root", PhoneCapabilityCategory.SYSTEM, "系统设置首页", "打开 Android 系统设置主页面", Settings.ACTION_SETTINGS, fallbackId = null, aliases = listOf("设置", "系统设置", "settings")),

        // Native tools (non-destructive drafts / launches only; NEVER ACTION_CALL)
        PhoneCapabilitySpec("open_camera", PhoneCapabilityCategory.NATIVE_TOOLS, "相机拍照", "直接打开系统相机拍照", MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA, fallbackId = null, aliases = listOf("相机", "拍照", "照相", "camera", "photo")),
        PhoneCapabilitySpec("open_recorder", PhoneCapabilityCategory.NATIVE_TOOLS, "录音机", "直接打开系统录音工具", MediaStore.Audio.Media.RECORD_SOUND_ACTION, fallbackId = null, aliases = listOf("录音", "录音机", "recorder", "voice memo")),
        PhoneCapabilitySpec("open_alarm", PhoneCapabilityCategory.NATIVE_TOOLS, "闹钟", "打开系统闹钟列表", AlarmClock.ACTION_SHOW_ALARMS, fallbackId = null, aliases = listOf("闹钟", "叫醒", "alarm", "clock")),
        PhoneCapabilitySpec("open_timer", PhoneCapabilityCategory.NATIVE_TOOLS, "计时器", "打开系统倒计时器", AlarmClock.ACTION_SHOW_TIMERS, fallbackId = "open_alarm", aliases = listOf("计时器", "倒计时", "timer")),
        PhoneCapabilitySpec("open_calendar_draft", PhoneCapabilityCategory.NATIVE_TOOLS, "新建日程草稿", "打开日历新建事件页（用户确认保存）", Intent.ACTION_INSERT, fallbackId = null, aliases = listOf("日历", "日程", "提醒事项", "calendar", "event")),
        PhoneCapabilitySpec("open_dialer_draft", PhoneCapabilityCategory.NATIVE_TOOLS, "拨号盘草稿", "仅打开拨号盘预填号码（绝不自动呼出）", Intent.ACTION_DIAL, fallbackId = null, aliases = listOf("拨号", "电话", "dialer", "phone"), acceptsUriPrefix = "tel:"),
        PhoneCapabilitySpec("open_map_search", PhoneCapabilityCategory.NATIVE_TOOLS, "地图搜索", "用默认地图搜索地点", Intent.ACTION_VIEW, fallbackId = null, aliases = listOf("地图", "导航", "路线", "去哪", "map", "geo"), acceptsQuery = true, acceptsUriPrefix = "geo:0,0?q="),
    )

    private val BY_ID: Map<String, PhoneCapabilitySpec> = CATALOG.associateBy { it.id }

    fun findById(id: String): PhoneCapabilitySpec? = BY_ID[id.trim().lowercase(Locale.ROOT)]

    fun search(
        query: String,
        category: String?,
        probe: PhoneCapabilityProbe,
        elderCare: Boolean,
        limit: Int = 8,
    ): PhoneCapabilityDiscoveryResult {
        val cleanQuery = query.trim().lowercase(Locale.ROOT)
        val catFilter = PhoneCapabilityCategory.parse(category)
        val bounded = limit.coerceIn(1, 20)

        val candidates = CATALOG
            .filter { catFilter == null || it.category == catFilter }
            .filterNot { elderCare && it.elderCareBlocked }

        val scored = candidates.mapNotNull { spec ->
            val score = if (cleanQuery.isEmpty()) 1 else scoreSpec(spec, cleanQuery)
            if (score <= 0) return@mapNotNull null
            val supported = runCatching { probe.isSupported(spec) }.getOrDefault(false)
            val fallbackSpec = if (!supported) spec.fallbackId?.let(::findById) else null
            val fallbackSupported = fallbackSpec != null && runCatching { probe.isSupported(fallbackSpec) }.getOrDefault(false)
            PhoneCapabilityMatch(
                spec = spec,
                supportedOnDevice = supported,
                effectiveSupported = supported || fallbackSupported,
                fallbackIdUsed = if (!supported && fallbackSupported) fallbackSpec?.id else null,
                score = score + if (supported) 2 else 0,
            )
        }.sortedWith(compareByDescending<PhoneCapabilityMatch> { it.score }.thenBy { it.spec.id })
            .take(bounded)

        val matchedApps = if (cleanQuery.isEmpty()) {
            emptyList()
        } else {
            runCatching { probe.installedApps() }.getOrDefault(emptyList())
                .filter { app ->
                    app.label.lowercase(Locale.ROOT).contains(cleanQuery) ||
                        app.packageName.lowercase(Locale.ROOT).contains(cleanQuery)
                }
                .take(5)
        }
        return PhoneCapabilityDiscoveryResult(query = query.trim(), matches = scored, matchedApps = matchedApps)
    }

    private fun scoreSpec(spec: PhoneCapabilitySpec, lowerQuery: String): Int {
        var score = 0
        if (spec.id.lowercase(Locale.ROOT) == lowerQuery) score += 10
        if (spec.id.lowercase(Locale.ROOT).contains(lowerQuery)) score += 5
        if (spec.labelZh.lowercase(Locale.ROOT).contains(lowerQuery)) score += 8
        if (spec.descriptionZh.lowercase(Locale.ROOT).contains(lowerQuery)) score += 4
        for (alias in spec.aliases) {
            val a = alias.lowercase(Locale.ROOT)
            when {
                lowerQuery == a -> score += 10
                lowerQuery.contains(a) -> score += 6
                a.contains(lowerQuery) && lowerQuery.length >= 2 -> score += 4
            }
        }
        return score
    }

    internal fun buildIntent(context: Context, spec: PhoneCapabilitySpec, query: String?): Intent {
        val intent = when (spec.id) {
            "notification_settings" -> Intent(spec.action).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
            "overlay_permission_settings" -> Intent(spec.action, Uri.parse("package:${context.packageName}"))
            "open_calendar_draft" -> Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI).apply {
                query?.trim()?.takeIf { it.isNotEmpty() }?.let { putExtra(CalendarContract.Events.TITLE, it.take(80)) }
            }
            "open_dialer_draft" -> {
                val safeDigits = query?.filter { it.isDigit() || it in "+*#" }?.take(20).orEmpty()
                Intent(Intent.ACTION_DIAL, Uri.parse("tel:$safeDigits"))
            }
            "open_map_search" -> {
                val encoded = Uri.encode(query?.trim().orEmpty().take(80))
                Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$encoded"))
            }
            else -> Intent(spec.action)
        }
        return intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

class AndroidPhoneCapabilityProbe(context: Context) : PhoneCapabilityProbe {
    private val appContext = context.applicationContext

    override fun isSupported(spec: PhoneCapabilitySpec): Boolean = runCatching {
        val pm = appContext.packageManager
        val intent = PhoneCapabilityCatalog.buildIntent(appContext, spec, null)
        pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null
    }.getOrDefault(false)

    override fun installedApps(): List<InstalledAppSummary> = runCatching {
        val pm = appContext.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        pm.queryIntentActivities(main, 0)
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg).trim()
                if (label.isEmpty()) null else InstalledAppSummary(label, pkg)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase(Locale.ROOT) }
    }.getOrDefault(emptyList())
}

class AndroidPhoneCapabilityLauncher(context: Context) : PhoneCapabilityLauncher {
    private val appContext = context.applicationContext

    override fun openCapability(spec: PhoneCapabilitySpec, query: String?): PhoneCapabilityLaunchResult {
        val pm = appContext.packageManager
        val primary = PhoneCapabilityCatalog.buildIntent(appContext, spec, query)
        if (pm.resolveActivity(primary, PackageManager.MATCH_DEFAULT_ONLY) != null) {
            return runCatching {
                appContext.startActivity(primary)
                PhoneCapabilityLaunchResult(true, spec.id, usedFallback = false, message = "已打开「${spec.labelZh}」。")
            }.getOrElse {
                tryFallback(spec, query, it.message)
            }
        }
        return tryFallback(spec, query, "当前机型不支持直达该页面")
    }

    override fun openInstalledApp(packageName: String): PhoneCapabilityLaunchResult {
        val clean = packageName.trim()
        if (clean.isEmpty()) {
            return PhoneCapabilityLaunchResult(false, null, false, "包名为空。")
        }
        return runCatching {
            val intent = appContext.packageManager.getLaunchIntentForPackage(clean)
                ?: return PhoneCapabilityLaunchResult(false, null, false, "未找到可启动的应用：$clean")
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
            PhoneCapabilityLaunchResult(true, clean, usedFallback = false, message = "已打开应用 $clean。")
        }.getOrElse {
            PhoneCapabilityLaunchResult(false, null, false, "无法打开应用：${it.message}")
        }
    }

    private fun tryFallback(spec: PhoneCapabilitySpec, query: String?, reason: String?): PhoneCapabilityLaunchResult {
        var nextId = spec.fallbackId
        val visited = mutableSetOf(spec.id)
        while (nextId != null && visited.add(nextId)) {
            val fallback = PhoneCapabilityCatalog.findById(nextId) ?: break
            val intent = PhoneCapabilityCatalog.buildIntent(appContext, fallback, query)
            if (appContext.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null) {
                val started = runCatching { appContext.startActivity(intent) }.isSuccess
                if (started) {
                    return PhoneCapabilityLaunchResult(
                        opened = true,
                        openedId = fallback.id,
                        usedFallback = true,
                        message = "当前机型不支持直达「${spec.labelZh}」，已为你打开「${fallback.labelZh}」。",
                    )
                }
            }
            nextId = fallback.fallbackId
        }
        return PhoneCapabilityLaunchResult(
            opened = false,
            openedId = null,
            usedFallback = false,
            message = "无法打开「${spec.labelZh}」：${reason ?: "系统无对应页面"}",
        )
    }
}
