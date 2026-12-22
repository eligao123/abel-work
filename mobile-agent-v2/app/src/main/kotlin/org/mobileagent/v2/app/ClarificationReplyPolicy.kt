package org.mobileagent.v2.app

/** Normalizes short human replies used by generic pause and resume flows. */
internal object ClarificationReplyPolicy {
    enum class Intent { END_TASK, FLOW_CONTROL, OTHER }
    data class Resolution(val intent: Intent, val directive: String, val shortAck: String)

    fun classify(answer: String): Resolution {
        val clean = cleanAnswer(answer)
        val intent = when {
            Regex("结束任务|停止任务|取消任务").containsMatchIn(clean) -> Intent.END_TASK
            Regex("返回|先看看|继续|跳过|关闭弹窗").containsMatchIn(clean) -> Intent.FLOW_CONTROL
            else -> Intent.OTHER
        }
        return Resolution(intent, clean, "好，已收到")
    }

    fun isTargetChangeAnswer(answer: String): Boolean =
        Regex("换一家|换一个|重新搜索|换个目标").containsMatchIn(answer)

    fun cleanAnswer(answer: String): String = answer.trim().take(120)
    fun interpretAnswer(answer: String): Resolution = classify(answer)
}
