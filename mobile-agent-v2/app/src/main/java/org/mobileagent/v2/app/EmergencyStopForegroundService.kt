package org.mobileagent.v2.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import org.mobileagent.v2.app.terminal.WorkstationWakeLockPolicy

enum class OverlayReadyState { STARTING, ATTACHED, UNAVAILABLE, STOPPED }

data class OverlayStatus(
    val state: OverlayReadyState,
    val reason: String? = null,
    val servicePromoted: Boolean = false,
)

/** Keeps task processing in the foreground and hosts the emergency notification. */
class EmergencyStopForegroundService : Service() {
    private var lastNotificationLabel = ""
    private var stopping = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (stopping) return START_NOT_STICKY
        if (currentService !== this && !promoteToForeground()) return START_NOT_STICKY
        if (intent?.action == actionTriggerKill(this)) {
            EmergencyStopBus.GLOBAL.triggerKill(EmergencyStopSource.NOTIFICATION_ACTION)
        }
        finishStartup(reconcileCapsule())
        return if (stopping || EmergencyStopBus.GLOBAL.isKilled()) START_NOT_STICKY else START_STICKY
    }

    private fun promoteToForeground(): Boolean {
        try {
            createNotificationChannel()
            val label = activeNotificationLabel()
            startForeground(NOTIFICATION_ID, buildNotification(label))
            lastNotificationLabel = label
        } catch (error: RuntimeException) {
            reportDiagnostic("FOREGROUND_START_FAILED", error)
            finishStartup(OverlayStatus(OverlayReadyState.UNAVAILABLE, "FOREGROUND_START_FAILED"))
            stopSelf()
            return false
        }
        currentService = this
        return true
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun updateNotification() {
        val label = activeNotificationLabel()
        if (label == lastNotificationLabel) return
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(label))
            lastNotificationLabel = label
        } catch (error: RuntimeException) {
            reportDiagnostic("NOTIFICATION_UPDATE_FAILED", error)
        }
    }

    private fun activeNotificationLabel(): String =
        workstationProgressLabel?.takeIf { !EmergencyStopBus.GLOBAL.isKilled() }
            ?: EmergencyStopCapsule.snapshot().phase.label()

    private fun buildNotification(label: String): Notification {
        val actionIntent = Intent(this, EmergencyStopForegroundService::class.java).setAction(actionTriggerKill(this))
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val action = PendingIntent.getService(this, REQUEST_KILL, actionIntent, pendingFlags)
        val icon = Icon.createWithResource(this, android.R.drawable.ic_lock_power_off)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle("V2 全局急停")
            .setContentText(label)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(icon, "立即急停", action).build())
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "V2 全局急停", NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onDestroy() {
        releaseWorkstationWakeLock()
        if (currentService === this) currentService = null
        runOnMain { runCatching { refreshCapsuleHosts() } }
        super.onDestroy()
    }

    companion object {
        const val ACTION_TRIGGER_KILL = "${BuildConfig.APPLICATION_ID}.action.TRIGGER_KILL"

        fun actionTriggerKill(context: Context): String = "${context.packageName}.action.TRIGGER_KILL"
        private const val CHANNEL_ID = "v2_emergency_stop"
        private const val NOTIFICATION_ID = 0x5201
        private const val REQUEST_KILL = 0x5202
        private const val TAG = "V2EmergencyOverlay"
        private const val READY_TIMEOUT_MILLIS = 2_500L

        private var currentService: EmergencyStopForegroundService? = null
        @Volatile private var status = OverlayStatus(OverlayReadyState.STOPPED)
        @Volatile private var workstationProgressLabel: String? = null
        private val wakeLockGuard = Any()
        private var workstationWakeLock: PowerManager.WakeLock? = null
        private val startupHandler by lazy { Handler(Looper.getMainLooper()) }
        private val startupTimeout = Runnable {
            if (status.state == OverlayReadyState.STARTING) {
                reportDiagnostic("SERVICE_START_TIMEOUT", null)
                finishStartup(OverlayStatus(OverlayReadyState.UNAVAILABLE, "SERVICE_START_TIMEOUT"))
            }
        }
        private val runningListeners = mutableSetOf<() -> Unit>()
        private val diagnosticsListeners = mutableSetOf<(String) -> Unit>()
        private val readyCallbacks = ReadyCallbackQueue<(OverlayStatus) -> Unit>()

        init {
            EmergencyStopBus.GLOBAL.addListener {
                if (Looper.myLooper() == Looper.getMainLooper()) refreshEmergencyStatus()
                else startupHandler.post(::refreshEmergencyStatus)
            }
        }

        fun overlayStatus(): OverlayStatus = status

        /** Requests promotion while the Activity is in front, then reports attachment readiness. */
        @MainThread
        fun ensureVisible(context: Context, onReady: ((OverlayStatus) -> Unit)? = null) {
            EmergencyStopCapsule.setVisible(true)
            if (onReady != null) readyCallbacks.add(onReady)
            if (currentService != null) {
                finishStartup(reconcileCapsule())
                return
            }
            if (status.state == OverlayReadyState.STARTING) return
            updateOverlayStatus(OverlayStatus(OverlayReadyState.STARTING))
            startupHandler.postDelayed(startupTimeout, READY_TIMEOUT_MILLIS)
            try {
                ContextCompat.startForegroundService(
                    context.applicationContext,
                    Intent(context, EmergencyStopForegroundService::class.java),
                )
            } catch (error: RuntimeException) {
                reportDiagnostic("SERVICE_START_FAILED", error)
                finishStartup(OverlayStatus(OverlayReadyState.UNAVAILABLE, "SERVICE_START_FAILED"))
            }
        }

        @MainThread
        internal fun addRunningListener(listener: () -> Unit) {
            runningListeners.add(listener)
        }

        @MainThread
        internal fun removeRunningListener(listener: () -> Unit) {
            runningListeners.remove(listener)
        }

        @MainThread
        internal fun addDiagnosticsListener(listener: (String) -> Unit) {
            diagnosticsListeners.add(listener)
        }

        @MainThread
        internal fun removeDiagnosticsListener(listener: (String) -> Unit) {
            diagnosticsListeners.remove(listener)
        }

        @MainThread
        internal fun publishTaskPhase(phase: TaskCapsulePhase) {
            EmergencyStopCapsule.publish(phase)
            refreshCapsuleHosts()
            currentService?.updateNotification()
        }

        /** Returns whether an attached capsule can keep the display awake. */
        @MainThread
        fun setKeepScreenOn(enabled: Boolean): Boolean {
            EmergencyStopCapsule.setKeepScreenOn(enabled)
            return refreshCapsuleHosts().state == OverlayReadyState.ATTACHED && !EmergencyStopBus.GLOBAL.isKilled()
        }

        @MainThread
        fun hide(context: Context, keepForeground: Boolean = false) {
            EmergencyStopCapsule.setVisible(false)
            if (keepForeground) {
                refreshCapsuleHosts()
                return
            }
            val service = currentService
            try {
                if (context.stopService(Intent(context, EmergencyStopForegroundService::class.java))) {
                    service?.stopping = true
                    currentService = null
                }
            } catch (error: RuntimeException) {
                reportDiagnostic("SERVICE_STOP_FAILED", error)
            }
            finishStartup(reconcileCapsule())
        }

        /** Fully tears down overlay, WakeLock, notification, and foreground service on explicit app exit. */
        @MainThread
        fun shutdownForAppExit(context: Context) {
            val appCtx = context.applicationContext
            workstationProgressLabel = null
            releaseWorkstationWakeLock()
            EmergencyStopCapsule.clearTask()
            EmergencyStopCapsule.setKeepScreenOn(false)
            EmergencyStopCapsule.setVisible(false)
            startupHandler.removeCallbacks(startupTimeout)
            val service = currentService
            currentService = null
            if (service != null) {
                service.stopping = true
                try {
                    service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
                } catch (_: RuntimeException) {
                }
                try {
                    service.stopSelf()
                } catch (_: RuntimeException) {
                }
            }
            try {
                appCtx.stopService(Intent(appCtx, EmergencyStopForegroundService::class.java))
            } catch (error: RuntimeException) {
                reportDiagnostic("SERVICE_STOP_FAILED", error)
            }
            try {
                appCtx.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            } catch (_: RuntimeException) {
            }
            readyCallbacks.clear()
            runOnMain { runCatching { reconcileCapsule() } }
            updateOverlayStatus(OverlayStatus(OverlayReadyState.STOPPED))
        }

        @MainThread
        internal fun refreshCapsuleHosts(): OverlayStatus {
            val result = reconcileCapsule()
            if (status.state == OverlayReadyState.STARTING) return result
            updateOverlayStatus(result)
            return status
        }

        private fun runOnMain(action: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                action()
            } else {
                startupHandler.post(action)
            }
        }

        private fun reconcileCapsule(): OverlayStatus =
            EmergencyStopCapsule.reconcile(Mode1AccessibilityService.current, currentService)

        /**
         * Updates the foreground progress notification and bounded 20-minute `PARTIAL_WAKE_LOCK`
         * for background Workstation Agent runs. Always releases the WakeLock immediately when
         * [active] is false or when emergency stop is triggered.
         */
        fun publishWorkstationProgress(context: Context, active: Boolean, label: String?) {
            val appCtx = context.applicationContext
            if (!active || EmergencyStopBus.GLOBAL.isKilled()) {
                workstationProgressLabel = null
                releaseWorkstationWakeLock()
                startupHandler.post { currentService?.updateNotification() }
                return
            }
            val clean = label?.replace(Regex("[\\r\\n\\t]+"), " ")?.trim()?.take(96).orEmpty()
            workstationProgressLabel = if (clean.isEmpty()) "Abel 工作站运行中" else "Abel 工作站 · $clean"
            acquireBoundedWorkstationWakeLock(appCtx)
            startupHandler.post {
                val running = currentService
                if (running != null) {
                    running.updateNotification()
                } else {
                    runCatching {
                        ContextCompat.startForegroundService(
                            appCtx,
                            Intent(appCtx, EmergencyStopForegroundService::class.java),
                        )
                    }.onFailure { err ->
                        reportDiagnostic("WORKSTATION_FGS_START_FAILED", err)
                    }
                }
            }
        }

        private fun acquireBoundedWorkstationWakeLock(appContext: Context) {
            synchronized(wakeLockGuard) {
                runCatching {
                    val pm = appContext.getSystemService(PowerManager::class.java) ?: return
                    val wl = workstationWakeLock ?: pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "${appContext.packageName}:WorkstationAgent",
                    ).apply {
                        setReferenceCounted(false)
                        workstationWakeLock = this
                    }
                    if (!wl.isHeld) {
                        wl.acquire(WorkstationWakeLockPolicy.WAKE_LOCK_TIMEOUT_MS)
                    }
                }
            }
        }

        private fun releaseWorkstationWakeLock() {
            synchronized(wakeLockGuard) {
                runCatching {
                    val wl = workstationWakeLock
                    if (wl != null && wl.isHeld) {
                        wl.release()
                    }
                }
            }
        }

        private fun refreshEmergencyStatus() {
            // The old task was stopped by either the kill or the reset.
            EmergencyStopCapsule.clearTask()
            if (EmergencyStopBus.GLOBAL.isKilled()) {
                workstationProgressLabel = null
                releaseWorkstationWakeLock()
                EmergencyStopCapsule.setKeepScreenOn(false)
            }
            refreshCapsuleHosts()
            currentService?.updateNotification()
        }

        internal fun reportDiagnostic(code: String, error: Throwable?) {
            val type = error?.javaClass?.simpleName?.let { " ($it)" }.orEmpty()
            Log.w(TAG, "Emergency overlay $code$type")
            diagnosticsListeners.toList().forEach { listener -> runCatching { listener(code + type) } }
        }

        private fun finishStartup(result: OverlayStatus) {
            startupHandler.removeCallbacks(startupTimeout)
            val callbacks = readyCallbacks.drainAll()
            updateOverlayStatus(result)
            callbacks.forEach { callback -> runCatching { callback(result) } }
        }

        private fun updateOverlayStatus(result: OverlayStatus) {
            if (status == result) return
            status = result
            if (result.reason == "OVERLAY_PERMISSION_REQUIRED") reportDiagnostic(result.reason, null)
            runningListeners.toList().forEach { listener -> runCatching { listener() } }
        }
    }
}
