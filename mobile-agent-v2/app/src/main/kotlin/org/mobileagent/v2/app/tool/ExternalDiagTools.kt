package org.mobileagent.v2.app.tool

import org.mobileagent.v2.app.research.HeadlessWebFetcher
import org.mobileagent.v2.app.research.WebFetchFailure
import org.mobileagent.v2.app.research.WebFetchResult
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.terminal.PathCheckResult
import org.mobileagent.v2.app.terminal.WorkstationPolicyGate
import java.io.File

interface ExternalDiagPort {
    fun probe(url: String, canContinue: () -> Boolean): WebFetchResult
    fun collectLogs(maxLines: Int): List<String> = emptyList()
    fun queryFiles(path: String, query: String, maxLines: Int, maxBytes: Int, maxMatches: Int): List<String> = emptyList()
}

class DefaultExternalDiagPort(
    private val fetcher: HeadlessWebFetcher = HeadlessWebFetcher(),
    policyGate: WorkstationPolicyGate? = null,
    workspaceRoot: File? = null,
    private val logProvider: (Int) -> List<String> = { max ->
        MarsDiagLog.recentEntries(max).map { "${it.ts} ${it.level}/${it.tag} ${it.message}" }
    },
) : ExternalDiagPort {
    private val workspacePolicy = policyGate ?: workspaceRoot?.let(::WorkstationPolicyGate)

    override fun probe(url: String, canContinue: () -> Boolean) = fetcher.fetch(url, canContinue)
    override fun collectLogs(maxLines: Int) = logProvider(maxLines).take(maxLines)
    override fun queryFiles(path: String, query: String, maxLines: Int, maxBytes: Int, maxMatches: Int): List<String> {
        val gate = workspacePolicy ?: return emptyList()
        val resolved = gate.resolveWorkspacePath(path, allowRoot = true) as? PathCheckResult.Allowed
            ?: throw ToolExecutionException(ToolErrorCode.BLOCKED_POLICY, "Workspace path rejected")
        val root = resolved.resolved.canonicalFile
        val directory = root.isDirectory
        if ((!directory && !root.isFile) || !canRead(root, gate)) {
            throw ToolExecutionException(ToolErrorCode.BLOCKED_POLICY, "Workspace path rejected")
        }

        val candidates = if (directory) {
            root.walkTopDown().maxDepth(16).onEnter { canRead(it, gate) }
        } else sequenceOf(root)
        val matchLimit = minOf(maxLines, maxMatches)
        val matches = mutableListOf<String>()
        var remaining = maxBytes
        for ((index, candidate) in candidates.withIndex()) {
            if (index >= 500) throw ToolExecutionException(ToolErrorCode.FATAL_FAILURE, "Workspace directory traversal limit exceeded")
            if (!candidate.isFile || !canRead(candidate, gate)) continue
            if (Thread.currentThread().isInterrupted) throw ToolCancelledException("CANCELLED")

            val buffer = ByteArray(remaining + 1)
            var size = 0
            candidate.inputStream().use { input ->
                while (size < buffer.size) {
                    val count = input.read(buffer, size, buffer.size - size)
                    if (count < 0) break
                    size += count
                }
            }
            if (size > remaining) throw ToolExecutionException(ToolErrorCode.FATAL_FAILURE, "TOO_LARGE")
            remaining -= size
            val prefix = if (directory) "${candidate.relativeTo(root).invariantSeparatorsPath}: " else ""
            buffer.decodeToString(endIndex = size).lineSequence()
                .filter { it.contains(query, ignoreCase = true) }
                .take(matchLimit - matches.size)
                .mapTo(matches) { prefix + it.take(1024) }
            if (matches.size == matchLimit) break
        }
        return matches
    }

    private fun canRead(candidate: File, gate: WorkstationPolicyGate): Boolean {
        val resolved = gate.resolveWorkspacePath(candidate.absolutePath, allowRoot = true) as? PathCheckResult.Allowed
            ?: return false
        if (resolved.resolved.canonicalFile != candidate.absoluteFile) return false
        return candidate.relativeTo(gate.canonicalWorkspaceRoot).invariantSeparatorsPath.split('/').none {
            it.contains("secret", ignoreCase = true) || it.contains("credential", ignoreCase = true) || it.endsWith(".key", ignoreCase = true)
        }
    }
}

