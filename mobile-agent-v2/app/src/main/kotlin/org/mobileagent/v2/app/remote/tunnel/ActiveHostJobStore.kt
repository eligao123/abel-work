package org.mobileagent.v2.app.remote.tunnel

import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Local tracking metadata for one host job. Never contains argv, tokens, or log content. */
internal data class ActiveHostJobRecord(
    val jobId: String,
    val clientJobKey: String,
    val hostNodeId: String,
    val label: String? = null,
    val state: AbelJobState,
    val nextOffset: Long = 0L,
    val startedAtMs: Long,
    val updatedAtMs: Long,
    val endedAtMs: Long? = null,
    val exitCode: Int? = null,
    val terminationReason: String? = null,
    val logTruncated: Boolean = false,
) {
    val isTerminal: Boolean get() = state.isTerminal
}

/**
 * Durable ledger of active and recently finished host jobs. Records only the metadata needed to
 * resume tailing after the app process is killed; credentials, command lines, and log bodies are
 * never persisted. The snapshot file is replaced atomically via a same-directory temp file.
 */
internal class ActiveHostJobStore(private val file: File? = null) {
    private val lock = Any()
    private var records: Map<String, ActiveHostJobRecord> = emptyMap()

    init {
        synchronized(lock) {
            records = loadFromDisk()
        }
    }

    val persistenceFile: File? get() = file

    fun findByJobId(jobId: String): ActiveHostJobRecord? = synchronized(lock) {
        records[jobId.trim()]
    }

    fun findByClientJobKey(hostNodeId: String, clientJobKey: String): ActiveHostJobRecord? =
        synchronized(lock) {
            val host = hostNodeId.trim()
            val key = clientJobKey.trim()
            if (host.isEmpty() || key.isEmpty()) return null
            records.values
                .filter { it.hostNodeId == host && it.clientJobKey == key }
                .maxByOrNull { it.updatedAtMs }
        }

    fun findByClientJobKey(clientJobKey: String): ActiveHostJobRecord? = synchronized(lock) {
        val key = clientJobKey.trim()
        if (key.isEmpty()) return null
        records.values
            .filter { it.clientJobKey == key }
            .maxByOrNull { it.updatedAtMs }
    }

    fun listAll(): List<ActiveHostJobRecord> = synchronized(lock) {
        records.values.sortedByDescending { it.startedAtMs }
    }

    fun listActive(hostNodeId: String): List<ActiveHostJobRecord> = synchronized(lock) {
        val host = hostNodeId.trim()
        records.values
            .filter { it.hostNodeId == host && !it.state.isTerminal }
            .sortedByDescending { it.startedAtMs }
    }

    fun listRecent(hostNodeId: String, limit: Int = 20): List<ActiveHostJobRecord> = synchronized(lock) {
        val host = hostNodeId.trim()
        val bounded = limit.coerceIn(1, MAX_RECENT_LIMIT)
        records.values
            .filter { it.hostNodeId == host }
            .sortedWith(
                compareByDescending<ActiveHostJobRecord> { it.startedAtMs }
                    .thenByDescending { it.updatedAtMs },
            )
            .take(bounded)
    }

    fun listForHost(hostNodeId: String, limit: Int = 20): List<ActiveHostJobRecord> =
        listRecent(hostNodeId, limit)

    /**
     * Inserts or merges a record. Terminal state never regresses to an active state, [nextOffset]
     * only moves forward, and log truncation is sticky once observed.
     */
    fun upsert(record: ActiveHostJobRecord): ActiveHostJobRecord = synchronized(lock) {
        upsertLocked(record)
    }

    /** Atomically advances the saved read cursor; a smaller offset is ignored. */
    fun advanceOffset(
        jobId: String,
        nextOffset: Long,
        state: AbelJobState? = null,
        logTruncated: Boolean? = null,
        updatedAtMs: Long? = null,
        endedAtMs: Long? = null,
        exitCode: Int? = null,
        terminationReason: String? = null,
    ): ActiveHostJobRecord? = synchronized(lock) {
        val existing = records[jobId.trim()] ?: return null
        val candidate = existing.copy(
            state = state ?: existing.state,
            nextOffset = maxOf(existing.nextOffset, nextOffset.coerceAtLeast(0L)),
            updatedAtMs = updatedAtMs?.let { maxOf(existing.updatedAtMs, it) } ?: existing.updatedAtMs,
            endedAtMs = endedAtMs ?: existing.endedAtMs,
            exitCode = exitCode ?: existing.exitCode,
            terminationReason = terminationReason ?: existing.terminationReason,
            logTruncated = existing.logTruncated || logTruncated == true,
        )
        upsertLocked(candidate)
    }

