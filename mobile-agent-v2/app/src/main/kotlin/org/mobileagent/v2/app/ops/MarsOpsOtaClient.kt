package org.mobileagent.v2.app.ops

import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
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
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

/** Call from a background thread. */
class MarsOpsOtaClient(private val maxApkBytes: Long = 250L * 1024 * 1024) {
    init {
        require(maxApkBytes > 0)
    }

    data class OtaRelease(
        val id: Long,
        val flavor: String,
        val channel: String,
        val versionCode: Int,
        val versionName: String,
        val gitSha: String,
        val sha256: String,
        val sizeBytes: Long,
        val filename: String,
        val changelog: String,
        val publishedAtMs: Long?,
        val downloadPath: String,
    )

    sealed interface CheckResult {
        data object NoRelease : CheckResult
        data class UpToDate(val release: OtaRelease, val localSha256: String) : CheckResult
        data class UpdateAvailable(
            val release: OtaRelease,
            val localSha256: String,
            val isVersionCodeDowngrade: Boolean,
            val pairedDownload: Boolean = false,
        ) : CheckResult
        data class Failure(val kind: ErrorKind, val httpStatus: Int? = null) : CheckResult
    }

    sealed interface DownloadResult {
        data class Success(val file: File, val reusedCache: Boolean) : DownloadResult
        data class Failure(val kind: ErrorKind, val httpStatus: Int? = null) : DownloadResult
    }

    enum class ErrorKind(val message: String) {
        INVALID_URL("Mars Ops 服务地址无效。"),
        INVALID_TARGET("OTA flavor 或 channel 无效。"),
        INVALID_RESPONSE("Mars Ops 返回的 OTA 版本信息无效或超限。"),
        INVALID_RELEASE("待下载的 OTA 版本信息无效。"),
        REDIRECT_REJECTED("Mars Ops 返回重定向，OTA 请求已停止。"),
        HTTP_ERROR("Mars Ops 返回了意外的 HTTP 状态。"),
        UNAUTHORIZED("Mars Ops 鉴权失败，请检查令牌。"),
        TIMEOUT("连接 Mars Ops 或读取响应超时。"),
        NETWORK_ERROR("无法完成与 Mars Ops 的网络通信。"),
        RELEASE_SUPERSEDED("该 OTA 制品已不可用，请重新检查更新。"),
        SERVER_ARTIFACT_CORRUPTED("Mars Ops 上的 APK 未通过完整性检查。"),
        CHECKSUM_MISMATCH("APK 的 SHA-256 与发布记录不一致。"),
        SIZE_MISMATCH("APK 大小与发布记录不一致。"),
        CANCELLED("已取消 OTA 下载。"),
        CACHE_ERROR("无法写入或清理 OTA 缓存。"),
        DOWNLOAD_IN_PROGRESS("该 OTA 缓存目录已有下载正在进行。"),
    }

    fun checkLatest(
        baseUrl: String,
        flavor: String,
        channel: String,
        installedApkSha256: String,
        installedVersionCode: Int,
        token: String? = null,
    ): CheckResult {
        val normalized = normalizeBaseUrl(baseUrl) ?: return CheckResult.Failure(ErrorKind.INVALID_URL)
        if (!TARGET.matches(flavor) || !TARGET.matches(channel)) return CheckResult.Failure(ErrorKind.INVALID_TARGET)
        val authToken = normalizeToken(token)

        return try {
            withGet("$normalized/api/v1/ota/latest?flavor=$flavor&channel=$channel", 15_000, authToken) { connection ->
                when (val status = connection.responseCode) {
                    200 -> {
                        val release = readRelease(connection, flavor, channel)
                            ?: return@withGet CheckResult.Failure(ErrorKind.INVALID_RESPONSE, status)
                        val localSha256 = installedApkSha256.takeIf(SHA256::matches)?.lowercase() ?: installedApkSha256
                        if (localSha256 == release.sha256) {
                            CheckResult.UpToDate(release, localSha256)
                        } else {
                            CheckResult.UpdateAvailable(release, localSha256, release.versionCode < installedVersionCode)
                        }
                    }
                    HttpURLConnection.HTTP_UNAUTHORIZED -> CheckResult.Failure(ErrorKind.UNAUTHORIZED, status)
                    404 -> CheckResult.NoRelease
                    in 300..399 -> CheckResult.Failure(ErrorKind.REDIRECT_REJECTED, status)
                    else -> CheckResult.Failure(ErrorKind.HTTP_ERROR, status)
                }
            }
        } catch (_: SocketTimeoutException) {
            CheckResult.Failure(ErrorKind.TIMEOUT)
        } catch (_: IOException) {
            CheckResult.Failure(ErrorKind.NETWORK_ERROR)
        }
    }

    fun downloadRelease(
        baseUrl: String,
        release: OtaRelease,
        otaCacheDir: File,
        isCancelled: () -> Boolean = { false },
        token: String? = null,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): DownloadResult {
        val normalized = normalizeBaseUrl(baseUrl) ?: return DownloadResult.Failure(ErrorKind.INVALID_URL)
        val authToken = normalizeToken(token)
        return withOtaCache(release, otaCacheDir, isCancelled) { target ->
            downloadFromHttp("$normalized${release.downloadPath}", release, target, isCancelled, authToken, onProgress)
        }
    }

