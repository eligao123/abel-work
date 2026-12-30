package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.acp.AgyAcpBridgeSettings
import org.mobileagent.v2.app.model.ModelProviderPreset
import org.mobileagent.v2.app.model.resolveEffectiveVoiceSettings
import org.mobileagent.v2.app.voice.InMemoryVoiceConfigStorage
import org.mobileagent.v2.app.voice.VoiceUserSettings
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

class EncryptedConfigStoreTest {
    @TempDir
    lateinit var directory: Path

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun remoteNodeFullAccessDefaultsOffAndPersistsAcrossReloadAndNodeDisable() {
        val file = directory.resolve("remote-node-full-access")
        val config = store(file)
        assertFalse(config.load().remoteNodeFullAccessEnabled)
        config.saveAuditedNodeConfig(config.load().copy(
            auditedNodeEnabled = true, remoteNodeFullAccessEnabled = true, auditedNodeBearerToken = FIXTURE_KEY,
        ))
        val restored = store(file)
        assertTrue(restored.load().remoteNodeFullAccessEnabled)
        restored.saveAuditedNodeConfig(restored.load().copy(auditedNodeEnabled = false))
        val disabledNode = store(file).load()
        assertFalse(disabledNode.auditedNodeEnabled)
        assertTrue(disabledNode.remoteNodeFullAccessEnabled)
        restored.saveAuditedNodeConfig(disabledNode.copy(remoteNodeFullAccessEnabled = false))
        assertFalse(store(file).load().remoteNodeFullAccessEnabled)
    }

    @Test
    fun `ACP configuration stays encrypted and survives cloud profile writes and key removal`() {
        val file = directory.resolve("acp-config")
        val config = store(file)
        assertFalse(config.loadAgyAcp().enabled)
        val acp = AgyAcpBridgeSettings.create("https://bridge.example.test/", "fixture-acp-secret", true, "gemini-4-neon")
        config.saveAgyAcp(acp)
        config.save(config.load(), newApiKey = FIXTURE_KEY)
        config.clearApiKey()

        val encrypted = Base64.getDecoder().decode(Files.readAllBytes(file)).decodeToString()
        assertFalse(encrypted.contains(acp.token))
        assertFalse(encrypted.contains(acp.baseUrl))
        assertFalse(encrypted.contains(acp.model))
        assertTrue(store(file).loadAgyAcp().enabled)
        assertTrue(store(file).loadAgyAcp().sameConnection(acp))
        assertEquals("gemini-4-neon", store(file).loadAgyAcp().model)
        assertFalse(store(file).loadAgyAcp().toString().contains(acp.token))
    }

    @Test
    fun savingIndependentVoiceDisablesProviderVoiceAndPreservesEncryptedModelProfiles() {
        val file = directory.resolve("voice-source")
        val config = store(file)
        val dashScopeProfile = EncryptedConfigStore.CloudSettings(
            provider = ModelProviderPreset.DASHSCOPE,
            baseUrl = ModelProviderPreset.DASHSCOPE.baseUrl,
            model = "qwen-plus",
        )
        val top = EncryptedConfigStore.CloudSettings(
            realtimeModel = "gpt-realtime",
            useProviderVoice = true,
            taskStepLimit = 24,
        )
        config.save(dashScopeProfile, "dashscope-model-fixture")
        config.save(top, FIXTURE_KEY)
        val voice = InMemoryVoiceConfigStorage()
        val independent = VoiceUserSettings(
            priorityOrder = listOf(VoiceEngineKind.GEMINI_LIVE, VoiceEngineKind.OPENAI_REALTIME_COMPAT),
            openAiWsUrl = "wss://dashscope-intl.aliyuncs.com/api-ws/v1/realtime",
            openAiModel = "qwen3-omni-flash-realtime",
            openAiApiKey = "independent-voice-fixture",
            geminiApiKey = "fallback-voice-fixture",
        )

        voice.save(independent)
        config.disableProviderVoice()

        val reloaded = store(file)
        assertEquals(top.copy(apiKey = FIXTURE_KEY, useProviderVoice = false), reloaded.load())
        assertEquals(
            dashScopeProfile.copy(apiKey = "dashscope-model-fixture").providerSettings(),
            reloaded.loadProvider(ModelProviderPreset.DASHSCOPE),
        )
        assertEquals(independent, resolveEffectiveVoiceSettings(voice.load(), reloaded.load()))
    }

