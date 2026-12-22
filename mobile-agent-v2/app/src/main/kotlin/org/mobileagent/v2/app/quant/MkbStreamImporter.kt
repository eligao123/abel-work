package org.mobileagent.v2.app.quant

import android.content.ContentResolver
import android.content.res.AssetManager
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Constant-64KB streaming `.mkb` importer with a 256 MB hard write ceiling, explicit fsync,
 * Rust-side verification/registration, and guaranteed `.tmp` cleanup on all exit paths.
 */
class MkbStreamImporter(
    private val vaultDir: File,
    private val gateway: QuantEngineGateway,
    private val maxFileBytes: Long = DEFAULT_MAX_BYTES,
) {
    init {
        require(maxFileBytes > 0L) { "maxFileBytes must be positive" }
    }

    /**
     * Streams [input] in fixed 64 KB chunks into `<vaultDir>/<datasetId>.mkb.tmp`, flushes and
     * fsyncs to disk, then delegates header/CRC32 validation and atomic registration to [gateway].
     */
    fun importStream(input: InputStream, datasetId: String): DatasetMeta {
        val validId = DatasetIdValidator.requireValid(datasetId)
        if (!vaultDir.exists() && !vaultDir.mkdirs() && !vaultDir.isDirectory) {
            throw QuantGatewayException(
                code = QuantErrorCode.IO_ERROR,
                userMessage = "无法创建量化数据仓库目录",
            )
        }
        val canonicalRoot = try {
            vaultDir.canonicalFile
        } catch (e: IOException) {
            throw QuantGatewayException(QuantErrorCode.IO_ERROR, "无法解析量化数据仓库路径", e)
        }
        val tempFileName = "$validId.mkb.tmp"
        val tempFile = File(canonicalRoot, tempFileName)
        val canonicalTemp = try {
            tempFile.canonicalFile
        } catch (e: IOException) {
            throw QuantGatewayException(QuantErrorCode.IO_ERROR, "无法解析暂存文件路径", e)
        }
        if (canonicalTemp.parentFile != canonicalRoot) {
            throw QuantGatewayException(QuantErrorCode.PATH_TRAVERSAL_DENIED, "拒绝非法暂存路径")
        }

        try {
            val buffer = ByteArray(BUFFER_SIZE_BYTES)
            var totalWritten = 0L
            FileOutputStream(canonicalTemp).use { fos ->
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    if (read == 0) continue
                    val nextTotal = totalWritten + read.toLong()
                    if (nextTotal > maxFileBytes) {
                        throw QuantGatewayException(
                            code = QuantErrorCode.FILE_TOO_LARGE,
                            userMessage = "文件体积超过上限 (${maxFileBytes} B)，已中止导入",
                        )
                    }
                    fos.write(buffer, 0, read)
                    totalWritten = nextTotal
                }
                fos.flush()
                fos.fd.sync()
            }
            if (totalWritten == 0L) {
                throw QuantGatewayException(
                    code = QuantErrorCode.CORRUPT_MKB_HEADER,
                    userMessage = "导入文件为空",
                )
            }
            return gateway.verifyAndRegister(tempFileName, validId)
        } catch (e: QuantGatewayException) {
            throw e
        } catch (e: IOException) {
            throw QuantGatewayException(QuantErrorCode.IO_ERROR, "流式写入 .mkb 失败", e)
        } finally {
            if (canonicalTemp.exists()) {
                canonicalTemp.delete()
            }
        }
    }

    /**
     * Ensures [datasetId] exists and passes Rust CRC32 verification; if missing or damaged on disk,
     * streams it from the bundled APK asset at [assetPath].
     */
    fun ensureAssetDataset(
        assetManager: AssetManager,
        assetPath: String,
        datasetId: String,
    ): DatasetMeta {
        val validId = DatasetIdValidator.requireValid(datasetId)
        val existingFile = File(vaultDir, "$validId.mkb")
        if (existingFile.isFile) {
            val existing = runCatching { gateway.registerExisting(validId) }.getOrNull()
            if (existing != null) return existing
        }
        return try {
            assetManager.open(assetPath).use { stream ->
                importStream(stream, validId)
            }
        } catch (e: QuantGatewayException) {
            throw e
        } catch (e: IOException) {
            throw QuantGatewayException(QuantErrorCode.IO_ERROR, "无法读取内置量化资产", e)
        }
    }

    /** Streams a user-selected Android SAF document into the vault without loading it into JVM heap. */
    fun importContentUri(
        contentResolver: ContentResolver,
        uri: Uri,
        datasetId: String,
    ): DatasetMeta {
        val validId = DatasetIdValidator.requireValid(datasetId)
        val stream = try {
            contentResolver.openInputStream(uri)
        } catch (e: SecurityException) {
            throw QuantGatewayException(QuantErrorCode.IO_ERROR, "无权读取所选文档", e)
        } catch (e: IOException) {
            throw QuantGatewayException(QuantErrorCode.IO_ERROR, "打开所选文档失败", e)
        } ?: throw QuantGatewayException(QuantErrorCode.IO_ERROR, "所选文档流不可读")

        return stream.use { importStream(it, validId) }
    }

    companion object {
        const val BUFFER_SIZE_BYTES: Int = 64 * 1024
        const val DEFAULT_MAX_BYTES: Long = 256L * 1024L * 1024L
    }
}
