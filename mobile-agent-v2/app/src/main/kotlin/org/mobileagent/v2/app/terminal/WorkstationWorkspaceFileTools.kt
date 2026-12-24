package org.mobileagent.v2.app.terminal

import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import org.mobileagent.v2.kernel.StrictJsonCodec

/**
 * Pure-Kotlin workspace file/search/patch/output helpers shared by the workstation orchestrator.
 * No ActiveRun state, callbacks, or Android Framework dependencies belong here.
 */
object WorkstationWorkspaceFileTools {
    const val MAX_READ_LINES: Int = 300
    const val MAX_SEARCH_FILE_BYTES: Long = 512L * 1024L
    const val RG_SEARCH_MAX_FILES: Int = 600
    const val RG_SEARCH_BUDGET_SECONDS: Long = 6L
    const val OUTPUT_HEAD_BYTES: Int = 2 * 1024
    const val OUTPUT_TAIL_BYTES: Int = 6 * 1024

    val SKIP_TREE_DIRS: Set<String> = setOf(
        ".git", "build", "target", ".gradle", "node_modules", "__pycache__", ".mars_logs",
        "usr", "workstation_snapshots", ".snapshots", "quant_vault", ".cache", ".venv", "venv",
    )
    val SKIP_BINARY_EXTENSIONS: Set<String> = setOf(
        "so", "jar", "apk", "dex", "zip", "gz", "tar", "xz", "bz2", "7z",
        "png", "jpg", "jpeg", "webp", "gif", "bmp", "ico",
        "mp3", "wav", "ogg", "pcm", "m4a", "mp4",
        "onnx", "mkb", "db", "db-wal", "db-shm", "sqlite",
        "pdf", "docx", "xlsx", "pptx", "class", "o", "a", "bin", "exe",
    )

    fun globToRegex(glob: String): Regex {
        val sb = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            when (val ch = glob[i]) {
                '*' -> {
                    if (i + 1 < glob.length && glob[i + 1] == '*') {
                        if (i + 2 < glob.length && glob[i + 2] == '/') {
                            sb.append("(?:.*/)?")
                            i += 2
                        } else {
                            sb.append(".*")
                            i += 1
                        }
                    } else {
                        sb.append("[^/]*")
                    }
                }
                '?' -> sb.append("[^/]")
                '.', '(', ')', '+', '|', '^', '$', '@', '%', '[', ']', '{', '}', '\\' -> sb.append('\\').append(ch)
                else -> sb.append(ch)
            }
            i++
        }
        sb.append('$')
        return Regex(sb.toString())
    }

    fun isLikelyBinaryFile(file: File): Boolean {
        val ext = file.extension.lowercase(Locale.ROOT)
        return ext in SKIP_BINARY_EXTENSIONS
    }

    fun parsePatchEdits(rawJson: String): List<PatchEdit>? {
        val list = runCatching { StrictJsonCodec().parse(rawJson.trim()) as? List<*> }.getOrNull() ?: return null
        if (list.isEmpty()) return null
        return list.mapNotNull { entry ->
            val obj = entry as? Map<*, *> ?: return null
            val oldText = obj["old_text"] as? String ?: return null
            val newText = obj["new_text"] as? String ?: return null
            PatchEdit(oldText, newText)
        }.takeIf { it.size == list.size }
    }

    /**
     * UTF-8 safe command output truncation preserving at most [headBytes] (2 KB) at the start
     * and [tailBytes] (6 KB) at the end, plus an explicit count of omitted lines and bytes.
     */
    fun truncateCommandOutput(
        raw: String,
        headBytes: Int = OUTPUT_HEAD_BYTES,
        tailBytes: Int = OUTPUT_TAIL_BYTES,
    ): String {
        require(headBytes >= 0 && tailBytes >= 0)
        val totalBytes = raw.toByteArray(StandardCharsets.UTF_8).size
        if (totalBytes <= headBytes + tailBytes) return raw

        var headEndIdx = 0
        var headAcc = 0
        while (headEndIdx < raw.length) {
            val cp = raw.codePointAt(headEndIdx)
            val cpLen = Character.charCount(cp)
            val utf8Len = utf8ByteLength(cp)
            if (headAcc + utf8Len > headBytes) break
            headAcc += utf8Len
            headEndIdx += cpLen
        }

        var tailStartIdx = raw.length
        var tailAcc = 0
        while (tailStartIdx > headEndIdx) {
            val cp = raw.codePointBefore(tailStartIdx)
            val cpLen = Character.charCount(cp)
            val utf8Len = utf8ByteLength(cp)
            if (tailAcc + utf8Len > tailBytes) break
            tailAcc += utf8Len
            tailStartIdx -= cpLen
        }

        val middle = raw.substring(headEndIdx, tailStartIdx)
        val omittedBytes = (totalBytes - headAcc - tailAcc).coerceAtLeast(0)
        val omittedLines = middle.count { it == '\n' } + if (middle.isNotEmpty()) 1 else 0
        val headStr = raw.substring(0, headEndIdx)
        val tailStr = raw.substring(tailStartIdx)
        return "$headStr\n... [输出已截断：省略约 $omittedLines 行 / $omittedBytes 字节] ...\n$tailStr"
    }

    fun utf8ByteLength(codePoint: Int): Int = when {
        codePoint <= 0x7F -> 1
        codePoint <= 0x7FF -> 2
        codePoint <= 0xFFFF -> 3
        else -> 4
    }
}
