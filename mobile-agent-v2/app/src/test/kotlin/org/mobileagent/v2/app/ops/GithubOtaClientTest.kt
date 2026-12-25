package org.mobileagent.v2.app.ops

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.Executors

class GithubOtaClientTest {

    @Test
    fun normalizeRepoSlugAcceptsOwnerRepoAndGithubUrlsAndRejectsInvalidPaths() {
        assertEquals("owner/repo", GithubOtaClient.normalizeRepoSlug("owner/repo"))
        assertEquals("owner/repo", GithubOtaClient.normalizeRepoSlug("https://github.com/owner/repo.git"))
        assertEquals("owner/repo", GithubOtaClient.normalizeRepoSlug("https://github.com/owner/repo/"))
        assertNull(GithubOtaClient.normalizeRepoSlug("https://evil.example.com/owner/repo"))
        assertNull(GithubOtaClient.normalizeRepoSlug("owner/../repo"))
        assertNull(GithubOtaClient.normalizeRepoSlug("only-owner"))
    }

    @Test
    fun checkLatestAndDownloadFollowsCrossHostRedirectsStrippingAuthAndVerifiesSha256(@TempDir tempDir: Path) {
        val apkBytes = "FAKE_ANDROID_APK_PAYLOAD_FOR_GITHUB_OTA_TEST_123456".toByteArray(Charsets.UTF_8)
        val apkSha256 = sha256Hex(apkBytes)
        val cdnAuthSeen = Collections.synchronizedList(mutableListOf<String?>())
        val apiAuthSeen = Collections.synchronizedList(mutableListOf<String?>())

        val cdnServer = MiniHttpServer { path, headers ->
            cdnAuthSeen += headers["authorization"]
            when (path) {
                "/cdn/app-workstation-debug.apk" -> HttpReply(200, body = apkBytes)
                "/cdn/ota-manifest.json" -> {
                    val manifest = """
                        {
                          "flavor":"workstation",
                          "channel":"debug",
                          "version_code":2,
                          "version_name":"0.2.0-GH",
                          "git_sha":"0e0b796",
                          "sha256":"$apkSha256",
                          "size_bytes":${apkBytes.size},
                          "filename":"app-workstation-debug.apk",
                          "changelog":"GitHub CI release test",
                          "published_at_ms":1733500000000
                        }
                    """.trimIndent().toByteArray(Charsets.UTF_8)
                    HttpReply(200, body = manifest)
                }
                else -> HttpReply(404)
            }
        }

        lateinit var apiBase: String
        val cdnBase = "http://localhost:${cdnServer.port}" // distinct hostname to test cross-host stripping!
        val apiServer = MiniHttpServer { path, headers ->
            when (path) {
                "/repos/owner/repo/releases/tags/ota-workstation-debug" -> {
                    apiAuthSeen += headers["authorization"]
                    val body = """
                        {
                          "id": 9001,
                          "tag_name": "ota-workstation-debug",
                          "body": "Release body",
                          "assets": [
                            {"name": "ota-manifest.json", "url": "$apiBase/repos/owner/repo/releases/assets/10"},
                            {"name": "app-workstation-debug.apk", "url": "$apiBase/repos/owner/repo/releases/assets/11"}
                          ]
                        }
                    """.trimIndent().toByteArray(Charsets.UTF_8)
                    HttpReply(200, body = body)
                }
                "/repos/owner/repo/releases/assets/10" -> {
                    apiAuthSeen += headers["authorization"]
                    HttpReply(302, headers = mapOf("Location" to "$cdnBase/cdn/ota-manifest.json"))
                }
                "/repos/owner/repo/releases/assets/11" -> {
                    apiAuthSeen += headers["authorization"]
                    HttpReply(302, headers = mapOf("Location" to "$cdnBase/cdn/app-workstation-debug.apk"))
                }
                "/repos/evil/repo/releases/tags/ota-workstation-debug" -> {
                    HttpReply(302, headers = mapOf("Location" to "http://evil.example.com/payload.apk"))
                }
                else -> HttpReply(404)
            }
        }
        apiBase = "http://127.0.0.1:${apiServer.port}"

        try {
            val client = GithubOtaClient(
                maxApkBytes = 1024 * 1024,
                apiBaseUrl = apiBase,
                allowedHosts = setOf("127.0.0.1", "localhost"),
                requireHttps = false,
            )

            // 1. Check when installed SHA differs -> UpdateAvailable
            val check = client.checkLatest(
                repoSlug = "owner/repo",
                flavor = "workstation",
                channel = "debug",
                installedApkSha256 = "0".repeat(64),
                installedVersionCode = 1,
                token = "ghp_secret_test_token",
            ) as MarsOpsOtaClient.CheckResult.UpdateAvailable
            assertEquals(9001L, check.release.id)
            assertEquals("0.2.0-GH", check.release.versionName)
            assertEquals(apkSha256, check.release.sha256)
            assertFalse(check.isVersionCodeDowngrade)

            // 2. Download APK -> verified + cross-host redirect stripped Authorization header
            val cacheDir = tempDir.resolve("ota").toFile()
            val firstDl = client.downloadRelease(check.release, cacheDir, token = "ghp_secret_test_token")
                as MarsOpsOtaClient.DownloadResult.Success
            assertFalse(firstDl.reusedCache)
            assertEquals(apkSha256, sha256Hex(firstDl.file.readBytes()))

            // API received Bearer token; CDN (localhost vs 127.0.0.1) received NULL Authorization!
            assertTrue(apiAuthSeen.isNotEmpty() && apiAuthSeen.all { it == "Bearer ghp_secret_test_token" })
            assertTrue(cdnAuthSeen.isNotEmpty() && cdnAuthSeen.all { it == null })

            // 3. Second download reuses verified cache
            val secondDl = client.downloadRelease(check.release, cacheDir, token = "ghp_secret_test_token")
                as MarsOpsOtaClient.DownloadResult.Success
            assertTrue(secondDl.reusedCache)

            // 4. Matching SHA-256 -> UpToDate
            val upToDate = client.checkLatest("owner/repo", "workstation", "debug", apkSha256, 2)
            assertTrue(upToDate is MarsOpsOtaClient.CheckResult.UpToDate)

            // 5. Redirect to untrusted host rejected cleanly
            val evilCheck = client.checkLatest("evil/repo", "workstation", "debug", apkSha256, 1)
                as MarsOpsOtaClient.CheckResult.Failure
            assertEquals(MarsOpsOtaClient.ErrorKind.REDIRECT_REJECTED, evilCheck.kind)

            // 6. Tampered SHA-256 fails checksum check
            val badRelease = check.release.copy(sha256 = "f".repeat(64))
            val badDl = client.downloadRelease(badRelease, cacheDir) as MarsOpsOtaClient.DownloadResult.Failure
            assertEquals(MarsOpsOtaClient.ErrorKind.CHECKSUM_MISMATCH, badDl.kind)
        } finally {
            apiServer.close()
            cdnServer.close()
        }
    }

