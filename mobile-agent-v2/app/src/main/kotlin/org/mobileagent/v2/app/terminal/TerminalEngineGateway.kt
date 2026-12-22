package org.mobileagent.v2.app.terminal

/**
 * Pure Kotlin contract over the Rust `terminal-core` engine (via unified `libmars_native.so`),
 * keeping zero Android or JNA dependencies so all JVM unit tests run without loading `.so`.
 */
enum class TerminalErrorCode {
    INVALID_CONFIG,
    PTY_FAILED,
    SPAWN_FAILED,
    IO_FAILED,
    SECURITY_VIOLATION,
    BOOTSTRAP_LIMIT_EXCEEDED,
    BOOTSTRAP_INVALID_FORMAT,
    SESSION_CLOSED,
    NATIVE_LIBRARY_UNAVAILABLE,
    INTERNAL_ERROR,
}

class TerminalGatewayException(
    val code: TerminalErrorCode,
    val userMessage: String,
    cause: Throwable? = null,
) : RuntimeException("${code.name}: $userMessage", cause)

data class TerminalSessionConfig(
    val program: String,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val inheritEnv: Boolean = true,
    val workingDir: String? = null,
    val cols: Int = DEFAULT_COLS,
    val rows: Int = DEFAULT_ROWS,
    val scrollbackLimit: Int = DEFAULT_SCROLLBACK_LIMIT,
) {
    companion object {
        const val DEFAULT_COLS = 80
        const val DEFAULT_ROWS = 24
        const val MAX_COLS = 512
        const val MAX_ROWS = 256
        const val DEFAULT_SCROLLBACK_LIMIT = 2_000
        const val MAX_SCROLLBACK_LIMIT = 10_000
    }
}

object TerminalConfigValidator {
    fun validateDimensions(cols: Int, rows: Int) {
        if (cols !in 1..TerminalSessionConfig.MAX_COLS) {
            throw TerminalGatewayException(
                code = TerminalErrorCode.INVALID_CONFIG,
                userMessage = "终端列数非法：$cols（允许范围 1..${TerminalSessionConfig.MAX_COLS}）",
            )
        }
        if (rows !in 1..TerminalSessionConfig.MAX_ROWS) {
            throw TerminalGatewayException(
                code = TerminalErrorCode.INVALID_CONFIG,
                userMessage = "终端行数非法：$rows（允许范围 1..${TerminalSessionConfig.MAX_ROWS}）",
            )
        }
    }

    fun validateConfig(config: TerminalSessionConfig) {
        if (config.program.isBlank() || config.program.contains('\u0000')) {
            throw TerminalGatewayException(
                code = TerminalErrorCode.INVALID_CONFIG,
                userMessage = "终端可执行程序路径不能为空且不得包含空字节",
            )
        }
        validateDimensions(config.cols, config.rows)
        if (config.scrollbackLimit !in 0..TerminalSessionConfig.MAX_SCROLLBACK_LIMIT) {
            throw TerminalGatewayException(
                code = TerminalErrorCode.INVALID_CONFIG,
                userMessage = "滚屏上限非法：${config.scrollbackLimit}（允许范围 0..${TerminalSessionConfig.MAX_SCROLLBACK_LIMIT}）",
            )
        }
        config.workingDir?.let { dir ->
            if (dir.isBlank() || dir.contains('\u0000')) {
                throw TerminalGatewayException(
                    code = TerminalErrorCode.INVALID_CONFIG,
                    userMessage = "工作目录不能为空白或包含空字节",
                )
            }
        }
        for (arg in config.args) {
            if (arg.contains('\u0000')) {
                throw TerminalGatewayException(
                    code = TerminalErrorCode.INVALID_CONFIG,
                    userMessage = "命令参数不得包含空字节",
                )
            }
        }
        for ((key, value) in config.env) {
            if (key.isEmpty() || key.contains('=') || key.contains('\u0000')) {
                throw TerminalGatewayException(
                    code = TerminalErrorCode.INVALID_CONFIG,
                    userMessage = "环境变量名非法",
                )
            }
            if (value.contains('\u0000')) {
                throw TerminalGatewayException(
                    code = TerminalErrorCode.INVALID_CONFIG,
                    userMessage = "环境变量值不得包含空字节",
                )
            }
        }
    }

    fun validateBootstrapPaths(zipPath: String, targetUsrDir: String) {
        if (zipPath.isBlank() || zipPath.contains('\u0000')) {
            throw TerminalGatewayException(
                code = TerminalErrorCode.INVALID_CONFIG,
                userMessage = "Bootstrap 压缩包路径非法",
            )
        }
        if (targetUsrDir.isBlank() || targetUsrDir.contains('\u0000')) {
            throw TerminalGatewayException(
                code = TerminalErrorCode.INVALID_CONFIG,
                userMessage = "Bootstrap 目标 usr 目录路径非法",
            )
        }
    }
}

data class TerminalExitStatus(
    val code: Int?,
    val signal: Int?,
    val success: Boolean,
)

sealed interface TerminalColorStyle {
    data object Default : TerminalColorStyle
    data class Indexed(val index: Int) : TerminalColorStyle
    data class Rgb(val r: Int, val g: Int, val b: Int) : TerminalColorStyle
}

data class TerminalScreenSpan(
    val text: String,
    val fg: TerminalColorStyle,
    val bg: TerminalColorStyle,
    val bold: Boolean,
    val italic: Boolean,
    val underline: Boolean,
    val inverse: Boolean,
)

data class TerminalScreenLine(
    val row: Int,
    val text: String,
    val spans: List<TerminalScreenSpan>,
)

data class TerminalScreenSnapshot(
    val dirtyVersion: Long,
    val cols: Int,
    val rows: Int,
    val lines: List<TerminalScreenLine>,
)

data class BootstrapExtractSummary(
    val filesExtracted: Long,
    val symlinksCreated: Long,
    val executablesChmodded: Long,
    val totalBytes: Long,
)

interface TerminalSessionHandle : AutoCloseable {
    val sessionId: String

    fun writeInput(data: ByteArray): Long

    fun resize(cols: Int, rows: Int)

    fun tryWait(): TerminalExitStatus?

    fun plainTextSnapshot(maxLines: Int = 200): String

    fun screenSnapshot(): TerminalScreenSnapshot

    fun killProcessGroup(): TerminalExitStatus

    override fun close()
}

interface TerminalEngineGateway : AutoCloseable {
    fun spawnSession(config: TerminalSessionConfig): TerminalSessionHandle

    fun extractBootstrapZip(zipPath: String, targetUsrDir: String): BootstrapExtractSummary

    fun activeSessionCount(): Int

    /**
     * Emergency-stop hook: kills every active PTY process group and clears the registry.
     * Safe and idempotent when no sessions exist; never triggers `.so` loading when idle.
     */
    fun killAllActiveSessions(): Int

    override fun close()
}
