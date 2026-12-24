package org.mobileagent.v2.app.offline

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Installs the bundled read-only emergency seed database into app files on
 * first launch. This object intentionally stays Android-free so JVM tests can
 * exercise it directly.
 */
object OfflineSeedKbBootstrap {
    const val SEED_ASSET_PATH = "offline/kb_zh_seed.db"
    const val SEED_FILE_NAME = "kb_zh.db"

    private const val MAX_SEED_BYTES = 256L * 1024 * 1024
    private const val BUFFER_SIZE = 64 * 1024
    private const val SQLITE_HEADER_BYTES = 16

    fun ensureSeedInstalled(filesDir: File, openAsset: () -> InputStream?): Boolean {
        val offlineDir = File(filesDir, "offline")
        val target = File(offlineDir, SEED_FILE_NAME)
        if (target.isFile && target.length() > 0L) return false
        if (target.exists() && target.length() <= 0L) {
            target.delete()
        }
        val temp = File(offlineDir, ".${SEED_FILE_NAME}.seed.tmp")
        var input: InputStream? = null
        try {
            if (!offlineDir.exists() && !offlineDir.mkdirs() && !offlineDir.isDirectory) {
                throw IOException("无法创建离线百科目录")
            }
            temp.delete()
            input = openAsset() ?: return false
            var total = 0L
            FileOutputStream(temp).use { output ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    total += count.toLong()
                    if (total > MAX_SEED_BYTES) throw IOException("种子百科库超过大小上限")
                    output.write(buffer, 0, count)
                }
                output.fd.sync()
            }
            if (total <= 0L) throw IOException("种子百科库为空")
            val header = ByteArray(SQLITE_HEADER_BYTES)
            var headerRead = 0
            FileInputStream(temp).use { stream ->
                while (headerRead < header.size) {
                    val count = stream.read(header, headerRead, header.size - headerRead)
                    if (count < 0) break
                    headerRead += count
                }
            }
            if (headerRead < header.size || !OfflineKbTokenizer.isValidSqliteHeader(header)) {
                throw IOException("种子百科库不是有效的 SQLite 文件")
            }
            val (size, sha256) = FileInputStream(temp).use { StreamingSha256.digest(it) }
            if (size != total) throw IOException("种子百科库大小校验失败")
            val manifest = OfflinePackageManifest(SEED_FILE_NAME, size, sha256)
            return try {
                FileInputStream(temp).use { sourceStream ->
                    OfflinePackageInstaller(offlineDir).install(manifest, sourceStream)
                }
                true
            } catch (_: Throwable) {
                false
            }
        } catch (_: Throwable) {
            return false
        } finally {
            runCatching { input?.close() }
            runCatching { temp.delete() }
        }
    }
}