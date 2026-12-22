package org.mobileagent.v2.app.voice.plugins

import android.content.Context
import android.os.Build
import android.speech.SpeechRecognizer
import org.mobileagent.v2.app.model.DefaultLocalModelManifest
import org.mobileagent.v2.app.model.LocalModelCategory
import org.mobileagent.v2.app.model.LocalModelPackageItem
import org.mobileagent.v2.app.model.LocalModelPackageManager
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.ui.input.OfflineAsrConfig
import org.mobileagent.v2.app.ui.input.OfflineAsrRoutingMode
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.ZipInputStream

/** Ready-to-load installed model pack resolved on local storage. */
data class InstalledOfflineVoicePack(
    val descriptor: OfflineVoicePackDescriptor,
    val directory: File,
    val totalBytes: Long,
) {
    fun file(name: String): File = File(directory, name)
}

class OfflineVoicePackReadLease internal constructor(
    private val installed: Map<String, InstalledOfflineVoicePack>,
    private val releaseAction: () -> Unit,
    private val validity: AtomicBoolean,
    internal val leasedVoiceprintPack: InstalledOfflineVoicePack? = null,
    internal val leasedAsrPack: InstalledOfflineVoicePack? = null,
    internal val leasedVoiceprintMeta: LocalModelPackageItem? = null,
) : AutoCloseable {
    internal val closed: AtomicBoolean = AtomicBoolean(false)

    fun installedPack(packId: String): InstalledOfflineVoicePack? =
        installed[packId].takeIf { validity.get() }

    internal fun voiceprintPack(): InstalledOfflineVoicePack? =
        leasedVoiceprintPack.takeIf { validity.get() }

    internal fun asrPack(): InstalledOfflineVoicePack? =
        leasedAsrPack.takeIf { validity.get() }

    internal fun voiceprintMeta(): LocalModelPackageItem? =
        leasedVoiceprintMeta.takeIf { validity.get() }

    fun isValid(): Boolean = validity.get()

    internal fun covers(packId: String): Boolean = installed.containsKey(packId)

    internal fun revoke() {
        validity.set(false)
    }

    override fun close() = releaseAction()
}

/** Snapshot exposed to Settings UI and runtime probes. */
data class OfflineVoicePackSnapshot(
    val routingMode: OfflineAsrRoutingMode,
    val activePackId: String?,
    val packStates: Map<String, OfflineVoicePackInstallState>,
    val twoPassEnabled: Boolean = false,
    val noiseSuppressionEnabled: Boolean = true,
    val customCorrectionsRaw: String = "",
) {
    val isTwoPassReady: Boolean
        get() = packStates[OfflineVoicePackCatalog.PACK_STREAMING_PARAFORMER] is OfflineVoicePackInstallState.Installed &&
            packStates[OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL] is OfflineVoicePackInstallState.Installed
    val installedPackIds: List<String>
        get() = packStates.entries.filter { it.value is OfflineVoicePackInstallState.Installed }.map { it.key }

    val totalInstalledBytes: Long
        get() = packStates.values.sumOf { (it as? OfflineVoicePackInstallState.Installed)?.installedBytes ?: 0L }

    val activeInstalledPack: OfflineVoicePackDescriptor?
        get() {
            val id = activePackId ?: return null
            if (packStates[id] !is OfflineVoicePackInstallState.Installed) return null
            return OfflineVoicePackCatalog.byId(id)
        }
}

/**
 * Pure-JVM testable manager for downloading, verifying (SHA-256), importing (.zip),
 * selecting, and deleting on-device sherpa-onnx ASR model packs in app-private storage.
 */