    private fun upsertLocked(input: ActiveHostJobRecord): ActiveHostJobRecord {
        val normalized = normalize(input)
        val existing = records[normalized.jobId]
        val merged = merge(existing, normalized)
        if (existing != null && merged == existing) return existing
        val next = LinkedHashMap(records)
        next[merged.jobId] = merged
        commit(next)
        return merged
    }

    private fun merge(
        existing: ActiveHostJobRecord?,
        incoming: ActiveHostJobRecord,
    ): ActiveHostJobRecord {
        if (existing == null) {
            return incoming.copy(
                nextOffset = incoming.nextOffset.coerceAtLeast(0L),
                endedAtMs = if (incoming.state.isTerminal) incoming.endedAtMs else null,
                exitCode = if (incoming.state.isTerminal) incoming.exitCode else null,
                terminationReason = if (incoming.state.isTerminal) incoming.terminationReason else null,
            )
        }
        val keepExistingTerminal = existing.state.isTerminal && !incoming.state.isTerminal
        val mergedState = if (keepExistingTerminal) existing.state else incoming.state
        val mergedEndedAtMs = when {
            !mergedState.isTerminal -> null
            keepExistingTerminal -> existing.endedAtMs
            else -> incoming.endedAtMs ?: existing.endedAtMs
        }
        val mergedExitCode = when {
            !mergedState.isTerminal -> null
            keepExistingTerminal -> existing.exitCode
            else -> incoming.exitCode ?: existing.exitCode
        }
        val mergedTerminationReason = when {
            !mergedState.isTerminal -> null
            keepExistingTerminal -> existing.terminationReason
            else -> incoming.terminationReason ?: existing.terminationReason
        }
        return incoming.copy(
            label = incoming.label ?: existing.label,
            state = mergedState,
            nextOffset = maxOf(existing.nextOffset, incoming.nextOffset.coerceAtLeast(0L)),
            startedAtMs = maxOf(existing.startedAtMs, incoming.startedAtMs),
            updatedAtMs = maxOf(existing.updatedAtMs, incoming.updatedAtMs),
            endedAtMs = mergedEndedAtMs,
            exitCode = mergedExitCode,
            terminationReason = mergedTerminationReason,
            logTruncated = existing.logTruncated || incoming.logTruncated,
        )
    }

