package org.mobileagent.v2.app.ui.input

/**
 * Pure detector for user-bound physical cancel / emergency-stop keys.
 *
 * - Volume-down ×3 within a 600ms window → configured action. Disabled while a realtime call is live,
 *   so ordinary volume adjustment during a call can never fire a stop by accident.
 * - Media / Bluetooth headset keys map directly (single press) when bound.
 *
 * Key codes are passed as ints so the model stays Android-free; constants mirror `android.view.KeyEvent`.
 */
enum class KeyBindingAction { NONE, CANCEL_TASK, EMERGENCY_STOP }

data class HardwareKeyBindings(
    val volumeDownTriple: KeyBindingAction = KeyBindingAction.NONE,
    val mediaPlayPause: KeyBindingAction = KeyBindingAction.NONE,
    val headsetHook: KeyBindingAction = KeyBindingAction.NONE,
) {
    val anyActive: Boolean
        get() = volumeDownTriple != KeyBindingAction.NONE ||
            mediaPlayPause != KeyBindingAction.NONE ||
            headsetHook != KeyBindingAction.NONE
}

class HardwareKeyChordDetector(
    @Volatile var bindings: HardwareKeyBindings = HardwareKeyBindings(),
    private val windowMs: Long = WINDOW_MS,
) {
    private val presses = ArrayDeque<Long>()

    /**
     * Feed every key-down (repeatCount == 0). Returns the action to fire, or [KeyBindingAction.NONE].
     * [consume] in the result tells the caller whether to swallow the key (only for bound media keys —
     * volume keys are never swallowed so system volume keeps working).
     */
    @Synchronized
    fun onKeyDown(keyCode: Int, nowMs: Long, voiceCallLive: Boolean, repeatCount: Int = 0): KeyChordResult {
        if (repeatCount != 0) return KeyChordResult.IGNORED
        return when (keyCode) {
            KEYCODE_VOLUME_DOWN -> volumeDown(nowMs, voiceCallLive)
            KEYCODE_VOLUME_UP -> {
                presses.clear()
                KeyChordResult.IGNORED
            }
            KEYCODE_MEDIA_PLAY_PAUSE -> mapped(bindings.mediaPlayPause)
            KEYCODE_HEADSETHOOK -> mapped(bindings.headsetHook)
            else -> KeyChordResult.IGNORED
        }
    }

    @Synchronized
    fun reset() = presses.clear()

    private fun volumeDown(nowMs: Long, voiceCallLive: Boolean): KeyChordResult {
        val action = bindings.volumeDownTriple
        if (action == KeyBindingAction.NONE || voiceCallLive) {
            presses.clear()
            return KeyChordResult.IGNORED
        }
        while (presses.isNotEmpty() && nowMs - presses.first() > windowMs) presses.removeFirst()
        // Non-monotonic clock input is treated as a fresh sequence (fail-closed: no stale chord).
        if (presses.isNotEmpty() && nowMs < presses.last()) presses.clear()
        presses.addLast(nowMs)
        if (presses.size >= REQUIRED_PRESSES) {
            presses.clear()
            return KeyChordResult(action, consume = false)
        }
        return KeyChordResult.IGNORED
    }

    private fun mapped(action: KeyBindingAction): KeyChordResult =
        if (action == KeyBindingAction.NONE) KeyChordResult.IGNORED else KeyChordResult(action, consume = true)

    companion object {
        const val WINDOW_MS = 600L
        const val REQUIRED_PRESSES = 3
        const val KEYCODE_VOLUME_UP = 24
        const val KEYCODE_VOLUME_DOWN = 25
        const val KEYCODE_HEADSETHOOK = 79
        const val KEYCODE_MEDIA_PLAY_PAUSE = 85
    }
}

data class KeyChordResult(val action: KeyBindingAction, val consume: Boolean) {
    companion object {
        val IGNORED = KeyChordResult(KeyBindingAction.NONE, consume = false)
    }
}
