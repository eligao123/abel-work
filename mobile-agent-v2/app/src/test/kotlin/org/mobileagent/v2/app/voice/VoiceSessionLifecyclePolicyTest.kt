package org.mobileagent.v2.app.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.LocalAsrWarmupTrigger

class VoiceSessionLifecyclePolicyTest {
    private class Harness(
        emergencyKilled: Boolean = false,
        cloudPreferred: Boolean = false,
        engineReady: Boolean = true,
        engineInitialized: Boolean = true,
        voiceActive: Boolean = false,
        dictationActive: Boolean = false,
        meetingActive: Boolean = false,
        approvalActive: Boolean = false,
        elderCare: Boolean = false,
        deferredIo: Boolean = false,
    ) {
        val warmUps = mutableListOf<Boolean>()
        var releases = 0
        val pendingIo = ArrayDeque<() -> Unit>()
        val policy = VoiceSessionLifecyclePolicy(
            emergencyKilled = { emergencyKilled },
            cloudPreferred = { cloudPreferred },
            engineReady = { engineReady },
            engineInitialized = { engineInitialized },
            voiceActive = { voiceActive },
            dictationActive = { dictationActive },
            meetingActive = { meetingActive },
            approvalActive = { approvalActive },
            elderCare = { elderCare },
            warmUpEngine = { elder -> warmUps += elder },
            releaseModel = { releases++ },
            runIo = { task -> if (deferredIo) pendingIo.addLast(task) else task() },
        )
    }

    @Test
    fun appResumeNeverWarmsUpAndFirstActiveTriggerWarmsOnlyOnce() {
        val h = Harness(elderCare = true)
        h.policy.warmUpIfPreferred(LocalAsrWarmupTrigger.APP_RESUME)
        assertTrue(h.warmUps.isEmpty())
        h.policy.warmUpIfPreferred(LocalAsrWarmupTrigger.VOICE_CALL)
        h.policy.warmUpIfPreferred(LocalAsrWarmupTrigger.DIRECT_DICTATION)
        h.policy.warmUpIfPreferred(LocalAsrWarmupTrigger.VOICE_CALL)
        assertEquals(listOf(true), h.warmUps)
    }

    @Test
    fun emergencyCloudPreferenceOrActiveSurfaceBlocksWarmUp() {
        val emergency = Harness(emergencyKilled = true)
        emergency.policy.warmUpIfPreferred(LocalAsrWarmupTrigger.VOICE_CALL)
        assertTrue(emergency.warmUps.isEmpty())

        val cloud = Harness(cloudPreferred = true)
        cloud.policy.warmUpIfPreferred(LocalAsrWarmupTrigger.VOICE_CALL)
        assertTrue(cloud.warmUps.isEmpty())

        val activeCases = listOf(
            Harness(voiceActive = true),
            Harness(dictationActive = true),
            Harness(meetingActive = true),
            Harness(approvalActive = true),
        )
        for (h in activeCases) {
            h.policy.warmUpIfPreferred(LocalAsrWarmupTrigger.VOICE_CALL)
            assertTrue(h.warmUps.isEmpty())
        }
    }

    @Test
    fun releaseStaysBlockedWhenAnyVoiceSessionSurfaceIsActive() {
        val activeCases = listOf(
            Harness(voiceActive = true),
            Harness(dictationActive = true),
            Harness(meetingActive = true),
            Harness(approvalActive = true),
        )
        for (h in activeCases) {
            h.policy.releaseIfNeeded(20)
            assertEquals(0, h.releases)
        }
        val idle = Harness()
        idle.policy.releaseIfNeeded(19)
        assertEquals(0, idle.releases)
        idle.policy.releaseIfNeeded(20)
        assertEquals(1, idle.releases)
    }

    @Test
    fun releaseReentryGuardDeduplicatesWhileIoIsPending() {
        val h = Harness(deferredIo = true)
        h.policy.warmUpIfPreferred(LocalAsrWarmupTrigger.VOICE_CALL)
        assertEquals(1, h.warmUps.size)

        h.policy.releaseIfNeeded(20)
        h.policy.releaseIfNeeded(20)
        assertEquals(1, h.pendingIo.size)
        assertEquals(0, h.releases)

        h.pendingIo.removeFirst().invoke()
        assertEquals(1, h.releases)
        h.policy.releaseIfNeeded(20)
        assertEquals(1, h.pendingIo.size)
        h.pendingIo.removeFirst().invoke()
        assertEquals(2, h.releases)
    }

    @Test
    fun releaseResetsWarmupLatchAndRequiresInitializedEngine() {
        val uninitialized = Harness(engineInitialized = false)
        uninitialized.policy.warmUpIfPreferred(LocalAsrWarmupTrigger.VOICE_CALL)
        assertEquals(1, uninitialized.warmUps.size)
        uninitialized.policy.releaseIfNeeded(20)
        assertEquals(0, uninitialized.releases)
        uninitialized.policy.warmUpIfPreferred(LocalAsrWarmupTrigger.VOICE_CALL)
        assertEquals(2, uninitialized.warmUps.size)

        val initialized = Harness()
        initialized.policy.warmUpIfPreferred(LocalAsrWarmupTrigger.VOICE_CALL)
        initialized.policy.releaseIfNeeded(20)
        assertEquals(1, initialized.releases)
        initialized.policy.warmUpIfPreferred(LocalAsrWarmupTrigger.VOICE_CALL)
        assertEquals(2, initialized.warmUps.size)
    }
}