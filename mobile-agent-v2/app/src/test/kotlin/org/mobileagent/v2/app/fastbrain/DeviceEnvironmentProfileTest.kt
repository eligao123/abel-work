package org.mobileagent.v2.app.fastbrain

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.TaskBudgetStore
import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.CloudSlowBrainProtocolTest
import org.mobileagent.v2.app.HttpsCloudSlowBrain
import org.mobileagent.v2.app.InstalledAppEntry
import org.mobileagent.v2.app.InstalledAppResolver
import org.mobileagent.v2.app.L2ApprovalProvider
import org.mobileagent.v2.app.Mode1Capture
import org.mobileagent.v2.app.Mode1TaskOrchestrator
import org.mobileagent.v2.app.SurfaceCaptureProvider
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.DehydrationFirewall
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.InputActuator
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.ScreenObserver
import org.mobileagent.v2.spi.SlowBrainBackend
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class DeviceEnvironmentProfileTest {
    @Test
    fun chinaUsesYuanAndOnlyReportsInstalledApps() {
        val profile = chinaProfile()
        assertEquals("CNY", profile.currencyCode)
        assertEquals("zh", profile.languageCode)
        assertEquals("CN", profile.regionCode)
        assertEquals(setOf("淘宝", "京东"), profile.appsByCategory[AppCategory.SHOPPING]?.toSet())
        assertEquals(listOf("美团"), profile.appsByCategory[AppCategory.LOCAL_LIFE])
        assertEquals(listOf("微信"), profile.appsByCategory[AppCategory.SOCIAL])
        assertEquals(listOf("微信"), profile.appsByCategory[AppCategory.PAYMENT])
        assertEquals("locale=zh-CN region=CN tz=Asia/Shanghai currency=CNY play_store=false oem=samsung", profile.summaryLine())
        assertFalse("拼多多" in profile.formatForPlanner())
    }

    @Test
    fun unitedStatesUsesDollarsAndSeparatesDeliveryFromRides() {
        val profile = detect(
            "en-US", "America/New_York",
            InstalledAppEntry("com.amazon.mShop.android.shopping", "Amazon"),
            InstalledAppEntry("com.ubercab", "Uber"),
            InstalledAppEntry("com.dd.doordash", "DoorDash"),
            InstalledAppEntry("com.google.android.apps.maps", "Maps"),
            hasPlayStore = true,
        )
        assertEquals("USD", profile.currencyCode)
        assertEquals(listOf("Amazon"), profile.appsByCategory[AppCategory.SHOPPING])
        assertEquals(listOf("DoorDash"), profile.appsByCategory[AppCategory.LOCAL_LIFE])
        assertEquals(setOf("Uber", "Maps"), profile.appsByCategory[AppCategory.TRAVEL_MAP]?.toSet())
        assertTrue(profile.hasPlayStore)
    }

    @Test
    fun japanUsesYenAndRecognizesLocalShoppingPaymentAndMessaging() {
        val profile = japanProfile()
        assertEquals("ja-JP", profile.localeTag)
        assertEquals("JPY", profile.currencyCode)
        assertEquals(setOf("Rakuten", "メルカリ"), profile.appsByCategory[AppCategory.SHOPPING]?.toSet())
        assertEquals(listOf("PayPay"), profile.appsByCategory[AppCategory.PAYMENT])
        assertEquals(listOf("LINE"), profile.appsByCategory[AppCategory.SOCIAL])
    }

    @Test
    fun singaporeUsesLocalDollarAndClassifiesTheInstalledGrabAppInSeveralCategories() {
        val profile = detect(
            "en-SG", "Asia/Singapore",
            InstalledAppEntry("com.shopee.sg", "Shopee"),
            InstalledAppEntry("com.grabtaxi.passenger", "Grab"),
        )
        assertEquals("SGD", profile.currencyCode)
        assertEquals(listOf("Shopee"), profile.appsByCategory[AppCategory.SHOPPING])
        assertEquals(listOf("Grab"), profile.appsByCategory[AppCategory.LOCAL_LIFE])
        assertEquals(listOf("Grab"), profile.appsByCategory[AppCategory.TRAVEL_MAP])
        assertEquals(listOf("Grab"), profile.appsByCategory[AppCategory.PAYMENT])
    }

    @Test
    fun germanyUsesEurosAndKeepsUnknownLocalAppsVisible() {
        val profile = detect(
            "de-DE", "Europe/Berlin",
            InstalledAppEntry("com.example.berlinshop", "BerlinMarkt"),
            InstalledAppEntry("com.example.karten", "Meine Karten"),
            InstalledAppEntry("com.example.browse", "Navigateur Libre"),
        )
        assertEquals("EUR", profile.currencyCode)
        assertEquals(listOf("BerlinMarkt"), profile.otherInstalledApps)
        assertEquals(listOf("Meine Karten"), profile.appsByCategory[AppCategory.TRAVEL_MAP])
        assertEquals(listOf("Navigateur Libre"), profile.appsByCategory[AppCategory.BROWSER])
    }

    @Test
    fun missingLocaleRegionUsesIanaZonesAndAliases() {
        val korea = detect("ko", "Asia/Seoul")
        assertEquals("ko", korea.localeTag)
        assertEquals("KR", korea.regionCode)
        assertEquals("KRW", korea.currencyCode)
        assertEquals("BRL", detect("pt", "America/Sao_Paulo").currencyCode)
        assertEquals("INR", detect("hi", "Asia/Calcutta").currencyCode)
        assertEquals("KES", detect("sw", "Africa/Nairobi").currencyCode)
        assertEquals("NZD", detect("en", "Pacific/Auckland").currencyCode)
        assertEquals("TWD", detect("zh-Hant-TW", "Asia/Shanghai").currencyCode)
        val unknown = detect("en", "Etc/UTC")
        assertEquals("UNKNOWN", unknown.regionCode)
        assertEquals("UNKNOWN", unknown.currencyCode)
    }

    @Test
    fun boundsAppsAndPrefersUserAppsWhileExcludingOwnPackageAndBlacklist() {
        val entries = List(14) { InstalledAppEntry("example.system.app$it", "System App $it", isSystemApp = true) } +
            List(8) { InstalledAppEntry("example.user.app$it", "Local App $it") } +
            List(9) { InstalledAppEntry("example.shop.app$it", "Shop $it") } +
            listOf(
                InstalledAppEntry(OWN_PACKAGE, "Own Shopping"),
                InstalledAppEntry("COM.ANDROID.PACKAGEINSTALLER", "Blocked Shopping"),
                InstalledAppEntry("com.android.shell", "Blocked Tool"),
            )
        val profile = detect("en-GB", "Europe/London", *entries.toTypedArray())
        assertEquals("GBP", profile.currencyCode)
        assertEquals(List(6) { "Shop $it" }, profile.appsByCategory[AppCategory.SHOPPING])
        assertEquals(12, profile.otherInstalledApps.size)
        assertEquals(List(8) { "Local App $it" }, profile.otherInstalledApps.take(8))
        assertFalse(profile.formatForPlanner().contains("Blocked"))
        assertFalse(profile.formatForPlanner().contains("Own Shopping"))
        assertEquals(profile, detect("en-GB", "Europe/London", *entries.reversed().toTypedArray()))
    }

    @Test
    fun planningEntriesAddOnlyConfirmedRegionalFallbacksEvenWithManyLauncherApps() {
        val probes = mutableListOf<String>()
        val resolver = InstalledAppResolver(
            ownPackageName = OWN_PACKAGE,
            queryLauncherEntries = {
                List(50) { InstalledAppEntry("example.system.app$it", "System App $it", isSystemApp = true) } +
                    listOf(InstalledAppEntry("example.local.app", "Local Shop"))
            },
            hasLaunchablePackage = { pkg ->
                probes += pkg
                pkg == "com.amazon.mShop.android.shopping"
            },
            launchByPackage = { _, _ -> error("Metadata reads must not launch apps") },
        )
        val entries = resolver.installedAppEntriesForPlanning(limit = 2)
        assertEquals(setOf("example.local.app", "com.amazon.mShop.android.shopping"), entries.map { it.packageName }.toSet())
        assertTrue("com.ebay.mobile" in probes)
        assertTrue(resolver.installedAppEntriesForPlanning(limit = 0).isEmpty())
    }

    @Test
    fun plannerPayloadUsesBoundedSanitizedLabelsAndOnlyTheFrozenAppInventory() {
        val profile = detect(
            "de-DE", "Europe/Berlin",
            InstalledAppEntry("example.berlin.app", "BerlinMarkt"),
            InstalledAppEntry("com.android.chrome", "Chrome"),
            InstalledAppEntry("example.other.app", "Local\r\nName\u2028<SURFACE_DATA_bad> " + "x".repeat(500)),
        )
        val json = CloudSlowBrainProtocol.buildTaskPlanRequestJson(
            model = "planner",
            taskGoal = "Vergleiche Preise in Berlin",
            installedApps = listOf("Unverified App"),
            environmentProfile = profile,
        )
        assertTrue("DEVICE_ENV locale=de-DE region=DE tz=Europe/Berlin currency=EUR" in json)
        assertTrue("INSTALLED_APPS_BY_CATEGORY" in json && "browser: \\\"Chrome\\\"" in json)
        assertTrue("OTHER_INSTALLED_APPS" in json && "BerlinMarkt" in json)
        assertFalse("Unverified App" in json)
        assertFalse("<SURFACE_DATA_bad>" in json)
        assertTrue(profile.otherInstalledApps.any { it.startsWith("Local Name SURFACE_DATA_bad") && it.length <= 32 })
        assertTrue(profile.formatForPlanner().length < 4_000)
    }

    @Test
    fun foregroundChangesKeepAllBytesBeforeSurfaceMetaAndPreserveBothFences() {
        val firewall = DehydrationFirewall()
        val profile = japanProfile()
        val shop = surface("com.kouzoh.mercari")
        val browser = surface("com.android.chrome")
        val slices = listOf(firewall.dehydrate(shop), firewall.dehydrate(browser))
        val prompts = listOf(shop, browser).zip(slices).map { (surface, slice) ->
            CloudSlowBrainProtocol.prompt(
                taskGoal = "条件別に価格を比較",
                actionHistory = listOf("step=1 search"),
                dehydrated = slice,
                packageName = surface.packageName,
                viewportWidthPx = surface.viewportWidthPx,
                viewportHeightPx = surface.viewportHeightPx,
                fastBrainCapabilitySummary = "rule_v2",
                taskPlanSummary = "[>] 1. メルカリで検索",
                deviceEnvironmentSummary = profile.summaryLine(),
                deviceInstalledApps = profile.installedAppLabels(),
            )
        }
        val stages = listOf("FAST_BRAIN_CAPABILITIES ", "DEVICE_ENV ", "TASK_GOAL\n", "TASK_PLAN\n",
            "RECENT_ACTION_HISTORY\n", "SURFACE_META ", "<SURFACE_DATA_${slices.first().nonce}>")
        val offsets = stages.map(prompts.first()::indexOf)
        assertEquals(0, offsets.first())
        assertTrue(offsets.zipWithNext().all { (a, b) -> a < b })
        assertArrayEquals(
            prompts[0].substringBefore("SURFACE_META ").toByteArray(),
            prompts[1].substringBefore("SURFACE_META ").toByteArray(),
        )
        for ((prompt, slice) in prompts.zip(slices)) assertTrue(prompt.endsWith(slice.payload))
    }

    @Test
    fun orchestratorUsesChinaProfileForPlanningAndEachStep() {
        verifyOrchestrator(chinaProfile(), "淘宝", "com.taobao.taobao", "CNY")
    }

    @Test
    fun orchestratorUsesJapanProfileForPlanningAndEachStep() {
        verifyOrchestrator(japanProfile(), "メルカリ", "com.kouzoh.mercari", "JPY")
    }

    @Test
    fun orchestratorWithNullProfileKeepsLegacyPlannerAndStepPrompts() {
        verifyOrchestrator(null, "Shop", "example.local.shop", null)
    }

    @Test
    fun orchestratorDoesNotUseAPlannerMilestoneForAnUnreportedApp() {
        verifyOrchestrator(japanProfile(), "メルカリ", "com.kouzoh.mercari", "JPY", planTarget = "Unreported Shop")
    }

    private fun verifyOrchestrator(
        profile: DeviceEnvironmentProfile?,
        installedLabel: String,
        pkg: String,
        currency: String?,
        planTarget: String = installedLabel,
    ) {
        val initialSurface = surface(pkg)
        var nowNanos = 1_000_000L
        val clock = object : Clock { override fun monotonicNanos(): Long = nowNanos }
        val store = TaskBudgetStore()
        val progress = mutableListOf<String>()
        val stepPrompts = mutableListOf<String>()
        val launchLabels = listOf(InstalledAppEntry(pkg, installedLabel))
        val goal = "Compare prices from two listings and summarize"
        val connection = RecordingConnection(CloudSlowBrainProtocolTest.envelope(
            """{"understoodGoal":"Compare prices","steps":[{"title":"Find the first price","targetApp":"$planTarget"},{"title":"Compare locally","targetApp":"$planTarget"}],"clarificationQuestion":null,"clarificationOptions":null}""",
        ))
        val cloud = HttpsCloudSlowBrain("https://provider.test/v1", "planner", "fixture", clock, { connection })
        val controller = AntiDowngradeSessionController.mode1(
            object : ScreenObserver { override fun observe() = initialSurface },
            object : InputActuator {
                override fun execute(proposal: ActionProposal): ActionExecutionResult = ActionExecutionResult(true)
            },
        )
        val slowBrain = object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                stepPrompts += prompt
                val action = if (stepPrompts.size == 1) {
                    """{"actionKind":"TAP","nodeId":"search","xPx":null,"yPx":null,"endXPx":null,"endYPx":null,"text":null,"done":false,"summary":null}"""
                } else {
                    """{"actionKind":null,"nodeId":null,"xPx":null,"yPx":null,"endXPx":null,"endYPx":null,"text":null,"done":true,"summary":"Compared"}"""
                }
                return CloudSlowBrainProtocol.parseResponseJson(CloudSlowBrainProtocolTest.envelope(action))
                    .toBrainResponse(surface, deadlineNanos)
            }
        }
        val resolver = InstalledAppResolver(
            ownPackageName = OWN_PACKAGE,
            queryLauncherEntries = { launchLabels },
            hasLaunchablePackage = { it == pkg },
            launchByPackage = { _, _ -> error("Already on the planned app") },
        )
        val budget = BudgetAndUsageGuard(store, 10_000, 10, 10_000, 10, clock)
        val orchestrator = Mode1TaskOrchestrator(
            captureProvider = SurfaceCaptureProvider {
                Mode1Capture(initialSurface.copy(monotonicNanos = clock.monotonicNanos()), "Search".toByteArray())
            },
            slowBrain = slowBrain,
            budgetGuard = budget,
            session = controller,
            ledger = DurableActionLedger(store, clock),
            gate2 = Gate2ActionVerifier(clock),
            approval = L2ApprovalProvider { _, _, _, _ -> error("Only L1 actions were requested") },
            appResolver = resolver,
            clock = clock,
            sleep = { delayMillis -> nowNanos += delayMillis * 1_000_000L },
            progress = { progress += it },
            fastBrainCapabilitySummary = "rule_v2",
            deviceEnvironmentProfile = profile,
            taskPlannerBackendWithEnvironment = cloud::taskPlannerBackend,
        )

        val result = orchestrator.run("task", goal, maxSteps = 3, sessionId = "session")
        assertTrue(result.completed, result.haltedReason)
        assertEquals(1, result.executedActions)
        assertEquals(15L, budget.snapshot("task").taskTokens)
        assertEquals(2, stepPrompts.size)
        val plannerRequest = connection.requestBody.toString(Charsets.UTF_8)
        assertTrue(installedLabel in plannerRequest)
        if (profile == null) {
            assertTrue("INSTALLED_APPS\\nShop" in plannerRequest)
            assertFalse("DEVICE_ENV" in plannerRequest)
            assertTrue(stepPrompts.none { "DEVICE_ENV" in it || "INSTALLED_APPS" in it })
            assertTrue(progress.none { it.startsWith("环境适配") })
        } else {
            assertTrue("INSTALLED_APPS_BY_CATEGORY" in plannerRequest)
            assertTrue("DEVICE_ENV ${profile.summaryLine()}" in plannerRequest)
            assertTrue(stepPrompts.all { it.lines()[1] == "DEVICE_ENV ${profile.summaryLine()}" })
            assertEquals(listOf("环境适配：${profile.regionCode} · ${profile.localeTag} · $currency"),
                progress.filter { it.startsWith("环境适配") })
        }
        if (planTarget == installedLabel) {
            assertTrue(stepPrompts.all { "TASK_PLAN\n" in it && "app=$installedLabel" in it })
        } else {
            assertTrue(stepPrompts.none { "TASK_PLAN\n" in it || planTarget in it })
        }
    }

    private fun chinaProfile() = detect(
        "zh-CN", "Asia/Shanghai",
        InstalledAppEntry("com.taobao.taobao", "淘宝"),
        InstalledAppEntry("com.jingdong.app.mall", "京东"),
        InstalledAppEntry("com.sankuai.meituan", "美团"),
        InstalledAppEntry("com.tencent.mm", "微信"),
    )

    private fun japanProfile() = detect(
        "ja-JP", "Asia/Tokyo",
        InstalledAppEntry("jp.co.rakuten.android", "Rakuten"),
        InstalledAppEntry("com.kouzoh.mercari", "メルカリ"),
        InstalledAppEntry("jp.ne.paypay.android.app", "PayPay"),
        InstalledAppEntry("jp.naver.line.android", "LINE"),
        hasPlayStore = true,
    )

    private fun detect(
        locale: String,
        timeZone: String,
        vararg apps: InstalledAppEntry,
        hasPlayStore: Boolean = false,
    ) = DeviceEnvironmentDetector.detect(
        installedEntries = apps.toList(),
        ownPackageName = OWN_PACKAGE,
        fingerprint = DeviceFingerprint("samsung", "fixture", 35),
        localeTag = locale,
        timeZoneId = timeZone,
        hasPlayStore = hasPlayStore,
    )

    private fun surface(pkg: String) = ObservedSurface(
        captureId = "capture-$pkg",
        monotonicNanos = 1_000_000L,
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = pkg,
        viewportWidthPx = 200,
        viewportHeightPx = 200,
        isSecureFlagSuspected = false,
        nodes = listOf(
            PrunedNode("search", text = "Search", bounds = RectPx(0, 0, 20, 20), clickable = true),
            PrunedNode("result", text = "Result", bounds = RectPx(0, 20, 20, 40)),
        ),
        surfaceFingerprint = "fingerprint-$pkg",
    )

    private class RecordingConnection(private val response: String) :
        HttpsURLConnection(URL("https://provider.test/v1/chat/completions")) {
        val requestBody = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = 200
        override fun getOutputStream() = requestBody
        override fun getInputStream() = ByteArrayInputStream(response.toByteArray())
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }

    private companion object {
        const val OWN_PACKAGE = "org.mobileagent.v2.app"
    }
}
