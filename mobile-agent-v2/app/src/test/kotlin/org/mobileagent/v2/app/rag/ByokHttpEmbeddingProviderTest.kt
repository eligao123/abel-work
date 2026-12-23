package org.mobileagent.v2.app.rag

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Exercises ByokHttpEmbeddingProvider against the JDK's com.sun.net.httpserver.HttpServer
 * on 127.0.0.1:0. The Android unit-test compile classpath does not expose JDK's
 * jdk.httpserver module directly, so the JDK server is loaded reflectively at runtime.
 */
class ByokHttpEmbeddingProviderTest {

    private class JdkHttpExchange(
        private val raw: Any,
        private val exchangeClass: Class<*>,
        private val headersClass: Class<*>,
    ) {
        val requestPath: String
            get() = (exchangeClass.getMethod("getRequestURI").invoke(raw) as URI).path

        fun requestHeader(name: String): String? {
            val headers = exchangeClass.getMethod("getRequestHeaders").invoke(raw)
            return headersClass.getMethod("getFirst", String::class.java).invoke(headers, name) as? String
        }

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

    private class TestServer(
        private val handler: (JdkHttpExchange) -> Unit,
    ) : AutoCloseable {
        private val executor = Executors.newCachedThreadPool()
        private val serverClass = Class.forName("com.sun.net.httpserver.HttpServer")
        private val exchangeClass = Class.forName("com.sun.net.httpserver.HttpExchange")
        private val headersClass = Class.forName("com.sun.net.httpserver.Headers")
        private val handlerClass = Class.forName("com.sun.net.httpserver.HttpHandler")
        private val server: Any
        val port: Int

        init {
            val create = serverClass.getMethod(
                "create",
                InetSocketAddress::class.java,
                Int::class.javaPrimitiveType,
            )
            server = create.invoke(null, InetSocketAddress("127.0.0.1", 0), 0)
            val proxy = Proxy.newProxyInstance(
                handlerClass.classLoader,
                arrayOf(handlerClass),
            ) { _, method, args ->
                if (method.name == "handle" && args != null && args.size == 1 && args[0] != null) {
                    val rawExchange = args[0] as Any
                    runCatching {
                        handler(JdkHttpExchange(rawExchange, exchangeClass, headersClass))
                    }
                }
                null
            }
            serverClass.getMethod("createContext", String::class.java, handlerClass)
                .invoke(server, "/", proxy)
            serverClass.getMethod("setExecutor", java.util.concurrent.Executor::class.java)
                .invoke(server, executor)
            serverClass.getMethod("start").invoke(server)
            port = (serverClass.getMethod("getAddress").invoke(server) as InetSocketAddress).port
        }

        override fun close() {
            runCatching {
                serverClass.getMethod("stop", Int::class.javaPrimitiveType).invoke(server, 0)
            }
            executor.shutdownNow()
        }
    }

    @Test
    fun sendsOpenAiCompatibleBatchAndRestoresOrderByIndex() {
        val fakeKey = "unit" + "-token-" + "99887766"
        val capturedPath = arrayOfNulls<String>(1)
        val capturedAuth = arrayOfNulls<String>(1)
        val capturedModel = arrayOfNulls<String>(1)
        val capturedInput = ArrayList<String>()
        TestServer { exchange ->
            capturedPath[0] = exchange.requestPath
            capturedAuth[0] = exchange.requestHeader("Authorization")
            val request = StrictJsonCodec().parseObject(
                exchange.readRequestBody().toString(Charsets.UTF_8),
            )
            capturedModel[0] = request["model"] as? String
            @Suppress("UNCHECKED_CAST")
            capturedInput.addAll(request["input"] as List<String>)
            exchange.respondJson(
                200,
                """{"object":"list","model":"embed-test","data":[""" +
                    """{"object":"embedding","index":2,"embedding":[0.0,0.0,1.0]},""" +
                    """{"object":"embedding","index":0,"embedding":[1.0,0.0,0.0]},""" +
                    """{"object":"embedding","index":1,"embedding":[0.0,1.0,0.0]}""" +
                    """]}""",
            )
        }.use { server ->
            val provider = ByokHttpEmbeddingProvider(
                EmbeddingConfig(
                    enabled = true,
                    baseUrl = "http://127.0.0.1:${server.port}/v1/",
                    model = "embed-test",
                    apiKey = fakeKey,
                ),
            )
            val result = provider.embedBatch(listOf("alpha", "beta", "gamma"))
            assertTrue(result is EmbeddingResult.Success)
            val success = result as EmbeddingResult.Success
            assertEquals(3, success.dim)
            assertEquals(3, success.vectors.size)
            assertEquals(listOf(1f, 0f, 0f), success.vectors[0].toList())
            assertEquals(listOf(0f, 1f, 0f), success.vectors[1].toList())
            assertEquals(listOf(0f, 0f, 1f), success.vectors[2].toList())
            assertEquals(3, provider.dim)
            assertEquals("embed-test", provider.modelId)
            assertEquals("/v1/embeddings", capturedPath[0])
            assertEquals("Bearer $fakeKey", capturedAuth[0])
            assertEquals("embed-test", capturedModel[0])
            assertEquals(listOf("alpha", "beta", "gamma"), capturedInput)
            assertTrue(provider.isOffline)
        }
    }

    @Test
    fun normalizesRootAndAlreadyVersionedBaseUrlsAndSplitsBatches() {
        val fakeKey = "unit" + "-token-" + "55667788"
        val paths = ArrayList<String>()
        val batchSizes = ArrayList<Int>()
        TestServer { exchange ->
            paths.add(exchange.requestPath)
            val request = StrictJsonCodec().parseObject(
                exchange.readRequestBody().toString(Charsets.UTF_8),
            )
            @Suppress("UNCHECKED_CAST")
            val input = request["input"] as List<String>
            batchSizes.add(input.size)
            val data = input.indices.joinToString(",") { index ->
                """{"index":$index,"embedding":[1.0,0.0]}"""
            }
            exchange.respondJson(200, """{"data":[$data]}""")
        }.use { server ->
            val provider = ByokHttpEmbeddingProvider(
                EmbeddingConfig(
                    enabled = true,
                    baseUrl = "http://127.0.0.1:${server.port}",
                    model = "m",
                    apiKey = fakeKey,
                    maxBatchSize = 2,
                ),
            )
            val result = provider.embedBatch(listOf("a", "b", "c"))
            assertTrue(result is EmbeddingResult.Success)
            assertEquals(listOf("/v1/embeddings", "/v1/embeddings"), paths)
            assertEquals(listOf(2, 1), batchSizes)
            assertEquals(2, (result as EmbeddingResult.Success).dim)
            assertEquals(3, result.vectors.size)

            val secondProvider = ByokHttpEmbeddingProvider(
                EmbeddingConfig(
                    enabled = true,
                    baseUrl = "http://127.0.0.1:${server.port}/v1/embeddings/",
                    model = "m",
                    apiKey = fakeKey,
                ),
            )
            val second = secondProvider.embedBatch(listOf("d"))
            assertTrue(second is EmbeddingResult.Success)
            assertEquals("/v1/embeddings", paths.last())
        }
    }

    @Test
    fun emptyConfigAndInsecureRemoteHttpReturnUnavailableWithoutAnyRequest() {
        val requests = AtomicInteger(0)
        val factory: (java.net.URL) -> java.net.HttpURLConnection = {
            requests.incrementAndGet()
            throw AssertionError("network must not be touched")
        }
        val disabled = ByokHttpEmbeddingProvider(
            EmbeddingConfig(enabled = false, baseUrl = "http://127.0.0.1:1", model = "m"),
            connectionFactory = factory,
        )
        assertEquals("disabled", (disabled.embedBatch(listOf("x")) as EmbeddingResult.Unavailable).reason)

        val missingBase = ByokHttpEmbeddingProvider(
            EmbeddingConfig(enabled = true, baseUrl = "", model = "m"),
            connectionFactory = factory,
        )
        assertEquals("base_url_missing", (missingBase.embedBatch(listOf("x")) as EmbeddingResult.Unavailable).reason)

        val missingModel = ByokHttpEmbeddingProvider(
            EmbeddingConfig(enabled = true, baseUrl = "https://example.invalid/v1", model = ""),
            connectionFactory = factory,
        )
        assertEquals("model_missing", (missingModel.embedBatch(listOf("x")) as EmbeddingResult.Unavailable).reason)

        val missingRemoteKey = ByokHttpEmbeddingProvider(
            EmbeddingConfig(enabled = true, baseUrl = "https://example.invalid/v1", model = "m", apiKey = ""),
            connectionFactory = factory,
        )
        assertEquals(
            "api_key_missing",
            (missingRemoteKey.embedBatch(listOf("x")) as EmbeddingResult.Unavailable).reason,
        )

        val fakeKey = "unit" + "-token-" + "REJECT-ME"
        val insecure = ByokHttpEmbeddingProvider(
            EmbeddingConfig(
                enabled = true,
                baseUrl = "http://example.invalid/v1",
                model = "m",
                apiKey = fakeKey,
            ),
            connectionFactory = factory,
        )
        val insecureResult = insecure.embedBatch(listOf("x"))
        assertTrue(insecureResult is EmbeddingResult.Unavailable)
        val insecureUnavailable = insecureResult as EmbeddingResult.Unavailable
        assertTrue(insecureUnavailable.reason.contains("insecure_http_endpoint"))
        assertFalse(insecureUnavailable.reason.contains(fakeKey))
        assertEquals(0, requests.get())
    }

    @Test
    fun httpErrorsMalformedJsonAndTimeoutReturnFailedWithoutLeakingApiKey() {
        val fakeKey = "unit" + "-token-" + "SECRET-1234"
        val mode = arrayOf("401")
        val server = TestServer { exchange ->
            exchange.readRequestBody()
            when (mode[0]) {
                "401" -> exchange.respondJson(401, """{"error":"bad key $fakeKey"}""")
                "500" -> exchange.respondJson(500, """{"error":"server exploded"}""")
                "badjson" -> exchange.respondJson(200, """{"data": [""")
                "noidx" -> exchange.respondJson(200, """{"data":[{"embedding":[1.0]},{"embedding":[2.0]}]}""")
                "timeout" -> {
                    try {
                        Thread.sleep(1800)
                    } catch (_: InterruptedException) {
                        // Server is shutting down; no response is needed.
                    }
                    runCatching { exchange.respondJson(200, """{"data":[]}""") }
                }
                "dim3" -> exchange.respondJson(200, """{"data":[{"index":0,"embedding":[1.0,2.0,3.0]}]}""")
            }
        }
        server.use {
            fun provider(timeoutMs: Int = 8000, initialDim: Int = 0): ByokHttpEmbeddingProvider =
                ByokHttpEmbeddingProvider(
                    EmbeddingConfig(
                        enabled = true,
                        baseUrl = "http://127.0.0.1:${server.port}/v1",
                        model = "m",
                        apiKey = fakeKey,
                        timeoutMs = timeoutMs,
                    ),
                    initialDim = initialDim,
                )

            mode[0] = "401"
            val r401 = provider().embedBatch(listOf("x"))
            assertTrue(r401 is EmbeddingResult.Failed)
            assertEquals("http_401", (r401 as EmbeddingResult.Failed).reason)
            assertFalse(r401.reason.contains(fakeKey))

            mode[0] = "500"
            val r500 = provider().embedBatch(listOf("x"))
            assertTrue(r500 is EmbeddingResult.Failed)
            assertEquals("http_500", (r500 as EmbeddingResult.Failed).reason)
            assertFalse(r500.reason.contains(fakeKey))

            mode[0] = "badjson"
            val badJson = provider().embedBatch(listOf("x"))
            assertTrue(badJson is EmbeddingResult.Failed)
            assertEquals("invalid_response", (badJson as EmbeddingResult.Failed).reason)
            assertFalse(badJson.reason.contains(fakeKey))

            mode[0] = "noidx"
            val noIndex = provider().embedBatch(listOf("x"))
            assertTrue(noIndex is EmbeddingResult.Failed)
            assertEquals("invalid_response", (noIndex as EmbeddingResult.Failed).reason)

            mode[0] = "timeout"
            val started = System.nanoTime()
            val timeout = provider(timeoutMs = 1000).embedBatch(listOf("x"))
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(timeout is EmbeddingResult.Failed)
            assertEquals("timeout", (timeout as EmbeddingResult.Failed).reason)
            assertTrue(elapsedMs < 1700)
            assertFalse(timeout.reason.contains(fakeKey))

            mode[0] = "dim3"
            val mismatch = provider(initialDim = 4).embedBatch(listOf("x"))
            assertTrue(mismatch is EmbeddingResult.Failed)
            assertEquals("dimension_mismatch", (mismatch as EmbeddingResult.Failed).reason)
            assertFalse(mismatch.reason.contains(fakeKey))

            val inferred = provider(initialDim = 0).embedBatch(listOf("x"))
            assertTrue(inferred is EmbeddingResult.Success)
            assertEquals(3, (inferred as EmbeddingResult.Success).dim)
        }
    }
}
