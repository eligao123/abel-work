package org.mobileagent.v2.app.office

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import org.mobileagent.v2.app.voice.plugins.AndroidSpeechRecognizerAsrBridge

internal class OfficeMeetingRuntime(
    private val appContext: Context,
    private val mainHandler: Handler,
    private val stopChatReadAloud: () -> Unit,
    private val appendChatReply: (sessionId: String, text: String) -> Unit,
    private val approvalAudioHeld: () -> Boolean,
    private val isEmergencyKilled: () -> Boolean,
) {
    val meetingMinutes = MeetingMinutesController()
    val officeWebhook = OfficeWebhookConnector()
    private val meetingAsrBridge by lazy { AndroidSpeechRecognizerAsrBridge(appContext) }
    @Volatile private var meetingListenActive = false

    val isListening: Boolean get() = meetingListenActive

    fun interruptListening() {
        meetingListenActive = false
        runCatching { meetingAsrBridge.stopListening() }
    }

    fun savedOfficeWebhookUrl(): String =
        appContext.getSharedPreferences("mars_office_prefs", Context.MODE_PRIVATE)
            .getString("webhook_url", "").orEmpty().trim()

    fun saveOfficeWebhookUrl(url: String) {
        appContext.getSharedPreferences("mars_office_prefs", Context.MODE_PRIVATE)
            .edit().putString("webhook_url", url.trim()).apply()
    }

    fun startSilentMeetingCapture(title: String = "会议纪要"): Boolean {
        val hasMic = appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic) return false
        stopChatReadAloud()
        meetingMinutes.startMeeting(title)
        meetingListenActive = true
        scheduleNextMeetingListenSegment()
        return true
    }

    fun finishSilentMeetingCapture(sessionId: String): MeetingMinutesController.MeetingMinutesReport? {
        meetingListenActive = false
        runCatching { meetingAsrBridge.stopListening() }
        val report = meetingMinutes.finishMeeting() ?: return null
        appendChatReply(sessionId, report.markdownMinutes)
        return report
    }

    private fun scheduleNextMeetingListenSegment() {
        if (!meetingListenActive || isEmergencyKilled()) return
        if (meetingMinutes.snapshot().state != MeetingMinutesController.State.RECORDING) return
        mainHandler.post {
            if (!meetingListenActive || isEmergencyKilled()) return@post
            meetingAsrBridge.startListeningWithResult(
                canListen = {
                    meetingListenActive && !isEmergencyKilled() && !approvalAudioHeld()
                },
                onPartial = {},
                onFinal = { rec ->
                    if (rec.text.isNotBlank()) meetingMinutes.appendTranscript(rec.text)
                    if (meetingListenActive) mainHandler.postDelayed({ scheduleNextMeetingListenSegment() }, 250L)
                },
                onError = { _ ->
                    if (meetingListenActive) mainHandler.postDelayed({ scheduleNextMeetingListenSegment() }, 700L)
                },
                onSpeechStarted = {},
            )
        }
    }
}