    @Test
    fun `token budget persists in the encrypted file across instances`() {
        val file = directory.resolve("settings")
        val settings = EncryptedConfigStore.CloudSettings(taskTokenBudgetTier = TaskTokenBudgetTier.STANDARD_100K)

        store(file).save(settings, newApiKey = FIXTURE_KEY)

        val encrypted = Base64.getDecoder().decode(Files.readAllBytes(file))
        assertFalse(encrypted.decodeToString().contains("taskTokenBudgetTier"))
        assertFalse(encrypted.decodeToString().contains(FIXTURE_KEY))
        assertEquals(settings.copy(apiKey = FIXTURE_KEY), store(file).load())
    }

    @Test
    fun `legacy encrypted settings retain their credentials and map their stored token budget`() {
        val file = directory.resolve("legacy-settings")
        val legacy = """
            baseUrl=${encode("https://example.test/v1")}
            model=${encode("test-model")}
            taskTokenLimit=8192
            taskStepLimit=12
            dailyTokenLimit=32768
            dailyStepLimit=50
            apiKey=${encode(FIXTURE_KEY)}
        """.trimIndent()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        val ciphertext = byteArrayOf(cipher.iv.size.toByte()) + cipher.iv + cipher.doFinal(legacy.encodeToByteArray())
        Files.write(file, Base64.getEncoder().encode(ciphertext))

        val settings = store(file).load()

        assertEquals(TaskTokenBudgetTier.STANDARD_100K, settings.taskTokenBudgetTier)
        assertEquals("https://example.test/v1", settings.baseUrl)
        assertEquals("test-model", settings.model)
        assertEquals(12L, settings.taskStepLimit)
        assertEquals(32_768L, settings.dailyTokenLimit)
        assertEquals(50L, settings.dailyStepLimit)
        assertEquals(FIXTURE_KEY, settings.apiKey)
        assertEquals(ReasoningEffort.AUTO, settings.reasoningEffort)
        assertEquals("http://127.0.0.1:9100", settings.marsOpsBaseUrl)
        assertEquals(null, settings.marsOpsToken)
    }

    @Test
    fun `Mars Ops settings persist encrypted and the token can be cleared independently`() {
        val file = directory.resolve("mars-ops-settings")
        val endpoint = "https://ops.example.test/mars"
        val settings = EncryptedConfigStore.CloudSettings(
            marsOpsBaseUrl = "$endpoint///",
            marsOpsToken = MARS_OPS_TOKEN_FIXTURE,
        )
        val config = store(file)
        config.save(settings, newApiKey = FIXTURE_KEY)

        val encrypted = Base64.getDecoder().decode(Files.readAllBytes(file)).decodeToString()
        assertFalse(encrypted.contains(endpoint))
        assertFalse(encrypted.contains(encode(endpoint)))
        assertFalse(encrypted.contains(MARS_OPS_TOKEN_FIXTURE))
        assertFalse(encrypted.contains(encode(MARS_OPS_TOKEN_FIXTURE)))

        val reloaded = store(file).load()
        assertEquals(settings.copy(apiKey = FIXTURE_KEY, marsOpsBaseUrl = endpoint), reloaded)
        assertFalse(reloaded.toString().contains(MARS_OPS_TOKEN_FIXTURE))

        config.save(reloaded.copy(marsOpsToken = null))
        assertEquals(reloaded.copy(marsOpsToken = null), store(file).load())
    }

    @Test
    fun `Mars Ops URL accepts HTTPS and exact local HTTP hosts`() {
        val valid = mapOf(
            "https://ops.example.test:8443/mars///" to "https://ops.example.test:8443/mars",
            "https://[::1]:9100/" to "https://[::1]:9100",
            "https://ops.example.test/mars%20ops/" to "https://ops.example.test/mars%20ops",
            "http://10.0.2.2:9100/" to "http://10.0.2.2:9100",
            "http://127.0.0.1:9100/" to "http://127.0.0.1:9100",
            "http://localhost:9100/" to "http://localhost:9100",
            "HTTP://LOCALHOST:9100/" to "HTTP://LOCALHOST:9100",
        )
        for ((input, expected) in valid) {
            assertEquals(expected, EncryptedConfigStore.normalizeMarsOpsBaseUrl(input))
        }
    }

