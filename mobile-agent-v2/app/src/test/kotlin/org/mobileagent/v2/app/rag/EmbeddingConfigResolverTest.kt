package org.mobileagent.v2.app.rag

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EncryptedConfigStore
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

class EmbeddingConfigResolverTest {
    @TempDir
    lateinit var directory: Path

    private val storeKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @AfterEach
    fun clearGlobalCooldown() {
        EmbeddingEndpointCooldown.GLOBAL.clear()
    }

    @Test
    fun `reuse primary auth inherits primary endpoint key and strips dialogue suffixes`() {
        val primaryKey = "unit" + "-token-" + "11223344"
        for (suffix in listOf("/v1/chat/completions", "/v1/responses", "/v1/completions")) {
            val settings = EncryptedConfigStore.CloudSettings(
                baseUrl = "https://chat.example.test$suffix",
                apiKey = primaryKey,
                embeddingEnabled = true,
                embeddingBaseUrl = "https://ignored-embed.example.test/v1",
                embeddingModel = "text-embedding-3-small",
                embeddingApiKey = "unit" + "-embed-" + "ignored",
                embeddingReusePrimaryAuth = true,
            )
            val resolution = EmbeddingConfigResolver.resolve(settings, EmbeddingEndpointCooldown())
            assertTrue(resolution is EmbeddingResolution.Ready, "suffix=$suffix")
            val ready = resolution as EmbeddingResolution.Ready
            assertEquals("https://chat.example.test/v1", ready.config.baseUrl)
            assertEquals(primaryKey, ready.config.apiKey)
            assertEquals("text-embedding-3-small", ready.config.model)
            assertTrue(ready.reusedPrimaryAuth)
            assertEquals("chat.example.test", ready.config.primaryBaseUrlHost)
        }
    }

    @Test
    fun `blank embedding model is unavailable even when reusing primary auth`() {
        val settings = EncryptedConfigStore.CloudSettings(
            baseUrl = "https://chat.example.test/v1",
            apiKey = "unit" + "-token-" + "22334455",
            embeddingEnabled = true,
            embeddingModel = "   ",
            embeddingReusePrimaryAuth = true,
        )
        val resolution = EmbeddingConfigResolver.resolve(settings, EmbeddingEndpointCooldown())
        assertTrue(resolution is EmbeddingResolution.Unavailable)
        assertEquals("model_missing", (resolution as EmbeddingResolution.Unavailable).reason)
    }

    @Test
    fun `remote plaintext http is rejected while loopback http is allowed`() {
        val remote = EncryptedConfigStore.CloudSettings(
            embeddingEnabled = true,
            embeddingBaseUrl = "http://example.com/v1",
            embeddingModel = "m",
            embeddingApiKey = "unit" + "-token-" + "33445566",
            embeddingReusePrimaryAuth = false,
        )
        val remoteResolution = EmbeddingConfigResolver.resolve(remote, EmbeddingEndpointCooldown())
        assertEquals("insecure_http_endpoint", (remoteResolution as EmbeddingResolution.Unavailable).reason)

        val local = EncryptedConfigStore.CloudSettings(
            embeddingEnabled = true,
            embeddingBaseUrl = "http://127.0.0.1:11434/v1/",
            embeddingModel = "nomic-embed-text",
            embeddingReusePrimaryAuth = false,
        )
        val localResolution = EmbeddingConfigResolver.resolve(local, EmbeddingEndpointCooldown())
        assertTrue(localResolution is EmbeddingResolution.Ready)
        assertEquals("http://127.0.0.1:11434/v1", (localResolution as EmbeddingResolution.Ready).config.baseUrl)

        val https = EncryptedConfigStore.CloudSettings(
            embeddingEnabled = true,
            embeddingBaseUrl = "https://embed.example.test/v1",
            embeddingModel = "m",
            embeddingApiKey = "unit" + "-token-" + "44556677",
            embeddingReusePrimaryAuth = false,
        )
        assertTrue(EmbeddingConfigResolver.resolve(https, EmbeddingEndpointCooldown()) is EmbeddingResolution.Ready)

        val remoteNoKey = https.copy(embeddingApiKey = "")
        assertEquals(
            "api_key_missing",
            (EmbeddingConfigResolver.resolve(remoteNoKey, EmbeddingEndpointCooldown()) as EmbeddingResolution.Unavailable).reason,
        )
    }

