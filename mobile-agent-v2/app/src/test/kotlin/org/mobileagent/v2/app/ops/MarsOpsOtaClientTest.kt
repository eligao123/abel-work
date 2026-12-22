package org.mobileagent.v2.app.ops

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.ops.MarsOpsOtaClient.CheckResult
import org.mobileagent.v2.app.ops.MarsOpsOtaClient.DownloadResult
import org.mobileagent.v2.app.ops.MarsOpsOtaClient.ErrorKind
import org.mobileagent.v2.app.ops.MarsOpsOtaClient.OtaRelease
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.File
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger

class MarsOpsOtaClientTest {
    @TempDir
    lateinit var root: File

    private val cache get() = File(root, "ota")
    private val client = MarsOpsOtaClient()
    private val apk = ByteArray(150_000) { (it % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }
    private val release = OtaRelease(
        7, "standard", "debug", 1, "1.0", "abc", sha, apk.size.toLong(),
        "../../untrusted.apk", "更新", 123L, "/api/v1/ota/releases/7/download",
    )

    @Test
    fun computesKnownSha256AndUsesHashToCompareUpdatesAndDowngrades() {
        val local = File(root, "local.apk").apply { writeText("abc") }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", MarsOpsOtaClient.computeFileSha256(local))
        val requests = LinkedBlockingQueue<List<String?>>()
        withServer({ exchange ->
            requests.add(listOf(exchange.method, exchange.uri.toString(), exchange.requestHeader("X-Mars-Ops-Token")))
            exchange.respond(200, metadata(release.copy(sha256 = sha.uppercase())))
        }) { baseUrl ->
            assertEquals(CheckResult.UpToDate(release, sha), check("$baseUrl/", sha.uppercase()))
            assertEquals(CheckResult.UpdateAvailable(release, OTHER_SHA, false), check(baseUrl, OTHER_SHA))
            assertEquals(CheckResult.UpdateAvailable(release, OTHER_SHA, true), check(baseUrl, OTHER_SHA, 2))
            assertEquals(CheckResult.UpdateAvailable(release, "", false), check(baseUrl, ""))
        }
        assertEquals(List(4) { listOf("GET", "/api/v1/ota/latest?flavor=standard&channel=debug", null) }, requests.toList())
    }

    @Test
    fun latestRejectsMalformedMismatchedAndOversizedMetadata() {
        val badReleases = listOf(
            release.copy(flavor = "workstation"),
            release.copy(channel = "release"),
            release.copy(downloadPath = "https://example.test/other.apk"),
            release.copy(downloadPath = "/api/v1/ota/releases/../7/download"),
            release.copy(downloadPath = "/api/v1/ota/releases/8/download"),
            release.copy(downloadPath = "/api/v1/ota/releases/07/download"),
            release.copy(id = 0),
            release.copy(versionCode = 0),
            release.copy(versionName = " "),
            release.copy(sha256 = "bad"),
            release.copy(sizeBytes = 0),
            release.copy(sizeBytes = 250L * 1024 * 1024 + 1),
        )
        val bodies = badReleases.map(::metadata) +
            listOf(metadata(release, ok = false), "{".toByteArray(), ByteArray(256 * 1024 + 1) { 0x20 })
        for (body in bodies) {
            withServer({ it.respond(200, body) }) { baseUrl ->
                assertEquals(CheckResult.Failure(ErrorKind.INVALID_RESPONSE, 200), check(baseUrl, OTHER_SHA))
            }
        }
        withServer({ it.respond(200, bodies.last(), chunked = true) }) { baseUrl ->
            assertEquals(CheckResult.Failure(ErrorKind.INVALID_RESPONSE, 200), check(baseUrl, OTHER_SHA))
        }
    }

    @Test
    fun rejectsInvalidConfigurationBeforeRequestingAndMapsAbsentRelease() {
        val requests = AtomicInteger()
        withServer({ exchange ->
            requests.incrementAndGet()
            exchange.respond(404)
        }) { baseUrl ->
            val disallowed = baseUrl.replace("127.0.0.1", "127.0.0.2")
            assertEquals(CheckResult.Failure(ErrorKind.INVALID_URL), check(disallowed, OTHER_SHA))
            assertEquals(DownloadResult.Failure(ErrorKind.INVALID_URL), client.downloadRelease(disallowed, release, cache))
            assertEquals(CheckResult.Failure(ErrorKind.INVALID_TARGET), client.checkLatest(baseUrl, "", "debug", OTHER_SHA, 1))
            assertEquals(CheckResult.Failure(ErrorKind.INVALID_TARGET), client.checkLatest(baseUrl, "standard", "a&b=c", OTHER_SHA, 1))
            for (invalid in listOf(
                release.copy(downloadPath = "//example.test/api/v1/ota/releases/7/download"),
                release.copy(downloadPath = "/api/v1/ota/releases/8/download"),
                release.copy(sha256 = "x".repeat(64)),
                release.copy(sizeBytes = 0),
                release.copy(sizeBytes = Long.MAX_VALUE),
            )) {
                assertEquals(DownloadResult.Failure(ErrorKind.INVALID_RELEASE), client.downloadRelease(baseUrl, invalid, cache))
            }
            assertEquals(0, requests.get())
            assertFalse(cache.exists())
            assertEquals(CheckResult.NoRelease, check(baseUrl, OTHER_SHA))
            assertEquals(1, requests.get())
        }
    }

    @Test
    fun rejectsRedirectsForBothRequestsWithoutTouchingTheDestination() {
        val forwarded = AtomicInteger()
        withServer({ exchange -> forwarded.incrementAndGet(); exchange.respond(500) }) { target ->
            withServer({ it.respond(302, headers = mapOf("Location" to "$target/forward")) }) { baseUrl ->
                assertEquals(CheckResult.Failure(ErrorKind.REDIRECT_REJECTED, 302), check(baseUrl, OTHER_SHA))
                assertEquals(DownloadResult.Failure(ErrorKind.REDIRECT_REJECTED, 302), client.downloadRelease(baseUrl, release, cache))
                assertCacheEmpty()
            }
        }
        assertEquals(0, forwarded.get())
    }

    @Test
    fun streamsVerifiedApkPublishesAfterProgressAndReusesCacheWithoutNetwork() {
        assertTrue(cache.mkdir())
        val staleApk = File(cache, "stale.apk").apply { writeText("old") }
        val stalePart = File(cache, "stale.apk.part").apply { writeText("partial") }
        val unrelated = File(cache, "notes.txt").apply { writeText("keep") }
        val target = File(cache, "mars-ota-7-${sha.take(12)}.apk")
        val progress = mutableListOf<Long>()
        val requests = LinkedBlockingQueue<URI>()
        withServer({ exchange ->
            requests.add(exchange.uri)
            exchange.respond(200, apk, mapOf("X-Checksum-SHA256" to sha.uppercase()))
        }) { baseUrl ->
            assertEquals(DownloadResult.Success(target, false), client.downloadRelease(baseUrl, release, cache) { downloaded, total ->
                assertEquals(apk.size.toLong(), total)
                assertFalse(target.exists())
                progress.add(downloaded)
            })
        }
        assertEquals(listOf(URI.create(release.downloadPath)), requests.toList())
        assertTrue(progress.size > 1)
        assertTrue(progress.zipWithNext().all { (before, after) -> after > before })
        assertEquals(apk.size.toLong(), progress.last())
        assertArrayEquals(apk, target.readBytes())
        assertEquals(sha, MarsOpsOtaClient.computeFileSha256(target))
        assertFalse(staleApk.exists())
        assertFalse(stalePart.exists())
        assertTrue(unrelated.isFile)
        staleApk.writeText("old again")
        stalePart.writeText("partial again")
        val unexpected = AtomicInteger()
        withServer({ exchange -> unexpected.incrementAndGet(); exchange.respond(500) }) { baseUrl ->
            assertEquals(DownloadResult.Success(target, true), client.downloadRelease(baseUrl, release.copy(sha256 = sha.uppercase()), cache))
        }
        assertEquals(0, unexpected.get())
        assertEquals(setOf(target.name, unrelated.name), cache.list().orEmpty().toSet())
    }

    @Test
    fun mapsReleaseReplacementServerCorruptionAndOtherHttpErrors() {
        for ((status, failure) in listOf(404 to ErrorKind.RELEASE_SUPERSEDED, 409 to ErrorKind.SERVER_ARTIFACT_CORRUPTED, 503 to ErrorKind.HTTP_ERROR)) {
            withServer({ it.respond(status) }) { baseUrl ->
                assertEquals(DownloadResult.Failure(failure, status), client.downloadRelease(baseUrl, release, cache))
                if (status == 503) assertEquals(CheckResult.Failure(failure, status), check(baseUrl, OTHER_SHA))
            }
            assertCacheEmpty()
        }
    }

    @Test
    fun rejectsHeaderMismatchWithoutWritingAndRejectsTamperedBodyAndCache() {
        withServer({ it.respond(200, apk, mapOf("X-Checksum-SHA256" to OTHER_SHA)) }) { baseUrl ->
            assertEquals(
                DownloadResult.Failure(ErrorKind.CHECKSUM_MISMATCH, 200),
                client.downloadRelease(baseUrl, release, cache) { _, _ -> error("progress after invalid header") },
            )
        }
        assertCacheEmpty()
        val tampered = apk.copyOf().apply { this[100] = 0 }
        val target = File(cache, "mars-ota-7-${sha.take(12)}.apk").apply { writeBytes(tampered) }
        assertTrue(target.exists())
        withServer({ it.respond(200, tampered, mapOf("X-Checksum-SHA256" to sha)) }) { baseUrl ->
            assertEquals(DownloadResult.Failure(ErrorKind.CHECKSUM_MISMATCH, 200), client.downloadRelease(baseUrl, release, cache))
        }
        assertCacheEmpty()
    }

    @Test
    fun rejectsShortAndOverlongStreamsAndDeletesTemporaryFiles() {
        for ((body, chunked) in listOf(apk + 1.toByte() to true, apk.copyOf(apk.size - 1) to true, apk + 1.toByte() to false)) {
            withServer({ it.respond(200, body, chunked = chunked) }) { baseUrl ->
                assertEquals(DownloadResult.Failure(ErrorKind.SIZE_MISMATCH, 200), client.downloadRelease(baseUrl, release, cache))
            }
            assertCacheEmpty()
        }
    }

    @Test
    fun cancellationDuringDownloadRemovesPartAndLeavesNoInstallableApk() {
        var cancelled = false
        var lastProgress = 0L
        withServer({ it.respond(200, apk) }) { baseUrl ->
            val result = client.downloadRelease(baseUrl, release, cache, isCancelled = { cancelled }) { downloaded, _ ->
                lastProgress = downloaded
                assertTrue(cache.list().orEmpty().single().endsWith(".apk.part"))
                cancelled = true
            }
            assertEquals(DownloadResult.Failure(ErrorKind.CANCELLED), result)
        }
        assertTrue(lastProgress in 1 until apk.size.toLong())
        assertCacheEmpty()
    }

    @Test
    fun neverReusesSymlinkTargetAndDoesNotFollowLinksDuringCleanup() {
        assertTrue(cache.mkdir())
        val outside = File(root, "outside.apk").apply { writeBytes(apk) }
        val target = File(cache, "mars-ota-7-${sha.take(12)}.apk")
        Files.createSymbolicLink(target.toPath(), outside.toPath())
        val stale = File(cache, "stale.apk.part")
        Files.createSymbolicLink(stale.toPath(), outside.toPath())
        withServer({ it.respond(200, apk) }) { baseUrl ->
            assertEquals(DownloadResult.Success(target, false), client.downloadRelease(baseUrl, release, cache))
        }
        assertArrayEquals(apk, outside.readBytes())
        assertFalse(Files.isSymbolicLink(target.toPath()))
        assertFalse(Files.isSymbolicLink(stale.toPath()))
    }

    @Test
    fun sendsOptionalAuthTokenAndMapsUnauthorizedForCheckAndDownload() {
        val seenTokens = java.util.Collections.synchronizedList(mutableListOf<String?>())
        withServer({ exchange ->
            val provided = exchange.requestHeader("X-Mars-Ops-Token")
            seenTokens.add(provided)
            if (provided != "secret-ota-token") {
                exchange.respond(401)
                return@withServer
            }
            if (exchange.uri.path.endsWith("/latest")) {
                exchange.respond(200, metadata(release))
            } else {
                exchange.respond(200, apk, mapOf("X-Checksum-SHA256" to sha))
            }
        }) { baseUrl ->
            assertEquals(
                CheckResult.Failure(ErrorKind.UNAUTHORIZED, 401),
                client.checkLatest(baseUrl, "standard", "debug", OTHER_SHA, 1, token = "   "),
            )
            assertEquals(
                CheckResult.Failure(ErrorKind.UNAUTHORIZED, 401),
                client.checkLatest(baseUrl, "standard", "debug", OTHER_SHA, 1, token = "bad\ntoken"),
            )
            assertEquals(
                DownloadResult.Failure(ErrorKind.UNAUTHORIZED, 401),
                client.downloadRelease(baseUrl, release, cache, token = "wrong"),
            )

            assertEquals(
                CheckResult.UpdateAvailable(release, OTHER_SHA, false),
                client.checkLatest(baseUrl, "standard", "debug", OTHER_SHA, 1, token = "  secret-ota-token "),
            )
            val downloaded = client.downloadRelease(baseUrl, release, cache, token = "secret-ota-token")
            assertTrue(downloaded is DownloadResult.Success)
            assertArrayEquals(apk, (downloaded as DownloadResult.Success).file.readBytes())
        }
        assertEquals(listOf(null, null, "wrong", "secret-ota-token", "secret-ota-token"), seenTokens.toList())
    }

    private fun check(baseUrl: String, localSha: String, installedVersion: Int = 1) =
        client.checkLatest(baseUrl, "standard", "debug", localSha, installedVersion)

    private fun assertCacheEmpty() = assertEquals(emptyList<String>(), cache.list().orEmpty().toList())

    private fun metadata(release: OtaRelease, ok: Boolean = true): ByteArray = StrictJsonCodec.encode(
        mapOf("ok" to ok, "release" to mapOf(
            "id" to release.id, "flavor" to release.flavor, "channel" to release.channel,
            "version_code" to release.versionCode, "version_name" to release.versionName,
            "git_sha" to release.gitSha, "sha256" to release.sha256, "size_bytes" to release.sizeBytes,
            "filename" to release.filename, "changelog" to release.changelog,
            "published_at_ms" to release.publishedAtMs, "download_path" to release.downloadPath,
        )),
    ).toByteArray()

    // Load the JDK module at runtime because Kotlin unit tests use AGP's Android boot classpath.
    private fun withServer(handler: (LoopbackExchange) -> Unit, test: (String) -> Unit) {
        val serverClass = Class.forName("com.sun.net.httpserver.HttpServer")
        val handlerClass = Class.forName("com.sun.net.httpserver.HttpHandler")
        val server = serverClass.getMethod("create", InetSocketAddress::class.java, Int::class.java)
            .invoke(null, InetSocketAddress("127.0.0.1", 0), 0)
        val contextHandler = Proxy.newProxyInstance(handlerClass.classLoader, arrayOf(handlerClass)) { _, method, args ->
            check(method.name == "handle")
            LoopbackExchange(args.single()).use(handler)
            null
        }
        try {
            serverClass.getMethod("createContext", String::class.java, handlerClass).invoke(server, "/", contextHandler)
            serverClass.getMethod("start").invoke(server)
            val address = serverClass.getMethod("getAddress").invoke(server) as InetSocketAddress
            test("http://127.0.0.1:${address.port}")
        } finally {
            serverClass.getMethod("stop", Int::class.java).invoke(server, 0)
        }
    }

    private class LoopbackExchange(private val exchange: Any) : AutoCloseable {
        private val api = Class.forName("com.sun.net.httpserver.HttpExchange")
        private val headersApi = Class.forName("com.sun.net.httpserver.Headers")
        val method: String get() = api.getMethod("getRequestMethod").invoke(exchange) as String
        val uri: URI get() = api.getMethod("getRequestURI").invoke(exchange) as URI

        fun requestHeader(name: String): String? {
            val headers = api.getMethod("getRequestHeaders").invoke(exchange)
            return headersApi.getMethod("getFirst", String::class.java).invoke(headers, name) as String?
        }

        fun respond(status: Int, bytes: ByteArray = byteArrayOf(), headers: Map<String, String> = emptyMap(), chunked: Boolean = false) {
            val responseHeaders = api.getMethod("getResponseHeaders").invoke(exchange)
            val addHeader = headersApi.getMethod("add", String::class.java, String::class.java)
            for ((name, value) in headers) addHeader.invoke(responseHeaders, name, value)
            val length = when {
                chunked -> 0L
                bytes.isEmpty() -> -1L
                else -> bytes.size.toLong()
            }
            api.getMethod("sendResponseHeaders", Int::class.java, Long::class.java).invoke(exchange, status, length)
            if (bytes.isNotEmpty()) {
                val body = api.getMethod("getResponseBody").invoke(exchange) as OutputStream
                body.use { it.write(bytes) }
            }
        }

        override fun close() {
            api.getMethod("close").invoke(exchange)
        }
    }

    companion object {
        private val OTHER_SHA = "0".repeat(64)
    }
}
