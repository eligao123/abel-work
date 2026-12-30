package org.mobileagent.v2.app.remote.tunnel

/** Lifecycle state of the docked in-chat Abel Work remote coding card. */
internal enum class HostAgentCardStatus {
    PROPOSED,
    STARTING,
    RUNNING,
    COMPLETED,
    FAILED,
}

/** Validated, unexecuted remote coding proposal emitted by `host_agent_propose_run`. */
internal data class AbelHostAgentProposal(
    val proposalId: String,
    val hostNodeId: String,
    val backend: AbelHostAgentBackend,
    val prompt: String,
    val workspaceDir: String? = null,
    val timeoutSecs: Long? = null,
    val tokenBudgetLimit: Long? = null,
    val createdAtMs: Long = 0L,
) {
    fun toRunRequest(): AbelHostAgentRunRequest = AbelHostAgentRunRequest(
        backend = backend,
        prompt = prompt,
        workspaceDir = workspaceDir,
        timeoutSecs = timeoutSecs,
        tokenBudgetLimit = tokenBudgetLimit,
    )
}

/** Immutable UI state rendered by [AbelChatHostAgentCardView]. */
internal data class AbelChatHostAgentCardState(
    val proposal: AbelHostAgentProposal,
    val status: HostAgentCardStatus,
    val snapshot: AbelHostAgentRunSnapshot? = null,
    val errorMessage: String? = null,
    val busy: Boolean = false,
    val chatSessionId: String? = null,
) {
    val isTerminal: Boolean
        get() = status == HostAgentCardStatus.COMPLETED || status == HostAgentCardStatus.FAILED

    val runId: String?
        get() = snapshot?.runId?.takeIf { it.isNotBlank() }

    fun markStarting(): AbelChatHostAgentCardState = copy(
        status = HostAgentCardStatus.STARTING,
        errorMessage = null,
        busy = true,
    )

    fun applySnapshot(next: AbelHostAgentRunSnapshot): AbelChatHostAgentCardState {
        val nextStatus = when (next.state) {
            AbelHostAgentRunState.QUEUED,
            AbelHostAgentRunState.RUNNING,
            -> HostAgentCardStatus.RUNNING
            AbelHostAgentRunState.COMPLETED -> HostAgentCardStatus.COMPLETED
            AbelHostAgentRunState.FAILED,
            AbelHostAgentRunState.CANCELLED,
            AbelHostAgentRunState.TIMED_OUT,
            AbelHostAgentRunState.ESTOP_KILLED,
            -> HostAgentCardStatus.FAILED
        }
        return copy(
            status = nextStatus,
            snapshot = next,
            errorMessage = next.errorMessage?.takeIf(String::isNotBlank),
            busy = false,
        )
    }

    fun markFailed(message: String): AbelChatHostAgentCardState = copy(
        status = HostAgentCardStatus.FAILED,
        errorMessage = sanitizeEventText(message, 160).ifBlank { AbelChatHostAgentCopy.GENERIC_FAILED_HINT },
        busy = false,
    )

    fun withBusy(value: Boolean): AbelChatHostAgentCardState = copy(busy = value)

    companion object {
        fun fromProposal(proposal: AbelHostAgentProposal, chatSessionId: String? = null): AbelChatHostAgentCardState =
            AbelChatHostAgentCardState(
                proposal = proposal,
                status = HostAgentCardStatus.PROPOSED,
                chatSessionId = chatSessionId,
            )
    }
}

/** Everyday Chinese copy for the docked in-chat Abel Work coding card. */
internal object AbelChatHostAgentCopy {
    const val SUMMARY_MAX_BYTES = 4_096
    const val TITLE_PROPOSED = "确认让电脑写代码"
    const val TITLE_STARTING = "正在启动电脑写代码"
    const val TITLE_RUNNING = "电脑正在写代码"
    const val TITLE_COMPLETED = "电脑写代码已完成"
    const val TITLE_FAILED = "电脑写代码未完成"
    const val ISOLATION_HINT = "将在电脑隔离分支里完成改动，不会弄乱主分支。"
    const val CONFIRM_ACTION = "确认并在电脑开始"
    const val STARTING_ACTION = "正在启动…"
    const val CANCEL_ACTION = "取消"
    const val REFRESH_ACTION = "刷新进度"
    const val STOP_ACTION = "停止任务"
    const val SUMMARIZE_ACTION = "让 Abel 总结改动"
    const val WORKBENCH_ACTION = "电脑工作台"
    const val DISMISS_ACTION = "收起"
    const val GENERIC_FAILED_HINT = "任务未能完成，可在电脑工作台查看详情或重试。"
    const val ESTOP_BLOCKED_HINT = "当前处于急停状态，已阻止启动电脑写代码。"