    @Test
    fun `Mars Ops URL rejects invalid syntax and unapproved cleartext targets`() {
        val invalid = listOf(
            "ftp://ops.example.test", "//ops.example.test", "https:///mars", "https:ops.example.test",
            "http://192.168.1.10:9100", "http://192.168.1.11:9100", "http://ops.example.test", "http://localhost.example.test",
            "http://localhost.", "http://127.1:9100", "http://[::1]:9100",
            "https://user@ops.example.test", "http://localhost@ops.example.test", "https://ops.example.test?",
            "https://ops.example.test?a=1", "https://ops.example.test#", "https://ops.example.test#fragment",
            "https://ops.example.test:", "https://ops.example.test:abc", "https://ops.example.test:-1",
            "https://ops.example.test:0", "https://ops.example.test:65536", "https://ops.example.test:99999999999",
            "https://ops.example.test/path\n", "https://ops.example.test/path\u0085",
            "https://ops.example.test/path%0d", "https://ops.example.test/path%7f",
        )
        for (input in invalid) {
            assertThrows(IllegalArgumentException::class.java, { EncryptedConfigStore.normalizeMarsOpsBaseUrl(input) }, input)
        }
        assertThrows(IllegalArgumentException::class.java) {
            EncryptedConfigStore.requireHttpsEndpoint("http://192.168.1.10:9100")
        }
    }

    @Test
    fun `invalid Mars Ops settings do not replace saved credentials or expose URL user info`() {
        val config = store(directory.resolve("mars-ops-invalid"))
        config.save(EncryptedConfigStore.CloudSettings(marsOpsToken = MARS_OPS_TOKEN_FIXTURE, marsOpsAutoUpload = true), FIXTURE_KEY)
        val saved = config.load()
        assertTrue(saved.marsOpsAutoUpload)

        val error = assertThrows(IllegalArgumentException::class.java) {
            config.save(saved.copy(marsOpsBaseUrl = "https://$MARS_OPS_TOKEN_FIXTURE@ops.example.test:bad"))
        }

        assertFalse(error.toString().contains(MARS_OPS_TOKEN_FIXTURE))
        assertEquals(saved, config.load())
    }

    @Test
    fun `switching providers or clearing one key preserves the other encrypted profile`() {
        val file = directory.resolve("providers")
        val openAi = EncryptedConfigStore.CloudSettings(cascadeModel = "gpt-4o-mini-cascade", useProviderVoice = true)
        val dashscope = EncryptedConfigStore.CloudSettings(
            baseUrl = ModelProviderPreset.DASHSCOPE.baseUrl,
            model = "qwen-plus",
            cascadeModel = "qwen-turbo",
            realtimeModel = "qwen-omni-turbo-realtime",
            useProviderVoice = true,
        )
        store(file).save(openAi, FIXTURE_KEY)
        store(file).save(dashscope, "dashscope-fixture-secret")
        val reloaded = store(file)
        assertEquals(dashscope.copy(apiKey = "dashscope-fixture-secret"), reloaded.load())
        assertEquals(openAi.copy(apiKey = FIXTURE_KEY).providerSettings(), reloaded.loadProvider(ModelProviderPreset.OPENAI))
        reloaded.save(openAi)
        assertEquals(FIXTURE_KEY, reloaded.load().apiKey)
        reloaded.clearApiKey(ModelProviderPreset.OPENAI)
        assertEquals(null, reloaded.load().apiKey)
        assertEquals("dashscope-fixture-secret", reloaded.loadProvider(ModelProviderPreset.DASHSCOPE).apiKey)
    }

    @Test
    fun `both ui db workers can save provider profiles without losing either update`() {
        val file = directory.resolve("parallel-providers")
        val openAi = EncryptedConfigStore.CloudSettings()
        val dashscope = EncryptedConfigStore.CloudSettings(baseUrl = ModelProviderPreset.DASHSCOPE.baseUrl, model = "qwen-plus")
        val executors = TaskRuntimeExecutors()
        val ready = CountDownLatch(2)
        try {
            val writes = listOf(openAi to FIXTURE_KEY, dashscope to "dashscope-test-key").map { (settings, key) ->
                executors.uiDbExecutor.submit {
                    ready.countDown()
                    check(ready.await(2, SECONDS))
                    store(file).save(settings, key)
                }
            }
            writes.forEach { it.get(2, SECONDS) }
            val reloaded = store(file)
            assertEquals(FIXTURE_KEY, reloaded.loadProvider(ModelProviderPreset.OPENAI).apiKey)
            assertEquals("dashscope-test-key", reloaded.loadProvider(ModelProviderPreset.DASHSCOPE).apiKey)
        } finally {
            executors.uiDbExecutor.shutdownNow()
        }
    }

