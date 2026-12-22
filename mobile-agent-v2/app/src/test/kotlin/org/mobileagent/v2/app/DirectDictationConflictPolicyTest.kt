package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DirectDictationConflictPolicyTest {
    @Test
    fun idleHomeCanStartDictationWithoutFalseMicrophoneConflict() {
        assertFalse(
            DirectDictationConflictPolicy.microphoneInUse(
                meetingRecording = false,
                liveVoiceSession = false,
                audioInCallMode = false,
                audioInCommunicationMode = false,
            ),
        )
    }

    @Test
    fun onlyActiveCaptureAndCommunicationModesBlockDictation() {
        assertTrue(DirectDictationConflictPolicy.microphoneInUse(true, false, false, false))
        assertTrue(DirectDictationConflictPolicy.microphoneInUse(false, true, false, false))
        assertTrue(DirectDictationConflictPolicy.microphoneInUse(false, false, true, false))
        assertTrue(DirectDictationConflictPolicy.microphoneInUse(false, false, false, true))
    }
}
