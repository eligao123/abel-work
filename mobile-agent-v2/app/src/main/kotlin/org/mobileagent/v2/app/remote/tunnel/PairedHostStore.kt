package org.mobileagent.v2.app.remote.tunnel

import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal data class PairedHostRecord(
    val hostNodeId: String,
    val displayLabel: String,
    val fingerprint: String,
    val pairedAtEpochMs: Long,
    val capabilities: HostCapabilities,
    val revoked: Boolean = false,
    val addr: String? = null,
    val relayHint: String? = null,
) {
    fun redactedSummary(): String {
        val state = if (revoked) "已撤销" else "已授权"
        return "主机 ${hostNodeId.take(8)}… · ${displayLabel.take(24)} · 校验码 $fingerprint · $state"
    }
}

/**
 * Local paired-host roster. Records never contain a pairing token or private key material; the
 * backing file is replaced atomically via a same-directory temporary file and rename.
 */
internal class PairedHostStore(private val file: File? = null) {
    private val lock = Any()
    private var records: Map<String, PairedHostRecord> = emptyMap()

    init {
        synchronized(lock) {
            records = loadFromDisk()
        }
    }

    val persistenceFile: File? get() = file

    fun listAll(): List<PairedHostRecord> = synchronized(lock) { records.values.toList() }

    fun listAuthorized(): List<PairedHostRecord> = synchronized(lock) {
        records.values.filter { !it.revoked }
    }

    fun find(hostNodeId: String): PairedHostRecord? = synchronized(lock) { records[hostNodeId] }

    fun isAuthorized(hostNodeId: String): Boolean = synchronized(lock) {
        records[hostNodeId]?.let { !it.revoked } == true
    }

    fun authorizedCount(): Int = synchronized(lock) { records.values.count { !it.revoked } }

    fun recordPairing(
        ticket: AbelPairingTicket,
        result: AbelPairingResult,
        displayLabel: String,
        pairedAtEpochMs: Long,
    ): PairedHostRecord {
        if (!result.ok) {
            throw AbelTunnelException(AbelTunnelErrors.PAIR_CODE_INVALID, "配对尚未成功")
        }
        val hostNodeId = result.hostNodeId
        val capabilities = result.hostCapabilities
        if (hostNodeId.isNullOrBlank() || hostNodeId != ticket.hostNodeId ||
            result.clientNodeId.isNullOrBlank() || capabilities == null
        ) {
            throw AbelTunnelException(AbelTunnelErrors.PAIR_CODE_INVALID, "配对响应与票据不匹配")
        }
        return recordPairedHost(
            hostNodeId = hostNodeId,
            displayLabel = displayLabel,
            fingerprint = ticket.fingerprint,
            pairedAtEpochMs = pairedAtEpochMs,
            capabilities = capabilities,
            addr = ticket.addr,
            relayHint = ticket.relayHint,
        )
    }

