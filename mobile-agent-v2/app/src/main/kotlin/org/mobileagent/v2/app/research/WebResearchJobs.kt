package org.mobileagent.v2.app.research

import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import java.util.concurrent.ConcurrentHashMap

internal class WebResearchJobs(
    private val onChanged: (String) -> Unit,
    private val onIdle: () -> Unit,
) {
    private val jobs = ConcurrentHashMap<String, ChatMessage>()
    val count: Int get() = jobs.size

    fun progressFor(sessionId: String): List<ChatMessage> = jobs.values.filter { it.sessionId == sessionId }

    fun updateUsage(taskId: String, usage: TokenUsageSnapshot?) {
        val progress = jobs.computeIfPresent(taskId) { _, state -> state.copy(usage = usage) }
        if (progress != null) onChanged(progress.sessionId)
    }

    fun updateProgress(taskId: String, text: String) {
        val clean = text.trim().take(640)
        if (clean.isEmpty()) return
        val progress = jobs.computeIfPresent(taskId) { _, state ->
            state.copy(content = clean, isStreaming = true)
        }
        if (progress != null) onChanged(progress.sessionId)
    }

    fun track(progress: ChatMessage, launch: (finish: () -> Unit) -> Boolean): Boolean {
        val taskId = progress.messageId
        check(jobs.putIfAbsent(taskId, progress) == null)
        fun finish() {
            if (jobs.remove(taskId) == null) return
            onChanged(progress.sessionId)
            if (jobs.isEmpty()) onIdle()
        }
        var launched = false
        try {
            onChanged(progress.sessionId)
            launched = launch(::finish)
            return launched
        } finally {
            if (!launched) finish()
        }
    }
}