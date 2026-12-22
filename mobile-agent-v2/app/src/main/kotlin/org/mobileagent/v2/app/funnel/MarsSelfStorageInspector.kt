package org.mobileagent.v2.app.funnel

import org.mobileagent.v2.app.AuditLogStore
import org.mobileagent.v2.spi.SqliteStore
import java.io.File
import java.nio.file.Files
import java.util.Locale

data class StorageBucket(
    val id: String,
    val label: String,
    val bytes: Long,
    val fileCount: Int,
    val note: String? = null,
)

data class StorageBreakdown(
    val totalBytes: Long,
    val buckets: List<StorageBucket>,
    val tableRowCounts: Map<String, Long>,
    val elapsedMs: Long,
) {
    fun formatReport(): String = buildString {
        appendLine("Abel 本机存储明细（总计 ${MarsSelfStorageInspector.formatBytes(totalBytes)}，耗时 ${elapsedMs}ms · 0 Token）：")
        for (bucket in buckets.sortedByDescending { it.bytes }) {
            if (bucket.bytes == 0L && bucket.fileCount == 0 && bucket.id == "local_models") continue
            val notePart = bucket.note?.let { "（$it）" }.orEmpty()
            append("• ").append(bucket.label).append("：").append(MarsSelfStorageInspector.formatBytes(bucket.bytes))
                .append(" · ").append(bucket.fileCount).append(" 文件").append(notePart).appendLine()
        }
        if (tableRowCounts.isNotEmpty()) {
            val tableSummary = tableRowCounts.entries.joinToString(" / ") { (name, count) -> "$name=$count" }
            appendLine("账本行数：$tableSummary")
        }
        append("提示：如需安全释放空间，可直接对我说「清理 Abel 缓存和旧账本」（绝不删除对话记录、世界模型校验链与工作区代码）。")
    }.trim()
}

data class StorageCleanupResult(
    val beforeBytes: Long,
    val afterBytes: Long,
    val freedBytes: Long,
    val cacheFilesDeleted: Int,
    val prunedAuditSessions: Int,
    val walCheckpointed: Boolean,
    val elapsedMs: Long,
) {
    fun formatReport(): String = buildString {
        appendLine("Abel 安全清理已完成（耗时 ${elapsedMs}ms · 0 Token）：")
        appendLine("• 清理前：${MarsSelfStorageInspector.formatBytes(beforeBytes)} → 清理后：${MarsSelfStorageInspector.formatBytes(afterBytes)}")
        appendLine("• 释放空间：${MarsSelfStorageInspector.formatBytes(freedBytes)}")
        appendLine("• 删除缓存文件：$cacheFilesDeleted 个；归档清理旧审计会话：$prunedAuditSessions 条；WAL 收缩：${if (walCheckpointed) "完成" else "跳过"}")
        append("已完整保留：对话记录、世界模型哈希链、加密配置、Termux 环境与项目工作区。")
    }.trim()
}

/**
 * Pure-Kotlin L0 self-storage inspector & safe cleaner for Mars app data directories.
 * Never follows symlinks (safe around Termux usr/ symlinks) and never mutates CAS ledgers,
 * chat history, encrypted cloud config, or user project workspaces.
 */
