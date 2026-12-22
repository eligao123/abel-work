package org.mobileagent.v2.app.remote.tunnel

import java.util.Locale

internal enum class HostJobRiskTier {
    STANDARD,
    HIGH_RISK,
}

internal data class HostJobRiskAssessment(
    val tier: HostJobRiskTier,
    val reasons: List<String>,
) {
    val isHighRisk: Boolean get() = tier == HostJobRiskTier.HIGH_RISK

    override fun toString(): String =
        "HostJobRiskAssessment(tier=$tier, reasonCount=${reasons.size})"
}

/**
 * Deterministic static risk classifier for host jobs. It only inspects the explicit argument list
 * and working directory; nothing here executes commands or consults the network.
 */
internal object AbelHostJobRiskClassifier {
    private val DISK_TOOLS = setOf("dd", "fdisk", "parted")
    private val PRIVILEGE_TOOLS = setOf("sudo", "su", "doas")
    private val PERMISSION_TOOLS = setOf("chmod", "chown")
    private val SYSTEM_CONTROL_TOOLS = setOf("systemctl", "service", "reboot", "shutdown", "poweroff", "killall")
    private val UNIX_SHELLS = setOf("sh", "bash", "zsh", "dash", "fish")
    private val POWERSHELLS = setOf("powershell", "pwsh")
    private val CMD_SHELLS = setOf("cmd")
    private val GIT_OPTIONS_WITH_VALUE = setOf(
        "-C",
        "-c",
        "--git-dir",
        "--work-tree",
        "--namespace",
        "--super-prefix",
        "--config-env",
    )

