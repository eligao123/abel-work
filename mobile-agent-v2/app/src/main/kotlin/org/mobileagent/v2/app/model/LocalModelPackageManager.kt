package org.mobileagent.v2.app.model

import android.content.Context
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.voice.plugins.ApprovalVoicePackContract
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream

private fun LocalModelCategory.requiresStrictRemoteChecksum(): Boolean =
    this == LocalModelCategory.EMBEDDING ||
        this == LocalModelCategory.OFFLINE_LLM ||
        this == LocalModelCategory.KNOWLEDGE_BASE ||
        this == LocalModelCategory.TTS

data class ActiveLocalModelIds(
    val voiceprintModelId: String? = null,
    val asrModelId: String? = null,
    val offlineLlmModelId: String? = null,
    val activeTtsModelId: String? = null,
)

data class RemoteStreamResponse(
    val inputStream: InputStream,
    val contentLength: Long = -1L,
    val statusCode: Int = 200,
) : AutoCloseable {
    val httpStatus: Int get() = statusCode

    override fun close() = inputStream.close()
}

enum class LocalModelErrorCode {
    NETWORK_ERROR,
    SHA256_MISMATCH,
    ZIP_SLIP_REJECTED,
    MISSING_ENTRY_FILES,
    IO_ERROR,
    CANCELLED,
    INVALID_MODEL,
}

class LocalModelPackageException(
    val code: LocalModelErrorCode,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

sealed interface LocalModelInstallState {
    data object NotInstalled : LocalModelInstallState

    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val percent: Int,
        val stageLabel: String = "下载中",
    ) : LocalModelInstallState

    data object Verifying : LocalModelInstallState

    data class Installed(
        val modelId: String,
        val category: LocalModelCategory,
        val directory: File,
        val installedBytes: Long,
        val primaryEntrySha256: String,
    ) : LocalModelInstallState

    data class Error(
        val code: LocalModelErrorCode,
        val message: String,
    ) : LocalModelInstallState
}

data class InstalledLocalModel(
    val item: LocalModelPackageItem,
    val directory: File,
    val totalBytes: Long,
    val primaryEntrySha256: String,
) {
    fun file(name: String): File = File(directory, name)
}

data class InstalledEmbeddingModelFiles(
    val modelId: String,
    val modelFile: File,
    val vocabFile: File,
    val dimension: Int = 512,
    val maxSequenceLength: Int = 512,
    val poolingMode: Int = POOLING_CLS,
    val totalBytes: Long = 0L,
) {
    companion object {
        const val POOLING_CLS = 0
        const val POOLING_MEAN = 1
        const val MIN_DIMENSION = 1
        const val MAX_DIMENSION = 8192
        const val MIN_SEQUENCE_LENGTH = 2
        const val MAX_SEQUENCE_LENGTH = 512
    }
}

data class LocalModelPackageSnapshot(
    val activeVoiceprintModelId: String?,
    val activeAsrModelId: String?,
    val states: Map<String, LocalModelInstallState>,
    val manifest: LocalModelManifest,
    val activeOfflineLlmModelId: String? = null,
    val activeTtsModelId: String? = null,
) {
    fun stateOf(modelId: String): LocalModelInstallState =
        states[modelId] ?: LocalModelInstallState.NotInstalled

    fun activeIdFor(category: LocalModelCategory): String? = when (category) {
        LocalModelCategory.VOICEPRINT -> activeVoiceprintModelId
        LocalModelCategory.ASR -> activeAsrModelId
        LocalModelCategory.OFFLINE_LLM -> activeOfflineLlmModelId
        LocalModelCategory.EMBEDDING -> null
        LocalModelCategory.KNOWLEDGE_BASE -> null
        LocalModelCategory.TTS -> activeTtsModelId
    }

    fun isInstalled(modelId: String): Boolean =
        states[modelId] is LocalModelInstallState.Installed

    fun installedModel(category: LocalModelCategory, modelId: String): InstalledLocalModel? {
        val item = manifest.find(category, modelId) ?: return null
        val state = states[item.modelId] as? LocalModelInstallState.Installed ?: return null
        return InstalledLocalModel(item, state.directory, state.installedBytes, state.primaryEntrySha256)
    }
}

/**
 * Generic fail-closed manager for downloading, verifying (SHA-256), extracting (Zip-Slip guarded),
 * atomically installing, selecting, and uninstalling on-device model packages under `files/models/<category>/<modelId>/`.
 */