    private fun normalize(input: ActiveHostJobRecord): ActiveHostJobRecord {
        val jobId = input.jobId.trim()
        val clientJobKey = input.clientJobKey.trim()
        val hostNodeId = input.hostNodeId.trim()
        if (jobId.isEmpty() || clientJobKey.isEmpty() || hostNodeId.isEmpty()) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "任务记录字段无效")
        }
        if (input.nextOffset < 0L || input.startedAtMs < 0L || input.updatedAtMs < 0L) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "任务记录时间或位置无效")
        }
        return input.copy(
            jobId = jobId,
            clientJobKey = clientJobKey,
            hostNodeId = hostNodeId,
            label = sanitizeLabel(input.label),
        )
    }

    private fun commit(next: Map<String, ActiveHostJobRecord>) {
        if (file != null) persist(file, next)
        records = next
    }

    private fun loadFromDisk(): Map<String, ActiveHostJobRecord> {
        val source = file ?: return emptyMap()
        if (!source.exists()) return emptyMap()
        val raw = try {
            source.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "任务记录读取失败", e)
        }
        return decodeSnapshot(raw)
    }

    private fun persist(target: File, snapshot: Map<String, ActiveHostJobRecord>) {
        val directory = target.absoluteFile.parentFile
            ?: throw AbelTunnelException(AbelTunnelErrors.JOB_INTERNAL_ERROR, "任务记录路径无效")
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw AbelTunnelException(AbelTunnelErrors.JOB_INTERNAL_ERROR, "任务记录目录不可写")
        }
        val json = encodeSnapshot(snapshot.values)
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
            throw AbelTunnelException(AbelTunnelErrors.JOB_INTERNAL_ERROR, "任务记录保存失败", e)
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

    private fun encodeSnapshot(snapshot: Collection<ActiveHostJobRecord>): String {
        val jobs = snapshot.sortedBy { it.startedAtMs }.map { record ->
            linkedMapOf<String, Any?>(
                "job_id" to record.jobId,
                "client_job_key" to record.clientJobKey,
                "host_node_id" to record.hostNodeId,
                "label" to record.label,
                "state" to record.state.wire,
                "next_offset" to record.nextOffset,
                "started_at_ms" to record.startedAtMs,
                "updated_at_ms" to record.updatedAtMs,
                "ended_at_ms" to record.endedAtMs,
                "exit_code" to record.exitCode,
                "termination_reason" to record.terminationReason,
                "log_truncated" to record.logTruncated,
            )
        }
        return StrictJsonCodec.encode(
            linkedMapOf(
                "schema" to AbelTunnelProtocol.ACTIVE_HOST_JOBS_SCHEMA,
                "jobs" to jobs,
            ),
        )
    }

    private fun decodeSnapshot(raw: String): Map<String, ActiveHostJobRecord> = try {
        val root = JSON_CODEC.parseObject(raw)
        if (root["schema"] != AbelTunnelProtocol.ACTIVE_HOST_JOBS_SCHEMA) {
            throw IllegalArgumentException("invalid job ledger header")
        }
        rejectForbiddenFields(root)
        val rawJobs = root["jobs"] as? List<*> ?: throw IllegalArgumentException("missing jobs")
        val loaded = LinkedHashMap<String, ActiveHostJobRecord>()
        for (item in rawJobs) {
            val fields = item as? Map<*, *> ?: throw IllegalArgumentException("invalid job item")
            @Suppress("UNCHECKED_CAST")
            val obj = fields as Map<String, Any?>
            rejectForbiddenFields(obj)
            val jobId = storeText(obj, "job_id")
            val clientJobKey = storeText(obj, "client_job_key")
            val hostNodeId = storeText(obj, "host_node_id")
            val stateText = storeText(obj, "state")
            val state = AbelJobState.fromWire(stateText)
                ?: throw IllegalArgumentException("invalid state")
            val nextOffset = storeLong(obj, "next_offset")
            val startedAtMs = storeLong(obj, "started_at_ms")
            val updatedAtMs = storeLong(obj, "updated_at_ms")
            if (nextOffset < 0L || startedAtMs < 0L || updatedAtMs < 0L) {
                throw IllegalArgumentException("invalid job timestamps")
            }
            val record = ActiveHostJobRecord(
                jobId = jobId,
                clientJobKey = clientJobKey,
                hostNodeId = hostNodeId,
                label = sanitizeLabel(storeNullableText(obj, "label")),
                state = state,
                nextOffset = nextOffset,
                startedAtMs = startedAtMs,
                updatedAtMs = updatedAtMs,
                endedAtMs = storeNullableLong(obj, "ended_at_ms"),
                exitCode = storeNullableInt(obj, "exit_code"),
                terminationReason = storeNullableText(obj, "termination_reason"),
                logTruncated = storeBool(obj, "log_truncated"),
            )
            if (loaded.containsKey(jobId)) throw IllegalArgumentException("duplicate job_id")
            loaded[jobId] = record
        }
        loaded
    } catch (e: AbelTunnelException) {
        throw e
    } catch (e: Exception) {
        throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "任务记录损坏", e)
    }

    private fun rejectForbiddenFields(obj: Map<String, Any?>) {
        if (FORBIDDEN_FIELDS.any { it in obj }) {
            throw IllegalArgumentException("unexpected volatile field")
        }
    }

    private fun sanitizeLabel(raw: String?): String? {
        if (raw == null) return null
        val cleaned = raw.map { ch -> if (ch.isISOControl()) ' ' else ch }
            .joinToString("")
            .trim()
            .take(MAX_LABEL_CHARS)
        return cleaned.takeIf { it.isNotEmpty() }
    }

    private fun storeText(obj: Map<String, Any?>, key: String): String =
        (obj[key] as? String)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("invalid $key")

    private fun storeNullableText(obj: Map<String, Any?>, key: String): String? {
        if (!obj.containsKey(key) || obj[key] == null) return null
        return obj[key] as? String ?: throw IllegalArgumentException("invalid $key")
    }

    private fun storeLong(obj: Map<String, Any?>, key: String): Long =
        (obj[key] as? JsonNumber)?.asLongOrNull() ?: throw IllegalArgumentException("invalid $key")

    private fun storeNullableLong(obj: Map<String, Any?>, key: String): Long? {
        if (!obj.containsKey(key) || obj[key] == null) return null
        return storeLong(obj, key)
    }

    private fun storeNullableInt(obj: Map<String, Any?>, key: String): Int? {
        if (!obj.containsKey(key) || obj[key] == null) return null
        return (obj[key] as? JsonNumber)?.asIntOrNull() ?: throw IllegalArgumentException("invalid $key")
    }

    private fun storeBool(obj: Map<String, Any?>, key: String): Boolean =
        obj[key] as? Boolean ?: throw IllegalArgumentException("invalid $key")

    companion object {
        const val FILE_NAME = "active_host_jobs.json"
        private const val MAX_LABEL_CHARS = 64
        private const val MAX_RECENT_LIMIT = 200
        private val FORBIDDEN_FIELDS = setOf(
            "preview_token",
            "args_sha256",
            "argv",
            "chunk",
            "output",
            "log",
        )
        private val JSON_CODEC = StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true)

        fun inDirectory(directory: File): ActiveHostJobStore =
            ActiveHostJobStore(File(directory, FILE_NAME))
    }
}
