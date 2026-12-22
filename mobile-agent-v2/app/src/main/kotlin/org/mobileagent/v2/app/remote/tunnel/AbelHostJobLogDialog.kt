package org.mobileagent.v2.app.remote.tunnel

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic

internal fun jobStateSemantic(state: AbelJobState): MarsSemantic = when (state) {
    AbelJobState.STARTING,
    AbelJobState.RUNNING,
    -> MarsSemantic.ACCENT
    AbelJobState.CANCELING -> MarsSemantic.WARNING
    AbelJobState.SUCCEEDED -> MarsSemantic.SUCCESS
    AbelJobState.FAILED,
    AbelJobState.TIMED_OUT,
    AbelJobState.KILLED_BY_ESTOP,
    AbelJobState.HOSTD_RESTARTED,
    -> MarsSemantic.DANGER
    AbelJobState.CANCELED -> MarsSemantic.NEUTRAL
}

/** Solid matte log drawer for a single host job, backed by [AbelHostJobUiController]. */
internal class AbelHostJobLogDialog(
    private val activity: Activity,
    private val controller: AbelHostJobUiController,
    private val jobId: String,
    private val palette: MarsPalette,
) {
    private var dialog: AlertDialog? = null
    private lateinit var logSurface: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var statusPill: TextView
    private lateinit var subtitleText: TextView
    private lateinit var errorText: TextView
    private lateinit var truncatedBanner: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var logText: TextView
    private lateinit var refreshButton: TextView
    private lateinit var stopButton: TextView
    private lateinit var closeButton: TextView
    private val stateListener: (AbelHostJobUiState) -> Unit = { state -> render(state) }

    fun show(): AlertDialog {
        val content = column().apply {
            setPadding(activity.dp(18), activity.dp(6), activity.dp(18), activity.dp(6))
        }
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleText = label(AbelHostJobCopy.DEFAULT_JOB_NAME, 15f, Role.PRIMARY_TEXT).apply {
            typeface = Typeface.DEFAULT_BOLD
        }
        headerRow.addView(titleText, LinearLayout.LayoutParams(0, -2, 1f))
        statusPill = TextView(activity).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setPaddingRelative(activity.dp(10), activity.dp(4), activity.dp(10), activity.dp(4))
            maxLines = 1
        }
        headerRow.addView(
            statusPill,
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = activity.dp(8) },
        )
        content.addView(headerRow)

        subtitleText = label("", 13f, Role.SECONDARY_TEXT)
        content.addView(subtitleText, spaced(4))

        errorText = label("", 12f, Role.DANGER_TEXT).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.addView(errorText, spaced(4))

        logSurface = column().apply {
            setPadding(activity.dp(10), activity.dp(10), activity.dp(10), activity.dp(10))
            truncatedBanner = TextView(activity).apply {
                text = AbelHostJobCopy.LOG_TRUNCATED_MESSAGE
                textSize = 12f
                visibility = View.GONE
                setPaddingRelative(activity.dp(10), activity.dp(6), activity.dp(10), activity.dp(6))
            }
            addView(truncatedBanner, spaced(0))
            logText = TextView(activity).apply {
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
                setLineSpacing(0f, 1.15f)
                MarsLegacyPanelStyler.mark(this, Role.PRIMARY_TEXT)
            }
            logScroll = ScrollView(activity).apply {
                addView(logText, LinearLayout.LayoutParams(-1, -2))
            }
            addView(logScroll, LinearLayout.LayoutParams(-1, activity.dp(220)).apply {
                topMargin = activity.dp(6)
            })
        }
        content.addView(logSurface, spaced(10))

        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        refreshButton = actionButton(AbelHostJobCopy.LOG_REFRESH_ACTION, Role.SECONDARY_ACTION) {
            controller.refreshActiveLog()
        }
        stopButton = actionButton(AbelHostJobCopy.LOG_STOP_ACTION, Role.DANGER_ACTION) {
            controller.cancelJob(jobId)
        }
        closeButton = actionButton(AbelHostJobCopy.LOG_CLOSE_ACTION, Role.SECONDARY_ACTION) {
            dialog?.dismiss()
        }
        actions.addView(refreshButton, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(
            stopButton,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) },
        )
        actions.addView(
            closeButton,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) },
        )
        content.addView(actions, spaced(12))

        val scroll = ScrollView(activity).apply { addView(content) }
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle(AbelHostJobCopy.LOG_DIALOG_TITLE)
            .setView(scroll)
        val created = MarsLegacyPanelStyler.showDialog(builder, palette)
        dialog = created
        val lifecycle = (activity as? LifecycleOwner)?.lifecycle
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) created.dismiss()
        }
        lifecycle?.addObserver(observer)
        created.setOnDismissListener {
            lifecycle?.removeObserver(observer)
            controller.removeListener(stateListener)
            controller.closeLogDrawer()
            if (dialog === created) dialog = null
        }
        applyStaticSurfaces()
        controller.addListener(stateListener)
        render(controller.state)
        controller.openLogDrawer(jobId)
        return created
    }

    private fun render(state: AbelHostJobUiState) {
        if (dialog == null || activity.isDestroyed || activity.isFinishing) return
        if (!::titleText.isInitialized || !::logText.isInitialized) return
        val drawer = state.activeLogDrawer?.takeIf { it.jobId == jobId } ?: return
        titleText.text = AbelHostJobCopy.jobTitle(drawer.label)
        statusPill.text = AbelHostJobCopy.stateLabel(drawer.state)
        val semantic = jobStateSemantic(drawer.state)
        statusPill.background = MarsLegacyPanelStyler.rounded(
            activity,
            palette.badgeContainer(semantic),
            palette.borderSubtle,
            24,
        )
        statusPill.setTextColor(palette.ink(semantic))
        subtitleText.text = AbelHostJobCopy.drawerSubtitle(drawer.state)
        val error = drawer.errorMessage.orEmpty()
        errorText.text = error
        errorText.visibility = if (error.isBlank()) View.GONE else View.VISIBLE
        if (error.isNotBlank()) errorText.setTextColor(palette.inkDanger)

        truncatedBanner.visibility = if (drawer.logTruncated) View.VISIBLE else View.GONE
        if (drawer.logTruncated) {
            truncatedBanner.background = MarsLegacyPanelStyler.rounded(
                activity,
                palette.badgeContainer(MarsSemantic.WARNING),
                palette.borderSubtle,
                8,
            )
            truncatedBanner.setTextColor(palette.inkWarning)
        }

        val text = when {
            drawer.logText.isNotEmpty() -> drawer.logText
            drawer.isLoading -> ""
            else -> AbelHostJobCopy.EMPTY_LOG_TEXT
        }
        val changed = logText.text.toString() != text
        logText.text = text
        if (changed) {
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }

        refreshButton.isEnabled = !drawer.isLoading
        val stopping = drawer.isCanceling || drawer.state == AbelJobState.CANCELING
        stopButton.text = if (stopping) AbelHostJobCopy.STOPPING_ACTION else AbelHostJobCopy.LOG_STOP_ACTION
        stopButton.isEnabled = !drawer.isCanceling &&
            !drawer.state.isTerminal &&
            drawer.state != AbelJobState.CANCELING
    }

    private fun applyStaticSurfaces() {
        logSurface.background = MarsLegacyPanelStyler.rounded(
            activity,
            palette.surfaceInput,
            palette.borderSubtle,
            10,
        )
        logSurface.elevation = 0f
    }

    private fun label(textValue: String, sp: Float, role: Role): TextView = TextView(activity).apply {
        text = textValue
        textSize = sp
        MarsLegacyPanelStyler.mark(this, role)
    }

    private fun actionButton(textValue: String, role: Role, onClick: () -> Unit): TextView =
        label(textValue, 14f, role).apply {
            gravity = Gravity.CENTER
            minHeight = activity.dp(48)
            setPaddingRelative(activity.dp(10), activity.dp(6), activity.dp(10), activity.dp(6))
            setOnClickListener { onClick() }
        }

    private fun column(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }

    private fun spaced(topDp: Int = 6): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(topDp) }
}
