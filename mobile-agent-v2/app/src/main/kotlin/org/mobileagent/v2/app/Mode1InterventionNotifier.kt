package org.mobileagent.v2.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import org.mobileagent.v2.kernel.SensitiveTextRedactor

data class Mode1InterventionRoute(
    val openChatTab: Boolean,
    val kind: String?,
)

/**
 * Pure-Kotlin notification router and sanitized copy formatter for Mode 1 HITL prompts.
 */
object Mode1InterventionNotificationRouter {
    const val EXTRA_MODE1_INTERVENTION = "mars_mode1_intervention"
    const val EXTRA_MODE1_INTERVENTION_KIND = "mars_mode1_intervention_kind"
    const val KIND_CLARIFICATION = "CLARIFICATION"
    const val KIND_PAYMENT_AUTH = "PAYMENT_AUTH"

    private const val MAX_BODY_CHARS = 140

    fun parseRoute(interventionFlag: Boolean, kindExtra: String?): Mode1InterventionRoute {
        val normalizedKind = kindExtra?.trim()?.takeIf {
            it == KIND_CLARIFICATION || it == KIND_PAYMENT_AUTH
        }
        return Mode1InterventionRoute(
            openChatTab = interventionFlag || normalizedKind != null,
            kind = normalizedKind,
        )
    }

    fun formatTitle(request: Mode1InterventionRequest): String = when (request) {
        is Mode1InterventionRequest.Clarification -> "Abel 需要您确认"
        is Mode1InterventionRequest.PaymentAuthHandoff -> "Abel 等待您完成支付/认证"
        is Mode1InterventionRequest.CheckoutReview -> "Abel 等待核对订单"
    }

    fun formatBody(request: Mode1InterventionRequest): String = when (request) {
        is Mode1InterventionRequest.Clarification ->
            sanitize(request.question)
        is Mode1InterventionRequest.PaymentAuthHandoff ->
            request.checkoutSummary?.let { sanitize(it) }
                ?: "第 ${request.step} 步 · ${sanitize(request.targetPackage, 40)} · ${sanitize(request.reasonSummary, 72)}"
                    .take(MAX_BODY_CHARS)
        is Mode1InterventionRequest.CheckoutReview -> sanitize(request.summary)
    }

    internal fun sanitize(raw: String, maxChars: Int = MAX_BODY_CHARS): String {
        val singleLine = SensitiveTextRedactor.stripSurfaceMarkup(raw)
            .replace(Regex("[\\u0000-\\u001F\\u007F]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return SensitiveTextRedactor.redact(singleLine).take(maxChars)
    }
}

/**
 * Android high-priority notification publisher for Mode 1 clarification & payment/auth handoffs.
 * Compatible with `minSdk = 28` and dynamic `packageName`.
 */
object Mode1InterventionNotifier {
    const val CHANNEL_MODE1_INTERVENTION = "v2_mode1_intervention_v2"
    private const val NOTIFICATION_ID_INTERVENTION = 0x5401
    private const val REQUEST_CODE_INTERVENTION = 0x5411

    fun publish(context: Context, request: Mode1InterventionRequest) {
        runCatching {
            val appCtx = context.applicationContext
            val manager = appCtx.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_MODE1_INTERVENTION,
                    "Abel 控机人工确认与支付交接",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "控机任务需要澄清确认或交由本人完成支付/认证时的高优先级提醒"
                    enableVibration(true)
                },
            )
            val launchIntent = openIntent(appCtx, request)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pendingIntent = PendingIntent.getActivity(appCtx, REQUEST_CODE_INTERVENTION, launchIntent, flags)
            val title = Mode1InterventionNotificationRouter.formatTitle(request)
            val body = Mode1InterventionNotificationRouter.formatBody(request)
            val icon = Icon.createWithResource(appCtx, android.R.drawable.ic_dialog_info)
            val notification = Notification.Builder(appCtx, CHANNEL_MODE1_INTERVENTION)
                .setSmallIcon(icon)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setCategory(Notification.CATEGORY_STATUS)
                .setContentIntent(pendingIntent)
                .build()
            manager.notify(NOTIFICATION_ID_INTERVENTION, notification)
        }
    }

    internal fun openIntent(context: Context, request: Mode1InterventionRequest): Intent =
        Intent(context, MainActivity::class.java).apply {
            setPackage(context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(Mode1InterventionNotificationRouter.EXTRA_MODE1_INTERVENTION, true)
            val kind = if (request is Mode1InterventionRequest.Clarification) {
                Mode1InterventionNotificationRouter.KIND_CLARIFICATION
            } else Mode1InterventionNotificationRouter.KIND_PAYMENT_AUTH
            putExtra(Mode1InterventionNotificationRouter.EXTRA_MODE1_INTERVENTION_KIND, kind)
        }

    fun cancel(context: Context) {
        runCatching {
            val manager = context.applicationContext.getSystemService(NotificationManager::class.java) ?: return
            manager.cancel(NOTIFICATION_ID_INTERVENTION)
        }
    }

    fun parseRouteFromIntent(intent: Intent?): Mode1InterventionRoute =
        Mode1InterventionNotificationRouter.parseRoute(
            interventionFlag = intent?.getBooleanExtra(Mode1InterventionNotificationRouter.EXTRA_MODE1_INTERVENTION, false) == true,
            kindExtra = intent?.getStringExtra(Mode1InterventionNotificationRouter.EXTRA_MODE1_INTERVENTION_KIND),
        )
}
