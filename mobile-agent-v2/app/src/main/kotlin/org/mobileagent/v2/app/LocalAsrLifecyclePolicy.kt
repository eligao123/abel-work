package org.mobileagent.v2.app

import java.util.concurrent.atomic.AtomicBoolean

internal enum class LocalAsrWarmupTrigger {
    APP_RESUME,
    VOICE_CALL,
    DIRECT_DICTATION,
}

/**
 * Pure decision table for warming the local offline ASR runtime only when the user actually
 * enters a voice/dictation surface. App resume alone must never pull native ASR memory in.
 */
internal object LocalAsrWarmupPolicy {
    fun shouldWarmUp(
        trigger: LocalAsrWarmupTrigger,
        emergencyStopped: Boolean,
        cloudPreferred: Boolean,
        localModelReady: Boolean,
        alreadyRequested: Boolean,
        sessionActive: Boolean,
    ): Boolean =
        trigger != LocalAsrWarmupTrigger.APP_RESUME &&
            !emergencyStopped &&
            !cloudPreferred &&
            localModelReady &&
            !alreadyRequested &&
            !sessionActive
}

/**
 * Pure Android-independent trim policy. `TRIM_MEMORY_UI_HIDDEN` equals 20 on Android; keeping the
 * constant here lets unit tests exercise the release path without Robolectric.
 */
internal object LocalAsrReleasePolicy {
    const val TRIM_MEMORY_UI_HIDDEN = 20

    fun shouldRelease(
        level: Int,
        voiceActive: Boolean,
        dictationActive: Boolean,
        meetingActive: Boolean,
        approvalActive: Boolean,
    ): Boolean =
        level >= TRIM_MEMORY_UI_HIDDEN &&
            !voiceActive &&
            !dictationActive &&
            !meetingActive &&
            !approvalActive
}

/** Idempotent/mutually-exclusive latch for local ASR warm-up requests. */
internal class LocalAsrWarmupLatch {
    private val requested = AtomicBoolean(false)

    fun isRequested(): Boolean = requested.get()

    fun tryAcquire(): Boolean = requested.compareAndSet(false, true)

    fun reset() {
        requested.set(false)
    }
}