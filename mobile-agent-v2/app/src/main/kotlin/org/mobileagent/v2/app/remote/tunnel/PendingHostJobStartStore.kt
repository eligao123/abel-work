package org.mobileagent.v2.app.remote.tunnel

import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** One uncertain gated start awaiting read-only reconciliation. Never stores tokens, argv or logs. */
internal data class PendingHostJobStart(
    val clientJobKey: String,
    val hostNodeId: String,
    val label: String? = null,
    val submittedAtMs: Long,
)

/**
 * Lightweight durable marker for a start whose acknowledgement was lost. Uses the same atomic
 * temp-file + fsync + rename discipline as [ActiveHostJobStore].
 */
internal class PendingHostJobStartStore(private val file: File? = null) {
    private val lock = Any()
    private var pendingByHost: Map<String, Map<String, PendingHostJobStart>> = emptyMap()

    init {
        synchronized(lock) {
            pendingByHost = loadFromDisk()
        }
    }

    val persistenceFile: File? get() = file

    /** Head of the per-host queue; retained for single-item callers. */
    fun findByHost(hostNodeId: String): PendingHostJobStart? = synchronized(lock) {
        findAllLocked(hostNodeId.trim()).firstOrNull()
    }

    fun findAllByHost(hostNodeId: String): List<PendingHostJobStart> = synchronized(lock) {
        findAllLocked(hostNodeId.trim())
    }

    fun findByClientJobKey(hostNodeId: String, clientJobKey: String): PendingHostJobStart? = synchronized(lock) {
        pendingByHost[hostNodeId.trim()]?.get(clientJobKey.trim())
    }

    fun listAll(): List<PendingHostJobStart> = synchronized(lock) {
        pendingByHost.values.asSequence()
            .flatMap { it.values.asSequence() }
            .sortedWith(PENDING_ORDER)
            .toList()
    }

    fun save(pending: PendingHostJobStart): PendingHostJobStart = synchronized(lock) {
        val normalized = normalize(pending)
        val next = LinkedHashMap<String, Map<String, PendingHostJobStart>>()
        for ((host, entries) in pendingByHost) next[host] = entries
        val hostEntries = LinkedHashMap(next[normalized.hostNodeId].orEmpty())
        hostEntries[normalized.clientJobKey] = normalized
        next[normalized.hostNodeId] = hostEntries
        commit(next)
        normalized
    }

    /** Clears every pending entry for one host; retained for legacy single-slot callers. */
    fun clear(hostNodeId: String): Boolean = synchronized(lock) {
        val host = hostNodeId.trim()
        if (host.isEmpty() || !pendingByHost.containsKey(host)) return false
        val next = LinkedHashMap(pendingByHost)
        next.remove(host)
        commit(next)
        true
    }

    /** Clears one pending entry by composite key without touching sibling entries for the host. */
    fun clear(hostNodeId: String, clientJobKey: String): Boolean = synchronized(lock) {
        val host = hostNodeId.trim()
        val key = clientJobKey.trim()
        if (host.isEmpty() || key.isEmpty()) return false
        val existing = pendingByHost[host] ?: return false
        if (!existing.containsKey(key)) return false
        val next = LinkedHashMap(pendingByHost)
        val hostEntries = LinkedHashMap(existing)
        hostEntries.remove(key)
        if (hostEntries.isEmpty()) next.remove(host) else next[host] = hostEntries
        commit(next)
        true
    }

    fun clearAll() {
        synchronized(lock) {
            if (pendingByHost.isEmpty()) return
            commit(emptyMap())
        }
    }

    private fun findAllLocked(host: String): List<PendingHostJobStart> {
        if (host.isEmpty()) return emptyList()
        return pendingByHost[host]?.values?.sortedWith(PENDING_ORDER).orEmpty()
    }