    fun nativeResult(snapshot: AbelHostAgentRunSnapshot): String = buildString {
        append("Abel 电脑任务 · ").append(snapshot.state.labelZh).append('\n')
        append("任务编号 ").append(snapshot.runId).append("\n\n")
        snapshot.events.lastOrNull { it.kind == "completed" }?.detail?.let {
            append(it).append("\n\n")
        }
        snapshot.errorMessage?.let { append(it).append("\n\n") }
        val checks = snapshot.events.filter { it.toolName == "verify" && it.detail != null }
        if (checks.isEmpty()) {
            append("本次没有记录到验证命令。\n\n")
        } else {
            append("验证")
            checks.takeLast(4).forEach { check -> appendCodeBlock(check.detail.orEmpty()) }
        }
        val files = snapshot.readback?.changedFiles.orEmpty()
        if (files.isNotEmpty()) {
            append("改动文件\n")
            files.take(20).forEach { append("- ").append(sanitizeEventText(it.path)).append('\n') }
            if (files.size > 20) append("另有 ").append(files.size - 20).append(" 个文件\n")
            append("\n隔离目录 ").append(sanitizeEventText(snapshot.worktreePath, 300)).append("\n\n")
        }
        snapshot.diffPreview?.takeIf(String::isNotBlank)?.let {
            append("已跟踪文件的 diff 预览")
            appendCodeBlock(it, "diff")
        }
    }.trimEnd()

    private fun StringBuilder.appendCodeBlock(content: String, language: String = "") {
        val fence = "`".repeat(maxOf(3, (Regex("`+").findAll(content).maxOfOrNull { it.value.length } ?: 0) + 1))
        append("\n\n").append(fence).append(language).append('\n')
        append(content.trimEnd()).append('\n').append(fence).append("\n\n")
    }

    fun summaryPrompt(
        proposal: AbelHostAgentProposal,
        snapshot: AbelHostAgentRunSnapshot,
    ): String {
        val backendLabel = proposal.backend.label
        val branch = snapshot.branchName.ifBlank { "未建分支" }
        val usage = snapshot.usage
        val header = buildString {
            append("请帮我用简洁中文总结下面电脑写代码任务的改动，并给出下一步验证建议。\n")
            append("工具：").append(backendLabel).append('\n')
            append("任务编号：").append(snapshot.runId).append('\n')
            append("状态：").append(snapshot.state.labelZh).append('\n')
            append("分支：").append(branch).append('\n')
            append("用量：输入 ").append(usage.inputTokens)
                .append(" / 输出 ").append(usage.outputTokens)
                .append(" / 缓存读取 ").append(usage.cacheReadTokens)
                .append(" / 思考 ").append(usage.reasoningTokens).append('\n')
        }
        val files = snapshot.readback?.changedFiles.orEmpty().take(12)
        val filesSection = if (files.isEmpty()) {
            "改动文件：暂无\n"
        } else {
            buildString {
                append("改动文件（共 ").append(snapshot.readback?.changedFiles?.size ?: files.size).append(" 个）：\n")
                files.forEach { file ->
                    val status = sanitizeEventText(file.status, 16).ifBlank { "M" }
                    val path = sanitizeEventText(file.path, 120)
                    append("- ").append(status).append(' ').append(path).append('\n')
                }
            }
        }
        val events = snapshot.events.takeLast(5)
        val eventsSection = if (events.isEmpty()) {
            "近期记录：暂无"
        } else {
            buildString {
                append("近期记录：\n")
                events.forEach { event ->
                    append("- ").append(sanitizeEventText(event.summary, 120)).append('\n')
                }
            }.trimEnd()
        }
        return truncateUtf8(header + filesSection + eventsSection, SUMMARY_MAX_BYTES)
    }

    private fun truncateUtf8(text: String, maxBytes: Int): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return text
        var end = maxBytes
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return String(bytes, 0, end, Charsets.UTF_8).trimEnd()
    }
}
