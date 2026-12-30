package org.mobileagent.v2.app.fastbrain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.chat.tool.ChatToolCall
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionContext
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionResult
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.cognitive.CognitivePruningFlags
import org.mobileagent.v2.app.cognitive.ProgressiveSkillTools
import org.mobileagent.v2.app.variant.DefaultVariantSessionController
import org.mobileagent.v2.app.variant.MarsVariantOrchestrator
import org.mobileagent.v2.app.variant.RuntimeCapabilitySnapshot
import org.mobileagent.v2.app.variant.VariantCapabilityProvider
import org.mobileagent.v2.app.variant.VariantToolPolicy

class PhoneCapabilityToolsTest {
    @Test
    fun catalogHasUniqueIdsSafeActionsAndValidFallbacks() {
        val catalog = PhoneCapabilityCatalog.CATALOG
        assertTrue(catalog.size >= 30)
        assertEquals(catalog.size, catalog.map { it.id }.toSet().size)
        val forbidden = listOf("CALL", "DELETE", "MASTER_CLEAR", "UNINSTALL", "FACTORY_RESET")
        for (spec in catalog) {
            for (bad in forbidden) {
                assertFalse(spec.action.contains(bad), "forbidden action ${spec.action} in ${spec.id}")
            }
            spec.fallbackId?.let { fb ->
                assertTrue(PhoneCapabilityCatalog.findById(fb) != null, "missing fallback $fb for ${spec.id}")
            }
        }
    }

    @Test
    fun searchMapsNaturalChineseQueriesAndReportsFallbackHonesty() {
        val probe = object : PhoneCapabilityProbe {
            override fun isSupported(spec: PhoneCapabilitySpec): Boolean =
                spec.id != "nfc_settings"
            override fun installedApps(): List<InstalledAppSummary> = listOf(
                InstalledAppSummary("美团", "com.sankuai.meituan"),
                InstalledAppSummary("时钟", "com.android.deskclock"),
            )
        }

        val nfc = PhoneCapabilityCatalog.search("门禁卡", null, probe, elderCare = false)
        val nfcMatch = nfc.matches.first { it.spec.id == "nfc_settings" }
        assertFalse(nfcMatch.supportedOnDevice)
        assertTrue(nfcMatch.effectiveSupported)
        assertEquals("wireless_settings", nfcMatch.fallbackIdUsed)

        assertTrue(PhoneCapabilityCatalog.search("后台省电", null, probe, elderCare = false).matches.any { it.spec.id == "battery_optimization_settings" })
        assertTrue(PhoneCapabilityCatalog.search("字太小", null, probe, elderCare = false).matches.any { it.spec.id == "display_settings" })
        assertTrue(PhoneCapabilityCatalog.search("投屏", null, probe, elderCare = false).matches.any { it.spec.id == "cast_settings" })
        assertTrue(PhoneCapabilityCatalog.search("闹钟", null, probe, elderCare = false).matches.any { it.spec.id == "open_alarm" })
        assertEquals("com.sankuai.meituan", PhoneCapabilityCatalog.search("美团", null, probe, elderCare = false).matchedApps.single().packageName)
    }

    @Test
    fun chatToolsEnforceAllowlistEstopElderCareAndDiscoverRouting() {
        val bus = EmergencyStopBus()
        var elderCare = false
        val opened = mutableListOf<String>()
        val probe = object : PhoneCapabilityProbe {
            override fun isSupported(spec: PhoneCapabilitySpec): Boolean = true
            override fun installedApps(): List<InstalledAppSummary> = listOf(InstalledAppSummary("相机", "com.android.camera"))
        }
        val launcher = object : PhoneCapabilityLauncher {
            override fun openCapability(spec: PhoneCapabilitySpec, query: String?): PhoneCapabilityLaunchResult {
                opened += "${spec.id}:${query.orEmpty()}"
                return PhoneCapabilityLaunchResult(true, spec.id, false, "opened ${spec.id}")
            }
            override fun openInstalledApp(packageName: String): PhoneCapabilityLaunchResult {
                opened += "app:$packageName"
                return PhoneCapabilityLaunchResult(true, packageName, false, "opened $packageName")
            }
        }
        val registry = ChatToolRegistry()
        PhoneCapabilityChatTools.registerAll(registry, probe, launcher, bus) { elderCare }
        val ctx = ChatToolExecutionContext("s1")

        // Unknown capability rejected
        val phoneTools = VariantToolPolicy.PHONE_CAPABILITY_TOOLS
        val unknown = registry.execute(
            ChatToolCall("t1", PhoneCapabilityChatTools.TOOL_OPEN, """{"capability_id":"android.intent.action.CALL"}"""),
            phoneTools,
            ctx,
        ) as ChatToolExecutionResult.Immediate
        assertEquals("invalid_arguments", unknown.status)

        // Elder care blocks developer_settings but still permits display_settings
        elderCare = true
        val devBlocked = registry.execute(
            ChatToolCall("t2", PhoneCapabilityChatTools.TOOL_OPEN, """{"capability_id":"developer_settings"}"""),
            phoneTools,
            ctx,
        ) as ChatToolExecutionResult.Immediate
        assertEquals("blocked_elder_care", devBlocked.status)
        val displayOk = registry.execute(
            ChatToolCall("t3", PhoneCapabilityChatTools.TOOL_OPEN, """{"capability_id":"display_settings"}"""),
            phoneTools,
            ctx,
        ) as ChatToolExecutionResult.Immediate
        assertEquals("ok", displayOk.status)
        elderCare = false

        // E-Stop blocks all opens (registry availability gate fails closed)
        bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        val estop = registry.execute(
            ChatToolCall("t4", PhoneCapabilityChatTools.TOOL_OPEN, """{"capability_id":"wifi_settings"}"""),
            phoneTools,
            ctx,
        ) as ChatToolExecutionResult.Immediate
        assertTrue(estop.status in setOf("tool_unavailable", "blocked_estop"), "status=${estop.status}")
        bus.reset()

        // discover_tools CN routing unlocks both tools
        val capabilityProvider = VariantCapabilityProvider {
            RuntimeCapabilitySnapshot(false, false, registry.registeredToolNames())
        }
        val flagsProvider = {
            CognitivePruningFlags(elderCare = false, developerToolsEnabled = false, priceComparisonEnabled = true)
        }
        val controller = DefaultVariantSessionController(
            orchestrator = MarsVariantOrchestrator(capabilityProvider = capabilityProvider),
            store = null,
            capabilityProvider = capabilityProvider,
            cognitiveFlagsProvider = flagsProvider,
            cognitiveCandidateProvider = null,
        )
        ProgressiveSkillTools.registerAll(
            registry = registry,
            variantSessionController = controller,
            capabilityProvider = capabilityProvider,
            flagsProvider = flagsProvider,
            variantCandidatesProvider = null,
            memoryProvider = { _, _ -> null },
            emergencyStopBus = bus,
            nowMsProvider = { 1_000L },
        )
        val discovered = registry.execute(
            ChatToolCall("d1", VariantToolPolicy.TOOL_DISCOVER_TOOLS, """{"query":"手机 NFC 在哪开"}"""),
            ProgressiveSkillTools.META_TOOL_NAMES,
            ctx,
        ) as ChatToolExecutionResult.Immediate
        assertEquals("ok", discovered.status)
        assertTrue(VariantToolPolicy.TOOL_PHONE_CAPABILITY_DISCOVER in discovered.unlockedTools)
        assertTrue(VariantToolPolicy.TOOL_PHONE_CAPABILITY_OPEN in discovered.unlockedTools)
    }
}
