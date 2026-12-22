package org.mobileagent.v2.app

import org.mobileagent.v2.app.terminal.PolicyDecision
import org.mobileagent.v2.app.terminal.WorkstationPolicyGate
import org.mobileagent.v2.app.terminal.WorkstationRiskTier
import org.mobileagent.v2.app.terminal.WorkstationToolCall
import java.io.File
import java.util.Locale

/**
 * Three-tier execution autonomy level across GUI (Mode 1) and Workstation engineering flows.
 *
 * Security invariants enforced regardless of tier:
 * - Financial payments, transfers, auto-debit agreements (L2_HIGH) require hardware biometric approval.
 * - CAPTCHA / human verification, FLAG_SECURE windows, passwords, and OTP fields are never bypassed.
 * - Gate 1 indirect prompt-injection locks (`sessionTaintLocked` / `taintEscalated`) force manual L2.
 * - Workspace path jail, sensitive credential blacklist, and Elder Care lock remain immutable.
 */
enum class MarsAutonomyLevel(
    val wireName: String,
    val labelZh: String,
    val shortBadgeZh: String,
) {
    SUPERVISED("supervised", "稳健确认（默认）", "稳健"),
    AUTO("auto", "自主自动（Auto）", "⚡ Auto"),
    FULL_ACCESS("full_access", "全权限实验（Full Access）", "⚠ Full"),
    ;

    companion object {
        fun fromWire(raw: String?): MarsAutonomyLevel =
            entries.firstOrNull { it.wireName.equals(raw?.trim(), ignoreCase = true) } ?: SUPERVISED
    }
}

enum class FullAccessDuration(
    val durationMs: Long,
    val labelZh: String,
) {
    MINUTES_30(30L * 60_000L, "30 分钟"),
    HOURS_2(120L * 60_000L, "2 小时"),
    SESSION_ONLY(-1L, "仅本次应用启动有效"),
}

object MarsAutonomyResolver {
    private const val AUTONOMY_MARKER = "[AUTONOMY="

    fun resolveEffective(
        configured: MarsAutonomyLevel,
        fullAccessExpiresAtMs: Long,
        sessionFullAccessActive: Boolean,
        nowMs: Long,
        developerToolsEnabled: Boolean,
        elderCare: Boolean,
    ): MarsAutonomyLevel {
        if (elderCare) return MarsAutonomyLevel.SUPERVISED
        if (configured != MarsAutonomyLevel.FULL_ACCESS) return configured
        if (!developerToolsEnabled) return MarsAutonomyLevel.SUPERVISED
        if (fullAccessExpiresAtMs == FullAccessDuration.SESSION_ONLY.durationMs) {
            return if (sessionFullAccessActive) MarsAutonomyLevel.FULL_ACCESS else MarsAutonomyLevel.AUTO
        }
        return if (fullAccessExpiresAtMs > 0L && nowMs < fullAccessExpiresAtMs) {
            MarsAutonomyLevel.FULL_ACCESS
        } else {
            MarsAutonomyLevel.AUTO
        }
    }

