package org.mobileagent.v2.app.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.variant.ModelRoleSlot
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator

class AgentKeyPoolAllocatorAndMigrationTest {

    @TempDir
    lateinit var tempDir: Path

    private val aesKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun legacyModelPoolJsonMigratesWithDerivedTierCapabilitiesAndClampedConcurrency() {
        val legacyJson = """
            {
              "version": 1,
              "profiles": [
                {
                  "profileId": "fast-legacy",
                  "displayName": "极速旧档案",
                  "baseUrl": "https://fast.example.test/v1",
                  "model": "gpt-4o-mini",
                  "apiKey": "sk-legacy-fast-123456",
                  "supportsTools": true,
                  "supportsVision": false,
                  "timeoutSeconds": 30,
                  "enabled": true
                },
                {
                  "profileId": "deep-legacy",
                  "displayName": "深度旧档案",
                  "baseUrl": "https://deep.example.test/v1",
                  "model": "deepseek-r1",
                  "apiKey": "sk-legacy-deep-123456",
                  "supportsTools": false,
                  "supportsVision": false,
                  "timeoutSeconds": 90,
                  "enabled": true
                }
              ],
              "slotBindings": {}
            }
        """.trimIndent()

        val decoded = ModelPoolCodec.decode(legacyJson)
        assertEquals(2, decoded.profiles.size)

        val fast = decoded.profileById("fast-legacy")!!
        assertEquals(ModelTier.FAST, fast.tier)
        assertEquals(ModelPoolProfile.DEFAULT_MAX_CONCURRENCY, fast.maxConcurrency)
        assertTrue(ModelCapability.TOOLS in fast.capabilities)
        assertFalse(ModelCapability.VISION in fast.capabilities)

        val deep = decoded.profileById("deep-legacy")!!
        assertEquals(ModelTier.DEEP_REASONING, deep.tier)
        assertEquals(ModelPoolProfile.DEFAULT_MAX_CONCURRENCY, deep.maxConcurrency)
        assertFalse(ModelCapability.TOOLS in deep.capabilities)

        // Persisting via EncryptedConfigStore preserves explicit tier/capabilities/maxConcurrency clamped 1..4.
        val storeFile = tempDir.resolve("pool-v2-store")
        val store = EncryptedConfigStore(
            object : EncryptedConfigStore.Storage {
                override fun read(): ByteArray? = if (Files.exists(storeFile)) Files.readAllBytes(storeFile) else null
                override fun write(bytes: ByteArray) { Files.write(storeFile, bytes) }
                override fun delete() { Files.deleteIfExists(storeFile) }
            },
        ) { aesKey }
        store.save(EncryptedConfigStore.CloudSettings(baseUrl = "https://main.example.test/v1", model = "gpt-4o"), "sk-main-123456")
        val saved = store.saveModelPool(
            store.loadModelPool().copy(
                profiles = store.loadModelPool().profiles + fast.copy(tier = ModelTier.BALANCED, maxConcurrency = 99),
            ),
        )
        val reloaded = store.loadModelPool().profileById("fast-legacy")!!
        assertEquals(ModelTier.BALANCED, reloaded.tier)
        assertEquals(ModelPoolProfile.MAX_MAX_CONCURRENCY, reloaded.maxConcurrency)
        assertEquals(ModelPoolProfile.MAX_MAX_CONCURRENCY, saved.profileById("fast-legacy")!!.clampedMaxConcurrency)
    }

