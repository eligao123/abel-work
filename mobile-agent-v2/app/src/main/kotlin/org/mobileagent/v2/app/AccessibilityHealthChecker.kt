package org.mobileagent.v2.app

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import org.mobileagent.v2.app.orchestration.OrchestrationRejection
import org.mobileagent.v2.app.orchestration.OrchestrationTask
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal enum class ProcessExitKind(val label: String) {
    FORCE_STOPPED("被系统强制停止"),
    NATIVE_OR_SELF_EXIT("进程异常退出"),
    LOW_MEMORY("系统低内存回收"),
    PACKAGE_UPDATED("应用更新重启"),
    NORMAL_OR_UNKNOWN("常规退出"),
}

internal fun isMode1ExecutionActive(runThreadPresent: Boolean, firstHopInFlight: Boolean, runningTask: Boolean): Boolean =
    runThreadPresent || firstHopInFlight || runningTask

internal data class ProcessExitDiagnosis(
    val kind: ProcessExitKind,
    val tag: String,
    val timestampMs: Long,
)

internal class ProbeLogDeduplicator {
    private var lastState: AccessibilityHealthChecker.State? = null

    @Synchronized
    fun shouldLog(next: AccessibilityHealthChecker.State): Boolean {
        if (lastState == next) return false
        lastState = next
        return true
    }

    @Synchronized
    fun reset() {
        lastState = null
    }
}

internal class AccessibilityHealthChecker(context: Context) {
    private val appContext = context.applicationContext
    private val service = ComponentName(appContext, Mode1AccessibilityService::class.java)
    private val recoveryBar = AccessibilityRecoveryBarState()
    private val probeDeduplicator = ProbeLogDeduplicator()
    private val healthPrefs by lazy { appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val exitLock = Any()
    @Volatile
    private var exitCacheLoaded = false
    private var cachedRecentExits: List<ProcessExitDiagnosis> = emptyList()

    fun noteInitialCaptureFailure() = recoveryBar.noteInitialCaptureFailure()

    fun recoveryBanner(
        foreground: Boolean,
        connectionChanged: Boolean,
        currentState: State = state(),
    ): AccessibilityRecoveryBarState.Banner? {
        return recoveryBar.banner(
            state = currentState,
            foreground = foreground,
            connectionChanged = connectionChanged,
            batteryOptimizationIgnored = isIgnoringBatteryOptimizations(),
            lastForceStopSuspected = recentForceStopDiagnosis() != null,
            previouslyEnabled = hasEverEnabledAccessibility(),
        )
    }

    private fun hasEverEnabledAccessibility(): Boolean = runCatching {
        healthPrefs.getBoolean(KEY_EVER_ENABLED, false)
    }.getOrDefault(false)

    private fun rememberAccessibilityEnabled() {
        runCatching {
            if (!healthPrefs.getBoolean(KEY_EVER_ENABLED, false)) {
                healthPrefs.edit().putBoolean(KEY_EVER_ENABLED, true).apply()
            }
        }
    }

    fun recoveryBarText(foreground: Boolean, connectionChanged: Boolean): String? =
        recoveryBanner(foreground, connectionChanged)?.text

    fun isIgnoringBatteryOptimizations(): Boolean = runCatching {
        appContext.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(appContext.packageName)
            ?: true
    }.getOrDefault(true)

    fun recentForceStopDiagnosis(): ProcessExitDiagnosis? =
        latestExitDiagnosis()?.takeIf { it.kind == ProcessExitKind.FORCE_STOPPED }

    fun latestExitDiagnosis(): ProcessExitDiagnosis? =
        loadRecentProcessExits().firstOrNull()

    private fun loadRecentProcessExits(): List<ProcessExitDiagnosis> {
        if (exitCacheLoaded) return cachedRecentExits
        synchronized(exitLock) {
            if (exitCacheLoaded) return cachedRecentExits
            val exits = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    val am = appContext.getSystemService(ActivityManager::class.java) ?: return@runCatching emptyList()
                    am.getHistoricalProcessExitReasons(appContext.packageName, 0, 5)
                        .orEmpty()
                        .map { info ->
                            val sub = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                // Android 14+ exposes subreason on ApplicationExitInfo via framework string/description; keep 0 fallback when hidden.
                                0
                            } else 0
                            classifyProcessExit(info.reason, sub, info.description, info.timestamp)
                        }.sortedByDescending(ProcessExitDiagnosis::timestampMs)
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            cachedRecentExits = exits
            exitCacheLoaded = true
            val notable = exits.firstOrNull()
            if (notable != null) {
                MarsDiagLog.processExitSummary(
                    kind = notable.kind.name,
                    tag = notable.tag,
                    batteryIgnored = isIgnoringBatteryOptimizations(),
                )
            }
            return cachedRecentExits
        }
    }

    enum class State(val label: String, val recoveryMessage: String?) {
        CONNECTED("已连接", null),
        DISABLED("未开启", "帮您操作其他应用前，需要打开 Abel 无障碍服务。"),
        ZOMBIE_UNBOUND(
            "已开启，连接中断",
            "服务开关仍开启但未绑定。请检查辅助功能，先关闭再重新打开，并确认电池与自启动设置。",
        );

