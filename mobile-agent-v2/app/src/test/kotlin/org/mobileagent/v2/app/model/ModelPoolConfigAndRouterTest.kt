package org.mobileagent.v2.app.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.variant.ModelRoleSlot
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.Path
import javax.crypto.KeyGenerator

class ModelPoolConfigAndRouterTest {

    @TempDir
    lateinit var tempDir: Path

    private val aesKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun legacySingleKeyAutoMigratesToDefaultPrimaryAndUnconfiguredSlotsFallback() {
        val file = tempDir.resolve("pool-migration")
        val store = encryptedStore(file)
        val legacyKey = "sk-legacy-primary-secret-123456"
        store.save(
            EncryptedConfigStore.CloudSettings(
                baseUrl = "https://primary.example.test/v1",
                model = "gpt-4o-mini",
                cascadeModel = "gpt-4o-mini",
            ),
            newApiKey = legacyKey,
        )

        val migratedPool = encryptedStore(file).loadModelPool()
        assertEquals(1, migratedPool.profiles.size)
        val primary = migratedPool.defaultPrimaryProfile()!!
        assertEquals(ModelPoolProfile.DEFAULT_PROFILE_ID, primary.profileId)
        assertEquals("https://primary.example.test/v1", primary.baseUrl)
        assertEquals("gpt-4o-mini", primary.model)
        assertEquals(legacyKey, primary.apiKey)
        assertTrue(primary.maskedApiKey().contains("3456"))
        assertFalse(primary.toString().contains(legacyKey))

        // Every unconfigured slot falls back automatically to default-primary.
        for (slot in ModelRoleSlot.entries) {
            assertEquals(listOf(primary), migratedPool.effectiveSlotProfiles(slot))
            assertEquals("默认主档案（自动回退）", ModelPoolSettingsPolicy.formatSlotBindingSummary(migratedPool, slot))
        }
    }

    @Test
    fun multiKeyPoolPersistsEncryptedAndPreservesBackupKeysAcrossMetadataEdits() {
        val file = tempDir.resolve("pool-multi")
        val store = encryptedStore(file)
        val primaryKey = "sk-primary-secret-0001"
        val backupKey = "sk-backup-fast-router-9999"
        store.save(EncryptedConfigStore.CloudSettings(baseUrl = "https://main.example.test/v1", model = "main-chat"), primaryKey)

        val current = store.loadModelPool()
        val fastBackup = ModelPoolProfile(
            profileId = "fast-backup",
            displayName = "极速备用",
            baseUrl = "https://fast.example.test/v1",
            model = "fast-mini",
            apiKey = backupKey,
            supportsTools = false,
            supportsVision = false,
            timeoutSeconds = 10,
            enabled = true,
        )
        val saved = store.saveModelPool(
            current.copy(
                profiles = current.profiles + fastBackup,
                slotBindings = mapOf(ModelRoleSlot.FAST_ROUTER to listOf("fast-backup", ModelPoolProfile.DEFAULT_PROFILE_ID)),
            ),
        )

        val rawFile = Files.readAllBytes(file).decodeToString()
        assertFalse(rawFile.contains(primaryKey))
        assertFalse(rawFile.contains(backupKey))
        assertFalse(saved.toString().contains(backupKey))
        assertFalse(ModelPoolSettingsPolicy.formatProfileSummary(fastBackup).contains(backupKey))

        // Re-save metadata with apiKey = null -> preserves existing backup key when baseUrl matches.
        val updatedMeta = fastBackup.copy(apiKey = null, timeoutSeconds = 12)
        val reloaded = encryptedStore(file).saveModelPool(
            saved.copy(profiles = saved.profiles.map { if (it.profileId == "fast-backup") updatedMeta else it }),
        )
        assertEquals(backupKey, reloaded.profileById("fast-backup")?.apiKey)
        assertEquals(12, reloaded.profileById("fast-backup")?.timeoutSeconds)
        assertEquals(
            listOf("fast-backup", ModelPoolProfile.DEFAULT_PROFILE_ID),
            reloaded.effectiveSlotProfiles(ModelRoleSlot.FAST_ROUTER).map { it.profileId },
        )
        // Unbound slot still falls back to default-primary.
        assertEquals(
            listOf(ModelPoolProfile.DEFAULT_PROFILE_ID),
            reloaded.effectiveSlotProfiles(ModelRoleSlot.LONG_WRITING).map { it.profileId },
        )
    }

