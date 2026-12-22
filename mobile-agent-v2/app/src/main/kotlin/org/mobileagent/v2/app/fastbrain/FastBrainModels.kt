package org.mobileagent.v2.app.fastbrain

import java.util.Locale

/** Immutable device identity fingerprint binding local facts to hardware + OS build. */
data class DeviceFingerprint(
    val brand: String,
    val model: String,
    val sdkInt: Int,
    val manufacturer: String = brand,
) {
    val canonicalKey: String
        get() = "${brand.trim().lowercase(Locale.ROOT)}|${model.trim().lowercase(Locale.ROOT)}|$sdkInt"
}

/** Objective local installed application entry stored in `local_app_catalog` (never in `skills`). */
data class LocalAppEntry(
    val packageName: String,
    val displayName: String,
    val normalizedAliases: List<String>,
    val launchActivity: String? = null,
    val source: String = SOURCE_LAUNCHER,
    val isSystemApp: Boolean = false,
    val updatedAtEpochMs: Long = 0L,
) {
    companion object {
        const val SOURCE_LAUNCHER: String = "LAUNCHER"
        const val SOURCE_ALIAS_FALLBACK: String = "ALIAS_FALLBACK"
    }
}

/** Availability status of an individual probed device capability. */
enum class CapabilityStatus {
    AVAILABLE,
    DEGRADED,
    UNAVAILABLE,
}

/** Execution tier selected for a device primitive (3-tier automatic fallback hierarchy). */
enum class CapabilityTier {
    NATIVE_API,
    ACCESSIBILITY_GLOBAL,
    UNAVAILABLE,
}

/** Result of probing one local hardware, intent, or OS capability. */
data class CapabilityProbeEntry(
    val key: String,
    val status: CapabilityStatus,
    val tier: CapabilityTier,
    val detail: String = "",
    val targetPackage: String? = null,
)

/** AccessibilityService global-action capability bitmap (`minSdk = 28` compatible). */
data class GlobalActionCapabilities(
    val quickSettings: Boolean = true,
    val takeScreenshot: Boolean = true,
    val lockScreen: Boolean = true,
    val notifications: Boolean = true,
    val toggleSplitScreen: Boolean = true,
    val back: Boolean = true,
    val home: Boolean = true,
    val recents: Boolean = true,
) {
    fun toBitmapInt(): Int {
        var mask = 0
        if (quickSettings) mask = mask or BIT_QUICK_SETTINGS
        if (takeScreenshot) mask = mask or BIT_TAKE_SCREENSHOT
        if (lockScreen) mask = mask or BIT_LOCK_SCREEN
        if (notifications) mask = mask or BIT_NOTIFICATIONS
        if (toggleSplitScreen) mask = mask or BIT_TOGGLE_SPLIT_SCREEN
        if (back) mask = mask or BIT_BACK
        if (home) mask = mask or BIT_HOME
        if (recents) mask = mask or BIT_RECENTS
        return mask
    }

    companion object {
        const val BIT_QUICK_SETTINGS: Int = 1 shl 0
        const val BIT_TAKE_SCREENSHOT: Int = 1 shl 1
        const val BIT_LOCK_SCREEN: Int = 1 shl 2
        const val BIT_NOTIFICATIONS: Int = 1 shl 3
        const val BIT_TOGGLE_SPLIT_SCREEN: Int = 1 shl 4
        const val BIT_BACK: Int = 1 shl 5
        const val BIT_HOME: Int = 1 shl 6
        const val BIT_RECENTS: Int = 1 shl 7

        fun fromBitmapInt(mask: Int): GlobalActionCapabilities = GlobalActionCapabilities(
            quickSettings = (mask and BIT_QUICK_SETTINGS) != 0,
            takeScreenshot = (mask and BIT_TAKE_SCREENSHOT) != 0,
            lockScreen = (mask and BIT_LOCK_SCREEN) != 0,
            notifications = (mask and BIT_NOTIFICATIONS) != 0,
            toggleSplitScreen = (mask and BIT_TOGGLE_SPLIT_SCREEN) != 0,
            back = (mask and BIT_BACK) != 0,
            home = (mask and BIT_HOME) != 0,
            recents = (mask and BIT_RECENTS) != 0,
        )

        fun forSdk(sdkInt: Int): GlobalActionCapabilities = GlobalActionCapabilities(
            quickSettings = true,
            takeScreenshot = sdkInt >= 28,
            lockScreen = sdkInt >= 28,
            notifications = true,
            toggleSplitScreen = sdkInt >= 24,
            back = true,
            home = true,
            recents = true,
        )
    }
}

/** Recognized OEM vendor family for tailored keep-alive & permission checkup guidance. */
enum class OemVendor {
    SAMSUNG,
    XIAOMI,
    OPPO,
    VIVO,
    HUAWEI,
    HONOR,
    GENERIC,
}

