package org.mobileagent.v2.app.ui.widget

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.chat.ChatGraphicState
import org.mobileagent.v2.app.chat.GraphicFailure
import org.mobileagent.v2.app.chat.GraphicKind
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.timeline.CardSurface
import org.mobileagent.v2.app.ui.timeline.MarsTimelineCardSpec
import org.mobileagent.v2.app.ui.timeline.TimelineCardKind

/** Shared source view for ordinary code and graphic fallback. The view owns the preview/source state. */
internal class MarsGraphicCodeBlockView(
    context: Context,
    private val block: MarkdownBlock.CodeBlock,
    private val kind: GraphicKind?,
    private val palette: MarsPalette,
    private val elderCare: Boolean,
) : LinearLayout(context) {
    private val touchSize = dp(if (elderCare) 52 else MarsDimens.MIN_TOUCH_TARGET_DP)
    private val surfaceSpec = MarsTimelineCardSpec.forKind(TimelineCardKind.TASK_CARD).copy(
        semantic = MarsSemantic.NEUTRAL, showStatusBar = false,
    )
    private var state: ChatGraphicState<Bitmap> = if (kind == null) ChatGraphicState.OrdinaryCode else ChatGraphicState.Loading
    private var cancel: (() -> Unit)? = null
    private var zoom: AlertDialog? = null

    private val toggle = action("查看源码") {
        state = state.toggle()
        showState()
    }
    private val status = TextView(context).apply {
        textSize = MarsType.CAPTION_SP
        fontFeatureSettings = MarsType.TABULAR_NUMS
        setPadding(dp(8), dp(8), dp(8), dp(8))
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val sourceView = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(TextView(context).apply {
            text = block.code
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(palette.textPrimary)
            setLineSpacing(0f, MarsType.BODY_LINE_SPACING_MULT)
            setPadding(dp(8), dp(4), dp(8), dp(8))
            setTextIsSelectable(true)
        })
    }
    private val preview = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        contentDescription = "图卡预览，点击放大"
        minimumHeight = touchSize
        minimumWidth = touchSize
        isFocusable = true
        setPadding(dp(8), dp(4), dp(8), dp(8))
        setOnClickListener { (state as? ChatGraphicState.Preview)?.let { showEnlarged(it.image) } }
    }
    private val graphicArea = FrameLayout(context).apply {
        addView(preview, FrameLayout.LayoutParams(-1, -1))
        addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL))
    }
    private val fallbackStatus = TextView(context).apply {
        textSize = MarsType.CAPTION_SP
        fontFeatureSettings = MarsType.TABULAR_NUMS
        setPadding(dp(8), 0, dp(8), dp(4))
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }

    init {
        orientation = VERTICAL
        background = MarsDrawables.matteCard(context, palette, surfaceSpec, elderCare = elderCare)
        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(4), 0)
        }
        val label = TextView(context).apply {
            text = block.language.ifBlank { "code" }
            textSize = MarsType.CAPTION_SP
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(palette.textSecondary)
        }
        header.addView(label, LayoutParams(0, -2, 1f))
        header.addView(toggle)
        lateinit var copy: TextView
        copy = action("复制代码") {
            val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return@action
            clipboard.setPrimaryClip(ClipData.newPlainText("Abel 代码", block.code))
            copy.text = "已复制"
            copy.postDelayed({ copy.text = "复制代码" }, 1_400L)
        }
        header.addView(copy)
        addView(header, LayoutParams(-1, -2))
        addView(graphicArea, LayoutParams(-1, dp(176)))
        addView(fallbackStatus, LayoutParams(-1, -2))
        addView(sourceView, LayoutParams(-1, -2))
        showState()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (kind != null && state == ChatGraphicState.Loading) {
            cancel = MarsOffscreenGraphicRenderer.render(kind, block.code, palette.textPrimary) { result ->
                state = state.finish(result)
                cancel = null
                showState()
            }
        }
    }

    override fun onDetachedFromWindow() {
        cancel?.invoke()
        cancel = null
        zoom?.dismiss()
        zoom = null
        super.onDetachedFromWindow()
    }

    private fun showState() {
        val current = state
        val loading = current == ChatGraphicState.Loading
        val showingPreview = current is ChatGraphicState.Preview
        val failure = (current as? ChatGraphicState.Failed)?.reason
        toggle.visibility = if (showingPreview || current is ChatGraphicState.Source) VISIBLE else GONE
        toggle.text = if (showingPreview) "查看源码" else "预览成图"
        graphicArea.visibility = if (loading || showingPreview) VISIBLE else GONE
        sourceView.visibility = if (loading || showingPreview) GONE else VISIBLE
        preview.visibility = if (showingPreview) VISIBLE else GONE
        preview.setImageBitmap((current as? ChatGraphicState.Preview)?.image)
        status.visibility = if (loading) VISIBLE else GONE
        if (loading) {
            status.text = "正在本地成图…"
            status.setTextColor(palette.textSecondary)
        }
        fallbackStatus.visibility = if (failure != null) VISIBLE else GONE
        fallbackStatus.text = failure?.message
        fallbackStatus.setTextColor(if (failure == GraphicFailure.UNSAFE) palette.inkDanger else palette.inkWarning)
    }

    private fun showEnlarged(bitmap: Bitmap) {
        if (zoom?.isShowing == true) return
        val image = ImageView(context).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "放大的图卡"
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val content = LinearLayout(context).apply {
            orientation = VERTICAL
            val spec = surfaceSpec.copy(surface = CardSurface.SURFACE_ALT)
            background = MarsDrawables.matteCard(context, palette, spec, elderCare = elderCare)
            addView(image, LayoutParams(-1, 0, 1f))
            addView(action("关闭预览") { zoom?.dismiss() }, LayoutParams(-1, -2))
        }
        zoom = MarsLegacyPanelStyler.dialogBuilder(context, palette).setView(content).create().apply {
            setOnDismissListener { zoom = null }
            show()
            window?.setBackgroundDrawableResource(android.R.color.transparent)
            window?.setLayout(-1, (resources.displayMetrics.heightPixels * .76f).toInt())
        }
    }

    private fun action(label: String, click: () -> Unit) = TextView(context).apply {
        text = label
        textSize = MarsType.CAPTION_SP
        minHeight = touchSize
        minWidth = touchSize
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(4), dp(8), dp(4))
        setTextColor(palette.inkPrimary)
        background = MarsLegacyPanelStyler.ripple(palette)
        isFocusable = true
        setOnClickListener { click() }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
}
