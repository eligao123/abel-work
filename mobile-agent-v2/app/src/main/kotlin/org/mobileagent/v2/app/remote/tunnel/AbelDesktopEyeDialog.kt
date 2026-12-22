package org.mobileagent.v2.app.remote.tunnel

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.ImageView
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

/** Solid matte approval/preview dialog for DesktopEye read-only desktop observations. */
internal class AbelDesktopEyeDialog(
    private val activity: Activity,
    private val controller: AbelDesktopEyeController,
    private val hostNodeId: String,
    private val palette: MarsPalette,
) {
    private var dialog: AlertDialog? = null
    private var summaryButton: TextView? = null
    private var captureButton: TextView? = null
    private var pendingCard: LinearLayout? = null
    private var pendingModeText: TextView? = null
    private var pendingRiskText: TextView? = null
    private var pendingSingleUseText: TextView? = null
    private var errorText: TextView? = null
    private var resultCard: LinearLayout? = null
    private var resultTitleText: TextView? = null
    private var resultBodyText: TextView? = null
    private var resultImageView: ImageView? = null
    private var currentBitmap: Bitmap? = null
    private var renderedCapture: DesktopEyeObservation.Capture? = null
    private val stateListener: (DesktopEyeUiState) -> Unit = { state -> render(state) }

    fun show(): AlertDialog {
        val content = column().apply {
            setPadding(activity.dp(18), activity.dp(6), activity.dp(18), activity.dp(6))
        }
        content.addView(
            label(
                "只读桌面观测（DesktopEye）通过主机扩展读取活动窗口信息；所有执行都需要先预览并单次确认。",
                13f,
                Role.SECONDARY_TEXT,
            ),
        )
        val triggers = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val summary = actionButton("只读窗口摘要（Tier 1）", Role.SECONDARY_ACTION) {
            controller.requestPreview(hostNodeId, DesktopEyeMode.SUMMARY)
        }
        val capture = actionButton("单窗截图（Tier 2 · 需审批）", Role.SECONDARY_ACTION) {
            controller.requestPreview(hostNodeId, DesktopEyeMode.CAPTURE)
        }
        triggers.addView(summary, LinearLayout.LayoutParams(0, -2, 1f))
        triggers.addView(
            capture,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) },
        )
        summaryButton = summary
        captureButton = capture
        content.addView(triggers, spaced(10))

        val pending = column().apply {
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
            background = MarsLegacyPanelStyler.rounded(
                activity,
                palette.surfaceContainer,
                palette.borderSubtle,
                10,
            )
            elevation = 0f
            visibility = View.GONE
        }
        pending.addView(
            label("等待确认执行", 13f, Role.PRIMARY_TEXT).apply {
                typeface = Typeface.DEFAULT_BOLD
            },
        )
        pendingModeText = label("", 13f, Role.SECONDARY_TEXT)
        pending.addView(pendingModeText, spaced(4))
        pendingRiskText = label("", 12f, Role.DANGER_TEXT)
        pending.addView(pendingRiskText, spaced(4))
        pendingSingleUseText = label(ABEL_DESKTOP_EYE_SINGLE_USE_NOTICE, 12f, Role.HINT)
        pending.addView(pendingSingleUseText, spaced(4))
        val pendingActions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val confirm = actionButton("确认执行", Role.PRIMARY_ACTION) {
            controller.confirmPendingPreview()
        }
        val cancel = actionButton("取消", Role.SECONDARY_ACTION) {
            controller.cancelPendingPreview()
        }
        pendingActions.addView(confirm, LinearLayout.LayoutParams(0, -2, 1f))
        pendingActions.addView(
            cancel,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) },
        )
        pending.addView(pendingActions, spaced(8))
        pendingCard = pending
        content.addView(pending, spaced(10))

        errorText = label("", 12f, Role.DANGER_TEXT).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.addView(errorText, spaced(4))

        val result = column().apply {
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
            background = MarsLegacyPanelStyler.rounded(
                activity,
                palette.bgSurface,
                palette.borderSubtle,
                10,
            )
            elevation = 0f
        }
        resultTitleText = label("尚未执行桌面观测", 14f, Role.PRIMARY_TEXT).apply {
            typeface = Typeface.DEFAULT_BOLD
        }
        result.addView(resultTitleText)
        resultBodyText = label("选择上方按钮发起预览；确认前不会执行扩展调用。", 13f, Role.SECONDARY_TEXT)
        result.addView(resultBodyText, spaced(4))
        val imageView = ImageView(activity).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "DesktopEye 单窗截图预览"
            visibility = View.GONE
            setPadding(activity.dp(4), activity.dp(4), activity.dp(4), activity.dp(4))
        }
        result.addView(imageView, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = activity.dp(8)
        })
        resultImageView = imageView
        resultCard = result
        content.addView(result, spaced(10))

        val scroll = ScrollView(activity).apply { addView(content) }
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("桌面只读观测")
            .setView(scroll)
            .setNegativeButton("关闭", null)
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
            releaseBitmap()
            controller.clearAndClose()
            if (dialog === created) dialog = null
        }
        controller.addListener(stateListener)
        render(controller.state)
        return created
    }

    private fun render(state: DesktopEyeUiState) {
        if (dialog == null || activity.isDestroyed || activity.isFinishing) return
        val pending = state.pendingPreview
        val idle = !state.isLoading && pending == null
        summaryButton?.isEnabled = idle
        captureButton?.isEnabled = idle

        val pendingCard = pendingCard ?: return
        if (pending != null) {
            pendingCard.visibility = View.VISIBLE
            pendingModeText?.text = when (pending.mode) {
                DesktopEyeMode.SUMMARY ->
                    "模式：只读窗口摘要（Tier 1）\n仅读取活动窗口的应用名、标题与窗口计数，不截取屏幕图像。"
                DesktopEyeMode.CAPTURE ->
                    "模式：单窗截图（Tier 2 · 需审批）\n确认后仅截取当前活动窗口的一张只读截图。"
            }
            pendingRiskText?.text = pending.riskNotice
            pendingSingleUseText?.text = ABEL_DESKTOP_EYE_SINGLE_USE_NOTICE
        } else {
            pendingCard.visibility = View.GONE
        }

        val error = state.errorMessage.orEmpty()
        errorText?.text = error
        errorText?.visibility = if (error.isBlank()) View.GONE else View.VISIBLE

        val title = resultTitleText ?: return
        val body = resultBodyText ?: return
        when (val observation = state.lastObservation) {
            null -> {
                releaseBitmap()
                title.text = if (state.isLoading) "正在处理…" else "尚未执行桌面观测"
                body.text = if (state.isLoading) {
                    "正在与主机扩展通信，请稍候。"
                } else {
                    "选择上方按钮发起预览；确认前不会执行扩展调用。"
                }
            }
            is DesktopEyeObservation.Summary -> {
                releaseBitmap()
                val window = observation.activeWindow
                title.text = if (window.sensitive) {
                    "只读窗口摘要 · 敏感窗口已脱敏"
                } else {
                    "只读窗口摘要"
                }
                body.text = buildString {
                    append("应用：").append(window.appName.ifBlank { "未知" }).append('\n')
                    append("标题：").append(window.title.ifBlank { "（无标题）" }).append('\n')
                    if (window.sensitive) {
                        append("敏感窗口：是（")
                        append(window.redactedReason ?: "敏感窗口")
                        append("），已脱敏并禁止截图\n")
                    } else {
                        append("敏感窗口：否\n")
                    }
                    append("窗口计数：").append(observation.windowCount)
                    append("（敏感 ").append(observation.sensitiveWindowCount).append("）")
                }
            }
            is DesktopEyeObservation.Capture -> {
                title.text = "单窗截图"
                val details = buildString {
                    append("分辨率：").append(observation.width).append("×").append(observation.height).append('\n')
                    append("SHA-256：").append(observation.sha256.take(16)).append("…\n")
                    append("字节数：").append(observation.byteLen).append(" bytes\n")
                    append("窗口：").append(observation.windowTitle.ifBlank { "未知" })
                }
                if (renderedCapture !== observation) {
                    releaseBitmap()
                    val decoded = BitmapFactory.decodeByteArray(
                        observation.imageBytes,
                        0,
                        observation.imageBytes.size,
                    )
                    if (decoded != null) {
                        currentBitmap = decoded
                        renderedCapture = observation
                        resultImageView?.setImageBitmap(decoded)
                        resultImageView?.visibility = View.VISIBLE
                        body.text = details
                    } else {
                        resultImageView?.visibility = View.GONE
                        body.text = "$details\n（截图解码失败，未显示图像）"
                    }
                } else {
                    resultImageView?.visibility = View.VISIBLE
                    body.text = details
                }
            }
            is DesktopEyeObservation.Denied -> {
                releaseBitmap()
                title.text = "已拒绝截图"
                body.text = buildString {
                    append("拒绝原因：").append(observation.deniedReason).append('\n')
                    append("应用：").append(observation.appName.ifBlank { "未知" }).append('\n')
                    append("窗口标题：").append(observation.redactedTitle).append('\n')
                    append("已按敏感窗口规则 Fail-Closed 阻止截图。")
                }
            }
            is DesktopEyeObservation.Unavailable -> {
                releaseBitmap()
                title.text = "桌面后端不可用"
                body.text = buildString {
                    append(observation.message.ifBlank { "当前主机没有可用的桌面会话或只读工具。" })
                    append('\n')
                    append("检测到的会话：").append(observation.detectedSession)
                }
            }
            is DesktopEyeObservation.Error -> {
                releaseBitmap()
                title.text = "桌面观测失败"
                body.text = "${observation.errorCode}：${observation.message}"
            }
        }
    }

    private fun releaseBitmap() {
        resultImageView?.let { imageView ->
            imageView.setImageDrawable(null)
            imageView.visibility = View.GONE
        }
        currentBitmap?.let { bitmap ->
            if (!bitmap.isRecycled) bitmap.recycle()
        }
        currentBitmap = null
        renderedCapture = null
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
