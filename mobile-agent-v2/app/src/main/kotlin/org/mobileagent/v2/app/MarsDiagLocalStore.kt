package org.mobileagent.v2.app

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Appends redacted Mars diagnostics to a bounded, workspace-local JSONL file. */
internal class MarsDiagLocalStore(private val file: File) {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mars-diag-local-store").apply { isDaemon = true }
    }

    fun append(entry: MarsDiagLog.DiagEntry) {
        runCatching { executor.execute { runCatching { appendSynchronously(entry) } } }
    }

    internal fun flushForTesting() {
        runCatching { executor.submit {}.get(5, TimeUnit.SECONDS) }
    }

    internal fun appendSynchronouslyForTesting(entry: MarsDiagLog.DiagEntry) {
        runCatching { appendSynchronously(entry) }
    }

    private fun appendSynchronously(entry: MarsDiagLog.DiagEntry) {
        file.parentFile?.mkdirs()
        file.appendText(encode(entry) + "\n", Charsets.UTF_8)
        if (file.length() > MAX_BYTES || file.useLines(Charsets.UTF_8) { it.count() } > MAX_LINES) {
            val latest = file.readLines(Charsets.UTF_8).takeLast(RETAIN_LINES)
            file.writeText(latest.joinToString(separator = "\n", postfix = if (latest.isEmpty()) "" else "\n"), Charsets.UTF_8)
        }
    }

    private fun encode(entry: MarsDiagLog.DiagEntry): String =
        "{\"ts\":${quote(entry.ts)},\"level\":${quote(entry.level)}," +
            "\"tag\":${quote(entry.tag)},\"event\":${quote(entry.event)},\"message\":${quote(entry.message)}}"

    private fun quote(value: String): String = buildString(value.length + 2) {
        append('"')
        value.forEach { char ->
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char < ' ') append(String.format(java.util.Locale.ROOT, "\\u%04x", char.code)) else append(char)
            }
        }
        append('"')
    }

    private companion object {
        const val MAX_BYTES = 128 * 1024L
        const val MAX_LINES = 400
        const val RETAIN_LINES = 250
    }
}
