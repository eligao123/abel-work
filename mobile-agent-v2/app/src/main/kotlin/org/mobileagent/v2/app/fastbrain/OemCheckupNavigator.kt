package org.mobileagent.v2.app.fastbrain

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import org.mobileagent.v2.app.BuildConfig

/** Pure-Kotlin descriptor for a Settings Intent target (testable on JVM without Android stubs). */
data class SettingsIntentSpec(
    val label: String,
    val action: String? = null,
    val componentPackage: String? = null,
    val componentClass: String? = null,
    val dataUri: String? = null,
    val extras: Map<String, String> = emptyMap(),
    val isVendorSpecific: Boolean = false,
)

/** Logical category for each rendered OEM checkup item. */
enum class OemCheckupItemKind {
    ACCESSIBILITY,
    BATTERY_WHITELIST,
    AUTOSTART_OR_KEEP_ALIVE,
    PHANTOM_PROCESS_OR_SYSTEM,
}

/** One structured item displayed in the Settings & Checkup OEM guidance list. */
data class OemCheckupItem(
    val id: String,
    val title: String,
    val detail: String,
    val kind: OemCheckupItemKind,
    val buttonLabel: String,
    val intentChain: List<SettingsIntentSpec>,
)

/** Deterministic result of executing a safe fallback navigation chain. */
data class NavigationOutcome(
    val launched: Boolean,
    val usedSpec: SettingsIntentSpec?,
    val fellBackToAppDetails: Boolean,
    val attemptedCount: Int,
    val detail: String,
)

/**
 * Maps [OemCheckupProfile] into actionable per-vendor checkup checklist items with guaranteed
 * safe fallback chains (`Vendor Activity -> Standard Settings -> ACTION_APPLICATION_DETAILS_SETTINGS`)
 * so missing OEM ROM components never throw `ActivityNotFoundException` or `SecurityException`.
 */
object OemCheckupNavigator {
    const val ACTION_APPLICATION_DETAILS_SETTINGS: String = "android.settings.APPLICATION_DETAILS_SETTINGS"
    const val ACTION_ACCESSIBILITY_SETTINGS: String = "android.settings.ACCESSIBILITY_SETTINGS"
    const val ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS: String =
        "android.settings.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"
    const val ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS: String =
        "android.settings.IGNORE_BATTERY_OPTIMIZATION_SETTINGS"
    const val ACTION_APPLICATION_DEVELOPMENT_SETTINGS: String =
        "android.settings.APPLICATION_DEVELOPMENT_SETTINGS"
    const val ACTION_SETTINGS: String = "android.settings.SETTINGS"
    const val ACTION_MANAGE_OVERLAY_PERMISSION: String = "android.settings.action.MANAGE_OVERLAY_PERMISSION"

    fun appDetailsSpec(packageName: String): SettingsIntentSpec = SettingsIntentSpec(
        label = "应用详情设置",
        action = ACTION_APPLICATION_DETAILS_SETTINGS,
        dataUri = "package:${packageName.trim()}",
        isVendorSpecific = false,
    )

    fun accessibilitySpec(): SettingsIntentSpec = SettingsIntentSpec(
        label = "无障碍设置",
        action = ACTION_ACCESSIBILITY_SETTINGS,
        isVendorSpecific = false,
    )

    fun requestIgnoreBatteryOptimizationsSpec(packageName: String): SettingsIntentSpec = SettingsIntentSpec(
        label = "一键允许忽略电池优化",
        action = ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        dataUri = "package:${packageName.trim()}",
        isVendorSpecific = false,
    )

    fun batteryOptimizationSpec(): SettingsIntentSpec = SettingsIntentSpec(
        label = "电池优化白名单设置",
        action = ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
        isVendorSpecific = false,
    )

    fun overlayPermissionSpec(packageName: String): SettingsIntentSpec = SettingsIntentSpec(
        label = "悬浮窗权限设置",
        action = ACTION_MANAGE_OVERLAY_PERMISSION,
        dataUri = "package:${packageName.trim()}",
        isVendorSpecific = false,
    )