        fun rejectionFor(task: OrchestrationTask?): OrchestrationRejection? =
            if (task == null || task is OrchestrationTask.Mode1 || task is OrchestrationTask.PriceCompare) {
                recoveryMessage?.let { OrchestrationRejection("MODE1_CHANNEL_UNAVAILABLE", it) }
            } else null
    }

    fun state(): State {
        val resolver = appContext.contentResolver
        val enabled = runCatching {
            Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1 &&
                Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                    .orEmpty().split(':').any { ComponentName.unflattenFromString(it) == service }
        }.getOrElse { error ->
            android.util.Log.w("MarsAccessibility", "Accessibility settings probe failed: ${error.javaClass.simpleName}")
            false
        }
        if (enabled) rememberAccessibilityEnabled()
        return classify(enabled, Mode1AccessibilityService.current?.isBound == true).also {
            if (probeDeduplicator.shouldLog(it)) {
                MarsDiagLog.accessibilityProbe(it)
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "mars_accessibility_health"
        private const val KEY_EVER_ENABLED = "ever_enabled"

        fun classify(systemEnabled: Boolean, instanceAlive: Boolean): State = when {
            !systemEnabled -> State.DISABLED
            instanceAlive -> State.CONNECTED
            else -> State.ZOMBIE_UNBOUND
        }

        fun classifyProcessExit(
            reason: Int,
            subreason: Int,
            description: String?,
            timestampMs: Long = 0L,
        ): ProcessExitDiagnosis {
            val desc = description.orEmpty().lowercase(Locale.ROOT)
            return when {
                (reason == ApplicationExitInfo.REASON_USER_REQUESTED && subreason == 21) ||
                    "rk-aron" in desc || "force stop" in desc -> ProcessExitDiagnosis(
                    kind = ProcessExitKind.FORCE_STOPPED,
                    tag = if ("rk-aron" in desc) "RK_ARON" else "FORCE_STOP",
                    timestampMs = timestampMs,
                )
                reason == ApplicationExitInfo.REASON_PACKAGE_UPDATED || "killduetopackageupdate" in desc -> ProcessExitDiagnosis(
                    kind = ProcessExitKind.PACKAGE_UPDATED,
                    tag = "PACKAGE_UPDATED",
                    timestampMs = timestampMs,
                )
                reason == ApplicationExitInfo.REASON_EXIT_SELF || reason == ApplicationExitInfo.REASON_CRASH ||
                    reason == ApplicationExitInfo.REASON_CRASH_NATIVE -> ProcessExitDiagnosis(
                    kind = ProcessExitKind.NATIVE_OR_SELF_EXIT,
                    tag = if (reason == ApplicationExitInfo.REASON_EXIT_SELF) "EXIT_SELF" else "CRASH",
                    timestampMs = timestampMs,
                )
                reason == ApplicationExitInfo.REASON_LOW_MEMORY -> ProcessExitDiagnosis(
                    kind = ProcessExitKind.LOW_MEMORY,
                    tag = "LOW_MEMORY",
                    timestampMs = timestampMs,
                )
                else -> ProcessExitDiagnosis(
                    kind = ProcessExitKind.NORMAL_OR_UNKNOWN,
                    tag = "OTHER",
                    timestampMs = timestampMs,
                )
            }
        }
    }
}

internal class AccessibilityRecoveryBarState {
    companion object {
        /** Keeps a two-line compact banner from touching the first list row below it. */
        const val COMPACT_BANNER_BOTTOM_MARGIN_DP: Int = 7

        /** Elder-care recovery banner breathing room so the third line never crowds the border. */
        const val ELDER_BANNER_VERTICAL_PADDING_DP: Int = 9
        const val ELDER_BANNER_LINE_SPACING_EXTRA_DP: Int = 3
    }

    enum class RecoveryAction {
        ACCESSIBILITY_SETTINGS,
        BATTERY_KEEP_ALIVE,
    }

    data class Banner(
        val text: String,
        val action: RecoveryAction,
        val compactText: String = text,
    )

    private val initialCaptureFailed = AtomicBoolean(false)
    private var previousState: AccessibilityHealthChecker.State? = null

    fun noteInitialCaptureFailure() {
        initialCaptureFailed.set(true)
    }

    fun banner(
        state: AccessibilityHealthChecker.State,
        foreground: Boolean,
        connectionChanged: Boolean,
        batteryOptimizationIgnored: Boolean = true,
        lastForceStopSuspected: Boolean = false,
        previouslyEnabled: Boolean = false,
    ): Banner? {
        val connected = state == AccessibilityHealthChecker.State.CONNECTED
        if (connected && (connectionChanged || previousState?.recoveryMessage != null)) {
            initialCaptureFailed.set(false)
        }
        previousState = state
        val captureFailed = foreground && initialCaptureFailed.getAndSet(false)
        if (!connected) {
            val forceStopAttributed = state == AccessibilityHealthChecker.State.DISABLED &&
                lastForceStopSuspected && previouslyEnabled
            val message = when {
                forceStopAttributed ->
                    "最近一次进程退出记录为强停。请重新开启 Abel 无障碍服务，并检查电池设置。"
                state == AccessibilityHealthChecker.State.DISABLED && !batteryOptimizationIgnored ->
                    "${state.recoveryMessage}（建议同时关闭电池优化）"
                else -> checkNotNull(state.recoveryMessage)
            }
            val full = "$message\n打开无障碍设置"
            val compact = if (state == AccessibilityHealthChecker.State.DISABLED && !forceStopAttributed)
                "跨应用操作需开启无障碍服务　去设置 ›" else full
            return Banner(full, RecoveryAction.ACCESSIBILITY_SETTINGS, compact)
        }
        if (captureFailed) {
            return Banner("$MODE1_INITIAL_CAPTURE_GUIDANCE\n打开无障碍设置", RecoveryAction.ACCESSIBILITY_SETTINGS)
        }
        if (!batteryOptimizationIgnored) {
            return Banner(
                "电池优化未设为「不受限制」，切后台可能断开无障碍。\n点此一键设为不受限制",
                RecoveryAction.BATTERY_KEEP_ALIVE,
            )
        }
        return null
    }

    fun text(
        state: AccessibilityHealthChecker.State,
        foreground: Boolean,
        connectionChanged: Boolean,
        batteryOptimizationIgnored: Boolean = true,
        lastForceStopSuspected: Boolean = false,
        previouslyEnabled: Boolean = false,
    ): String? = banner(
        state = state,
        foreground = foreground,
        connectionChanged = connectionChanged,
        batteryOptimizationIgnored = batteryOptimizationIgnored,
        lastForceStopSuspected = lastForceStopSuspected,
        previouslyEnabled = previouslyEnabled,
    )?.text
}

internal object AccessibilityKeepAliveGuide {
    enum class Brand(val label: String, val recent: String, val background: String, val battery: String) {
        XIAOMI("小米 / 红米", "长按 Abel 卡片，点锁形图标。", "在应用管理里为 Abel 开启后台自启动。", "将 Abel 的省电策略设为无限制。"),
        HUAWEI("华为 / 荣耀", "下拉 Abel 卡片，直到显示锁形图标。", "在应用启动管理里将 Abel 设为手动管理，并允许自启动和后台活动。", "在电池优化列表中将 Abel 设为不优化。"),
        OPPO("OPPO / 一加", "打开 Abel 卡片的菜单并选择锁定。", "在应用管理里为 Abel 开启自启动和允许后台活动。", "在耗电管理里允许 Abel 后台运行，关闭其电池优化。"),
        VIVO("vivo / iQOO", "打开 Abel 卡片的菜单并选择锁定。", "在权限管理里允许 Abel 自启动。", "在后台耗电管理里允许 Abel 后台耗电。"),
        SAMSUNG("三星", "点 Abel 卡片顶部的应用图标，选择保持打开。", "在后台使用限制里把 Abel 加入从不自动休眠的应用，并在国行自动运行/后台管理中允许自启动。", "在 Abel 的应用信息中将电池设为不受限制。"),
        GENERIC("通用", "打开 Abel 卡片菜单，找到锁定或保持打开。", "在应用信息或手机的启动管理中允许 Abel 自启动和后台运行。", "在电池设置中将 Abel 设为不受限制或不优化。"),
    }

    enum class Page(val action: String, val label: String) {
        ACCESSIBILITY(Settings.ACTION_ACCESSIBILITY_SETTINGS, "打开无障碍设置"),
        APP_DETAILS(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "打开应用信息"),
        BATTERY(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, "打开电池优化设置");

        fun intent(packageName: String): Intent = Intent(action).apply {
            if (this@Page == APP_DETAILS) data = Uri.fromParts("package", packageName, null)
        }
    }

    data class Step(val title: String, val message: String, val page: Page)

    fun brand(manufacturer: String?, brand: String?): Brand {
        val identity = "${manufacturer.orEmpty()} ${brand.orEmpty()}".lowercase(Locale.ROOT)
        return when {
            listOf("xiaomi", "redmi", "小米", "红米").any(identity::contains) -> Brand.XIAOMI
            listOf("huawei", "honor", "华为", "荣耀").any(identity::contains) -> Brand.HUAWEI
            listOf("oppo", "oneplus", "一加").any(identity::contains) -> Brand.OPPO
            listOf("vivo", "iqoo").any(identity::contains) -> Brand.VIVO
            listOf("samsung", "三星").any(identity::contains) -> Brand.SAMSUNG
            else -> Brand.GENERIC
        }
    }

    fun steps(brand: Brand): List<Step> = listOf(
        Step("锁定多任务卡片", "打开最近任务。${brand.recent}可先从应用信息页打开 Abel。", Page.APP_DETAILS),
        Step("允许后台与自启动", brand.background, Page.APP_DETAILS),
        Step("取消电池限制", brand.battery, Page.BATTERY),
        Step("检查侧载限制", "Android 13 或更新版本侧载安装后，若无障碍开关显示受限，在应用信息右上角选择「允许受限制的设置」。", Page.APP_DETAILS),
    )
}
