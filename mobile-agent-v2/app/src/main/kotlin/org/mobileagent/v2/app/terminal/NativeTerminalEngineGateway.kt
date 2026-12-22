package org.mobileagent.v2.app.terminal

import org.mobileagent.v2.marsnative.BootstrapExtractSummaryDto
import org.mobileagent.v2.marsnative.NativeEnvVar
import org.mobileagent.v2.marsnative.NativeExitStatus
import org.mobileagent.v2.marsnative.NativeScreenLineDto
import org.mobileagent.v2.marsnative.NativeScreenSnapshotDto
import org.mobileagent.v2.marsnative.NativeScreenSpanDto
import org.mobileagent.v2.marsnative.NativeTerminalColorDto
import org.mobileagent.v2.marsnative.NativeTerminalConfig
import org.mobileagent.v2.marsnative.NativeTerminalException
import org.mobileagent.v2.marsnative.NativeTerminalSession
import org.mobileagent.v2.marsnative.extractBootstrapZip as nativeExtractBootstrapZip
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Production UniFFI implementation backed by unified `libmars_native.so`.
 *
 * Strictly defers native `.so` loading until the first background-thread session spawn or
 * bootstrap extraction; constructor invocation, `killAllActiveSessions()` when idle, and `close()`
 * when idle never touch JNA or load the Rust cdylib.
 */
class NativeTerminalEngineGateway : TerminalEngineGateway {

    private val activeSessions = ConcurrentHashMap<String, TerminalSessionHandle>()
    private val closed = AtomicBoolean(false)

    override fun spawnSession(config: TerminalSessionConfig): TerminalSessionHandle {
        ensureGatewayOpen()
        TerminalConfigValidator.validateConfig(config)

        val nativeConfig = NativeTerminalConfig(
            program = config.program,
            args = config.args.toList(),
            env = config.env.entries.map { (k, v) -> NativeEnvVar(key = k, value = v) },
            inheritEnv = config.inheritEnv,
            workingDir = config.workingDir,
            cols = config.cols.toUShort(),
            rows = config.rows.toUShort(),
            scrollbackLimit = config.scrollbackLimit.toUInt(),
        )
        val nativeSession = runNative { NativeTerminalSession.spawn(nativeConfig) }
        val sessionId = "term_" + UUID.randomUUID().toString().replace("-", "").take(12)
        val handle = ManagedNativeSession(
            sessionId = sessionId,
            nativeSession = nativeSession,
            onClosed = { activeSessions.remove(sessionId) },
        )
        activeSessions[sessionId] = handle
        if (closed.get()) {
            // Gateway closed concurrently while spawning: immediately kill and detach.
            activeSessions.remove(sessionId)
            runCatching { handle.killProcessGroup() }
            runCatching { handle.close() }
            throw TerminalGatewayException(
                code = TerminalErrorCode.SESSION_CLOSED,
                userMessage = "终端引擎已关闭",
            )
        }
        return handle
    }

    override fun extractBootstrapZip(
        zipPath: String,
        targetUsrDir: String,
    ): BootstrapExtractSummary {
        ensureGatewayOpen()
        TerminalConfigValidator.validateBootstrapPaths(zipPath, targetUsrDir)
        val dto = runNative { nativeExtractBootstrapZip(zipPath.trim(), targetUsrDir.trim()) }
        return dto.toDomain()
    }

    override fun activeSessionCount(): Int = activeSessions.size

    override fun killAllActiveSessions(): Int {
        if (activeSessions.isEmpty()) {
            return 0
        }
        val snapshot = activeSessions.entries.toList()
        var killed = 0
        for ((id, handle) in snapshot) {
            if (activeSessions.remove(id, handle)) {
                runCatching { handle.killProcessGroup() }
                runCatching { handle.close() }
                killed += 1
            }
        }
        return killed
    }

    override fun close() {
        closed.set(true)
        killAllActiveSessions()
    }

    internal fun registerSessionForTest(handle: TerminalSessionHandle) {
        activeSessions[handle.sessionId] = handle
    }

    private fun ensureGatewayOpen() {
        if (closed.get()) {
            throw TerminalGatewayException(
                code = TerminalErrorCode.SESSION_CLOSED,
                userMessage = "终端引擎已关闭",
            )
        }
    }

    private class ManagedNativeSession(
        override val sessionId: String,
        private val nativeSession: NativeTerminalSession,
        private val onClosed: () -> Unit,
    ) : TerminalSessionHandle {

        private val sessionClosed = AtomicBoolean(false)

        override fun writeInput(data: ByteArray): Long {
            ensureOpen()
            if (data.isEmpty()) return 0L
            return runNative { nativeSession.writeInput(data).toLong() }
        }

        override fun resize(cols: Int, rows: Int) {
            ensureOpen()
            TerminalConfigValidator.validateDimensions(cols, rows)
            runNative { nativeSession.resize(cols.toUShort(), rows.toUShort()) }
        }

        override fun tryWait(): TerminalExitStatus? {
            ensureOpen()
            return runNative { nativeSession.tryWait()?.toDomain() }
        }

        override fun plainTextSnapshot(maxLines: Int): String {
            ensureOpen()
            if (maxLines < 0) {
                throw TerminalGatewayException(
                    code = TerminalErrorCode.INVALID_CONFIG,
                    userMessage = "快照行数上限不能为负数：$maxLines",
                )
            }
            return runNative { nativeSession.plainTextSnapshot(maxLines.toUInt()) }
        }

        override fun screenSnapshot(): TerminalScreenSnapshot {
            ensureOpen()
            return runNative { nativeSession.screenSnapshot().toDomain() }
        }

        override fun killProcessGroup(): TerminalExitStatus {
            ensureOpen()
            return runNative { nativeSession.killProcessGroup().toDomain() }
        }

        override fun close() {
            if (sessionClosed.compareAndSet(false, true)) {
                onClosed()
                runCatching { nativeSession.killProcessGroup() }
                runCatching { nativeSession.close() }
            }
        }

        private fun ensureOpen() {
            if (sessionClosed.get()) {
                throw TerminalGatewayException(
                    code = TerminalErrorCode.SESSION_CLOSED,
                    userMessage = "终端会话已关闭",
                )
            }
        }
    }