    @Test
    fun checkLatestReturnsNoReleaseWhenManifestAssetIsMissing() {
        val result = checkLatestForManifest(
            manifest = validManifest(),
            includeManifestAsset = false,
            apkAssets = listOf("app-standard-debug.apk" to "http://127.0.0.1:1/other.apk"),
        )

        assertEquals(MarsOpsOtaClient.CheckResult.NoRelease, result)
    }

    @Test
    fun checkLatestFailsWhenTargetFlavorApkIsMissingInsteadOfSelectingAnotherFlavor() {
        val result = checkLatestForManifest(
            manifest = validManifest(),
            apkAssets = listOf("app-standard-debug.apk" to "http://127.0.0.1:1/other.apk"),
        )

        assertInvalidResponse(result)
    }

    @Test
    fun checkLatestFailsClosedForMismatchedManifestAndInvalidMetadata() {
        val invalidManifests = listOf(
            validManifest().replace("\"flavor\":\"workstation\"", "\"flavor\":\"standard\""),
            validManifest().replace("\"channel\":\"debug\"", "\"channel\":\"release\""),
            validManifest().replace("\"sha256\":\"${"a".repeat(64)}\"", "\"sha256\":\"invalid\""),
            validManifest().replace("\"size_bytes\":128", "\"size_bytes\":2049"),
        )

        invalidManifests.forEach { manifest ->
            assertInvalidResponse(
                checkLatestForManifest(
                    manifest = manifest,
                    apkAssets = listOf("app-workstation-debug.apk" to "http://127.0.0.1:1/target.apk"),
                    maxApkBytes = 2048,
                ),
            )
        }
    }

