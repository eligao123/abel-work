package org.mobileagent.v2.app.fastbrain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.skill.SqliteSkillRegistryStore
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.skill.SkillContentHasher
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillGovernance
import org.mobileagent.v2.spi.skill.SkillLevel
import org.mobileagent.v2.spi.skill.SkillLifecycle
import org.mobileagent.v2.spi.skill.SkillOrigin
import org.mobileagent.v2.spi.skill.SkillSpec
import org.mobileagent.v2.spi.skill.SkillTrustState
import org.mobileagent.v2.spi.skill.Tier0Index
import org.mobileagent.v2.spi.skill.Tier1Body
import java.nio.file.Path

class SqliteFastBrainCatalogStoreTest {

    private fun sampleSnapshot(fp: DeviceFingerprint, appCount: Int = 2): DeviceCapabilitySnapshot =
        DeviceCapabilitySnapshot(
            fingerprint = fp,
            torchCameraId = "0",
            torchCapability = CapabilityProbeEntry("torch", CapabilityStatus.AVAILABLE, CapabilityTier.NATIVE_API, "cameraId=0"),
            cameraPreview = CapabilityProbeEntry("camera_preview", CapabilityStatus.AVAILABLE, CapabilityTier.NATIVE_API, targetPackage = "com.sec.android.app.camera"),
            recorderUi = CapabilityProbeEntry("recorder_ui", CapabilityStatus.AVAILABLE, CapabilityTier.NATIVE_API, targetPackage = "com.sec.android.app.voicenote"),
            dialerDraft = CapabilityProbeEntry("dialer_draft", CapabilityStatus.AVAILABLE, CapabilityTier.NATIVE_API),
            smsDraft = CapabilityProbeEntry("sms_draft", CapabilityStatus.AVAILABLE, CapabilityTier.NATIVE_API),
            calendarDraft = CapabilityProbeEntry("calendar_draft", CapabilityStatus.AVAILABLE, CapabilityTier.NATIVE_API),
            mapGeo = CapabilityProbeEntry("map_geo", CapabilityStatus.AVAILABLE, CapabilityTier.NATIVE_API),
            browserHttps = CapabilityProbeEntry("browser_https", CapabilityStatus.AVAILABLE, CapabilityTier.NATIVE_API),
            qrScanner = CapabilityProbeEntry("qr_scanner", CapabilityStatus.DEGRADED, CapabilityTier.NATIVE_API),
            audioControl = CapabilityProbeEntry("audio_control", CapabilityStatus.AVAILABLE, CapabilityTier.NATIVE_API),
            batteryStatus = CapabilityProbeEntry("battery_status", CapabilityStatus.AVAILABLE, CapabilityTier.NATIVE_API),
            storageMemoryStatus = CapabilityProbeEntry("storage_memory_status", CapabilityStatus.AVAILABLE, CapabilityTier.NATIVE_API),
            thermalStatus = CapabilityProbeEntry("thermal_status", CapabilityStatus.AVAILABLE, CapabilityTier.NATIVE_API),
            globalActions = GlobalActionCapabilities.forSdk(fp.sdkInt),
            oemProfile = OemCheckupProfile.forManufacturer(fp.manufacturer, fp.sdkInt),
            scannedAtEpochMs = 10_000L,
            appCount = appCount,
        )