    /** Builds the structured per-manufacturer checkup checklist with ordered fallback intent chains. */
    fun buildChecklist(
        profile: OemCheckupProfile,
        packageName: String,
    ): List<OemCheckupItem> {
        val cleanPkg = packageName.trim().ifEmpty { BuildConfig.APPLICATION_ID }
        val appDetails = appDetailsSpec(cleanPkg)
        val vendorName = vendorDisplayName(profile.vendor)

        val accessibilityItem = OemCheckupItem(
            id = "oem_accessibility",
            title = "无障碍服务（$vendorName）",
            detail = profile.accessibilityGuide,
            kind = OemCheckupItemKind.ACCESSIBILITY,
            buttonLabel = "去设置",
            intentChain = listOf(accessibilitySpec(), appDetails),
        )

        val batteryChain = buildList {
            add(requestIgnoreBatteryOptimizationsSpec(cleanPkg))
            addAll(vendorBatterySpecs(profile.vendor, cleanPkg))
            add(batteryOptimizationSpec())
            add(appDetails)
        }
        val batteryItem = OemCheckupItem(
            id = "oem_battery_whitelist",
            title = "电池白名单与后台免限制（$vendorName）",
            detail = profile.batteryWhitelistHint,
            kind = OemCheckupItemKind.BATTERY_WHITELIST,
            buttonLabel = "去设置",
            intentChain = batteryChain,
        )

        val keepAliveDetail = profile.keepAliveSteps.joinToString("\n") { "• $it" }
        val keepAliveChain = buildList {
            addAll(vendorKeepAliveSpecs(profile.vendor, cleanPkg))
            add(batteryOptimizationSpec())
            add(appDetails)
        }
        val keepAliveItem = OemCheckupItem(
            id = "oem_keep_alive_${profile.vendor.name.lowercase()}",
            title = keepAliveTitle(profile.vendor),
            detail = keepAliveDetail,
            kind = OemCheckupItemKind.AUTOSTART_OR_KEEP_ALIVE,
            buttonLabel = "去设置",
            intentChain = keepAliveChain,
        )

        val phantomItem = OemCheckupItem(
            id = "oem_phantom_process",
            title = "系统后台进程保护（Android 12+ 幽灵进程提示）",
            detail = profile.phantomProcessHint,
            kind = OemCheckupItemKind.PHANTOM_PROCESS_OR_SYSTEM,
            buttonLabel = "去设置",
            intentChain = listOf(
                SettingsIntentSpec(
                    label = "开发者选项",
                    action = ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
                    isVendorSpecific = false,
                ),
                SettingsIntentSpec(
                    label = "系统设置",
                    action = ACTION_SETTINGS,
                    isVendorSpecific = false,
                ),
                appDetails,
            ),
        )

        return listOf(accessibilityItem, batteryItem, keepAliveItem, phantomItem)
    }

    fun batteryWhitelistItem(profile: OemCheckupProfile, packageName: String): OemCheckupItem =
        buildChecklist(profile, packageName).first { it.kind == OemCheckupItemKind.BATTERY_WHITELIST }

    /**
     * Pure-Kotlin deterministic fallback navigation executor.
     * Iterates `item.intentChain` and always appends `ACTION_APPLICATION_DETAILS_SETTINGS` as the
     * guaranteed final fallback, catching any exception raised by [tryLaunch] without crashing.
     */
    fun navigateSafely(
        item: OemCheckupItem,
        packageName: String,
        tryLaunch: (SettingsIntentSpec) -> Boolean,
    ): NavigationOutcome {
        val fallback = appDetailsSpec(packageName)
        val candidates = buildList {
            addAll(item.intentChain)
            if (none { it.action == ACTION_APPLICATION_DETAILS_SETTINGS }) {
                add(fallback)
            }
        }
        var attempts = 0
        for (spec in candidates) {
            attempts += 1
            val succeeded = runCatching { tryLaunch(spec) }.getOrDefault(false)
            if (succeeded) {
                val fellBack = spec.action == ACTION_APPLICATION_DETAILS_SETTINGS && attempts > 1
                val detail = if (fellBack) {
                    "厂商专属设置页不可用，已自动安全降级至「${spec.label}」"
                } else {
                    "已打开「${spec.label}」"
                }
                return NavigationOutcome(
                    launched = true,
                    usedSpec = spec,
                    fellBackToAppDetails = fellBack,
                    attemptedCount = attempts,
                    detail = detail,
                )
            }
        }
        return NavigationOutcome(
            launched = false,
            usedSpec = null,
            fellBackToAppDetails = false,
            attemptedCount = attempts,
            detail = "当前系统未找到对应设置入口，请手动打开系统设置",
        )
    }

