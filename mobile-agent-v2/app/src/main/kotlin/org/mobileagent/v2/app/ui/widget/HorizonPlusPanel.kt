package org.mobileagent.v2.app.ui.widget

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.mobileagent.v2.app.capability.HorizonTool
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsType

/** A line icon whose visual stroke is locked to [strokeDp] regardless of its view bounds. */
internal class OrbitLineIconView(
    context: Context,
    private val path: Path,
    ink: Int,
    private val strokeDp: Float = 1.5f,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = ink
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        val checkpoint = canvas.save()
        val side = minOf(width, height) * 0.78f
        if (side <= 0f) return
        val scale = side / 24f
        canvas.translate((width - side) / 2f, (height - side) / 2f)
        canvas.scale(scale, scale)
        pen.strokeWidth = strokeDp * density / scale
        canvas.drawPath(path, pen)
        canvas.restoreToCount(checkpoint)
    }
}

/**
 * Horizon Orbit plus panel body. It is mounted as an overlay card above the composer by
 * [org.mobileagent.v2.app.MainActivity]; the layout here never touches the timeline or horizon.
 */
internal class HorizonPlusPanel(
    private val activity: Activity,
    palette: MarsPalette,
    private val tools: List<HorizonTool>,
    private val meetingRecording: Boolean,
    thinkingSummary: String,
    planFirstEnabled: Boolean,
    autonomySummary: String,
    navBottomInsetPx: Int,
    composerClearancePx: Int,
    private val onAttachment: () -> Unit,
    private val onCycleThinking: () -> String,
    private val onTogglePlan: () -> Boolean,
    private val onAutonomy: () -> Unit,
    private val onAllTools: () -> Unit,
    private val onTool: (HorizonTool) -> Unit,
    private val elderCare: Boolean = false,
    private val onHandoff: (() -> Unit)? = null,
    private val onClose: () -> Unit,
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(value: Number): Int = (value.toFloat() * density + 0.5f).toInt()
    private fun dpf(value: Number): Float = value.toFloat() * density

    private val footerBottomPad = dp(10) + maxOf(0, navBottomInsetPx - composerClearancePx)
    private val footerExtraPx = maxOf(0, footerBottomPad - dp(10))
    private val nonScrollHeightPx = dp(1) + dp(6) + dp(40) + dp(1) + dp(46) + footerExtraPx
    private var thinkingRowLabel: TextView? = null
    private var planRowLabel: TextView? = null
    private lateinit var scrollView: CappedScrollView

    val view: View = build(palette, thinkingSummary, planFirstEnabled, autonomySummary)

    fun setMaxCardHeight(maxHeightPx: Int) {
        scrollView.maxHeightPx = (maxHeightPx - nonScrollHeightPx).coerceAtLeast(dp(96))
        scrollView.requestLayout()
    }

    private fun build(
        palette: MarsPalette,
        thinkingSummary: String,
        planFirstEnabled: Boolean,
        autonomySummary: String,
    ): View {
        val matte = MarsMatteSurfacePolicy.resolve(
            palette,
            reducedMotion = !android.animation.ValueAnimator.areAnimatorsEnabled(),
            elevated = true,
        )
        val surface = MarsColorMath.withAlpha(matte.surfaceColor, 255)
        val warmBorder = MarsColorMath.compositeOver(
            MarsColorMath.withAlpha(palette.accentPrimary, if (palette.isDark) 132 else 108),
            surface,
        )
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(1), dp(14), 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(22)
                setColor(surface)
                setStroke(dp(1).coerceAtLeast(1), warmBorder)
            }
            isClickable = true
            contentDescription = "工具面板"
            setOnClickListener { }
        }

        val handle = View(activity).apply {
            background = MarsDrawables.roundedRect(
                activity,
                MarsColorMath.compositeOver(MarsColorMath.withAlpha(palette.textSecondary, 92), surface),
                null,
                999,
            )
        }
        card.addView(handle, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(1)
            bottomMargin = dp(1)
        })

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(40)
        }
        header.addView(TextView(activity).apply {
            text = "工具"
            textSize = MarsType.TITLE_SP
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.textPrimary)
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(4)
        })
        header.addView(android.widget.FrameLayout(activity).apply {
            background = MarsDrawables.roundedRect(
                activity,
                MarsColorMath.compositeOver(MarsColorMath.withAlpha(palette.textPrimary, 22), surface),
                null,
                999,
            )
            contentDescription = "收起工具面板"
            pressFeedback()
            addView(OrbitLineIconView(activity, HorizonToolSheet.closeIconPath(), palette.textSecondary, 1.5f),
                android.widget.FrameLayout.LayoutParams(dp(20), dp(20)).apply { gravity = Gravity.CENTER })
            setOnClickListener { onClose() }
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        card.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40)))

        scrollView = CappedScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isSmoothScrollingEnabled = true
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(14))
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            clipToPadding = false
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(1), 0, dp(2))
        }
        content.addView(sectionLabel("快捷工具", palette), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(20)))
        val coreTools = HorizonTool.favorites.toSet()
        tools.chunked(4).forEach { rowTools ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = 4f
            }
            rowTools.forEach { tool ->
                val core = tool in coreTools
                val tile = buildQuickTile(tool, core, palette, surface, meetingRecording)
                row.addView(tile, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                })
            }
            repeat(4 - rowTools.size) {
                row.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f).apply {
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                })
            }
            content.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        content.addView(sectionLabel("功能", palette), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(20)).apply { topMargin = dp(2) })

        content.addView(buildFunctionRow("添加图片或文件", palette, surface) {
            onAttachment()
        })
        content.addView(rowDivider(palette, surface))

        val thinkingText = TextView(activity).apply {
            text = "思考模式 · $thinkingSummary"
            textSize = MarsType.TABLE_SP
            setTextColor(palette.textPrimary)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        thinkingRowLabel = thinkingText
        content.addView(wrapFunctionRow(thinkingText, palette, surface) {
            thinkingText.text = "思考模式 · ${onCycleThinking()}"
        })
        content.addView(rowDivider(palette, surface))

        val planText = TextView(activity).apply {
            text = planRowText(planFirstEnabled)
            textSize = MarsType.TABLE_SP
            setTextColor(palette.textPrimary)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        planRowLabel = planText
        content.addView(wrapFunctionRow(planText, palette, surface) {
            planText.text = planRowText(onTogglePlan())
        })
        content.addView(rowDivider(palette, surface))

        content.addView(buildFunctionRow("自主权限 · $autonomySummary", palette, surface) {
            onAutonomy()
        })
        if (!elderCare && onHandoff != null) {
            content.addView(rowDivider(palette, surface))
            content.addView(buildFunctionRow("转嫁当前任务", palette, surface) {
                onHandoff?.invoke()
            })
        }
        scrollView.addView(content, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT))
        card.addView(scrollView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        card.addView(View(activity).apply {
            setBackgroundColor(MarsColorMath.compositeOver(
                MarsColorMath.withAlpha(palette.borderSubtle, 110), surface))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))

        val footer = TextView(activity).apply {
            text = "全部工具 ›"
            textSize = MarsType.BODY_SP
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.inkPrimary)
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(46)
            setPadding(dp(10), dp(6), dp(10), footerBottomPad)
            contentDescription = "全部工具"
            pressFeedback()
            setOnClickListener { onAllTools() }
        }
        card.addView(footer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        return card
    }

    private fun sectionLabel(text: String, palette: MarsPalette) = TextView(activity).apply {
        this.text = text
        textSize = MarsType.CAPTION_SP
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(palette.textSecondary)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), 0, 0, 0)
    }

    private fun buildQuickTile(
        tool: HorizonTool,
        core: Boolean,
        palette: MarsPalette,
        surface: Int,
        meetingRecording: Boolean,
    ): View {
        val activeRecording = tool == HorizonTool.NOTES && meetingRecording
        val ink = if (core || activeRecording) palette.accentPrimary else palette.textPrimary
        val trough = MarsColorMath.compositeOver(
            MarsColorMath.withAlpha(if (core) palette.accentPrimary else palette.textPrimary, if (core) 22 else 14),
            surface,
        )
        val tile = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = dp(54)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = MarsDrawables.roundedRect(activity, trough, null, 14)
            contentDescription = if (activeRecording) {
                "${tool.title}，录音进行中，${tool.detail}"
            } else {
                "${tool.title}，${tool.detail}"
            }
            pressFeedback()
            setOnClickListener { onTool(tool) }
        }
        tile.addView(OrbitLineIconView(activity, HorizonToolSheet.pathFor(tool), ink, 1.5f),
            LinearLayout.LayoutParams(dp(22), dp(22)))
        tile.addView(TextView(activity).apply {
            text = if (activeRecording) "纪要●" else shortToolLabel(tool)
            textSize = MarsType.CAPTION_SP
            setTextColor(palette.textPrimary)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        return tile
    }

    private fun shortToolLabel(tool: HorizonTool): String = when (tool) {
        HorizonTool.SCREEN -> "看屏幕"
        HorizonTool.FILES -> "文件"
        HorizonTool.NOTES -> "纪要"
        HorizonTool.REMOTE -> "远端"
        HorizonTool.REPORT -> "研报"
        HorizonTool.TEACH -> "示教"
        HorizonTool.SHORTCUTS -> "指令"
        HorizonTool.PRICES -> "比价"
        HorizonTool.AUDIT -> "审计"
        HorizonTool.QUANT -> "量化"
        HorizonTool.WORKSTATION -> "终端"
        HorizonTool.SANDBOX -> "靶场"
        else -> tool.title.take(3)
    }

    private fun planRowText(enabled: Boolean): String = if (enabled) "先出计划 · 开启" else "先出计划 · 关闭"

    private fun buildFunctionRow(label: String, palette: MarsPalette, surface: Int, onClick: () -> Unit): View {
        val textView = TextView(activity).apply {
            text = label
            textSize = MarsType.TABLE_SP
            setTextColor(palette.textPrimary)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        return wrapFunctionRow(textView, palette, surface, onClick)
    }

    private fun wrapFunctionRow(textView: TextView, palette: MarsPalette, surface: Int, onClick: () -> Unit): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            setPadding(dp(10), 0, dp(8), 0)
            background = MarsDrawables.roundedRect(activity, surface, null, 12)
            contentDescription = textView.text
            pressFeedback()
            setOnClickListener {
                onClick()
                contentDescription = textView.text
            }
        }
        textView.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        row.addView(textView)
        row.addView(TextView(activity).apply {
            text = "›"
            textSize = 16f
            setTextColor(palette.textSecondary)
            gravity = Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(6)
        })
        return row
    }

    private fun rowDivider(palette: MarsPalette, surface: Int): View = View(activity).apply {
        setBackgroundColor(MarsColorMath.compositeOver(
            MarsColorMath.withAlpha(palette.borderSubtle, 45), surface))
    }.also { divider ->
        divider.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
            leftMargin = dp(10)
            rightMargin = dp(10)
        }
    }

    private class CappedScrollView(context: Context) : ScrollView(context) {
        var maxHeightPx: Int = Int.MAX_VALUE

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val capped = if (maxHeightPx > 0 && maxHeightPx != Int.MAX_VALUE) {
                MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            } else {
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            }
            super.onMeasure(widthMeasureSpec, capped)
        }
    }
}