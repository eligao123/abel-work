package org.mobileagent.v2.app.remote.tunnel

/** Non-developer copy for host job cards, recovery prompts, and the incremental log drawer. */
internal object AbelHostJobCopy {
    const val SECTION_TITLE = "电脑任务"
    const val REFRESH_ACTION = "刷新"
    const val VIEW_LOG_ACTION = "查看日志"
    const val STOP_ACTION = "停止任务"
    const val STOPPING_ACTION = "正在停止…"
    const val DEFAULT_JOB_NAME = "电脑后台任务"
    const val EMPTY_TEXT = "当前没有正在运行的电脑任务"
    const val PENDING_MESSAGE = "连接中断，尚未确认任务是否已在电脑启动，可点击下方按钮检查状态"
    const val CHECK_PENDING_ACTION = "检查启动状态"
    const val CHECKING_PENDING_ACTION = "正在检查…"
    const val IGNORE_ACTION = "忽略"
    const val RECOVERED_MESSAGE = "已恢复电脑任务进度"
    const val NOT_CREATED_MESSAGE = "电脑未收到上次启动请求，请重新确认后再启动"
    const val LOG_DIALOG_TITLE = "任务记录"
    const val EMPTY_LOG_TEXT = "暂无输出内容"
    const val LOG_TRUNCATED_MESSAGE = "输出较长，仅保留部分记录"
    const val LOG_CLOSE_ACTION = "关闭"
    const val LOG_REFRESH_ACTION = "刷新"
    const val LOG_STOP_ACTION = "停止任务"

    fun stateLabel(state: AbelJobState): String = when (state) {
        AbelJobState.STARTING -> "准备中"
        AbelJobState.RUNNING -> "运行中"
        AbelJobState.CANCELING -> "正在停止"
        AbelJobState.SUCCEEDED -> "已完成"
        AbelJobState.FAILED -> "执行失败"
        AbelJobState.CANCELED -> "已停止"
        AbelJobState.TIMED_OUT -> "运行超时"
        AbelJobState.KILLED_BY_ESTOP -> "已紧急停止"
        AbelJobState.HOSTD_RESTARTED -> "电脑端重启中断"
    }

    fun resultSummary(state: AbelJobState, exitCode: Int? = null): String = when (state) {
        AbelJobState.STARTING -> "任务正在准备启动"
        AbelJobState.RUNNING -> "任务正在电脑上运行"
        AbelJobState.CANCELING -> "正在请求电脑停止任务"
        AbelJobState.SUCCEEDED -> "任务已成功完成"
        AbelJobState.FAILED -> if (exitCode != null && exitCode != 0) {
            "任务执行失败，返回码 $exitCode"
        } else {
            "任务执行失败"
        }
        AbelJobState.CANCELED -> "任务已停止"
        AbelJobState.TIMED_OUT -> "任务运行超时，已自动停止"
        AbelJobState.KILLED_BY_ESTOP -> "任务已紧急停止"
        AbelJobState.HOSTD_RESTARTED -> "电脑端重启，任务已中断"
    }

    fun jobTitle(label: String?): String =
        AbelWorkTunnelCopy.sanitizeDisplayText(label.orEmpty(), 64).ifBlank { DEFAULT_JOB_NAME }

    fun cardSubtitle(
        state: AbelJobState,
        startedAtMs: Long,
        exitCode: Int?,
        nowMs: Long,
    ): String {
        if (state.isTerminal) return resultSummary(state, exitCode)
        val elapsed = (nowMs - startedAtMs).coerceAtLeast(0L)
        return "已运行 ${formatDuration(elapsed)}"
    }

    fun drawerSubtitle(state: AbelJobState): String =
        if (state.isTerminal) resultSummary(state) else resultSummary(state)

    fun formatDuration(elapsedMs: Long): String {
        val totalSeconds = elapsedMs.coerceAtLeast(0L) / 1_000L
        val seconds = totalSeconds % 60L
        val minutes = (totalSeconds / 60L) % 60L
        val hours = totalSeconds / 3_600L
        return when {
            hours > 0L -> "$hours 小时 $minutes 分"
            minutes > 0L -> "$minutes 分 $seconds 秒"
            else -> "$seconds 秒"
        }
    }

    fun errorMessage(errorCode: String?): String =
        AbelWorkTunnelCopy.errorMessage(errorCode, developerMode = false)
}
