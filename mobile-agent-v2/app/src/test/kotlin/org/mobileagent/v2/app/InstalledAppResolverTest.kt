package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InstalledAppResolverTest {

    @Test
    fun resolvesByNormalizedLauncherLabelAliasFallbackAndGoalPhrase() {
        val launched = mutableListOf<Pair<String, String?>>()
        val installedEntries = listOf(
            InstalledAppEntry("com.sankuai.meituan", "美团", "com.sankuai.meituan.Main"),
            InstalledAppEntry("com.xingin.xhs", "小红书 · 标记生活", "com.xingin.xhs.Main"),
            InstalledAppEntry("com.example.coffee", "Luckin-Coffee ", "com.example.coffee.Main"),
        )
        val launchableOnlyByPackage = setOf("com.taobao.taobao", "com.jingdong.app.mall", "com.android.settings")
        val resolver = InstalledAppResolver(
            ownPackageName = "org.mobileagent.v2.app",
            queryLauncherEntries = { installedEntries },
            hasLaunchablePackage = { pkg ->
                installedEntries.any { it.packageName == pkg } || pkg in launchableOnlyByPackage
            },
            launchByPackage = { pkg, act ->
                launched += pkg to act
                true
            },
        )

        // 1. Dynamic launcher label match (ignores punctuation/whitespace/case)
        val byLabel = resolver.resolve(appName = "luckin coffee") as AppResolveResult.Resolved
        assertEquals("com.example.coffee", byLabel.packageName)
        assertEquals(InstalledAppResolver.MATCH_LAUNCHER_LABEL, byLabel.matchedBy)

        // 2. Alias fallback works even when targetSdk=35 hides app from queryIntentActivities
        val byAlias = resolver.resolve(appName = "淘宝") as AppResolveResult.Resolved
        assertEquals("com.taobao.taobao", byAlias.packageName)
        assertEquals(InstalledAppResolver.MATCH_ALIAS_FALLBACK, byAlias.matchedBy)

        // 3. Natural-language goal resolution ("打开美团买个咖啡")
        val fromGoal = resolver.resolveFromGoal("打开美团买个咖啡")
        assertEquals("com.sankuai.meituan", fromGoal?.packageName)
        assertEquals("com.taobao.taobao", resolver.resolveFromGoal("帮我打开淘宝搜机械键盘")?.packageName)
        assertEquals("com.android.settings", resolver.resolveFromGoal("open Settings")?.packageName)

        // 4. Launch delegates cleanly
        val outcome = resolver.launch(appName = "美团")
        assertTrue(outcome is AppLaunchOutcome.Launched)
        assertEquals("com.sankuai.meituan", (outcome as AppLaunchOutcome.Launched).packageName)
        assertEquals(listOf("com.sankuai.meituan" to "com.sankuai.meituan.Main"), launched)
    }

    @Test
    fun blocksForbiddenPackagesEmergencyStopAndReturnsClearNotInstalledDiagnostic() {
        val bus = EmergencyStopBus()
        val generation = checkNotNull(bus.dispatchGeneration())
        var launchCalls = 0
        val resolver = InstalledAppResolver(
            ownPackageName = "org.mobileagent.v2.app",
            queryLauncherEntries = {
                listOf(
                    InstalledAppEntry("org.mobileagent.v2.app", "Mars"),
                    InstalledAppEntry("com.sankuai.meituan", "美团"),
                )
            },
            hasLaunchablePackage = { it == "com.sankuai.meituan" },
            launchByPackage = { _, _ ->
                launchCalls++
                true
            },
            emergencyKilled = { bus.dispatchGeneration() !== generation },
            dispatchGuard = { submit -> bus.withDispatchGuard(generation, submit) },
        )

        // Own package and dangerous system installer packages are strictly blocked
        val selfBlocked = resolver.launch(packageName = "org.mobileagent.v2.app")
        assertTrue(selfBlocked is AppLaunchOutcome.Blocked)
        assertEquals("BLOCKED_PACKAGE", (selfBlocked as AppLaunchOutcome.Blocked).reasonCode)

        val installerBlocked = resolver.launch(packageName = "com.android.packageinstaller")
        assertTrue(installerBlocked is AppLaunchOutcome.Blocked)
        assertEquals("BLOCKED_PACKAGE", (installerBlocked as AppLaunchOutcome.Blocked).reasonCode)

        // Uninstalled app returns clear NotInstalled diagnostic
        val missing = resolver.launch(appName = "不存在的奶茶神器")
        assertTrue(missing is AppLaunchOutcome.NotInstalled)
        assertTrue((missing as AppLaunchOutcome.NotInstalled).detail.contains("不存在的奶茶神器"))

        val missingAlias = resolver.launch(appName = "拼多多")
        assertTrue(missingAlias is AppLaunchOutcome.NotInstalled)
        assertTrue((missingAlias as AppLaunchOutcome.NotInstalled).detail.contains("com.xunmeng.pinduoduo"))

        // Emergency stop blocks launch immediately
        bus.triggerKill(EmergencyStopSource.VOLUME_DOWN_DOUBLE_TAP)
        val killed = resolver.launch(appName = "美团")
        assertTrue(killed is AppLaunchOutcome.Blocked)
        assertEquals("HALTED_USER_KILL", (killed as AppLaunchOutcome.Blocked).reasonCode)
        assertEquals(0, launchCalls)
    }

    @Test
    fun resolvesSystemAppAliasesAndFallsBackToStandardContactsIntentWhenUnmatched() {
        val launchedPackages = mutableListOf<String>()
        var contactsIntentCalls = 0
        val samsungEntries = listOf(
            InstalledAppEntry("com.samsung.android.app.contacts", "联系人", "com.samsung.contacts.DialtactsContactsEntryActivity"),
            InstalledAppEntry("com.sec.android.gallery3d", "相簿", "com.sec.android.gallery3d.Main"),
            InstalledAppEntry("com.android.settings", "设定", "com.android.settings.Settings"),
            InstalledAppEntry("com.samsung.android.messaging", "信息", "com.samsung.messaging.Main"),
            InstalledAppEntry("com.samsung.android.dialer", "通话", "com.samsung.dialer.Main"),
        )
        val samsungResolver = InstalledAppResolver(
            ownPackageName = "org.mobileagent.v2.app",
            queryLauncherEntries = { samsungEntries },
            hasLaunchablePackage = { pkg -> samsungEntries.any { it.packageName == pkg } },
            launchByPackage = { pkg, _ ->
                launchedPackages += pkg
                true
            },
            launchContactsIntent = {
                contactsIntentCalls++
                true
            },
        )

        val contactsResolved = samsungResolver.resolve(appName = "通讯录") as AppResolveResult.Resolved
        assertEquals("com.samsung.android.app.contacts", contactsResolved.packageName)
        assertEquals(InstalledAppResolver.MATCH_ALIAS_FALLBACK, contactsResolved.matchedBy)

        assertEquals("com.samsung.android.app.contacts", samsungResolver.resolveFromGoal("打开通讯录找张三")?.packageName)
        assertEquals("com.sec.android.gallery3d", (samsungResolver.resolve(appName = "相册") as AppResolveResult.Resolved).packageName)
        assertEquals("com.android.settings", (samsungResolver.resolve(appName = "设置") as AppResolveResult.Resolved).packageName)
        assertEquals("com.samsung.android.messaging", (samsungResolver.resolve(appName = "短信") as AppResolveResult.Resolved).packageName)
        assertEquals("com.samsung.android.dialer", (samsungResolver.resolve(appName = "拨号") as AppResolveResult.Resolved).packageName)

        val samsungLaunch = samsungResolver.launch(appName = "通讯录")
        assertTrue(samsungLaunch is AppLaunchOutcome.Launched)
        assertEquals(listOf("com.samsung.android.app.contacts"), launchedPackages)
        assertEquals(0, contactsIntentCalls)

        // When no Contacts label or candidate package is installed, fall back to standard Contacts Intent.
        val bus = EmergencyStopBus()
        val gen = checkNotNull(bus.dispatchGeneration())
        val fallbackResolver = InstalledAppResolver(
            ownPackageName = "org.mobileagent.v2.app",
            queryLauncherEntries = { emptyList() },
            hasLaunchablePackage = { false },
            launchByPackage = { _, _ -> false },
            emergencyKilled = { bus.dispatchGeneration() !== gen },
            dispatchGuard = { submit -> bus.withDispatchGuard(gen, submit) },
            launchContactsIntent = {
                contactsIntentCalls++
                true
            },
        )
        val intentResolved = fallbackResolver.resolve(appName = "通讯录") as AppResolveResult.Resolved
        assertEquals(InstalledAppResolver.MATCH_STANDARD_INTENT_FALLBACK, intentResolved.matchedBy)
        assertEquals(InstalledAppResolver.CONTACTS_INTENT_URI, intentResolved.standardIntentUri)
        val intentOutcome = fallbackResolver.launch(appName = "通讯录")
        assertTrue(intentOutcome is AppLaunchOutcome.Launched)
        assertEquals(1, contactsIntentCalls)

        val goalIntentResolved = fallbackResolver.resolveFromGoal("打开电话本")
        assertEquals(InstalledAppResolver.CONTACTS_INTENT_URI, goalIntentResolved?.standardIntentUri)

        // Emergency stop must still block standard Contacts Intent fallback.
        bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        val blockedIntent = fallbackResolver.launch(appName = "通讯录")
        assertTrue(blockedIntent is AppLaunchOutcome.Blocked)
        assertEquals(1, contactsIntentCalls)
    }
}