class LocalModelPackageManager internal constructor(
    private val storageRoot: File,
    initialManifest: LocalModelManifest = DefaultLocalModelManifest.MANIFEST,
    private val loadActiveIds: () -> ActiveLocalModelIds,
    private val saveActiveIds: (ActiveLocalModelIds) -> Unit,
    private val marsOpsBaseUrlProvider: () -> String? = { null },
    private val customMirrorPrefixProvider: () -> String? = { null },
    private val legacyOfflineAsrRoot: File? = null,
    private val remoteStreamOpener: ((String) -> RemoteStreamResponse)? = null,
    private val manifestFetcher: (String) -> String = ::fetchHttpText,
    private val executor: Executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mars-local-model-pkg").apply { isDaemon = true }
    },
    private val onBeforeModelMutated: (LocalModelCategory, String) -> Unit = { _, _ -> },
    private val resumableStreamOpener: ((String, Long) -> RemoteStreamResponse)? = null,
) {
    constructor(
        context: Context,
        marsOpsBaseUrlProvider: () -> String? = { null },
        customMirrorPrefixProvider: () -> String? = {
            MarsControlPrefsStore.load(context.applicationContext).offlineAsr.modelMirrorPrefix
        },
        onBeforeModelMutated: (LocalModelCategory, String) -> Unit = { _, _ -> },
    ) : this(
        storageRoot = File(context.applicationContext.filesDir, ROOT_DIR_NAME),
        initialManifest = DefaultLocalModelManifest.MANIFEST,
        loadActiveIds = {
            val offlineAsr = MarsControlPrefsStore.load(context.applicationContext).offlineAsr
            ActiveLocalModelIds(
                voiceprintModelId = offlineAsr.activeVoiceprintModelId,
                asrModelId = offlineAsr.activePackId,
                offlineLlmModelId = offlineAsr.activeOfflineLlmModelId,
                activeTtsModelId = offlineAsr.activeTtsModelId,
            )
        },
        saveActiveIds = { ids ->
            val appCtx = context.applicationContext
            val current = MarsControlPrefsStore.load(appCtx)
            MarsControlPrefsStore.save(
                appCtx,
                current.copy(
                    offlineAsr = current.offlineAsr.copy(
                        activeVoiceprintModelId = ids.voiceprintModelId,
                        activePackId = ids.asrModelId,
                        activeOfflineLlmModelId = ids.offlineLlmModelId,
                        activeTtsModelId = ids.activeTtsModelId,
                    ).normalized(),
                ),
            )
        },
        marsOpsBaseUrlProvider = marsOpsBaseUrlProvider,
        customMirrorPrefixProvider = customMirrorPrefixProvider,
        legacyOfflineAsrRoot = File(context.applicationContext.filesDir, "offline-asr"),
        onBeforeModelMutated = onBeforeModelMutated,
    )

    private val stateLock = Any()
    private val listeners = CopyOnWriteArraySet<(LocalModelPackageSnapshot) -> Unit>()
    private val transientStates = mutableMapOf<String, LocalModelInstallState>()
    private val cancelFlags = mutableMapOf<String, AtomicBoolean>()
    private val tempNonce = AtomicLong(0L)
    @Volatile
    private var currentManifest: LocalModelManifest = loadInitialManifest(initialManifest)

    private fun manifestCacheFile(): File = File(storageRoot, REMOTE_MANIFEST_CACHE_FILE)

    private fun loadInitialManifest(base: LocalModelManifest): LocalModelManifest {
        val cache = manifestCacheFile()
        if (!cache.isFile || cache.length() <= 0L || cache.length() > MAX_MANIFEST_BYTES.toLong()) return base
        return runCatching {
            val cached = LocalModelManifest.parseJson(cache.readText(StandardCharsets.UTF_8))
            LocalModelManifest.merge(base, cached)
        }.getOrElse { base }
    }

    fun manifest(): LocalModelManifest = currentManifest

    fun addListener(listener: (LocalModelPackageSnapshot) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (LocalModelPackageSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun replaceManifest(next: LocalModelManifest): LocalModelPackageSnapshot {
        currentManifest = next
        return notifyListeners()
    }

    fun refreshManifestFromMarsOpsAsync(onDone: (Result<LocalModelManifest>) -> Unit = {}) {
        val rawBase = marsOpsBaseUrlProvider()?.trim()?.trimEnd('/')
        val validBase = LocalModelManifest.normalizeMirrorPrefix(rawBase)
        if (validBase == null) {
            onDone(Result.failure(LocalModelPackageException(LocalModelErrorCode.NETWORK_ERROR, "未配置有效的 Mars Ops 地址")))
            return
        }
        executor.execute {
            val result = runCatching {
                val url = "$validBase/api/models/manifest"
                val json = manifestFetcher(url)
                val remote = LocalModelManifest.parseJson(json)
                val merged = LocalModelManifest.merge(DefaultLocalModelManifest.MANIFEST, remote)
                currentManifest = merged
                merged
            }
            if (result.isSuccess) notifyListeners()
            onDone(result)
        }
    }

    fun refreshManifestFromRemoteAsync(
        catalogUrl: String = DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL,
        pinnedPublicKeySpkiB64: String? = ModelCatalogVerifier.OFFICIAL_PUBLIC_KEY_SPKI_B64,
        allowUnsignedCustom: Boolean = false,
        onDone: (Result<LocalModelManifest>) -> Unit = {},
    ) {
        executor.execute {
            val result = runCatching {
                val cleanUrl = catalogUrl.trim()
                ModelCatalogVerifier.validateRemoteCatalogUrl(cleanUrl)
                val json = manifestFetcher(cleanUrl)
                if (json.toByteArray(StandardCharsets.UTF_8).size > MAX_MANIFEST_BYTES) {
                    throw LocalModelPackageException(LocalModelErrorCode.INVALID_MODEL, "模型清单体积超出限制")
                }
                val remote = LocalModelManifest.parseJson(json)
                val trustState = ModelCatalogVerifier.verifyRemoteCatalog(
                    url = cleanUrl,
                    manifest = remote,
                    cachedRevision = currentManifest.catalogRevision,
                    pinnedPublicKeySpkiB64 = pinnedPublicKeySpkiB64,
                    allowUnsignedCustom = allowUnsignedCustom,
                )
                val merged = LocalModelManifest.merge(DefaultLocalModelManifest.MANIFEST, remote).copy(
                    trustSource = trustState.name,
                )
                persistRemoteManifestCacheAtomically(merged)
                currentManifest = merged
                merged
            }
            if (result.isSuccess) notifyListeners()
            onDone(result)
        }
    }

    private fun persistRemoteManifestCacheAtomically(manifest: LocalModelManifest) {
        val cache = manifestCacheFile()
        val parent = cache.parentFile ?: throw LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "无法定位模型目录缓存目录")
        if (!parent.exists() && !parent.mkdirs()) {
            throw LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "无法创建模型目录缓存目录")
        }
        val bytes = manifest.toJson().toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > MAX_MANIFEST_BYTES) {
            throw LocalModelPackageException(LocalModelErrorCode.INVALID_MODEL, "模型清单体积超出限制")
        }
        val temp = File(parent, ".${cache.name}.tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (!temp.renameTo(cache)) {
                cache.delete()
                if (!temp.renameTo(cache)) {
                    throw LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "无法原子写入模型目录缓存")
                }
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    fun snapshot(): LocalModelPackageSnapshot {
        val manifestSnapshot = currentManifest
        val consistentActive = resolveConsistentActiveIds(manifestSnapshot)
        val states = synchronized(stateLock) {
            manifestSnapshot.models.associate { item ->
                val state = transientStates[item.modelId] ?: detectInstalledState(item)
                item.modelId to state
            }
        }
        return LocalModelPackageSnapshot(
            activeVoiceprintModelId = consistentActive.voiceprintModelId,
            activeAsrModelId = consistentActive.asrModelId,
            states = states,
            manifest = manifestSnapshot,
            activeOfflineLlmModelId = consistentActive.offlineLlmModelId,
            activeTtsModelId = consistentActive.activeTtsModelId,
        )
    }

    fun installedModel(category: LocalModelCategory, modelId: String): InstalledLocalModel? {
        val item = currentManifest.find(category, modelId) ?: return null
        return detectInstalledModel(item)
    }

    fun activeInstalledModel(category: LocalModelCategory): InstalledLocalModel? {
        val activeIds = resolveConsistentActiveIds(currentManifest)
        val activeId = when (category) {
            LocalModelCategory.VOICEPRINT -> activeIds.voiceprintModelId
            LocalModelCategory.ASR -> activeIds.asrModelId
            LocalModelCategory.OFFLINE_LLM -> activeIds.offlineLlmModelId
            LocalModelCategory.EMBEDDING -> null
            LocalModelCategory.KNOWLEDGE_BASE -> null
            LocalModelCategory.TTS -> activeIds.activeTtsModelId
        } ?: return null
        return installedModel(category, activeId)
    }

    /**
     * Returns the installed directory for the active offline neural TTS package, falling back to
     * the first installed TTS package when the active id is unset or stale, or null when none is installed.
     */
    fun activeInstalledTtsDirectory(): File? {
        val manifestSnapshot = currentManifest
        val activeTtsId = resolveConsistentActiveIds(manifestSnapshot).activeTtsModelId
        if (activeTtsId != null) {
            val activeItem = manifestSnapshot.find(LocalModelCategory.TTS, activeTtsId)
            if (activeItem != null) {
                detectInstalledModel(activeItem)?.let { return it.directory }
            }
        }
        val fallback = manifestSnapshot.modelsFor(LocalModelCategory.TTS)
            .firstOrNull { detectInstalledModel(it) != null }
            ?: return null
        return detectInstalledModel(fallback)?.directory
    }

    fun setActiveModel(category: LocalModelCategory, modelId: String): Boolean {
        val item = currentManifest.find(category, modelId) ?: return false
        if (detectInstalledModel(item) == null) return false
        val current = loadActiveIds()
        val updated = when (category) {
            LocalModelCategory.VOICEPRINT -> if (current.voiceprintModelId == item.modelId) current else current.copy(voiceprintModelId = item.modelId)
            LocalModelCategory.ASR -> if (current.asrModelId == item.modelId) current else current.copy(asrModelId = item.modelId)
            LocalModelCategory.OFFLINE_LLM -> if (current.offlineLlmModelId == item.modelId) current else current.copy(offlineLlmModelId = item.modelId)
            LocalModelCategory.EMBEDDING -> current
            LocalModelCategory.KNOWLEDGE_BASE -> current
            LocalModelCategory.TTS -> if (current.activeTtsModelId == item.modelId) current else current.copy(activeTtsModelId = item.modelId)
        }
        if (updated != current) {
            val previous = when (category) {
                LocalModelCategory.VOICEPRINT -> current.voiceprintModelId
                LocalModelCategory.ASR -> current.asrModelId
                LocalModelCategory.OFFLINE_LLM -> current.offlineLlmModelId
                LocalModelCategory.EMBEDDING -> null
                LocalModelCategory.KNOWLEDGE_BASE -> null
                LocalModelCategory.TTS -> current.activeTtsModelId
            }
            onBeforeModelMutated(category, previous ?: item.modelId)
            saveActiveIds(updated)
        }
        notifyListeners()
        return true
    }

    fun cancelDownload(modelId: String) {
        synchronized(stateLock) {
            cancelFlags[modelId]?.set(true)
        }
    }

    fun startDownload(
        category: LocalModelCategory,
        modelId: String,
        autoActivate: Boolean = true,
        onProgress: (downloadedBytes: Long, totalBytes: Long, percent: Int) -> Unit = { _, _, _ -> },
        onDone: (Result<InstalledLocalModel>) -> Unit = {},
    ): Boolean {
        val item = currentManifest.find(category, modelId) ?: run {
            onDone(Result.failure(LocalModelPackageException(LocalModelErrorCode.INVALID_MODEL, "未知模型：$modelId")))
            return false
        }
        val cancelFlag = synchronized(stateLock) {
            val current = transientStates[item.modelId]
            if (current is LocalModelInstallState.Downloading || current is LocalModelInstallState.Verifying) {
                return false
            }
            val flag = AtomicBoolean(false)
            cancelFlags[item.modelId] = flag
            transientStates[item.modelId] = LocalModelInstallState.Downloading(
                downloadedBytes = 0L,
                totalBytes = item.sizeBytes,
                percent = 0,
                stageLabel = "准备下载",
            )
            flag
        }
        notifyListeners()
        executor.execute {
            val result = runCatching {
                downloadAndInstallBlocking(
                    item = item,
                    autoActivate = autoActivate,
                    cancelFlag = cancelFlag,
                    onProgress = onProgress,
                )
            }
            synchronized(stateLock) {
                cancelFlags.remove(item.modelId)
                val err = result.exceptionOrNull()
                if (err == null || (err as? LocalModelPackageException)?.code == LocalModelErrorCode.CANCELLED) {
                    transientStates.remove(item.modelId)
                } else {
                    val code = (err as? LocalModelPackageException)?.code ?: LocalModelErrorCode.IO_ERROR
                    transientStates[item.modelId] = LocalModelInstallState.Error(
                        code = code,
                        message = (err.message ?: "模型下载失败").take(120),
                    )
                }
            }
            notifyListeners()
            onDone(result)
        }
        return true
    }

    fun downloadAndInstallBlocking(
        item: LocalModelPackageItem,
        autoActivate: Boolean = true,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (downloadedBytes: Long, totalBytes: Long, percent: Int) -> Unit = { _, _, _ -> },
    ): InstalledLocalModel {
        requireEmbeddingRemoteChecksums(item)
        val tmpDir = File(storageRoot, ".tmp")
        if (!tmpDir.exists() && !tmpDir.mkdirs()) {
            throw LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "无法创建模型临时目录")
        }
        val staging = stagingDir(item.category, item.modelId)
        staging.deleteRecursively()
        val tempDownload = File(tmpDir, "download-${item.modelId}-${tempNonce.incrementAndGet()}.tmp")
        try {
            val resolvedUrls = LocalModelManifest.resolveDownloadUrls(
                item = item,
                marsOpsBaseUrl = marsOpsBaseUrlProvider(),
                customMirrorPrefix = customMirrorPrefixProvider(),
            )
            var lastError: Throwable? = null
            var installed: InstalledLocalModel? = null

            for (url in resolvedUrls) {
                if (cancelFlag.get()) throw LocalModelPackageException(LocalModelErrorCode.CANCELLED, "已取消下载")
                tempDownload.delete()
                staging.deleteRecursively()
                val attempt = runCatching {
                    streamUrlToFile(
                        url = url,
                        target = tempDownload,
                        expectedTotalBytes = item.sizeBytes,
                        cancelFlag = cancelFlag,
                    ) { downloaded, total, percent ->
                        updateTransientState(
                            item.modelId,
                            LocalModelInstallState.Downloading(downloaded, total, percent, "下载中"),
                        )
                        onProgress(downloaded, total, percent)
                    }
                    if (cancelFlag.get()) throw LocalModelPackageException(LocalModelErrorCode.CANCELLED, "已取消下载")
                    updateTransientState(item.modelId, LocalModelInstallState.Verifying)
                    val archiveSha = computeSha256(tempDownload)
                    if (item.sha256.isNotBlank() && !item.matchesDigest(archiveSha)) {
                        tempDownload.delete()
                        throw LocalModelPackageException(
                            LocalModelErrorCode.SHA256_MISMATCH,
                            "SHA-256 校验失败，已拒绝安装（${item.displayName}）",
                        )
                    }
                    prepareStagingFromPayload(item, tempDownload, staging, url)
                    promoteStagingToInstalled(item, staging)
                }
                if (attempt.isSuccess) {
                    installed = attempt.getOrThrow()
                    break
                } else {
                    tempDownload.delete()
                    staging.deleteRecursively()
                    val err = attempt.exceptionOrNull()
                    if ((err as? LocalModelPackageException)?.code == LocalModelErrorCode.CANCELLED) throw err!!
                    if ((err as? LocalModelPackageException)?.code == LocalModelErrorCode.ZIP_SLIP_REJECTED) throw err!!
                    lastError = err
                }
            }

            if (installed == null && item.fileArtifacts.isNotEmpty() &&
                (lastError as? LocalModelPackageException)?.code != LocalModelErrorCode.SHA256_MISMATCH
            ) {
                staging.deleteRecursively()
                if (!staging.mkdirs()) {
                    throw LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "无法创建模型暂存目录")
                }
                installed = downloadMultiArtifactFallback(
                    item = item,
                    tmpDir = tmpDir,
                    staging = staging,
                    cancelFlag = cancelFlag,
                    onProgress = onProgress,
                )
            }

            val result = installed ?: throw (lastError as? LocalModelPackageException
                ?: LocalModelPackageException(
                    LocalModelErrorCode.NETWORK_ERROR,
                    lastError?.message ?: "模型下载失败，请检查网络或地址配置",
                    lastError,
                ))

            if (autoActivate) {
                persistActiveOnInstall(item.category, item.modelId, forceActivate = true)
            } else {
                ensureActiveSelectedAfterInstall(item.category, item.modelId)
            }
            return result
        } finally {
            tempDownload.delete()
            staging.deleteRecursively()
        }
    }

    fun importZipAsync(
        category: LocalModelCategory,
        modelId: String,
        openZipStream: () -> InputStream?,
        autoActivate: Boolean = true,
        onDone: (Result<InstalledLocalModel>) -> Unit = {},
    ) {
        val item = currentManifest.find(category, modelId) ?: run {
            onDone(Result.failure(LocalModelPackageException(LocalModelErrorCode.INVALID_MODEL, "未知模型：$modelId")))
            return
        }
        synchronized(stateLock) {
            val current = transientStates[item.modelId]
            if (current is LocalModelInstallState.Downloading || current is LocalModelInstallState.Verifying) {
                onDone(Result.failure(LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "当前模型正在处理中")))
                return
            }
            transientStates[item.modelId] = LocalModelInstallState.Verifying
        }
        notifyListeners()
        executor.execute {
            val result = runCatching {
                val stream = openZipStream() ?: throw LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "无法读取所选压缩包")
                stream.use { importZipBlocking(item, it, autoActivate = autoActivate) }
            }
            synchronized(stateLock) {
                transientStates.remove(item.modelId)
                result.exceptionOrNull()?.let { err ->
                    val code = (err as? LocalModelPackageException)?.code ?: LocalModelErrorCode.IO_ERROR
                    transientStates[item.modelId] = LocalModelInstallState.Error(code, (err.message ?: "导入失败").take(120))
                }
            }
            notifyListeners()
            onDone(result)
        }
    }

    fun importZipBlocking(
        item: LocalModelPackageItem,
        zipStream: InputStream,
        autoActivate: Boolean = false,
        enforceArchiveSha256: Boolean = false,
    ): InstalledLocalModel {
        val tmpDir = File(storageRoot, ".tmp")
        if (!tmpDir.exists() && !tmpDir.mkdirs()) {
            throw LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "无法创建模型临时目录")
        }
        val tempZip = File(tmpDir, "import-${item.modelId}-${tempNonce.incrementAndGet()}.zip")
        val staging = stagingDir(item.category, item.modelId)
        staging.deleteRecursively()
        try {
            FileOutputStream(tempZip).use { out ->
                val buffer = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    val read = zipStream.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                }
            }
            if ((enforceArchiveSha256 || item.category.requiresStrictRemoteChecksum()) && item.sha256.isNotBlank()) {
                val sha = computeSha256(tempZip)
                if (!item.matchesDigest(sha)) {
                    tempZip.delete()
                    throw LocalModelPackageException(LocalModelErrorCode.SHA256_MISMATCH, "压缩包 SHA-256 校验失败")
                }
            }
            extractZipToStaging(item, tempZip, staging)
            val verifyArtifacts = item.sha256.isBlank() || (item.category.requiresStrictRemoteChecksum() &&
                item.fileArtifacts.any { it.sha256.isNotBlank() })
            verifyStagingEntryFiles(item, staging, verifyArtifacts = verifyArtifacts)
            val installed = promoteStagingToInstalled(item, staging)
            if (autoActivate) {
                persistActiveOnInstall(item.category, item.modelId, forceActivate = true)
            } else {
                ensureActiveSelectedAfterInstall(item.category, item.modelId)
            }
            return installed
        } finally {
            tempZip.delete()
            staging.deleteRecursively()
        }
    }

    fun importSingleFileAsync(
        category: LocalModelCategory,
        modelId: String,
        openFileStream: () -> InputStream?,
        autoActivate: Boolean = true,
        onDone: (Result<InstalledLocalModel>) -> Unit = {},
    ) {
        val item = currentManifest.find(category, modelId) ?: run {
            onDone(Result.failure(LocalModelPackageException(LocalModelErrorCode.INVALID_MODEL, "未知模型：$modelId")))
            return
        }
        runImportSingleFileAsync(item, openFileStream, autoActivate, onDone)
    }

    fun importSingleFileAsync(
        item: LocalModelPackageItem,
        openFileStream: () -> InputStream?,
        autoActivate: Boolean = true,
        onDone: (Result<InstalledLocalModel>) -> Unit = {},
    ) {
        runImportSingleFileAsync(item, openFileStream, autoActivate, onDone)
    }

    private fun runImportSingleFileAsync(
        item: LocalModelPackageItem,
        openFileStream: () -> InputStream?,
        autoActivate: Boolean,
        onDone: (Result<InstalledLocalModel>) -> Unit,
    ) {
        synchronized(stateLock) {
            val current = transientStates[item.modelId]
            if (current is LocalModelInstallState.Downloading || current is LocalModelInstallState.Verifying) {
                onDone(Result.failure(LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "当前模型正在处理中")))
                return
            }
            transientStates[item.modelId] = LocalModelInstallState.Verifying
        }
        notifyListeners()
        executor.execute {
            val result = runCatching {
                val stream = openFileStream()
                    ?: throw LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "无法读取所选模型文件")
                stream.use { importSingleFileBlocking(item, it, autoActivate = autoActivate) }
            }
            synchronized(stateLock) {
                transientStates.remove(item.modelId)
                result.exceptionOrNull()?.let { err ->
                    val code = (err as? LocalModelPackageException)?.code ?: LocalModelErrorCode.IO_ERROR
                    transientStates[item.modelId] = LocalModelInstallState.Error(code, (err.message ?: "导入失败").take(120))
                }
            }
            notifyListeners()
            onDone(result)
        }
    }

    fun importSingleFileBlocking(
        item: LocalModelPackageItem,
        source: InputStream,
        autoActivate: Boolean = true,
    ): InstalledLocalModel {
        val entryName = item.entryFiles.singleOrNull()
            ?: throw LocalModelPackageException(
                LocalModelErrorCode.INVALID_MODEL,
                "单文件导入仅支持单入口模型（${item.modelId}）",
            )
        if (!LocalModelManifest.isSafeRelativeEntry(entryName)) {
            throw LocalModelPackageException(LocalModelErrorCode.INVALID_MODEL, "非法模型入口文件名：$entryName")
        }
        val tmpDir = File(storageRoot, ".tmp")
        if (!tmpDir.exists() && !tmpDir.mkdirs()) {
            throw LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "无法创建模型临时目录")
        }
        val tempFile = File(tmpDir, "single-${item.modelId}-${tempNonce.incrementAndGet()}.tmp")
        val staging = stagingDir(item.category, item.modelId)
        staging.deleteRecursively()
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(tempFile).use { out ->
                val buffer = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    val read = source.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    digest.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                }
            }
            updateTransientState(item.modelId, LocalModelInstallState.Verifying)
            validateSingleFileMagic(item, tempFile)
            val actualSha = digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
            if (item.sha256.isNotBlank() && !item.matchesDigest(actualSha)) {
                throw LocalModelPackageException(
                    LocalModelErrorCode.SHA256_MISMATCH,
                    "模型文件 SHA-256 校验失败，已拒绝导入（${item.displayName}）",
                )
            }
            if (!staging.mkdirs()) {
                throw LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "无法创建模型暂存目录")
            }
            val stagedEntry = safeResolveUnder(staging, entryName)
            stagedEntry.parentFile?.mkdirs()
            copyOrMoveFile(tempFile, stagedEntry)
            val installed = promoteStagingToInstalled(item, staging)
            if (autoActivate) {
                persistActiveOnInstall(item.category, item.modelId, forceActivate = true)
            } else {
                ensureActiveSelectedAfterInstall(item.category, item.modelId)
            }
            return installed
        } finally {
            tempFile.delete()
            staging.deleteRecursively()
        }
    }

    private fun validateSingleFileMagic(item: LocalModelPackageItem, file: File) {
        val header = ByteArray(16)
        val readCount = FileInputStream(file).use { input -> input.read(header) }
        when {
            item.category == LocalModelCategory.OFFLINE_LLM ||
                item.entryFiles.any { it.endsWith(".gguf", ignoreCase = true) } -> {
                val magic = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())
                val valid = readCount >= magic.size && magic.indices.all { header[it] == magic[it] }
                if (!valid) {
                    throw LocalModelPackageException(
                        LocalModelErrorCode.INVALID_MODEL,
                        "GGUF 文件头校验失败，已拒绝导入（${item.displayName}）",
                    )
                }
            }
            item.category == LocalModelCategory.KNOWLEDGE_BASE ||
                item.entryFiles.any { it.endsWith(".db", ignoreCase = true) } -> {
                val magic = "SQLite format 3\u0000".toByteArray(StandardCharsets.US_ASCII)
                val valid = readCount >= magic.size && magic.indices.all { header[it] == magic[it] }
                if (!valid) {
                    throw LocalModelPackageException(
                        LocalModelErrorCode.INVALID_MODEL,
                        "SQLite 知识库文件头校验失败，已拒绝导入（${item.displayName}）",
                    )
                }
            }
        }
    }

    fun uninstall(category: LocalModelCategory, modelId: String): Boolean {
        val item = currentManifest.find(category, modelId) ?: return false
        cancelDownload(item.modelId)
        onBeforeModelMutated(category, item.modelId)
        val deletedPrimary = modelDir(category, item.modelId).deleteRecursively()
        stagingDir(category, item.modelId).deleteRecursively()
        val deletedLegacy = legacyModelDir(category, item.modelId)?.deleteRecursively() ?: false
        synchronized(stateLock) {
            transientStates.remove(item.modelId)
        }
        val current = loadActiveIds()
        val activeForCategory = when (category) {
            LocalModelCategory.VOICEPRINT -> current.voiceprintModelId
            LocalModelCategory.ASR -> current.asrModelId
            LocalModelCategory.OFFLINE_LLM -> current.offlineLlmModelId
            LocalModelCategory.EMBEDDING -> null
            LocalModelCategory.KNOWLEDGE_BASE -> null
            LocalModelCategory.TTS -> current.activeTtsModelId
        }
        if (activeForCategory == item.modelId) {
            val fallback = currentManifest.modelsFor(category)
                .firstOrNull { it.modelId != item.modelId && detectInstalledModel(it) != null }
                ?.modelId
            val updated = when (category) {
                LocalModelCategory.VOICEPRINT -> current.copy(voiceprintModelId = fallback)
                LocalModelCategory.ASR -> current.copy(asrModelId = fallback)
                LocalModelCategory.OFFLINE_LLM -> current.copy(offlineLlmModelId = fallback)
                LocalModelCategory.EMBEDDING -> current
                LocalModelCategory.KNOWLEDGE_BASE -> current
                LocalModelCategory.TTS -> current.copy(activeTtsModelId = fallback)
            }
            saveActiveIds(updated)
        }
        notifyListeners()
        return deletedPrimary || deletedLegacy
    }

    private fun downloadMultiArtifactFallback(
        item: LocalModelPackageItem,
        tmpDir: File,
        staging: File,
        cancelFlag: AtomicBoolean,
        onProgress: (Long, Long, Int) -> Unit,
    ): InstalledLocalModel {
        if (item.category.requiresStrictRemoteChecksum() &&
            (item.fileArtifacts.isEmpty() || item.fileArtifacts.any { !isValidSha256(it.sha256) })
        ) {
            throw LocalModelPackageException(
                LocalModelErrorCode.SHA256_MISMATCH,
                "${item.category.labelZh}组件缺少可用 SHA-256，已拒绝安装",
            )
        }
        val totalExpected = item.fileArtifacts.sumOf { it.sizeBytes }.takeIf { it > 0L } ?: item.sizeBytes
        var completedBefore = 0L
        for ((index, artifact) in item.fileArtifacts.withIndex()) {
            if (cancelFlag.get()) throw LocalModelPackageException(LocalModelErrorCode.CANCELLED, "已取消下载")
            val tempFile = File(tmpDir, "artifact-${item.modelId}-${index}-${tempNonce.incrementAndGet()}.tmp")
            val targetFile = safeResolveUnder(staging, artifact.fileName)
            targetFile.parentFile?.mkdirs()
            val urls = LocalModelManifest.resolveArtifactUrls(
                item = item,
                artifact = artifact,
                marsOpsBaseUrl = marsOpsBaseUrlProvider(),
                customMirrorPrefix = customMirrorPrefixProvider(),
            )
            var lastErr: Throwable? = null
            var ok = false
            try {
                for (url in urls) {
                    if (cancelFlag.get()) throw LocalModelPackageException(LocalModelErrorCode.CANCELLED, "已取消下载")
                    tempFile.delete()
                    val attempt = runCatching {
                        streamUrlToFile(url, tempFile, artifact.sizeBytes, cancelFlag) { fileBytes, _, _ ->
                            val aggregate = completedBefore + fileBytes
                            val pct = if (totalExpected > 0L) ((aggregate * 100L) / totalExpected).toInt().coerceIn(0, 100) else 0
                            updateTransientState(
                                item.modelId,
                                LocalModelInstallState.Downloading(
                                    downloadedBytes = aggregate,
                                    totalBytes = totalExpected,
                                    percent = pct,
                                    stageLabel = "下载组件 ${index + 1}/${item.fileArtifacts.size}",
                                ),
                            )
                            onProgress(aggregate, totalExpected, pct)
                        }
                        if (cancelFlag.get()) throw LocalModelPackageException(LocalModelErrorCode.CANCELLED, "已取消下载")
                        updateTransientState(item.modelId, LocalModelInstallState.Verifying)
                        val actualSha = computeSha256(tempFile)
                        if (artifact.sha256.isNotBlank() && !artifact.matchesDigest(actualSha)) {
                            tempFile.delete()
                            throw LocalModelPackageException(
                                LocalModelErrorCode.SHA256_MISMATCH,
                                "组件 ${artifact.fileName} SHA-256 校验失败",
                            )
                        }
                        copyOrMoveFile(tempFile, targetFile)
                    }
                    if (attempt.isSuccess) {
                        ok = true
                        break
                    } else {
                        tempFile.delete()
                        targetFile.delete()
                        val err = attempt.exceptionOrNull()
                        if ((err as? LocalModelPackageException)?.code == LocalModelErrorCode.CANCELLED) throw err!!
                        lastErr = err
                    }
                }
                if (!ok) {
                    throw (lastErr as? LocalModelPackageException
                        ?: LocalModelPackageException(
                            LocalModelErrorCode.NETWORK_ERROR,
                            lastErr?.message ?: "下载组件 ${artifact.fileName} 失败",
                            lastErr,
                        ))
                }
                completedBefore += targetFile.length()
            } finally {
                tempFile.delete()
            }
        }
        verifyStagingEntryFiles(
            item = item,
            staging = staging,
            verifyArtifacts = true,
            requireChecksums = item.category.requiresStrictRemoteChecksum(),
        )
        return promoteStagingToInstalled(item, staging)
    }

    private fun prepareStagingFromPayload(
        item: LocalModelPackageItem,
        payloadFile: File,
        staging: File,
        sourceUrl: String,
    ) {
        if (!staging.mkdirs()) {
            throw LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "无法创建模型暂存目录")
        }
        if (isZipPayload(payloadFile, sourceUrl)) {
            extractZipToStaging(item, payloadFile, staging)
        } else {
            if (item.entryFiles.size != 1) {
                throw LocalModelPackageException(
                    LocalModelErrorCode.MISSING_ENTRY_FILES,
                    "多文件模型包需要 ZIP 归档，当前下载为单文件",
                )
            }
            val entryTarget = safeResolveUnder(staging, item.entryFiles.single())
            entryTarget.parentFile?.mkdirs()
            copyOrMoveFile(payloadFile, entryTarget)
        }
        val verifyArtifacts = item.sha256.isBlank() || item.category.requiresStrictRemoteChecksum()
        val requireChecksums = item.category.requiresStrictRemoteChecksum() && item.sha256.isBlank()
        verifyStagingEntryFiles(
            item = item,
            staging = staging,
            verifyArtifacts = verifyArtifacts,
            requireChecksums = requireChecksums,
        )
    }

    private fun extractZipToStaging(
        item: LocalModelPackageItem,
        zipFile: File,
        staging: File,
    ) {
        if (!staging.exists() && !staging.mkdirs()) {
            throw LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "无法创建模型暂存目录")
        }
        val stagingCanonical = staging.canonicalFile
        val canonicalPrefix = stagingCanonical.path + File.separator
        val entryLookup = item.entryFiles.toSet()
        val maxExtractBytes = maxOf(item.sizeBytes.coerceAtLeast(1L) * 4L, DEFAULT_MAX_EXTRACT_BYTES)
        var totalExtracted = 0L

        FileInputStream(zipFile).use { fis ->
            ZipInputStream(BufferedInputStream(fis)).use { zis ->
                val buffer = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val normalizedRaw = entry.name.replace('\\', '/')
                    val trimmed = if (entry.isDirectory) normalizedRaw.removeSuffix("/") else normalizedRaw
                    if (trimmed.isEmpty() || normalizedRaw.startsWith('/') || trimmed.contains(':')) {
                        throw LocalModelPackageException(LocalModelErrorCode.ZIP_SLIP_REJECTED, "检测到非法压缩包路径：$normalizedRaw")
                    }
                    val segments = trimmed.split('/')
                    if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
                        throw LocalModelPackageException(LocalModelErrorCode.ZIP_SLIP_REJECTED, "检测到路径穿越条目：$normalizedRaw")
                    }
                    val directTarget = File(stagingCanonical, trimmed).canonicalFile
                    if (!directTarget.path.startsWith(canonicalPrefix)) {
                        throw LocalModelPackageException(LocalModelErrorCode.ZIP_SLIP_REJECTED, "压缩包路径越界：$normalizedRaw")
                    }
                    if (entry.isDirectory) {
                        directTarget.mkdirs()
                    } else {
                        val baseName = segments.last()
                        val target = if (trimmed !in entryLookup && baseName in entryLookup && entryLookup.none { '/' in it }) {
                            File(stagingCanonical, baseName).canonicalFile
                        } else {
                            directTarget
                        }
                        if (!target.path.startsWith(canonicalPrefix)) {
                            throw LocalModelPackageException(LocalModelErrorCode.ZIP_SLIP_REJECTED, "压缩包路径越界：$normalizedRaw")
                        }
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { out ->
                            while (true) {
                                val read = zis.read(buffer)
                                if (read <= 0) break
                                totalExtracted += read
                                if (totalExtracted > maxExtractBytes) {
                                    throw LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "压缩包解压体积超限")
                                }
                                out.write(buffer, 0, read)
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }
        }
    }

    private fun verifyStagingEntryFiles(
        item: LocalModelPackageItem,
        staging: File,
        verifyArtifacts: Boolean,
        requireChecksums: Boolean = false,
    ) {
        val missing = mutableListOf<String>()
        var hasPrimaryAsset = false
        val primaryAsset = item.primaryAssetFileName()
        for (rel in item.entryFiles) {
            val file = safeResolveUnder(staging, rel)
            if (!file.isFile || file.length() <= 0L) {
                missing += rel
            } else if (
                rel == primaryAsset ||
                rel.endsWith(".onnx", ignoreCase = true) ||
                rel.endsWith(".gguf", ignoreCase = true) ||
                rel.endsWith(".db", ignoreCase = true)
            ) {
                hasPrimaryAsset = true
            }
        }
        if (missing.isNotEmpty() || !hasPrimaryAsset) {
            val detail = if (missing.isNotEmpty()) {
                "缺少必需模型文件：${missing.joinToString(", ")}"
            } else {
                "缺少模型主入口文件（.onnx / .gguf / .db）"
            }
            throw LocalModelPackageException(LocalModelErrorCode.MISSING_ENTRY_FILES, detail)
        }
        if (verifyArtifacts && item.fileArtifacts.isNotEmpty()) {
            for (artifact in item.fileArtifacts) {
                val file = safeResolveUnder(staging, artifact.fileName)
                if (artifact.sha256.isBlank()) {
                    if (requireChecksums) {
                        throw LocalModelPackageException(
                            LocalModelErrorCode.SHA256_MISMATCH,
                            "模型组件 ${artifact.fileName} 缺少 SHA-256，已拒绝安装",
                        )
                    }
                    continue
                }
                if (!file.isFile || file.length() <= 0L) {
                    if (item.category.requiresStrictRemoteChecksum()) {
                        throw LocalModelPackageException(
                            LocalModelErrorCode.MISSING_ENTRY_FILES,
                            "缺少模型组件：${artifact.fileName}",
                        )
                    }
                    continue
                }
                val sha = computeSha256(file)
                if (!artifact.matchesDigest(sha)) {
                    throw LocalModelPackageException(
                        LocalModelErrorCode.SHA256_MISMATCH,
                        "模型组件 ${artifact.fileName} SHA-256 校验失败",
                    )
                }
            }
        }
    }

    private fun promoteStagingToInstalled(
        item: LocalModelPackageItem,
        staging: File,
    ): InstalledLocalModel {
        onBeforeModelMutated(item.category, item.modelId)
        val dest = modelDir(item.category, item.modelId)
        dest.parentFile?.mkdirs()
        val backup = File(dest.parentFile, ".backup-${item.modelId}")
        backup.deleteRecursively()
        if (dest.exists() && !dest.renameTo(backup)) {
            throw LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "无法备份旧模型目录")
        }
        if (!staging.renameTo(dest)) {
            if (backup.exists()) backup.renameTo(dest)
            throw LocalModelPackageException(LocalModelErrorCode.IO_ERROR, "无法原子切换新模型目录")
        }
        backup.deleteRecursively()

        val primaryEntry = item.primaryAssetFileName()
            ?: throw LocalModelPackageException(LocalModelErrorCode.MISSING_ENTRY_FILES, "缺少主入口文件")
        val primarySha = computeSha256(safeResolveUnder(dest, primaryEntry))
        val totalBytes = item.entryFiles.sumOf { safeResolveUnder(dest, it).length() }
        writeInstalledMetadata(dest, item, totalBytes, primarySha)
        return InstalledLocalModel(item, dest, totalBytes, primarySha)
    }

    private fun streamUrlToFile(
        url: String,
        target: File,
        expectedTotalBytes: Long,
        cancelFlag: AtomicBoolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long, percent: Int) -> Unit,
    ) {
        if (expectedTotalBytes > 0L) {
            val requiredBytes = requiredDiskBytes(expectedTotalBytes)
            val usableBytes = storageRoot.usableSpace
            if (usableBytes < requiredBytes) {
                throw LocalModelPackageException(
                    LocalModelErrorCode.IO_ERROR,
                    "存储空间不足：需要约 ${requiredBytes} 字节（含 15% 余量），可用 ${usableBytes} 字节",
                )
            }
        }
        var attempt = 0
        var lastError: Throwable? = null
        while (attempt < MAX_STREAM_ATTEMPTS) {
            attempt += 1
            val existing = if (target.isFile) target.length() else 0L
            val resumeFrom = when {
                existing <= 0L -> 0L
                expectedTotalBytes > 0L && existing >= expectedTotalBytes -> {
                    target.delete()
                    0L
                }
                else -> existing
            }
            try {
                streamUrlToFileOnce(
                    url = url,
                    target = target,
                    expectedTotalBytes = expectedTotalBytes,
                    cancelFlag = cancelFlag,
                    onProgress = onProgress,
                    resumeFrom = resumeFrom,
                )
                return
            } catch (e: LocalModelPackageException) {
                if (e.code == LocalModelErrorCode.CANCELLED || e.code == LocalModelErrorCode.SHA256_MISMATCH) {
                    throw e
                }
                lastError = e
                val hasPartial = target.isFile && target.length() > 0L
                if (!hasPartial || attempt >= MAX_STREAM_ATTEMPTS) throw e
            } catch (e: IOException) {
                lastError = e
                val hasPartial = target.isFile && target.length() > 0L
                if (!hasPartial || attempt >= MAX_STREAM_ATTEMPTS) {
                    throw LocalModelPackageException(
                        LocalModelErrorCode.NETWORK_ERROR,
                        e.message ?: "模型下载连接中断",
                        e,
                    )
                }
            }
        }
        throw (lastError as? LocalModelPackageException
            ?: LocalModelPackageException(
                LocalModelErrorCode.NETWORK_ERROR,
                lastError?.message ?: "模型下载中断",
                lastError,
            ))
    }

    private fun streamUrlToFileOnce(
        url: String,
        target: File,
        expectedTotalBytes: Long,
        cancelFlag: AtomicBoolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long, percent: Int) -> Unit,
        resumeFrom: Long,
    ) {
        val remote = when {
            resumableStreamOpener != null -> resumableStreamOpener.invoke(url, resumeFrom)
            remoteStreamOpener != null -> remoteStreamOpener.invoke(url)
            resumeFrom > 0L -> openHttpRemoteStream(url, resumeFrom)
            else -> openHttpRemoteStream(url, 0L)
        }
        remote.use { response ->
            val append = resumeFrom > 0L && response.statusCode == 206
            val startOffset = if (append) resumeFrom else 0L
            val resolvedTotal = when {
                append && expectedTotalBytes > 0L -> expectedTotalBytes
                append -> resumeFrom + response.contentLength.coerceAtLeast(0L)
                response.contentLength > 0L -> response.contentLength
                else -> expectedTotalBytes
            }
            FileOutputStream(target, append).use { output ->
                val buffer = ByteArray(IO_BUFFER_SIZE)
                var downloaded = startOffset
                var lastReport = downloaded
                while (true) {
                    if (cancelFlag.get()) throw LocalModelPackageException(LocalModelErrorCode.CANCELLED, "已取消下载")
                    val read = response.inputStream.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    downloaded += read
                    if (downloaded - lastReport >= PROGRESS_STEP_BYTES) {
                        lastReport = downloaded
                        val pct = if (resolvedTotal > 0L) ((downloaded * 100L) / resolvedTotal).toInt().coerceIn(0, 100) else 0
                        onProgress(downloaded, resolvedTotal, pct)
                    }
                }
                if (cancelFlag.get()) throw LocalModelPackageException(LocalModelErrorCode.CANCELLED, "已取消下载")
                if (resolvedTotal > 0L && downloaded < resolvedTotal) {
                    throw LocalModelPackageException(
                        LocalModelErrorCode.NETWORK_ERROR,
                        "下载未完成（$downloaded/$resolvedTotal），将尝试断点续传",
                    )
                }
                val finalPct = if (resolvedTotal > 0L) ((downloaded * 100L) / resolvedTotal).toInt().coerceIn(0, 100) else 100
                onProgress(downloaded, resolvedTotal, finalPct)
            }
        }
    }

    private fun requiredDiskBytes(expectedBytes: Long): Long {
        if (expectedBytes <= 0L) return 0L
        if (expectedBytes > Long.MAX_VALUE / 115L) return Long.MAX_VALUE
        return (expectedBytes * 115L) / 100L
    }

    private fun detectInstalledState(item: LocalModelPackageItem): LocalModelInstallState {
        val installed = detectInstalledModel(item) ?: return LocalModelInstallState.NotInstalled
        return LocalModelInstallState.Installed(
            modelId = item.modelId,
            category = item.category,
            directory = installed.directory,
            installedBytes = installed.totalBytes,
            primaryEntrySha256 = installed.primaryEntrySha256,
        )
    }

    private fun detectInstalledModel(item: LocalModelPackageItem): InstalledLocalModel? {
        val primaryDir = modelDir(item.category, item.modelId)
        resolveInstalledInDir(item, primaryDir)?.let { return it }
        val legacyDir = legacyModelDir(item.category, item.modelId) ?: return null
        return resolveInstalledInDir(item, legacyDir)
    }

    private fun resolveInstalledInDir(item: LocalModelPackageItem, dir: File): InstalledLocalModel? {
        if (!dir.isDirectory) return null
        if (item.category == LocalModelCategory.EMBEDDING &&
            readEmbeddingMetadata(dir, item.modelId, item) == null
        ) {
            return null
        }
        var total = 0L
        for (rel in item.entryFiles) {
            val file = runCatching { safeResolveUnder(dir, rel) }.getOrNull() ?: return null
            if (!file.isFile || file.length() <= 0L) return null
            total += file.length()
        }
        val primaryEntry = item.primaryAssetFileName() ?: return null
        val cachedSha = readCachedPrimarySha(dir, item)
        val primarySha = cachedSha ?: computeSha256(safeResolveUnder(dir, primaryEntry))
        return InstalledLocalModel(item, dir, total, primarySha)
    }

    private fun readCachedPrimarySha(dir: File, item: LocalModelPackageItem): String? {
        val metaFile = File(dir, METADATA_FILE)
        if (!metaFile.isFile) return null
        val parsed = runCatching { StrictJsonCodec().parseObject(metaFile.readText(StandardCharsets.UTF_8)) }.getOrNull()
            ?: return null
        if (parsed["modelId"] != item.modelId) return null
        val sha = parsed["primaryEntrySha256"] as? String ?: return null
        return sha.takeIf { it.length == 64 }
    }

    private fun writeInstalledMetadata(
        dir: File,
        item: LocalModelPackageItem,
        totalBytes: Long,
        primaryEntrySha256: String,
    ) {
        val payload = linkedMapOf<String, Any?>(
            "modelId" to item.modelId,
            "category" to item.category.wireName,
            "version" to item.version,
            "totalBytes" to totalBytes,
            "primaryEntrySha256" to primaryEntrySha256,
            "installedAtMs" to System.currentTimeMillis(),
            "embeddingDim" to item.embeddingDim,
            "maxSequenceLength" to item.maxSequenceLength,
            "poolingMode" to item.poolingMode,
        )
        val encoded = StrictJsonCodec.encode(payload)
        runCatching {
            File(dir, METADATA_FILE).writeText(encoded, StandardCharsets.UTF_8)
            File(dir, "metadata.json").writeText(encoded, StandardCharsets.UTF_8)
        }
    }

    private fun resolveConsistentActiveIds(manifest: LocalModelManifest): ActiveLocalModelIds {
        val raw = loadActiveIds()
        val voiceprint = raw.voiceprintModelId
            ?.takeIf { id -> manifest.find(LocalModelCategory.VOICEPRINT, id)?.let(::detectInstalledModel) != null }
            ?: manifest.modelsFor(LocalModelCategory.VOICEPRINT)
                .firstOrNull { detectInstalledModel(it) != null }
                ?.modelId
        val asr = raw.asrModelId
            ?.takeIf { id -> manifest.find(LocalModelCategory.ASR, id)?.let(::detectInstalledModel) != null }
            ?: manifest.modelsFor(LocalModelCategory.ASR)
                .firstOrNull { detectInstalledModel(it) != null }
                ?.modelId
        val offlineLlm = raw.offlineLlmModelId
            ?.takeIf { id -> manifest.find(LocalModelCategory.OFFLINE_LLM, id)?.let(::detectInstalledModel) != null }
            ?: manifest.modelsFor(LocalModelCategory.OFFLINE_LLM)
                .firstOrNull { detectInstalledModel(it) != null }
                ?.modelId
        val tts = raw.activeTtsModelId
            ?.takeIf { id -> manifest.find(LocalModelCategory.TTS, id)?.let(::detectInstalledModel) != null }
            ?: manifest.modelsFor(LocalModelCategory.TTS)
                .firstOrNull { detectInstalledModel(it) != null }
                ?.modelId
        return ActiveLocalModelIds(
            voiceprintModelId = voiceprint,
            asrModelId = asr,
            offlineLlmModelId = offlineLlm,
            activeTtsModelId = tts,
        )
    }

    private fun persistActiveOnInstall(category: LocalModelCategory, modelId: String, forceActivate: Boolean) {
        val current = loadActiveIds()
        val updated = when (category) {
            LocalModelCategory.VOICEPRINT -> {
                val activeValid = current.voiceprintModelId != null &&
                    installedModel(LocalModelCategory.VOICEPRINT, current.voiceprintModelId) != null
                if (forceActivate || !activeValid) current.copy(voiceprintModelId = modelId) else current
            }
            LocalModelCategory.ASR -> {
                val activeValid = current.asrModelId != null &&
                    installedModel(LocalModelCategory.ASR, current.asrModelId) != null
                if (forceActivate || !activeValid) current.copy(asrModelId = modelId) else current
            }
            LocalModelCategory.OFFLINE_LLM -> {
                val activeValid = current.offlineLlmModelId != null &&
                    installedModel(LocalModelCategory.OFFLINE_LLM, current.offlineLlmModelId) != null
                if (forceActivate || !activeValid) current.copy(offlineLlmModelId = modelId) else current
            }
            LocalModelCategory.EMBEDDING -> current
            LocalModelCategory.KNOWLEDGE_BASE -> current
            LocalModelCategory.TTS -> {
                val activeValid = current.activeTtsModelId != null &&
                    installedModel(LocalModelCategory.TTS, current.activeTtsModelId) != null
                if (forceActivate || !activeValid) current.copy(activeTtsModelId = modelId) else current
            }
        }
        if (updated != current) {
            saveActiveIds(updated)
        }
    }

    private fun ensureActiveSelectedAfterInstall(category: LocalModelCategory, modelId: String) {
        persistActiveOnInstall(category, modelId, forceActivate = false)
    }

    private fun updateTransientState(modelId: String, state: LocalModelInstallState) {
        synchronized(stateLock) {
            transientStates[modelId] = state
        }
        notifyListeners()
    }

    private fun notifyListeners(): LocalModelPackageSnapshot {
        val snap = snapshot()
        listeners.forEach { runCatching { it(snap) } }
        return snap
    }

    private fun modelDir(category: LocalModelCategory, modelId: String): File =
        File(File(storageRoot, category.dirName), modelId)

    private fun stagingDir(category: LocalModelCategory, modelId: String): File =
        File(File(storageRoot, category.dirName), ".staging-$modelId")

    private fun legacyModelDir(category: LocalModelCategory, modelId: String): File? {
        val legacy = legacyOfflineAsrRoot ?: return null
        return when (category) {
            LocalModelCategory.ASR -> File(legacy, modelId)
            LocalModelCategory.VOICEPRINT -> if (modelId == DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE) {
                File(legacy, ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K)
            } else {
                null
            }
            LocalModelCategory.EMBEDDING -> null
            LocalModelCategory.OFFLINE_LLM -> null
            LocalModelCategory.KNOWLEDGE_BASE -> null
            LocalModelCategory.TTS -> null
        }
    }

    private fun safeResolveUnder(root: File, relativePath: String): File {
        if (!LocalModelManifest.isSafeRelativeEntry(relativePath)) {
            throw LocalModelPackageException(LocalModelErrorCode.ZIP_SLIP_REJECTED, "非法相对路径：$relativePath")
        }
        val canonicalRoot = root.canonicalFile
        val resolved = File(canonicalRoot, relativePath.replace('\\', '/')).canonicalFile
        if (!resolved.path.startsWith(canonicalRoot.path + File.separator)) {
            throw LocalModelPackageException(LocalModelErrorCode.ZIP_SLIP_REJECTED, "路径越界：$relativePath")
        }
        return resolved
    }

    private fun isZipPayload(file: File, url: String): Boolean {
        if (url.substringBefore('?').endsWith(".zip", ignoreCase = true)) return true
        if (!file.isFile || file.length() < 4L) return false
        return FileInputStream(file).use { input ->
            val header = ByteArray(4)
            input.read(header) == 4 &&
                header[0] == 0x50.toByte() &&
                header[1] == 0x4B.toByte() &&
                header[2] == 0x03.toByte() &&
                header[3] == 0x04.toByte()
        }
    }

    private fun copyOrMoveFile(source: File, target: File) {
        if (source.renameTo(target)) return
        FileInputStream(source).use { input ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                }
            }
        }
    }

    private fun requireEmbeddingRemoteChecksums(item: LocalModelPackageItem) {
        if (!item.category.requiresStrictRemoteChecksum()) return
        val archiveOk = isValidSha256(item.sha256)
        val artifactsAllValid = item.fileArtifacts.isNotEmpty() && item.fileArtifacts.all { isValidSha256(it.sha256) }
        if (!archiveOk && !artifactsAllValid) {
            throw LocalModelPackageException(
                LocalModelErrorCode.SHA256_MISMATCH,
                "${item.category.labelZh}缺少可用 SHA-256，已拒绝远端下载（${item.displayName}）",
            )
        }
    }

    private fun readEmbeddingMetadata(
        dir: File,
        modelId: String,
        descriptor: LocalModelPackageItem?,
    ): EmbeddingMetadata? {
        val metaFile = File(dir, METADATA_FILE)
        if (!metaFile.isFile) return null
        val parsed = runCatching { StrictJsonCodec().parseObject(metaFile.readText(StandardCharsets.UTF_8)) }.getOrNull()
            ?: return null
        if ((parsed["modelId"] as? String) != modelId) return null
        if (LocalModelCategory.fromWire(parsed["category"] as? String) != LocalModelCategory.EMBEDDING) return null
        val primarySha = (parsed["primaryEntrySha256"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (!isValidSha256(primarySha)) return null
        val metaDim = (parsed["embeddingDim"] as? JsonNumber)?.asIntOrNull()
        val metaMaxSeq = (parsed["maxSequenceLength"] as? JsonNumber)?.asIntOrNull()
        val metaPooling = (parsed["poolingMode"] as? String)?.trim()?.lowercase(Locale.ROOT)
        val dimension = metaDim?.takeIf { it in InstalledEmbeddingModelFiles.MIN_DIMENSION..InstalledEmbeddingModelFiles.MAX_DIMENSION }
            ?: descriptor?.embeddingDim?.takeIf { it in InstalledEmbeddingModelFiles.MIN_DIMENSION..InstalledEmbeddingModelFiles.MAX_DIMENSION }
            ?: 512
        val maxSequenceLength = metaMaxSeq?.takeIf {
            it in InstalledEmbeddingModelFiles.MIN_SEQUENCE_LENGTH..InstalledEmbeddingModelFiles.MAX_SEQUENCE_LENGTH
        } ?: descriptor?.maxSequenceLength?.takeIf {
            it in InstalledEmbeddingModelFiles.MIN_SEQUENCE_LENGTH..InstalledEmbeddingModelFiles.MAX_SEQUENCE_LENGTH
        } ?: 512
        val poolingRaw = metaPooling ?: descriptor?.poolingMode?.trim()?.lowercase(Locale.ROOT)
        val poolingMode = if (poolingRaw == "mean") {
            InstalledEmbeddingModelFiles.POOLING_MEAN
        } else {
            InstalledEmbeddingModelFiles.POOLING_CLS
        }
        return EmbeddingMetadata(dimension, maxSequenceLength, poolingMode)
    }

    fun resolveInstalledEmbeddingModelFiles(
        modelId: String = DefaultLocalModelManifest.MODEL_BGE_SMALL_ZH_V1_5_INT8,
    ): InstalledEmbeddingModelFiles? {
        val cleanId = modelId.trim()
        if (cleanId.isEmpty()) return null
        val descriptor = currentManifest.find(LocalModelCategory.EMBEDDING, cleanId)
        return resolveInstalledEmbeddingFiles(
            dir = modelDir(LocalModelCategory.EMBEDDING, cleanId),
            modelId = cleanId,
            descriptor = descriptor,
        )
    }

    private data class EmbeddingMetadata(
        val dimension: Int,
        val maxSequenceLength: Int,
        val poolingMode: Int,
    )

    companion object {
        internal const val ROOT_DIR_NAME = "models"
        internal const val METADATA_FILE = ".installed.json"
        const val REMOTE_MANIFEST_CACHE_FILE = "remote_manifest_cache.json"
        private const val IO_BUFFER_SIZE = 32 * 1024
        private const val PROGRESS_STEP_BYTES = 128 * 1024L
        private const val MAX_STREAM_ATTEMPTS = 3
        private const val DEFAULT_MAX_EXTRACT_BYTES = 1_500L * 1024L * 1024L
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val MANIFEST_TIMEOUT_MS = 4_000
        private const val MAX_MANIFEST_BYTES = 256 * 1024
        private const val MAX_REDIRECTS = 5

        fun resolveInstalledEmbeddingModelFiles(
            rootDir: File,
            modelId: String = DefaultLocalModelManifest.MODEL_BGE_SMALL_ZH_V1_5_INT8,
        ): InstalledEmbeddingModelFiles? {
            val cleanId = modelId.trim()
            if (cleanId.isEmpty()) return null
            val dir = File(File(rootDir, LocalModelCategory.EMBEDDING.dirName), cleanId)
            val descriptor = DefaultLocalModelManifest.MANIFEST.find(LocalModelCategory.EMBEDDING, cleanId)
            return resolveInstalledEmbeddingFiles(dir, cleanId, descriptor)
        }

        private fun resolveInstalledEmbeddingFiles(
            dir: File,
            modelId: String,
            descriptor: LocalModelPackageItem?,
        ): InstalledEmbeddingModelFiles? {
            if (!dir.isDirectory) return null
            val metaFile = File(dir, METADATA_FILE)
            if (!metaFile.isFile) return null
            val parsed = runCatching { StrictJsonCodec().parseObject(metaFile.readText(StandardCharsets.UTF_8)) }.getOrNull()
                ?: return null
            if ((parsed["modelId"] as? String) != modelId) return null
            if (LocalModelCategory.fromWire(parsed["category"] as? String) != LocalModelCategory.EMBEDDING) return null
            val primarySha = (parsed["primaryEntrySha256"] as? String)?.trim()?.lowercase(Locale.ROOT) ?: return null
            if (!isValidSha256(primarySha)) return null
            val metaDim = (parsed["embeddingDim"] as? JsonNumber)?.asIntOrNull()
            val metaMaxSeq = (parsed["maxSequenceLength"] as? JsonNumber)?.asIntOrNull()
            val metaPooling = (parsed["poolingMode"] as? String)?.trim()?.lowercase(Locale.ROOT)
            val dimension = metaDim?.takeIf { it in InstalledEmbeddingModelFiles.MIN_DIMENSION..InstalledEmbeddingModelFiles.MAX_DIMENSION }
                ?: descriptor?.embeddingDim?.takeIf { it in InstalledEmbeddingModelFiles.MIN_DIMENSION..InstalledEmbeddingModelFiles.MAX_DIMENSION }
                ?: 512
            val maxSequenceLength = metaMaxSeq?.takeIf {
                it in InstalledEmbeddingModelFiles.MIN_SEQUENCE_LENGTH..InstalledEmbeddingModelFiles.MAX_SEQUENCE_LENGTH
            } ?: descriptor?.maxSequenceLength?.takeIf {
                it in InstalledEmbeddingModelFiles.MIN_SEQUENCE_LENGTH..InstalledEmbeddingModelFiles.MAX_SEQUENCE_LENGTH
            } ?: 512
            val poolingRaw = metaPooling ?: descriptor?.poolingMode?.trim()?.lowercase(Locale.ROOT)
            val poolingMode = if (poolingRaw == "mean") {
                InstalledEmbeddingModelFiles.POOLING_MEAN
            } else {
                InstalledEmbeddingModelFiles.POOLING_CLS
            }
            val modelFile = File(dir, DefaultLocalModelManifest.EMBEDDING_MODEL_FILE)
            val vocabFile = File(dir, DefaultLocalModelManifest.EMBEDDING_VOCAB_FILE)
            if (!modelFile.isFile || modelFile.length() <= 0L) return null
            if (!vocabFile.isFile || vocabFile.length() <= 0L) return null
            val totalBytes = modelFile.length() + vocabFile.length()
            return InstalledEmbeddingModelFiles(
                modelId = modelId,
                modelFile = modelFile,
                vocabFile = vocabFile,
                dimension = dimension,
                maxSequenceLength = maxSequenceLength,
                poolingMode = poolingMode,
                totalBytes = totalBytes,
            )
        }

        private fun isValidSha256(raw: String): Boolean =
            SHA256_REGEX.matches(raw.trim().lowercase(Locale.ROOT))

        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

        fun computeSha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    md.update(buffer, 0, read)
                }
            }
            return md.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
        }

        private fun openHttpRemoteStream(initialUrl: String, rangeStart: Long = 0L): RemoteStreamResponse {
            var current = initialUrl
            repeat(MAX_REDIRECTS + 1) {
                val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    setRequestProperty("User-Agent", "MarsAndroid/2.0")
                    setRequestProperty("Accept-Encoding", "identity")
                    if (rangeStart > 0L) {
                        setRequestProperty("Range", "bytes=$rangeStart-")
                    }
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")
                        ?: throw LocalModelPackageException(LocalModelErrorCode.NETWORK_ERROR, "重定向缺少目标地址（HTTP $code）")
                    conn.disconnect()
                    val nextUrl = URL(URL(current), location).toString()
                    if (!LocalModelManifest.isSafeHttpUrl(nextUrl)) {
                        throw LocalModelPackageException(LocalModelErrorCode.NETWORK_ERROR, "非法重定向地址")
                    }
                    current = nextUrl
                } else if (code in 200..299) {
                    val contentLength = conn.contentLengthLong
                    val stream = object : BufferedInputStream(conn.inputStream, IO_BUFFER_SIZE) {
                        override fun close() {
                            try {
                                super.close()
                            } finally {
                                conn.disconnect()
                            }
                        }
                    }
                    return RemoteStreamResponse(stream, contentLength, code)
                } else {
                    conn.disconnect()
                    throw LocalModelPackageException(LocalModelErrorCode.NETWORK_ERROR, "下载服务返回 HTTP $code")
                }
            }
            throw LocalModelPackageException(LocalModelErrorCode.NETWORK_ERROR, "下载重定向次数过多")
        }

        private fun fetchHttpText(url: String): String {
            if (!LocalModelManifest.isSafeHttpUrl(url)) {
                throw LocalModelPackageException(LocalModelErrorCode.NETWORK_ERROR, "无效的清单地址")
            }
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = MANIFEST_TIMEOUT_MS
                readTimeout = MANIFEST_TIMEOUT_MS
                setRequestProperty("User-Agent", "MarsAndroid/2.0")
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw LocalModelPackageException(LocalModelErrorCode.NETWORK_ERROR, "清单请求返回 HTTP $code")
                }
                val bytes = ByteArrayOutputStream()
                conn.inputStream.use { input ->
                    val buffer = ByteArray(8 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (bytes.size() + read > MAX_MANIFEST_BYTES) {
                            throw LocalModelPackageException(LocalModelErrorCode.INVALID_MODEL, "模型清单体积超出限制")
                        }
                        bytes.write(buffer, 0, read)
                    }
                }
                return bytes.toString(StandardCharsets.UTF_8.name())
            } finally {
                conn.disconnect()
            }
        }
    }
}
