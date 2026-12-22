package org.mobileagent.v2.app.chat

/**
 * Single-shot ownership token for an in-flight streaming text reply.
 *
 * A turn can end in exactly one way: [tryCommit] lets the cloud route persist its final answer,
 * [cancel] lets the user stop generation and persist the already-streamed prefix, and [discard]
 * abandons the turn (for example when the whole request failed). Keeping this state machine pure
 * makes the stop/commit race deterministic and JVM-testable without Android dependencies.
 */
class TextGenerationTurn(
    val sessionId: String,
    val messageId: String,
    val userMessageId: String,
    val userText: String,
    val userCardJson: String? = null,
    val createdAtMs: Long,
    private val partial: () -> String,
    private val onCancel: (String) -> Unit,
) {
    private var finished = false

    @Synchronized
    fun tryCommit(): Boolean {
        if (finished) return false
        finished = true
        return true
    }

    @Synchronized
    fun cancel(): Boolean {
        if (finished) return false
        finished = true
        val streamed = partial().takeIf { it.isNotBlank() }.orEmpty()
        onCancel(streamed)
        return true
    }

    @Synchronized
    fun discard(): Boolean {
        if (finished) return false
        finished = true
        return true
    }

    @Synchronized
    fun isActive(): Boolean = !finished
}
