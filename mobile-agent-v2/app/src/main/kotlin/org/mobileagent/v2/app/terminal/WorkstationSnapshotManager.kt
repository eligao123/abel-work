package org.mobileagent.v2.app.terminal

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

enum class DiffLineKind {
    CONTEXT,
    REMOVED,
    ADDED,
}

data class DiffLine(
    val kind: DiffLineKind,
    val text: String,
)

data class FileDiffSummary(
    val relativePath: String,
    val isNewFile: Boolean,
    val addedLines: Int,
    val removedLines: Int,
    val unifiedText: String,
    val previewLines: List<DiffLine>,
)

data class PatchEdit(
    val oldText: String,
    val newText: String,
)

data class PatchApplyResult(
    val relativePath: String,
    val isNewFile: Boolean,
    val diff: FileDiffSummary,
)

/**
 * Pure Kotlin local pre-edit snapshot manager, atomic file patcher, red/green line-level diff
 * generator, and 1-click full-run rollback engine.
 *
 * All writes (snapshots, manifests, patched workspace files) strictly use
 * `.tmp` + `flush()` + `fd.sync()` + atomic `rename` with unconditional `.tmp` cleanup in `finally`.
 */
class WorkstationSnapshotManager(
    filesDir: File,
) {
    val snapshotsRoot: File = File(filesDir, SNAPSHOTS_DIR_NAME)

    private val lock = Any()

    /**
     * Captures a pre-run baseline snapshot (if not yet captured for [runId] + [resolved]),
     * applies the requested patch atomically, and returns the updated red/green line-level diff.
     */
    fun applyPatchWithSnapshot(
        runId: String,
        resolved: ResolvedWorkspacePath,
        oldText: String? = null,
        newText: String? = null,
        fullContent: String? = null,
    ): PatchApplyResult = synchronized(lock) {
        validateRunId(runId)
        val targetFile = resolved.canonicalFile
        val relPath = resolved.relativePosixPath

        val baseline = ensurePreRunSnapshot(runId, relPath, targetFile)
        val currentContent = if (targetFile.isFile) {
            targetFile.readText(StandardCharsets.UTF_8)
        } else {
            ""
        }

        val updatedContent = when {
            fullContent != null -> fullContent
            oldText != null && newText != null -> {
                if (oldText.isEmpty()) {
                    if (targetFile.isFile && currentContent.isNotEmpty()) {
                        throw TerminalGatewayException(
                            TerminalErrorCode.INVALID_CONFIG,
                            "目标文件已存在，空 old_text 仅允许用于新建文件",
                        )
                    }
                    newText
                } else {
                    val firstIdx = currentContent.indexOf(oldText)
                    if (firstIdx < 0) {
                        throw TerminalGatewayException(
                            TerminalErrorCode.INVALID_CONFIG,
                            "补丁匹配失败：在 $relPath 中未找到待替换片段",
                        )
                    }
                    val secondIdx = currentContent.indexOf(oldText, firstIdx + oldText.length)
                    if (secondIdx >= 0) {
                        throw TerminalGatewayException(
                            TerminalErrorCode.INVALID_CONFIG,
                            "补丁匹配不唯一：在 $relPath 中命中多处相同片段，请提供更多上下文",
                        )
                    }
                    currentContent.substring(0, firstIdx) + newText +
                        currentContent.substring(firstIdx + oldText.length)
                }
            }
            else -> throw TerminalGatewayException(
                TerminalErrorCode.INVALID_CONFIG,
                "apply_patch 必须提供 (old_text + new_text) 或 full_content",
            )
        }

        val parentDir = targetFile.parentFile
        if (parentDir != null && !parentDir.exists() && !parentDir.mkdirs() && !parentDir.isDirectory) {
            throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "无法创建补丁目标父目录")
        }

        writeBytesAtomic(targetFile, updatedContent.toByteArray(StandardCharsets.UTF_8))

        val beforeRunText = baseline.originalBytes?.toString(StandardCharsets.UTF_8) ?: ""
        val diff = computeFileDiff(
            relativePath = relPath,
            beforeText = beforeRunText,
            afterText = updatedContent,
            isNewFile = baseline.wasAbsent,
        )
        return PatchApplyResult(
            relativePath = relPath,
            isNewFile = baseline.wasAbsent,
            diff = diff,
        )
    }

    /**
     * Applies an ordered batch of search/replace [edits] atomically after verifying all hunks match uniquely.
     */
    fun applyEditsWithSnapshot(
        runId: String,
        resolved: ResolvedWorkspacePath,
        edits: List<PatchEdit>,
    ): PatchApplyResult = synchronized(lock) {
        validateRunId(runId)
        if (edits.isEmpty()) {
            throw TerminalGatewayException(TerminalErrorCode.INVALID_CONFIG, "edits 不能为空")
        }
        val targetFile = resolved.canonicalFile
        val relPath = resolved.relativePosixPath
        val baseline = ensurePreRunSnapshot(runId, relPath, targetFile)
        var working = if (targetFile.isFile) targetFile.readText(StandardCharsets.UTF_8) else ""
        for ((idx, edit) in edits.withIndex()) {
            if (edit.oldText.isEmpty()) {
                if (working.isNotEmpty()) {
                    throw TerminalGatewayException(
                        TerminalErrorCode.INVALID_CONFIG,
                        "第 ${idx + 1} 段补丁无效：目标文件非空时 old_text 不能为空",
                    )
                }
                working = edit.newText
                continue
            }
            val firstIdx = working.indexOf(edit.oldText)
            if (firstIdx < 0) {
                throw TerminalGatewayException(
                    TerminalErrorCode.INVALID_CONFIG,
                    "第 ${idx + 1} 段补丁匹配失败：在 $relPath 中未找到待替换片段",
                )
            }
            val secondIdx = working.indexOf(edit.oldText, firstIdx + edit.oldText.length)
            if (secondIdx >= 0) {
                throw TerminalGatewayException(
                    TerminalErrorCode.INVALID_CONFIG,
                    "第 ${idx + 1} 段补丁匹配不唯一：在 $relPath 中命中多处相同片段，请补充上下文",
                )
            }
            working = working.substring(0, firstIdx) + edit.newText + working.substring(firstIdx + edit.oldText.length)
        }
        val parentDir = targetFile.parentFile
        if (parentDir != null && !parentDir.exists() && !parentDir.mkdirs() && !parentDir.isDirectory) {
            throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "无法创建补丁目标父目录")
        }
        writeBytesAtomic(targetFile, working.toByteArray(StandardCharsets.UTF_8))
        val beforeRunText = baseline.originalBytes?.toString(StandardCharsets.UTF_8) ?: ""
        val diff = computeFileDiff(
            relativePath = relPath,
            beforeText = beforeRunText,
            afterText = working,
            isNewFile = baseline.wasAbsent,
        )
        return PatchApplyResult(
            relativePath = relPath,
            isNewFile = baseline.wasAbsent,
            diff = diff,
        )
    }

    /**
     * Captures a pre-run baseline snapshot and deletes a workspace file so 1-click rollback can
     * restore its exact original bytes.
     */
    fun deleteFileWithSnapshot(
        runId: String,
        resolved: ResolvedWorkspacePath,
    ): PatchApplyResult = synchronized(lock) {
        validateRunId(runId)
        val targetFile = resolved.canonicalFile
        val relPath = resolved.relativePosixPath
        if (!targetFile.isFile) {
            throw TerminalGatewayException(TerminalErrorCode.INVALID_CONFIG, "待删除文件不存在或不是普通文件: $relPath")
        }
        val baseline = ensurePreRunSnapshot(runId, relPath, targetFile)
        if (!targetFile.delete()) {
            throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "删除文件失败: $relPath")
        }
        val beforeRunText = baseline.originalBytes?.toString(StandardCharsets.UTF_8) ?: ""
        val diff = computeFileDiff(
            relativePath = relPath,
            beforeText = beforeRunText,
            afterText = "",
            isNewFile = false,
        )
        PatchApplyResult(
            relativePath = relPath,
            isNewFile = false,
            diff = diff,
        )
    }

    /**
     * Captures pre-run baseline snapshots for both [source] and [destination] and moves the file
     * atomically so 1-click rollback restores [source] and removes [destination] cleanly.
     */
    fun moveFileWithSnapshot(
        runId: String,
        source: ResolvedWorkspacePath,
        destination: ResolvedWorkspacePath,
    ): Pair<PatchApplyResult, PatchApplyResult> = synchronized(lock) {
        validateRunId(runId)
        val srcFile = source.canonicalFile
        val dstFile = destination.canonicalFile
        if (!srcFile.isFile) {
            throw TerminalGatewayException(TerminalErrorCode.INVALID_CONFIG, "源文件不存在: ${source.relativePosixPath}")
        }
        if (srcFile == dstFile) {
            throw TerminalGatewayException(TerminalErrorCode.INVALID_CONFIG, "源路径与目标路径相同")
        }
        val srcBaseline = ensurePreRunSnapshot(runId, source.relativePosixPath, srcFile)
        val dstBaseline = ensurePreRunSnapshot(runId, destination.relativePosixPath, dstFile)
        val bytes = srcFile.readBytes()
        val parentDir = dstFile.parentFile
        if (parentDir != null && !parentDir.exists() && !parentDir.mkdirs() && !parentDir.isDirectory) {
            throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "无法创建目标父目录")
        }
        writeBytesAtomic(dstFile, bytes)
        if (!srcFile.delete()) {
            throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "移动后清理源文件失败: ${source.relativePosixPath}")
        }
        val srcDiff = computeFileDiff(
            relativePath = source.relativePosixPath,
            beforeText = srcBaseline.originalBytes?.toString(StandardCharsets.UTF_8) ?: "",
            afterText = "",
            isNewFile = false,
        )
        val dstDiff = computeFileDiff(
            relativePath = destination.relativePosixPath,
            beforeText = dstBaseline.originalBytes?.toString(StandardCharsets.UTF_8) ?: "",
            afterText = bytes.toString(StandardCharsets.UTF_8),
            isNewFile = dstBaseline.wasAbsent,
        )
        PatchApplyResult(source.relativePosixPath, false, srcDiff) to
            PatchApplyResult(destination.relativePosixPath, dstBaseline.wasAbsent, dstDiff)
    }

    /** Writes binary deliverable bytes (e.g. `.docx`/`.xlsx`/`.ics`) atomically with pre-run rollback snapshot. */
    fun writeBinaryWithSnapshot(
        runId: String,
        resolved: ResolvedWorkspacePath,
        bytes: ByteArray,
    ): PatchApplyResult = synchronized(lock) {
        validateRunId(runId)
        val targetFile = resolved.canonicalFile
        val relPath = resolved.relativePosixPath
        val baseline = ensurePreRunSnapshot(runId, relPath, targetFile)
        val parentDir = targetFile.parentFile
        if (parentDir != null && !parentDir.exists() && !parentDir.mkdirs() && !parentDir.isDirectory) {
            throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "无法创建导出目标父目录")
        }
        writeBytesAtomic(targetFile, bytes)
        val diff = FileDiffSummary(
            relativePath = relPath,
            isNewFile = baseline.wasAbsent,
            addedLines = 1,
            removedLines = if (baseline.wasAbsent) 0 else 1,
            unifiedText = "--- ${if (baseline.wasAbsent) "/dev/null" else relPath}\n+++ $relPath\n@@ binary ${bytes.size} bytes @@",
            previewLines = listOf(DiffLine(DiffLineKind.ADDED, "[办公文档交付物 · ${bytes.size} bytes]")),
        )
        PatchApplyResult(relativePath = relPath, isNewFile = baseline.wasAbsent, diff = diff)
    }

    /** Computes run-level red/green line diffs for every file snapshotted during [runId]. */
    fun buildRunDiffs(runId: String, workspaceRoot: File): List<FileDiffSummary> = synchronized(lock) {
        validateRunId(runId)
        val entries = loadRunEntries(runId)
        val canonicalRoot = runCatching { workspaceRoot.canonicalFile }.getOrElse { workspaceRoot.absoluteFile }
        entries.map { entry ->
            val currentFile = File(canonicalRoot, entry.relativePath)
            val beforeText = if (entry.wasAbsent) {
                ""
            } else {
                val origFile = File(runDir(runId), "${entry.key}.orig")
                if (origFile.isFile) origFile.readText(StandardCharsets.UTF_8) else ""
            }
            val afterText = if (currentFile.isFile) currentFile.readText(StandardCharsets.UTF_8) else ""
            computeFileDiff(
                relativePath = entry.relativePath,
                beforeText = beforeText,
                afterText = afterText,
                isNewFile = entry.wasAbsent,
            )
        }
    }

    /** Confirms keeping the patched workspace files and removes the snapshot directory cleanly. */
    fun confirmAndCleanSnapshot(runId: String) = synchronized(lock) {
        validateRunId(runId)
        deleteRecursively(runDir(runId))
    }

    /**
     * Rolls back every file modified or created during [runId]:
     * - restores exact pre-run bytes atomically for modified files;
     * - deletes newly created files;
     * - removes the snapshot directory on completion.
     */
    fun rollbackRun(runId: String, workspaceRoot: File): Int = synchronized(lock) {
        validateRunId(runId)
        val entries = loadRunEntries(runId)
        if (entries.isEmpty()) {
            deleteRecursively(runDir(runId))
            return@synchronized 0
        }
        val canonicalRoot = runCatching { workspaceRoot.canonicalFile }.getOrElse { workspaceRoot.absoluteFile }
        val rootPath = canonicalRoot.path
        var reverted = 0

        for (entry in entries) {
            val target = File(canonicalRoot, entry.relativePath).canonicalFile
            val inJail = target.path == rootPath || target.path.startsWith("$rootPath${File.separator}")
            if (!inJail) {
                throw TerminalGatewayException(
                    TerminalErrorCode.SECURITY_VIOLATION,
                    "回滚路径越出工作区牢笼，已中止",
                )
            }
            if (entry.wasAbsent) {
                if (target.exists()) {
                    if (!target.delete()) {
                        throw TerminalGatewayException(
                            TerminalErrorCode.IO_FAILED,
                            "无法删除本轮新建文件 ${entry.relativePath}",
                        )
                    }
                }
                reverted += 1
            } else {
                val origFile = File(runDir(runId), "${entry.key}.orig")
                if (!origFile.isFile) {
                    throw TerminalGatewayException(
                        TerminalErrorCode.IO_FAILED,
                        "缺少原文件快照，无法回滚 ${entry.relativePath}",
                    )
                }
                val origBytes = origFile.readBytes()
                target.parentFile?.mkdirs()
                writeBytesAtomic(target, origBytes)
                reverted += 1
            }
        }

        deleteRecursively(runDir(runId))
        reverted
    }

    fun hasSnapshot(runId: String): Boolean = synchronized(lock) {
        runCatching { validateRunId(runId) }.isSuccess && runDir(runId).isDirectory
    }

    private data class SnapshotEntry(
        val key: String,
        val relativePath: String,
        val wasAbsent: Boolean,
    )

    private data class BaselineRecord(
        val wasAbsent: Boolean,
        val originalBytes: ByteArray?,
    )

    private fun ensurePreRunSnapshot(
        runId: String,
        relativePath: String,
        targetFile: File,
    ): BaselineRecord {
        val dir = runDir(runId)
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "无法创建快照目录")
        }
        val entries = loadRunEntries(runId).toMutableList()
        val key = sha256Hex(relativePath)
        val existing = entries.firstOrNull { it.key == key }
        if (existing != null) {
            val origBytes = if (existing.wasAbsent) {
                null
            } else {
                File(dir, "${existing.key}.orig").takeIf { it.isFile }?.readBytes()
            }
            return BaselineRecord(existing.wasAbsent, origBytes)
        }

        val wasAbsent = !targetFile.exists()
        val origBytes = if (wasAbsent) {
            writeBytesAtomic(File(dir, "$key.absent"), ByteArray(0))
            null
        } else {
            val bytes = targetFile.readBytes()
            writeBytesAtomic(File(dir, "$key.orig"), bytes)
            bytes
        }

        entries.add(SnapshotEntry(key = key, relativePath = relativePath, wasAbsent = wasAbsent))
        persistRunEntries(runId, entries)
        return BaselineRecord(wasAbsent, origBytes)
    }

    private fun loadRunEntries(runId: String): List<SnapshotEntry> {
        val manifest = File(runDir(runId), MANIFEST_FILE)
        if (!manifest.isFile) return emptyList()
        return manifest.readLines(StandardCharsets.UTF_8)
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val parts = line.split('\t', limit = 3)
                if (parts.size != 3) null
                else SnapshotEntry(
                    key = parts[0],
                    wasAbsent = parts[1] == "ABSENT",
                    relativePath = parts[2],
                )
            }
    }

    private fun persistRunEntries(runId: String, entries: List<SnapshotEntry>) {
        val content = entries.joinToString("\n", postfix = "\n") { entry ->
            val tag = if (entry.wasAbsent) "ABSENT" else "EXISTED"
            "${entry.key}\t$tag\t${entry.relativePath}"
        }
        writeBytesAtomic(File(runDir(runId), MANIFEST_FILE), content.toByteArray(StandardCharsets.UTF_8))
    }

    private fun runDir(runId: String): File = File(snapshotsRoot, runId)

    private fun validateRunId(runId: String) {
        if (!RUN_ID_REGEX.matches(runId)) {
            throw TerminalGatewayException(
                TerminalErrorCode.INVALID_CONFIG,
                "非法快照任务 ID",
            )
        }
    }

    private fun writeBytesAtomic(destination: File, bytes: ByteArray) {
        val parent = destination.parentFile ?: throw TerminalGatewayException(
            TerminalErrorCode.IO_FAILED,
            "目标文件缺少父目录",
        )
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "无法创建写入父目录")
        }
        val tmp = File(
            parent,
            ".${destination.name}.${UUID.randomUUID().toString().replace("-", "").take(10)}.tmp",
        )
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(),
                    destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(),
                    destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (e: IOException) {
            throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "原子写入失败: ${e.message}", e)
        } finally {
            if (tmp.exists()) {
                tmp.delete()
            }
        }
    }

    private fun deleteRecursively(file: File) {
        if (!file.exists()) return
        if (file.isDirectory) {
            file.listFiles()?.forEach { deleteRecursively(it) }
        }
        file.delete()
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    companion object {
        const val SNAPSHOTS_DIR_NAME = "workstation_snapshots"
        private const val MANIFEST_FILE = "manifest.tsv"
        private const val MAX_LCS_LINES = 400
        private const val CONTEXT_LINES = 3
        private const val MAX_PREVIEW_LINES = 120
        private val RUN_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")

        fun computeFileDiff(
            relativePath: String,
            beforeText: String,
            afterText: String,
            isNewFile: Boolean,
        ): FileDiffSummary {
            val beforeLines = splitLines(beforeText)
            val afterLines = splitLines(afterText)
            if (beforeLines == afterLines) {
                return FileDiffSummary(
                    relativePath = relativePath,
                    isNewFile = isNewFile,
                    addedLines = 0,
                    removedLines = 0,
                    unifiedText = "--- a/$relativePath\n+++ b/$relativePath\n(无行级变更)",
                    previewLines = emptyList(),
                )
            }

            val allOps = if (beforeLines.size <= MAX_LCS_LINES && afterLines.size <= MAX_LCS_LINES) {
                lcsDiff(beforeLines, afterLines)
            } else {
                prefixSuffixDiff(beforeLines, afterLines)
            }

            var added = 0
            var removed = 0
            for (op in allOps) {
                if (op.kind == DiffLineKind.ADDED) added++
                else if (op.kind == DiffLineKind.REMOVED) removed++
            }

            val keepMask = BooleanArray(allOps.size)
            for (i in allOps.indices) {
                if (allOps[i].kind != DiffLineKind.CONTEXT) {
                    val start = (i - CONTEXT_LINES).coerceAtLeast(0)
                    val end = (i + CONTEXT_LINES).coerceAtMost(allOps.lastIndex)
                    for (k in start..end) keepMask[k] = true
                }
            }

            val preview = mutableListOf<DiffLine>()
            val unified = StringBuilder()
            unified.append("--- ").append(if (isNewFile) "/dev/null" else "a/$relativePath").append('\n')
            unified.append("+++ b/").append(relativePath).append('\n')

            var inGap = false
            for (i in allOps.indices) {
                if (!keepMask[i]) {
                    if (!inGap && preview.isNotEmpty()) {
                        inGap = true
                        if (preview.size < MAX_PREVIEW_LINES) {
                            preview.add(DiffLine(DiffLineKind.CONTEXT, "..."))
                        }
                        unified.append("...\n")
                    }
                    continue
                }
                inGap = false
                val op = allOps[i]
                val prefix = when (op.kind) {
                    DiffLineKind.CONTEXT -> ' '
                    DiffLineKind.REMOVED -> '-'
                    DiffLineKind.ADDED -> '+'
                }
                unified.append(prefix).append(op.text).append('\n')
                if (preview.size < MAX_PREVIEW_LINES) {
                    preview.add(op)
                }
            }

            return FileDiffSummary(
                relativePath = relativePath,
                isNewFile = isNewFile,
                addedLines = added,
                removedLines = removed,
                unifiedText = unified.toString().trimEnd('\n'),
                previewLines = preview,
            )
        }

        private fun splitLines(text: String): List<String> {
            if (text.isEmpty()) return emptyList()
            val normalized = text.replace("\r\n", "\n").replace('\r', '\n').trimEnd('\n')
            return if (normalized.isEmpty()) emptyList() else normalized.split('\n')
        }

        private fun lcsDiff(a: List<String>, b: List<String>): List<DiffLine> {
            val n = a.size
            val m = b.size
            val dp = Array(n + 1) { IntArray(m + 1) }
            for (i in n - 1 downTo 0) {
                for (j in m - 1 downTo 0) {
                    dp[i][j] = if (a[i] == b[j]) {
                        dp[i + 1][j + 1] + 1
                    } else {
                        maxOf(dp[i + 1][j], dp[i][j + 1])
                    }
                }
            }
            val ops = mutableListOf<DiffLine>()
            var i = 0
            var j = 0
            while (i < n && j < m) {
                when {
                    a[i] == b[j] -> {
                        ops.add(DiffLine(DiffLineKind.CONTEXT, a[i]))
                        i++
                        j++
                    }
                    dp[i + 1][j] >= dp[i][j + 1] -> {
                        ops.add(DiffLine(DiffLineKind.REMOVED, a[i]))
                        i++
                    }
                    else -> {
                        ops.add(DiffLine(DiffLineKind.ADDED, b[j]))
                        j++
                    }
                }
            }
            while (i < n) ops.add(DiffLine(DiffLineKind.REMOVED, a[i++]))
            while (j < m) ops.add(DiffLine(DiffLineKind.ADDED, b[j++]))
            return ops
        }

        private fun prefixSuffixDiff(a: List<String>, b: List<String>): List<DiffLine> {
            var prefix = 0
            val minLen = minOf(a.size, b.size)
            while (prefix < minLen && a[prefix] == b[prefix]) prefix++
            var suffix = 0
            while (suffix < minLen - prefix && a[a.size - 1 - suffix] == b[b.size - 1 - suffix]) suffix++

            val ops = mutableListOf<DiffLine>()
            for (i in 0 until prefix) ops.add(DiffLine(DiffLineKind.CONTEXT, a[i]))
            for (i in prefix until (a.size - suffix)) ops.add(DiffLine(DiffLineKind.REMOVED, a[i]))
            for (j in prefix until (b.size - suffix)) ops.add(DiffLine(DiffLineKind.ADDED, b[j]))
            for (i in (a.size - suffix) until a.size) ops.add(DiffLine(DiffLineKind.CONTEXT, a[i]))
            return ops
        }
    }
}