    @Test
    fun fastRouterSlotIsPreferredAndUnboundSlotFallsBackToDefaultPrimary() {
        val fast = ModelPoolProfile("fast-one", "极速档案", "https://fast.example.test/v1", "fast-model", "fixture-fast-key")
        val primary = ModelPoolProfile(ModelPoolProfile.DEFAULT_PROFILE_ID, "默认档案", "https://primary.example.test/v1", "primary-model", "fixture-primary-key")
        val pool = ModelPoolConfig(
            profiles = listOf(primary, fast),
            slotBindings = mapOf(ModelRoleSlot.FAST_ROUTER to listOf("fast-one")),
        )
        val router = ModelPoolRouter()
        val preferred = router.execute(pool, ModelRoleSlot.FAST_ROUTER) { it.profileId }.value
        val fallback = router.execute(pool.copy(slotBindings = emptyMap()), ModelRoleSlot.FAST_ROUTER) { it.profileId }.value
        assertEquals("fast-one", preferred)
        assertEquals(ModelPoolProfile.DEFAULT_PROFILE_ID, fallback)
    }

    @Test
    fun routerCoolsDownOn4295xxTimeoutAndAuthAndFailsOverWithoutSecretLeaks() {
        var nowMs = 1_000L
        val router = ModelPoolRouter(
            nowMs = { nowMs },
            rateLimitCooldownMs = 45_000L,
            serverErrorCooldownMs = 45_000L,
            networkTimeoutCooldownMs = 30_000L,
            authCooldownMs = 300_000L,
        )
        val keyA = "sk-secret-key-alpha-1111"
        val keyB = "sk-secret-key-beta-2222"
        val keyC = "sk-secret-key-gamma-3333"
        val profA = ModelPoolProfile("prof-a", "主A", "https://a.example.test/v1", "m-a", keyA, supportsTools = true)
        val profB = ModelPoolProfile("prof-b", "备B", "https://b.example.test/v1", "m-b", keyB, supportsTools = false)
        val profC = ModelPoolProfile("prof-c", "备C", "https://c.example.test/v1", "m-c", keyC, supportsTools = true)
        val pool = ModelPoolConfig(
            profiles = listOf(profA, profB, profC),
            slotBindings = mapOf(ModelRoleSlot.TOOL_RELIABLE to listOf("prof-a", "prof-b", "prof-c")),
        )

        MarsDiagLog.clearBufferForTesting()
        // When requiresTools = true, profB is skipped; profA throws 429 -> automatic failover to profC.
        val tried = mutableListOf<String>()
        val result = router.execute(pool, ModelRoleSlot.TOOL_RELIABLE, requiresTools = true) { p ->
            tried += p.profileId
            if (p.profileId == "prof-a") {
                throw IllegalStateException("cloud request failed with HTTP 429 Authorization: Bearer $keyA")
            }
            "ok-from-${p.profileId}"
        }
        assertEquals("ok-from-prof-c", result.value)
        assertEquals("prof-c", result.profile.profileId)
        assertEquals(listOf("prof-a", "prof-c"), tried)
        assertTrue(router.isInCooldown("prof-a"))
        assertEquals(45_000L, router.cooldownRemainingMs("prof-a"))

        // Subsequent call skips cooled-down profA immediately.
        val secondTried = mutableListOf<String>()
        router.execute(pool, ModelRoleSlot.TOOL_RELIABLE, requiresTools = true) { p ->
            secondTried += p.profileId
            "ok"
        }
        assertEquals(listOf("prof-c"), secondTried)

        // Advance past 45s cooldown -> profA recovers; test 5xx -> timeout -> 401 cooldowns.
        nowMs += 46_000L
        assertFalse(router.isInCooldown("prof-a"))

        router.recordFailure("prof-a", ModelRoleSlot.TOOL_RELIABLE, IllegalStateException("cloud request failed with HTTP 503"))
        assertEquals(45_000L, router.cooldownRemainingMs("prof-a"))

        router.recordFailure("prof-b", ModelRoleSlot.FAST_ROUTER, SocketTimeoutException("timeout"))
        assertEquals(30_000L, router.cooldownRemainingMs("prof-b"))

        router.recordFailure("prof-c", ModelRoleSlot.TOOL_RELIABLE, IllegalStateException("cloud request failed with HTTP 401"))
        assertEquals(300_000L, router.cooldownRemainingMs("prof-c"))

        val exhausted = assertThrows(ModelPoolExhaustedException::class.java) {
            router.execute(pool, ModelRoleSlot.TOOL_RELIABLE, requiresTools = true) { "unreachable" }
        }
        assertTrue(exhausted.message!!.contains("冷却期"))

        // Verify network unreachable trips 30s cooldown too.
        nowMs += 301_000L
        val netResult = router.execute(pool, ModelRoleSlot.TOOL_RELIABLE, requiresTools = true) { p ->
            if (p.profileId == "prof-a") throw UnknownHostException("unreachable")
            "ok-net"
        }
        assertEquals("ok-net", netResult.value)
        assertEquals(30_000L, router.cooldownRemainingMs("prof-a"))

        // Zero secrets in logs or exception messages.
        val allLogs = MarsDiagLog.recentEntries().joinToString("\n") { it.message }
        for (secret in listOf(keyA, keyB, keyC, "Authorization: Bearer")) {
            assertFalse(allLogs.contains(secret))
            assertFalse(exhausted.message!!.contains(secret))
        }
    }

