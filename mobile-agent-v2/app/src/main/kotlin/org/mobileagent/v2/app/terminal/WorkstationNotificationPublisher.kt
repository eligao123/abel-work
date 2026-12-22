package org.mobileagent.v2.app.terminal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import org.mobileagent.v2.app.MainActivity
import org.mobileagent.v2.app.Mode1AccessibilityService

enum class WorkstationNotificationEvent(internal val notificationId: Int) {
    L2_APPROVAL(0x5311),
    FINAL_REVIEW(0x5312),
}

data class WorkstationNotificationRoute(
    val openWorkstationTab: Boolean,
    val event: WorkstationNotificationEvent?,
    val runId: String?,
)

/**
 * Pure-Kotlin notification route parser and sanitized copy formatter (100% JVM-testable).
 */
object WorkstationNotificationRouter {
    const val EXTRA_TARGET_TAB: String = "mars_target_tab"
    const val EXTRA_WORKSTATION_EVENT: String = "mars_workstation_event"
    const val EXTRA_WORKSTATION_RUN_ID: String = "mars_workstation_run_id"
    const val TARGET_TAB_WORKSTATION: String = "WORKSTATION"

    private const val MAX_SUMMARY_CHARS = 120

    fun parseRoute(
        targetTabExtra: String?,
        eventExtra: String?,
        runIdExtra: String?,
    ): WorkstationNotificationRoute {
        val openWorkstation = targetTabExtra.equals(TARGET_TAB_WORKSTATION, ignoreCase = true)
        val event = eventExtra?.trim()?.let { raw ->
            runCatching { WorkstationNotificationEvent.valueOf(raw) }.getOrNull()
        }
        val runId = runIdExtra?.trim()?.takeIf { it.isNotEmpty() }?.take(64)
        return WorkstationNotificationRoute(
            openWorkstationTab = openWorkstation || event != null,
            event = event,
            runId = runId,
        )
    }

    internal fun routeExtras(event: WorkstationNotificationEvent, runId: String): Map<String, String> = mapOf(
        EXTRA_TARGET_TAB to TARGET_TAB_WORKSTATION,
        EXTRA_WORKSTATION_EVENT to event.name,
        EXTRA_WORKSTATION_RUN_ID to runId,
    )

