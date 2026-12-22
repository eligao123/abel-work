package org.mobileagent.v2.app.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat

/**
 * JVM-testable lifecycle gate for the voice foreground service.
 *
 * The Android service can be created asynchronously after [startForegroundService] returns.
 * Keeping this state separately prevents duplicate starts while the first request is pending,
 * and keeps the service reference until [onDestroy] has completed.
 */
internal class VoiceForegroundServiceLifecycleGate {
    data class StartDecision(
        val shouldStartService: Boolean,
        val shouldUpdateRunningService: Boolean,
    )

    data class StopDecision(
        val wasActiveSession: Boolean,
        val canClearImmediately: Boolean,
    )

    private var serviceAlive = false
    private var startRequested = false
    private var stopRequested = false
    private var activeSession = false
    private var restartAfterDestroy = false

    @Synchronized
    fun requestStart(): StartDecision {
        if (stopRequested && serviceAlive) restartAfterDestroy = true
        activeSession = true
        stopRequested = false
        return when {
            serviceAlive -> StartDecision(false, true)
            startRequested -> StartDecision(false, false)
            else -> {
                startRequested = true
                StartDecision(true, false)
            }
        }
    }

    @Synchronized
    fun markServiceCreated() {
        serviceAlive = true
    }

    @Synchronized
    fun requestStop(): StopDecision {
        val wasActive = activeSession
        activeSession = false
        restartAfterDestroy = false
        stopRequested = true
        val canClear = !serviceAlive && !startRequested
        if (canClear) stopRequested = false
        return StopDecision(wasActive, canClear)
    }

    @Synchronized
    fun shouldStopBeforePromotion(): Boolean = stopRequested && !activeSession

    @Synchronized
    fun markDestroyed(): Boolean {
        serviceAlive = false
        startRequested = false
        val restart = restartAfterDestroy
        restartAfterDestroy = false
        stopRequested = false
        return restart
    }

    @Synchronized
    fun markPromotionFinished() {
        startRequested = false
    }

    @Synchronized
    fun isActiveSession(): Boolean = activeSession
}

/**
 * Explicit microphone foreground service displayed whenever a real-time voice session is active.
 * Guarantees visible status-bar indication of microphone usage plus a one-tap Stop action.
 * Compatible with API 28 (`workstation`) through API 35 (`standard`).
 */
class VoiceSessionForegroundService : Service() {
    @Volatile
    private var foregroundPromoted = false

    @Volatile
    private var latestNotification: NotificationState? = null

