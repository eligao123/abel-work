package org.mobileagent.v2.app.tool.approval.voice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class VoiceprintTemplateState {
    ENROLLED_READY,
    NEEDS_ENROLLMENT,
    NEEDS_REENROLL_SWITCHED,
}

data class VoiceprintTemplateStatus(
    val modelId: String,
    val state: VoiceprintTemplateState,
    val enrolledModelIds: Set<String>,
    val templateRevision: Long? = null,
)

/** Encrypted, no-backup storage for the local approval speaker template and gate settings. */
class VoiceTemplateStore internal constructor(
    internal val templateFile: VoiceTemplateStorage,
    internal val configFile: VoiceTemplateStorage,
    internal val clearMarker: VoiceTemplateStorage,
    internal val crypto: VoiceTemplateCrypto,
    private val revokeInFlightApprovals: () -> Unit = {},
    private val activeModelIdProvider: () -> String? = { null },
    private val scopedStorageFactory: ((String) -> Pair<VoiceTemplateStorage, VoiceTemplateStorage>)? = null,
    private val listScopedModelIds: () -> Set<String> = { emptySet() },
) : ApprovalVoiceTemplatePort {
    constructor(context: Context, revokeInFlightApprovals: () -> Unit = {}) : this(
        AndroidVoiceTemplateStorage(AtomicFile(context.noBackupFilesDir.resolve(TEMPLATE_FILE))),
        AndroidVoiceTemplateStorage(AtomicFile(context.noBackupFilesDir.resolve(CONFIG_FILE))),
        AndroidVoiceTemplateStorage(AtomicFile(context.noBackupFilesDir.resolve(CLEAR_MARKER_FILE))),
        AndroidVoiceTemplateCrypto(),
        revokeInFlightApprovals,
        activeModelIdProvider = {
            MarsControlPrefsStore.load(context.applicationContext).offlineAsr.activeVoiceprintModelId
        },
        scopedStorageFactory = { rawModelId ->
            val safeId = sanitizeModelId(rawModelId)
            val dir = context.noBackupFilesDir.resolve("$SCOPED_DIR/$safeId")
            dir.mkdirs()
            AndroidVoiceTemplateStorage(AtomicFile(dir.resolve(TEMPLATE_FILE))) to
                AndroidVoiceTemplateStorage(AtomicFile(dir.resolve(CLEAR_MARKER_FILE)))
        },
        listScopedModelIds = {
            val root = context.noBackupFilesDir.resolve(SCOPED_DIR)
            if (!root.isDirectory) emptySet()
            else root.listFiles()
                ?.filter { it.isDirectory && File(it, TEMPLATE_FILE).isFile }
                ?.mapTo(linkedSetOf()) { it.name }
                ?: emptySet()
        },
    )

    private val listeners: CopyOnWriteArrayList<() -> Unit> = CopyOnWriteArrayList()
    private var cachedTemplate: SpeakerTemplate? = null
    private var templateLoaded: Boolean = false
    private val scopedCache: MutableMap<String, SpeakerTemplate?> = mutableMapOf()
    private var cachedConfig: ApprovalVoiceConfiguration? = null
    private var configLoaded: Boolean = false
    private var revision: Long = 1L

    override fun load(): SpeakerTemplate? = synchronized(lock) {
        val activeId = activeModelIdProvider()?.trim()?.takeIf { it.isNotEmpty() }
        if (activeId != null) {
            return@synchronized loadForModelLocked(activeId)
        }
        if (!templateLoaded) {
            cachedTemplate = runCatching { readTemplateLocked() }.getOrNull()
            templateLoaded = true
        }
        cachedTemplate
    }

    fun loadForModel(modelId: String): SpeakerTemplate? = synchronized(lock) {
        loadForModelLocked(modelId)
    }

    override fun currentRevision(): Long? = load()?.templateRevision

    val configurationPort: ApprovalVoiceConfigurationPort = object : ApprovalVoiceConfigurationPort {
        override fun load(): ApprovalVoiceConfiguration? = loadConfiguration()
        override fun currentRevision(): Long? = synchronized(lock) {
            if (!configLoaded) readConfigLocked()
            if (cachedConfig == null) null else revision
        }
        override fun observeChanges(onChange: () -> Unit): ApprovalVoiceSubscription {
            listeners += onChange
            return object : ApprovalVoiceSubscription {
                override fun close() { listeners -= onChange }
            }
        }
    }

    fun loadConfiguration(): ApprovalVoiceConfiguration? = synchronized(lock) {
        if (!configLoaded) readConfigLocked()
        val current = cachedConfig ?: return@synchronized null
        val activeModel = verifiedModelProbe()?.identity
        if (activeModel != null && current.thresholdPolicy?.thresholdFor(activeModel, current.profile) == null) {
            current.copy(thresholdPolicy = SpeakerThresholdPolicy.forModel(activeModel))
        } else {
            current
        }
    }

    fun onActiveVoiceprintModelChanged(@Suppress("UNUSED_PARAMETER") newModelId: String?) {
        synchronized(lock) {
            safelyRun(revokeInFlightApprovals)
            templateLoaded = false
            cachedTemplate = null
            scopedCache.clear()
            revision += 1L
            cachedConfig = cachedConfig?.copy(revision = revision)
        }
        listeners.forEach { safelyNotify(it) }
    }

    fun enrolledModelIds(): Set<String> = synchronized(lock) {
        val result = linkedSetOf<String>()
        for (candidate in listScopedModelIds()) {
            if (loadForModelLocked(candidate) != null) result += candidate
        }
        val legacy = if (templateLoaded) cachedTemplate else runCatching { readTemplateLocked() }.getOrNull().also {
            cachedTemplate = it
            templateLoaded = true
        }
        if (legacy != null) result += legacy.modelId
        result
    }

    fun enrollmentStatusFor(modelId: String, expectedModelSha256: String? = null): VoiceprintTemplateStatus =
        synchronized(lock) {
            val enrolled = enrolledModelIds()
            val current = loadForModelLocked(modelId)
            val matchesSha = current != null && (
                expectedModelSha256.isNullOrBlank() ||
                    current.modelSha256.equals(expectedModelSha256, ignoreCase = true)
                )
            val state = when {
                matchesSha -> VoiceprintTemplateState.ENROLLED_READY
                enrolled.any { it != modelId } -> VoiceprintTemplateState.NEEDS_REENROLL_SWITCHED
                else -> VoiceprintTemplateState.NEEDS_ENROLLMENT
            }
            VoiceprintTemplateStatus(
                modelId = modelId,
                state = state,
                enrolledModelIds = enrolled,
                templateRevision = current?.templateRevision,
            )
        }

    fun replace(template: SpeakerTemplate): Boolean = synchronized(lock) {
        if (template.schemaVersion != SpeakerTemplate.SCHEMA_VERSION) return@synchronized false
        val useScoped = scopedStorageFactory != null &&
            (activeModelIdProvider()?.isNotBlank() == true || template.modelId != SpeakerThresholdPolicy.CAMPPLUS_V1.modelId)
        if (useScoped) {
            return@synchronized replaceScopedLocked(template)
        }
        safelyRun(revokeInFlightApprovals)
        val previous = runCatching { templateFile.read() }.getOrNull()
        var plaintext: ByteArray? = null
        return@synchronized try {
            plaintext = SpeakerTemplateCodec.encode(template)
            val sealed = crypto.encrypt(TEMPLATE_KEY_ALIAS, plaintext, TEMPLATE_AAD.toByteArray(Charsets.US_ASCII))
            try { templateFile.write(sealed) } finally { sealed.fill(0) }
            val verified = readTemplateLocked()
            if (verified?.templateRevision != template.templateRevision ||
                verified.model != template.model || verified.sampleCount != template.sampleCount ||
                !verified.centroid.contentEquals(template.centroid)
            ) {
                restoreTemplate(previous)
                return@synchronized false
            }
            cachedTemplate = verified
            templateLoaded = true
            revision += 1L
            listeners.forEach { safelyNotify(it) }
            true
        } catch (_: Exception) {
            restoreTemplate(previous)
            false
        } finally {
            plaintext?.fill(0)
            previous?.fill(0)
        }
    }

    fun setGate(enabled: Boolean, profile: SpeakerThresholdProfile): Boolean = synchronized(lock) {
        val activeIdentity = if (enabled) {
            val template = load() ?: return@synchronized false
            val model = verifiedModelProbe() ?: return@synchronized false
            if (model.identity != template.model || model.embeddingDim != template.embeddingDim) return@synchronized false
            model.identity
        } else {
            verifiedModelProbe()?.identity ?: SpeakerThresholdPolicy.CAMPPLUS_V1
        }
        safelyRun(revokeInFlightApprovals)
        val next = ApprovalVoiceConfiguration(
            enabled = enabled,
            revision = revision + 1L,
            thresholdPolicy = SpeakerThresholdPolicy.forModel(activeIdentity),
            profile = profile,
        )
        if (!writeConfigLocked(next)) return@synchronized false
        revision = next.revision
        cachedConfig = next
        configLoaded = true
        listeners.forEach { safelyNotify(it) }
        true
    }

    fun isRegistered(): Boolean = load() != null

    fun isGateEnabled(): Boolean = loadConfiguration()?.enabled == true

    fun setThresholdProfile(profile: SpeakerThresholdProfile): Boolean = synchronized(lock) {
        val existing = loadConfiguration() ?: return@synchronized false
        setGate(existing.enabled, profile)
    }

    fun clearForModel(modelId: String): Boolean = synchronized(lock) {
        val cleanId = modelId.trim()
        if (cleanId.isEmpty()) return@synchronized false
        if (scopedStorageFactory != null) {
            return@synchronized clearScopedLocked(cleanId)
        }
        val current = loadForModelLocked(cleanId) ?: return@synchronized true
        if (current.modelId == cleanId) clearLegacyLocked() else true
    }

    /** Tombstone first, then revoke memory and remove ciphertext and the dedicated template key. */
    fun clear(): Boolean = synchronized(lock) {
        val activeId = activeModelIdProvider()?.trim()?.takeIf { it.isNotEmpty() }
        if (activeId != null && scopedStorageFactory != null) {
            val clearedScoped = clearScopedLocked(activeId)
            val legacy = runCatching { readTemplateLocked() }.getOrNull()
            if (legacy != null && legacy.modelId == activeId) {
                clearLegacyLocked()
            }
            return@synchronized clearedScoped
        }
        clearLegacyLocked()
    }

    private fun clearLegacyLocked(): Boolean {
        safelyRun(revokeInFlightApprovals)
        try {
            clearMarker.write(CLEAR_MARKER_BYTES)
        } catch (_: Exception) {
            return false
        }
        cachedTemplate = null
        templateLoaded = true
        return try {
            templateFile.delete()
            crypto.deleteKey(TEMPLATE_KEY_ALIAS)
            clearMarker.delete()
            revision += 1L
            cachedConfig = cachedConfig?.copy(revision = revision)
            listeners.forEach { safelyNotify(it) }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun loadForModelLocked(modelId: String): SpeakerTemplate? {
        val cleanId = modelId.trim()
        if (cleanId.isEmpty()) return null
        val factory = scopedStorageFactory
        if (factory == null) {
            val legacy = if (templateLoaded) cachedTemplate else runCatching { readTemplateLocked() }.getOrNull().also {
                cachedTemplate = it
                templateLoaded = true
            }
            return legacy?.takeIf { it.modelId == cleanId }
        }
        if (scopedCache.containsKey(cleanId)) {
            return scopedCache[cleanId]
        }
        val (storage, marker) = factory(cleanId)
        val loaded = runCatching { readScopedTemplateLocked(cleanId, storage, marker) }.getOrNull()
        if (loaded != null) {
            scopedCache[cleanId] = loaded
            return loaded
        }
        val legacy = if (templateLoaded) cachedTemplate else runCatching { readTemplateLocked() }.getOrNull().also {
            cachedTemplate = it
            templateLoaded = true
        }
        val fallback = legacy?.takeIf { it.modelId == cleanId }
        scopedCache[cleanId] = fallback
        return fallback
    }

    private fun replaceScopedLocked(template: SpeakerTemplate): Boolean {
        val factory = scopedStorageFactory ?: return false
        val safeId = sanitizeModelId(template.modelId)
        val (storage, marker) = factory(safeId)
        safelyRun(revokeInFlightApprovals)
        val previous = runCatching { storage.read() }.getOrNull()
        var plaintext: ByteArray? = null
        val alias = scopedKeyAlias(safeId)
        val aad = scopedTemplateAad(safeId)
        return try {
            runCatching { marker.delete() }
            plaintext = SpeakerTemplateCodec.encode(template)
            val sealed = crypto.encrypt(alias, plaintext, aad)
            try { storage.write(sealed) } finally { sealed.fill(0) }
            val verified = readScopedTemplateLocked(safeId, storage, marker)
            if (verified?.templateRevision != template.templateRevision ||
                verified.model != template.model || verified.sampleCount != template.sampleCount ||
                !verified.centroid.contentEquals(template.centroid)
            ) {
                runCatching { if (previous == null) storage.delete() else storage.write(previous) }
                return false
            }
            scopedCache[template.modelId] = verified
            revision += 1L
            listeners.forEach { safelyNotify(it) }
            true
        } catch (_: Exception) {
            runCatching { if (previous == null) storage.delete() else storage.write(previous) }
            false
        } finally {
            plaintext?.fill(0)
            previous?.fill(0)
        }
    }

    private fun clearScopedLocked(modelId: String): Boolean {
        val factory = scopedStorageFactory ?: return false
        val safeId = sanitizeModelId(modelId)
        val (storage, marker) = factory(safeId)
        safelyRun(revokeInFlightApprovals)
        try {
            marker.write(CLEAR_MARKER_BYTES)
        } catch (_: Exception) {
            return false
        }
        scopedCache[modelId] = null
        return try {
            storage.delete()
            crypto.deleteKey(scopedKeyAlias(safeId))
            marker.delete()
            revision += 1L
            cachedConfig = cachedConfig?.copy(revision = revision)
            listeners.forEach { safelyNotify(it) }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun readScopedTemplateLocked(
        modelId: String,
        storage: VoiceTemplateStorage,
        marker: VoiceTemplateStorage,
    ): SpeakerTemplate? {
        val safeId = sanitizeModelId(modelId)
        val alias = scopedKeyAlias(safeId)
        if (marker.read() != null) {
            try {
                storage.delete()
                crypto.deleteKey(alias)
                marker.delete()
            } catch (_: Exception) {
                return null
            }
            return null
        }
        val sealed = try {
            storage.read() ?: return null
        } catch (_: Exception) {
            return null
        }
        if (sealed.size !in MIN_SEALED_BYTES..MAX_TEMPLATE_SEALED_BYTES) {
            sealed.fill(0)
            return null
        }
        var plaintext: ByteArray? = null
        return try {
            plaintext = crypto.decrypt(alias, sealed, scopedTemplateAad(safeId))
            SpeakerTemplateCodec.decode(plaintext!!)?.takeIf { sanitizeModelId(it.modelId) == safeId }
        } catch (_: Exception) {
            null
        } finally {
            sealed.fill(0)
            plaintext?.fill(0)
        }
    }

    private fun readTemplateLocked(): SpeakerTemplate? {
        if (clearMarker.read() != null) {
            try {
                templateFile.delete()
                crypto.deleteKey(TEMPLATE_KEY_ALIAS)
                clearMarker.delete()
            } catch (_: Exception) {
                return null
            }
            return null
        }
        val sealed = try {
            templateFile.read() ?: return null
        } catch (_: Exception) {
            return null
        }
        if (sealed.size !in MIN_SEALED_BYTES..MAX_TEMPLATE_SEALED_BYTES) {
            sealed.fill(0)
            return null
        }
        var plaintext: ByteArray? = null
        return try {
            plaintext = crypto.decrypt(TEMPLATE_KEY_ALIAS, sealed, TEMPLATE_AAD.toByteArray(Charsets.US_ASCII))
            SpeakerTemplateCodec.decode(plaintext!!)
        } catch (_: Exception) {
            null
        } finally {
            sealed.fill(0)
            plaintext?.fill(0)
        }
    }

    private fun readConfigLocked() {
        configLoaded = true
        val sealed = try { configFile.read() } catch (_: Exception) {
            cachedConfig = null
            return
        }
        if (sealed == null) {
            cachedConfig = ApprovalVoiceConfiguration(false, revision, SpeakerThresholdPolicy())
            return
        }
        if (sealed.size !in MIN_SEALED_BYTES..MAX_CONFIG_SEALED_BYTES) {
            sealed.fill(0)
            cachedConfig = null
            return
        }
        var plaintext: ByteArray? = null
        try {
            plaintext = crypto.decrypt(CONFIG_KEY_ALIAS, sealed, CONFIG_AAD.toByteArray(Charsets.US_ASCII))
            val fields = plaintext!!.toString(Charsets.US_ASCII).split(':')
            require(fields.size == 3 && fields[0] == CONFIG_SCHEMA)
            val enabled = when (fields[1]) { "0" -> false; "1" -> true; else -> error("invalid") }
            val profile = SpeakerThresholdProfile.valueOf(fields[2])
            cachedConfig = ApprovalVoiceConfiguration(enabled, revision, SpeakerThresholdPolicy(), profile)
        } catch (_: Exception) {
            cachedConfig = null
        } finally {
            sealed.fill(0)
            plaintext?.fill(0)
        }
    }

    private fun writeConfigLocked(config: ApprovalVoiceConfiguration): Boolean {
        val plain = "$CONFIG_SCHEMA:${if (config.enabled) 1 else 0}:${config.profile.name}".toByteArray(Charsets.US_ASCII)
        val previous = runCatching { configFile.read() }.getOrNull()
        return try {
            val sealed = crypto.encrypt(CONFIG_KEY_ALIAS, plain, CONFIG_AAD.toByteArray(Charsets.US_ASCII))
            try { configFile.write(sealed) } finally { sealed.fill(0) }
            val readbackSealed = configFile.read() ?: return false
            val readback = try {
                crypto.decrypt(CONFIG_KEY_ALIAS, readbackSealed, CONFIG_AAD.toByteArray(Charsets.US_ASCII))
            } finally { readbackSealed.fill(0) }
            try {
                readback.contentEquals(plain)
            } finally {
                readback.fill(0)
            }
        } catch (_: Exception) {
            runCatching { if (previous == null) configFile.delete() else configFile.write(previous) }
            false
        } finally {
            plain.fill(0)
            previous?.fill(0)
        }
    }

    /** The app wires this to ApprovalVoiceModels.acquire() so callers cannot bypass digest checks. */
    var verifiedModelProbe: () -> ApprovalVoiceSpeakerModel? = { null }

    private fun restoreTemplate(previous: ByteArray?) {
        runCatching {
            if (previous == null) templateFile.delete() else templateFile.write(previous)
        }
    }

    private fun safelyNotify(callback: () -> Unit) { runCatching(callback) }
    private fun safelyRun(callback: () -> Unit) { runCatching(callback) }

    companion object {
        const val TEMPLATE_FILE: String = "approval-voice-template.enc"
        const val CONFIG_FILE: String = "approval-voice-gate.enc"
        const val CLEAR_MARKER_FILE: String = "approval-voice-clear.marker"
        const val TEMPLATE_KEY_ALIAS: String = "mars.approval.voice.template.v1"
        const val CONFIG_KEY_ALIAS: String = "mars.approval.voice.config.v1"
        private const val SCOPED_DIR: String = "approval-voice-templates"
        private const val CONFIG_SCHEMA: String = "VG1"
        private const val TEMPLATE_AAD: String = "mars:approval-voice-template:schema=1"
        private const val CONFIG_AAD: String = "mars:approval-voice-config:schema=1"
        private const val MIN_SEALED_BYTES: Int = 29
        private val MAX_TEMPLATE_SEALED_BYTES: Int = SpeakerTemplateCodec.MAX_ENCODED_BYTES + 28
        private const val MAX_CONFIG_SEALED_BYTES: Int = 128
        private val CLEAR_MARKER_BYTES: ByteArray = byteArrayOf(0x43, 0x4c, 0x52, 0x31)
        private val lock: Any = Any()

        internal fun sanitizeModelId(raw: String): String = raw.trim().map { ch ->
            if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.') ch else '_'
        }.joinToString("").take(96).ifEmpty { "default" }

        private fun scopedKeyAlias(safeModelId: String): String = "$TEMPLATE_KEY_ALIAS.$safeModelId"

        private fun scopedTemplateAad(safeModelId: String): ByteArray =
            "$TEMPLATE_AAD:model=$safeModelId".toByteArray(Charsets.US_ASCII)
    }
}

internal interface VoiceTemplateStorage {
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
    fun delete()
}

internal interface VoiceTemplateCrypto {
    fun encrypt(alias: String, plaintext: ByteArray, aad: ByteArray): ByteArray
    fun decrypt(alias: String, ciphertext: ByteArray, aad: ByteArray): ByteArray
    fun deleteKey(alias: String)
}

private class AndroidVoiceTemplateStorage(private val file: AtomicFile) : VoiceTemplateStorage {
    override fun read(): ByteArray? = try { file.readFully() } catch (_: FileNotFoundException) { null }
    override fun write(bytes: ByteArray) {
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) } catch (error: Exception) { file.failWrite(stream); throw error }
    }
    override fun delete() = file.delete()
}

private class AndroidVoiceTemplateCrypto : VoiceTemplateCrypto {
    override fun encrypt(alias: String, plaintext: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(alias, create = true))
        cipher.updateAAD(aad)
        val encrypted = cipher.doFinal(plaintext)
        val result = cipher.iv + encrypted
        encrypted.fill(0)
        return result
    }

    override fun decrypt(alias: String, ciphertext: ByteArray, aad: ByteArray): ByteArray {
        require(ciphertext.size > IV_BYTES + TAG_BYTES)
        val iv = ciphertext.copyOfRange(0, IV_BYTES)
        val encrypted = ciphertext.copyOfRange(IV_BYTES, ciphertext.size)
        return try {
            Cipher.getInstance(TRANSFORMATION).run {
                init(Cipher.DECRYPT_MODE, key(alias, create = false), GCMParameterSpec(TAG_BITS, iv))
                updateAAD(aad)
                doFinal(encrypted)
            }
        } finally { iv.fill(0); encrypted.fill(0) }
    }

    override fun deleteKey(alias: String) {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (store.containsAlias(alias)) store.deleteEntry(alias)
    }

    private fun key(alias: String, create: Boolean): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create) { "missing" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build())
            generateKey()
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE: String = "AndroidKeyStore"
        private const val TRANSFORMATION: String = "AES/GCM/NoPadding"
        private const val IV_BYTES: Int = 12
        private const val TAG_BITS: Int = 128
        private const val TAG_BYTES: Int = TAG_BITS / Byte.SIZE_BITS
    }
}
