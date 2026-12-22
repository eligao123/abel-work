package org.mobileagent.v2.app.execution

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant

class FileRemoteJobStore(private val directory: Path) : ExecutionStore {
    private val lock = Any()
    override fun findByIdempotencyKey(principalId: String, key: String): StoredExecution? = synchronized(lock) {
        all().firstOrNull { it.intent.principalId == principalId && it.intent.idempotencyKey == key }
    }
    override fun saveIntent(intent: ExecutionIntent): Boolean = synchronized(lock) {
        val old = read(intent.jobId)
        if (old != null) return@synchronized old.intent == intent
        if (all().any { it.intent.principalId == intent.principalId && it.intent.idempotencyKey == intent.idempotencyKey }) return@synchronized false
        write(StoredExecution(intent, null)); true
    }
    override fun saveState(result: StructuredExecutionResult): Boolean = synchronized(lock) {
        val old = read(result.jobId) ?: return@synchronized false
        if (result.stateVersion < (old.result?.stateVersion ?: 0)) return@synchronized false
        write(old.copy(result = result)); true
    }
    override fun load(jobId: String): StoredExecution? = synchronized(lock) { read(jobId) }
    fun listRecentExecutions(limit: Int = 20): List<StoredExecution> = synchronized(lock) {
        require(limit > 0) { "limit must be positive" }
        all().sortedWith(compareByDescending<StoredExecution> { it.result?.updatedAt ?: it.intent.createdAt }.thenBy { it.intent.jobId }).take(limit)
    }

    private fun all(): List<StoredExecution> {
        if (!Files.exists(directory)) return emptyList()
        val stream = Files.list(directory)
        return try { stream.filter { it.fileName.toString().endsWith(".job") }.map { readPath(it) }.collect(java.util.stream.Collectors.toList()) } finally { stream.close() }
    }
    private fun read(jobId: String): StoredExecution? {
        require(jobId.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        val path = directory.resolve("$jobId.job")
        return if (Files.exists(path)) readPath(path) else null
    }
    private fun readPath(path: Path): StoredExecution = try {
        DataInputStream(Files.newInputStream(path)).use { input ->
            require(input.readInt() == MAGIC && input.readInt() == VERSION)
            val intent = ExecutionIntent(input.string(), input.string(), input.string(), input.string(),
                ExecutionSurface.entries[input.readInt()], input.string(), input.readLong(), input.string(), input.readInt(),
                input.string(), input.string(), input.string(), input.strings(), input.readLong(), Instant.ofEpochMilli(input.readLong()))
            val result = if (input.readBoolean()) StructuredExecutionResult(input.string(), JobStatus.entries[input.readInt()], input.readLong(),
                input.nullableInt(), input.nullableInt(), input.string(), input.readLong(), Instant.ofEpochMilli(input.readLong())) else null
            require(input.read() == -1 && intent.jobId == path.fileName.toString().removeSuffix(".job") && (result == null || result.jobId == intent.jobId))
            StoredExecution(intent, result)
        }
    } catch (_: Exception) { throw IllegalStateException("remote job store is corrupt") }
    private fun write(stored: StoredExecution) {
        Files.createDirectories(directory)
        val target = directory.resolve("${stored.intent.jobId}.job")
        val temp = Files.createTempFile(directory, ".job-", ".tmp")
        try {
            DataOutputStream(Files.newOutputStream(temp)).use { out ->
                out.writeInt(MAGIC); out.writeInt(VERSION)
                val i = stored.intent
                out.writeStringField(i.jobId); out.writeStringField(i.principalId); out.writeStringField(i.idempotencyKey); out.writeStringField(i.requestDigest)
                out.writeInt(i.surface.ordinal); out.writeStringField(i.hostId); out.writeLong(i.configVersion); out.writeStringField(i.endpoint); out.writeInt(i.port)
                out.writeStringField(i.workspaceId); out.writeStringField(i.relativeWorkingDirectory); out.writeStringField(i.templateId); out.strings(i.arguments)
                out.writeLong(i.timeoutSeconds); out.writeLong(i.createdAt.toEpochMilli())
                val r = stored.result; out.writeBoolean(r != null)
                if (r != null) { out.writeStringField(r.jobId); out.writeInt(r.status.ordinal); out.writeLong(r.stateVersion); out.nullableInt(r.transportExitCode); out.nullableInt(r.taskExitCode); out.writeStringField(r.summary); out.writeLong(r.leaseExpiresAtEpochMillis); out.writeLong(r.updatedAt.toEpochMilli()) }
            }
            FileChannel.open(temp, WRITE).use { it.force(true) }
            Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temp) }
    }
    private fun DataOutputStream.writeStringField(value: String) { require(value.toByteArray(Charsets.UTF_8).size <= MAX_FIELD); writeInt(value.toByteArray(Charsets.UTF_8).size); write(value.toByteArray(Charsets.UTF_8)) }
    private fun DataInputStream.string(): String { val n = readInt(); require(n in 0..MAX_FIELD); val b = ByteArray(n); readFully(b); return b.toString(Charsets.UTF_8) }
    private fun DataOutputStream.strings(values: List<String>) { require(values.size <= 64); writeInt(values.size); for (value in values) { writeStringField(value) } }
    private fun DataInputStream.strings(): List<String> { val n = readInt(); require(n in 0..64); return List(n) { string() } }
    private fun DataOutputStream.nullableInt(value: Int?) { writeBoolean(value != null); if (value != null) writeInt(value) }
    private fun DataInputStream.nullableInt(): Int? = if (readBoolean()) readInt() else null
    companion object { private const val MAGIC = 0x4D415253; private const val VERSION = 1; private const val MAX_FIELD = 1_000_000 }
}
