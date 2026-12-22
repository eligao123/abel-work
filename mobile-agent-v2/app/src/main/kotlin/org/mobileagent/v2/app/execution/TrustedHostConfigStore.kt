package org.mobileagent.v2.app.execution

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileNotFoundException
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class TrustedHostStoreStatus {
    UNCONFIGURED,
    READY,
    UNAVAILABLE,
}

data class TrustedHostEntry(
    val host: ApprovedHostConfig,
    val allowedTemplateIds: Set<String> = emptySet(),
) {
    override fun toString(): String =
        "TrustedHostEntry(hostId=${host.hostId}, port=${host.port}, configVersion=${host.configVersion}, " +
            "workspaces=${host.workspaces.size}, allowedTemplates=${allowedTemplateIds.size})"
}

data class TrustedHostStoreSnapshot(
    val status: TrustedHostStoreStatus,
    val entries: Map<String, TrustedHostEntry> = emptyMap(),
    val storeRevision: Long = 0L,
) {
    val hosts: Map<String, ApprovedHostConfig>
        get() = if (status == TrustedHostStoreStatus.READY) entries.mapValues { it.value.host } else emptyMap()

    override fun toString(): String =
        "TrustedHostStoreSnapshot(status=$status, entryCount=${entries.size}, storeRevision=$storeRevision)"
}

interface TrustedHostStorage {
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
    fun delete()
}

interface TrustedHostCrypto {
    fun encrypt(alias: String, plaintext: ByteArray, aad: ByteArray): ByteArray
    fun decrypt(alias: String, ciphertext: ByteArray, aad: ByteArray): ByteArray
    fun deleteKey(alias: String)
}

/**
 * Encrypted, no-backup storage for reviewed remote execution host configurations.
 *
 * Fail-closed semantics:
 * - Missing config file -> [TrustedHostStoreStatus.UNCONFIGURED] with empty hosts (denies all remote execution).
 * - Corrupted file, tampered ciphertext/AAD, truncated payload, wrong/missing key, or unknown schema ->
 *   [TrustedHostStoreStatus.UNAVAILABLE] with empty hosts (never falls back to default or auto-allow).
 * - Reads never auto-create missing Keystore keys.
 */