/** Manufacturer-specific system checkup and background survival guidance. */
data class OemCheckupProfile(
    val vendor: OemVendor,
    val manufacturerRaw: String,
    val keepAliveSteps: List<String>,
    val accessibilityGuide: String,
    val batteryWhitelistHint: String,
    val phantomProcessHint: String,
) {
    companion object {
        fun forManufacturer(manufacturer: String, sdkInt: Int): OemCheckupProfile {
            val raw = manufacturer.trim()
            val lower = raw.lowercase(Locale.ROOT)
            val phantomHint = if (sdkInt >= 31) {
                "Android 12+ 建议关闭幽灵进程限制（开发者选项或 ADB 关闭 monitor_phantom_procs）以保障后台常驻"
            } else {
                "当前系统版本无需额外处理 Android 12+ 幽灵进程限制"
            }
            return when {
                lower.contains("samsung") -> OemCheckupProfile(
                    vendor = OemVendor.SAMSUNG,
                    manufacturerRaw = raw,
                    keepAliveSteps = listOf(
                        "设置 → 应用程序 → 本应用 → 电池 → 设为「不受限制」（支持一键弹窗加入白名单）",
                        "设置 → 电池 → 后台使用限制 → 将本应用加入「从不自动休眠的应用」（国行同时允许自动运行）",
                        "多任务视图点击应用卡片顶部图标 → 选择「保持打开」防止一键清理",
                    ),
                    accessibilityGuide = "设置 → 辅助功能 → 已安装的应用程序 → 开启 Abel 无障碍服务",
                    batteryWhitelistHint = "One UI 电池设为「不受限制」并加入从不自动休眠列表",
                    phantomProcessHint = phantomHint,
                )
                lower.contains("xiaomi") || lower.contains("redmi") || lower.contains("poco") -> OemCheckupProfile(
                    vendor = OemVendor.XIAOMI,
                    manufacturerRaw = raw,
                    keepAliveSteps = listOf(
                        "应用信息 → 自启动 → 开启自启动",
                        "应用信息 → 省电策略 → 设为「无限制」",
                        "多任务界面长按本应用卡片加锁",
                    ),
                    accessibilityGuide = "设置 → 更多设置 → 无障碍 → 已下载的应用（若受限需先在应用信息右上角允许受限设置）",
                    batteryWhitelistHint = "MIUI/HyperOS 省电策略设为「无限制」并开启自启动",
                    phantomProcessHint = phantomHint,
                )
                lower.contains("oppo") || lower.contains("oneplus") || lower.contains("realme") -> OemCheckupProfile(
                    vendor = OemVendor.OPPO,
                    manufacturerRaw = raw,
                    keepAliveSteps = listOf(
                        "应用管理 → 耗电管理 → 允许完全后台行为与允许自启动",
                        "多任务视图锁定本应用卡片",
                    ),
                    accessibilityGuide = "设置 → 系统设置 → 无障碍 → 已下载的应用 → 开启 Abel 无障碍服务",
                    batteryWhitelistHint = "ColorOS/OxygenOS 耗电管理允许完全后台行为与自启动",
                    phantomProcessHint = phantomHint,
                )
                lower.contains("vivo") || lower.contains("iqoo") -> OemCheckupProfile(
                    vendor = OemVendor.VIVO,
                    manufacturerRaw = raw,
                    keepAliveSteps = listOf(
                        "设置 → 电池 → 后台耗电管理 → 允许后台高耗电",
                        "i管家 → 权限管理 → 自启动 → 开启本应用自启动",
                    ),
                    accessibilityGuide = "设置 → 快捷与辅助 → 无障碍 → 已安装的服务 → 开启 Abel 无障碍服务",
                    batteryWhitelistHint = "OriginOS/FuntouchOS 允许后台高耗电并开启自启动",
                    phantomProcessHint = phantomHint,
                )
                lower.contains("honor") || lower.contains("荣耀") -> OemCheckupProfile(
                    vendor = OemVendor.HONOR,
                    manufacturerRaw = raw,
                    keepAliveSteps = listOf(
                        "设置 → 应用 → 应用启动管理 → 关闭自动管理并手动开启自启动/关联启动/后台活动",
                        "设置 → 电池 → 忽略电池优化 → 允许本应用",
                    ),
                    accessibilityGuide = "设置 → 辅助功能 → 无障碍 → 已安装的服务 → 开启 Abel 无障碍服务",
                    batteryWhitelistHint = "MagicOS 应用启动管理切换为手动全开并忽略电池优化",
                    phantomProcessHint = phantomHint,
                )
                lower.contains("huawei") || lower.contains("harmonyos") || lower.contains("华为") || lower.contains("鸿蒙") -> OemCheckupProfile(
                    vendor = OemVendor.HUAWEI,
                    manufacturerRaw = raw,
                    keepAliveSteps = listOf(
                        "设置 → 应用和服务 → 应用启动管理 → 关闭自动管理，手动开启自启动、关联启动与后台活动",
                        "设置 → 电池 → 更多电池设置 / 电池优化 → 将本应用设为「不允许」或加入电池优化白名单",
                    ),
                    accessibilityGuide = "设置 → 辅助功能 → 无障碍 → 已安装的服务 → 开启 Abel 无障碍服务",
                    batteryWhitelistHint = "HarmonyOS/EMUI 应用启动管理切换为手动管理并全开自启动/关联启动/后台活动，电池优化设为白名单允许",
                    phantomProcessHint = phantomHint,
                )
                else -> OemCheckupProfile(
                    vendor = OemVendor.GENERIC,
                    manufacturerRaw = raw.ifEmpty { "generic" },
                    keepAliveSteps = listOf(
                        "设置 → 应用 → 电池 → 设为「不受限制」（加入 Doze 白名单）",
                        "允许前台通知常驻以确保急停与长任务存活",
                    ),
                    accessibilityGuide = "设置 → 无障碍 → 开启 Abel 无障碍服务",
                    batteryWhitelistHint = "标准 Android 电池优化设为「不受限制」",
                    phantomProcessHint = phantomHint,
                )
            }
        }
    }
}