    companion object {
        private const val MAX_SANITIZED_DETAIL_CHARS = 160

        private inline fun <T> runNative(block: () -> T): T = try {
            block()
        } catch (e: NativeTerminalException) {
            throw mapNativeTerminalException(e)
        } catch (e: UnsatisfiedLinkError) {
            throw TerminalGatewayException(
                code = TerminalErrorCode.NATIVE_LIBRARY_UNAVAILABLE,
                userMessage = "原生终端库 libmars_native.so 不可用（需 arm64-v8a 设备与已构建产物）",
                cause = e,
            )
        } catch (e: NoClassDefFoundError) {
            throw TerminalGatewayException(
                code = TerminalErrorCode.NATIVE_LIBRARY_UNAVAILABLE,
                userMessage = "JNA 或原生绑定不可用",
                cause = e,
            )
        }

        internal fun mapNativeTerminalException(
            e: NativeTerminalException,
        ): TerminalGatewayException = when (e) {
            is NativeTerminalException.InvalidConfig ->
                TerminalGatewayException(
                    TerminalErrorCode.INVALID_CONFIG,
                    "终端配置非法: ${sanitizeDetail(e.detail)}",
                    e,
                )
            is NativeTerminalException.PtyFailed ->
                TerminalGatewayException(
                    TerminalErrorCode.PTY_FAILED,
                    "伪终端操作失败: ${sanitizeDetail(e.detail)}",
                    e,
                )
            is NativeTerminalException.SpawnFailed ->
                TerminalGatewayException(
                    TerminalErrorCode.SPAWN_FAILED,
                    "子进程启动失败: ${sanitizeDetail(e.detail)}",
                    e,
                )
            is NativeTerminalException.IoFailed ->
                TerminalGatewayException(
                    TerminalErrorCode.IO_FAILED,
                    "终端读写失败: ${sanitizeDetail(e.detail)}",
                    e,
                )
            is NativeTerminalException.SecurityViolation ->
                TerminalGatewayException(
                    TerminalErrorCode.SECURITY_VIOLATION,
                    "安全校验已拒止: ${sanitizeDetail(e.detail)}",
                    e,
                )
            is NativeTerminalException.BootstrapLimitExceeded ->
                TerminalGatewayException(
                    TerminalErrorCode.BOOTSTRAP_LIMIT_EXCEEDED,
                    "引导包超出安全体积或条目上限: ${sanitizeDetail(e.detail)}",
                    e,
                )
            is NativeTerminalException.BootstrapInvalidFormat ->
                TerminalGatewayException(
                    TerminalErrorCode.BOOTSTRAP_INVALID_FORMAT,
                    "引导包格式无效: ${sanitizeDetail(e.detail)}",
                    e,
                )
            is NativeTerminalException.InternalState ->
                TerminalGatewayException(
                    TerminalErrorCode.INTERNAL_ERROR,
                    "终端内部状态异常",
                    e,
                )
        }

        internal fun sanitizeDetail(raw: String?): String {
            val normalized = raw.orEmpty()
                .removePrefix("detail=")
                .replace(Regex("[\\u0000-\\u001F\\u007F]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            // Drop any embedded stack-trace tail if present.
            val noStack = normalized.substringBefore(" stack backtrace:").trim()
            return noStack.take(MAX_SANITIZED_DETAIL_CHARS)
        }

        private fun NativeExitStatus.toDomain(): TerminalExitStatus = TerminalExitStatus(
            code = code,
            signal = signal,
            success = success,
        )

        private fun NativeTerminalColorDto.toDomain(): TerminalColorStyle = when (this) {
            is NativeTerminalColorDto.Default -> TerminalColorStyle.Default
            is NativeTerminalColorDto.Indexed -> TerminalColorStyle.Indexed(index.toInt())
            is NativeTerminalColorDto.Rgb -> TerminalColorStyle.Rgb(r.toInt(), g.toInt(), b.toInt())
        }

        private fun NativeScreenSpanDto.toDomain(): TerminalScreenSpan = TerminalScreenSpan(
            text = text,
            fg = fg.toDomain(),
            bg = bg.toDomain(),
            bold = bold,
            italic = italic,
            underline = underline,
            inverse = inverse,
        )

        private fun NativeScreenLineDto.toDomain(): TerminalScreenLine = TerminalScreenLine(
            row = row.toInt(),
            text = text,
            spans = spans.map { it.toDomain() },
        )

        private fun NativeScreenSnapshotDto.toDomain(): TerminalScreenSnapshot =
            TerminalScreenSnapshot(
                dirtyVersion = dirtyVersion.toLong(),
                cols = cols.toInt(),
                rows = rows.toInt(),
                lines = lines.map { it.toDomain() },
            )

        private fun BootstrapExtractSummaryDto.toDomain(): BootstrapExtractSummary =
            BootstrapExtractSummary(
                filesExtracted = filesExtracted.toLong(),
                symlinksCreated = symlinksCreated.toLong(),
                executablesChmodded = executablesChmodded.toLong(),
                totalBytes = totalBytes.toLong(),
            )
    }
}