    fun remainingMinutes(fullAccessExpiresAtMs: Long, nowMs: Long): Int? {
        if (fullAccessExpiresAtMs <= 0L || nowMs >= fullAccessExpiresAtMs) return null
        val diffMs = fullAccessExpiresAtMs - nowMs
        return ((diffMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
    }

    fun guiGoalDirective(level: MarsAutonomyLevel): String? = when (level) {
        MarsAutonomyLevel.SUPERVISED -> null
        MarsAutonomyLevel.AUTO ->
            "[AUTONOMY=AUTO] Read app content, fill/submit non-payment forms, and send user-specified messages directly without routine confirmations; prefer saved preferences/highest-rated defaults; only ASK_USER when required recipient/content/address is genuinely missing; never bypass payment/CAPTCHA/login."
        MarsAutonomyLevel.FULL_ACCESS ->
            "[AUTONOMY=FULL_ACCESS] Execute end-to-end continuously with best defaults for optional choices; read apps, send user-specified messages, and submit non-payment forms directly; only pause for payment/CAPTCHA/login or truly missing recipient."
    }

    fun applyGuiAutonomyToGoal(
        goal: String,
        level: MarsAutonomyLevel,
        @Suppress("UNUSED_PARAMETER") isPurchase: Boolean,
    ): String {
        if (level == MarsAutonomyLevel.SUPERVISED) return goal
        val parts = mutableListOf(goal.trim())
        if (AUTONOMY_MARKER !in goal) {
            guiGoalDirective(level)?.let(parts::add)
        }
        return parts.joinToString("\n")
    }
}

data class WorkstationAutoDecision(
    val autoApprove: Boolean,
    val auditTag: String,
    val reason: String,
)

/**
 * Pure-Kotlin evaluator deciding whether a Workstation [WorkstationRiskTier.L2_HUMAN_APPROVAL]
 * call may be automatically approved under [MarsAutonomyLevel.AUTO] or [MarsAutonomyLevel.FULL_ACCESS].
 */
object WorkstationAutonomyEvaluator {

    private val CATASTROPHIC_BINARIES = setOf(
        "su", "sudo", "dd", "mkfs", "shutdown", "reboot", "halt", "poweroff",
        "mount", "umount", "fdisk", "parted", "insmod", "rmmod", "setenforce",
        "iptables", "pm", "am",
    )

    private val AUTO_EXCLUDED_BINARIES = CATASTROPHIC_BINARIES + setOf(
        "rm", "rmdir", "chmod", "chown", "kill", "pkill", "killall",
        "pkg", "apt", "apt-get", "dpkg", "pip", "pip3", "npm", "npx", "yarn", "pnpm",
        "curl", "wget", "ssh", "scp", "rsync", "nc", "ncat",
        "sh", "bash", "zsh", "dash", "eval", "exec", "source",
    )

    private val SAFE_AUTO_DEV_BINARIES = setOf(
        "mkdir", "cp", "mv", "touch", "cat", "head", "tail", "wc", "sort", "uniq",
        "grep", "egrep", "fgrep", "rg", "find", "echo", "printf", "ls", "pwd",
        "which", "env", "true", "false", "test", "[", "diff", "cut", "tr", "sed", "awk",
        "python3", "python", "pytest", "node", "rustc", "cargo",
        "javac", "aapt2", "d8", "apksigner", "zipalign", "clang", "make", "gradlew", "git",
    )

    private val SAFE_AUTO_GIT_SUBCOMMANDS = setOf(
        "init", "status", "diff", "log", "show", "add", "commit",
        "branch", "checkout", "switch", "stash", "rev-parse", "tag", "ls-files",
    )

    fun evaluate(
        level: MarsAutonomyLevel,
        call: WorkstationToolCall,
        decision: PolicyDecision,
        sessionTaintLocked: Boolean,
    ): WorkstationAutoDecision {
        if (decision.tier != WorkstationRiskTier.L2_HUMAN_APPROVAL) {
            return WorkstationAutoDecision(false, "NOT_L2", "仅 L2 待审批调用需要自动放行判定")
        }
        // Permanent non-negotiable guardrails (apply even under FULL_ACCESS)
        if (decision.taintEscalated || sessionTaintLocked) {
            return WorkstationAutoDecision(false, "TAINT_LOCKED", "Gate 1 污点锁定期间禁止自动放行，必须人工 L2 审批")
        }
        if (decision.reasonCode.startsWith("PROTECTED_PATH_") || decision.reasonCode == "PROTECTED_SCOPE_SUBAGENT_WORKER") {
            return WorkstationAutoDecision(false, "PROTECTED_PATH", "受保护安全路径禁止自动放行")
        }

        val toolName = call.toolName.trim()
        if (toolName == WorkstationPolicyGate.TOOL_RUN_COMMAND) {
            val command = call.arguments["command"].orEmpty()
            if (WorkstationPolicyGate.referencesSensitiveAsset(command)) {
                return WorkstationAutoDecision(false, "SENSITIVE_ASSET", "触及敏感凭据/路径，禁止自动放行")
            }
            if (isCatastrophicCommand(command)) {
                return WorkstationAutoDecision(false, "CATASTROPHIC_COMMAND", "系统提权或毁灭性命令禁止自动放行")
            }
        }

        return when (level) {
            MarsAutonomyLevel.SUPERVISED ->
                WorkstationAutoDecision(false, "SUPERVISED", "稳健确认模式需人工审批")
            MarsAutonomyLevel.FULL_ACCESS ->
                WorkstationAutoDecision(true, "FULL_ACCESS_AUTO_APPROVED", "全权限实验模式自动放行工作区 L2 调用（已审计）")
            MarsAutonomyLevel.AUTO -> evaluateAutoTier(toolName, call.arguments)
        }
    }

    private fun evaluateAutoTier(toolName: String, args: Map<String, String>): WorkstationAutoDecision {
        if (toolName != WorkstationPolicyGate.TOOL_RUN_COMMAND) {
            return WorkstationAutoDecision(false, "AUTO_REQUIRES_L2", "Auto 模式仅自动放行工作区内本地开发命令")
        }
        val command = args["command"]?.trim().orEmpty()
        if (!isSafeAutoCompoundCommand(command)) {
            return WorkstationAutoDecision(false, "AUTO_REQUIRES_L2", "Auto 模式需人工确认网络下载/包安装/删除等命令")
        }
        return WorkstationAutoDecision(true, "AUTO_DEV_CMD_APPROVED", "Auto 模式自动放行工作区内本地开发命令（已审计）")
    }

    private fun isCatastrophicCommand(command: String): Boolean {
        val segments = splitCompoundSegments(command) ?: return true
        for (segment in segments) {
            val tokens = tokenizeSegment(segment) ?: return true
            if (tokens.isEmpty()) continue
            val headName = File(tokens[0]).name.lowercase(Locale.ROOT)
            if (headName in CATASTROPHIC_BINARIES || headName.startsWith("mkfs.")) {
                return true
            }
            if (headName == "rm") {
                val targets = tokens.drop(1).filterNot { it.startsWith("-") }
                if (targets.any { isEscapingOrRootPath(it) }) {
                    return true
                }
            }
        }
        return false
    }

    private fun isSafeAutoCompoundCommand(command: String): Boolean {
        if (command.isEmpty() || '\u0000' in command || '\n' in command || '\r' in command) return false
        if ("`" in command || "$(" in command || "\${" in command || "<(" in command || ">(" in command) {
            return false
        }
        val segments = splitCompoundSegments(command) ?: return false
        if (segments.isEmpty()) return false
        for (segment in segments) {
            if (WorkstationPolicyGate.referencesSensitiveAsset(segment)) return false
            val tokens = tokenizeSegment(segment) ?: return false
            if (tokens.isEmpty()) return false
            val cleanTokens = stripAndValidateRedirections(tokens) ?: return false
            if (cleanTokens.isEmpty()) return false

            val head = cleanTokens[0]
            val headName = File(head).name.lowercase(Locale.ROOT)
            if (head.contains('/') && head != "./gradlew") return false
            if (headName in AUTO_EXCLUDED_BINARIES || headName.startsWith("mkfs.")) return false
            if (headName !in SAFE_AUTO_DEV_BINARIES) return false

            val args = cleanTokens.drop(1)
            if (args.any { isEscapingOrSensitiveToken(it) }) return false
            if (headName == "git" && !isSafeAutoGitArgs(args)) return false
            if (headName == "find" && args.any { it == "-exec" || it == "-execdir" || it == "-delete" }) return false
        }
        return true
    }

    private fun isSafeAutoGitArgs(args: List<String>): Boolean {
        var idx = 0
        while (idx < args.size && args[idx].startsWith("-")) {
            val flag = args[idx]
            if (flag == "-C") {
                val dir = args.getOrNull(idx + 1) ?: return false
                if (isEscapingOrSensitiveToken(dir)) return false
                idx += 2
                continue
            }
            if (isDangerousGitFlag(flag)) return false
            idx++
        }
        val sub = args.getOrNull(idx)?.lowercase(Locale.ROOT) ?: return false
        if (sub !in SAFE_AUTO_GIT_SUBCOMMANDS) return false
        return args.drop(idx + 1).none(::isDangerousGitFlag)
    }

    private fun isDangerousGitFlag(arg: String): Boolean {
        val trimmed = arg.trim()
        return trimmed == "-c" ||
            trimmed.startsWith("-c=") ||
            trimmed.startsWith("--upload-pack") ||
            trimmed.startsWith("--receive-pack") ||
            trimmed.startsWith("--exec") ||
            trimmed.startsWith("--ext-diff") ||
            trimmed.startsWith("--textconv")
    }

    /** Strips safe output redirections (`>`, `>>`, `1>`, `2>`, `2>&1`) targeting workspace-relative paths. */
    private fun stripAndValidateRedirections(tokens: List<String>): List<String>? {
        val out = mutableListOf<String>()
        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            when {
                tok == "2>&1" || tok == "1>&2" || tok == "&>1" -> {
                    i++
                }
                tok == ">" || tok == ">>" || tok == "1>" || tok == "1>>" || tok == "2>" || tok == "2>>" -> {
                    val target = tokens.getOrNull(i + 1) ?: return null
                    if (target != "/dev/null" && isEscapingOrSensitiveToken(target)) return null
                    i += 2
                }
                tok.startsWith(">>") || tok.startsWith("2>>") || tok.startsWith("1>>") ||
                    tok.startsWith(">") || tok.startsWith("2>") || tok.startsWith("1>") -> {
                    val target = tok.substringAfter('>').trimStart('>')
                    if (target.isEmpty()) return null
                    if (target != "/dev/null" && isEscapingOrSensitiveToken(target)) return null
                    i++
                }
                '<' in tok -> return null
                else -> {
                    out += tok
                    i++
                }
            }
        }
        return out
    }

    private fun isEscapingOrRootPath(token: String): Boolean =
        token == "/" || token.startsWith("/") || token.startsWith("~") || token.contains("..")

    private fun isEscapingOrSensitiveToken(token: String): Boolean {
        if (token.contains("..") || token.startsWith("/") || token.startsWith("~")) return true
        return WorkstationPolicyGate.isSensitivePath(token)
    }

    private fun tokenizeSegment(segment: String): List<String>? {
        val trimmed = segment.trim()
        if (trimmed.isEmpty()) return emptyList()
        return WorkstationPolicyGate.tokenizeSimpleCommand(trimmed)
    }

    /** Splits compound shell expressions on `&&`, `||`, `;`, `|`, `\n` while respecting quotes. */
    internal fun splitCompoundSegments(command: String): List<String>? {
        val segments = mutableListOf<String>()
        val cur = StringBuilder()
        var inSingle = false
        var inDouble = false
        var escaping = false
        var i = 0
        while (i < command.length) {
            val ch = command[i]
            when {
                escaping -> {
                    cur.append(ch)
                    escaping = false
                    i++
                }
                ch == '\\' && !inSingle -> {
                    cur.append(ch)
                    escaping = true
                    i++
                }
                ch == '\'' && !inDouble -> {
                    inSingle = !inSingle
                    cur.append(ch)
                    i++
                }
                ch == '"' && !inSingle -> {
                    inDouble = !inDouble
                    cur.append(ch)
                    i++
                }
                !inSingle && !inDouble -> {
                    val next = command.getOrNull(i + 1)
                    if ((ch == '&' && next == '&') || (ch == '|' && next == '|')) {
                        segments += cur.toString()
                        cur.setLength(0)
                        i += 2
                    } else if (ch == '&' && next == '>') {
                        cur.append(ch).append(next)
                        i += 2
                    } else if (ch == '&') {
                        // Disallow bare `&` backgrounding outside `2>&1` / `1>&2` / `&&`
                        val prev = command.getOrNull(i - 1)
                        if (prev == '>' && next == '1' || prev == '>' && next == '2') {
                            cur.append(ch)
                            i++
                        } else {
                            return null
                        }
                    } else if (ch == ';' || ch == '|' || ch == '\n') {
                        segments += cur.toString()
                        cur.setLength(0)
                        i++
                    } else {
                        cur.append(ch)
                        i++
                    }
                }
                else -> {
                    cur.append(ch)
                    i++
                }
            }
        }
        if (inSingle || inDouble || escaping) return null
        if (cur.isNotEmpty()) segments += cur.toString()
        return segments.map { it.trim() }.filter { it.isNotEmpty() }
    }
}
