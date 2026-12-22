package org.mobileagent.v2.app.terminal

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import org.mobileagent.v2.app.BuildConfig
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

data class BootstrapMeta(
    val filesExtracted: Long,
    val symlinksCreated: Long,
    val executablesChmodded: Long,
    val totalBytes: Long,
    val installedAtEpochMs: Long,
    val packageName: String,
)

sealed class BootstrapStatus {
    abstract val isTermuxPackage: Boolean
    abstract val compatibilityHint: String?

    data class NotInstalled(
        override val isTermuxPackage: Boolean,
        override val compatibilityHint: String?,
        val detail: String,
    ) : BootstrapStatus()

    data class Installed(
        val prefixPath: String,
        val shellPath: String,
        val meta: BootstrapMeta,
        override val isTermuxPackage: Boolean,
        override val compatibilityHint: String?,
    ) : BootstrapStatus()
}

/**
 * Manages atomic streaming installation and environment preparation of the Termux-compatible
 * `bootstrap-aarch64.zip` runtime under `filesDir/{usr,home,tmp}`.
 *
 * Streams input in fixed 64 KB chunks with a 256 MB hard write cap, delegates extraction and
 * Zip-Slip/SYMLINKS validation to [TerminalEngineGateway.extractBootstrapZip], persists
 * `.mars_bootstrap_meta.json` atomically (`flush` + `fd.sync` + atomic `rename`), and
 * unconditionally cleans all `.tmp` staging files on every exit path.
 */