    internal fun downloadFromSource(
        release: OtaRelease,
        otaCacheDir: File,
        isCancelled: () -> Boolean,
        onProgress: (Long, Long) -> Unit,
        openStream: () -> InputStream,
    ): DownloadResult = withOtaCache(release, otaCacheDir, isCancelled) { target ->
        openStream().use { input -> saveVerified(input, target, release, isCancelled, onProgress, null) }
    }

    private fun withOtaCache(
        release: OtaRelease,
        otaCacheDir: File,
        isCancelled: () -> Boolean,
        download: (File) -> DownloadResult,
    ): DownloadResult {
        if (!hasValidArtifact(release.id, release.sha256, release.sizeBytes, release.downloadPath)) {
            return DownloadResult.Failure(ErrorKind.INVALID_RELEASE)
        }
        return try {
            checkCancelled(isCancelled)
            val cacheDir = cacheIo { otaCacheDir.canonicalFile }
            if (!activeDownloads.add(cacheDir)) return DownloadResult.Failure(ErrorKind.DOWNLOAD_IN_PROGRESS)
            try {
                downloadToCache(release, cacheDir, isCancelled, download)
            } finally {
                activeDownloads.remove(cacheDir)
            }
        } catch (_: CancellationException) {
            DownloadResult.Failure(ErrorKind.CANCELLED)
        } catch (_: CacheException) {
            DownloadResult.Failure(ErrorKind.CACHE_ERROR)
        } catch (_: SocketTimeoutException) {
            DownloadResult.Failure(ErrorKind.TIMEOUT)
        } catch (_: IOException) {
            DownloadResult.Failure(ErrorKind.NETWORK_ERROR)
        }
    }

