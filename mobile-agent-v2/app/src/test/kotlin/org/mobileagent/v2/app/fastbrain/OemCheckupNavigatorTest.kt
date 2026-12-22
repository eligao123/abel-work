package org.mobileagent.v2.app.fastbrain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Pure-JVM tests for [OemCheckupNavigator] (zero `.so` loaded). */
class OemCheckupNavigatorTest {

    @Test
    fun buildsTailoredChecklistsForAllSixVendorFamiliesAndFormatsFastBrainStatus() {
        val pkg = "org.mobileagent.v2.app"
        val cases = listOf(
            Triple("samsung", OemVendor.SAMSUNG, "三星"),
            Triple("Xiaomi", OemVendor.XIAOMI, "小米"),
            Triple("OPPO", OemVendor.OPPO, "ColorOS"),
            Triple("vivo", OemVendor.VIVO, "vivo"),
            Triple("HONOR", OemVendor.HONOR, "荣耀"),
            Triple("Google", OemVendor.GENERIC, "通用 Android"),
        )

        for ((manufacturer, expectedVendor, expectedKeyword) in cases) {
            val profile = OemCheckupProfile.forManufacturer(manufacturer, sdkInt = 34)
            assertEquals(expectedVendor, profile.vendor)

            val items = OemCheckupNavigator.buildChecklist(profile, pkg)
            assertEquals(4, items.size, "Checklist must have 4 sections for $manufacturer")
            assertEquals(
                listOf(
                    OemCheckupItemKind.ACCESSIBILITY,
                    OemCheckupItemKind.BATTERY_WHITELIST,
                    OemCheckupItemKind.AUTOSTART_OR_KEEP_ALIVE,
                    OemCheckupItemKind.PHANTOM_PROCESS_OR_SYSTEM,
                ),
                items.map { it.kind },
            )
            assertTrue(
                items.any { it.title.contains(expectedKeyword) || it.detail.contains(expectedKeyword) },
                "Expected vendor keyword '$expectedKeyword' for $manufacturer",
            )
            // Every item MUST end with ACTION_APPLICATION_DETAILS_SETTINGS as safe fallback!
            for (item in items) {
                val last = item.intentChain.last()
                assertEquals(OemCheckupNavigator.ACTION_APPLICATION_DETAILS_SETTINGS, last.action)
                assertEquals("package:$pkg", last.dataUri)
            }
            // Non-generic OEMs include vendor-specific activity candidates before standard fallbacks
            val keepAliveItem = items.first { it.kind == OemCheckupItemKind.AUTOSTART_OR_KEEP_ALIVE }
            if (expectedVendor == OemVendor.GENERIC) {
                assertFalse(keepAliveItem.intentChain.any { it.isVendorSpecific })
            } else {
                assertTrue(keepAliveItem.intentChain.first().isVendorSpecific, "Expected vendor intent first for $manufacturer")
            }
        }

        // Verify pure-Kotlin status formatter for null and populated DeviceCapabilitySnapshot
        val uninitialized = OemCheckupNavigator.formatFastBrainStatusSummary(
            snapshot = null,
            indexedAppCount = 0,
            tier0SummaryLine = "本机快脑初始化中：已缓存 0 个应用直启",
        )
        assertTrue(uninitialized.contains("初始化中"))
        assertTrue(uninitialized.contains("Tier 0 摘要"))

        val profile = OemCheckupProfile.forManufacturer("Xiaomi", sdkInt = 28)
        val availableProbe = CapabilityProbeEntry("p1", CapabilityStatus.AVAILABLE, CapabilityTier.NATIVE_API)
        val degradedProbe = CapabilityProbeEntry("p2", CapabilityStatus.DEGRADED, CapabilityTier.ACCESSIBILITY_GLOBAL)
        val unavailableProbe = CapabilityProbeEntry("p3", CapabilityStatus.UNAVAILABLE, CapabilityTier.UNAVAILABLE)
        val snapshot = DeviceCapabilitySnapshot(
            fingerprint = DeviceFingerprint("Xiaomi", "MI 9", sdkInt = 28, manufacturer = "Xiaomi"),
            torchCameraId = null,
            torchCapability = degradedProbe,
            cameraPreview = availableProbe,
            recorderUi = availableProbe,
            dialerDraft = availableProbe,
            smsDraft = availableProbe,
            calendarDraft = availableProbe,
            mapGeo = availableProbe,
            browserHttps = availableProbe,
            qrScanner = degradedProbe,
            audioControl = availableProbe,
            batteryStatus = availableProbe,
            storageMemoryStatus = availableProbe,
            thermalStatus = unavailableProbe,
            globalActions = GlobalActionCapabilities.forSdk(28),
            oemProfile = profile,
            scannedAtEpochMs = 12_345L,
            appCount = 42,
            targetSdkLimitedVisibility = true,
        )
        val formatted = OemCheckupNavigator.formatFastBrainStatusSummary(
            snapshot = snapshot,
            indexedAppCount = 42,
            tier0SummaryLine = "本机快脑已就绪：42 个应用直启 + 手电筒(快捷面板)",
        )
        assertTrue(formatted.contains("Xiaomi MI 9 · API 28"))
        assertTrue(formatted.contains("已索引应用：42 个"))
        assertTrue(formatted.contains("可用 10 项 · 降级 2 项 · 不可用 1 项"))
        assertTrue(formatted.contains("Tier 0 摘要：本机快脑已就绪：42 个应用直启 + 手电筒(快捷面板)"))
    }