    @Test
    fun checkLatestRejectsApkAssetOnNonAllowlistedHost() {
        val result = checkLatestForManifest(
            manifest = validManifest(),
            apkAssets = listOf("app-workstation-debug.apk" to "https://evil.example.com/app.apk"),
        )

        assertInvalidResponse(result)
    }

    @Test
    fun directPublicReleaseCheckAndDownloadBypassApiRateLimitsAndRejectUnsafeFilename(@TempDir tempDir: Path) {
        val apkBytes = "DIRECT_PUBLIC_RELEASE_APK_PAYLOAD_987654".toByteArray(Charsets.UTF_8)
        val apkSha256 = sha256Hex(apkBytes)
        var apiHits = 0
        var directManifestBody = """
            {
              "flavor":"public-beta",
              "channel":"release",
              "version_code":3050099,
              "version_name":"3.5.0",
              "git_sha":"4c692ac",
              "sha256":"$apkSha256",
              "size_bytes":${apkBytes.size},
              "filename":"abel-work-v3.5.0-arm64.apk",
              "changelog":"Direct release check",
              "published_at_ms":1798138936688
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        var directManifestStatus = 200

        val cdnServer = MiniHttpServer { path, _ ->
            if (path == "/cdn/abel-work-v3.5.0-arm64.apk") HttpReply(200, body = apkBytes)
            else HttpReply(404)
        }
        val directServer = MiniHttpServer { path, _ ->
            when (path) {
                "/owner/repo/releases/download/ota-public-beta-release/ota-manifest.json" ->
                    HttpReply(directManifestStatus, body = if (directManifestStatus == 200) directManifestBody else ByteArray(0))
                "/owner/repo/releases/download/ota-public-beta-release/abel-work-v3.5.0-arm64.apk" ->
                    HttpReply(302, headers = mapOf("Location" to "http://localhost:${cdnServer.port}/cdn/abel-work-v3.5.0-arm64.apk"))
                else -> HttpReply(404)
            }
        }
        val apiServer = MiniHttpServer { _, _ ->
            apiHits++
            HttpReply(403, headers = mapOf("X-RateLimit-Remaining" to "0"))
        }

        try {
            val client = GithubOtaClient(
                maxApkBytes = 1024 * 1024,
                apiBaseUrl = "http://127.0.0.1:${apiServer.port}",
                allowedHosts = setOf("127.0.0.1", "localhost"),
                requireHttps = false,
                directReleaseBaseUrl = "http://127.0.0.1:${directServer.port}",
            )

            // 1. Anonymous check uses direct release download URL, bypassing api.github.com completely.
            val update = client.checkLatest(
                repoSlug = "owner/repo",
                flavor = "public-beta",
                channel = "release",
                installedApkSha256 = "0".repeat(64),
                installedVersionCode = 3040001,
                token = null,
            ) as MarsOpsOtaClient.CheckResult.UpdateAvailable
            assertEquals(0, apiHits)
            assertEquals(3050099, update.release.versionCode)
            assertEquals("3.5.0", update.release.versionName)
            assertFalse(update.isVersionCodeDowngrade)

            // 2. Download follows 302 redirect to CDN and verifies SHA-256.
            val dl = client.downloadRelease(update.release, tempDir.resolve("ota-direct").toFile())
                as MarsOpsOtaClient.DownloadResult.Success
            assertEquals(apkSha256, sha256Hex(dl.file.readBytes()))

            // 3. Matching SHA returns UpToDate with zero API hits.
            val upToDate = client.checkLatest("owner/repo", "public-beta", "release", apkSha256, 3050099)
            assertTrue(upToDate is MarsOpsOtaClient.CheckResult.UpToDate)
            assertEquals(0, apiHits)

            // 4. 404 returns NoRelease with zero API hits.
            directManifestStatus = 404
            val noRelease = client.checkLatest("owner/repo", "public-beta", "release", apkSha256, 3050099)
            assertEquals(MarsOpsOtaClient.CheckResult.NoRelease, noRelease)
            assertEquals(0, apiHits)

            // 5. Unsafe filenames fail closed with INVALID_RESPONSE.
            directManifestStatus = 200
            for (badName in listOf("../evil.apk", "sub/app.apk", "notes.txt")) {
                directManifestBody = """
                    {"flavor":"public-beta","channel":"release","version_code":3050099,"version_name":"3.5.0","sha256":"$apkSha256","size_bytes":${apkBytes.size},"filename":"$badName"}
                """.trimIndent().toByteArray(Charsets.UTF_8)
                val bad = client.checkLatest("owner/repo", "public-beta", "release", "0".repeat(64), 3040001)
                assertEquals(MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.INVALID_RESPONSE, 200), bad)
            }

            // 6. Tokened request uses API server, and 403 with X-RateLimit-Remaining: 0 maps to HTTP 429.
            val rateLimited = client.checkLatest(
                repoSlug = "owner/repo",
                flavor = "public-beta",
                channel = "release",
                installedApkSha256 = "0".repeat(64),
                installedVersionCode = 3040001,
                token = "ghp_test_token",
            )
            assertEquals(1, apiHits)
            assertEquals(MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.HTTP_ERROR, 429), rateLimited)
        } finally {
            apiServer.close()
            directServer.close()
            cdnServer.close()
        }
    }

    private fun checkLatestForManifest(
        manifest: String?,
        apkAssets: List<Pair<String, String>>,
        includeManifestAsset: Boolean = true,
        maxApkBytes: Long = 4096,
    ): MarsOpsOtaClient.CheckResult {
        lateinit var apiBase: String
        val server = MiniHttpServer { path, _ ->
            when (path) {
                "/repos/owner/repo/releases/tags/ota-workstation-debug" -> {
                    val assets = buildList {
                        if (includeManifestAsset) {
                            add("{\"name\":\"ota-manifest.json\",\"browser_download_url\":\"$apiBase/manifest\"}")
                        }
                        apkAssets.forEach { (name, url) ->
                            add("{\"name\":\"$name\",\"browser_download_url\":\"$url\"}")
                        }
                    }.joinToString(",")
                    HttpReply(200, body = """{"id":9002,"body":"","assets":[$assets]}""".toByteArray())
                }
                "/manifest" -> manifest?.let { HttpReply(200, body = it.toByteArray()) } ?: HttpReply(404)
                else -> HttpReply(404)
            }
        }
        apiBase = "http://127.0.0.1:${server.port}"

        return try {
            GithubOtaClient(
                maxApkBytes = maxApkBytes,
                apiBaseUrl = apiBase,
                allowedHosts = setOf("127.0.0.1"),
                requireHttps = false,
            ).checkLatest("owner/repo", "workstation", "debug", "0".repeat(64), 1)
        } finally {
            server.close()
        }
    }

    private fun validManifest(): String =
        """{"flavor":"workstation","channel":"debug","version_code":2,"version_name":"0.2.0","sha256":"${"a".repeat(64)}","size_bytes":128,"filename":"app-workstation-debug.apk"}"""

    private fun assertInvalidResponse(result: MarsOpsOtaClient.CheckResult) {
        assertEquals(
            MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.INVALID_RESPONSE),
            result,
        )
    }

    private data class HttpReply(
        val status: Int,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0),
    )

    private class MiniHttpServer(
        private val handler: (path: String, headers: Map<String, String>) -> HttpReply,
    ) : Closeable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()
        val port: Int get() = server.localPort

        init {
            pool.execute {
                while (!server.isClosed) {
                    val socket = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    pool.execute {
                        socket.use { s ->
                            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                            val requestLine = reader.readLine() ?: return@execute
                            val path = requestLine.split(' ').getOrNull(1).orEmpty().substringBefore('?')
                            val headers = linkedMapOf<String, String>()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                val colon = line.indexOf(':')
                                if (colon > 0) {
                                    headers[line.substring(0, colon).trim().lowercase()] =
                                        line.substring(colon + 1).trim()
                                }
                            }
                            val reply = handler(path, headers)
                            val out = s.getOutputStream()
                            val head = buildString {
                                append("HTTP/1.1 ").append(reply.status).append(" OK\r\n")
                                append("Content-Length: ").append(reply.body.size).append("\r\n")
                                append("Connection: close\r\n")
                                reply.headers.forEach { (k, v) ->
                                    append(k).append(": ").append(v).append("\r\n")
                                }
                                append("\r\n")
                            }.toByteArray(Charsets.UTF_8)
                            out.write(head)
                            if (reply.body.isNotEmpty()) out.write(reply.body)
                            out.flush()
                        }
                    }
                }
            }
        }

        override fun close() {
            runCatching { server.close() }
            pool.shutdownNow()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
