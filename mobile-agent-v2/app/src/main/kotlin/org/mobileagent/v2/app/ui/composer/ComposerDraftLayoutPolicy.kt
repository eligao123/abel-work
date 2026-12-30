package org.mobileagent.v2.app.ui.composer

/**
 * Pure height/overflow policy for the multiline composer capsule (P1-02).
 * The capsule grows with the draft up to [MAX_VISIBLE_LINES]; beyond that the EditText scrolls internally.
 */
internal object ComposerDraftLayoutPolicy {
    const val MAX_VISIBLE_LINES = 3
    const val MIN_CAPSULE_HEIGHT_DP = 48

    fun lineCount(text: String): Int = if (text.isEmpty()) 1 else text.count { it == '\n' } + 1

    fun visibleLines(text: String): Int = lineCount(text).coerceIn(1, MAX_VISIBLE_LINES)

    fun needsInternalScroll(text: String): Boolean = lineCount(text) > MAX_VISIBLE_LINES
}