    private fun readRelease(connection: HttpURLConnection, flavor: String, channel: String): OtaRelease? {
        if (connection.contentLengthLong > MAX_METADATA_BYTES) return null
        val bytes = ByteArrayOutputStream()
        connection.inputStream.use { input ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size, MAX_METADATA_BYTES + 1 - bytes.size()))
                if (count < 0) break
                if (bytes.size() + count > MAX_METADATA_BYTES) return null
                bytes.write(buffer, 0, count)
            }
        }
        val root = try {
            val json = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
            StrictJsonCodec().parseObject(json)
        } catch (_: CharacterCodingException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (root["ok"] != true) return null
        val release = root["release"] as? Map<*, *> ?: return null
        if (release["flavor"] != flavor || release["channel"] != channel) return null
        val id = (release["id"] as? JsonNumber)?.asLongOrNull() ?: return null
        val versionCode = (release["version_code"] as? JsonNumber)?.asIntOrNull()?.takeIf { it > 0 } ?: return null
        val versionName = (release["version_name"] as? String)?.takeIf(String::isNotBlank) ?: return null
        val sha256 = release["sha256"] as? String ?: return null
        val size = (release["size_bytes"] as? JsonNumber)?.asLongOrNull() ?: return null
        val downloadPath = release["download_path"] as? String ?: return null
        if (!hasValidArtifact(id, sha256, size, downloadPath)) return null
        val filename = release["filename"] as? String ?: return null
        val gitSha = (release["git_sha"] ?: "") as? String ?: return null
        val changelog = (release["changelog"] ?: "") as? String ?: return null
        val publishedAt = release["published_at_ms"]?.let { (it as? JsonNumber)?.asLongOrNull() ?: return null }
        return OtaRelease(id, flavor, channel, versionCode, versionName, gitSha, sha256.lowercase(), size,
            filename, changelog, publishedAt, downloadPath)
    }

    private fun hasValidArtifact(id: Long, sha256: String, size: Long, path: String): Boolean =
        id > 0 && SHA256.matches(sha256) && size in 1..maxApkBytes && path == "/api/v1/ota/releases/$id/download"

    private fun downloadToCache(
        release: OtaRelease,
        directory: File,
        isCancelled: () -> Boolean,
        download: (File) -> DownloadResult,
    ): DownloadResult {
        cacheIo { Files.createDirectories(directory.toPath()) }
        val expectedSha = release.sha256.lowercase()
        val target = File(directory, "mars-ota-${release.id}-${expectedSha.take(12)}.apk")
        val targetPath = target.toPath()
        val reusable = cacheIo {
            Files.isRegularFile(targetPath, NOFOLLOW_LINKS) && target.length() == release.sizeBytes &&
                computeSha256(target, isCancelled) == expectedSha
        }
        checkCancelled(isCancelled)
        if (reusable) {
            cacheIo { cleanCache(directory, target) }
            return DownloadResult.Success(target, reusedCache = true)
        }
        // A stale or corrupted target must never be returned as an installable APK.
        cacheIo {
            if (Files.isDirectory(targetPath, NOFOLLOW_LINKS)) throw IOException("OTA target is a directory")
            Files.deleteIfExists(targetPath)
        }
        return download(target)
    }

    private fun downloadFromHttp(
        url: String,
        release: OtaRelease,
        target: File,
        isCancelled: () -> Boolean,
        authToken: String?,
        onProgress: (Long, Long) -> Unit,
    ): DownloadResult = withGet(url, 60_000, authToken) { connection ->
        val status = connection.responseCode
        when (status) {
            200 -> Unit
            HttpURLConnection.HTTP_UNAUTHORIZED -> return@withGet DownloadResult.Failure(ErrorKind.UNAUTHORIZED, status)
            404 -> return@withGet DownloadResult.Failure(ErrorKind.RELEASE_SUPERSEDED, status)
            409 -> return@withGet DownloadResult.Failure(ErrorKind.SERVER_ARTIFACT_CORRUPTED, status)
            in 300..399 -> return@withGet DownloadResult.Failure(ErrorKind.REDIRECT_REJECTED, status)
            else -> return@withGet DownloadResult.Failure(ErrorKind.HTTP_ERROR, status)
        }
        val checksum = connection.getHeaderField("X-Checksum-SHA256")
        if (checksum != null && !checksum.equals(release.sha256, ignoreCase = true)) {
            return@withGet DownloadResult.Failure(ErrorKind.CHECKSUM_MISMATCH, status)
        }
        val length = connection.contentLengthLong
        if (length >= 0 && length != release.sizeBytes) {
            return@withGet DownloadResult.Failure(ErrorKind.SIZE_MISMATCH, status)
        }

        connection.inputStream.use { input -> saveVerified(input, target, release, isCancelled, onProgress, status) }
    }

    private fun saveVerified(
        input: InputStream,
        target: File,
        release: OtaRelease,
        isCancelled: () -> Boolean,
        onProgress: (Long, Long) -> Unit,
        status: Int?,
    ): DownloadResult {
        checkCancelled(isCancelled)
        val directory = checkNotNull(target.parentFile)
        val part = cacheIo { Files.createTempFile(directory.toPath(), "mars-ota-", ".apk.part").toFile() }
        try {
            val result = copyAndVerify(input, part, release.sizeBytes, release.sha256.lowercase(), isCancelled, onProgress)
            if (result != null) return DownloadResult.Failure(result, status)
            checkCancelled(isCancelled)
            cacheIo {
                publish(part, target)
                cleanCache(directory, target)
            }
            return DownloadResult.Success(target, reusedCache = false)
        } finally {
            cacheIo { Files.deleteIfExists(part.toPath()) }
        }
    }

    private fun copyAndVerify(
        input: InputStream,
        part: File,
        expectedBytes: Long,
        expectedSha: String,
        isCancelled: () -> Boolean,
        onProgress: (Long, Long) -> Unit,
    ): ErrorKind? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        val limit = minOf(expectedBytes, maxApkBytes)
        var written = 0L
        val output = cacheIo { part.outputStream() }
        try {
            while (true) {
                checkCancelled(isCancelled)
                val remaining = limit - written
                val count = input.read(buffer, 0, minOf(buffer.size - 1L, remaining).toInt() + 1)
                if (count < 0) break
                checkCancelled(isCancelled)
                if (count.toLong() > remaining) return ErrorKind.SIZE_MISMATCH
                cacheIo { output.write(buffer, 0, count) }
                digest.update(buffer, 0, count)
                written += count
                onProgress(written, expectedBytes)
            }
        } finally {
            cacheIo { output.close() }
        }
        if (written != expectedBytes) return ErrorKind.SIZE_MISMATCH
        if (digest.digest().toLowerHex() != expectedSha) return ErrorKind.CHECKSUM_MISMATCH
        return null
    }

    private fun publish(part: File, target: File) {
        try {
            Files.move(part.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.deleteIfExists(target.toPath())
            if (!part.renameTo(target)) throw IOException("Unable to rename the verified OTA APK")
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

    private inline fun <T> withGet(url: String, readTimeoutMs: Int, authToken: String?, block: (HttpURLConnection) -> T): T {
        val connection = URI.create(url).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 10_000
            connection.readTimeout = readTimeoutMs
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (authToken != null) {
                connection.setRequestProperty("X-Mars-Ops-Token", authToken)
            }
            return block(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun normalizeToken(token: String?): String? =
        token?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) }

    private fun normalizeBaseUrl(baseUrl: String): String? = try {
        EncryptedConfigStore.normalizeMarsOpsBaseUrl(baseUrl)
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

    companion object {
        private const val BUFFER_BYTES = 32 * 1024
        private const val MAX_METADATA_BYTES = 256 * 1024
        private const val HEX_DIGITS = "0123456789abcdef"
        private val SHA256 = Regex("[0-9a-fA-F]{64}")
        private val TARGET = Regex("[A-Za-z0-9._-]+")
        private val activeDownloads = ConcurrentHashMap.newKeySet<File>()

        fun computeFileSha256(file: File): String = computeSha256(file) { false }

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
            if (isCancelled()) throw CancellationException("OTA download cancelled")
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