    internal fun openIntent(context: Context, event: WorkstationNotificationEvent, runId: String): Intent =
        Intent(context, MainActivity::class.java).apply {
            setPackage(context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            routeExtras(event, runId).forEach { (key, value) -> putExtra(key, value) }
        }

    fun formatL2ApprovalBody(toolName: String, targetDisplay: String, taintEscalated: Boolean): String {
        val cleanTool = sanitize(toolName, 32)
        val cleanTarget = sanitize(targetDisplay, 76)
        val prefix = if (taintEscalated) "[Gate1 锁升 L2] " else ""
        return "${prefix}待审批 $cleanTool · $cleanTarget".take(MAX_SUMMARY_CHARS)
    }

    fun formatFinalReviewBody(
        summary: String,
        fileCount: Int,
        elapsedMs: Long,
        isFailure: Boolean,
    ): String {
        val seconds = (elapsedMs / 1000L).coerceAtLeast(0L)
        val cleanSummary = sanitize(summary, 72)
        val stateTag = if (isFailure) "熔断待审" else "已完成"
        return "$stateTag · 改动 $fileCount 个文件 · 耗时 ${seconds}s · $cleanSummary".take(MAX_SUMMARY_CHARS)
    }

    internal fun sanitize(raw: String, maxChars: Int = MAX_SUMMARY_CHARS): String {
        val singleLine = raw
            .replace(Regex("[\\u0000-\\u001F\\u007F]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val redacted = singleLine
            .replace(Regex("(?i)(bearer\\s+|sk-[A-Za-z0-9_-]{8,}|api[_-]?key\\s*=\\s*\\S+)"), "[REDACTED]")
        return redacted.take(maxChars)
    }
}

/**
 * Pure-Kotlin WakeLock lifecycle policy ensuring bounded 20-minute `PARTIAL_WAKE_LOCK` is held
 * strictly while [AgentRunState.Running] and immediately released on every other state
 * (`WaitingL2Approval`, `PendingFinalReview`, `Completed`, `HaltedByEmergencyStop`, `Failed`, `Idle`).
 */
object WorkstationWakeLockPolicy {
    const val WAKE_LOCK_TIMEOUT_MS: Long = 20L * 60L * 1000L

    fun shouldHoldWakeLock(state: AgentRunState): Boolean =
        state is AgentRunState.Running || state is AgentRunState.Planning
}

interface WakeLockHandle {
    fun acquire(timeoutMs: Long)
    fun release()
    val isHeld: Boolean
}

class WorkstationWakeLockController(
    private val handle: WakeLockHandle,
    private val timeoutMs: Long = WorkstationWakeLockPolicy.WAKE_LOCK_TIMEOUT_MS,
) {
    private val lock = Any()

    fun syncForState(state: AgentRunState) = synchronized(lock) {
        if (WorkstationWakeLockPolicy.shouldHoldWakeLock(state)) {
            if (!handle.isHeld) {
                handle.acquire(timeoutMs)
            }
        } else {
            releaseNowLocked()
        }
    }

    fun releaseNow() = synchronized(lock) {
        releaseNowLocked()
    }

    private fun releaseNowLocked() {
        if (handle.isHeld) {
            runCatching { handle.release() }
        }
    }
}

/**
 * Android high-priority notification publisher for Workstation L2 approval prompts and
 * background completion/review alerts. Compatible with `minSdk = 28` and dynamic `packageName`.
 */
object WorkstationNotificationPublisher {
    const val CHANNEL_WORKSTATION_ALERTS: String = "v2_workstation_alerts"
    private const val NOTIFICATION_TAG = "v2_workstation_alert"

    fun publishL2ApprovalNeeded(
        context: Context,
        runId: String,
        pending: PendingL2Request,
    ) {
        val body = WorkstationNotificationRouter.formatL2ApprovalBody(
            toolName = pending.call.toolName,
            targetDisplay = pending.targetDisplay,
            taintEscalated = pending.ticket.taintEscalated,
        )
        publishHighPriorityAlert(
            context = context,
            title = "Abel 等待 L2 审批",
            body = body,
            event = WorkstationNotificationEvent.L2_APPROVAL,
            runId = runId,
        )
    }

    fun publishFinalReviewReady(
        context: Context,
        runId: String,
        summary: String,
        fileCount: Int,
        elapsedMs: Long,
        isFailure: Boolean,
    ) {
        val body = WorkstationNotificationRouter.formatFinalReviewBody(
            summary = summary,
            fileCount = fileCount,
            elapsedMs = elapsedMs,
            isFailure = isFailure,
        )
        publishHighPriorityAlert(
            context = context,
            title = "工作站任务完成，待审查验收",
            body = body,
            event = WorkstationNotificationEvent.FINAL_REVIEW,
            runId = runId,
        )
    }

    fun cancelAlerts(context: Context) {
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            cancelAlerts { tag, id -> manager.cancel(tag, id) }
        }
    }

    internal fun cancelAlerts(cancel: (tag: String, id: Int) -> Unit) {
        WorkstationNotificationEvent.entries.forEach { cancel(NOTIFICATION_TAG, it.notificationId) }
    }

    internal fun dispatchAlert(
        event: WorkstationNotificationEvent,
        postToIsland: () -> Boolean,
        notifySystem: (tag: String, id: Int) -> Unit,
    ) {
        if (!runCatching(postToIsland).getOrDefault(false)) {
            notifySystem(NOTIFICATION_TAG, event.notificationId)
        }
    }

    fun parseRouteFromIntent(intent: Intent?): WorkstationNotificationRoute =
        WorkstationNotificationRouter.parseRoute(
            targetTabExtra = intent?.getStringExtra(WorkstationNotificationRouter.EXTRA_TARGET_TAB),
            eventExtra = intent?.getStringExtra(WorkstationNotificationRouter.EXTRA_WORKSTATION_EVENT),
            runIdExtra = intent?.getStringExtra(WorkstationNotificationRouter.EXTRA_WORKSTATION_RUN_ID),
        )

    private fun publishHighPriorityAlert(
        context: Context,
        title: String,
        body: String,
        event: WorkstationNotificationEvent,
        runId: String,
    ) {
        runCatching {
            val appCtx = context.applicationContext
            val launchIntent = WorkstationNotificationRouter.openIntent(appCtx, event, runId)
            dispatchAlert(
                event = event,
                postToIsland = {
                    Mode1AccessibilityService.postMarsAlertToIsland(
                        key = "workstation:${event.name}:$runId",
                        title = title,
                        body = body,
                        openIntent = launchIntent,
                    )
                },
            ) { tag, id ->
                val manager = appCtx.getSystemService(NotificationManager::class.java) ?: return@dispatchAlert
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_WORKSTATION_ALERTS,
                        "Abel 工作站审批与完工通知",
                        NotificationManager.IMPORTANCE_HIGH,
                    ).apply {
                        description = "L2 高危审批提醒与后台工作站任务完成验收通知"
                    },
                )
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                val pendingIntent = PendingIntent.getActivity(appCtx, id, launchIntent, flags)
                val icon = Icon.createWithResource(appCtx, android.R.drawable.ic_dialog_info)
                val notification = Notification.Builder(appCtx, CHANNEL_WORKSTATION_ALERTS)
                    .setSmallIcon(icon)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(Notification.BigTextStyle().bigText(body))
                    .setAutoCancel(true)
                    .setCategory(Notification.CATEGORY_STATUS)
                    .setContentIntent(pendingIntent)
                    .build()
                manager.notify(tag, id, notification)
            }
        }
    }
}