class OfflineVoicePackManager internal constructor(
    private val storageRoot: File,
    private val catalog: List<OfflineVoicePackDescriptor>,
    private val loadConfig: () -> OfflineAsrConfig,
    private val saveConfig: (OfflineAsrConfig) -> Unit,
    private val systemOnDeviceProbe: () -> Boolean,
    private val downloadStreamOpener: (String) -> InputStream = ::openHttpInputStream,
    private val executor: Executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mars-offline-asr-pack").apply { isDaemon = true }
    },
    private val onBeforePackMutated: (String) -> Unit = {},
    private val modelsRoot: File? = null,
) : OfflineVoiceCapabilityProvider {

    constructor(
        context: Context,
        onBeforePackMutated: (String) -> Unit = {},
    ) : this(
        storageRoot = File(context.applicationContext.filesDir, ROOT_DIR_NAME),
        catalog = OfflineVoicePackCatalog.ALL,
        loadConfig = { MarsControlPrefsStore.load(context.applicationContext).offlineAsr },
        saveConfig = { next ->
            val appCtx = context.applicationContext
            val current = MarsControlPrefsStore.load(appCtx)
            MarsControlPrefsStore.save(appCtx, current.copy(offlineAsr = next.normalized()))
        },
        systemOnDeviceProbe = {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                kotlin.runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context.applicationContext) }
                    .getOrDefault(false)
        },
        onBeforePackMutated = onBeforePackMutated,
        modelsRoot = File(context.applicationContext.filesDir, LocalModelPackageManager.ROOT_DIR_NAME),
    )

    private val stateLock = Any()
    private val listeners = CopyOnWriteArraySet<(OfflineVoicePackSnapshot) -> Unit>()
    private val transientStates = mutableMapOf<String, OfflineVoicePackInstallState>()
    private val cancelFlags = mutableMapOf<String, AtomicBoolean>()
    private val leaseMonitor = Object()
    private val packLocks = mutableMapOf<String, ReentrantReadWriteLock>()
    private val activeReadLeases = mutableSetOf<OfflineVoicePackReadLease>()
    private val mutatingPacks = mutableSetOf<String>()

    fun catalog(): List<OfflineVoicePackDescriptor> = catalog

    /** Import the approval-only CAM++ archive with fixed name, size, and digest validation. */
    fun importCamPlusZipAsync(openZipStream: () -> InputStream?, onDone: (Result<InstalledOfflineVoicePack>) -> Unit = {}) {
        importApprovalZipAsync(ApprovalVoicePackContract.CAMPLUS_DESCRIPTOR, openZipStream, onDone)
    }

    /** Pins SenseVoice/active ASR and active CAM++ directories until close. Mutations revoke then wait for readers. */
    fun acquireApprovalVoiceReadLease(onRevoked: () -> Unit = {}): OfflineVoicePackReadLease? {
        val asrCandidateId = resolveApprovalAsrCandidateId()
        val voiceprintCandidate = resolveApprovalVoiceprintCandidate()
        val lockIds = listOfNotNull(asrCandidateId, voiceprintCandidate.first).distinct().sorted()
        val locks = synchronized(leaseMonitor) {
            if (lockIds.any { it in mutatingPacks }) return null
            lockIds.map { packLocks.getOrPut(it) { ReentrantReadWriteLock(true) }.readLock().also { lock -> lock.lock() } }
        }
        val asrPack = asrCandidateId?.let { id -> catalog.firstOrNull { it.id == id }?.let(::installedPack) }
        val voiceprintPack = voiceprintCandidate.second?.let { (meta, dir) ->
            resolveVoiceprintPackFromDir(meta, dir)
        } ?: if (voiceprintCandidate.first == ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K) {
            installedPack(ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K)
        } else {
            null
        }
        if (asrPack == null || voiceprintPack == null) {
            locks.asReversed().forEach { it.unlock() }
            return null
        }
        val installed = LinkedHashMap<String, InstalledOfflineVoicePack>().apply {
            put(asrPack.descriptor.id, asrPack)
            put(voiceprintPack.descriptor.id, voiceprintPack)
            if (voiceprintPack.descriptor.id != ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K &&
                voiceprintCandidate.first == DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE
            ) {
                put(ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K, voiceprintPack)
            }
        }
        return createReadLease(
            installed = installed,
            lockIds = lockIds,
            locks = locks,
            leasedVoiceprintPack = voiceprintPack,
            leasedAsrPack = asrPack,
            leasedVoiceprintMeta = voiceprintCandidate.second?.first,
            onRevoked = onRevoked,
        )
    }

    /** Pins only the active voiceprint model directory for enrollment when no ASR pack is installed yet. */
    internal fun acquireSpeakerOnlyReadLease(onRevoked: () -> Unit = {}): OfflineVoicePackReadLease? {
        val voiceprintCandidate = resolveApprovalVoiceprintCandidate()
        val lockIds = listOf(voiceprintCandidate.first)
        val locks = synchronized(leaseMonitor) {
            if (lockIds.any { it in mutatingPacks }) return null
            lockIds.map { packLocks.getOrPut(it) { ReentrantReadWriteLock(true) }.readLock().also { lock -> lock.lock() } }
        }
        val voiceprintPack = voiceprintCandidate.second?.let { (meta, dir) ->
            resolveVoiceprintPackFromDir(meta, dir)
        } ?: if (voiceprintCandidate.first == ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K) {
            installedPack(ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K)
        } else {
            null
        }
        if (voiceprintPack == null) {
            locks.asReversed().forEach { it.unlock() }
            return null
        }
        val installed = mapOf(voiceprintPack.descriptor.id to voiceprintPack)
        return createReadLease(
            installed = installed,
            lockIds = lockIds,
            locks = locks,
            leasedVoiceprintPack = voiceprintPack,
            leasedAsrPack = null,
            leasedVoiceprintMeta = voiceprintCandidate.second?.first,
            onRevoked = onRevoked,
        )
    }

    fun notifyModelPackageMutated(category: LocalModelCategory, modelId: String) {
        val lockIds = buildList {
            add(modelId)
            if (category == LocalModelCategory.VOICEPRINT && modelId == DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE) {
                add(ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K)
            }
        }
        for (id in lockIds) {
            withPackMutation(id) {
                onBeforePackMutated(id)
            }
        }
        notifyListeners()
    }

    private fun createReadLease(
        installed: Map<String, InstalledOfflineVoicePack>,
        lockIds: List<String>,
        locks: List<ReentrantReadWriteLock.ReadLock>,
        leasedVoiceprintPack: InstalledOfflineVoicePack?,
        leasedAsrPack: InstalledOfflineVoicePack?,
        leasedVoiceprintMeta: LocalModelPackageItem?,
        onRevoked: () -> Unit,
    ): OfflineVoicePackReadLease? {
        val valid = AtomicBoolean(true)
        val leaseHolder: AtomicReference<OfflineVoicePackReadLease?> = AtomicReference(null)
        val lease = OfflineVoicePackReadLease(
            installed = installed,
            releaseAction = {
                valid.set(false)
                val currentLease = leaseHolder.get()
                if (currentLease != null && currentLease.closed.compareAndSet(false, true)) {
                    locks.asReversed().forEach { it.unlock() }
                    synchronized(leaseMonitor) {
                        activeReadLeases.remove(currentLease)
                        leaseRevocationCallbacks.remove(currentLease)
                        leaseMonitor.notifyAll()
                    }
                }
            },
            validity = valid,
            leasedVoiceprintPack = leasedVoiceprintPack,
            leasedAsrPack = leasedAsrPack,
            leasedVoiceprintMeta = leasedVoiceprintMeta,
        )
        leaseHolder.set(lease)
        synchronized(leaseMonitor) {
            if (lockIds.any { it in mutatingPacks }) {
                lease.close()
                return null
            }
            activeReadLeases += lease
            leaseRevocationCallbacks[lease] = onRevoked
        }
        return lease
    }

    private fun resolveApprovalAsrCandidateId(): String? {
        val config = loadConfig().normalized()
        if (installedPack(OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL) != null) {
            return OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL
        }
        val activeId = config.activePackId
        if (activeId != null && catalog.any { it.id == activeId } && installedPack(activeId) != null) {
            return activeId
        }
        return catalog.firstNotNullOfOrNull(::installedPack)?.descriptor?.id
    }

    private fun resolveApprovalVoiceprintCandidate(): Pair<String, Pair<LocalModelPackageItem, File>?> {
        val config = loadConfig().normalized()
        val activeId = config.activeVoiceprintModelId
        if (activeId != null) {
            val meta = DefaultLocalModelManifest.VOICEPRINT_MODELS.firstOrNull { it.modelId == activeId }
            val dir = modelsRoot?.let { File(File(it, LocalModelCategory.VOICEPRINT.dirName), activeId) }
            if (meta != null && dir != null && isCompleteModelDir(dir, meta.entryFiles)) {
                return activeId to (meta to dir)
            }
            if (activeId == DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE &&
                installedPack(ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K) != null
            ) {
                return ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K to null
            }
            return activeId to null
        }
        if (installedPack(ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K) != null) {
            return ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K to null
        }
        for (meta in DefaultLocalModelManifest.VOICEPRINT_MODELS) {
            val dir = modelsRoot?.let { File(File(it, LocalModelCategory.VOICEPRINT.dirName), meta.modelId) }
            if (dir != null && isCompleteModelDir(dir, meta.entryFiles)) {
                return meta.modelId to (meta to dir)
            }
        }
        return ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K to null
    }

    private fun resolveVoiceprintPackFromDir(
        meta: LocalModelPackageItem,
        dir: File,
    ): InstalledOfflineVoicePack? {
        if (!isCompleteModelDir(dir, meta.entryFiles)) return null
        val total = meta.entryFiles.sumOf { File(dir, it).length() }
        val descriptor = OfflineVoicePackDescriptor(
            id = meta.modelId,
            displayName = meta.displayName,
            badge = meta.quantization,
            summary = meta.summary,
            modelType = OfflineAsrModelType.OFFLINE_SENSE_VOICE,
            approxDiskMb = meta.approxSizeMb(),
            approxRamMb = "按需加载",
            files = meta.entryFiles.map { fileName ->
                val f = File(dir, fileName)
                OfflineVoicePackFile(
                    fileName = fileName,
                    sha256 = meta.sha256,
                    expectedBytes = f.length(),
                    urls = emptyList(),
                )
            },
        )
        return InstalledOfflineVoicePack(descriptor, dir, total)
    }

    private val leaseRevocationCallbacks: MutableMap<OfflineVoicePackReadLease, () -> Unit> = mutableMapOf()

    fun addListener(listener: (OfflineVoicePackSnapshot) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (OfflineVoicePackSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun currentConfig(): OfflineAsrConfig = resolveConsistentConfig()

    fun snapshot(): OfflineVoicePackSnapshot {
        val config = resolveConsistentConfig()
        val states = synchronized(stateLock) {
            catalog.associate { pack ->
                val state = transientStates[pack.id] ?: detectInstalledState(pack)
                pack.id to state
            }
        }
        return OfflineVoicePackSnapshot(
            routingMode = config.routingMode,
            activePackId = config.activePackId,
            packStates = states,
            twoPassEnabled = config.twoPassEnabled,
            noiseSuppressionEnabled = config.noiseSuppressionEnabled,
            customCorrectionsRaw = config.customCorrectionsRaw,
        )
    }

    /** Returns the currently active, intact model pack ready to load, or null if none installed. */
    fun activeInstalledPack(): InstalledOfflineVoicePack? {
        val config = resolveConsistentConfig()
        val packId = config.activePackId ?: return null
        val pack = catalog.firstOrNull { it.id == packId } ?: return null
        return installedPack(pack)
    }

    fun twoPassPacks(): Pair<InstalledOfflineVoicePack, InstalledOfflineVoicePack>? {
        val config = resolveConsistentConfig()
        if (!config.twoPassEnabled) return null
        val paraformer = installedPack(OfflineVoicePackCatalog.PACK_STREAMING_PARAFORMER) ?: return null
        val senseVoice = installedPack(OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL) ?: return null
        return paraformer to senseVoice
    }

    fun setTwoPassEnabled(enabled: Boolean): OfflineVoicePackSnapshot {
        val config = resolveConsistentConfig()
        if (config.twoPassEnabled != enabled) {
            onBeforePackMutated(config.activePackId ?: TWO_PASS_RUNTIME_ID)
            saveConfig(config.copy(twoPassEnabled = enabled))
        }
        return notifyListeners()
    }

    fun setNoiseSuppressionEnabled(enabled: Boolean): OfflineVoicePackSnapshot {
        val config = resolveConsistentConfig()
        if (config.noiseSuppressionEnabled != enabled) saveConfig(config.copy(noiseSuppressionEnabled = enabled))
        return notifyListeners()
    }

    fun setCustomCorrectionsRaw(raw: String): OfflineVoicePackSnapshot {
        val config = resolveConsistentConfig()
        val bounded = raw.take(4096)
        if (config.customCorrectionsRaw != bounded) saveConfig(config.copy(customCorrectionsRaw = bounded))
        return notifyListeners()
    }

    fun installedPack(packId: String): InstalledOfflineVoicePack? {
        val pack = catalog.firstOrNull { it.id == packId }
            ?: ApprovalVoicePackContract.CAMPLUS_DESCRIPTOR.takeIf { it.id == packId }
            ?: return null
        return installedPack(pack)
    }

    fun setRoutingMode(mode: OfflineAsrRoutingMode): OfflineVoicePackSnapshot {
        val config = resolveConsistentConfig()
        if (config.routingMode != mode) {
            saveConfig(config.copy(routingMode = mode))
        }
        return notifyListeners()
    }

    fun setActivePack(packId: String): Boolean {
        val pack = catalog.firstOrNull { it.id == packId } ?: return false
        if (installedPack(pack) == null) return false
        val config = resolveConsistentConfig()
        if (config.activePackId != pack.id) {
            onBeforePackMutated(config.activePackId ?: pack.id)
            saveConfig(config.copy(activePackId = pack.id))
        }
        notifyListeners()
        return true
    }

    fun startDownload(packId: String): Boolean {
        val pack = catalog.firstOrNull { it.id == packId } ?: return false
        val cancelFlag = synchronized(stateLock) {
            val current = transientStates[pack.id]
            if (current is OfflineVoicePackInstallState.Downloading || current is OfflineVoicePackInstallState.Verifying) {
                return false
            }
            val flag = AtomicBoolean(false)
            cancelFlags[pack.id] = flag
            transientStates[pack.id] = OfflineVoicePackInstallState.Downloading(
                fileIndex = 1,
                fileCount = pack.files.size,
                downloadedBytes = 0L,
                totalBytes = pack.totalExpectedBytes,
            )
            flag
        }
        notifyListeners()
        executor.execute {
            runDownload(pack, cancelFlag)
        }
        return true
    }

    fun cancelDownload(packId: String) {
        synchronized(stateLock) {
            cancelFlags[packId]?.set(true)
        }
    }

    fun importZipAsync(packId: String, openZipStream: () -> InputStream?, onDone: (Result<InstalledOfflineVoicePack>) -> Unit = {}) {
        val pack = catalog.firstOrNull { it.id == packId }
        if (pack == null) {
            onDone(Result.failure(IllegalArgumentException("未知离线模型：$packId")))
            return
        }
        synchronized(stateLock) {
            val current = transientStates[pack.id]
            if (current is OfflineVoicePackInstallState.Downloading || current is OfflineVoicePackInstallState.Verifying) {
                onDone(Result.failure(IllegalStateException("当前模型正在处理中，请稍候")))
                return
            }
            transientStates[pack.id] = OfflineVoicePackInstallState.Verifying
        }
        notifyListeners()
        executor.execute {
            val result = runCatching {
                val stream = openZipStream() ?: throw IOException("无法读取所选文件")
                stream.use { importZipBlocking(pack, it) }
            }
            synchronized(stateLock) {
                transientStates.remove(pack.id)
                result.exceptionOrNull()?.let { err ->
                    transientStates[pack.id] = OfflineVoicePackInstallState.Error(err.message ?: "导入失败")
                }
            }
            if (result.isSuccess) {
                ensureActivePackSelectedAfterInstall(pack.id)
            }
            notifyListeners()
            onDone(result)
        }
    }

    private fun importApprovalZipAsync(
        pack: OfflineVoicePackDescriptor,
        openZipStream: () -> InputStream?,
        onDone: (Result<InstalledOfflineVoicePack>) -> Unit,
    ) {
        synchronized(stateLock) {
            if (transientStates[pack.id] is OfflineVoicePackInstallState.Verifying ||
                transientStates[pack.id] is OfflineVoicePackInstallState.Downloading
            ) {
                onDone(Result.failure(IllegalStateException("当前模型正在处理中，请稍候")))
                return
            }
            transientStates[pack.id] = OfflineVoicePackInstallState.Verifying
        }
        notifyListeners()
        executor.execute {
            val result = runCatching {
                val input = openZipStream() ?: throw IOException("无法读取所选文件")
                val installed = input.use { importFixedZipBlocking(pack, it) }
                mirrorCamPlusIntoModelStore(installed)
                installed
            }
            synchronized(stateLock) {
                transientStates.remove(pack.id)
                result.exceptionOrNull()?.let { transientStates[pack.id] = OfflineVoicePackInstallState.Error("导入失败") }
            }
            notifyListeners()
            onDone(result)
        }
    }

    internal fun importFixedZipBlocking(pack: OfflineVoicePackDescriptor, zipStream: InputStream): InstalledOfflineVoicePack {
        val staging = stagingDir(pack.id)
        staging.deleteRecursively()
        if (!staging.mkdirs()) throw IOException("无法创建离线模型临时目录")
        val root = staging.canonicalFile
        val specs = pack.files.associateBy { it.fileName }
        val found = mutableSetOf<String>()
        var totalWritten = 0L
        try {
            ZipInputStream(BufferedInputStream(zipStream)).use { zip ->
                val buffer = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name.replace('\\', '/')
                    val checkedName = if (entry.isDirectory) name.removeSuffix("/") else name
                    val segments = checkedName.split('/')
                    if (checkedName.isEmpty() || name.startsWith('/') || segments.any { it.isEmpty() || it == "." || it == ".." }) {
                        throw SecurityException("非法压缩包路径")
                    }
                    if (!entry.isDirectory) {
                        val fileName = segments.last()
                        val spec = specs[fileName] ?: throw IOException("压缩包包含未允许的文件")
                        if (!found.add(fileName)) throw IOException("压缩包包含重复文件")
                        val target = File(root, fileName).canonicalFile
                        if (target.parentFile != root) throw SecurityException("压缩包路径越界")
                        var fileBytes = 0L
                        FileOutputStream(target).use { output ->
                            while (true) {
                                val count = zip.read(buffer)
                                if (count < 0) break
                                fileBytes += count
                                totalWritten += count
                                if (fileBytes > spec.expectedBytes || totalWritten > pack.totalExpectedBytes) {
                                    throw IOException("压缩包超过允许大小")
                                }
                                output.write(buffer, 0, count)
                            }
                        }
                        if (fileBytes != spec.expectedBytes || computeSha256(target) != spec.sha256) {
                            throw IOException("模型文件校验失败")
                        }
                    }
                    zip.closeEntry()
                }
            }
            if (found != specs.keys) throw IOException("压缩包缺少必需文件")
            return promoteStagingToInstalled(pack, staging)
        } catch (failure: Throwable) {
            staging.deleteRecursively()
            throw failure
        }
    }

    /** Synchronous ZIP importer with Zip-Slip protection and required-file validation (also JVM-testable). */
    internal fun importZipBlocking(pack: OfflineVoicePackDescriptor, zipStream: InputStream): InstalledOfflineVoicePack {
        val staging = stagingDir(pack.id)
        staging.deleteRecursively()
        if (!staging.mkdirs()) throw IOException("无法创建离线模型临时目录")
        val requiredNames = pack.files.map { it.fileName }.toSet()
        val found = mutableSetOf<String>()
        val stagingCanonical = staging.canonicalFile
        try {
            ZipInputStream(BufferedInputStream(zipStream)).use { zis ->
                val buffer = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val rawName = entry.name.replace('\\', '/')
                    if (rawName.contains("..") || rawName.startsWith('/')) {
                        throw SecurityException("检测到非法压缩包路径：$rawName")
                    }
                    if (!entry.isDirectory) {
                        val baseName = rawName.substringAfterLast('/')
                        if (baseName in requiredNames) {
                            val target = File(stagingCanonical, baseName).canonicalFile
                            if (target.parentFile != stagingCanonical) {
                                throw SecurityException("压缩包路径越界：$rawName")
                            }
                            FileOutputStream(target).use { out ->
                                while (true) {
                                    val read = zis.read(buffer)
                                    if (read <= 0) break
                                    out.write(buffer, 0, read)
                                }
                            }
                            found += baseName
                        }
                    }
                    zis.closeEntry()
                }
            }
            val missing = requiredNames - found
            if (missing.isNotEmpty()) {
                throw IOException("压缩包缺少必需文件：${missing.joinToString(", ")}")
            }
            for (spec in pack.files) {
                val file = File(staging, spec.fileName)
                if (!file.isFile || file.length() <= 0L) {
                    throw IOException("模型文件为空：${spec.fileName}")
                }
            }
            return promoteStagingToInstalled(pack, staging)
        } catch (t: Throwable) {
            staging.deleteRecursively()
            throw t
        }
    }

    fun deletePack(packId: String): Boolean {
        val pack = catalog.firstOrNull { it.id == packId }
            ?: ApprovalVoicePackContract.CAMPLUS_DESCRIPTOR.takeIf { it.id == packId }
            ?: return false
        cancelDownload(pack.id)
        val deleted = withPackMutation(pack.id) {
            onBeforePackMutated(pack.id)
            NativeLoadCrashSentinel(File(storageRoot, SherpaOnnxAsrEngine.NATIVE_LOAD_SENTINEL_FILE)).clearIfMatching(pack.id)
            val result = packDir(pack.id).deleteRecursively()
            stagingDir(pack.id).deleteRecursively()
            result
        }
        synchronized(stateLock) {
            transientStates.remove(pack.id)
        }
        val config = loadConfig().normalized()
        if (config.activePackId == pack.id) {
            val fallbackId = catalog.firstOrNull { it.id != pack.id && installedPack(it) != null }?.id
            saveConfig(config.copy(activePackId = fallbackId))
        }
        notifyListeners()
        return deleted
    }

    override fun probe(locale: Locale): OfflineVoiceCapabilitySnapshot {
        val active = activeInstalledPack()
        val anyInstalled = active ?: catalog.firstNotNullOfOrNull(::installedPack)
        val installedBytes = catalog.sumOf { installedPack(it)?.totalBytes ?: 0L }
        return OfflineVoiceCapabilitySnapshot(
            localeTag = locale.toLanguageTag(),
            systemOnDeviceAvailable = runCatching(systemOnDeviceProbe).getOrDefault(false),
            sherpaOnnxAsr = if (anyInstalled != null) {
                OfflinePackAvailability.INSTALLED_READY
            } else {
                OfflinePackAvailability.NOT_INSTALLED_ZERO_MB
            },
            llamaCppLocalLlm = OfflinePackAvailability.NOT_INSTALLED_ZERO_MB,
            installedBytes = installedBytes,
            optInDownloadSupported = true,
        )
    }

    private fun runDownload(pack: OfflineVoicePackDescriptor, cancelFlag: AtomicBoolean) {
        val staging = stagingDir(pack.id)
        staging.deleteRecursively()
        if (!staging.mkdirs()) {
            finishTransientError(pack.id, "无法创建离线模型存储目录")
            return
        }
        val totalExpected = pack.totalExpectedBytes
        var completedBytesBeforeCurrent = 0L
        try {
            for ((index, spec) in pack.files.withIndex()) {
                if (cancelFlag.get()) throw CancelledException()
                val targetFile = File(staging, spec.fileName)
                var lastError: Throwable? = null
                var downloadedOk = false
                for (url in spec.urls) {
                    if (cancelFlag.get()) throw CancelledException()
                    val attempt = runCatching {
                        downloadSingleFile(
                            url = url,
                            target = targetFile,
                            cancelFlag = cancelFlag,
                        ) { fileBytes ->
                            updateDownloadProgress(
                                packId = pack.id,
                                fileIndex = index + 1,
                                fileCount = pack.files.size,
                                downloadedBytes = completedBytesBeforeCurrent + fileBytes,
                                totalBytes = totalExpected,
                            )
                        }
                        if (cancelFlag.get()) throw CancelledException()
                        updateTransientState(pack.id, OfflineVoicePackInstallState.Verifying)
                        val actualSha = computeSha256(targetFile)
                        if (!spec.matchesDigest(actualSha)) {
                            throw IOException("文件校验失败（${spec.fileName} SHA-256 不匹配）")
                        }
                    }
                    if (attempt.isSuccess) {
                        downloadedOk = true
                        break
                    } else {
                        targetFile.delete()
                        val err = attempt.exceptionOrNull()
                        if (err is CancelledException) throw err
                        lastError = err
                    }
                }
                if (!downloadedOk) {
                    throw lastError ?: IOException("下载 ${spec.fileName} 失败")
                }
                completedBytesBeforeCurrent += targetFile.length()
            }
            promoteStagingToInstalled(pack, staging)
            synchronized(stateLock) {
                transientStates.remove(pack.id)
                cancelFlags.remove(pack.id)
            }
            ensureActivePackSelectedAfterInstall(pack.id)
            notifyListeners()
        } catch (_: CancelledException) {
            staging.deleteRecursively()
            synchronized(stateLock) {
                transientStates.remove(pack.id)
                cancelFlags.remove(pack.id)
            }
            notifyListeners()
        } catch (t: Throwable) {
            staging.deleteRecursively()
            finishTransientError(pack.id, t.message ?: "模型下载失败，请检查网络后重试")
        }
    }

    private fun downloadSingleFile(
        url: String,
        target: File,
        cancelFlag: AtomicBoolean,
        onBytes: (Long) -> Unit,
    ) {
        downloadStreamOpener(url).use { input ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(IO_BUFFER_SIZE)
                var total = 0L
                var lastReport = 0L
                while (true) {
                    if (cancelFlag.get()) throw CancelledException()
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    total += read
                    if (total - lastReport >= PROGRESS_STEP_BYTES) {
                        lastReport = total
                        onBytes(total)
                    }
                }
                onBytes(total)
            }
        }
    }

    private fun promoteStagingToInstalled(
        pack: OfflineVoicePackDescriptor,
        staging: File,
    ): InstalledOfflineVoicePack {
        return withPackMutation(pack.id) {
            onBeforePackMutated(pack.id)
            NativeLoadCrashSentinel(File(storageRoot, SherpaOnnxAsrEngine.NATIVE_LOAD_SENTINEL_FILE)).clearIfMatching(pack.id)
            val dest = packDir(pack.id)
            val backup = File(storageRoot, ".backup-${pack.id}")
            backup.deleteRecursively()
            if (dest.exists() && !dest.renameTo(backup)) throw IOException("无法备份当前离线模型目录")
            if (!staging.renameTo(dest)) {
                if (backup.exists()) backup.renameTo(dest)
                throw IOException("无法提交离线模型目录")
            }
            backup.deleteRecursively()
            val totalBytes = pack.files.sumOf { File(dest, it.fileName).length() }
            InstalledOfflineVoicePack(pack, dest, totalBytes)
        }
    }

    private fun <T> withPackMutation(packId: String, mutation: () -> T): T {
        val writeLock = synchronized(leaseMonitor) {
            mutatingPacks += packId
            activeReadLeases.toList().forEach { lease ->
                if (lease.covers(packId)) {
                    lease.revoke()
                    leaseRevocationCallbacks[lease]?.let { callback -> runCatching(callback) }
                }
            }
            packLocks.getOrPut(packId) { ReentrantReadWriteLock(true) }.writeLock()
        }
        writeLock.lock()
        try {
            return mutation()
        } finally {
            writeLock.unlock()
            synchronized(leaseMonitor) {
                mutatingPacks.remove(packId)
                leaseMonitor.notifyAll()
            }
        }
    }

    private fun ensureActivePackSelectedAfterInstall(installedPackId: String) {
        val current = loadConfig().normalized()
        val activeStillValid = current.activePackId != null && installedPack(current.activePackId) != null
        if (!activeStillValid) {
            saveConfig(current.copy(activePackId = installedPackId))
        }
    }

    private fun resolveConsistentConfig(): OfflineAsrConfig {
        val raw = loadConfig().normalized()
        val active = raw.activePackId
        if (active != null && installedPack(active) != null) return raw
        val firstInstalled = catalog.firstNotNullOfOrNull(::installedPack)?.descriptor?.id
        return raw.copy(activePackId = firstInstalled)
    }

    private fun installedPack(pack: OfflineVoicePackDescriptor): InstalledOfflineVoicePack? {
        val candidateDirs = buildList {
            if (pack.id == ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K) {
                add(packDir(pack.id))
                modelsRoot?.let {
                    add(File(File(it, LocalModelCategory.VOICEPRINT.dirName), DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE))
                }
            } else {
                modelsRoot?.let {
                    add(File(File(it, LocalModelCategory.ASR.dirName), pack.id))
                }
                add(packDir(pack.id))
            }
        }
        for (dir in candidateDirs) {
            if (!dir.isDirectory) continue
            var total = 0L
            var ok = true
            for (spec in pack.files) {
                val file = File(dir, spec.fileName)
                if (!file.isFile || file.length() <= 0L) {
                    ok = false
                    break
                }
                total += file.length()
            }
            if (ok) return InstalledOfflineVoicePack(pack, dir, total)
        }
        return null
    }

    private fun isCompleteModelDir(dir: File, entryFiles: List<String>): Boolean {
        if (!dir.isDirectory || entryFiles.isEmpty()) return false
        return entryFiles.all { rel ->
            val file = File(dir, rel)
            file.isFile && file.length() > 0L
        }
    }

    private fun mirrorCamPlusIntoModelStore(installed: InstalledOfflineVoicePack) {
        val root = modelsRoot ?: return
        val destDir = File(File(root, LocalModelCategory.VOICEPRINT.dirName), DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE)
        val destFile = File(destDir, ApprovalVoicePackContract.MODEL_FILE)
        val srcFile = installed.file(ApprovalVoicePackContract.MODEL_FILE)
        if (!srcFile.isFile) return
        runCatching {
            destDir.mkdirs()
            val tmp = File(destDir, ".tmp-${ApprovalVoicePackContract.MODEL_FILE}")
            FileInputStream(srcFile).use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output, IO_BUFFER_SIZE) }
            }
            if (!tmp.renameTo(destFile)) {
                tmp.delete()
            }
            val current = loadConfig().normalized()
            if (current.activeVoiceprintModelId == null) {
                saveConfig(current.copy(activeVoiceprintModelId = DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE))
            }
        }
    }

    private fun detectInstalledState(pack: OfflineVoicePackDescriptor): OfflineVoicePackInstallState {
        val installed = installedPack(pack)
        return if (installed != null) {
            OfflineVoicePackInstallState.Installed(installed.totalBytes)
        } else {
            OfflineVoicePackInstallState.NotInstalled
        }
    }

    private fun updateDownloadProgress(
        packId: String,
        fileIndex: Int,
        fileCount: Int,
        downloadedBytes: Long,
        totalBytes: Long,
    ) {
        updateTransientState(
            packId,
            OfflineVoicePackInstallState.Downloading(fileIndex, fileCount, downloadedBytes, totalBytes),
        )
    }

    private fun updateTransientState(packId: String, state: OfflineVoicePackInstallState) {
        synchronized(stateLock) {
            transientStates[packId] = state
        }
        notifyListeners()
    }

    private fun finishTransientError(packId: String, message: String) {
        synchronized(stateLock) {
            transientStates[packId] = OfflineVoicePackInstallState.Error(message.take(120))
            cancelFlags.remove(packId)
        }
        notifyListeners()
    }

    private fun notifyListeners(): OfflineVoicePackSnapshot {
        val snap = snapshot()
        listeners.forEach { runCatching { it(snap) } }
        return snap
    }

    private fun packDir(packId: String): File = File(storageRoot, packId)
    private fun stagingDir(packId: String): File = File(storageRoot, ".staging-$packId")

    private class CancelledException : RuntimeException()

    companion object {
        const val TWO_PASS_RUNTIME_ID = "two-pass-paraformer-sensevoice"
        internal const val ROOT_DIR_NAME = "offline-asr"
        private const val IO_BUFFER_SIZE = 32 * 1024
        private const val PROGRESS_STEP_BYTES = 256 * 1024L
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val MAX_REDIRECTS = 5

        internal fun computeSha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    md.update(buffer, 0, read)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        private fun openHttpInputStream(initialUrl: String): InputStream {
            var current = initialUrl
            repeat(MAX_REDIRECTS + 1) {
                val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    setRequestProperty("User-Agent", "MarsAndroid/2.0")
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("重定向缺少目标地址（HTTP $code）")
                    conn.disconnect()
                    current = URL(URL(current), location).toString()
                } else if (code in 200..299) {
                    return object : BufferedInputStream(conn.inputStream, IO_BUFFER_SIZE) {
                        override fun close() {
                            try {
                                super.close()
                            } finally {
                                conn.disconnect()
                            }
                        }
                    }
                } else {
                    conn.disconnect()
                    throw IOException("下载服务器返回 HTTP $code")
                }
            }
            throw IOException("下载重定向次数过多")
        }
    }
}