/** Complete objective local device capability snapshot stored in `local_device_capabilities`. */
data class DeviceCapabilitySnapshot(
    val fingerprint: DeviceFingerprint,
    val torchCameraId: String?,
    val torchCapability: CapabilityProbeEntry,
    val cameraPreview: CapabilityProbeEntry,
    val recorderUi: CapabilityProbeEntry,
    val dialerDraft: CapabilityProbeEntry,
    val smsDraft: CapabilityProbeEntry,
    val calendarDraft: CapabilityProbeEntry,
    val mapGeo: CapabilityProbeEntry,
    val browserHttps: CapabilityProbeEntry,
    val qrScanner: CapabilityProbeEntry,
    val audioControl: CapabilityProbeEntry,
    val batteryStatus: CapabilityProbeEntry,
    val storageMemoryStatus: CapabilityProbeEntry,
    val thermalStatus: CapabilityProbeEntry,
    val globalActions: GlobalActionCapabilities,
    val oemProfile: OemCheckupProfile,
    val scannedAtEpochMs: Long,
    val appCount: Int = 0,
    val targetSdkLimitedVisibility: Boolean = false,
) {
    fun allProbes(): List<CapabilityProbeEntry> = listOf(
        torchCapability,
        cameraPreview,
        recorderUi,
        dialerDraft,
        smsDraft,
        calendarDraft,
        mapGeo,
        browserHttps,
        qrScanner,
        audioControl,
        batteryStatus,
        storageMemoryStatus,
        thermalStatus,
    )
}

/** Risk tier for fast-brain deterministic actions. */
enum class FastBrainRiskLevel {
    L0,
    L1,
    L2,
}

/** Exhaustive set of 0-Token fast-brain actions plus explicitly classified L2 blocked categories. */
enum class FastBrainActionKind {
    // L0 read-only queries
    QUERY_INSTALLED_APPS,
    QUERY_BATTERY,
    QUERY_VOLUME,
    QUERY_STORAGE_MEMORY_THERMAL,

    // L1 local reversible / preview / draft primitives
    OPEN_APP,
    TOGGLE_TORCH,
    SET_VOLUME,
    SET_RINGER,
    MEDIA_KEY,
    GLOBAL_ACTION_QUICK_SETTINGS,
    GLOBAL_ACTION_SCREENSHOT,
    GLOBAL_ACTION_LOCK_SCREEN,
    GLOBAL_ACTION_NOTIFICATIONS,
    GLOBAL_ACTION_SPLIT_SCREEN,
    GLOBAL_ACTION_BACK,
    GLOBAL_ACTION_HOME,
    GLOBAL_ACTION_RECENTS,
    OPEN_CAMERA,
    OPEN_RECORDER,
    DRAFT_DIAL,
    DRAFT_SMS,
    DRAFT_EVENT,
    OPEN_MAP,
    OPEN_HTTPS,
    WRITE_CLIPBOARD,
    SHARE_SHEET,
    ADD_LOCAL_NOTE,

    // L2 sensitive actions (strictly never auto-executed)
    L2_TAKE_PHOTO_SHUTTER,
    L2_START_RECORDING,
    L2_DIRECT_CALL,
    L2_SEND_SMS,
    L2_TOGGLE_RADIO_OR_AIRPLANE,
    L2_READ_CLIPBOARD,
    L2_PAYMENT_APP_FOLLOWUP,
}

/** Parsed fast-brain action descriptor. */
data class FastBrainAction(
    val kind: FastBrainActionKind,
    val riskLevel: FastBrainRiskLevel,
    val arguments: Map<String, String> = emptyMap(),
    val remainingSlowBrainGoal: String? = null,
)

/** Deterministic routing outcome emitted by [FastBrainPrimitiveRouter]. */
enum class FastBrainRouteOutcome {
    EXECUTED,
    HANDOFF_TO_SLOW_BRAIN,
    REQUIRE_L2_APPROVAL,
    DENIED,
    NOT_MATCHED,
}

/** Structured result of attempting 0-Token fast-brain routing & execution. */
data class FastBrainRouteResult(
    val outcome: FastBrainRouteOutcome,
    val action: FastBrainAction?,
    val riskLevel: FastBrainRiskLevel?,
    val usedTier: CapabilityTier? = null,
    val reasonCode: String,
    val message: String,
    val remainingGoal: String? = null,
    val metadata: Map<String, String> = emptyMap(),
)
