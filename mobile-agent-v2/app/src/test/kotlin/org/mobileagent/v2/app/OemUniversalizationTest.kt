package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.fastbrain.OemCheckupItemKind
import org.mobileagent.v2.app.fastbrain.OemCheckupNavigator
import org.mobileagent.v2.app.fastbrain.OemCheckupProfile
import org.mobileagent.v2.app.fastbrain.OemVendor

class OemUniversalizationTest {

    @Test
    fun `huawei and honor manufacturers are identified distinctly`() {
        assertEquals(OemVendor.HUAWEI, OemCheckupProfile.forManufacturer("HUAWEI", 34).vendor)
        assertEquals(OemVendor.HUAWEI, OemCheckupProfile.forManufacturer("Huawei", 34).vendor)
        assertEquals(OemVendor.HUAWEI, OemCheckupProfile.forManufacturer("华为", 34).vendor)
        assertEquals(OemVendor.HONOR, OemCheckupProfile.forManufacturer("HONOR", 34).vendor)
        assertEquals(OemVendor.HONOR, OemCheckupProfile.forManufacturer("honor", 34).vendor)
        assertEquals(OemVendor.HONOR, OemCheckupProfile.forManufacturer("荣耀", 34).vendor)
    }

    @Test
    fun `huawei profile contains startup manager manual controls and battery whitelist guidance`() {
        val profile = OemCheckupProfile.forManufacturer("HUAWEI", sdkInt = 34)
        assertEquals(OemVendor.HUAWEI, profile.vendor)
        assertEquals("HUAWEI", profile.manufacturerRaw)
        assertTrue(profile.keepAliveSteps.isNotEmpty())
        assertTrue(profile.keepAliveSteps.any { it.contains("应用启动管理") })
        assertTrue(profile.keepAliveSteps.any { it.contains("自启动") && it.contains("关联启动") && it.contains("后台活动") })
        assertTrue(profile.keepAliveSteps.any { it.contains("电池优化") })
        assertTrue(profile.batteryWhitelistHint.contains("手动"))
        assertTrue(profile.batteryWhitelistHint.contains("自启动"))
        assertTrue(profile.accessibilityGuide.contains("无障碍"))
        assertTrue(profile.phantomProcessHint.contains("幽灵进程"))
    }

    @Test
    fun `huawei navigator exposes display title battery and keep alive specs with safe fallback`() {
        val profile = OemCheckupProfile.forManufacturer("Huawei", sdkInt = 34)
        val pkg = "org.mobileagent.v2.app"
        assertEquals("华为 HarmonyOS/EMUI", OemCheckupNavigator.vendorDisplayName(OemVendor.HUAWEI))

        val items = OemCheckupNavigator.buildChecklist(profile, pkg)
        assertEquals(4, items.size)
        val keepAlive = items.first { it.kind == OemCheckupItemKind.AUTOSTART_OR_KEEP_ALIVE }
        assertEquals("华为应用启动管理（手动全开）", keepAlive.title)
        assertTrue(keepAlive.intentChain.first().isVendorSpecific)
        assertTrue(keepAlive.intentChain.any { it.componentPackage == "com.huawei.systemmanager" })
        assertTrue(keepAlive.intentChain.any { it.componentClass?.contains("StartupNormalAppListActivity") == true })

        val battery = items.first { it.kind == OemCheckupItemKind.BATTERY_WHITELIST }
        assertTrue(battery.intentChain.any { it.componentPackage == "com.huawei.systemmanager" })
        assertTrue(battery.intentChain.any { it.componentClass?.contains("HwPowerManagerActivity") == true })

        for (item in items) {
            val last = item.intentChain.last()
            assertEquals(OemCheckupNavigator.ACTION_APPLICATION_DETAILS_SETTINGS, last.action)
            assertEquals("package:$pkg", last.dataUri)
        }
    }

