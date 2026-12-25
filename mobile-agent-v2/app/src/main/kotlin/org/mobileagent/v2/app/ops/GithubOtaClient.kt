package org.mobileagent.v2.app.ops

import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

/**
 * Direct GitHub Releases OTA client reusing [MarsOpsOtaClient] result & release contracts.
 * Supports both public repositories and private repositories (optional read-only PAT), strictly
 * restricting downloads and redirects to official GitHub / GitHub CDN hosts and stripping
 * `Authorization` headers across cross-host redirects.
 */
class GithubOtaClient internal constructor(
    private val maxApkBytes: Long = DEFAULT_MAX_APK_BYTES,
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val allowedHosts: Set<String> = DEFAULT_ALLOWED_HOSTS,
    private val requireHttps: Boolean = true,
    private val directReleaseBaseUrl: String? = null,
) {
    constructor() : this(
        maxApkBytes = DEFAULT_MAX_APK_BYTES,
        apiBaseUrl = DEFAULT_API_BASE_URL,
        allowedHosts = DEFAULT_ALLOWED_HOSTS,
        requireHttps = true,
        directReleaseBaseUrl = DEFAULT_DIRECT_RELEASE_BASE_URL,
    )

    init {
        require(maxApkBytes > 0)
    }

    fun checkLatest(
        repoSlug: String,
        flavor: String,
        channel: String,
        installedApkSha256: String,
        installedVersionCode: Int,
        token: String? = null,
    ): MarsOpsOtaClient.CheckResult {
        val slug = normalizeRepoSlug(repoSlug)
            ?: return MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.INVALID_URL)
        if (!TARGET.matches(flavor) || !TARGET.matches(channel)) {
            return MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.INVALID_TARGET)
        }
        val authToken = normalizeToken(token)
        val tag = releaseTagFor(flavor, channel)
        val directBase = directReleaseBaseUrl?.takeIf { authToken == null }
        if (directBase != null) {
            return checkLatestDirect(
                directBaseUrl = directBase,
                slug = slug,
                tag = tag,
                flavor = flavor,
                channel = channel,
                installedApkSha256 = installedApkSha256,
                installedVersionCode = installedVersionCode,
            )
        }
        val releaseUrl = "${apiBaseUrl.trimEnd('/')}/repos/$slug/releases/tags/$tag"

        return try {
            val apiHost = URI.create(releaseUrl).host?.lowercase(Locale.ROOT)
            val parsedRelease = withRedirectingGet(
                url = releaseUrl,
                accept = "application/vnd.github+json",
                readTimeoutMs = 15_000,
                authToken = authToken,
                apiHost = apiHost,
            ) { connection ->
                when (val status = connection.responseCode) {
                    200 -> parseReleaseMeta(connection)
                        ?.let { ReleaseFetchOutcome.Ok(it) }
                        ?: ReleaseFetchOutcome.Err(MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.INVALID_RESPONSE, status))
                    401 -> ReleaseFetchOutcome.Err(MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.UNAUTHORIZED, status))
                    403 -> if (connection.getHeaderField("X-RateLimit-Remaining")?.trim() == "0") {
                        ReleaseFetchOutcome.Err(MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.HTTP_ERROR, 429))
                    } else {
                        ReleaseFetchOutcome.Err(MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.UNAUTHORIZED, status))
                    }
                    404 -> ReleaseFetchOutcome.Err(MarsOpsOtaClient.CheckResult.NoRelease)
                    in 300..399 -> ReleaseFetchOutcome.Err(MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.REDIRECT_REJECTED, status))
                    else -> ReleaseFetchOutcome.Err(MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.HTTP_ERROR, status))
                }
            }
            val releaseMeta = when (parsedRelease) {
                is ReleaseFetchOutcome.Ok -> parsedRelease.value
                is ReleaseFetchOutcome.Err -> return parsedRelease.failure
            }

            val manifestAsset = releaseMeta.assets.firstOrNull { it.name == MANIFEST_FILENAME }
                ?: return MarsOpsOtaClient.CheckResult.NoRelease
            val manifestUrl = (if (authToken != null) manifestAsset.apiUrl ?: manifestAsset.browserUrl else manifestAsset.browserUrl ?: manifestAsset.apiUrl)
                ?: return MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.INVALID_RESPONSE)

            val manifestOutcome = withRedirectingGet(
                url = manifestUrl,
                accept = "application/octet-stream",
                readTimeoutMs = 15_000,
                authToken = authToken,
                apiHost = apiHost,
            ) { connection ->
                when (val status = connection.responseCode) {
                    200 -> {
                        val bytes = readBoundedBytes(connection, MAX_METADATA_BYTES)
                            ?: return@withRedirectingGet ManifestOutcome.Err(
                                MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.INVALID_RESPONSE, status),
                            )
                        ManifestOutcome.Ok(bytes)
                    }
                    401, 403 -> ManifestOutcome.Err(MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.UNAUTHORIZED, status))
                    404 -> ManifestOutcome.Err(MarsOpsOtaClient.CheckResult.NoRelease)
                    in 300..399 -> ManifestOutcome.Err(MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.REDIRECT_REJECTED, status))
                    else -> ManifestOutcome.Err(MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.HTTP_ERROR, status))
                }
            }
            val manifestBytes = when (manifestOutcome) {
                is ManifestOutcome.Ok -> manifestOutcome.bytes
                is ManifestOutcome.Err -> return manifestOutcome.failure
            }

            val release = buildOtaReleaseFromManifest(
                manifestBytes = manifestBytes,
                releaseId = releaseMeta.id,
                releaseBody = releaseMeta.body,
                flavor = flavor,
                channel = channel,
                assets = releaseMeta.assets,
                preferApiUrl = authToken != null,
            ) ?: return MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.INVALID_RESPONSE)

            val localSha256 = installedApkSha256.takeIf(SHA256::matches)?.lowercase(Locale.ROOT) ?: installedApkSha256
            if (localSha256 == release.sha256) {
                MarsOpsOtaClient.CheckResult.UpToDate(release, localSha256)
            } else {
                MarsOpsOtaClient.CheckResult.UpdateAvailable(
                    release = release,
                    localSha256 = localSha256,
                    isVersionCodeDowngrade = release.versionCode < installedVersionCode,
                )
            }
        } catch (_: RedirectPolicyException) {
            MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.REDIRECT_REJECTED)
        } catch (_: SocketTimeoutException) {
            MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.TIMEOUT)
        } catch (_: IOException) {
            MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.NETWORK_ERROR)
        }
    }

    fun downloadRelease(
        release: MarsOpsOtaClient.OtaRelease,
        otaCacheDir: File,
        isCancelled: () -> Boolean = { false },
        token: String? = null,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): MarsOpsOtaClient.DownloadResult {
        if (!hasValidGithubArtifact(release)) {
            return MarsOpsOtaClient.DownloadResult.Failure(MarsOpsOtaClient.ErrorKind.INVALID_RELEASE)
        }
        val authToken = normalizeToken(token)
        val apiHost = runCatching { URI.create(apiBaseUrl).host?.lowercase(Locale.ROOT) }.getOrNull()

        return try {
            checkCancelled(isCancelled)
            val cacheDir = cacheIo { otaCacheDir.canonicalFile }
            if (!activeDownloads.add(cacheDir)) {
                return MarsOpsOtaClient.DownloadResult.Failure(MarsOpsOtaClient.ErrorKind.DOWNLOAD_IN_PROGRESS)
            }
            try {
                downloadToCache(release, cacheDir, isCancelled, authToken, apiHost, onProgress)
            } finally {
                activeDownloads.remove(cacheDir)
            }
        } catch (_: RedirectPolicyException) {
            MarsOpsOtaClient.DownloadResult.Failure(MarsOpsOtaClient.ErrorKind.REDIRECT_REJECTED)
        } catch (_: CancellationException) {
            MarsOpsOtaClient.DownloadResult.Failure(MarsOpsOtaClient.ErrorKind.CANCELLED)
        } catch (_: CacheException) {
            MarsOpsOtaClient.DownloadResult.Failure(MarsOpsOtaClient.ErrorKind.CACHE_ERROR)
        } catch (_: SocketTimeoutException) {
            MarsOpsOtaClient.DownloadResult.Failure(MarsOpsOtaClient.ErrorKind.TIMEOUT)
        } catch (_: IOException) {
            MarsOpsOtaClient.DownloadResult.Failure(MarsOpsOtaClient.ErrorKind.NETWORK_ERROR)
        }
    }

    private data class ReleaseAsset(
        val name: String,
        val apiUrl: String?,
        val browserUrl: String?,
    )

    private data class ReleaseMeta(
        val id: Long,
        val body: String,
        val assets: List<ReleaseAsset>,
    )

    private sealed interface ReleaseFetchOutcome {
        data class Ok(val value: ReleaseMeta) : ReleaseFetchOutcome
        data class Err(val failure: MarsOpsOtaClient.CheckResult) : ReleaseFetchOutcome
    }

    private sealed interface ManifestOutcome {
        data class Ok(val bytes: ByteArray) : ManifestOutcome
        data class Err(val failure: MarsOpsOtaClient.CheckResult) : ManifestOutcome
    }

    private fun parseReleaseMeta(connection: HttpURLConnection): ReleaseMeta? {
        val bytes = readBoundedBytes(connection, MAX_METADATA_BYTES) ?: return null
        val root = decodeJsonObject(bytes) ?: return null
        val id = (root["id"] as? JsonNumber)?.asLongOrNull()?.takeIf { it > 0 } ?: return null
        val body = (root["body"] as? String).orEmpty()
        val rawAssets = root["assets"] as? List<*> ?: return null
        val assets = rawAssets.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            val name = (map["name"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val apiUrl = (map["url"] as? String)?.takeIf { isAllowedUrl(it) }
            val browserUrl = (map["browser_download_url"] as? String)?.takeIf { isAllowedUrl(it) }
            ReleaseAsset(name = name, apiUrl = apiUrl, browserUrl = browserUrl)
        }
        return ReleaseMeta(id = id, body = body, assets = assets)
    }

    private fun checkLatestDirect(
        directBaseUrl: String,
        slug: String,
        tag: String,
        flavor: String,
        channel: String,
        installedApkSha256: String,
        installedVersionCode: Int,
    ): MarsOpsOtaClient.CheckResult {
        val directManifestUrl = "${directBaseUrl.trimEnd('/')}/$slug/releases/download/$tag/$MANIFEST_FILENAME"
        return try {
            val manifestOutcome = withRedirectingGet(
                url = directManifestUrl,
                accept = "application/octet-stream",
                readTimeoutMs = 15_000,
                authToken = null,
                apiHost = null,
            ) { connection ->
                when (val status = connection.responseCode) {
                    200 -> {
                        val bytes = readBoundedBytes(connection, MAX_METADATA_BYTES)
                            ?: return@withRedirectingGet ManifestOutcome.Err(
                                MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.INVALID_RESPONSE, status),
                            )
                        ManifestOutcome.Ok(bytes)
                    }
                    404 -> ManifestOutcome.Err(MarsOpsOtaClient.CheckResult.NoRelease)
                    401, 403 -> ManifestOutcome.Err(
                        MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.UNAUTHORIZED, status),
                    )
                    in 300..399 -> ManifestOutcome.Err(
                        MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.REDIRECT_REJECTED, status),
                    )
                    else -> ManifestOutcome.Err(
                        MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.HTTP_ERROR, status),
                    )
                }
            }
            val manifestBytes = when (manifestOutcome) {
                is ManifestOutcome.Ok -> manifestOutcome.bytes
                is ManifestOutcome.Err -> return manifestOutcome.failure
            }
            val release = buildDirectOtaReleaseFromManifest(
                manifestBytes = manifestBytes,
                slug = slug,
                tag = tag,
                flavor = flavor,
                channel = channel,
                directBaseUrl = directBaseUrl,
            ) ?: return MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.INVALID_RESPONSE, 200)

            val localSha256 = installedApkSha256.takeIf(SHA256::matches)?.lowercase(Locale.ROOT) ?: installedApkSha256
            if (localSha256 == release.sha256) {
                MarsOpsOtaClient.CheckResult.UpToDate(release, localSha256)
            } else {
                MarsOpsOtaClient.CheckResult.UpdateAvailable(
                    release = release,
                    localSha256 = localSha256,
                    isVersionCodeDowngrade = release.versionCode < installedVersionCode,
                )
            }
        } catch (_: RedirectPolicyException) {
            MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.REDIRECT_REJECTED)
        } catch (_: SocketTimeoutException) {
            MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.TIMEOUT)
        } catch (_: IOException) {
            MarsOpsOtaClient.CheckResult.Failure(MarsOpsOtaClient.ErrorKind.NETWORK_ERROR)
        }
    }

    private fun buildDirectOtaReleaseFromManifest(
        manifestBytes: ByteArray,
        slug: String,
        tag: String,
        flavor: String,
        channel: String,
        directBaseUrl: String,
    ): MarsOpsOtaClient.OtaRelease? {
        val obj = decodeJsonObject(manifestBytes) ?: return null
        if (obj["flavor"] != flavor || obj["channel"] != channel) return null
        val versionCode = (obj["version_code"] as? JsonNumber)?.asIntOrNull()?.takeIf { it > 0 } ?: return null
        val versionName = (obj["version_name"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val sha256 = (obj["sha256"] as? String)?.takeIf { SHA256.matches(it) }?.lowercase(Locale.ROOT) ?: return null
        val sizeBytes = (obj["size_bytes"] as? JsonNumber)?.asLongOrNull()?.takeIf { it in 1L..maxApkBytes } ?: return null
        val filename = (obj["filename"] as? String)?.takeIf {
            it.isNotBlank() && !it.contains("..") && SAFE_APK_FILENAME.matches(it)
        } ?: return null
        val gitSha = (obj["git_sha"] as? String).orEmpty()
        val changelog = (obj["changelog"] as? String).orEmpty()
        val publishedAtMs = (obj["published_at_ms"] as? JsonNumber)?.asLongOrNull()
        val downloadUrl = "${directBaseUrl.trimEnd('/')}/$slug/releases/download/$tag/$filename"
        if (!isAllowedUrl(downloadUrl)) return null

        return MarsOpsOtaClient.OtaRelease(
            id = versionCode.toLong(),
            flavor = flavor,
            channel = channel,
            versionCode = versionCode,
            versionName = versionName,
            gitSha = gitSha,
            sha256 = sha256,
            sizeBytes = sizeBytes,
            filename = filename,
            changelog = changelog,
            publishedAtMs = publishedAtMs,
            downloadPath = downloadUrl,
        )
    }

    private fun buildOtaReleaseFromManifest(
        manifestBytes: ByteArray,
        releaseId: Long,
        releaseBody: String,
        flavor: String,
        channel: String,
        assets: List<ReleaseAsset>,
        preferApiUrl: Boolean = false,
    ): MarsOpsOtaClient.OtaRelease? {
        val obj = decodeJsonObject(manifestBytes) ?: return null
        if (obj["flavor"] != flavor || obj["channel"] != channel) return null
        val versionCode = (obj["version_code"] as? JsonNumber)?.asIntOrNull()?.takeIf { it > 0 } ?: return null
        val versionName = (obj["version_name"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val sha256 = (obj["sha256"] as? String)?.takeIf { SHA256.matches(it) }?.lowercase(Locale.ROOT) ?: return null
        val sizeBytes = (obj["size_bytes"] as? JsonNumber)?.asLongOrNull()?.takeIf { it in 1L..maxApkBytes } ?: return null
        val filename = (obj["filename"] as? String)?.takeIf { it.isNotBlank() } ?: "app-$flavor-$channel.apk"
        val gitSha = (obj["git_sha"] as? String).orEmpty()
        val changelog = (obj["changelog"] as? String)?.takeIf { it.isNotBlank() } ?: releaseBody
        val publishedAtMs = (obj["published_at_ms"] as? JsonNumber)?.asLongOrNull()

        val apkAsset = assets.firstOrNull { it.name == filename }
            ?: assets.firstOrNull { it.name == "app-$flavor-$channel.apk" }
            ?: return null
        val downloadUrl = (if (preferApiUrl) apkAsset.apiUrl ?: apkAsset.browserUrl else apkAsset.browserUrl ?: apkAsset.apiUrl) ?: return null
        if (!isAllowedUrl(downloadUrl)) return null

        return MarsOpsOtaClient.OtaRelease(
            id = releaseId,
            flavor = flavor,
            channel = channel,
            versionCode = versionCode,
            versionName = versionName,
            gitSha = gitSha,
            sha256 = sha256,
            sizeBytes = sizeBytes,
            filename = filename,
            changelog = changelog,
            publishedAtMs = publishedAtMs,
            downloadPath = downloadUrl,
        )
    }

    private fun hasValidGithubArtifact(release: MarsOpsOtaClient.OtaRelease): Boolean =
        release.id > 0 &&
            SHA256.matches(release.sha256) &&
            release.sizeBytes in 1L..maxApkBytes &&
            isAllowedUrl(release.downloadPath)

    private fun downloadToCache(
        release: MarsOpsOtaClient.OtaRelease,
        directory: File,
        isCancelled: () -> Boolean,
        authToken: String?,
        apiHost: String?,
        onProgress: (Long, Long) -> Unit,
    ): MarsOpsOtaClient.DownloadResult {
        cacheIo { Files.createDirectories(directory.toPath()) }
        val expectedSha = release.sha256.lowercase(Locale.ROOT)
        val target = File(directory, "mars-gh-ota-${release.id}-${expectedSha.take(12)}.apk")
        val targetPath = target.toPath()
        val reusable = cacheIo {
            Files.isRegularFile(targetPath, NOFOLLOW_LINKS) &&
                target.length() == release.sizeBytes &&
                computeSha256(target, isCancelled) == expectedSha
        }
        checkCancelled(isCancelled)
        if (reusable) {
            cacheIo { cleanCache(directory, target) }
            return MarsOpsOtaClient.DownloadResult.Success(target, reusedCache = true)
        }
        cacheIo {
            if (Files.isDirectory(targetPath, NOFOLLOW_LINKS)) throw IOException("OTA target is a directory")
            Files.deleteIfExists(targetPath)
        }

        return withRedirectingGet(
            url = release.downloadPath,
            accept = "application/octet-stream",
            readTimeoutMs = 60_000,
            authToken = authToken,
            apiHost = apiHost,
        ) { connection ->
            val status = connection.responseCode
            when (status) {
                200 -> Unit
                401, 403 -> return@withRedirectingGet MarsOpsOtaClient.DownloadResult.Failure(MarsOpsOtaClient.ErrorKind.UNAUTHORIZED, status)
                404 -> return@withRedirectingGet MarsOpsOtaClient.DownloadResult.Failure(MarsOpsOtaClient.ErrorKind.RELEASE_SUPERSEDED, status)
                in 300..399 -> return@withRedirectingGet MarsOpsOtaClient.DownloadResult.Failure(MarsOpsOtaClient.ErrorKind.REDIRECT_REJECTED, status)
                else -> return@withRedirectingGet MarsOpsOtaClient.DownloadResult.Failure(MarsOpsOtaClient.ErrorKind.HTTP_ERROR, status)
            }
            val length = connection.contentLengthLong
            if (length >= 0 && length != release.sizeBytes) {
                return@withRedirectingGet MarsOpsOtaClient.DownloadResult.Failure(MarsOpsOtaClient.ErrorKind.SIZE_MISMATCH, status)
            }

            checkCancelled(isCancelled)
            val part = cacheIo { Files.createTempFile(directory.toPath(), "mars-gh-ota-", ".apk.part").toFile() }
            try {
                val err = copyAndVerify(connection, part, release.sizeBytes, expectedSha, isCancelled, onProgress)
                if (err != null) return@withRedirectingGet MarsOpsOtaClient.DownloadResult.Failure(err, status)
                checkCancelled(isCancelled)
                cacheIo {
                    publish(part, target)
                    cleanCache(directory, target)
                }
                MarsOpsOtaClient.DownloadResult.Success(target, reusedCache = false)
            } finally {
                cacheIo { Files.deleteIfExists(part.toPath()) }
            }
        }
    }

    private fun copyAndVerify(
        connection: HttpURLConnection,
        part: File,
        expectedBytes: Long,
        expectedSha: String,
        isCancelled: () -> Boolean,
        onProgress: (Long, Long) -> Unit,
    ): MarsOpsOtaClient.ErrorKind? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        val limit = minOf(expectedBytes, maxApkBytes)
        var written = 0L
        connection.inputStream.use { input ->
            val output = cacheIo { part.outputStream() }
            try {
                while (true) {
                    checkCancelled(isCancelled)
                    val remaining = limit - written
                    val count = input.read(buffer, 0, minOf(buffer.size - 1L, remaining).toInt() + 1)
                    if (count < 0) break
                    checkCancelled(isCancelled)
                    if (count.toLong() > remaining) return MarsOpsOtaClient.ErrorKind.SIZE_MISMATCH
                    cacheIo { output.write(buffer, 0, count) }
                    digest.update(buffer, 0, count)
                    written += count
                    onProgress(written, expectedBytes)
                }
            } finally {
                cacheIo { output.close() }
            }
        }
        if (written != expectedBytes) return MarsOpsOtaClient.ErrorKind.SIZE_MISMATCH
        if (digest.digest().toLowerHex() != expectedSha) return MarsOpsOtaClient.ErrorKind.CHECKSUM_MISMATCH
        return null
    }

    private fun publish(part: File, target: File) {
        try {
            Files.move(part.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.deleteIfExists(target.toPath())
            if (!part.renameTo(target)) throw IOException("Unable to rename the verified GitHub OTA APK")
        }
    }

    private fun cleanCache(directory: File, keep: File) {
        Files.newDirectoryStream(directory.toPath()).use { entries ->
            for (entry in entries) {
                val name = entry.fileName.toString()
                if (entry != keep.toPath() && (name.endsWith(".apk") || name.endsWith(".part")) &&
                    !Files.isDirectory(entry, NOFOLLOW_LINKS)
                ) {
                    Files.deleteIfExists(entry)
                }
            }
        }
    }

    private inline fun <T> withRedirectingGet(
        url: String,
        accept: String,
        readTimeoutMs: Int,
        authToken: String?,
        apiHost: String?,
        block: (HttpURLConnection) -> T,
    ): T {
        var currentUri = parseAllowedUri(url) ?: throw RedirectPolicyException()
        val initialHost = currentUri.host?.lowercase(Locale.ROOT)
        repeat(MAX_REDIRECTS + 1) { hop ->
            val conn = currentUri.toURL().openConnection() as HttpURLConnection
            var handedOff = false
            try {
                conn.requestMethod = "GET"
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.connectTimeout = 10_000
                conn.readTimeout = readTimeoutMs
                conn.setRequestProperty("Accept", accept)
                conn.setRequestProperty("User-Agent", USER_AGENT)
                conn.setRequestProperty("Accept-Encoding", "identity")
                val currentHost = currentUri.host?.lowercase(Locale.ROOT)
                if (currentHost != null && currentHost == apiHost) {
                    conn.setRequestProperty("X-GitHub-Api-Version", GITHUB_API_VERSION)
                }
                // Only send GitHub PAT to the API host itself, never across CDN / redirect hops.
                if (authToken != null && currentHost != null && currentHost == apiHost && currentHost == initialHost) {
                    conn.setRequestProperty("Authorization", "Bearer $authToken")
                }
                val status = conn.responseCode
                if (status in REDIRECT_STATUSES) {
                    if (hop >= MAX_REDIRECTS) throw RedirectPolicyException()
                    val location = conn.getHeaderField("Location") ?: throw RedirectPolicyException()
                    val next = runCatching { currentUri.resolve(location.trim()) }.getOrNull()
                        ?: throw RedirectPolicyException()
                    if (!isAllowedUri(next)) throw RedirectPolicyException()
                    currentUri = next
                    return@repeat
                }
                handedOff = true
                return block(conn)
            } finally {
                if (!handedOff) conn.disconnect()
                else conn.disconnect()
            }
        }
        throw RedirectPolicyException()
    }

    private fun parseAllowedUri(raw: String): URI? {
        val uri = runCatching { URI.create(raw.trim()) }.getOrNull() ?: return null
        return uri.takeIf(::isAllowedUri)
    }

    private fun isAllowedUrl(raw: String): Boolean = parseAllowedUri(raw) != null

    private fun isAllowedUri(uri: URI): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (requireHttps) {
            if (scheme != "https") return false
        } else if (scheme != "https" && scheme != "http") {
            return false
        }
        if (uri.rawUserInfo != null) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return host in allowedHosts
    }

    private fun readBoundedBytes(connection: HttpURLConnection, limitBytes: Int): ByteArray? {
        if (connection.contentLengthLong > limitBytes) return null
        val bytes = ByteArrayOutputStream()
        connection.inputStream.use { input ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size, limitBytes + 1 - bytes.size()))
                if (count < 0) break
                if (bytes.size() + count > limitBytes) return null
                bytes.write(buffer, 0, count)
            }
        }
        return bytes.toByteArray()
    }

    private fun decodeJsonObject(bytes: ByteArray): Map<*, *>? = try {
        val json = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        StrictJsonCodec().parseObject(json)
    } catch (_: CharacterCodingException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private inline fun <T> cacheIo(block: () -> T): T = try {
        block()
    } catch (error: IOException) {
        throw CacheException(error)
    } catch (error: SecurityException) {
        throw CacheException(error)
    }

    private class CacheException(cause: Throwable) : IOException(cause)
    private class RedirectPolicyException : IOException("Disallowed GitHub OTA redirect")

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.github.com"
        const val DEFAULT_DIRECT_RELEASE_BASE_URL = "https://github.com"
        const val MANIFEST_FILENAME = "ota-manifest.json"
        private const val GITHUB_API_VERSION = "2022-11-28"
        private const val USER_AGENT = "Mars-Android-OTA/1.0"
        private const val BUFFER_BYTES = 32 * 1024
        private const val MAX_METADATA_BYTES = 256 * 1024
        private const val DEFAULT_MAX_APK_BYTES = 250L * 1024 * 1024
        private const val MAX_REDIRECTS = 5
        private const val HEX_DIGITS = "0123456789abcdef"
        private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        private val SHA256 = Regex("[0-9a-fA-F]{64}")
        private val TARGET = Regex("[A-Za-z0-9._-]+")
        private val REPO_SLUG = Regex("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$")
        private val SAFE_APK_FILENAME = Regex("^[A-Za-z0-9._-]+\\.apk$")
        private val activeDownloads = ConcurrentHashMap.newKeySet<File>()

        val DEFAULT_ALLOWED_HOSTS: Set<String> = setOf(
            "api.github.com",
            "github.com",
            "objects.githubusercontent.com",
            "objects-origin.githubusercontent.com",
            "github-releases.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "raw.githubusercontent.com",
        )

        fun releaseTagFor(flavor: String, channel: String): String = "ota-$flavor-$channel"

        fun normalizeRepoSlug(raw: String): String? {
            var s = raw.trim()
            if (s.startsWith("https://github.com/", ignoreCase = true)) {
                s = s.substring("https://github.com/".length)
            } else if (s.startsWith("http://github.com/", ignoreCase = true)) {
                s = s.substring("http://github.com/".length)
            }
            s = s.trim('/').removeSuffix(".git")
            return s.takeIf { REPO_SLUG.matches(it) }
        }

        private fun normalizeToken(token: String?): String? =
            token?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) }

        private fun computeSha256(file: File, isCancelled: () -> Boolean): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(BUFFER_BYTES)
            file.inputStream().use { input ->
                while (true) {
                    checkCancelled(isCancelled)
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().toLowerHex()
        }

        private fun checkCancelled(isCancelled: () -> Boolean) {
            if (isCancelled()) throw CancellationException("GitHub OTA download cancelled")
        }

        private fun ByteArray.toLowerHex(): String = buildString(size * 2) {
            for (byte in this@toLowerHex) {
                val value = byte.toInt() and 0xff
                append(HEX_DIGITS[value ushr 4])
                append(HEX_DIGITS[value and 0xf])
            }
        }
    }
}