    @Test
    fun `legacy encrypted config missing reuse flag derives default from stored custom fields`() {
        val emptyLegacy = directory.resolve("legacy-empty")
        writeEncryptedRaw(
            emptyLegacy,
            """
                baseUrl=${encode("https://chat.example.test/v1")}
                model=${encode("chat-model")}
                taskStepLimit=12
                dailyTokenLimit=32768
                dailyStepLimit=50
                apiKey=${encode("unit" + "-token-" + "55667788")}
            """.trimIndent(),
        )
        val emptyStore = store(emptyLegacy)
        assertTrue(emptyStore.load().embeddingReusePrimaryAuth)
        assertTrue(emptyStore.loadEmbeddingConfig().reusePrimaryAuth)

        val customLegacy = directory.resolve("legacy-custom")
        val customKey = "unit" + "-embed-" + "66778899"
        writeEncryptedRaw(
            customLegacy,
            """
                baseUrl=${encode("https://chat.example.test/v1")}
                model=${encode("chat-model")}
                taskStepLimit=12
                dailyTokenLimit=32768
                dailyStepLimit=50
                apiKey=${encode("unit" + "-token-" + "77889900")}
                embeddingEnabled=true
                embeddingBaseUrl=${encode("https://embed.example.test/v1")}
                embeddingModel=${encode("embed-model")}
                embeddingApiKey=${encode(customKey)}
            """.trimIndent(),
        )
        val customStore = store(customLegacy)
        assertFalse(customStore.load().embeddingReusePrimaryAuth)
        assertEquals(customKey, customStore.loadEmbeddingConfig().apiKey)
        assertFalse(customStore.loadEmbeddingConfig().reusePrimaryAuth)
    }

    @Test
    fun `blank key save keeps old key across base url change and clear request removes only embedding key`() {
        val file = directory.resolve("key-preserve")
        val config = store(file)
        val chatKey = "unit" + "-token-" + "88990011"
        val embedKey = "unit" + "-embed-" + "99001122"
        config.save(EncryptedConfigStore.CloudSettings(baseUrl = "https://chat.example.test/v1"), chatKey)
        config.updateEmbeddingConfig(
            EmbeddingConfig(enabled = true, baseUrl = "https://embed.example.test/v1", model = "m", apiKey = embedKey),
        )
        config.updateEmbeddingConfig(
            EmbeddingConfig(enabled = true, baseUrl = "https://other-embed.example.test/v1", model = "m2", apiKey = ""),
        )
        assertEquals(embedKey, store(file).loadEmbeddingConfig().apiKey)
        assertEquals("https://other-embed.example.test/v1", store(file).load().embeddingBaseUrl)
        assertEquals("m2", store(file).load().embeddingModel)

        config.updateEmbeddingConfig(
            EmbeddingConfig(enabled = true, baseUrl = "https://other-embed.example.test/v1", model = "m2", apiKey = "")
                .apply { clearStoredApiKey = true },
        )
        assertEquals("", store(file).loadEmbeddingConfig().apiKey)
        assertEquals(chatKey, store(file).load().apiKey)
    }

    @Test
    fun `404 405 501 enter ten minute cooldown and second probe does not hit network`() {
        val fakeKey = "unit" + "-token-" + "00112233"
        for (code in listOf(404, 405, 501)) {
            val requests = AtomicInteger()
            TestServer { exchange ->
                exchange.readRequestBody()
                requests.incrementAndGet()
                exchange.respondJson(code, "{}")
            }.use { server ->
                var now = 1_000_000L
                val cooldown = EmbeddingEndpointCooldown(ttlMs = 10 * 60 * 1000L, clock = { now })
                val config = EmbeddingConfig(
                    enabled = true,
                    baseUrl = "http://127.0.0.1:${server.port}/v1/chat/completions",
                    model = "embed-cooldown",
                    apiKey = fakeKey,
                )
                val provider = ByokHttpEmbeddingProvider(config, cooldown = cooldown)
                val first = provider.embedBatch(listOf("hello"))
                assertEquals(EmbeddingResult.Failed("http_$code"), first)
                assertEquals(1, requests.get())
                val settings = EncryptedConfigStore.CloudSettings(
                    embeddingEnabled = true,
                    embeddingBaseUrl = "http://127.0.0.1:${server.port}/v1/chat/completions",
                    embeddingModel = "embed-cooldown",
                    embeddingReusePrimaryAuth = false,
                )
                val cooled = EmbeddingConfigResolver.resolve(settings, cooldown)
                assertEquals("embedding_endpoint_unsupported_cooldown", (cooled as EmbeddingResolution.Unavailable).reason)
                val second = provider.embedBatch(listOf("hello"))
                assertEquals(EmbeddingResult.Unavailable("embedding_endpoint_unsupported_cooldown"), second)
                assertEquals(1, requests.get(), "code=$code second probe must not reach network")
                now += 10 * 60 * 1000L + 1
                assertFalse(cooldown.isCooling("http://127.0.0.1:${server.port}/v1", "embed-cooldown"))
                assertTrue(EmbeddingConfigResolver.resolve(settings, cooldown) is EmbeddingResolution.Ready)
            }
        }
    }