    fun recordPairedHost(
        hostNodeId: String,
        displayLabel: String,
        fingerprint: String,
        pairedAtEpochMs: Long,
        capabilities: HostCapabilities,
        addr: String? = null,
        relayHint: String? = null,
    ): PairedHostRecord = synchronized(lock) {
        if (hostNodeId.isBlank()) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "主机标识不能为空")
        }
        if (!AbelTunnelProtocol.FINGERPRINT_REGEX.matches(fingerprint)) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "主机校验码无效")
        }
        if (pairedAtEpochMs < 0L) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "配对时间无效")
        }
        val label = displayLabel.trim().take(MAX_LABEL_CHARS).ifBlank { "已配对主机" }
        val record = PairedHostRecord(
            hostNodeId = hostNodeId,
            displayLabel = label,
            fingerprint = fingerprint,
            pairedAtEpochMs = pairedAtEpochMs,
            capabilities = capabilities,
            revoked = false,
            addr = sanitizeConnectHint(addr),
            relayHint = sanitizeConnectHint(relayHint),
        )
        val next = LinkedHashMap(records)
        next[hostNodeId] = record
        commit(next)
        record
    }

    /** Idempotent revocation: repeated calls for the same known host leave the state revoked. */
    fun revoke(hostNodeId: String): Boolean = synchronized(lock) {
        if (hostNodeId.isBlank()) return false
        val existing = records[hostNodeId] ?: return false
        if (existing.revoked) return true
        val next = LinkedHashMap(records)
        next[hostNodeId] = existing.copy(revoked = true)
        commit(next)
        true
    }

    /** Revokes every currently authorized host and returns how many records changed state. */
    fun revokeAll(): Int = synchronized(lock) {
        val changed = records.values.count { !it.revoked }
        if (changed == 0) return 0
        val next = LinkedHashMap<String, PairedHostRecord>()
        for ((id, record) in records) next[id] = record.copy(revoked = true)
        commit(next)
        changed
    }

    private fun commit(next: Map<String, PairedHostRecord>) {
        if (file != null) persist(file, next)
        records = next
    }

    private fun loadFromDisk(): Map<String, PairedHostRecord> {
        val source = file ?: return emptyMap()
        if (!source.exists()) return emptyMap()
        val raw = try {
            source.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "已配对主机记录读取失败", e)
        }
        return decodeSnapshot(raw)
    }

    private fun persist(target: File, snapshot: Map<String, PairedHostRecord>) {
        val directory = target.absoluteFile.parentFile
            ?: throw AbelTunnelException(AbelTunnelErrors.PAIR_PERSIST_FAILED, "已配对主机记录路径无效")
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw AbelTunnelException(AbelTunnelErrors.PAIR_PERSIST_FAILED, "已配对主机记录目录不可写")
        }
        val json = encodeSnapshot(snapshot)
        var temp: File? = null
        try {
            temp = File.createTempFile("${target.name}.", ".tmp", directory)
            FileOutputStream(temp).use { output ->
                output.write(json.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            temp = null
        } catch (e: Exception) {
            if (e is AbelTunnelException) throw e
            throw AbelTunnelException(AbelTunnelErrors.PAIR_PERSIST_FAILED, "已配对主机记录保存失败", e)
        } finally {
            temp?.let { leftover ->
                if (leftover.exists()) {
                    try {
                        leftover.delete()
                    } catch (_: IOException) {
                        // Best effort cleanup of an unpublished temp file.
                    }
                }
            }
        }
    }

    private fun encodeSnapshot(snapshot: Map<String, PairedHostRecord>): String {
        val hosts = snapshot.values.map { record ->
            linkedMapOf<String, Any?>(
                "host_node_id" to record.hostNodeId,
                "display_label" to record.displayLabel,
                "fingerprint" to record.fingerprint,
                "paired_at_epoch_ms" to record.pairedAtEpochMs,
                "capabilities" to record.capabilities.toJsonObject(),
                "revoked" to record.revoked,
                "addr" to record.addr,
                "relay_hint" to record.relayHint,
            )
        }
        return StrictJsonCodec.encode(
            linkedMapOf(
                "schema" to AbelTunnelProtocol.PAIRED_HOSTS_SCHEMA,
                "hosts" to hosts,
            ),
        )
    }

    private fun decodeSnapshot(raw: String): Map<String, PairedHostRecord> = try {
        val root = JSON_CODEC.parseObject(raw)
        if (root["schema"] != AbelTunnelProtocol.PAIRED_HOSTS_SCHEMA || "pair_token" in root) {
            throw IllegalArgumentException("invalid host roster header")
        }
        val rawHosts = root["hosts"] as? List<*> ?: throw IllegalArgumentException("missing hosts")
        val loaded = LinkedHashMap<String, PairedHostRecord>()
        for (item in rawHosts) {
            val fields = item as? Map<*, *> ?: throw IllegalArgumentException("invalid host item")
            @Suppress("UNCHECKED_CAST")
            val obj = fields as Map<String, Any?>
            if ("pair_token" in obj) throw IllegalArgumentException("unexpected credential field")
            val hostNodeId = storeText(obj, "host_node_id")
            val displayLabel = storeText(obj, "display_label")
            val fingerprint = storeText(obj, "fingerprint")
            if (!AbelTunnelProtocol.FINGERPRINT_REGEX.matches(fingerprint)) {
                throw IllegalArgumentException("invalid fingerprint")
            }
            val pairedAt = storeLong(obj, "paired_at_epoch_ms")
            if (pairedAt < 0L) throw IllegalArgumentException("invalid paired_at_epoch_ms")
            val capabilitiesObj = obj["capabilities"] as? Map<*, *>
                ?: throw IllegalArgumentException("missing capabilities")
            @Suppress("UNCHECKED_CAST")
            val capabilities = HostCapabilities.fromJsonObject(capabilitiesObj as Map<String, Any?>)
            val revoked = obj["revoked"] as? Boolean ?: throw IllegalArgumentException("invalid revoked")
            if (loaded.containsKey(hostNodeId)) throw IllegalArgumentException("duplicate host_node_id")
            loaded[hostNodeId] = PairedHostRecord(
                hostNodeId = hostNodeId,
                displayLabel = displayLabel,
                fingerprint = fingerprint,
                pairedAtEpochMs = pairedAt,
                capabilities = capabilities,
                revoked = revoked,
                addr = storeOptionalText(obj, "addr"),
                relayHint = storeOptionalText(obj, "relay_hint"),
            )
        }
        loaded
    } catch (e: AbelTunnelException) {
        throw e
    } catch (e: Exception) {
        throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "已配对主机记录损坏", e)
    }

    private fun storeText(obj: Map<String, Any?>, key: String): String =
        (obj[key] as? String)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("invalid $key")

    private fun storeLong(obj: Map<String, Any?>, key: String): Long =
        (obj[key] as? JsonNumber)?.asLongOrNull() ?: throw IllegalArgumentException("invalid $key")

    private fun storeOptionalText(obj: Map<String, Any?>, key: String): String? {
        if (!obj.containsKey(key) || obj[key] == null) return null
        val raw = obj[key] as? String ?: throw IllegalArgumentException("invalid $key")
        return raw.trim().take(MAX_CONNECT_HINT_CHARS).ifEmpty { null }
    }

    private fun sanitizeConnectHint(raw: String?): String? =
        raw?.trim()?.take(MAX_CONNECT_HINT_CHARS)?.ifEmpty { null }

    companion object {
        const val FILE_NAME = "paired_hosts.json"
        private const val MAX_LABEL_CHARS = 64
        private const val MAX_CONNECT_HINT_CHARS = 4_096
        private val JSON_CODEC = StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true)

        fun inDirectory(directory: File): PairedHostStore = PairedHostStore(File(directory, FILE_NAME))
    }
}
