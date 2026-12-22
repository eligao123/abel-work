package org.mobileagent.v2.app.terminal

import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal data class ProjectMemoryEntry(
    val goal: String,
    val summary: String,
    val verificationNote: String?,
    val modifiedFiles: List<String>,
    val updatedAtMs: Long,
)

/**
 * Pure-Kotlin per-project engineering thread memory persisted atomically under `<workspace>/.mars_memory/`
 * plus project-level instruction discovery (`AGENTS.md`, `CLAUDE.md`, `MARS.md`) so subsequent
 * Workstation runs on the same project stay grounded across turns and app restarts.
 */
internal class WorkstationProjectMemoryStore(
    private val workspaceRoot: File,
) {
    private val memoryDir = File(workspaceRoot, MEMORY_DIR_NAME)
    private val codec = StrictJsonCodec()

    fun loadPromptContext(projectDir: String?): String? {
        val clean = sanitizeProjectKey(projectDir) ?: return null
        val entries = loadEntries(clean)
        if (entries.isEmpty()) return null
        return buildString {
            appendLine("PRIOR_PROJECT_MEMORY ($projectDir):")
            val recentFiles = entries.flatMap { it.modifiedFiles }.distinct().takeLast(20)
            if (recentFiles.isNotEmpty()) {
                appendLine("- Known files: ${recentFiles.joinToString(", ")}")
            }
            for ((idx, entry) in entries.takeLast(4).withIndex()) {
                append("- Turn ${idx + 1}: goal=${entry.goal.take(90)} | summary=${entry.summary.take(140)}")
                if (!entry.verificationNote.isNullOrBlank()) {
                    append(" | verify=${entry.verificationNote.take(80)}")
                }
                appendLine()
            }
        }.trim().take(MAX_MEMORY_PROMPT_CHARS)
    }

    fun recordRun(
        projectDir: String?,
        goal: String,
        summary: String,
        verificationNote: String?,
        modifiedFiles: List<String>,
        timestampMs: Long,
    ) {
        val clean = sanitizeProjectKey(projectDir) ?: return
        runCatching {
            if (!memoryDir.exists()) memoryDir.mkdirs()
            val updated = (loadEntries(clean) + ProjectMemoryEntry(
                goal = goal.trim().take(160),
                summary = summary.trim().take(240),
                verificationNote = verificationNote?.trim()?.take(160)?.takeIf { it.isNotEmpty() },
                modifiedFiles = modifiedFiles.distinct().take(30),
                updatedAtMs = timestampMs,
            )).takeLast(MAX_ENTRIES_PER_PROJECT)
            val payload = StrictJsonCodec.encode(
                mapOf(
                    "projectDir" to projectDir.orEmpty().trim(),
                    "entries" to updated.map { entry ->
                        mapOf(
                            "goal" to entry.goal,
                            "summary" to entry.summary,
                            "verificationNote" to entry.verificationNote,
                            "modifiedFiles" to entry.modifiedFiles,
                            "updatedAtMs" to entry.updatedAtMs,
                        )
                    },
                ),
            )
            writeTextAtomic(File(memoryDir, "$clean.json"), payload)
        }
    }

    fun loadProjectInstructionSnippet(projectDir: String?): String? {
        val searchDirs = buildList {
            projectDir?.trim()?.takeIf { it.isNotEmpty() }?.let { rel ->
                val sub = runCatching { File(workspaceRoot, rel).canonicalFile }.getOrNull()
                val root = runCatching { workspaceRoot.canonicalFile }.getOrNull()
                if (sub != null && root != null && sub.isDirectory &&
                    (sub.path == root.path || sub.path.startsWith("${root.path}${File.separator}"))
                ) {
                    add(sub)
                }
            }
            add(workspaceRoot)
        }
        val chunks = mutableListOf<String>()
        val seenPaths = mutableSetOf<String>()
        for (dir in searchDirs) {
            for (name in INSTRUCTION_FILES) {
                val candidate = File(dir, name)
                if (!candidate.isFile || !seenPaths.add(candidate.absolutePath)) continue
                val text = runCatching { candidate.readText(StandardCharsets.UTF_8) }.getOrNull()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    val label = if (dir == workspaceRoot) name else "${dir.name}/$name"
                    chunks += "[$label]\n${text.take(1_200)}"
                }
            }
        }
        if (chunks.isEmpty()) return null
        return chunks.joinToString("\n\n").take(MAX_INSTRUCTION_CHARS)
    }

    internal fun loadEntries(projectKey: String): List<ProjectMemoryEntry> {
        val file = File(memoryDir, "$projectKey.json")
        if (!file.isFile) return emptyList()
        return runCatching {
            val root = codec.parseObject(file.readText(StandardCharsets.UTF_8))
            val raw = root["entries"] as? List<*> ?: return emptyList()
            raw.mapNotNull { item ->
                val map = item as? Map<*, *> ?: return@mapNotNull null
                val goal = (map["goal"] as? String).orEmpty().trim()
                val summary = (map["summary"] as? String).orEmpty().trim()
                if (goal.isEmpty() && summary.isEmpty()) return@mapNotNull null
                val files = (map["modifiedFiles"] as? List<*>).orEmpty().mapNotNull { it as? String }
                val ts = (map["updatedAtMs"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull() ?: 0L
                ProjectMemoryEntry(
                    goal = goal,
                    summary = summary,
                    verificationNote = (map["verificationNote"] as? String)?.takeIf { it.isNotBlank() },
                    modifiedFiles = files,
                    updatedAtMs = ts,
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun writeTextAtomic(target: File, text: String) {
        val tmp = File(target.parentFile, ".${target.name}.${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(StandardCharsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    companion object {
        private const val MEMORY_DIR_NAME = ".mars_memory"
        private const val MAX_ENTRIES_PER_PROJECT = 8
        private const val MAX_MEMORY_PROMPT_CHARS = 1_600
        private const val MAX_INSTRUCTION_CHARS = 2_000
        private val INSTRUCTION_FILES = listOf("AGENTS.md", "CLAUDE.md", "MARS.md")

        fun sanitizeProjectKey(projectDir: String?): String? {
            val raw = projectDir?.trim()?.replace('\\', '/')?.trim('/') ?: return null
            if (raw.isEmpty() || raw == "." || raw.contains("..")) return null
            val slug = raw.replace(Regex("[^a-zA-Z0-9._-]+"), "_").trim('_').take(80)
            return slug.ifEmpty { null }
        }
    }
}
