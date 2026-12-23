package org.mobileagent.v2.app

import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.rag.EmbeddingConfig

class EncryptedConfigStoreEmbeddingTest {
    @TempDir
    lateinit var directory: Path

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun `embedding config persists encrypted and stays independent from conversation settings`() {
        val file = directory.resolve("embedding-settings")
        val config = store(file)
        config.save(EncryptedConfigStore.CloudSettings(baseUrl = "https://chat.example.test/v1", model = "chat-model"), CHAT_KEY)

        val saved = config.updateEmbeddingConfig(
            EmbeddingConfig(
                enabled = true,
                baseUrl = "https://embed.example.test/v1",
                model = "embed-model",
                apiKey = EMBED_KEY,
                timeoutMs = 5_000,
                maxBatchSize = 8,
            ),
        )
        assertTrue(saved.embeddingEnabled)
        assertEquals("https://embed.example.test/v1", saved.embeddingBaseUrl)
        assertEquals("embed-model", saved.embeddingModel)
        assertEquals(EMBED_KEY, saved.embeddingApiKey)
        assertEquals(5_000, saved.embeddingTimeoutMs)
        assertEquals(8, saved.embeddingMaxBatchSize)
        assertEquals(CHAT_KEY, saved.apiKey)

        val storedBytes = Files.readAllBytes(file)
        val rawText = storedBytes.decodeToString()
        assertFalse(rawText.contains(EMBED_KEY))
        assertFalse(rawText.contains(encode(EMBED_KEY)))
        assertFalse(rawText.contains("embed.example.test"))
        assertFalse(rawText.contains(encode("embed.example.test")))

        val reloaded = store(file)
        assertEquals(
            EmbeddingConfig(
                enabled = true,
                baseUrl = "https://embed.example.test/v1",
                model = "embed-model",
                apiKey = EMBED_KEY,
                timeoutMs = 5_000,
                maxBatchSize = 8,
            ),
            reloaded.loadEmbeddingConfig(),
        )
        assertEquals(CHAT_KEY, reloaded.load().apiKey)
        assertEquals("https://chat.example.test/v1", reloaded.load().baseUrl)
        assertEquals("chat-model", reloaded.load().model)
        assertFalse(reloaded.load().toString().contains(EMBED_KEY))
        assertFalse(reloaded.load().toString().contains("embed.example.test"))
    }

    @Test
    fun `legacy encrypted config without embedding fields falls back to safe defaults`() {
        val file = directory.resolve("legacy-embedding")
        val legacy = """
            baseUrl=${encode("https://chat.example.test/v1")}
            model=${encode("legacy-chat-model")}
            taskTokenLimit=8192
            taskStepLimit=12
            dailyTokenLimit=32768
            dailyStepLimit=50
            apiKey=${encode(CHAT_KEY)}
        """.trimIndent()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        val ciphertext = byteArrayOf(cipher.iv.size.toByte()) + cipher.iv + cipher.doFinal(legacy.encodeToByteArray())
        Files.write(file, Base64.getEncoder().encode(ciphertext))

        val settings = store(file).load()
        assertEquals("https://chat.example.test/v1", settings.baseUrl)
        assertEquals("legacy-chat-model", settings.model)
        assertEquals(CHAT_KEY, settings.apiKey)
        assertFalse(settings.embeddingEnabled)
        assertEquals("", settings.embeddingBaseUrl)
        assertEquals("", settings.embeddingModel)
        assertEquals("", settings.embeddingApiKey)
        assertEquals(EmbeddingConfig.DEFAULT_TIMEOUT_MS, settings.embeddingTimeoutMs)
        assertEquals(EmbeddingConfig.DEFAULT_MAX_BATCH_SIZE, settings.embeddingMaxBatchSize)
        assertEquals(EmbeddingConfig(), store(file).loadEmbeddingConfig())
    }