    @Test
    fun fallsBackSafelyToAppDetailsWithoutThrowingWhenVendorIntentsAreUnresolvable() {
        val pkg = "org.mobileagent.v2.app"
        val xiaomiProfile = OemCheckupProfile.forManufacturer("Xiaomi", sdkInt = 34)
        val keepAliveItem = OemCheckupNavigator.buildChecklist(xiaomiProfile, pkg)
            .first { it.kind == OemCheckupItemKind.AUTOSTART_OR_KEEP_ALIVE }

        // Case 1: Vendor intent throws SecurityException/ActivityNotFound-style failure, battery setting fails,
        //         final fallback ACTION_APPLICATION_DETAILS_SETTINGS succeeds without throwing!
        val attempted = mutableListOf<SettingsIntentSpec>()
        val fallbackOutcome = OemCheckupNavigator.navigateSafely(keepAliveItem, pkg) { spec ->
            attempted += spec
            when {
                spec.isVendorSpecific -> throw SecurityException("Permission Denial on OEM ROM")
                spec.action == OemCheckupNavigator.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS -> false
                spec.action == OemCheckupNavigator.ACTION_APPLICATION_DETAILS_SETTINGS -> true
                else -> false
            }
        }

        assertTrue(fallbackOutcome.launched)
        assertTrue(fallbackOutcome.fellBackToAppDetails)
        assertEquals(OemCheckupNavigator.ACTION_APPLICATION_DETAILS_SETTINGS, fallbackOutcome.usedSpec?.action)
        assertEquals("package:$pkg", fallbackOutcome.usedSpec?.dataUri)
        assertEquals(3, fallbackOutcome.attemptedCount)
        assertTrue(attempted.first().isVendorSpecific)
        assertTrue(fallbackOutcome.detail.contains("安全降级"))

        // Case 2: Vendor intent resolves directly -> stops at attempt 1, no fallback needed
        val directOutcome = OemCheckupNavigator.navigateSafely(keepAliveItem, pkg) { spec ->
            spec.isVendorSpecific
        }
        assertTrue(directOutcome.launched)
        assertFalse(directOutcome.fellBackToAppDetails)
        assertEquals(1, directOutcome.attemptedCount)
        assertTrue(directOutcome.usedSpec?.isVendorSpecific == true)

        // Case 3: Even if every intent fails, never throws and returns structured failure
        val allFailed = OemCheckupNavigator.navigateSafely(keepAliveItem, pkg) { _ ->
            throw IllegalStateException("No Settings activity")
        }
        assertFalse(allFailed.launched)
        assertNull(allFailed.usedSpec)
        assertFalse(allFailed.fellBackToAppDetails)
        assertEquals(3, allFailed.attemptedCount)
    }

    @Test
    fun samsungBatteryWhitelistAndKeepAliveSpecsIncludeS24VerifiedTargets() {
        val pkg = "com.termux"
        val profile = OemCheckupProfile.forManufacturer("samsung", sdkInt = 34)

        val oneTapSpec = OemCheckupNavigator.requestIgnoreBatteryOptimizationsSpec(pkg)
        assertEquals(OemCheckupNavigator.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, oneTapSpec.action)
        assertEquals("package:$pkg", oneTapSpec.dataUri)

        val batteryItem = OemCheckupNavigator.batteryWhitelistItem(profile, pkg)
        assertEquals(OemCheckupItemKind.BATTERY_WHITELIST, batteryItem.kind)
        assertEquals(OemCheckupNavigator.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, batteryItem.intentChain.first().action)
        assertTrue(
            batteryItem.intentChain.any {
                it.componentPackage == "com.samsung.android.lool" &&
                    it.componentClass?.contains("AppPowerManagementActivity") == true
            },
        )

        val keepAliveItem = OemCheckupNavigator.buildChecklist(profile, pkg)
            .first { it.kind == OemCheckupItemKind.AUTOSTART_OR_KEEP_ALIVE }
        assertTrue(keepAliveItem.intentChain.any { it.componentClass == "com.samsung.android.sm.battery.ui.setting.AppPowerManagementActivity" })
        assertTrue(keepAliveItem.intentChain.any { it.componentClass == "com.samsung.android.sm.score.ui.ScoreBoardActivity" })
    }
}