    private fun normalize(input: PendingHostJobStart): PendingHostJobStart {
        val key = input.clientJobKey.trim()
        val host = input.hostNodeId.trim()
        if (key.isEmpty() || host.isEmpty() || input.submittedAtMs < 0L) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "待恢复任务记录字段无效")
        }
        val label = input.label
            ?.map { ch -> if (ch.isISOControl()) ' ' else ch }
            ?.joinToString("")
            ?.trim()
            ?.take(64)
            ?.takeIf { it.isNotEmpty() }
        return PendingHostJobStart(
            clientJobKey = key,
            hostNodeId = host,
            label = label,
            submittedAtMs = input.submittedAtMs,
        )
    }

    private fun commit(next: Map<String, Map<String, PendingHostJobStart>>) {
        if (file != null) persist(file, next.values.flatMap { it.values })
        pendingByHost = next
    }

    private fun loadFromDisk(): Map<String, Map<String, PendingHostJobStart>> {
        val source = file ?: return emptyMap()
        if (!source.exists()) return emptyMap()
        val raw = try {
            source.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "待恢复任务记录读取失败", e)
        }
        return decodeSnapshot(raw)
    }

    private fun persist(target: File, snapshot: Collection<PendingHostJobStart>) {
        val directory = target.absoluteFile.parentFile
            ?: throw AbelTunnelException(AbelTunnelErrors.JOB_INTERNAL_ERROR, "待恢复任务记录路径无效")
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw AbelTunnelException(AbelTunnelErrors.JOB_INTERNAL_ERROR, "待恢复任务记录目录不可写")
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
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            temp = null
        } catch (e: Exception) {
            if (e is AbelTunnelException) throw e
            throw AbelTunnelException(AbelTunnelErrors.JOB_INTERNAL_ERROR, "待恢复任务记录保存失败", e)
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

    private fun encodeSnapshot(snapshot: Collection<PendingHostJobStart>): String {
        val pending = snapshot.sortedWith(PENDING_ORDER).map { item ->
            linkedMapOf<String, Any?>(
                "client_job_key" to item.clientJobKey,
                "host_node_id" to item.hostNodeId,
                "label" to item.label,
                "submitted_at_ms" to item.submittedAtMs,
            )
        }
        return StrictJsonCodec.encode(
            linkedMapOf(
                "schema" to SCHEMA,
                "pending" to pending,
            ),
        )
    }

    private fun decodeSnapshot(raw: String): Map<String, Map<String, PendingHostJobStart>> = try {
        val root = JSON_CODEC.parseObject(raw)
        val schema = root["schema"] as? String
        if (schema != SCHEMA && schema != LEGACY_SCHEMA) throw IllegalArgumentException("invalid pending header")
        rejectForbiddenFields(root)
        val rawPendingValue = root["pending"] ?: throw IllegalArgumentException("missing pending")
        val rawPending: List<*> = when (rawPendingValue) {
            is List<*> -> rawPendingValue
            is Map<*, *> -> listOf(rawPendingValue)
            else -> throw IllegalArgumentException("invalid pending list")
        }
        val loaded = LinkedHashMap<String, LinkedHashMap<String, PendingHostJobStart>>()
        val legacyHosts = HashSet<String>()
        for (entry in rawPending) {
            val fields = entry as? Map<*, *> ?: throw IllegalArgumentException("invalid pending item")
            @Suppress("UNCHECKED_CAST")
            val obj = fields as Map<String, Any?>
            rejectForbiddenFields(obj)
            val key = storeText(obj, "client_job_key")
            val host = storeText(obj, "host_node_id")
            val submittedAtMs = (obj["submitted_at_ms"] as? JsonNumber)?.asLongOrNull()
                ?: throw IllegalArgumentException("invalid submitted_at_ms")
            if (submittedAtMs < 0L) throw IllegalArgumentException("invalid submitted_at_ms")
            val item = normalize(
                PendingHostJobStart(
                    clientJobKey = key,
                    hostNodeId = host,
                    label = storeNullableText(obj, "label"),
                    submittedAtMs = submittedAtMs,
                ),
            )
            if (schema == LEGACY_SCHEMA && !legacyHosts.add(item.hostNodeId)) {
                throw IllegalArgumentException("duplicate host")
            }
            val hostEntries = loaded.getOrPut(item.hostNodeId) { LinkedHashMap() }
            if (hostEntries.containsKey(item.clientJobKey)) {
                throw IllegalArgumentException("duplicate client job key")
            }
            hostEntries[item.clientJobKey] = item
        }
        loaded
    } catch (e: AbelTunnelException) {
        throw e
    } catch (e: Exception) {
        throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "待恢复任务记录损坏", e)
    }

    private fun rejectForbiddenFields(obj: Map<String, Any?>) {
        if (FORBIDDEN_FIELDS.any { it in obj }) {
            throw IllegalArgumentException("unexpected volatile field")
        }
    }

    private fun storeText(obj: Map<String, Any?>, key: String): String =
        (obj[key] as? String)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("invalid $key")

    private fun storeNullableText(obj: Map<String, Any?>, key: String): String? {
        if (!obj.containsKey(key) || obj[key] == null) return null
        return obj[key] as? String ?: throw IllegalArgumentException("invalid $key")
    }

    companion object {
        const val FILE_NAME = "pending_host_job_start.json"
        const val SCHEMA = "abel-tunnel.pending-host-job-start.v2"
        private const val LEGACY_SCHEMA = "abel-tunnel.pending-host-job-start.v1"
        private val PENDING_ORDER = compareBy<PendingHostJobStart>(
            { it.submittedAtMs },
            { it.hostNodeId },
            { it.clientJobKey },
        )
        private val FORBIDDEN_FIELDS = setOf(
            "preview_token",
            "args_sha256",
            "argv",
            "chunk",
            "output",
            "log",
        )
        private val JSON_CODEC = StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true)

        fun inDirectory(directory: File): PendingHostJobStartStore =
            PendingHostJobStartStore(File(directory, FILE_NAME))
    }
}
