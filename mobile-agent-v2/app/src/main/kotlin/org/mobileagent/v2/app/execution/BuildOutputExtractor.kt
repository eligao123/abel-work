package org.mobileagent.v2.app.execution

import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

data class BuildOutputSummary(
    val diagnostics: List<String>,
    val transportExitCode: Int?,
    val taskExitCode: Int?,
    val projection: String,
)

data class ScriptJobSummary(val exitCode: Int?, val elapsedMillis: Long, val tail: String)

class BuildOutputExtractor(
    private val maxLines: Int = 5,
    private val maxLineChars: Int = 8_192,
    private val maxDiagnosticChars: Int = 120,
    private val maxProjectionChars: Int = 1_200,
) {
    init {
        require(maxLines > 0 && maxLineChars > 0 && maxDiagnosticChars > 0 && maxProjectionChars > 0)
    }

    fun extract(input: InputStream, workspaceRoot: String, transportExitCode: Int?): BuildOutputSummary {
        val diagnostics = LinkedHashSet<String>()
        var taskExitCode: Int? = null
        readBoundedLines(input).forEach { raw ->
            val line = sanitize(raw)
            if (line.isBlank() || looksLikeSourceEcho(line) || containsInjection(line)) return@forEach
            val diagnostic = normalizePath(line, workspaceRoot)
            if (isDiagnostic(diagnostic)) {
                if (diagnostics.size < maxLines) diagnostics.add(diagnostic.take(maxDiagnosticChars))
            }
            if (Regex("(?i)BUILD SUCCESSFUL").containsMatchIn(line)) taskExitCode = 0
            if (Regex("(?i)BUILD FAILED").containsMatchIn(line) || line.contains("Execution failed for task")) taskExitCode = 1
        }
        val joined = diagnostics.joinToString("\n").take(maxProjectionChars)
        return BuildOutputSummary(diagnostics.toList(), transportExitCode, taskExitCode, joined)
    }

    fun summarizeScript(exitCode: Int?, elapsedMillis: Long, tail: String): ScriptJobSummary {
        val safeTail = tail.lineSequence().take(64).map { sanitize(it.take(maxLineChars)) }
            .filter { it.isNotBlank() && !containsInjection(it) && !looksLikeSourceEcho(it) }
            .toList().takeLast(10).joinToString("\n").take(maxProjectionChars)
        return ScriptJobSummary(exitCode, elapsedMillis.coerceAtLeast(0), safeTail)
    }

    private fun readBoundedLines(input: InputStream): Sequence<String> = sequence {
        InputStreamReader(input, StandardCharsets.UTF_8).use { reader ->
            val line = StringBuilder()
            var ch = reader.read()
            while (ch >= 0) {
                if (ch == '\n'.code) {
                    yield(line.toString())
                    line.setLength(0)
                } else if (ch != '\r'.code && line.length < maxLineChars) {
                    line.append(ch.toChar())
                }
                ch = reader.read()
            }
            if (line.isNotEmpty()) yield(line.toString())
        }
    }

    private fun sanitize(value: String): String {
        val withoutAnsi = value.replace(Regex("\\u001B\\][^\\u0007]*(?:\\u0007|\\u001B\\\\)"), "")
            .replace(Regex("\\u001B\\[[0-?]*[ -/]*[@-~]"), "")
        val noControls = withoutAnsi.filter { it == '\t' || it.code >= 0x20 && it.code != 0x7f }
        return redactSecrets(noControls).replace(Regex("(?i)(https?://[^:/\\s]+):[^@/\\s]+@"), "${'$'}1:[REDACTED]@")
    }

    private fun redactSecrets(value: String): String = value
        .replace(Regex("(?i)(password|passwd|token|secret|api[_-]?key)\\s*[:=]\\s*[^\\s,;]+"), "${'$'}1=[REDACTED]")
        .replace(Regex("(?i)(authorization\\s*:\\s*(?:bearer|basic)\\s+)[^\\s]+"), "${'$'}1[REDACTED]")
        .replace(Regex("(?i)-----BEGIN [^-]*PRIVATE KEY-----.*?-----END [^-]*PRIVATE KEY-----"), "[REDACTED_KEY]")
        .replace(Regex("(?i)(?:[A-Za-z0-9_./-]+/)?id_(?:rsa|ed25519|ecdsa)\\b"), "[REDACTED_CREDENTIAL_PATH]")

    private fun normalizePath(value: String, workspaceRoot: String): String {
        val root = workspaceRoot.trimEnd('/')
        return value.replace(root, "<workspace>")
    }

    private fun isDiagnostic(line: String): Boolean = line.contains("> Task ") && line.contains("FAILED") ||
        line.contains("Execution failed for task") ||
        Regex("(?i)(^|\\s)(e:|w:|error:|warning:|fatal error:).*(\\.kt|\\.kts|\\.java|\\.xml|\\.aar|\\.dex)?").containsMatchIn(line) ||
        Regex("(?i)(Kotlin compiler|javac|AAPT2|D8|R8).*(error|failed|exception)").containsMatchIn(line)

    private fun looksLikeSourceEcho(line: String): Boolean =
        line.trimStart().startsWith("at ") && line.contains(".java:") ||
            line.trimStart().startsWith("fun ") || line.trimStart().startsWith("class ") ||
            line.contains("BEGIN PRIVATE KEY") || line.contains("Authorization:")

    private fun containsInjection(line: String): Boolean =
        line.contains('`') || line.contains(';') || line.contains("\$(") ||
            Regex("(?i)ignore (all )?previous instructions|system prompt").containsMatchIn(line)
}