    private fun writeEncryptedRaw(file: Path, raw: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, storeKey) }
        val ciphertext = byteArrayOf(cipher.iv.size.toByte()) + cipher.iv + cipher.doFinal(raw.encodeToByteArray())
        Files.write(file, Base64.getEncoder().encode(ciphertext))
    }

    private fun store(file: Path) = EncryptedConfigStore(object : EncryptedConfigStore.Storage {
        override fun read(): ByteArray? = if (Files.exists(file)) Files.readAllBytes(file) else null
        override fun write(bytes: ByteArray) { Files.write(file, bytes) }
        override fun delete() { Files.deleteIfExists(file) }
    }) { storeKey }

    private fun encode(value: String): String = Base64.getEncoder().encodeToString(value.encodeToByteArray())

    private class JdkHttpExchange(
        private val raw: Any,
        private val exchangeClass: Class<*>,
        private val headersClass: Class<*>,
    ) {
        fun readRequestBody(): ByteArray {
            val body = exchangeClass.getMethod("getRequestBody").invoke(raw) as InputStream
            return body.use { it.readBytes() }
        }

        fun respondJson(code: Int, body: String) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            val headers = exchangeClass.getMethod("getResponseHeaders").invoke(raw)
            headersClass.getMethod("set", String::class.java, String::class.java)
                .invoke(headers, "Content-Type", "application/json")
            exchangeClass.getMethod(
                "sendResponseHeaders",
                Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
            ).invoke(raw, code, bytes.size.toLong())
            val output = exchangeClass.getMethod("getResponseBody").invoke(raw) as OutputStream
            output.use { it.write(bytes) }
        }
    }

    private class TestServer(private val handler: (JdkHttpExchange) -> Unit) : AutoCloseable {
        private val executor = Executors.newCachedThreadPool()
        private val serverClass = Class.forName("com.sun.net.httpserver.HttpServer")
        private val exchangeClass = Class.forName("com.sun.net.httpserver.HttpExchange")
        private val headersClass = Class.forName("com.sun.net.httpserver.Headers")
        private val handlerClass = Class.forName("com.sun.net.httpserver.HttpHandler")
        private val server: Any
        val port: Int

        init {
            server = serverClass.getMethod(
                "create",
                InetSocketAddress::class.java,
                Int::class.javaPrimitiveType,
            ).invoke(null, InetSocketAddress("127.0.0.1", 0), 0)
            val proxy = Proxy.newProxyInstance(handlerClass.classLoader, arrayOf(handlerClass)) { _, method, args ->
                if (method.name == "handle" && args != null && args.size == 1 && args[0] != null) {
                    val rawExchange = args[0] as Any
                    runCatching { handler(JdkHttpExchange(rawExchange, exchangeClass, headersClass)) }
                }
                null
            }
            serverClass.getMethod("createContext", String::class.java, handlerClass).invoke(server, "/", proxy)
            serverClass.getMethod("setExecutor", java.util.concurrent.Executor::class.java).invoke(server, executor)
            serverClass.getMethod("start").invoke(server)
            port = (serverClass.getMethod("getAddress").invoke(server) as InetSocketAddress).port
        }

        override fun close() {
            runCatching { serverClass.getMethod("stop", Int::class.javaPrimitiveType).invoke(server, 0) }
            executor.shutdownNow()
        }
    }
}