    @Test
    fun allocatorFiltersByCapabilitiesPrefersTierAndDispersesAcrossKeys() {
        val router = ModelPoolRouter()
        val allocator = AgentKeyPoolAllocator(router = router)

        val fastA = ModelPoolProfile(
            profileId = "fast-a",
            displayName = "Fast A",
            baseUrl = "https://a.example.test/v1",
            model = "gpt-4o-mini",
            apiKey = "sk-fast-a-123456",
            supportsTools = true,
            supportsVision = false,
            tier = ModelTier.FAST,
            capabilities = setOf(ModelCapability.TOOLS, ModelCapability.MULTILINGUAL),
            maxConcurrency = 2,
        )
        val fastB = ModelPoolProfile(
            profileId = "fast-b",
            displayName = "Fast B",
            baseUrl = "https://b.example.test/v1",
            model = "qwen-turbo",
            apiKey = "sk-fast-b-123456",
            supportsTools = false,
            supportsVision = false,
            tier = ModelTier.FAST,
            capabilities = setOf(ModelCapability.MULTILINGUAL),
            maxConcurrency = 2,
        )
        val deepVision = ModelPoolProfile(
            profileId = "deep-vision",
            displayName = "Deep Vision",
            baseUrl = "https://c.example.test/v1",
            model = "gemini-2.5-pro",
            apiKey = "sk-deep-c-123456",
            supportsTools = true,
            supportsVision = true,
            tier = ModelTier.DEEP_REASONING,
            capabilities = setOf(ModelCapability.TOOLS, ModelCapability.VISION, ModelCapability.LONG_CONTEXT),
            maxConcurrency = 2,
        )
        val pool = ModelPoolConfig(profiles = listOf(fastA, fastB, deepVision))

        // Requesting TOOLS + FAST must skip fast-b (supportsTools=false) and select fast-a.
        val lease1 = allocator.acquireLease(
            pool = pool,
            preferredTier = ModelTier.FAST,
            requiredCapabilities = setOf(ModelCapability.TOOLS),
            requiresTools = true,
        )
        assertEquals("fast-a", lease1.profile.profileId)
        assertEquals(1, allocator.activeLeaseCount("fast-a"))

        // Requesting VISION must filter down to deep-vision despite preferredTier=FAST.
        val leaseVision = allocator.acquireLease(
            pool = pool,
            preferredTier = ModelTier.FAST,
            requiredCapabilities = setOf(ModelCapability.VISION),
        )
        assertEquals("deep-vision", leaseVision.profile.profileId)

        // Adjacent tier fallback: request BALANCED with no BALANCED profile -> picks adjacent FAST or DEEP_REASONING with fewest active leases.
        val leaseBalanced = allocator.acquireLease(
            pool = pool,
            preferredTier = ModelTier.BALANCED,
            requiredCapabilities = emptySet(),
        )
        // fast-b is FAST (dist 1) and has 0 active leases, whereas fast-a and deep-vision have 1 active lease!
        assertEquals("fast-b", leaseBalanced.profile.profileId)

        allocator.releaseLease(lease1)
        allocator.releaseLease(lease1) // idempotent double-release must not underflow
        allocator.releaseLease(leaseVision)
        allocator.releaseLease(leaseBalanced)
        assertEquals(0, allocator.totalActiveLeases())
    }

    @Test
    fun allocatorDispersesParallelRequestsAcrossMultipleFastKeys() {
        val allocator = AgentKeyPoolAllocator(ModelPoolRouter())
        val profA = ModelPoolProfile("key-a", "Key A", "https://a.example.test/v1", "gpt-4o-mini", "sk-a-123456", tier = ModelTier.FAST, maxConcurrency = 3)
        val profB = ModelPoolProfile("key-b", "Key B", "https://b.example.test/v1", "gpt-4o-mini", "sk-b-123456", tier = ModelTier.FAST, maxConcurrency = 3)
        val pool = ModelPoolConfig(profiles = listOf(profA, profB))

        val lease1 = allocator.acquireLease(pool, preferredTier = ModelTier.FAST)
        val lease2 = allocator.acquireLease(pool, preferredTier = ModelTier.FAST)
        assertEquals(setOf("key-a", "key-b"), setOf(lease1.profile.profileId, lease2.profile.profileId))

        allocator.releaseLease(lease1)
        allocator.releaseLease(lease2)
        assertEquals(0, allocator.totalActiveLeases())
    }

