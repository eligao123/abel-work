package org.mobileagent.v2.app.remote.tunnel

/** Parsed decisions for the `/pc` chat directive. All user-facing copy stays non-developer friendly. */
internal sealed interface AbelHostJobChatDecision {
    data object Help : AbelHostJobChatDecision
    data object OpenTaskList : AbelHostJobChatDecision
    data class Prepare(
        val label: String,
        val argv: List<String>,
        val cwd: String,
        val maxRuntimeSec: Int,
    ) : AbelHostJobChatDecision
    data class Invalid(val message: String) : AbelHostJobChatDecision
}

/**
 * Pure parser for `/pc` chat directives. It only tokenizes quotes and backslash escapes; it never
 * invokes a shell, expands variables, or performs command substitution.
 */
internal object AbelHostJobChatCommandPolicy {
    const val DEFAULT_TIMEOUT_SEC = 1_800
    const val MIN_TIMEOUT_SEC = 10
    const val MAX_TIMEOUT_SEC = 86_400

    const val USAGE =
        "电脑任务用法：\n" +
            "/pc run --dir <执行目录> [--title <任务名>] [--timeout <秒数>] [--] <命令> [参数...]\n" +
            "/pc list 或 /pc 状态：查看电脑任务\n" +
            "/pc help：查看帮助"

    private const val QUOTE_MESSAGE = "命令中的引号没有闭合，请检查后重试。"
    private const val ESCAPE_MESSAGE = "命令中的转义符号不完整，请检查后重试。"
    private const val MISSING_COMMAND_MESSAGE =
        "请填写要执行的命令，例如：/pc run --dir /你的项目目录 cargo test"
    private const val MISSING_DIR_MESSAGE =
        "请补充执行目录 --dir <目录>，例如：/pc run --dir /你的项目目录 cargo test"
    private const val MISSING_DIR_VALUE_MESSAGE = "请在 --dir 后面填写执行目录。"
    private const val MISSING_TITLE_VALUE_MESSAGE = "请在 --title 后面填写任务名。"
    private const val MISSING_TIMEOUT_VALUE_MESSAGE = "请在 --timeout 后面填写 10 到 86400 之间的整数秒数。"
    private const val INVALID_TIMEOUT_MESSAGE = "超时时间请填写 10 到 86400 之间的整数秒数。"
    private const val UNKNOWN_OPTION_MESSAGE = "无法识别这个选项，请检查参数名。"
    private const val HELP_EXTRA_MESSAGE = "查看帮助请直接发送 /pc help。"

    /** True only when the text begins with `/pc` followed by whitespace or the end of the string. */
    fun isPcDirective(text: String): Boolean {
        val trimmed = text.trimStart()
        if (!trimmed.startsWith("/pc")) return false
        return trimmed.length == 3 || trimmed[3].isWhitespace()
    }

    /** Returns null when [text] is not a `/pc` directive at all. */
    fun parse(text: String): AbelHostJobChatDecision? {
        if (!isPcDirective(text)) return null
        val rest = text.trimStart().removePrefix("/pc").trimStart()
        if (rest.isEmpty()) return AbelHostJobChatDecision.Help
        val tokens = try {
            tokenize(rest)
        } catch (e: TokenizeFailure) {
            return AbelHostJobChatDecision.Invalid(e.userMessage)
        }
        if (tokens.isEmpty()) return AbelHostJobChatDecision.Help
        return when (tokens.first().lowercase()) {
            "help" -> if (tokens.size == 1) {
                AbelHostJobChatDecision.Help
            } else {
                AbelHostJobChatDecision.Invalid(HELP_EXTRA_MESSAGE)
            }
            "list", "状态" -> if (tokens.size == 1) {
                AbelHostJobChatDecision.OpenTaskList
            } else {
                AbelHostJobChatDecision.Invalid("查看任务列表请直接发送 /pc list 或 /pc 状态。")
            }
            "run" -> parseRun(tokens.drop(1))
            else -> AbelHostJobChatDecision.Invalid(USAGE)
        }
    }

    fun helpText(): String = USAGE

