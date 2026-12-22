package org.mobileagent.v2.app

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.mobileagent.v2.app.feedback.MarsFeedbackCue
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import org.mobileagent.v2.app.ui.widget.MarsDrawables

internal const val ASK_ABOUT_SAFETY = "mars.safety.ask"

/** Owned by the accessibility service over other apps, or by the home screen when disconnected. */
internal class ElderPageSafetyUi(private val context: Context, private val alive: () -> Boolean) {
    private val runtime get() = TaskRuntime.get(context.applicationContext)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var request: Any? = null
    private var dialog: Dialog? = null

    fun clear() {
        request = null
        dialog?.dismiss()
        dialog = null
    }

    fun inspect(departingWindowId: Int? = null) {
        val service = context as? Mode1AccessibilityService ?: return showUnavailable()
        val generation = EmergencyStopBus.GLOBAL.dispatchGeneration() ?: return
        clear()
        val ticket = Any().also { request = it }
        fun current() = request === ticket && alive() && runtime.elderCare &&
            EmergencyStopBus.GLOBAL.dispatchGeneration() === generation
        Toast.makeText(context, "正在本机检查这页…", Toast.LENGTH_SHORT).show()
        runtime.runChatIo {
            val capture = runCatching {
                service.screenObserver.observeForRisk(::current, runtime.launcherPackages() + context.packageName, departingWindowId)
            }.getOrNull()
            if (!current()) return@runChatIo
            val verdict = when (capture) {
                is ScreenRiskInspector.Capture.Readable -> ElderPageSafetyAdvisor.assessSurface(capture.capture.surface)
                ScreenRiskInspector.Capture.Protected -> ElderPageSafetyAdvisor.assessSurface(null)
                else -> ElderPageSafetyAdvisor.assessRepresentation(null)
            }
            main.post { if (current()) present(verdict) }
        }
    }

    fun showUnavailable() = present(ElderPageSafetyAdvisor.assessRepresentation(null))

    private fun present(verdict: ElderPageSafetyVerdict) {
        if (!alive() || !runtime.elderCare || EmergencyStopBus.GLOBAL.isKilled()) return
        clear()
        val palette = MarsThemeController(context).palette()
        val matte = MarsMatteSurfacePolicy.resolve(palette, elderCare = true)
        val (rail, ink) = when (verdict.level) {
            ElderSafetyLevel.HIGH_RISK_STOP -> palette.dangerFill to palette.inkDanger
            ElderSafetyLevel.CAUTION_VERIFY -> palette.accentWarning to palette.inkWarning
            ElderSafetyLevel.NO_OBVIOUS_TRAP -> palette.borderSubtle to palette.textPrimary
        }
        fun dp(n: Int) = (n * context.resources.displayMetrics.density + 0.5f).toInt()
        fun label(copy: String) = TextView(context).apply {
            text = copy
            setTextColor(palette.textPrimary)
            textSize = 17f
            setLineSpacing(0f, 1.45f)
            setPadding(0, dp(6), 0, dp(6))
        }
        val result = Dialog(context).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.apply {
                if (this@ElderPageSafetyUi.context is Mode1AccessibilityService) setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
                setBackgroundDrawable(MarsDrawables.roundedRect(context, matte.surfaceColor, matte.borderColor))
                setWindowAnimations(0)
                setGravity(Gravity.CENTER)
                setElevation(0f)
            }
        }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(verdict.headlineZh).apply {
                textSize = 20f
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(ink)
            })
            addView(label(verdict.plainExplanationZh))
            addView(label(verdict.safeStepZh))
        }
        fun speak() = runtime.speakOverlayText(verdict.spokenScriptZh)
        fun action(title: String, primary: Boolean, click: () -> Unit) = label(title).apply {
            gravity = Gravity.CENTER
            minHeight = dp(56)
            background = MarsDrawables.matteCapsule(context, if (primary) palette.primaryActionFill else matte.surfaceColor, matte.borderColor)
            setOnClickListener { if (alive() && runtime.elderCare && !EmergencyStopBus.GLOBAL.isKilled()) click() }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, 0, 0)
            addView(ScrollView(context).apply { addView(body) }, LinearLayout.LayoutParams(-1, -2, 1f))
            addView(action("再听一遍", true) {
                if (!speak()) Toast.makeText(context, "语音正忙，请稍后再听。", Toast.LENGTH_SHORT).show()
            })
            val family = verdict.suggestCallFamily
            addView(action(if (family) "给家人打电话" else "问问 Abel", family) {
                val intent = if (family) Intent(Intent.ACTION_DIAL) else Intent(context, MainActivity::class.java)
                    .putExtra(ASK_ABOUT_SAFETY, true).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onSuccess { result.dismiss() }
                    .onFailure { Toast.makeText(context, "无法打开，请手动联系家人。", Toast.LENGTH_LONG).show() }
            })
        }
        result.setContentView(LinearLayout(context).apply {
            setPadding(dp(12), dp(18), dp(18), dp(18))
            addView(View(context).apply { setBackgroundColor(rail) }, dp(6), -1)
            addView(column, -1, -2)
        })
        result.setOnDismissListener { if (dialog === result) dialog = null }
        if (verdict.level == ElderSafetyLevel.HIGH_RISK_STOP) runtime.emitFeedbackCue(MarsFeedbackCue.HARD_STOP)
        speak()
        runCatching { result.show() }.onSuccess { dialog = result }.onFailure {
            Toast.makeText(context, verdict.headlineZh, Toast.LENGTH_LONG).show()
        }
    }
}