    @Test
    fun `embedding timeout and batch size are clamped on write and read`() {
        val file = directory.resolve("embedding-clamp")
        val config = store(file)
        val low = config.updateEmbeddingConfig(
            EmbeddingConfig(enabled = true, baseUrl = "https://embed.example.test", model = "m", timeoutMs = 1, maxBatchSize = 999),
        )
        assertEquals(EmbeddingConfig.MIN_TIMEOUT_MS, low.embeddingTimeoutMs)
        assertEquals(EmbeddingConfig.MAX_BATCH_SIZE, low.embeddingMaxBatchSize)
        val high = config.updateEmbeddingConfig(
            EmbeddingConfig(enabled = true, baseUrl = "https://embed.example.test", model = "m", timeoutMs = 999_999, maxBatchSize = 0),
        )
        assertEquals(EmbeddingConfig.MAX_TIMEOUT_MS, high.embeddingTimeoutMs)
        assertEquals(EmbeddingConfig.MIN_BATCH_SIZE, high.embeddingMaxBatchSize)
        assertEquals(EmbeddingConfig.MAX_TIMEOUT_MS, store(file).loadEmbeddingConfig().effectiveTimeoutMs)
        assertEquals(EmbeddingConfig.MIN_BATCH_SIZE, store(file).loadEmbeddingConfig().effectiveMaxBatchSize)

        val outOfRange = EncryptedConfigStore.CloudSettings(
            embeddingTimeoutMs = 5,
            embeddingMaxBatchSize = 500,
        ).toEmbeddingConfig()
        assertEquals(EmbeddingConfig.MIN_TIMEOUT_MS, outOfRange.timeoutMs)
        assertEquals(EmbeddingConfig.MAX_BATCH_SIZE, outOfRange.maxBatchSize)

        val storedFile = directory.resolve("embedding-clamp-raw")
        val raw = """
            baseUrl=${encode("https://chat.example.test/v1")}
            model=${encode("chat-model")}
            taskStepLimit=12
            dailyTokenLimit=32768
            dailyStepLimit=50
            embeddingTimeoutMs=2
            embeddingMaxBatchSize=1000
        """.trimIndent()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        val ciphertext = byteArrayOf(cipher.iv.size.toByte()) + cipher.iv + cipher.doFinal(raw.encodeToByteArray())
        Files.write(storedFile, Base64.getEncoder().encode(ciphertext))
        val decoded = store(storedFile).load()
        assertEquals(EmbeddingConfig.MIN_TIMEOUT_MS, decoded.embeddingTimeoutMs)
        assertEquals(EmbeddingConfig.MAX_BATCH_SIZE, decoded.embeddingMaxBatchSize)
    }

    @Test
    fun `blank key keeps previous key across endpoint changes and clear flag removes it`() {
        val file = directory.resolve("embedding-key")
        val config = store(file)
        config.save(EncryptedConfigStore.CloudSettings(), CHAT_KEY)
        config.updateEmbeddingConfig(
            EmbeddingConfig(enabled = true, baseUrl = "https://embed.example.test/v1", model = "m", apiKey = EMBED_KEY),
        )

        config.updateEmbeddingConfig(EmbeddingConfig(enabled = true, baseUrl = "https://embed.example.test/v1", model = "m", apiKey = ""))
        assertEquals(EMBED_KEY, store(file).loadEmbeddingConfig().apiKey)
        config.updateEmbeddingConfig(EmbeddingConfig(enabled = true, baseUrl = "https://other-embed.example.test/v1", model = "m", apiKey = ""))
        assertEquals(EMBED_KEY, store(file).loadEmbeddingConfig().apiKey)
        config.updateEmbeddingConfig(
            EmbeddingConfig(enabled = true, baseUrl = "https://other-embed.example.test/v1", model = "m", apiKey = EMBED_KEY),
            clearApiKey = true,
        )
        assertEquals("", store(file).loadEmbeddingConfig().apiKey)
        assertEquals(CHAT_KEY, store(file).load().apiKey)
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
        const val CHAT_KEY = "non-production-chat-key-fixture"
        const val EMBED_KEY = "non-production-embed-key-fixture"
    }
}
