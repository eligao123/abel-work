package org.mobileagent.v2.app.offline

import org.mobileagent.v2.marsnative.OfflineNativeException
import org.mobileagent.v2.marsnative.OfflinePackageVerifier
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Manifest values are treated as untrusted until name, size and digest have all been checked. */
data class OfflinePackageManifest(val fileName: String, val sizeBytes: Long, val sha256: String) {
    init {
        require(fileName.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,119}"))) { "非法离线包文件名" }
        require(sizeBytes >= 0) { "离线包大小无效" }
        require(sha256.matches(Regex("[0-9a-fA-F]{64}"))) { "SHA-256 清单格式无效" }
    }
}

object StreamingSha256 {
    const val DEFAULT_BUFFER_SIZE = 64 * 1024
    fun digest(input: InputStream, bufferSize: Int = DEFAULT_BUFFER_SIZE): Pair<Long, String> {
        require(bufferSize > 0)
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(bufferSize)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            total = Math.addExact(total, count.toLong())
            md.update(buffer, 0, count)
        }
        return total to md.digest().joinToString("") { "%02x".format(it) }
    }

    fun verify(file: File, manifest: OfflinePackageManifest, bufferSize: Int = DEFAULT_BUFFER_SIZE) {
        require(file.isFile) { "下载文件不存在" }
        val (size, hash) = FileInputStream(file).use { digest(it, bufferSize) }
        if (size != manifest.sizeBytes) throw IOException("文件大小校验失败：期望 ${manifest.sizeBytes}，实际 $size")
        if (!MessageDigest.isEqual(hash.toByteArray(), manifest.sha256.lowercase().toByteArray())) throw IOException("SHA-256 校验失败")
    }
}

/** Copies, validates, then swaps a same-directory staged file into place. Failure preserves target. */
class OfflinePackageInstaller(
    private val targetDirectory: File,
    private val nativeVerifier: (() -> OfflinePackageVerifier)? = null,
    private val bufferSize: Int = StreamingSha256.DEFAULT_BUFFER_SIZE,
) {
    fun install(manifest: OfflinePackageManifest, source: InputStream): File {
        require(bufferSize > 0)
        if (!targetDirectory.exists() && !targetDirectory.mkdirs() && !targetDirectory.isDirectory) throw IOException("无法创建离线包目录")
        val root = targetDirectory.canonicalFile
        val target = File(root, manifest.fileName).canonicalFile
        if (target.parentFile != root) throw IOException("离线包目标路径越界")
        val temp = File(root, ".${manifest.fileName}.tmp")
        val backup = File(root, ".${manifest.fileName}.bak")
        try {
            FileOutputStream(temp).use { out ->
                val buffer = ByteArray(bufferSize)
                var total = 0L
                while (true) {
                    val n = source.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    total = Math.addExact(total, n.toLong())
                    if (total > manifest.sizeBytes) throw IOException("下载内容超过清单大小")
                    out.write(buffer, 0, n)
                }
                out.fd.sync()
            }
            StreamingSha256.verify(temp, manifest, bufferSize)
            nativeVerifier?.invoke()?.use { verifier ->
                try { verifier.verifyFile(temp.canonicalPath, manifest.sizeBytes.toULong(), manifest.sha256.lowercase()) }
                catch (e: OfflineNativeException) { throw IOException(OfflineNativeErrorMapper.message(e), e) }
            }
            if (backup.exists() && !backup.delete()) throw IOException("无法清理旧备份")
            if (target.exists()) move(target, backup)
            try {
                move(temp, target)
            } catch (e: Exception) {
                if (backup.exists()) move(backup, target)
                throw e
            }
            if (backup.exists() && !backup.delete()) backup.deleteOnExit()
            return target
        } catch (e: Exception) {
            temp.delete()
            if (!target.exists() && backup.exists()) runCatching { move(backup, target) }
            throw e
        } finally {
            temp.delete()
        }
    }

    fun install(manifest: OfflinePackageManifest, source: File): File = FileInputStream(source).use { install(manifest, it) }

    /** HTTPS only; redirects are rejected so a signed manifest cannot downgrade the transport. */
    fun downloadAndInstall(manifest: OfflinePackageManifest, uri: URI): File {
        require(uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank() && uri.userInfo == null) {
            "离线包下载地址必须使用 HTTPS 且不能包含用户信息"
        }
        val connection = (uri.toURL().openConnection() as? HttpURLConnection)
            ?: throw IOException("不支持的离线包下载协议")
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = false
        try {
            connection.connect()
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("离线包下载失败，HTTP ${connection.responseCode}")
            }
            return connection.inputStream.use { install(manifest, it) }
        } finally {
            connection.disconnect()
        }
    }

    private fun move(from: File, to: File) {
        try { Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    }
}