class MarsSelfStorageInspector(
    private val filesDir: File,
    private val cacheDir: File,
    private val codeCacheDir: File? = null,
    private val databasesDir: File? = null,
    private val sharedPrefsDir: File? = null,
    private val sqliteStore: SqliteStore? = null,
    private val auditStore: AuditLogStore? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    fun inspect(): StorageBreakdown {
        val started = nowMs()
        val buckets = mutableListOf<StorageBucket>()

        val termuxUsr = File(filesDir, "usr")
        val termuxHome = File(filesDir, "home")
        val localModels = File(filesDir, "local_models")
        val quantVault = File(filesDir, "quant_vault")
        val quantStrat = File(filesDir, "quant_strategies")
        val marsNode = File(filesDir, "mars-node")
        val worldCasFile = File(filesDir, "mars_world_model_cas.jsonl")

        val usrStat = measurePath(termuxUsr)
        buckets += StorageBucket("termux_usr", "Termux 运行时 (usr)", usrStat.bytes, usrStat.files, "含 bash/Python/工具链")

        val homeStat = measurePath(termuxHome)
        buckets += StorageBucket("workstation_home", "工程项目工作区 (home)", homeStat.bytes, homeStat.files)

        val localModelStat = measurePath(localModels)
        buckets += StorageBucket("local_models", "端侧本地模型 (local_models)", localModelStat.bytes, localModelStat.files)

        val quantStat = measurePath(quantVault) + measurePath(quantStrat)
        buckets += StorageBucket("quant", "量化数据与策略", quantStat.bytes, quantStat.files)

        val nodeStat = measurePath(marsNode) + measurePath(worldCasFile)
        buckets += StorageBucket("mars_node", "内嵌节点与世界模型", nodeStat.bytes, nodeStat.files)

        val dbStat = databasesDir?.let(::measurePath) ?: DirStat(0L, 0)
        buckets += StorageBucket("databases", "SQLite 数据库与 WAL", dbStat.bytes, dbStat.files)

        val cacheStat = measurePath(cacheDir) + (codeCacheDir?.let(::measurePath) ?: DirStat(0L, 0))
        buckets += StorageBucket("cache", "缓存目录 (cache)", cacheStat.bytes, cacheStat.files, "可安全清理")

        val handledFilesEntries = setOf("usr", "home", "local_models", "quant_vault", "quant_strategies", "mars-node", "mars_world_model_cas.jsonl")
        var otherBytes = 0L
        var otherFiles = 0
        filesDir.listFiles().orEmpty().forEach { child ->
            if (child.name !in handledFilesEntries) {
                val st = measurePath(child)
                otherBytes += st.bytes
                otherFiles += st.files
            }
        }
        val prefsStat = sharedPrefsDir?.let(::measurePath) ?: DirStat(0L, 0)
        buckets += StorageBucket("other", "配置与其他文件", otherBytes + prefsStat.bytes, otherFiles + prefsStat.files)

        val rowCounts = inspectTableCounts()
        val total = buckets.sumOf { it.bytes }
        val elapsed = (nowMs() - started).coerceAtLeast(0L)
        return StorageBreakdown(total, buckets, rowCounts, elapsed)
    }

    /** Safely clears app cache directories, prunes old completed audit sessions, and truncates SQLite WAL. */
    fun cleanupSafeStorage(keepAuditSessions: Int = DEFAULT_KEEP_AUDIT_SESSIONS): StorageCleanupResult {
        val started = nowMs()
        val before = inspect().totalBytes
        var deletedFiles = 0
        deletedFiles += clearDirectoryContents(cacheDir)
        if (codeCacheDir != null && codeCacheDir.canonicalPath != cacheDir.canonicalPath) {
            deletedFiles += clearDirectoryContents(codeCacheDir)
        }
        val prunedSessions = runCatching {
            auditStore?.pruneOldSessions(keepAuditSessions.coerceAtLeast(1)) ?: 0
        }.getOrDefault(0)
        val walCheckpointed = runCatching {
            val store = sqliteStore ?: return@runCatching false
            store.transaction {
                query("PRAGMA wal_checkpoint(TRUNCATE)")
                true
            }
        }.getOrDefault(false)
        val after = inspect().totalBytes
        val freed = (before - after).coerceAtLeast(0L)
        val elapsed = (nowMs() - started).coerceAtLeast(0L)
        return StorageCleanupResult(
            beforeBytes = before,
            afterBytes = after,
            freedBytes = freed,
            cacheFilesDeleted = deletedFiles,
            prunedAuditSessions = prunedSessions,
            walCheckpointed = walCheckpointed,
            elapsedMs = elapsed,
        )
    }

    private fun inspectTableCounts(): Map<String, Long> {
        val store = sqliteStore ?: return emptyMap()
        val tables = listOf(
            "v2_audit_sessions",
            "v2_audit_log",
            "v2_world_transitions",
            "v2_semantic_pathways",
            "v2_pathway_trajectories",
            "chat_messages",
            "action_ledger",
        )
        val counts = linkedMapOf<String, Long>()
        runCatching {
            store.transaction {
                val existing = query("SELECT name FROM sqlite_master WHERE type='table'")
                    .mapNotNull { it["name"] as? String }
                    .toSet()
                for (table in tables) {
                    if (table in existing) {
                        val row = query("SELECT COUNT(*) AS cnt FROM $table").singleOrNull()
                        val cnt = (row?.get("cnt") as? Number)?.toLong() ?: 0L
                        counts[table] = cnt
                    }
                }
            }
        }
        return counts
    }

    private data class DirStat(val bytes: Long, val files: Int) {
        operator fun plus(other: DirStat) = DirStat(bytes + other.bytes, files + other.files)
    }

    private fun measurePath(root: File): DirStat {
        if (!root.exists()) return DirStat(0L, 0)
        if (Files.isSymbolicLink(root.toPath())) return DirStat(0L, 0)
        if (root.isFile) return DirStat(root.length().coerceAtLeast(0L), 1)
        var bytes = 0L
        var files = 0
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                if (child.isDirectory) {
                    stack.addLast(child)
                } else if (child.isFile) {
                    bytes += child.length().coerceAtLeast(0L)
                    files += 1
                }
            }
        }
        return DirStat(bytes, files)
    }

    private fun clearDirectoryContents(dir: File): Int {
        if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) return 0
        var count = 0
        for (child in dir.listFiles().orEmpty()) {
            if (Files.isSymbolicLink(child.toPath())) continue
            if (child.isDirectory) {
                count += clearDirectoryContents(child)
                runCatching { child.delete() }
            } else if (child.isFile) {
                if (runCatching { child.delete() }.getOrDefault(false)) count += 1
            }
        }
        return count
    }

    companion object {
        const val DEFAULT_KEEP_AUDIT_SESSIONS: Int = 30

        fun formatBytes(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L)
            return when {
                safe >= 1_073_741_824L -> String.format(Locale.ROOT, "%.2f GB", safe / 1_073_741_824.0)
                safe >= 1_048_576L -> String.format(Locale.ROOT, "%.1f MB", safe / 1_048_576.0)
                safe >= 1_024L -> String.format(Locale.ROOT, "%.1f KB", safe / 1_024.0)
                else -> "$safe B"
            }
        }
    }
}