    @Test
    fun `tier changes raise an older persisted daily limit and preserve credentials`() {
        val file = directory.resolve("tier-settings")
        val config = store(file)
        assertEquals(TaskTokenBudgetTier.EXTENDED_300K, config.load().taskTokenBudgetTier)
        config.save(EncryptedConfigStore.CloudSettings(dailyTokenLimit = 123_456L), FIXTURE_KEY)
        for (tier in TaskTokenBudgetTier.entries) {
            config.saveTaskTokenBudgetTier(tier)
            val saved = store(file).load()
            assertEquals(tier, saved.taskTokenBudgetTier)
            assertEquals(tier.tokenLimit, saved.perTaskTokenBudget)
            assertEquals(FIXTURE_KEY, saved.apiKey)
            assertEquals(maxOf(123_456L, tier.tokenLimit.toLong()), saved.dailyTokenLimit)
        }
        assertEquals(20_000_000L, config.saveTaskTokenBudgetTier(TaskTokenBudgetTier.STANDARD_100K).dailyTokenLimit)
    }

    @Test
    fun `legacy 32-64 and 128-512 step limits migrate to 128 and 1024 while explicit post-migration limits stay intact`() {
        val defaults = EncryptedConfigStore.CloudSettings()
        assertEquals(128L, defaults.taskStepLimit)
        assertEquals(1_024L, defaults.dailyStepLimit)
        assertEquals(50_000_000L, defaults.dailyTokenLimit)

        val legacyFile = directory.resolve("legacy-step-limits")
        val legacyPayload = """
            baseUrl=${encode("https://example.test/v1")}
            model=${encode("test-model")}
            taskStepLimit=32
            dailyTokenLimit=262144
            dailyStepLimit=128
            apiKey=${encode(FIXTURE_KEY)}
        """.trimIndent()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        val ciphertext = byteArrayOf(cipher.iv.size.toByte()) + cipher.iv + cipher.doFinal(legacyPayload.encodeToByteArray())
        Files.write(legacyFile, Base64.getEncoder().encode(ciphertext))

        val migrated = store(legacyFile).load()
        assertEquals(128L, migrated.taskStepLimit)
        assertEquals(1_024L, migrated.dailyStepLimit)

        // Saving explicit 32 / 128 on v3 schema must be preserved without re-migrating.
        val v3File = directory.resolve("explicit-step-limits")
        val custom = EncryptedConfigStore.CloudSettings(taskStepLimit = 32L, dailyStepLimit = 128L)
        store(v3File).save(custom, FIXTURE_KEY)
        val reloaded = store(v3File).load()
        assertEquals(32L, reloaded.taskStepLimit)
        assertEquals(128L, reloaded.dailyStepLimit)
    }


    @Test
    fun repeatedLoadHitsMemoryCacheWithoutRereadingStorageOrKeystore() {
        val missingFile = directory.resolve("cache-missing")
        val missing = CountingStore(missingFile)
        repeat(3) {
            assertEquals(EncryptedConfigStore.CloudSettings(), missing.store.load())
        }
        assertEquals(1, missing.storage.reads.get())
        assertEquals(0, missing.secretKeyCalls.get())
        assertEquals(EncryptedConfigStore.CloudSettings(), missing.store.peekCached())

        val file = directory.resolve("cache-existing")
        val saved = EncryptedConfigStore.CloudSettings(model = "cache-model")
        store(file).save(saved, FIXTURE_KEY)
        val existing = CountingStore(file)
        val expected = saved.copy(apiKey = FIXTURE_KEY)
        repeat(3) {
            assertEquals(expected, existing.store.load())
        }
        assertEquals(1, existing.storage.reads.get())
        assertEquals(1, existing.secretKeyCalls.get())
    }

    @Test
    fun saveUpdatesCacheImmediatelyAndNextLoadSeesNewValue() {
        val file = directory.resolve("cache-save")
        val counted = CountingStore(file)
        assertEquals(EncryptedConfigStore.CloudSettings(), counted.store.load())
        val saved = EncryptedConfigStore.CloudSettings(model = "cached-save-model")

        counted.store.save(saved, FIXTURE_KEY)

        val expected = saved.copy(apiKey = FIXTURE_KEY)
        val readsAfterSave = counted.storage.reads.get()
        val decryptCallsAfterSave = counted.decryptKeyCalls.get()
        assertEquals(expected, counted.store.load())
        assertEquals(expected, counted.store.load())
        assertEquals(readsAfterSave, counted.storage.reads.get())
        assertEquals(decryptCallsAfterSave, counted.decryptKeyCalls.get())
        assertEquals(expected, counted.store.peekCached())
        assertEquals(expected, store(file).load())
    }