    @Test
    fun persistsBothTablesAcrossReopenSupportsNormalizedAliasLookupAndIncrementalUpdates(
        @TempDir tempDir: Path,
    ) {
        val dbPath = tempDir.resolve("fastbrain.sqlite").toString()
        val fp = DeviceFingerprint(brand = "samsung", model = "SM-S9210", sdkInt = 34, manufacturer = "samsung")

        JdbcSqliteStore.open(dbPath).use { db ->
            val store = SqliteFastBrainCatalogStore(db)
            assertEquals(SqliteFastBrainCatalogStore.ALL_TABLES, store.listFastBrainTableNames())

            store.replaceAllApps(
                fp,
                listOf(
                    LocalAppEntry(
                        packageName = "com.sankuai.meituan",
                        displayName = "美团",
                        normalizedAliases = listOf("美团", "meituan"),
                        launchActivity = "com.sankuai.meituan.Main",
                        updatedAtEpochMs = 1_000L,
                    ),
                    LocalAppEntry(
                        packageName = "com.lucky.luckyclient",
                        displayName = "Luckin-Coffee 瑞幸",
                        normalizedAliases = listOf("luckincoffee", "瑞幸咖啡", "瑞幸"),
                        updatedAtEpochMs = 1_000L,
                    ),
                ),
            )
            store.saveCapabilitySnapshot(sampleSnapshot(fp, appCount = 2))
        }

        // Reopen with fresh connection to verify full durability, alias search, and incremental upsert/delete
        JdbcSqliteStore.open(dbPath).use { db ->
            val store = SqliteFastBrainCatalogStore(db)
            assertEquals(fp.canonicalKey, store.storedFingerprintKey())
            assertEquals(2, store.countApps())

            // Exact package lookup, alias lookup, case/punctuation/whitespace-insensitive lookup
            assertEquals("com.sankuai.meituan", store.findAppsByQuery("com.sankuai.meituan").single().packageName)
            assertEquals("com.sankuai.meituan", store.findAppsByQuery("MeiTuan").single().packageName)
            assertEquals("com.lucky.luckyclient", store.findAppsByQuery("Luckin Coffee").single().packageName)
            assertEquals("com.lucky.luckyclient", store.findAppsByQuery("瑞幸咖啡").single().packageName)

            val loadedSnap = store.loadCapabilitySnapshot()
            assertNotNull(loadedSnap)
            assertEquals("0", loadedSnap?.torchCameraId)
            assertEquals(OemVendor.SAMSUNG, loadedSnap?.oemProfile?.vendor)
            assertEquals(GlobalActionCapabilities.forSdk(34), loadedSnap?.globalActions)

            // Incremental upsert & delete of single packages
            store.upsertApp(
                fp,
                LocalAppEntry(
                    packageName = "com.jingdong.app.mall",
                    displayName = "京东",
                    normalizedAliases = listOf("京东", "jd"),
                    updatedAtEpochMs = 2_000L,
                ),
            )
            assertEquals(3, store.countApps())
            assertEquals("com.jingdong.app.mall", store.findAppsByQuery("JD").single().packageName)

            assertTrue(store.deleteApp("com.lucky.luckyclient"))
            assertFalse(store.deleteApp("com.lucky.luckyclient"))
            assertNull(store.getAppByPackage("com.lucky.luckyclient"))
            assertEquals(2, store.countApps())
        }
    }

    @Test
    fun resetsOnlyFastBrainTablesOnDeviceFingerprintChangeWithoutTouchingLockedSkills(
        @TempDir tempDir: Path,
    ) {
        val dbPath = tempDir.resolve("fastbrain_decoupled.sqlite").toString()
        val oldFp = DeviceFingerprint("samsung", "SM-S9210", sdkInt = 34, manufacturer = "samsung")
        val upgradedOsFp = DeviceFingerprint("samsung", "SM-S9210", sdkInt = 35, manufacturer = "samsung")

        JdbcSqliteStore.open(dbPath).use { db ->
            val skillStore = SqliteSkillRegistryStore(db)
            val lockedSkillRaw = SkillSpec(
                tier0 = Tier0Index(
                    skillId = "user.locked_workflow",
                    title = "用户锁定技能",
                    domain = SkillDomain.WORKSTATION,
                    level = SkillLevel.L1_PREFERENCE,
                    summary = "绝不能被快脑初始化或换机重建影响",
                ),
                tier1 = Tier1Body(instructions = "保持用户锁定内容原样不动"),
                governance = SkillGovernance(
                    origin = SkillOrigin.USER_AUTHORED,
                    trustState = SkillTrustState.TRUSTED,
                    lifecycle = SkillLifecycle.ACTIVE,
                    locked = true,
                    version = 1,
                ),
            )
            val lockedSkill = lockedSkillRaw.copy(
                governance = lockedSkillRaw.governance.copy(
                    contentSha256 = SkillContentHasher.hashSkillSpec(lockedSkillRaw),
                ),
            )
            skillStore.putSkill(lockedSkill)

            val catalogStore = SqliteFastBrainCatalogStore(db)
            catalogStore.replaceAllApps(
                oldFp,
                listOf(
                    LocalAppEntry("com.sankuai.meituan", "美团", listOf("美团", "meituan")),
                    LocalAppEntry("com.taobao.taobao", "淘宝", listOf("淘宝", "taobao")),
                ),
            )
            catalogStore.saveCapabilitySnapshot(sampleSnapshot(oldFp, appCount = 2))

            // Same fingerprint -> no reset
            assertFalse(catalogStore.ensureFingerprintOrReset(oldFp))
            assertEquals(2, catalogStore.countApps())

            // OS upgrade / device switch -> wipes ONLY local_app_catalog & local_device_capabilities
            assertTrue(catalogStore.ensureFingerprintOrReset(upgradedOsFp))
            assertEquals(0, catalogStore.countApps())
            assertNull(catalogStore.loadCapabilitySnapshot())

            // Skills table (and locked skill) must remain 100% untouched; zero apps ever written into skills!
            val skills = skillStore.listSkills()
            assertEquals(1, skills.size)
            assertEquals("user.locked_workflow", skills.single().skillId)
            assertTrue(skills.single().governance.locked)
        }
    }
}