    /** Android bridge launching [item] safely with automatic `ActivityNotFoundException` fallback. */
    fun launchOnAndroid(context: Context, item: OemCheckupItem): NavigationOutcome =
        navigateSafely(item, context.packageName) { spec ->
            launchSpecOnAndroid(context, spec)
        }

    /** Android bridge launching a single [SettingsIntentSpec] safely with fallback to app details. */
    fun launchActionWithFallbackOnAndroid(
        context: Context,
        primarySpec: SettingsIntentSpec,
    ): NavigationOutcome {
        val tempItem = OemCheckupItem(
            id = "direct",
            title = primarySpec.label,
            detail = "",
            kind = OemCheckupItemKind.PHANTOM_PROCESS_OR_SYSTEM,
            buttonLabel = "去设置",
            intentChain = listOf(primarySpec, appDetailsSpec(context.packageName)),
        )
        return launchOnAndroid(context, tempItem)
    }

    internal fun launchSpecOnAndroid(context: Context, spec: SettingsIntentSpec): Boolean {
        val intent = toAndroidIntent(context, spec)
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    /** Pure-Kotlin formatter summarizing FastBrain local scan state for the Settings & Checkup page. */
    fun formatFastBrainStatusSummary(
        snapshot: DeviceCapabilitySnapshot?,
        indexedAppCount: Int,
        tier0SummaryLine: String,
    ): String {
        val cleanTier0 = Mode1FastBrainFirstHopCoordinator.sanitizeSingleLineSummary(tier0SummaryLine)
        if (snapshot == null) {
            return buildString {
                append("快脑状态：初始化中（尚未完成首次能力探测）\n")
                append("已索引应用：").append(indexedAppCount).append(" 个\n")
                append("Tier 0 摘要：").append(cleanTier0)
            }
        }
        val probes = snapshot.allProbes()
        val availableCount = probes.count { it.status == CapabilityStatus.AVAILABLE }
        val degradedCount = probes.count { it.status == CapabilityStatus.DEGRADED }
        val unavailableCount = probes.count { it.status == CapabilityStatus.UNAVAILABLE }
        val totalApps = maxOf(indexedAppCount, snapshot.appCount)
        return buildString {
            append("设备指纹：")
                .append(snapshot.fingerprint.brand).append(' ')
                .append(snapshot.fingerprint.model)
                .append(" · API ").append(snapshot.fingerprint.sdkInt)
                .append("（").append(vendorDisplayName(snapshot.oemProfile.vendor)).append("）\n")
            append("已索引应用：").append(totalApps).append(" 个")
            if (snapshot.targetSdkLimitedVisibility) {
                append("（含高频别名兜底）")
            }
            append('\n')
            append("能力探测：可用 ").append(availableCount)
                .append(" 项 · 降级 ").append(degradedCount)
                .append(" 项 · 不可用 ").append(unavailableCount).append(" 项\n")
            append("Tier 0 摘要：").append(cleanTier0)
        }
    }

    fun vendorDisplayName(vendor: OemVendor): String = when (vendor) {
        OemVendor.SAMSUNG -> "三星 One UI"
        OemVendor.XIAOMI -> "小米 MIUI/HyperOS"
        OemVendor.OPPO -> "OPPO/OnePlus ColorOS"
        OemVendor.VIVO -> "vivo/iQOO OriginOS"
        OemVendor.HUAWEI -> "华为 HarmonyOS/EMUI"
        OemVendor.HONOR -> "荣耀 MagicOS"
        OemVendor.GENERIC -> "通用 Android"
    }

    private fun keepAliveTitle(vendor: OemVendor): String = when (vendor) {
        OemVendor.SAMSUNG -> "三星 One UI 后台保活与永不休眠"
        OemVendor.XIAOMI -> "小米自启动与省电策略"
        OemVendor.OPPO -> "OPPO/OnePlus 自启动与完全后台"
        OemVendor.VIVO -> "vivo/iQOO 后台高耗电与自启动"
        OemVendor.HUAWEI -> "华为应用启动管理（手动全开）"
        OemVendor.HONOR -> "荣耀应用启动管理（手动全开）"
        OemVendor.GENERIC -> "后台常驻与保活建议"
    }

    private fun vendorBatterySpecs(vendor: OemVendor, packageName: String): List<SettingsIntentSpec> = when (vendor) {
        OemVendor.SAMSUNG -> listOf(
            SettingsIntentSpec(
                label = "三星后台使用限制（永不休眠）",
                componentPackage = "com.samsung.android.lool",
                componentClass = "com.samsung.android.sm.battery.ui.setting.AppPowerManagementActivity",
                isVendorSpecific = true,
            ),
            SettingsIntentSpec(
                label = "三星设备维护",
                componentPackage = "com.samsung.android.lool",
                componentClass = "com.samsung.android.sm.score.ui.ScoreBoardActivity",
                isVendorSpecific = true,
            ),
        )
        OemVendor.XIAOMI -> listOf(
            SettingsIntentSpec(
                label = "小米省电策略",
                componentPackage = "com.miui.powerkeeper",
                componentClass = "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
                extras = mapOf("package_name" to packageName),
                isVendorSpecific = true,
            ),
        )
        OemVendor.OPPO -> listOf(
            SettingsIntentSpec(
                label = "ColorOS 耗电管理",
                componentPackage = "com.coloros.oppoguardelf",
                componentClass = "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity",
                isVendorSpecific = true,
            ),
        )
        OemVendor.VIVO -> listOf(
            SettingsIntentSpec(
                label = "vivo 后台耗电管理",
                componentPackage = "com.iqoo.powersaving",
                componentClass = "com.iqoo.powersaving.PowerSavingManagerActivity",
                isVendorSpecific = true,
            ),
        )
        OemVendor.HUAWEI -> listOf(
            SettingsIntentSpec(
                label = "华为电池管理与优化",
                componentPackage = "com.huawei.systemmanager",
                componentClass = "com.huawei.systemmanager.power.ui.HwPowerManagerActivity",
                isVendorSpecific = true,
            ),
            SettingsIntentSpec(
                label = "华为电池优化白名单",
                componentPackage = "com.huawei.systemmanager",
                componentClass = "com.huawei.systemmanager.optimize.process.ProtectActivity",
                isVendorSpecific = true,
            ),
        )
        OemVendor.HONOR -> listOf(
            SettingsIntentSpec(
                label = "荣耀电池管理",
                componentPackage = "com.hihonor.systemmanager",
                componentClass = "com.hihonor.systemmanager.power.ui.HwPowerManagerActivity",
                isVendorSpecific = true,
            ),
        )
        OemVendor.GENERIC -> emptyList()
    }

    private fun vendorKeepAliveSpecs(vendor: OemVendor, packageName: String): List<SettingsIntentSpec> = when (vendor) {
        OemVendor.SAMSUNG -> listOf(
            SettingsIntentSpec(
                label = "三星后台使用限制（永不休眠）",
                componentPackage = "com.samsung.android.lool",
                componentClass = "com.samsung.android.sm.battery.ui.setting.AppPowerManagementActivity",
                isVendorSpecific = true,
            ),
            SettingsIntentSpec(
                label = "三星设备维护",
                componentPackage = "com.samsung.android.lool",
                componentClass = "com.samsung.android.sm.score.ui.ScoreBoardActivity",
                isVendorSpecific = true,
            ),
            SettingsIntentSpec(
                label = "三星国行设备维护",
                componentPackage = "com.samsung.android.sm_cn",
                componentClass = "com.samsung.android.sm.ui.battery.BatteryActivity",
                isVendorSpecific = true,
            ),
        )
        OemVendor.XIAOMI -> listOf(
            SettingsIntentSpec(
                label = "小米自启动管理",
                componentPackage = "com.miui.securitycenter",
                componentClass = "com.miui.permcenter.autostart.AutoStartManagementActivity",
                extras = mapOf("package_name" to packageName),
                isVendorSpecific = true,
            ),
        )
        OemVendor.OPPO -> listOf(
            SettingsIntentSpec(
                label = "ColorOS 自启动管理",
                componentPackage = "com.coloros.safecenter",
                componentClass = "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                isVendorSpecific = true,
            ),
            SettingsIntentSpec(
                label = "Oplus 自启动管理",
                componentPackage = "com.oplus.safecenter",
                componentClass = "com.oplus.safecenter.permission.startup.StartupAppListActivity",
                isVendorSpecific = true,
            ),
        )
        OemVendor.VIVO -> listOf(
            SettingsIntentSpec(
                label = "i管家自启动白名单",
                componentPackage = "com.iqoo.secure",
                componentClass = "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
                isVendorSpecific = true,
            ),
            SettingsIntentSpec(
                label = "vivo 后台启动权限",
                componentPackage = "com.vivo.permissionmanager",
                componentClass = "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
                isVendorSpecific = true,
            ),
        )
        OemVendor.HUAWEI -> listOf(
            SettingsIntentSpec(
                label = "华为应用启动管理",
                componentPackage = "com.huawei.systemmanager",
                componentClass = "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                extras = mapOf("package_name" to packageName),
                isVendorSpecific = true,
            ),
            SettingsIntentSpec(
                label = "华为应用启动控制（兼容入口）",
                componentPackage = "com.huawei.systemmanager",
                componentClass = "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity",
                isVendorSpecific = true,
            ),
        )
        OemVendor.HONOR -> listOf(
            SettingsIntentSpec(
                label = "荣耀应用启动管理",
                componentPackage = "com.hihonor.systemmanager",
                componentClass = "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                isVendorSpecific = true,
            ),
            SettingsIntentSpec(
                label = "华为/荣耀兼容启动管理",
                componentPackage = "com.huawei.systemmanager",
                componentClass = "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                isVendorSpecific = true,
            ),
        )
        OemVendor.GENERIC -> emptyList()
    }

    private fun toAndroidIntent(context: Context, spec: SettingsIntentSpec): Intent {
        val resolvedAction = when (spec.action) {
            ACTION_APPLICATION_DETAILS_SETTINGS -> Settings.ACTION_APPLICATION_DETAILS_SETTINGS
            ACTION_ACCESSIBILITY_SETTINGS -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS -> Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
            ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS -> Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
            ACTION_APPLICATION_DEVELOPMENT_SETTINGS -> Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
            ACTION_SETTINGS -> Settings.ACTION_SETTINGS
            ACTION_MANAGE_OVERLAY_PERMISSION -> Settings.ACTION_MANAGE_OVERLAY_PERMISSION
            else -> spec.action
        }
        return Intent().apply {
            if (!resolvedAction.isNullOrBlank()) {
                action = resolvedAction
            }
            if (!spec.componentPackage.isNullOrBlank() && !spec.componentClass.isNullOrBlank()) {
                component = ComponentName(spec.componentPackage, spec.componentClass)
            }
            if (!spec.dataUri.isNullOrBlank()) {
                data = Uri.parse(spec.dataUri)
            }
            spec.extras.forEach { (k, v) -> putExtra(k, v) }
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }
}
