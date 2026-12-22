package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LocalAsrReleasePolicyTest {
    private fun release(
        level: Int,
        voiceActive: Boolean = false,
        dictationActive: Boolean = false,
        meetingActive: Boolean = false,
        approvalActive: Boolean = false,
    ) = LocalAsrReleasePolicy.shouldRelease(
        level = level,
        voiceActive = voiceActive,
        dictationActive = dictationActive,
        meetingActive = meetingActive,
        approvalActive = approvalActive,
    )

    @Test
    fun uiHiddenReleasesWhenIdle() {
        assertTrue(release(LocalAsrReleasePolicy.TRIM_MEMORY_UI_HIDDEN))
    }

    @Test
    fun lowerTrimLevelsDoNotRelease() {
        assertFalse(release(LocalAsrReleasePolicy.TRIM_MEMORY_UI_HIDDEN - 1))
        assertFalse(release(0))
    }

    @Test
    fun activeVoiceDictationMeetingOrApprovalBlocksRelease() {
        val level = LocalAsrReleasePolicy.TRIM_MEMORY_UI_HIDDEN
        assertFalse(release(level, voiceActive = true))
        assertFalse(release(level, dictationActive = true))
        assertFalse(release(level, meetingActive = true))
        assertFalse(release(level, approvalActive = true))
    }
}