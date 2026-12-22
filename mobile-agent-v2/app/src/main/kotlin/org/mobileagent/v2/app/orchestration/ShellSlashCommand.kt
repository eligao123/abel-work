package org.mobileagent.v2.app.orchestration

import org.mobileagent.v2.app.tool.ToolOutputSanitizer

internal object ShellSlashCommand {
    data class Parsed(val command: String)

    sealed interface Admission {
        data object Ignore : Admission
        data class Reply(val text: String) : Admission
        data class Execute(val command: String) : Admission
    }

    private val prefix = Regex("^/(?:sh|shell)(?=$|\\s)", RegexOption.IGNORE_CASE)
    private val ansiControl = Regex("\\u001B(?:\\[[0-?]*[ -/]*[@-~]|\\][^\\u0007]*(?:\\u0007|\\u001B\\\\)|[@-_])")

    fun parse(input: String): Parsed? {
        val match = prefix.find(input) ?: return null
        val command = input.substring(match.range.last + 1).trimStart()
        return Parsed(command)
    }

    fun admit(
        input: String,
        isMainChatText: Boolean,
        emergencyStopped: Boolean,
        tainted: Boolean,
        hasAttachment: Boolean,
        bootstrapReady: Boolean?,
        elderCare: Boolean = false,
    ): Admission {
        if (!isMainChatText) return Admission.Ignore
        val parsed = parse(input) ?: return Admission.Ignore
        if (emergencyStopped) return Admission.Reply("全局急停已触发，Shell 命令未执行。")
        if (tainted) return Admission.Reply("安全检查已拦截此命令。")
        if (hasAttachment) return Admission.Reply("请移除附件后再执行 /sh。")
        if (elderCare) return Admission.Reply("关怀模式下已锁定 /sh，请使用对话中的普通功能。")
        if (parsed.command.isBlank()) {
            val environment = when (bootstrapReady) {
                true -> "当前工作站引导包已就绪。"
                false -> "当前工作站引导包未就绪，请使用 /build 触发引导包导入。"
                null -> "当前工作站环境状态尚未检查，请使用 /build 检查并引导导入引导包。"
            }
            return Admission.Reply(
                "用法：/sh <shell 命令>（也可使用 /shell）\n$environment\n大型编译请使用 /build，或直接在对话中描述工程构建任务。",
            )
        }
        return Admission.Execute(parsed.command)
    }

    fun formatReply(
        exitCode: Int?,
        output: String,
        elapsedMs: Long,
        timedOut: Boolean = false,
        maxChars: Int = 4_000,
    ): String {
        val withoutAnsi = ansiControl.replace(output, "")
        val printable = withoutAnsi.filter { char ->
            char == '\n' || char == '\t' ||
                (char >= ' ' && char != '\u007F' && char !in '\u0080'..'\u009F')
        }
        val clean = ToolOutputSanitizer.redact(printable)
        val (truncated, wasTruncated) = ToolOutputSanitizer.truncateOutput(clean, maxChars)
        val status = when {
            timedOut -> "超时"
            exitCode == null -> "环境未就绪"
            else -> "退出码 $exitCode"
        }
        val body = truncated.ifBlank { "（无输出）" }
        return buildString {
            append("本地 Shell · ").append(status).append(" · ").append(elapsedMs.coerceAtLeast(0)).append(" ms\n")
            if (timedOut) append("大型编译请使用 /build，或直接在对话中描述工程构建任务。\n")
            if (wasTruncated) append("回显已脱敏并截断\n")
            append("```text\n").append(body).append("\n```")
        }
    }
}
