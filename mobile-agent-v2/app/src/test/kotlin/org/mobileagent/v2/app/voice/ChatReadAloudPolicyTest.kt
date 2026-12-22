package org.mobileagent.v2.app.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.chat.ChatReadAloud
import org.mobileagent.v2.app.voice.plugins.CascadeAsrBridge

class ChatReadAloudPolicyTest {
    private class NoOpAsrBridge : CascadeAsrBridge {
        var startCalls = 0
        var stopCalls = 0

        override fun startListening(
            canListen: () -> Boolean,
            onPartial: (String) -> Unit,
            onFinal: (String) -> Unit,
            onError: (String) -> Unit,
        ): Boolean {
            startCalls++
            return true
        }

        override fun stopListening() {
            stopCalls++
        }
    }

    @Test
    fun chatSpeechBlockedWhenVoiceAudioOrApprovalAudioIsActive() {
        assertFalse(ChatReadAloudPolicy.canSpeak(true, false, false, false))
        assertFalse(ChatReadAloudPolicy.canSpeak(false, true, false, false))
        assertFalse(ChatReadAloudPolicy.canSpeak(false, false, true, false))
        assertFalse(ChatReadAloudPolicy.canSpeak(false, false, false, true))
        assertTrue(ChatReadAloudPolicy.canSpeak(false, false, false, false))
    }

    @Test
    fun overlaySpeechBlockedDuringMeetingDictationPlaybackOrProgressSuppression() {
        assertFalse(ChatReadAloudPolicy.canSpeakOverlay(true, meetingActive = true, dictating = false, playing = false, progressSuppressed = false))
        assertFalse(ChatReadAloudPolicy.canSpeakOverlay(true, meetingActive = false, dictating = true, playing = false, progressSuppressed = false))
        assertFalse(ChatReadAloudPolicy.canSpeakOverlay(true, meetingActive = false, dictating = false, playing = true, progressSuppressed = false))
        assertFalse(ChatReadAloudPolicy.canSpeakOverlay(true, meetingActive = false, dictating = false, playing = false, progressSuppressed = true))
        assertFalse(ChatReadAloudPolicy.canSpeakOverlay(false, meetingActive = false, dictating = false, playing = false, progressSuppressed = false))
        assertTrue(ChatReadAloudPolicy.canSpeakOverlay(true, meetingActive = false, dictating = false, playing = false, progressSuppressed = false))
    }

    @Test
    fun listenAndDictationGatesRequireSessionPermissionAndAvailableSurface() {
        assertTrue(ChatReadAloudPolicy.canListen(true, true, true, true))
        assertFalse(ChatReadAloudPolicy.canListen(false, true, true, true))
        assertFalse(ChatReadAloudPolicy.canListen(true, false, true, true))
        assertFalse(ChatReadAloudPolicy.canListen(true, true, false, true))
        assertFalse(ChatReadAloudPolicy.canListen(true, true, true, false))

        assertTrue(ChatReadAloudPolicy.canDictate(true, true, meetingListening = false, canStartDirectDictation = true, hasMicPermission = true))
        assertFalse(ChatReadAloudPolicy.canDictate(true, true, meetingListening = true, canStartDirectDictation = true, hasMicPermission = true))
        assertFalse(ChatReadAloudPolicy.canDictate(false, true, meetingListening = false, canStartDirectDictation = true, hasMicPermission = true))
        assertFalse(ChatReadAloudPolicy.canDictate(true, true, meetingListening = false, canStartDirectDictation = false, hasMicPermission = true))
        assertFalse(ChatReadAloudPolicy.canDictate(true, true, meetingListening = false, canStartDirectDictation = true, hasMicPermission = false))
    }

    @Test
    fun readAloudToggleRespectsPolicyAndRepeatedStopIsIdempotent() {
        var canSpeak = false
        var stopSpeechCalls = 0
        var changed = 0
        val asr = NoOpAsrBridge()
        val chat = ChatReadAloud(
            canSpeak = { canSpeak },
            speak = { _, _, _, _ -> },
            stopSpeech = { stopSpeechCalls++ },
            onChanged = { changed++ },
            asr = asr,
            dictationAsr = asr,
            canListen = { true },
            canDictate = { true },
            schedule = { _, _ -> },
            nowMs = { 0L },
            onDictated = { _, _ -> },
            onDictationError = { _ -> },
        )
        val item = ChatReadAloud.Item("s1", "m1", "今天天气很好，我们出去走走吧。")
        chat.toggle(item)
        assertNull(chat.playing)

        canSpeak = true
        chat.toggle(item)
        assertEquals(item, chat.playing)
        chat.stop()
        chat.stop()
        chat.stop()
        assertNull(chat.playing)
        assertEquals(1, stopSpeechCalls)
        assertEquals(2, changed)
        assertTrue(asr.startCalls >= 1)
    }
}