    @Test
    fun protocolErrors400And422DoNotTripCooldownOrFailOver() {
        val router = ModelPoolRouter()
        val profA = ModelPoolProfile("prof-a", "主A", "https://a.example.test/v1", "m-a", "sk-alpha-123456")
        val profB = ModelPoolProfile("prof-b", "备B", "https://b.example.test/v1", "m-b", "sk-beta-123456")
        val pool = ModelPoolConfig(
            profiles = listOf(profA, profB),
            slotBindings = mapOf(ModelRoleSlot.DEFAULT_CHAT to listOf("prof-a", "prof-b")),
        )
        val tried = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            router.execute(pool, ModelRoleSlot.DEFAULT_CHAT) { p ->
                tried += p.profileId
                throw IllegalStateException("cloud request failed with HTTP 422")
            }
        }
        assertEquals(listOf("prof-a"), tried)
        assertFalse(router.isInCooldown("prof-a"))
    }

    @Test
    fun singleProfileAuthOrServerErrorNeverHardLocksManualRetry() {
        var nowMs = 1_000L
        val router = ModelPoolRouter(
            nowMs = { nowMs },
            serverErrorCooldownMs = 45_000L,
            authCooldownMs = 300_000L,
        )
        val primary = ModelPoolProfile(
            ModelPoolProfile.DEFAULT_PROFILE_ID,
            "默认档案",
            "https://primary.example.test/v1",
            "primary-model",
            "sk-single-profile-key-1111",
        )
        val pool = ModelPoolConfig(profiles = listOf(primary))

        // 401 records a cooldown for diagnostics/backups, but the single-profile user can retry immediately.
        assertThrows(IllegalStateException::class.java) {
            router.execute(pool, ModelRoleSlot.DEFAULT_CHAT) {
                throw IllegalStateException("cloud request failed with HTTP 401")
            }
        }
        assertTrue(router.isInCooldown(primary.profileId, nowMs))
        val recoveredAfterAuth = router.execute(pool, ModelRoleSlot.DEFAULT_CHAT) { "ok-after-401" }
        assertEquals("ok-after-401", recoveredAfterAuth.value)
        assertEquals(primary.profileId, recoveredAfterAuth.profile.profileId)
        assertFalse(router.isInCooldown(primary.profileId, nowMs))

        // Same for a 5xx failure within the cooldown window.
        nowMs += 2_000L
        assertThrows(IllegalStateException::class.java) {
            router.execute(pool, ModelRoleSlot.DEFAULT_CHAT) {
                throw IllegalStateException("cloud request failed with HTTP 502")
            }
        }
        assertTrue(router.isInCooldown(primary.profileId, nowMs))
        val recoveredAfter5xx = router.execute(pool, ModelRoleSlot.DEFAULT_CHAT) { "ok-after-502" }
        assertEquals("ok-after-502", recoveredAfter5xx.value)
        assertFalse(router.isInCooldown(primary.profileId, nowMs))
    }

    @Test
    fun singleProfileKeyUpdateClearsCooldownImmediately() {
        val nowMs = 1_000L
        val router = ModelPoolRouter(nowMs = { nowMs }, authCooldownMs = 300_000L)
        val primary = ModelPoolProfile(
            ModelPoolProfile.DEFAULT_PROFILE_ID,
            "默认档案",
            "https://primary.example.test/v1",
            "primary-model",
            "sk-old-key-1111",
        )
        val pool = ModelPoolConfig(profiles = listOf(primary))
        assertThrows(IllegalStateException::class.java) {
            router.execute(pool, ModelRoleSlot.DEFAULT_CHAT) {
                throw IllegalStateException("cloud request failed with HTTP 401")
            }
        }
        assertTrue(router.isInCooldown(primary.profileId, nowMs))
        assertTrue(router.resolveCandidates(pool, ModelRoleSlot.DEFAULT_CHAT).isEmpty())

        // Settings save/update API key (and successful connection test) clears the default profile cooldown.
        router.clearCooldown(ModelPoolProfile.DEFAULT_PROFILE_ID)
        assertFalse(router.isInCooldown(primary.profileId, nowMs))
        assertEquals(
            listOf(ModelPoolProfile.DEFAULT_PROFILE_ID),
            router.resolveCandidates(pool, ModelRoleSlot.DEFAULT_CHAT).map { it.profileId },
        )
    }

    @Test
    fun singleProfileTransientCooldownMessageDoesNotSuggestSwitchingBackupKey() {
        var nowMs = 1_000L
        val router = ModelPoolRouter(nowMs = { nowMs }, networkTimeoutCooldownMs = 30_000L)
        val primary = ModelPoolProfile(
            ModelPoolProfile.DEFAULT_PROFILE_ID,
            "默认档案",
            "https://primary.example.test/v1",
            "primary-model",
            "sk-single-profile-key-2222",
        )
        val pool = ModelPoolConfig(profiles = listOf(primary))
        assertThrows(UnknownHostException::class.java) {
            router.execute(pool, ModelRoleSlot.DEFAULT_CHAT) { throw UnknownHostException("offline") }
        }
        val exhausted = assertThrows(ModelPoolExhaustedException::class.java) {
            router.execute(pool, ModelRoleSlot.DEFAULT_CHAT) { "never" }
        }
        val message = exhausted.message.orEmpty()
        assertTrue("检查当前 API Key 与网络连接" in message)
        assertFalse("切换备选 Key" in message)
    }

    private fun encryptedStore(file: Path) = EncryptedConfigStore(
        object : EncryptedConfigStore.Storage {
            override fun read(): ByteArray? = if (Files.exists(file)) Files.readAllBytes(file) else null
            override fun write(bytes: ByteArray) { Files.write(file, bytes) }
            override fun delete() { Files.deleteIfExists(file) }
        },
    ) { aesKey }
}