class TrustedHostConfigStore internal constructor(
    private val storage: TrustedHostStorage,
    private val crypto: TrustedHostCrypto,
    private val onHostsChanged: () -> Unit = {},
) {
    constructor(context: Context, onHostsChanged: () -> Unit = {}) : this(
        AndroidTrustedHostStorage(AtomicFile(context.noBackupFilesDir.resolve(CONFIG_FILE))),
        AndroidTrustedHostCrypto(),
        onHostsChanged,
    )

    private val lock: Any = Any()
    private val listeners: CopyOnWriteArrayList<() -> Unit> = CopyOnWriteArrayList()
    private var loaded: Boolean = false
    private var cachedSnapshot: TrustedHostStoreSnapshot = TrustedHostStoreSnapshot(TrustedHostStoreStatus.UNCONFIGURED)

    fun loadSnapshot(): TrustedHostStoreSnapshot = synchronized(lock) {
        if (!loaded) {
            cachedSnapshot = readLocked()
            loaded = true
        }
        cachedSnapshot
    }

    fun currentHosts(): Map<String, ApprovedHostConfig> = loadSnapshot().hosts

    fun currentEntries(): Map<String, TrustedHostEntry> =
        loadSnapshot().let { if (it.status == TrustedHostStoreStatus.READY) it.entries else emptyMap() }

    fun observeChanges(listener: () -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    fun upsertHost(entry: TrustedHostEntry): Boolean = synchronized(lock) {
        val current = ensureLoadedLocked()
        if (current.status == TrustedHostStoreStatus.UNAVAILABLE) return@synchronized false
        if (!isValidEntry(entry)) return@synchronized false
        val previousVersion = current.entries[entry.host.hostId]?.host?.configVersion ?: 0L
        val maxExistingVersion = current.entries.values.maxOfOrNull { it.host.configVersion } ?: 0L
        val nextVersion = maxOf(entry.host.configVersion, previousVersion + 1L, maxExistingVersion + 1L)
        val normalized = entry.copy(host = entry.host.copy(configVersion = nextVersion))
        val nextEntries = current.entries + (normalized.host.hostId to normalized)
        val nextRevision = current.storeRevision + 1L
        persistLocked(nextEntries, nextRevision)
    }

    fun removeHost(hostId: String): Boolean = synchronized(lock) {
        val current = ensureLoadedLocked()
        if (current.status != TrustedHostStoreStatus.READY) return@synchronized false
        if (hostId !in current.entries) return@synchronized false
        val nextEntries = current.entries - hostId
        val nextRevision = current.storeRevision + 1L
        persistLocked(nextEntries, nextRevision)
    }

    fun replaceAll(entries: List<TrustedHostEntry>): Boolean = synchronized(lock) {
        val current = ensureLoadedLocked()
        if (current.status == TrustedHostStoreStatus.UNAVAILABLE) return@synchronized false
        if (entries.any { !isValidEntry(it) }) return@synchronized false
        if (entries.map { it.host.hostId }.distinct().size != entries.size) return@synchronized false
        var floorVersion = current.entries.values.maxOfOrNull { it.host.configVersion } ?: 0L
        val normalized = entries.associate { entry ->
            val previousVersion = current.entries[entry.host.hostId]?.host?.configVersion ?: 0L
            val nextVersion = maxOf(entry.host.configVersion, previousVersion + 1L, floorVersion + 1L)
            floorVersion = nextVersion
            entry.host.hostId to entry.copy(host = entry.host.copy(configVersion = nextVersion))
        }
        val nextRevision = current.storeRevision + 1L
        persistLocked(normalized, nextRevision)
    }

    fun clear(): Boolean = synchronized(lock) {
        safelyNotifyAll()
        return@synchronized try {
            storage.delete()
            runCatching { crypto.deleteKey(KEY_ALIAS) }
            val nextRevision = cachedSnapshot.storeRevision + 1L
            cachedSnapshot = TrustedHostStoreSnapshot(TrustedHostStoreStatus.UNCONFIGURED, emptyMap(), nextRevision)
            loaded = true
            true
        } catch (_: Exception) {
            cachedSnapshot = TrustedHostStoreSnapshot(TrustedHostStoreStatus.UNAVAILABLE, emptyMap(), cachedSnapshot.storeRevision)
            loaded = true
            false
        }
    }

    private fun ensureLoadedLocked(): TrustedHostStoreSnapshot {
        if (!loaded) {
            cachedSnapshot = readLocked()
            loaded = true
        }
        return cachedSnapshot
    }

    private fun persistLocked(entries: Map<String, TrustedHostEntry>, nextRevision: Long): Boolean {
        val previous = runCatching { storage.read() }.getOrNull()
        var plaintext: ByteArray? = null
        return try {
            plaintext = encodePayload(entries, nextRevision)
            val sealed = crypto.encrypt(KEY_ALIAS, plaintext, AAD_BYTES)
            try {
                storage.write(sealed)
            } finally {
                sealed.fill(0)
            }
            val verified = readLocked()
            if (verified.status != TrustedHostStoreStatus.READY ||
                verified.storeRevision != nextRevision ||
                verified.entries != entries
            ) {
                restorePrevious(previous)
                return false
            }
            cachedSnapshot = verified
            loaded = true
            safelyNotifyAll()
            true
        } catch (_: Exception) {
            restorePrevious(previous)
            false
        } finally {
            plaintext?.fill(0)
            previous?.fill(0)
        }
    }

    private fun readLocked(): TrustedHostStoreSnapshot {
        val sealed = try {
            storage.read()
        } catch (_: Exception) {
            return TrustedHostStoreSnapshot(TrustedHostStoreStatus.UNAVAILABLE)
        } ?: return TrustedHostStoreSnapshot(TrustedHostStoreStatus.UNCONFIGURED)

        if (sealed.size !in MIN_SEALED_BYTES..MAX_SEALED_BYTES) {
            sealed.fill(0)
            return TrustedHostStoreSnapshot(TrustedHostStoreStatus.UNAVAILABLE)
        }

        var plaintext: ByteArray? = null
        return try {
            plaintext = crypto.decrypt(KEY_ALIAS, sealed, AAD_BYTES)
            decodePayload(plaintext)
        } catch (_: Exception) {
            TrustedHostStoreSnapshot(TrustedHostStoreStatus.UNAVAILABLE)
        } finally {
            sealed.fill(0)
            plaintext?.fill(0)
        }
    }

    private fun restorePrevious(previous: ByteArray?) {
        runCatching {
            if (previous == null) storage.delete() else storage.write(previous)
        }
    }

    private fun safelyNotifyAll() {
        runCatching(onHostsChanged)
        listeners.forEach { listener -> runCatching(listener) }
    }

    internal fun encodePayload(entries: Map<String, TrustedHostEntry>, storeRevision: Long): ByteArray {
        val sorted = entries.values.sortedBy { it.host.hostId }
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(SCHEMA_VERSION)
            out.writeLong(storeRevision)
            out.writeInt(sorted.size)
            for (entry in sorted) {
                val host = entry.host
                out.writeUtf8Field(host.hostId)
                out.writeUtf8Field(host.endpoint)
                out.writeInt(host.port)
                out.writeUtf8Field(host.account)
                out.writeUtf8Field(host.hostKeyPin)
                out.writeLong(host.configVersion)
                out.writeLong(host.maxTimeoutSeconds)
                out.writeUtf8Field(host.sshKeyPath)
                out.writeInt(host.workspaces.size)
                for (ws in host.workspaces) {
                    out.writeUtf8Field(ws.workspaceId)
                    out.writeUtf8Field(ws.root)
                }
                val templates = entry.allowedTemplateIds.sorted()
                out.writeInt(templates.size)
                for (tpl in templates) {
                    out.writeUtf8Field(tpl)
                }
            }
        }
        return buffer.toByteArray()
    }

    internal fun decodePayload(plaintext: ByteArray): TrustedHostStoreSnapshot {
        DataInputStream(ByteArrayInputStream(plaintext)).use { input ->
            require(input.readInt() == MAGIC) { "invalid payload magic" }
            val schemaVersion = input.readInt()
            require(schemaVersion == SCHEMA_VERSION) { "unsupported schema" }
            val storeRevision = input.readLong()
            require(storeRevision >= 0L) { "invalid store revision" }
            val hostCount = input.readInt()
            require(hostCount in 0..MAX_HOSTS) { "invalid host count" }
            val entries = linkedMapOf<String, TrustedHostEntry>()
            repeat(hostCount) {
                val hostId = input.readUtf8Field()
                val endpoint = input.readUtf8Field()
                val port = input.readInt()
                val account = input.readUtf8Field()
                val hostKeyPin = input.readUtf8Field()
                val configVersion = input.readLong()
                val maxTimeoutSeconds = input.readLong()
                val sshKeyPath = input.readUtf8Field()
                val workspaceCount = input.readInt()
                require(workspaceCount in 0..MAX_WORKSPACES_PER_HOST) { "invalid workspace count" }
                val workspaces = ArrayList<WorkspaceRoot>(workspaceCount)
                repeat(workspaceCount) {
                    workspaces += WorkspaceRoot(input.readUtf8Field(), input.readUtf8Field())
                }
                val templateCount = input.readInt()
                require(templateCount in 0..MAX_TEMPLATES_PER_HOST) { "invalid template count" }
                val allowedTemplates = linkedSetOf<String>()
                repeat(templateCount) {
                    allowedTemplates += input.readUtf8Field()
                }
                val host = ApprovedHostConfig(
                    hostId = hostId,
                    endpoint = endpoint,
                    port = port,
                    account = account,
                    hostKeyPin = hostKeyPin,
                    workspaces = workspaces,
                    configVersion = configVersion,
                    maxTimeoutSeconds = maxTimeoutSeconds,
                    sshKeyPath = sshKeyPath,
                )
                val entry = TrustedHostEntry(host = host, allowedTemplateIds = allowedTemplates)
                require(isValidEntry(entry)) { "invalid host entry" }
                require(host.hostId !in entries) { "duplicate host id" }
                entries[host.hostId] = entry
            }
            require(input.available() == 0) { "trailing payload bytes" }
            return TrustedHostStoreSnapshot(TrustedHostStoreStatus.READY, entries, storeRevision)
        }
    }

    private fun DataOutputStream.writeUtf8Field(value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= MAX_FIELD_BYTES) { "field too large" }
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.readUtf8Field(): String {
        val length = readInt()
        require(length in 0..MAX_FIELD_BYTES && length <= available()) { "invalid field length" }
        val bytes = ByteArray(length)
        readFully(bytes)
        return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    }

    private fun isValidEntry(entry: TrustedHostEntry): Boolean {
        val host = entry.host
        if (host.hostId.isBlank() || host.hostId.length > 64) return false
        if (host.endpoint.isBlank() || host.account.isBlank() || host.hostKeyPin.isBlank()) return false
        if (host.port !in 1..65535) return false
        if (host.configVersion <= 0L || host.maxTimeoutSeconds <= 0L) return false
        if (host.sshKeyPath.isBlank() || !host.sshKeyPath.startsWith("/")) return false
        if (host.workspaces.any { it.workspaceId.isBlank() || !it.root.startsWith("/") }) return false
        if (entry.allowedTemplateIds.any { it.isBlank() }) return false
        return true
    }

    private class AndroidTrustedHostStorage(private val file: AtomicFile) : TrustedHostStorage {
        override fun read(): ByteArray? = try {
            file.readFully()
        } catch (missing: FileNotFoundException) {
            if (file.baseFile.exists()) throw missing
            null
        }

        override fun write(bytes: ByteArray) {
            val stream = file.startWrite()
            try {
                stream.write(bytes)
                file.finishWrite(stream)
            } catch (error: Throwable) {
                file.failWrite(stream)
                throw error
            }
        }

        override fun delete() = file.delete()
    }

    private class AndroidTrustedHostCrypto : TrustedHostCrypto {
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
            require(ciphertext.size > IV_BYTES + TAG_BYTES) { "truncated ciphertext" }
            val iv = ciphertext.copyOfRange(0, IV_BYTES)
            val encrypted = ciphertext.copyOfRange(IV_BYTES, ciphertext.size)
            return try {
                Cipher.getInstance(TRANSFORMATION).run {
                    init(Cipher.DECRYPT_MODE, key(alias, create = false), GCMParameterSpec(TAG_BITS, iv))
                    updateAAD(aad)
                    doFinal(encrypted)
                }
            } finally {
                iv.fill(0)
                encrypted.fill(0)
            }
        }

        override fun deleteKey(alias: String) {
            val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (store.containsAlias(alias)) store.deleteEntry(alias)
        }

        private fun key(alias: String, create: Boolean): SecretKey {
            val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            (store.getKey(alias, null) as? SecretKey)?.let { return it }
            check(create) { "trusted host key missing" }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
                init(
                    KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .setRandomizedEncryptionRequired(true)
                        .build()
                )
                generateKey()
            }
        }
    }

    companion object {
        const val CONFIG_FILE: String = "execution-trusted-hosts.enc"
        const val KEY_ALIAS: String = "mars.execution.trusted_hosts.v1"
        const val SCHEMA_VERSION: Int = 1
        internal const val MAGIC: Int = 0x4D544853
        private const val MAX_HOSTS: Int = 64
        private const val MAX_WORKSPACES_PER_HOST: Int = 32
        private const val MAX_TEMPLATES_PER_HOST: Int = 64
        private const val MAX_FIELD_BYTES: Int = 8_192
        private const val AAD_STRING: String = "mars:execution-trusted-hosts:schema=1"
        private val AAD_BYTES: ByteArray = AAD_STRING.toByteArray(StandardCharsets.US_ASCII)
        private const val ANDROID_KEYSTORE: String = "AndroidKeyStore"
        private const val TRANSFORMATION: String = "AES/GCM/NoPadding"
        private const val IV_BYTES: Int = 12
        private const val TAG_BITS: Int = 128
        private const val TAG_BYTES: Int = TAG_BITS / Byte.SIZE_BITS
        private const val MIN_SEALED_BYTES: Int = IV_BYTES + TAG_BYTES + 1
        private const val MAX_SEALED_BYTES: Int = 262_144
    }
}