    @Test
    fun singleKeyPoolSerializesConcurrentWorkersWithoutThrowingNoModelError() {
        val allocator = AgentKeyPoolAllocator(ModelPoolRouter())
        val single = ModelPoolProfile(
            profileId = ModelPoolProfile.DEFAULT_PROFILE_ID,
            displayName = "单Key主档",
            baseUrl = "https://single.example.test/v1",
            model = "gpt-4o-mini",
            apiKey = "sk-single-123456",
            maxConcurrency = 1,
        )
        val pool = ModelPoolConfig(profiles = listOf(single))

        val inFlight = AtomicInteger(0)
        val peakInFlight = AtomicInteger(0)
        val completed = AtomicInteger(0)
        val startGate = CountDownLatch(1)
        val doneLatch = CountDownLatch(3)
        val workers = Executors.newFixedThreadPool(3)

        try {
            repeat(3) {
                workers.submit {
                    startGate.await(2, TimeUnit.SECONDS)
                    val lease = allocator.acquireLease(pool, preferredTier = ModelTier.BALANCED, waitTimeoutMs = 5_000L)
                    try {
                        val active = inFlight.incrementAndGet()
                        peakInFlight.accumulateAndGet(active, ::maxOf)
                        Thread.sleep(25)
                        inFlight.decrementAndGet()
                        completed.incrementAndGet()
                    } finally {
                        allocator.releaseLease(lease)
                        doneLatch.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue(doneLatch.await(5, TimeUnit.SECONDS))
            assertEquals(3, completed.get())
            assertEquals(1, peakInFlight.get())
            assertEquals(0, allocator.totalActiveLeases())
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun cooldownIsSharedWithRouterOn429And5xxWhile400And422DoNotTripCooldown() {
        var nowMs = 10_000L
        val router = ModelPoolRouter(nowMs = { nowMs }, rateLimitCooldownMs = 45_000L, networkTimeoutCooldownMs = 30_000L)
        val allocator = AgentKeyPoolAllocator(router = router, nowMs = { nowMs })
        val profA = ModelPoolProfile("prof-a", "A", "https://a.example.test/v1", "gpt-4o-mini", "sk-alpha-123456", tier = ModelTier.FAST)
        val profB = ModelPoolProfile("prof-b", "B", "https://b.example.test/v1", "gpt-4o-mini", "sk-beta-123456", tier = ModelTier.FAST)
        val pool = ModelPoolConfig(profiles = listOf(profA, profB))

        // HTTP 400 / 422 protocol errors do NOT trip cooldown.
        val lease400 = allocator.acquireLease(pool, preferredTier = ModelTier.FAST, slot = ModelRoleSlot.FAST_ROUTER)
        try {
            val kind400 = allocator.reportLeaseFailure(lease400, IllegalStateException("cloud request failed with HTTP 400"))
            assertEquals(ModelPoolFailureKind.PROTOCOL_OR_CLIENT_ERROR, kind400)
            assertFalse(router.isInCooldown(lease400.profile.profileId))

            val kind422 = allocator.reportLeaseFailure(lease400, IllegalStateException("cloud request failed with HTTP 422"))
            assertEquals(ModelPoolFailureKind.PROTOCOL_OR_CLIENT_ERROR, kind422)
            assertFalse(router.isInCooldown(lease400.profile.profileId))
        } finally {
            allocator.releaseLease(lease400)
        }

        // HTTP 429 trips cooldown in shared router; subsequent acquire routes to profB seamlessly.
        val lease429 = allocator.acquireLease(pool, preferredTier = ModelTier.FAST)
        val failedId = lease429.profile.profileId
        try {
            val kind = allocator.reportLeaseFailure(lease429, IllegalStateException("cloud request failed with HTTP 429"))
            assertEquals(ModelPoolFailureKind.RATE_LIMIT_429, kind)
            assertTrue(router.isInCooldown(failedId))
        } finally {
            allocator.releaseLease(lease429)
        }

        val migrated = allocator.acquireLease(pool, preferredTier = ModelTier.FAST)
        try {
            assertEquals("prof-b", migrated.profile.profileId)
            val kindTimeout = allocator.reportLeaseFailure(migrated, SocketTimeoutException("timeout"))
            assertEquals(ModelPoolFailureKind.NETWORK_OR_TIMEOUT, kindTimeout)
            assertTrue(router.isInCooldown("prof-b"))
        } finally {
            allocator.releaseLease(migrated)
        }

        // Now both profiles are in cooldown -> router & allocator agree pool is exhausted.
        assertThrows(ModelPoolExhaustedException::class.java) {
            allocator.acquireLease(pool, preferredTier = ModelTier.FAST)
        }
        assertEquals(0, allocator.totalActiveLeases())
    }

    @Test
    fun sanitizedRosterExposesZeroSecretsOrUrlsAndReflectsIdleBusyCooldown() {
        val router = ModelPoolRouter()
        val allocator = AgentKeyPoolAllocator(router = router)
        val keyA = "sk-roster-secret-alpha-1111"
        val keyB = "sk-roster-secret-beta-2222"
        val keyC = "sk-roster-secret-gamma-3333"
        val urlA = "https://alpha.secret.example.test/v1"
        val urlB = "https://beta.secret.example.test/v1"
        val urlC = "https://gamma.secret.example.test/v1"

        val profA = ModelPoolProfile(
            profileId = "prof-a",
            displayName = "Alpha",
            baseUrl = urlA,
            model = "gpt-4o-mini",
            apiKey = keyA,
            tier = ModelTier.FAST,
            maxConcurrency = 1,
            workerAlias = "fast-alpha",
            supportsReasoningEffort = false,
        )
        val profB = ModelPoolProfile(
            profileId = "prof-b",
            displayName = "Beta",
            baseUrl = urlB,
            model = "qwen-plus",
            apiKey = keyB,
            tier = ModelTier.BALANCED,
            maxConcurrency = 2,
            workerAlias = "balanced-beta",
            supportsReasoningEffort = true,
        )
        val profC = ModelPoolProfile(
            profileId = "prof-c",
            displayName = "Gamma",
            baseUrl = urlC,
            model = "deepseek-r1",
            apiKey = keyC,
            tier = ModelTier.DEEP_REASONING,
            maxConcurrency = 1,
            workerAlias = "deep-gamma",
            supportsReasoningEffort = true,
        )
        val pool = ModelPoolConfig(profiles = listOf(profA, profB, profC))

        // Put profC in cooldown and saturate profA (maxConcurrency = 1).
        val leaseC = allocator.acquireLease(pool, preferredWorkerAlias = "deep-gamma")
        allocator.reportLeaseFailure(leaseC, IllegalStateException("cloud request failed with HTTP 429"))
        allocator.releaseLease(leaseC)

        val leaseA = allocator.acquireLease(pool, preferredWorkerAlias = "fast-alpha")
        try {
            assertEquals("fast-alpha", leaseA.effectiveWorkerAlias)
            assertFalse(leaseA.aliasFallback)

            val roster = allocator.buildSanitizedRoster(pool)
            assertEquals(3, roster.size)
            val byAlias = roster.associateBy { it.workerAlias }
            assertEquals(SanitizedWorkerStatus.BUSY, byAlias["fast-alpha"]!!.status)
            assertFalse(byAlias["fast-alpha"]!!.supportsReasoningEffort)
            assertEquals(SanitizedWorkerStatus.IDLE, byAlias["balanced-beta"]!!.status)
            assertEquals(2, byAlias["balanced-beta"]!!.availableConcurrency)
            assertEquals(SanitizedWorkerStatus.COOLDOWN, byAlias["deep-gamma"]!!.status)

            val rosterText = roster.joinToString("\n") { it.toString() }
            for (secret in listOf(keyA, keyB, keyC, urlA, urlB, urlC, "https://", "prof-a", "prof-b", "prof-c")) {
                assertFalse(rosterText.contains(secret), "Roster leaked $secret")
            }
        } finally {
            allocator.releaseLease(leaseA)
        }
    }

    @Test
    fun preferredWorkerAliasFallsBackSmoothlyWhenSaturatedOrInCooldown() {
        val router = ModelPoolRouter()
        val allocator = AgentKeyPoolAllocator(router = router)
        val profA = ModelPoolProfile(
            profileId = "prof-a",
            displayName = "Alpha",
            baseUrl = "https://a.example.test/v1",
            model = "gpt-4o-mini",
            apiKey = "sk-a-123456",
            tier = ModelTier.FAST,
            maxConcurrency = 1,
            workerAlias = "fast-alpha",
        )
        val profB = ModelPoolProfile(
            profileId = "prof-b",
            displayName = "Beta",
            baseUrl = "https://b.example.test/v1",
            model = "gpt-4o-mini",
            apiKey = "sk-b-123456",
            tier = ModelTier.FAST,
            maxConcurrency = 2,
            workerAlias = "fast-beta",
        )
        val pool = ModelPoolConfig(profiles = listOf(profA, profB))

        // 1. Exact alias match hits when idle.
        val leaseA = allocator.acquireLease(pool, preferredTier = ModelTier.FAST, preferredWorkerAlias = "fast-alpha")
        try {
            assertEquals("fast-alpha", leaseA.effectiveWorkerAlias)
            assertFalse(leaseA.aliasFallback)

            // 2. While fast-alpha is BUSY (1/1), requesting fast-alpha falls back smoothly to fast-beta.
            val fallbackFromBusy = allocator.acquireLease(
                pool,
                preferredTier = ModelTier.FAST,
                preferredWorkerAlias = "fast-alpha",
            )
            try {
                assertEquals("fast-beta", fallbackFromBusy.effectiveWorkerAlias)
                assertTrue(fallbackFromBusy.aliasFallback)
            } finally {
                allocator.releaseLease(fallbackFromBusy)
            }

            // 3. Trip cooldown on fast-alpha, release lease, then request fast-alpha -> falls back to fast-beta.
            allocator.reportLeaseFailure(leaseA, IllegalStateException("cloud request failed with HTTP 429"))
        } finally {
            allocator.releaseLease(leaseA)
        }

        val fallbackFromCooldown = allocator.acquireLease(
            pool,
            preferredTier = ModelTier.FAST,
            preferredWorkerAlias = "fast-alpha",
        )
        try {
            assertEquals("fast-beta", fallbackFromCooldown.effectiveWorkerAlias)
            assertTrue(fallbackFromCooldown.aliasFallback)
        } finally {
            allocator.releaseLease(fallbackFromCooldown)
        }
        assertEquals(0, allocator.totalActiveLeases())
    }
}