    override fun onCreate() {
        super.onCreate()
        synchronized(lifecycleLock) {
            lifecycleGate.markServiceCreated()
            currentService = this
            latestNotification = pendingNotification
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == actionStopVoice(this)) {
            val callback = synchronized(lifecycleLock) {
                val requestedToken = intent.getLongExtra(EXTRA_SESSION_TOKEN, Long.MIN_VALUE)
                if (requestedToken != activeSessionToken) return@synchronized null
                val stop = lifecycleGate.requestStop()
                onStopRequested.takeIf { stop.wasActiveSession }.also {
                    onStopRequested = null
                }
            }
            val requestedToken = intent.getLongExtra(EXTRA_SESSION_TOKEN, Long.MIN_VALUE)
            if (requestedToken != currentSessionToken()) return START_NOT_STICKY
            callback?.invoke()
            stopSelf()
            return START_NOT_STICKY
        }
        val intentNotification = NotificationState(
            engineLabel = intent?.getStringExtra(EXTRA_ENGINE_LABEL)?.takeIf { it.isNotBlank() } ?: "实时语音",
            statusText = intent?.getStringExtra(EXTRA_STATUS_TEXT)?.takeIf { it.isNotBlank() } ?: "实时语音通话进行中",
            sessionToken = intent?.getLongExtra(EXTRA_SESSION_TOKEN, Long.MIN_VALUE)
                ?.takeUnless { it == Long.MIN_VALUE }
                ?: currentSessionToken(),
        )
        synchronized(lifecycleLock) {
            if (lifecycleGate.shouldStopBeforePromotion()) {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        latestNotification = synchronized(lifecycleLock) {
            pendingNotification ?: intentNotification
        }
        val promoted = promoteToForeground(latestNotification!!.engineLabel, latestNotification!!.statusText)
        if (!promoted) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        val restart = synchronized(lifecycleLock) {
            if (currentService === this) currentService = null
            val shouldRestart = lifecycleGate.markDestroyed()
            if (!lifecycleGate.isActiveSession()) {
                onStopRequested = null
                pendingNotification = null
            }
            shouldRestart
        }
        super.onDestroy()
        if (restart) {
            latestNotification?.let { pending ->
                startOrUpdate(applicationContext, pending.engineLabel, pending.statusText)
            }
        }
    }

    private fun promoteToForeground(engineLabel: String, statusText: String): Boolean {
        return try {
            createChannel()
            val notification = buildNotification(engineLabel, statusText)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            synchronized(lifecycleLock) {
                foregroundPromoted = true
                lifecycleGate.markPromotionFinished()
                pendingNotification = latestNotification
            }
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun updateNotification(engineLabel: String, statusText: String) {
        latestNotification = latestNotification?.copy(engineLabel = engineLabel, statusText = statusText)
            ?: NotificationState(engineLabel, statusText, currentSessionToken())
        if (!foregroundPromoted) return
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, buildNotification(engineLabel, statusText))
        }
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Abel 实时语音通话", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun buildNotification(engineLabel: String, statusText: String): Notification {
        val stopIntent = Intent(this, VoiceSessionForegroundService::class.java)
            .setAction(actionStopVoice(this))
            .putExtra(EXTRA_SESSION_TOKEN, latestNotification?.sessionToken ?: currentSessionToken())
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val stopPending = PendingIntent.getService(this, REQUEST_STOP, stopIntent, pendingFlags)
        val icon = Icon.createWithResource(this, android.R.drawable.ic_btn_speak_now)
        val stopIcon = Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle("实时语音通话进行中 · $engineLabel")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_CALL)
            .addAction(Notification.Action.Builder(stopIcon, "一键停止", stopPending).build())
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "v2_realtime_voice"
        private const val NOTIFICATION_ID = 0x5301
        private const val REQUEST_STOP = 0x5302
        private const val EXTRA_ENGINE_LABEL = "engine_label"
        private const val EXTRA_STATUS_TEXT = "status_text"
        private const val EXTRA_SESSION_TOKEN = "session_token"

        private data class NotificationState(
            val engineLabel: String,
            val statusText: String,
            val sessionToken: Long,
        )

        private val lifecycleLock = Any()
        private val lifecycleGate = VoiceForegroundServiceLifecycleGate()
        private var nextSessionToken = 1L

        @Volatile
        private var activeSessionToken = 0L

        @Volatile
        private var pendingNotification: NotificationState? = null

        @Volatile
        private var currentService: VoiceSessionForegroundService? = null

        @Volatile
        var onStopRequested: (() -> Unit)? = null

        private fun currentSessionToken(): Long = activeSessionToken

        fun actionStopVoice(context: Context): String = "${context.packageName}.action.STOP_VOICE_SESSION"

        fun startOrUpdate(context: Context, engineLabel: String, statusText: String) {
            val appCtx = context.applicationContext
            val startIntent = synchronized(lifecycleLock) {
                val wasActive = lifecycleGate.isActiveSession()
                if (!wasActive) activeSessionToken = nextSessionToken++
                pendingNotification = NotificationState(engineLabel, statusText, activeSessionToken)
                val decision = lifecycleGate.requestStart()
                val running = currentService
                if (decision.shouldUpdateRunningService && running != null) {
                    running.updateNotification(engineLabel, statusText)
                    return@synchronized null
                }
                if (!decision.shouldStartService) return@synchronized null
                Intent(appCtx, VoiceSessionForegroundService::class.java).apply {
                    putExtra(EXTRA_ENGINE_LABEL, engineLabel)
                    putExtra(EXTRA_STATUS_TEXT, statusText)
                    putExtra(EXTRA_SESSION_TOKEN, activeSessionToken)
                }
            }
            val intent = startIntent ?: return
            runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
            }.onFailure {
                synchronized(lifecycleLock) {
                    if (currentService == null) lifecycleGate.markDestroyed()
                }
            }
        }

        /** Updates an existing session notification without reopening a stop/start transition. */
        fun updateStatus(engineLabel: String, statusText: String) {
            val running = synchronized(lifecycleLock) {
                if (!lifecycleGate.isActiveSession()) return
                pendingNotification = NotificationState(engineLabel, statusText, activeSessionToken)
                currentService
            }
            running?.updateNotification(engineLabel, statusText)
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            synchronized(lifecycleLock) { lifecycleGate.requestStop() }
            runCatching {
                appCtx.stopService(Intent(appCtx, VoiceSessionForegroundService::class.java))
            }
            synchronized(lifecycleLock) {
                if (!lifecycleGate.isActiveSession()) {
                    pendingNotification = null
                    onStopRequested = null
                }
            }
        }
    }
}
