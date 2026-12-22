package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LocalAsrWarmupPolicyTest {
    private fun warmable(
        trigger: LocalAsrWarmupTrigger,
        emergencyStopped: Boolean = false,
        cloudPreferred: Boolean = false,
        localModelReady: Boolean = true,
        alreadyRequested: Boolean = false,
        sessionActive: Boolean = false,
    ) = LocalAsrWarmupPolicy.shouldWarmUp(
        trigger = trigger,
        emergencyStopped = emergencyStopped,
        cloudPreferred = cloudPreferred,
        localModelReady = localModelReady,
        alreadyRequested = alreadyRequested,
        sessionActive = sessionActive,
    )

    @Test
    fun appResumeNeverWarmsUpLocalAsr() {
        assertFalse(warmable(LocalAsrWarmupTrigger.APP_RESUME))
    }

    @Test
    fun voiceAndDictationEntriesWarmUpWhenLocalFirstReadyAndIdle() {
        assertTrue(warmable(LocalAsrWarmupTrigger.VOICE_CALL))
        assertTrue(warmable(LocalAsrWarmupTrigger.DIRECT_DICTATION))
    }

    @Test
    fun emergencyStopCloudPreferredOrMissingModelSkipsWarmup() {
        assertFalse(warmable(LocalAsrWarmupTrigger.VOICE_CALL, emergencyStopped = true))
        assertFalse(warmable(LocalAsrWarmupTrigger.DIRECT_DICTATION, emergencyStopped = true))
        assertFalse(warmable(LocalAsrWarmupTrigger.VOICE_CALL, cloudPreferred = true))
        assertFalse(warmable(LocalAsrWarmupTrigger.DIRECT_DICTATION, cloudPreferred = true))
        assertFalse(warmable(LocalAsrWarmupTrigger.VOICE_CALL, localModelReady = false))
        assertFalse(warmable(LocalAsrWarmupTrigger.DIRECT_DICTATION, localModelReady = false))
    }

    @Test
    fun alreadyRequestedOrActiveSessionSkipsWarmup() {
        assertFalse(warmable(LocalAsrWarmupTrigger.VOICE_CALL, alreadyRequested = true))
        assertFalse(warmable(LocalAsrWarmupTrigger.DIRECT_DICTATION, alreadyRequested = true))
        assertFalse(warmable(LocalAsrWarmupTrigger.VOICE_CALL, sessionActive = true))
        assertFalse(warmable(LocalAsrWarmupTrigger.DIRECT_DICTATION, sessionActive = true))
    }
}