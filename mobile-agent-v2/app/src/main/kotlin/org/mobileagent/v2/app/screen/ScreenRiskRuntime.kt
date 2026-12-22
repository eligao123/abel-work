package org.mobileagent.v2.app.screen

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.LanguageMode
import org.mobileagent.v2.app.MainActivity
import org.mobileagent.v2.app.Mode1AccessibilityService
import org.mobileagent.v2.app.ScreenRiskInspector
import org.mobileagent.v2.app.orchestration.OrchestrationDecision
import org.mobileagent.v2.app.orchestration.OrchestrationTask
import java.util.Locale

internal enum class ScreenRiskNotificationRoute {
    ISLAND,
    SYSTEM_NOTIFICATION,
    NONE,
}

internal object ScreenRiskPolicy {
    fun exclusionPackages(
        previousPage: Boolean,
        ownPackage: String,
        launchers: Set<String>,
    ): Set<String> = if (previousPage) launchers + ownPackage else emptySet()

    fun shouldPostResultNotification(excludedPackages: Set<String>, isCurrent: Boolean): Boolean =
        excludedPackages.isNotEmpty() && isCurrent

    fun cleanAdvice(advice: String): String = advice.trim().take(120)

    fun notificationTitle(highRisk: Boolean): String =
        if (highRisk) "Abel 看屏风险预警" else "Abel 看屏结果"

    fun notificationRoute(
        highRisk: Boolean,
        islandPosted: Boolean,
        hasNotificationManager: Boolean,
    ): ScreenRiskNotificationRoute = when {
        !highRisk && islandPosted -> ScreenRiskNotificationRoute.ISLAND
        hasNotificationManager -> ScreenRiskNotificationRoute.SYSTEM_NOTIFICATION
        else -> ScreenRiskNotificationRoute.NONE
    }
}

internal class ScreenRiskRuntime(
    private val appContext: Context,
    private val isAccessibilityConnected: () -> Boolean,
    private val accessibilityService: () -> Mode1AccessibilityService?,
    private val completeReadOnly: (String, String, () -> Boolean) -> CloudSlowBrainProtocol.TextCompletion,
    private val languageMode: () -> LanguageMode,
    private val localeOf: (String, String?) -> Locale,
    private val launcherPackages: () -> Set<String>,
    private val runModelIo: (() -> Unit) -> Unit,
    private val chatSessionId: () -> String,
    private val startVoiceBackgroundTask: (OrchestrationTask.WebResearch, () -> Boolean, String) -> String?,
    private val appendChatReply: (String, String) -> Unit,
    private val announceSpeech: (String, Locale, () -> Boolean, Boolean, () -> Unit) -> Unit,
    private val approvalAudioHeld: () -> Boolean,
    private val emergencyKilled: () -> Boolean,
    private val postMain: (() -> Unit) -> Unit,
) {
    fun screenRiskDecision(
        goal: String,
        sessionId: String?,
        isCurrent: () -> Boolean,
        excludedPackages: Set<String> = emptySet(),
        departingWindowId: Int? = null,
    ): OrchestrationDecision.DirectReply {
        val locale = localeOf(goal, sessionId)
        val result = ScreenRiskInspector(
            acquire = {
                runCatching {
                    if (isAccessibilityConnected()) {
                        accessibilityService()?.screenObserver
                            ?.observeForRisk(isCurrent, excludedPackages, departingWindowId)
                    } else null
                }.getOrNull() ?: ScreenRiskInspector.Capture.Unavailable
            },
            complete = { system, data -> completeReadOnly(system, data, isCurrent) },
        ).inspect(locale, languageMode(), isCurrent)
        if (ScreenRiskPolicy.shouldPostResultNotification(excludedPackages, isCurrent())) {
            postScreenRiskResultNotification(result.advice, result.highRisk)
        }
        return result.toReply { query ->
            if (isCurrent()) runModelIo {
                if (!isCurrent()) return@runModelIo
                val session = sessionId ?: chatSessionId()
                startVoiceBackgroundTask(
                    OrchestrationTask.WebResearch(query, session, productPrice = false),
                    isCurrent,
                    session,
                )?.let { appendChatReply(session, it) }
            }
        }
    }

    fun screenRiskWindowId(): Int? =
        runCatching { accessibilityService()?.screenObserver?.screenRiskWindowId() }.getOrNull()

    /** Read-only entry for an explicit screen check. */
    fun inspectScreenRisk(
        sessionId: String,
        isCurrent: () -> Boolean,
        previousPage: Boolean,
        departingWindowId: Int?,
        onResult: (String) -> Unit,
    ) {
        runModelIo {
            val current = { isCurrent() && !emergencyKilled() }
            if (!current()) return@runModelIo
            val excludedPackages = ScreenRiskPolicy.exclusionPackages(
                previousPage = previousPage,
                ownPackage = appContext.packageName,
                launchers = launcherPackages(),
            )
            val decision = screenRiskDecision("", sessionId, current, excludedPackages, departingWindowId)
            if (!current()) return@runModelIo
            announce(decision, localeOf("", sessionId), current)
            appendChatReply(sessionId, decision.reply)
            postMain { if (current()) onResult(decision.reply) }
        }
    }

    fun announce(decision: OrchestrationDecision.DirectReply, locale: Locale, isCurrent: () -> Boolean) {
        val local = decision.speechKind.requiresImmediateLocal
        announceSpeech(
            decision.reply,
            locale,
            { isCurrent() && !approvalAudioHeld() },
            local,
        ) { decision.afterSpeech?.invoke() }
    }

    private fun postScreenRiskResultNotification(advice: String, highRisk: Boolean) {
        val clean = ScreenRiskPolicy.cleanAdvice(advice)
        if (clean.isEmpty()) return
        runCatching {
            val openIntent = Intent(appContext, MainActivity::class.java).apply {
                action = "${appContext.packageName}.OPEN_SCREEN_RISK_RESULT"
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val title = ScreenRiskPolicy.notificationTitle(highRisk)
            val islandPosted = !highRisk &&
                Mode1AccessibilityService.postMarsAlertToIsland("screen-risk", title, clean, openIntent)
            if (ScreenRiskPolicy.notificationRoute(highRisk, islandPosted, true) == ScreenRiskNotificationRoute.ISLAND) {
                return@runCatching
            }
            val nm = appContext.getSystemService(NotificationManager::class.java) ?: return@runCatching
            if (ScreenRiskPolicy.notificationRoute(highRisk, islandPosted, true) == ScreenRiskNotificationRoute.NONE) {
                return@runCatching
            }
            val channelId = "mars_screen_risk_result"
            nm.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    "Abel 看屏安全提示",
                    NotificationManager.IMPORTANCE_HIGH,
                ),
            )
            val pending = PendingIntent.getActivity(
                appContext,
                0x5411,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = Notification.Builder(appContext, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(clean)
                .setStyle(Notification.BigTextStyle().bigText(clean))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .setTimeoutAfter(12_000L)
                .build()
            nm.notify(0x5411, notif)
        }
    }
}