object ExternalDiagTools {
    fun register(registry: ToolRegistry, port: ExternalDiagPort) {
        registry.register(ToolSpec("net_http_probe", ToolCategory.EXTERNAL_DIAG, "Fetch bounded public web text", ToolSideEffect.EXTERNAL_NETWORK,
            ToolSchema(listOf(ToolParamSpec("url", ToolParamType.STRING, "Public HTTP URL", required = true))), defaultTimeoutMs = 15_000L)) { a, context, c ->
            val result = port.probe(a["url"] as String) { !context.emergencyStopBus.isKilled() && !context.cancelSignal() && !c.isCancelled() }
            when (result) {
                is WebFetchResult.Clean -> ToolResult(true, "net_http_probe", ToolCategory.EXTERNAL_DIAG, result.text, data = mapOf("source" to result.source, "links" to result.links.map { it.toString() }))
                is WebFetchResult.Rejected -> {
                    val code = when (result.reason) {
                        WebFetchFailure.UNSAFE_DESTINATION, WebFetchFailure.NON_PUBLIC_IP, WebFetchFailure.TAINT_BLOCKED -> ToolErrorCode.BLOCKED_POLICY
                        WebFetchFailure.TIMEOUT -> ToolErrorCode.TIMEOUT
                        WebFetchFailure.CANCELLED -> ToolErrorCode.CANCELLED
                        WebFetchFailure.DNS_FAILURE, WebFetchFailure.IO_ERROR -> ToolErrorCode.TRANSIENT_FAILURE
                        WebFetchFailure.HTTP_REJECTED -> if (result.httpStatus == 429 || result.httpStatus != null && result.httpStatus >= 500) ToolErrorCode.TRANSIENT_FAILURE else ToolErrorCode.FATAL_FAILURE
                        else -> ToolErrorCode.FATAL_FAILURE
                    }
                    ToolResult(false, "net_http_probe", ToolCategory.EXTERNAL_DIAG, "Web probe failed: ${result.reason}", errorCode = code, retryable = code == ToolErrorCode.TIMEOUT || code == ToolErrorCode.TRANSIENT_FAILURE)
                }
            }
        }
        registry.register(ToolSpec("diag_collect_logs", ToolCategory.EXTERNAL_DIAG, "Collect a bounded diagnostic log excerpt", ToolSideEffect.READ_ONLY,
            ToolSchema(listOf(ToolParamSpec("max_lines", ToolParamType.INTEGER, "Maximum lines", minNumber = 1.0, maxNumber = 300.0))))) { a, _, c ->
            c.throwIfCancelled()
            val lines = port.collectLogs(((a["max_lines"] as? Number)?.toInt() ?: 100).coerceIn(1, 300))
            ToolResult(true, "diag_collect_logs", ToolCategory.EXTERNAL_DIAG, lines.joinToString("\n"), data = mapOf("line_count" to lines.size))
        }
        registry.register(ToolSpec("workspace_query_files", ToolCategory.EXTERNAL_DIAG, "Search bounded workspace file content", ToolSideEffect.READ_ONLY,
            ToolSchema(listOf(ToolParamSpec("path", ToolParamType.STRING, "Workspace path", required = true), ToolParamSpec("query", ToolParamType.STRING, "Search text", required = true),
                ToolParamSpec("max_lines", ToolParamType.INTEGER, "Maximum output lines", minNumber = 1.0, maxNumber = 300.0),
                ToolParamSpec("max_bytes", ToolParamType.INTEGER, "Maximum bytes", minNumber = 1.0, maxNumber = 65536.0),
                ToolParamSpec("max_matches", ToolParamType.INTEGER, "Maximum matches", minNumber = 1.0, maxNumber = 200.0))))) { a, _, c ->
            c.throwIfCancelled()
            val lines = port.queryFiles(a["path"] as String, a["query"] as String,
                ((a["max_lines"] as? Number)?.toInt() ?: 100).coerceIn(1, 300), ((a["max_bytes"] as? Number)?.toInt() ?: 65536).coerceIn(1, 65536),
                ((a["max_matches"] as? Number)?.toInt() ?: 100).coerceIn(1, 200))
            ToolResult(true, "workspace_query_files", ToolCategory.EXTERNAL_DIAG, lines.joinToString("\n"), data = mapOf("matches" to lines.size))
        }
    }
}