    private fun parseRun(args: List<String>): AbelHostJobChatDecision {
        var cwd: String? = null
        var title: String? = null
        var timeoutSec = DEFAULT_TIMEOUT_SEC
        var commandIndex = -1
        var index = 0
        while (index < args.size) {
            val token = args[index]
            if (token == "--") {
                commandIndex = index + 1
                break
            }
            if (!token.startsWith("--")) {
                commandIndex = index
                break
            }
            val equalsAt = token.indexOf('=')
            val option = if (equalsAt > 2) token.substring(0, equalsAt) else token
            val inlineValue = if (equalsAt > 2) token.substring(equalsAt + 1) else null
            when (option) {
                "--dir" -> {
                    val value = if (inlineValue != null) inlineValue else {
                        val next = args.getOrNull(index + 1)
                        if (next == null || next == "--" || next.startsWith("--")) {
                            return AbelHostJobChatDecision.Invalid(MISSING_DIR_VALUE_MESSAGE)
                        }
                        index++
                        next
                    }
                    if (value.isBlank()) return AbelHostJobChatDecision.Invalid(MISSING_DIR_MESSAGE)
                    cwd = value
                }
                "--title" -> {
                    val value = if (inlineValue != null) inlineValue else {
                        val next = args.getOrNull(index + 1)
                        if (next == null || next == "--" || next.startsWith("--")) {
                            return AbelHostJobChatDecision.Invalid(MISSING_TITLE_VALUE_MESSAGE)
                        }
                        index++
                        next
                    }
                    val cleaned = AbelWorkTunnelCopy.sanitizeDisplayText(value, 64)
                    if (cleaned.isBlank()) return AbelHostJobChatDecision.Invalid(MISSING_TITLE_VALUE_MESSAGE)
                    title = cleaned
                }
                "--timeout" -> {
                    val value = if (inlineValue != null) inlineValue else {
                        val next = args.getOrNull(index + 1)
                        if (next == null || next == "--" || next.startsWith("--")) {
                            return AbelHostJobChatDecision.Invalid(MISSING_TIMEOUT_VALUE_MESSAGE)
                        }
                        index++
                        next
                    }
                    val parsed = value.trim().toIntOrNull()
                        ?: return AbelHostJobChatDecision.Invalid(INVALID_TIMEOUT_MESSAGE)
                    if (parsed !in MIN_TIMEOUT_SEC..MAX_TIMEOUT_SEC) {
                        return AbelHostJobChatDecision.Invalid(INVALID_TIMEOUT_MESSAGE)
                    }
                    timeoutSec = parsed
                }
                else -> return AbelHostJobChatDecision.Invalid(UNKNOWN_OPTION_MESSAGE + "\n" + USAGE)
            }
            index++
        }
        if (commandIndex < 0 || commandIndex >= args.size) {
            return AbelHostJobChatDecision.Invalid(MISSING_COMMAND_MESSAGE)
        }
        // The host validates every execution directory against its allowed roots and has no safe
        // implicit default, so ask the user for an explicit directory instead of guessing one.
        val resolvedCwd = cwd?.takeIf { it.isNotBlank() }
            ?: return AbelHostJobChatDecision.Invalid(MISSING_DIR_MESSAGE)
        val argv = args.subList(commandIndex, args.size).toList()
        if (argv.isEmpty()) return AbelHostJobChatDecision.Invalid(MISSING_COMMAND_MESSAGE)
        val label = title ?: AbelHostJobCopy.DEFAULT_JOB_NAME
        return AbelHostJobChatDecision.Prepare(
            label = label,
            argv = argv,
            cwd = resolvedCwd,
            maxRuntimeSec = timeoutSec,
        )
    }

    private class TokenizeFailure(val userMessage: String) : Exception()

    private fun tokenize(source: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inToken = false
        var quote: Char? = null
        var index = 0
        while (index < source.length) {
            val ch = source[index]
            if (quote != null) {
                when (ch) {
                    '\\' -> {
                        if (index + 1 >= source.length) throw TokenizeFailure(ESCAPE_MESSAGE)
                        current.append(source[index + 1])
                        inToken = true
                        index += 2
                    }
                    quote -> {
                        quote = null
                        inToken = true
                        index++
                    }
                    else -> {
                        current.append(ch)
                        inToken = true
                        index++
                    }
                }
                continue
            }
            when {
                ch.isWhitespace() -> {
                    if (inToken) {
                        tokens += current.toString()
                        current.setLength(0)
                        inToken = false
                    }
                    index++
                }
                ch == '\'' || ch == '"' -> {
                    quote = ch
                    inToken = true
                    index++
                }
                ch == '\\' -> {
                    if (index + 1 >= source.length) throw TokenizeFailure(ESCAPE_MESSAGE)
                    current.append(source[index + 1])
                    inToken = true
                    index += 2
                }
                else -> {
                    current.append(ch)
                    inToken = true
                    index++
                }
            }
        }
        if (quote != null) throw TokenizeFailure(QUOTE_MESSAGE)
        if (inToken) tokens += current.toString()
        return tokens
    }
}
