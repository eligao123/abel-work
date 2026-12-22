package org.mobileagent.v2.app.ui.widget

import android.app.Activity
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.mobileagent.v2.app.MainDialogHost
import org.mobileagent.v2.app.chat.GraphicKind
import org.mobileagent.v2.app.terminal.ArtifactPreviewKind
import org.mobileagent.v2.app.terminal.DeliveryFileEntry
import org.mobileagent.v2.app.terminal.RemoteArtifactPreviewPolicy
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsType

internal object RemoteArtifactPreviewSheet {
    fun show(activity: Activity, host: MainDialogHost, entry: DeliveryFileEntry) {
        val model = RemoteArtifactPreviewPolicy.formatDeliveryEntry(entry)
        val palette = host.palette()
        val matte = MarsMatteSurfacePolicy.resolve(palette, reducedMotion = !android.animation.ValueAnimator.areAnimatorsEnabled())
        fun dp(n: Int) = (activity.resources.displayMetrics.density * n + .5f).toInt()
        fun label(value: CharSequence) = TextView(activity).apply {
            text = value
            textSize = MarsType.BODY_SP
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setTextColor(palette.textPrimary)
            setPadding(0, dp(6), 0, dp(6))
        }
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(label(model.displayPath).apply { typeface = Typeface.DEFAULT_BOLD })
        content.addView(label("${model.kind.labelZh} · ${model.sizeLabel} · SHA256 ${model.shortSha256}").apply {
            textSize = MarsType.CAPTION_SP
            setTextColor(palette.inkSecondary)
        })
        if (model.redacted || model.blockedReason != null || model.truncated) {
            content.addView(label(listOfNotNull(
                model.blockedReason ?: "敏感信息已隐藏".takeIf { model.redacted },
                "内容已截断".takeIf { model.truncated },
            ).joinToString(" · ")).apply {
                setTextColor(palette.inkWarning)
                background = MarsDrawables.roundedRect(activity, matte.surfaceColor, palette.accentWarning)
                setPadding(dp(10), dp(8), dp(10), dp(8))
            })
        }
        val text = model.previewText
        val kind = if (text.isNullOrBlank() || model.blockedReason != null) ArtifactPreviewKind.METADATA_ONLY else model.kind
        when (kind) {
            ArtifactPreviewKind.METADATA_ONLY -> content.addView(label("仅提供文件信息，没有可展示的正文。").apply { gravity = Gravity.CENTER })
            ArtifactPreviewKind.MARKDOWN -> content.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                MarsMarkdownRenderer.renderInto(this, text.orEmpty(), palette, allowGraphics = false)
            })
            ArtifactPreviewKind.SVG_GRAPHIC -> content.addView(MarsGraphicCodeBlockView(
                activity, MarkdownBlock.CodeBlock("svg", text.orEmpty()), GraphicKind.SVG, palette, false,
            ))
            ArtifactPreviewKind.DIFF, ArtifactPreviewKind.TEXT_LOG -> {
                val source = text.orEmpty()
                content.addView(label(if (kind == ArtifactPreviewKind.DIFF) diff(source, palette) else source).apply {
                    typeface = Typeface.MONOSPACE
                    setTextIsSelectable(true)
                })
            }
        }
        val close = label("关闭").apply {
            minHeight = dp(48)
            gravity = Gravity.CENTER
            background = MarsDrawables.matteCapsule(activity, palette.primaryActionFill, matte.borderColor)
            pressFeedback()
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = MarsDrawables.roundedRect(activity, matte.surfaceColor, matte.borderColor)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            addView(ScrollView(activity).apply { addView(content) }, LinearLayout.LayoutParams(-1, -2, 1f))
            addView(close, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }
        val dialog = host.showThemed(host.panelDialog().setView(root))
        dialog.window?.apply {
            setGravity(Gravity.BOTTOM)
            setLayout(-1, -2)
        }
        close.setOnClickListener { dialog.dismiss() }
        root.revealChange()
    }

    private fun diff(text: String, palette: MarsPalette) = SpannableString(text).apply {
        Regex("(?m)^[+-].*$").findAll(text).forEach { line ->
            val accent = if (line.value.startsWith('+')) palette.accentSuccess else palette.accentDanger
            val fill = MarsColorMath.lerp(palette.bgSurface, accent, .12f)
            setSpan(BackgroundColorSpan(fill), line.range.first, line.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}