class WorkstationBootstrapManager(
    val filesDir: File,
    private val gateway: TerminalEngineGateway,
    private val currentPackageName: String,
    private val workstationMode: Boolean = false,
    private val maxZipBytes: Long = DEFAULT_MAX_ZIP_BYTES,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
) {
    constructor(
        context: Context,
        gateway: TerminalEngineGateway,
    ) : this(
        filesDir = context.applicationContext.filesDir,
        gateway = gateway,
        currentPackageName = context.applicationContext.packageName,
        workstationMode = BuildConfig.WORKSTATION_MODE,
    )

    init {
        require(maxZipBytes > 0L) { "maxZipBytes must be positive" }
    }

    val prefixDir: File = File(filesDir, "usr")
    val homeDir: File = File(filesDir, "home")
    val tmpDir: File = File(filesDir, "tmp")
    val metaFile: File = File(filesDir, META_FILE_NAME)

    fun inspectStatus(): BootstrapStatus {
        val isTermux = currentPackageName == TERMUX_PACKAGE_NAME
        val hint = buildCompatibilityHint(isTermux)
        val shellFile = File(prefixDir, "bin/sh")
        if (!shellFile.isFile || !shellFile.canExecute()) {
            return BootstrapStatus.NotInstalled(
                isTermuxPackage = isTermux,
                compatibilityHint = hint,
                detail = "未检测到可执行的 usr/bin/sh，尚未完成工作站引导包安装",
            )
        }
        val meta = readMetaOrNull()
            ?: return BootstrapStatus.NotInstalled(
                isTermuxPackage = isTermux,
                compatibilityHint = hint,
                detail = "缺少有效的引导元数据 $META_FILE_NAME，请重新导入引导包",
            )
        runCatching(::configureTunaMirrors)
        return BootstrapStatus.Installed(
            prefixPath = prefixDir.absolutePath,
            shellPath = shellFile.absolutePath,
            meta = meta,
            isTermuxPackage = isTermux,
            compatibilityHint = hint,
        )
    }

    fun installFromZipFile(zipFile: File): BootstrapMeta {
        if (!zipFile.isFile || !zipFile.canRead()) {
            throw TerminalGatewayException(
                code = TerminalErrorCode.IO_FAILED,
                userMessage = "引导压缩包不存在或不可读",
            )
        }
        return installFromInputStream { FileInputStream(zipFile) }
    }

    fun installFromContentUri(contentResolver: ContentResolver, uri: Uri): BootstrapMeta {
        return installFromInputStream {
            try {
                contentResolver.openInputStream(uri)
            } catch (e: SecurityException) {
                throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "无权读取所选引导包文档", e)
            } catch (e: IOException) {
                throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "打开所选引导包文档失败", e)
            } ?: throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "所选引导包文档流不可读")
        }
    }

    fun installFromInputStream(inputStreamProvider: () -> InputStream): BootstrapMeta {
        ensureDirectoryExists(filesDir, "无法创建工作站根目录")
        val canonicalRoot = try {
            filesDir.canonicalFile
        } catch (e: IOException) {
            throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "无法解析工作站根目录路径", e)
        }

        val tempZip = File(
            canonicalRoot,
            ".mars_bootstrap_${UUID.randomUUID().toString().replace("-", "").take(16)}.zip.tmp",
        )
        val canonicalTempZip = try {
            tempZip.canonicalFile
        } catch (e: IOException) {
            throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "无法解析暂存压缩包路径", e)
        }
        if (canonicalTempZip.parentFile != canonicalRoot) {
            throw TerminalGatewayException(TerminalErrorCode.SECURITY_VIOLATION, "拒绝非法暂存路径")
        }

        try {
            val totalCopied = streamToTempFile(inputStreamProvider, canonicalTempZip)
            if (totalCopied == 0L) {
                throw TerminalGatewayException(
                    code = TerminalErrorCode.BOOTSTRAP_INVALID_FORMAT,
                    userMessage = "引导压缩包为空",
                )
            }

            val summary = gateway.extractBootstrapZip(
                zipPath = canonicalTempZip.canonicalPath,
                targetUsrDir = File(canonicalRoot, "usr").path,
            )

            ensurePrivateDir0700(homeDir, "无法创建工作站 home 目录")
            ensurePrivateDir0700(tmpDir, "无法创建工作站 tmp 目录")

            configureTunaMirrors()

            val meta = BootstrapMeta(
                filesExtracted = summary.filesExtracted,
                symlinksCreated = summary.symlinksCreated,
                executablesChmodded = summary.executablesChmodded,
                totalBytes = summary.totalBytes,
                installedAtEpochMs = nowEpochMs(),
                packageName = currentPackageName,
            )
            writeMetaAtomic(canonicalRoot, meta)
            return meta
        } catch (e: TerminalGatewayException) {
            throw e
        } catch (e: IOException) {
            throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "引导包安装读写失败", e)
        } finally {
            if (canonicalTempZip.exists()) {
                canonicalTempZip.delete()
            }
        }
    }

    fun buildTermuxEnvironment(): Map<String, String> {
        val prefix = prefixDir.absolutePath
        val home = homeDir.absolutePath
        val tmp = tmpDir.absolutePath
        return linkedMapOf(
            "PREFIX" to prefix,
            "HOME" to home,
            "TMPDIR" to tmp,
            "PATH" to "$prefix/bin",
            "LD_LIBRARY_PATH" to "$prefix/lib",
            "TERM" to "xterm-256color",
            "LANG" to "en_US.UTF-8",
        )
    }

    /** Repoints only untouched Termux defaults, preserving any user-selected repositories. */
    fun configureTunaMirrors() {
        val aptDir = File(prefixDir, "etc/apt")
        val mainSources = File(aptDir, "sources.list")
        if (!mainSources.exists()) {
            aptDir.mkdirs()
            mainSources.writeText(TUNA_MAIN_SOURCE)
        } else if (mainSources.isFile) {
            val content = mainSources.readText(StandardCharsets.UTF_8)
            if (OFFICIAL_TERMUX_HOSTS.any(content::contains)) mainSources.writeText(TUNA_MAIN_SOURCE)
        }

        val sourceParts = File(aptDir, "sources.list.d")
        sourceParts.listFiles { file -> file.isFile && file.extension == "list" }.orEmpty().forEach { file ->
            val content = file.readText(StandardCharsets.UTF_8)
            if (OFFICIAL_TERMUX_HOSTS.any(content::contains)) {
                val mirrored = OFFICIAL_TERMUX_URL.replace(content, "$TUNA_TERMUX_BASE_URL/")
                file.writeText(mirrored, StandardCharsets.UTF_8)
            }
        }

        val mirrorsDir = File(prefixDir, "etc/termux/mirrors")
        val mainlandMirror = File(mirrorsDir, "chinese_mainland/mirrors.tuna.tsinghua.edu.cn")
        val chosenMirrors = File(mirrorsDir, "chosen_mirrors")
        if (!chosenMirrors.exists() && mainlandMirror.isFile) {
            mirrorsDir.mkdirs()
            runCatching {
                Files.createSymbolicLink(chosenMirrors.toPath(), java.nio.file.Paths.get("chinese_mainland/mirrors.tuna.tsinghua.edu.cn"))
            }.onFailure {
                mainlandMirror.copyTo(chosenMirrors, overwrite = false)
            }
        }
    }

    private fun buildCompatibilityHint(isTermux: Boolean): String? = when {
        isTermux -> null
        workstationMode -> "当前工作站包名为 $currentPackageName（非 $TERMUX_PACKAGE_NAME），部分预编译绝对路径可能不兼容"
        else -> "当前运行于标准版包名 $currentPackageName（非 $TERMUX_PACKAGE_NAME），仅限兼容诊断模式；完整 Termux 二进制路径请使用 workstation 变体"
    }

    private fun streamToTempFile(
        inputStreamProvider: () -> InputStream,
        destination: File,
    ): Long {
        val buffer = ByteArray(BUFFER_SIZE_BYTES)
        var totalWritten = 0L
        inputStreamProvider().use { input ->
            FileOutputStream(destination).use { fos ->
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    if (read == 0) continue
                    val nextTotal = totalWritten + read.toLong()
                    if (nextTotal > maxZipBytes) {
                        throw TerminalGatewayException(
                            code = TerminalErrorCode.BOOTSTRAP_LIMIT_EXCEEDED,
                            userMessage = "引导压缩包超过硬限 ($maxZipBytes B)，已中止导入",
                        )
                    }
                    fos.write(buffer, 0, read)
                    totalWritten = nextTotal
                }
                fos.flush()
                fos.fd.sync()
            }
        }
        return totalWritten
    }

    private fun ensureDirectoryExists(dir: File, errorMessage: String) {
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, errorMessage)
        }
    }

    private fun ensurePrivateDir0700(dir: File, errorMessage: String) {
        ensureDirectoryExists(dir, errorMessage)
        try {
            Files.setPosixFilePermissions(
                dir.toPath(),
                PosixFilePermissions.fromString("rwx------"),
            )
        } catch (_: UnsupportedOperationException) {
            dir.setReadable(false, false)
            dir.setWritable(false, false)
            dir.setExecutable(false, false)
            dir.setReadable(true, true)
            dir.setWritable(true, true)
            dir.setExecutable(true, true)
        } catch (e: IOException) {
            throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "$errorMessage（权限设置失败）", e)
        }
    }

    private fun writeMetaAtomic(canonicalRoot: File, meta: BootstrapMeta) {
        val target = File(canonicalRoot, META_FILE_NAME)
        val tempMeta = File(
            canonicalRoot,
            ".$META_FILE_NAME.${UUID.randomUUID().toString().replace("-", "").take(12)}.tmp",
        )
        val payload = encodeMetaJson(meta).toByteArray(StandardCharsets.UTF_8)
        try {
            FileOutputStream(tempMeta).use { fos ->
                fos.write(payload)
                fos.flush()
                fos.fd.sync()
            }
            moveAtomic(tempMeta, target)
        } catch (e: IOException) {
            throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "引导元数据落盘失败", e)
        } finally {
            if (tempMeta.exists()) {
                tempMeta.delete()
            }
        }
    }

    private fun moveAtomic(source: File, destination: File) {
        try {
            Files.move(
                source.toPath(),
                destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun readMetaOrNull(): BootstrapMeta? {
        if (!metaFile.isFile) return null
        val text = runCatching { metaFile.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        return decodeMetaJson(text)
    }

    companion object {
        const val BUFFER_SIZE_BYTES: Int = 64 * 1024
        const val DEFAULT_MAX_ZIP_BYTES: Long = 256L * 1024L * 1024L
        const val TERMUX_PACKAGE_NAME: String = "com.termux"
        const val META_FILE_NAME: String = ".mars_bootstrap_meta.json"
        const val TUNA_MAIN_SOURCE = "deb https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main stable main\n"
        const val TUNA_TERMUX_BASE_URL = "https://mirrors.tuna.tsinghua.edu.cn/termux/apt"
        private val OFFICIAL_TERMUX_HOSTS = listOf("packages-cf.termux.dev", "packages.termux.dev")
        private val OFFICIAL_TERMUX_URL = Regex("https?://(?:packages-cf\\.termux\\.dev|packages\\.termux\\.dev)/(?:apt/)?")

        internal fun encodeMetaJson(meta: BootstrapMeta): String = buildString {
            append('{')
            append("\"files_extracted\":").append(meta.filesExtracted).append(',')
            append("\"symlinks_created\":").append(meta.symlinksCreated).append(',')
            append("\"executables_chmodded\":").append(meta.executablesChmodded).append(',')
            append("\"total_bytes\":").append(meta.totalBytes).append(',')
            append("\"installed_at_epoch_ms\":").append(meta.installedAtEpochMs).append(',')
            append("\"package_name\":\"").append(escapeJsonString(meta.packageName)).append('"')
            append("}\n")
        }

        internal fun decodeMetaJson(raw: String): BootstrapMeta? {
            val trimmed = raw.trim()
            if (!trimmed.startsWith('{') || !trimmed.endsWith('}')) return null
            val files = extractLongField(trimmed, "files_extracted") ?: return null
            val symlinks = extractLongField(trimmed, "symlinks_created") ?: return null
            val executables = extractLongField(trimmed, "executables_chmodded") ?: return null
            val totalBytes = extractLongField(trimmed, "total_bytes") ?: return null
            val installedAt = extractLongField(trimmed, "installed_at_epoch_ms") ?: return null
            val packageName = extractStringField(trimmed, "package_name") ?: return null
            return BootstrapMeta(
                filesExtracted = files,
                symlinksCreated = symlinks,
                executablesChmodded = executables,
                totalBytes = totalBytes,
                installedAtEpochMs = installedAt,
                packageName = packageName,
            )
        }

        private fun escapeJsonString(value: String): String = buildString(value.length) {
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code >= 0x20) append(ch)
                }
            }
        }

        private fun extractLongField(json: String, field: String): Long? {
            val regex = Regex("\"$field\"\\s*:\\s*(-?\\d+)")
            return regex.find(json)?.groupValues?.getOrNull(1)?.toLongOrNull()
        }

        private fun extractStringField(json: String, field: String): String? {
            val regex = Regex("\"$field\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
            val raw = regex.find(json)?.groupValues?.getOrNull(1) ?: return null
            return raw.replace("\\\"", "\"").replace("\\\\", "\\")
        }
    }
}
