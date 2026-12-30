package org.mobileagent.v2.app.video

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.ui.motion.MarsPerformanceMode
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import org.mobileagent.v2.app.ui.widget.ShimmerProgressBarView
import org.mobileagent.v2.app.ui.widget.TabularTickerTextView
import org.mobileagent.v2.app.ui.widget.pressFeedback
import java.util.Locale

/**
 * In-chat live video rendering progress card following Abel v2 visual & motion specs:
 * - 4-stage pipeline pill strip (`素材 → 配音 → 渲染 → 封装`)
 * - Shimmer progress bar (flat solid fill in degraded mode)
 * - `TabularTickerTextView` rolling percent & elapsed time (`tnum`)
 * - >= 48dp touch target stop button
 */
class VideoRenderProgressCardView(
    context: Context,
    private val onStop: () -> Unit,
) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var currentProgress: VideoRenderProgress? = null

    private val titleView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.TITLE_SP)
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val ratioBadge = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.BADGE_SP)
        fontFeatureSettings = MarsType.TABULAR_NUMS
        setPadding(dp(8), dp(2), dp(8), dp(2))
    }
    private val percentTicker = TabularTickerTextView(context).apply {
        setTextSizeSp(MarsType.TITLE_SP)
        setBold(true)
    }
    private val stageViews = VideoRenderStage.entries.map { stage ->
        TextView(context).apply {
            text = stage.labelZh
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.BADGE_SP)
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
    }
    private val progressBar = ShimmerProgressBarView(context)
    private val detailView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.CAPTION_SP)
        fontFeatureSettings = MarsType.TABULAR_NUMS
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val elapsedView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.CAPTION_SP)
        fontFeatureSettings = MarsType.TABULAR_NUMS
    }
    private val stopButton = TextView(context).apply {
        text = "停止生成"
        contentDescription = "停止视频生成"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.CAPTION_SP)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        setPadding(dp(14), dp(6), dp(14), dp(6))
        isClickable = true
        isFocusable = true
        pressFeedback()
        setOnClickListener { onStop() }
    }

    init {
        orientation = VERTICAL
        setPadding(dp(MarsDimens.CARD_PADDING_H_DP), dp(MarsDimens.CARD_PADDING_V_DP), dp(MarsDimens.CARD_PADDING_H_DP), dp(MarsDimens.CARD_PADDING_V_DP))

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(titleView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(ratioBadge, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
            addView(percentTicker, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val stepRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            stageViews.forEachIndexed { idx, view ->
                addView(
                    view,
                    LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = dp(4)
                    },
                )
            }
        }
        addView(stepRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(MarsDimens.SPACE_XS)
        })

        addView(progressBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(8)).apply {
            topMargin = dp(MarsDimens.SPACE_SM)
        })

        val footer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val metaCol = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(detailView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                addView(elapsedView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(2)
                })
            }
            addView(metaCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
            addView(stopButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        addView(footer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(MarsDimens.SPACE_XS)
        })

        applyPalette(palette)
    }

    fun bind(progress: VideoRenderProgress) {
        currentProgress = progress
        val degraded = MarsPerformanceMode.isDegraded(context)
        titleView.text = progress.title
        ratioBadge.text = when (progress.aspectRatio) {
            VideoAspectRatio.PORTRAIT_9_16 -> "9:16"
            VideoAspectRatio.LANDSCAPE_16_9 -> "16:9"
            VideoAspectRatio.SQUARE_1_1 -> "1:1"
        }
        percentTicker.setDegraded(degraded)
        percentTicker.setText("${progress.percent}%")
        progressBar.configure(
            trackColor = palette.bgSurfaceAlt,
            fillColor = palette.accentPrimary,
            progress = progress.progress,
        )

        val slideText = if (progress.totalSlides > 0 && progress.currentSlide > 0) {
            " · 第 ${progress.currentSlide}/${progress.totalSlides} 幕"
        } else ""
        detailView.text = "${progress.stage.labelZh}$slideText · ${progress.detail}"
        val elapsedSec = ((progress.updatedAtMs - progress.startedAtMs).coerceAtLeast(0L)) / 1000.0
        elapsedView.text = String.format(Locale.ROOT, "已耗时 %.1fs", elapsedSec)

        renderStages(progress.stage)
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        val matte = MarsMatteSurfacePolicy.resolve(next, reducedMotion = MarsPerformanceMode.isDegraded(context))
        background = MarsDrawables.roundedRect(
            context,
            matte.surfaceColor,
            matte.borderColor,
            MarsShape.CARD_RADIUS_DP,
        )
        titleView.setTextColor(next.textPrimary)
        percentTicker.setTextColor(next.inkPrimary)
        ratioBadge.setTextColor(next.textSecondary)
        ratioBadge.background = MarsDrawables.capsule(context, next.bgSurfaceAlt, next.borderSubtle)
        detailView.setTextColor(next.textPrimary)
        elapsedView.setTextColor(next.textSecondary)
        currentProgress?.let {
            progressBar.configure(
                trackColor = next.bgSurfaceAlt,
                fillColor = next.accentPrimary,
                progress = it.progress,
            )
        }
        stopButton.setTextColor(next.ink(MarsSemantic.DANGER))
        stopButton.background = MarsLegacyPanelStyler.ripple(
            next,
            MarsDrawables.capsule(context, next.bgSurfaceAlt, next.accentDanger),
        )
        renderStages(currentProgress?.stage ?: VideoRenderStage.ASSETS)
    }

    private fun renderStages(active: VideoRenderStage) {
        VideoRenderStage.entries.forEachIndexed { idx, stage ->
            val v = stageViews[idx]
            when {
                stage.stepIndex < active.stepIndex -> {
                    v.text = "✓ ${stage.labelZh}"
                    v.typeface = Typeface.DEFAULT_BOLD
                    v.setTextColor(palette.inkSuccess)
                    v.background = MarsDrawables.capsule(context, palette.bgSurfaceAlt, palette.accentSuccess)
                }
                stage.stepIndex == active.stepIndex -> {
                    v.text = stage.labelZh
                    v.typeface = Typeface.DEFAULT_BOLD
                    v.setTextColor(palette.inkPrimary)
                    v.background = MarsDrawables.capsule(context, palette.primaryActionFill, palette.accentPrimary)
                }
                else -> {
                    v.text = stage.labelZh
                    v.typeface = Typeface.DEFAULT
                    v.setTextColor(palette.textHint)
                    v.background = MarsDrawables.capsule(context, palette.bgSurfaceAlt, palette.borderSubtle)
                }
            }
        }
    }
}