    @Test
    fun clearApiKeyUpdatesCacheWithoutStaleKey() {
        val file = directory.resolve("cache-clear-key")
        val counted = CountingStore(file)
        counted.store.save(EncryptedConfigStore.CloudSettings(), FIXTURE_KEY)
        assertEquals(FIXTURE_KEY, counted.store.load().apiKey)

        counted.store.clearApiKey()

        val readsAfterClear = counted.storage.reads.get()
        assertNull(counted.store.load().apiKey)
        assertNull(counted.store.peekCached()?.apiKey)
        assertEquals(readsAfterClear, counted.storage.reads.get())

        val corruptFile = directory.resolve("cache-corrupt")
        Files.write(corruptFile, Base64.getEncoder().encode(byteArrayOf(1, 2, 3, 4)))
        val corrupt = CountingStore(corruptFile)
        assertTrue(Files.exists(corruptFile))
        corrupt.store.clearApiKey()
        assertFalse(Files.exists(corruptFile))
        assertNull(corrupt.store.peekCached())
        assertEquals(EncryptedConfigStore.CloudSettings(), corrupt.store.load())
    }

    @Test
    fun concurrentLoadsDecryptOnce() {
        val file = directory.resolve("cache-concurrent")
        val saved = EncryptedConfigStore.CloudSettings(model = "concurrent-model")
        store(file).save(saved, FIXTURE_KEY)
        val counted = CountingStore(file)
        val threads = 8
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = (1..threads).map {
                pool.submit<EncryptedConfigStore.CloudSettings> {
                    ready.countDown()
                    check(ready.await(2, SECONDS))
                    check(start.await(2, SECONDS))
                    counted.store.load()
                }
            }
            assertTrue(ready.await(2, SECONDS))
            start.countDown()
            val results = futures.map { it.get(5, SECONDS) }
            val expected = saved.copy(apiKey = FIXTURE_KEY)
            assertTrue(results.all { it == expected })
            assertEquals(1, counted.decryptKeyCalls.get())
            assertEquals(1, counted.storage.reads.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun peekCachedReflectsLoadAndSaveState() {
        val file = directory.resolve("cache-peek")
        val counted = CountingStore(file)
        assertNull(counted.store.peekCached())
        assertEquals(EncryptedConfigStore.CloudSettings(), counted.store.cachedOrDefault())
        assertEquals(0, counted.storage.reads.get())

        val loaded = counted.store.load()
        assertEquals(loaded, counted.store.peekCached())

        val saved = EncryptedConfigStore.CloudSettings(model = "peek-saved-model")
        counted.store.save(saved, FIXTURE_KEY)
        val expected = saved.copy(apiKey = FIXTURE_KEY)
        assertEquals(expected, counted.store.peekCached())
        assertEquals(expected, counted.store.cachedOrDefault())
    }

    private class CountingStorage(private val delegate: EncryptedConfigStore.Storage) : EncryptedConfigStore.Storage {
        val reads = AtomicInteger()
        val writes = AtomicInteger()
        val deletes = AtomicInteger()

        override fun read(): ByteArray? {
            reads.incrementAndGet()
            return delegate.read()
        }

        override fun write(bytes: ByteArray) {
            writes.incrementAndGet()
            delegate.write(bytes)
        }

        override fun delete() {
            deletes.incrementAndGet()
            delegate.delete()
        }
    }

    private inner class CountingStore(file: Path) {
        val storage = CountingStorage(fileStorage(file))
        val secretKeyCalls = AtomicInteger()
        val decryptKeyCalls = AtomicInteger()
        val encryptKeyCalls = AtomicInteger()
        val store = EncryptedConfigStore(storage) { create ->
            secretKeyCalls.incrementAndGet()
            if (create) encryptKeyCalls.incrementAndGet() else decryptKeyCalls.incrementAndGet()
            key
        }
    }

    private fun fileStorage(file: Path) = object : EncryptedConfigStore.Storage {
        override fun read(): ByteArray? = if (Files.exists(file)) Files.readAllBytes(file) else null

        override fun write(bytes: ByteArray) {
            Files.write(file, bytes)
        }

        override fun delete() {
            Files.deleteIfExists(file)
        }
    }

    private fun store(file: Path) = EncryptedConfigStore(object : EncryptedConfigStore.Storage {
        override fun read(): ByteArray? = if (Files.exists(file)) Files.readAllBytes(file) else null

        override fun write(bytes: ByteArray) {
            Files.write(file, bytes)
        }

        override fun delete() {
            Files.deleteIfExists(file)
        }
    }) { key }

    private fun encode(value: String) = Base64.getEncoder().encodeToString(value.encodeToByteArray())

    private companion object {
        const val FIXTURE_KEY = "non-production-key-fixture"
        const val MARS_OPS_TOKEN_FIXTURE = "mars-ops-unit-test-token-fixture"
    }
}