    @Test
    fun `oem system package registry covers five domestic vendors without duplicates`() {
        val registry = OemSystemPackages.CORE_SYSTEM_APP_CANDIDATES
        assertEquals(
            setOf("contacts", "sms", "dialer", "calculator", "clock", "camera", "gallery", "browser"),
            registry.keys,
        )
        val allLists: List<List<String>> = registry.values.toList() +
            listOf(OemSystemPackages.PACKAGE_INSTALLER_PACKAGES, OemSystemPackages.RECORDER_PACKAGES)
        for (packages in allLists) {
            assertTrue(packages.isNotEmpty())
            assertEquals(packages.size, packages.distinct().size, "duplicate package in $packages")
        }

        val installers = OemSystemPackages.PACKAGE_INSTALLER_PACKAGES
        listOf(
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.samsung.android.packageinstaller",
            "com.miui.packageinstaller",
            "com.oplus.appdetail",
            "com.coloros.appmanager",
            "com.vivo.appfilter",
            "com.huawei.appmarket",
            "com.hihonor.appmarket",
        ).forEach { assertTrue(it in installers, "missing installer $it") }

        val expectations = mapOf(
            "sms" to listOf("com.miui.mms", "com.coloros.mms", "com.vivo.mms", "com.huawei.mms", "com.hihonor.mms"),
            "dialer" to listOf("com.miui.dialer", "com.coloros.dialer", "com.vivo.dialer", "com.huawei.dialer", "com.hihonor.dialer"),
            "camera" to listOf("com.miui.camera", "com.oplus.camera", "com.vivo.camera", "com.huawei.camera", "com.hihonor.camera"),
            "calculator" to listOf("com.miui.calculator", "com.coloros.calculator", "com.vivo.calculator", "com.huawei.calculator", "com.hihonor.calculator"),
            "clock" to listOf("com.miui.clock", "com.coloros.alarmclock", "com.vivo.alarmclock", "com.huawei.deskclock", "com.hihonor.deskclock"),
            "gallery" to listOf("com.miui.gallery", "com.coloros.gallery3d", "com.vivo.gallery", "com.huawei.photos", "com.hihonor.photos"),
            "browser" to listOf("com.miui.browser", "com.heytap.browser", "com.vivo.browser", "com.huawei.browser", "com.hihonor.browser"),
        )
        for ((category, packages) in expectations) {
            val actual = registry.getValue(category)
            for (pkg in packages) {
                assertTrue(pkg in actual, "missing $category package $pkg")
            }
        }
    }

    @Test
    fun `ime package registry covers mainstream and domestic oem keyboards`() {
        val required = listOf(
            "com.samsung.android.honeyboard",
            "com.google.android.inputmethod.latin",
            "com.android.inputmethod.latin",
            "com.sohu.inputmethod.sogou",
            "com.sohu.inputmethod.sogou.xiaomi",
            "com.sohu.inputmethod.sogou.huawei",
            "com.sohu.inputmethod.sogou.oppo",
            "com.sohu.inputmethod.sogou.vivo",
            "com.baidu.input",
            "com.baidu.input_mi",
            "com.baidu.input_huawei",
            "com.baidu.input_oppo",
            "com.baidu.input_vivo",
            "com.iflytek.inputmethod",
            "com.iflytek.inputmethod.miui",
            "com.tencent.wetype",
            "com.tencent.qqpinyin",
            "com.huawei.ohos.inputmethod",
            "com.hihonor.inputmethod",
            "com.coloros.inputmethod",
            "com.vivo.inputmethod",
        )
        for (pkg in required) {
            assertTrue(pkg in OemSystemPackages.IME_PACKAGES, "missing IME package $pkg")
            assertTrue(OemSystemPackages.isImePackage(pkg))
        }
    }