    private val SYSTEM_SENSITIVE_PATH = Regex(
        """(?:^|[/\\=:])(?:etc|root|boot|dev)(?=[/\\]|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val SSH_PATH = Regex(
        """(?:^|[/\\=:])\.ssh(?=[/\\]|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val DOT_ENV_PATH = Regex(
        """(?:^|[/\\=:])\.env(?:$|[./\\-])""",
        RegexOption.IGNORE_CASE,
    )

    fun classify(argv: List<String>, cwd: String): HostJobRiskAssessment {
        val reasons = LinkedHashSet<String>()
        val tokens = argv.map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isNotEmpty()) {
            inspectCommand(tokens, reasons)
        }
        inspectSensitivePaths(argv, cwd, reasons)
        return if (reasons.isEmpty()) {
            HostJobRiskAssessment(HostJobRiskTier.STANDARD, emptyList())
        } else {
            HostJobRiskAssessment(HostJobRiskTier.HIGH_RISK, reasons.toList())
        }
    }

    private fun inspectCommand(tokens: List<String>, reasons: MutableSet<String>) {
        if (tokens.isEmpty()) return
        val executable = commandName(tokens.first())
        val args = tokens.drop(1)
        when {
            executable == "rm" -> inspectRm(args, reasons)
            executable == "rmdir" -> reasons += "包含删除目录操作"
            executable == "shred" || executable == "truncate" -> reasons += "包含覆盖或销毁文件内容操作"
            executable in DISK_TOOLS || executable.startsWith("mkfs") ->
                reasons += "包含磁盘或分区写入操作"
            executable in PRIVILEGE_TOOLS -> reasons += "包含提权操作"
            executable in PERMISSION_TOOLS -> inspectPermissionTool(executable, args, reasons)
            executable in SYSTEM_CONTROL_TOOLS -> reasons += "包含系统服务或电源控制操作"
            executable == "kill" -> {
                if (isForceKill(args)) reasons += "包含强制终止进程操作"
            }
            executable == "git" -> inspectGit(args, reasons)
            executable in UNIX_SHELLS -> {
                if (hasUnixInlineShellFlag(args)) reasons += "包含通过命令行间接执行操作"
            }
            executable in POWERSHELLS -> {
                if (hasPowerShellInlineFlag(args)) reasons += "包含通过命令行间接执行操作"
            }
            executable in CMD_SHELLS -> {
                if (hasCmdInlineFlag(args)) reasons += "包含通过命令行间接执行操作"
            }
            executable == "eval" -> inspectEval(args, reasons)
            executable == "xargs" -> inspectXargs(args, reasons)
        }
    }

    private fun inspectRm(args: List<String>, reasons: MutableSet<String>) {
        val recursive = args.any { arg ->
            arg == "--recursive" || isShortFlagWithLetter(arg, 'r') || isShortFlagWithLetter(arg, 'R')
        }
        val force = args.any { arg ->
            arg == "--force" || isShortFlagWithLetter(arg, 'f')
        }
        if (recursive) reasons += "包含递归删除操作"
        if (force) reasons += "包含强制删除操作"
        if (!recursive && !force) reasons += "包含删除文件操作"
    }

    private fun inspectPermissionTool(executable: String, args: List<String>, reasons: MutableSet<String>) {
        val recursive = args.any { arg -> arg == "--recursive" || isShortFlagWithLetter(arg, 'R') }
        reasons += if (executable == "chown") {
            "包含修改文件归属操作"
        } else {
            "包含修改文件权限操作"
        }
        if (recursive) reasons += "包含递归修改文件权限或归属操作"
    }

    private fun isForceKill(args: List<String>): Boolean {
        for (index in args.indices) {
            val arg = args[index]
            if (arg == "-9") return true
            if (arg.equals("-KILL", ignoreCase = true) || arg.equals("-SIGKILL", ignoreCase = true)) return true
            if ((arg == "-s" || arg == "-n") && args.getOrNull(index + 1) == "9") return true
        }
        return false
    }

    private fun inspectGit(args: List<String>, reasons: MutableSet<String>) {
        var index = 0
        while (index < args.size) {
            val token = args[index]
            if (token == "--") {
                index++
                break
            }
            if (token.startsWith("-")) {
                index += if (!token.contains("=") && token in GIT_OPTIONS_WITH_VALUE) 2 else 1
            } else {
                break
            }
        }
        val subcommand = args.getOrNull(index)?.lowercase(Locale.ROOT) ?: return
        val subArgs = args.drop(index + 1)
        when (subcommand) {
            "push" -> {
                val force = subArgs.any { arg ->
                    arg == "--force" ||
                        arg.startsWith("--force-with-lease") ||
                        isShortFlagWithLetter(arg, 'f')
                }
                if (force) reasons += "涉及强制推送代码"
            }
            "reset" -> {
                if (subArgs.any { it == "--hard" }) reasons += "会丢弃未提交的代码改动"
            }
            "clean" -> {
                val force = subArgs.any { arg ->
                    arg == "--force" || isShortFlagWithLetter(arg, 'f')
                }
                if (force) reasons += "包含强制清理未跟踪文件操作"
            }
        }
    }

    private fun hasUnixInlineShellFlag(args: List<String>): Boolean = args.any { arg ->
        if (!arg.startsWith("-") || arg.startsWith("--")) return@any false
        arg == "-c" || arg == "-lc" || isShortFlagWithLetter(arg, 'c')
    }

    private fun hasPowerShellInlineFlag(args: List<String>): Boolean = args.any { arg ->
        val lower = arg.lowercase(Locale.ROOT)
        lower == "-command" || lower.startsWith("-command:") || lower == "-c"
    }

    private fun hasCmdInlineFlag(args: List<String>): Boolean = args.any { arg ->
        arg.equals("/c", ignoreCase = true) || arg.equals("/k", ignoreCase = true)
    }

    private fun inspectEval(args: List<String>, reasons: MutableSet<String>) {
        reasons += "包含动态拼接命令执行"
        val embedded = args.flatMap { it.split(WHITESPACE) }.filter { it.isNotBlank() }
        if (embedded.isNotEmpty()) {
            val nestedReasons = LinkedHashSet<String>()
            inspectCommand(embedded, nestedReasons)
            reasons += nestedReasons
        }
    }

    private fun inspectXargs(args: List<String>, reasons: MutableSet<String>) {
        var index = 0
        while (index < args.size) {
            val token = args[index]
            if (token == "--") {
                index++
                break
            }
            if (!token.startsWith("-")) break
            index += if (!token.contains("=") && token in XARGS_OPTIONS_WITH_VALUE) 2 else 1
        }
        val nested = args.drop(index)
        if (nested.isEmpty()) return
        val before = reasons.size
        inspectCommand(nested, reasons)
        if (reasons.size > before) {
            reasons += "包含批量执行危险操作"
        }
    }

    private fun inspectSensitivePaths(argv: List<String>, cwd: String, reasons: MutableSet<String>) {
        var systemPath = false
        var secretPath = false
        val candidates = buildList {
            add(cwd)
            addAll(argv)
        }
        for (candidate in candidates) {
            if (candidate.isBlank()) continue
            val normalized = candidate.replace('\\', '/')
            if (SYSTEM_SENSITIVE_PATH.containsMatchIn(normalized)) systemPath = true
            if (SSH_PATH.containsMatchIn(normalized) ||
                normalized.contains("id_rsa", ignoreCase = true) ||
                DOT_ENV_PATH.containsMatchIn(normalized)
            ) {
                secretPath = true
            }
            if (systemPath && secretPath) break
        }
        if (systemPath) reasons += "涉及系统关键目录"
        if (secretPath) reasons += "涉及私钥或环境配置文件"
    }

    private fun isShortFlagWithLetter(arg: String, letter: Char): Boolean {
        if (!arg.startsWith("-") || arg.startsWith("--") || arg.length < 2) return false
        return arg.drop(1).any { it == letter }
    }

    private fun commandName(raw: String): String {
        val normalized = raw.trim().replace('\\', '/')
        val lastSegment = normalized.substringAfterLast('/').lowercase(Locale.ROOT)
        return lastSegment.removeSuffix(".exe")
    }

    private val WHITESPACE = Regex("""\s+""")
    private val XARGS_OPTIONS_WITH_VALUE = setOf("-a", "-d", "-E", "-I", "-L", "-l", "-n", "-P", "-s")
}
