package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class FastAppLauncherTest {
    private val ownPackage = "org.mobileagent.v2.app"
    private val settings = FastAppLauncher.Target("com.android.settings", "Settings", "Settings", settings = true)
    private val calculator = FastAppLauncher.Target("org.example.calculator", "Main", "计算器")
    private val settingsPro = FastAppLauncher.Target("org.example.settingspro", "Main", "Settings Pro")
    private val ownApp = FastAppLauncher.Target(ownPackage, "Main", "V2 Adaptive App")
    private var stopped = false
    private val launches = mutableListOf<FastAppLauncher.Target>()
    private var installed = listOf(calculator, settingsPro, ownApp)
    private val launcher = FastAppLauncher(ownPackage, { settings }, { installed }, { stopped }) {
        launches += it
        true
    }

    @Test fun explicitOpeningAndLongestLauncherLabelAreRequired() {
        assertEquals(settings, launcher.resolve("打开系统设置查看关于手机"))
        assertEquals(settings, launcher.resolve("进入设置"))
        assertEquals(settings, launcher.resolve("OPEN Settings and inspect about phone"))
        assertEquals(settingsPro, launcher.resolve("open Settings Pro"))
        assertEquals(calculator, launcher.resolve("启动计算器，然后做加法"))
        assertNull(launcher.resolve("在桌面打开计算器"))
        assertNull(launcher.resolve("openSettings"))
        assertNull(launcher.resolve("打开计算器插件"))
    }

    @Test fun ambiguousTargetsOwnPackageAndEmergencyStopCannotLaunch() {
        installed += calculator.copy(packageName = "org.other.calculator")
        assertNull(launcher.resolve("打开计算器"))
        assertNull(launcher.resolve("open V2 Adaptive App"))
        assertFalse(launcher.launch(ownApp))
        stopped = true
        assertFalse(launcher.launch(settings))
        assertTrue(launches.isEmpty())
        stopped = false
        assertTrue(launcher.launch(settings))
        assertEquals(listOf(settings), launches)
    }

    @Test fun settingsFallbackHomeDoesNotClassifyTheSettingsPackageAsADesktop() {
        val homeActivities = listOf(
            "com.sec.android.app.launcher" to "com.sec.android.app.launcher.activities.LauncherActivity",
            "bitpit.launcher" to "bitpit.launcher.ui.HomeActivity",
            settings.packageName to "com.android.settings.FallbackHome",
        )

        val homePackages = homeActivities.mapNotNull { (pkg, activity) ->
            FastAppLauncher.launcherPackageForHomeActivity(pkg, activity)
        }.toSet()

        assertEquals(setOf("com.sec.android.app.launcher", "bitpit.launcher"), homePackages)
        assertEquals(
            "org.example.launcher",
            FastAppLauncher.launcherPackageForHomeActivity("org.example.launcher", ".FallbackHome"),
        )
        assertEquals(
            settings.packageName,
            FastAppLauncher.launcherPackageForHomeActivity(settings.packageName, ".OtherHomeActivity"),
        )
    }

    @Test fun dispatchGuardBlocksLaunchWhenEmergencyStopRacesBeforeStartActivity() {
        val bus = EmergencyStopBus()
        val generation = checkNotNull(bus.dispatchGeneration())
        var started = false
        val guardedLauncher = FastAppLauncher(
            ownPackageName = ownPackage,
            settingsTarget = { settings },
            installedTargets = { installed },
            emergencyKilled = { false }, // simulate stale pre-check passing right before kill
            dispatchGuard = { submit -> bus.withDispatchGuard(generation, submit) },
            start = {
                started = true
                true
            },
        )
        bus.triggerKill(EmergencyStopSource.FLOATING_PILL)
        assertFalse(guardedLauncher.launch(settings))
        assertFalse(started)
    }
}