    @Test
    fun `installed app resolver resolves xiaomi huawei oppo and vivo system apps`() {
        fun resolverWith(installed: Set<String>): InstalledAppResolver = InstalledAppResolver(
            ownPackageName = "org.mobileagent.v2.app",
            queryLauncherEntries = { emptyList() },
            hasLaunchablePackage = { it in installed },
            launchByPackage = { _, _ -> true },
        )

        val cases = listOf(
            Triple(setOf("com.miui.calculator"), "计算器", "com.miui.calculator"),
            Triple(setOf("com.huawei.camera"), "相机", "com.huawei.camera"),
            Triple(setOf("com.heytap.browser"), "浏览器", "com.heytap.browser"),
            Triple(setOf("com.vivo.mms"), "短信", "com.vivo.mms"),
            Triple(setOf("com.huawei.contacts"), "通讯录", "com.huawei.contacts"),
        )
        for ((installed, query, expectedPackage) in cases) {
            val resolved = resolverWith(installed).resolve(appName = query)
            assertTrue(resolved is AppResolveResult.Resolved, "expected resolved for $query")
            assertEquals(expectedPackage, (resolved as AppResolveResult.Resolved).packageName)
        }
    }

    @Test
    fun `installed app resolver blocks every vendor package installer package`() {
        val blocked = InstalledAppResolver.DEFAULT_BLOCKED_PACKAGES
        for (pkg in OemSystemPackages.PACKAGE_INSTALLER_PACKAGES) {
            assertTrue(pkg in blocked, "installer not blocked: $pkg")
        }
        val resolver = InstalledAppResolver(
            ownPackageName = "org.mobileagent.v2.app",
            queryLauncherEntries = { emptyList() },
            hasLaunchablePackage = { true },
            launchByPackage = { _, _ -> false },
        )
        for (pkg in listOf("com.miui.packageinstaller", "com.vivo.appfilter", "com.huawei.appmarket", "com.hihonor.appmarket")) {
            val result = resolver.launch(packageName = pkg)
            assertTrue(result is AppLaunchOutcome.Blocked, "launch should block $pkg")
            assertEquals("BLOCKED_PACKAGE", (result as AppLaunchOutcome.Blocked).reasonCode)
        }
    }

    @Test
    fun `dynamic island notification filter ignores sogou baidu iflytek wechat celia and qq ime notifications`() {
        val imeSamples = listOf(
            "com.sohu.inputmethod.sogou",
            "com.sohu.inputmethod.sogou.xiaomi",
            "com.sohu.inputmethod.sogou.huawei",
            "com.baidu.input",
            "com.baidu.input_mi",
            "com.baidu.input_huawei",
            "com.iflytek.inputmethod",
            "com.iflytek.inputmethod.miui",
            "com.tencent.wetype",
            "com.tencent.qqpinyin",
            "com.huawei.ohos.inputmethod",
            "com.hihonor.inputmethod",
            "com.coloros.inputmethod",
            "com.vivo.inputmethod",
        )
        for (pkg in imeSamples) {
            assertTrue(NotificationPrivacyFilter.isIgnoredPackage(pkg, "com.termux"), "IME not ignored: $pkg")
            val notification = DynamicIslandNotification(
                key = "ime|$pkg|1",
                packageName = pkg,
                appLabel = "输入法",
                title = "键盘通知",
                body = "输入法状态",
            )
            assertNull(NotificationPrivacyFilter.sanitize(notification, "com.termux", hideSensitiveBody = true, deviceLocked = false))
        }

        val ordinary = DynamicIslandNotification(
            key = "meituan|1",
            packageName = "com.sankuai.meituan",
            appLabel = "美团",
            title = "骑手已接单",
            body = "预计18分钟送达",
        )
        assertFalse(NotificationPrivacyFilter.isIgnoredPackage(ordinary.packageName, "com.termux"))
        assertNotNull(NotificationPrivacyFilter.sanitize(ordinary, "com.termux", hideSensitiveBody = true, deviceLocked = false))
    }

    @Test
    fun `all registered ime packages are ignored by notification privacy filter`() {
        for (pkg in OemSystemPackages.IME_PACKAGES) {
            assertTrue(NotificationPrivacyFilter.isIgnoredPackage(pkg, "com.termux"), "registered IME not ignored: $pkg")
            assertTrue(NotificationPrivacyFilter.isIgnoredPackage(pkg, pkg), "own package remains ignored")
        }
    }
}
