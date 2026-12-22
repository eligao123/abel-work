package org.mobileagent.v2.app

import org.mobileagent.v2.app.ui.input.HardwareKeyBindings
import org.mobileagent.v2.app.ui.input.HardwareKeyChordDetector
import org.mobileagent.v2.app.ui.input.KeyBindingAction

internal class VolumeDownEmergencyStop(
    private val bus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val feedback: () -> Unit = {},
) {
    private val detector = HardwareKeyChordDetector(
        HardwareKeyBindings(volumeDownTriple = KeyBindingAction.EMERGENCY_STOP),
        windowMs = 1_200L,
    )

    fun onKeyDown(keyCode: Int, nowMillis: Long, repeatCount: Int): Boolean {
        if (keyCode != HardwareKeyChordDetector.KEYCODE_VOLUME_DOWN) {
            reset()
            return false
        }
        val result = detector.onKeyDown(keyCode, nowMillis, voiceCallLive = false, repeatCount)
        if (result.action == KeyBindingAction.EMERGENCY_STOP) {
            bus.triggerKill(EmergencyStopSource.VOLUME_DOWN_TRIPLE_TAP)
            feedback()
        }
        return result.consume
    }

    fun reset() = detector.reset()
}
