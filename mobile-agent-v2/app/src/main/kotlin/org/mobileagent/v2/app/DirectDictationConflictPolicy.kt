package org.mobileagent.v2.app

/** Pure decision for conflicts that actually reserve or use audio capture. */
internal object DirectDictationConflictPolicy {
    fun microphoneInUse(
        meetingRecording: Boolean,
        liveVoiceSession: Boolean,
        audioInCallMode: Boolean,
        audioInCommunicationMode: Boolean,
    ): Boolean = meetingRecording || liveVoiceSession || audioInCallMode || audioInCommunicationMode
}
