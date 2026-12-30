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
import androidx.core.graphics.PathParser
import org.mobileagent.v2.app.capability.HorizonTool
import org.mobileagent.v2.app.ui.motion.MarsLiquidGlass
import org.mobileagent.v2.app.ui.motion.MarsMotionKit
import org.mobileagent.v2.app.ui.motion.MarsPerformanceMode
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
    private val onCamera: (() -> Unit)? = null,
    private val onPickImage: (() -> Unit)? = null,
    private val onPickFile: (() -> Unit)? = null,
    private val modelSummary: String? = null,
    private val modelConfigured: Boolean = true,
    private val onSwitchModel: (() -> Unit)? = null,
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(value: Number): Int = (value.toFloat() * density + 0.5f).toInt()
    private fun dpf(value: Number): Float = value.toFloat() * density

    private val footerBottomPad = dp(10) + maxOf(0, navBottomInsetPx - composerClearancePx)
    private val footerExtraPx = maxOf(0, footerBottomPad - dp(10))
    private val nonScrollHeightPx = dp(1) + dp(6) + dp(48) + dp(1) + dp(48) + footerExtraPx
    private var thinkingRowLabel: TextView? = null
    private var planRowLabel: TextView? = null
    private var preferencesExpanded = false
    private lateinit var scrollView: CappedScrollView

    val view: View = build(palette, thinkingSummary, planFirstEnabled, autonomySummary)

    fun setMaxCardHeight(maxHeightPx: Int) {
        scrollView.updateMaxHeight((maxHeightPx - nonScrollHeightPx).coerceAtLeast(dp(96)))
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
        val degraded = MarsPerformanceMode.isDegraded(activity, elderCare = elderCare)
        val surface = MarsColorMath.withAlpha(matte.surfaceColor, 255)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(1), dp(14), 0)
            background = MarsLiquidGlass.buildSurfaceDrawable(
                density = density,
                palette = palette,
                cornerRadiusDp = 22f,
                degraded = degraded,
                strokeWidthDp = 1f,
            )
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
            minimumHeight = dp(48)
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
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        card.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))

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
        if (onSwitchModel != null) {
            val dotColor = if (modelConfigured) palette.accentSuccess else palette.accentWarning
            val summaryText = modelSummary?.takeIf { it.isNotBlank() } ?: "未配置模型 · 点此连接"
            val modelBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = MarsDrawables.roundedRect(
                    activity,
                    MarsColorMath.compositeOver(
                        MarsColorMath.withAlpha(palette.accentPrimary, 16),
                        surface,
                    ),
                    palette.borderSubtle,
                    14,
                )
                contentDescription = "当前模型：$summaryText，点击切换模型"
                pressFeedback()
                setOnClickListener { onSwitchModel() }
            }
            modelBar.addView(
                View(activity).apply {
                    background = MarsDrawables.roundedRect(activity, dotColor, dotColor, 999)
                },
                LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) },
            )
            modelBar.addView(
                TextView(activity).apply {
                    text = "模型"
                    textSize = MarsType.CAPTION_SP
                    setTextColor(palette.textSecondary)
                    maxLines = 1
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(6)
                },
            )
            modelBar.addView(
                TextView(activity).apply {
                    text = summaryText
                    textSize = MarsType.TABLE_SP
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(palette.textPrimary)
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                    fontFeatureSettings = MarsType.TABULAR_NUMS
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                },
            )
            modelBar.addView(
                TextView(activity).apply {
                    text = "切换 ▾"
                    textSize = MarsType.CAPTION_SP
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(palette.inkPrimary)
                    maxLines = 1
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
            content.addView(
                modelBar,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(3), dp(2), dp(3), dp(6))
                },
            )
        }
        val mediaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 3f
        }
        val mediaItems = listOf(
            Triple("拍照", CAMERA_ICON_PATH) { (onCamera ?: onAttachment)() },
            Triple("相册", IMAGE_ICON_PATH) { (onPickImage ?: onAttachment)() },
            Triple("文件", FILE_ICON_PATH) { (onPickFile ?: onAttachment)() },
        )
        mediaItems.forEach { (label, path, action) ->
            mediaRow.addView(buildMediaTile(label, path, palette, surface, action),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(3), dp(2), dp(3), dp(4))
                })
        }
        content.addView(mediaRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        content.addView(sectionLabel("快捷工具", palette), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(20)).apply { topMargin = dp(2) })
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

        content.addView(rowDivider(palette, surface).apply {
            (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(4)
        })

        var currentThinking = thinkingSummary
        var currentPlan = planFirstEnabled
        fun prefSummaryText(): String = buildString {
            append("执行偏好 · ")
            append(currentThinking)
            if (currentPlan) append(" · 先出计划")
            append(" · ")
            append(autonomySummary)
        }
        val prefHeaderText = TextView(activity).apply {
            text = prefSummaryText()
            textSize = MarsType.TABLE_SP
            setTextColor(palette.textPrimary)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val prefChevron = TextView(activity).apply {
            text = "›"
            textSize = 16f
            setTextColor(palette.textSecondary)
            gravity = Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val prefBody = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (preferencesExpanded) View.VISIBLE else View.GONE
            setPadding(dp(8), 0, 0, dp(2))
        }
        val prefHeaderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(10), 0, dp(8), 0)
            background = MarsDrawables.roundedRect(activity, surface, null, 12)
            contentDescription = "执行偏好，展开或收起思考模式、计划和自主权限"
            pressFeedback()
            setOnClickListener {
                MarsMotionKit.beginSpringTransition(content)
                preferencesExpanded = !preferencesExpanded
                prefBody.visibility = if (preferencesExpanded) View.VISIBLE else View.GONE
                prefChevron.text = if (preferencesExpanded) "⌄" else "›"
            }
        }
        prefHeaderRow.addView(prefHeaderText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        prefHeaderRow.addView(prefChevron, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(6)
        })
        content.addView(prefHeaderRow)

        val thinkingText = TextView(activity).apply {
            text = "思考模式 · $thinkingSummary"
            textSize = MarsType.TABLE_SP
            setTextColor(palette.textPrimary)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        thinkingRowLabel = thinkingText
        prefBody.addView(wrapFunctionRow(thinkingText, palette, surface) {
            currentThinking = onCycleThinking()
            thinkingText.text = "思考模式 · $currentThinking"
            prefHeaderText.text = prefSummaryText()
        })
        prefBody.addView(rowDivider(palette, surface))

        val planText = TextView(activity).apply {
            text = planRowText(planFirstEnabled)
            textSize = MarsType.TABLE_SP
            setTextColor(palette.textPrimary)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        planRowLabel = planText
        prefBody.addView(wrapFunctionRow(planText, palette, surface) {
            currentPlan = onTogglePlan()
            planText.text = planRowText(currentPlan)
            prefHeaderText.text = prefSummaryText()
        })
        prefBody.addView(rowDivider(palette, surface))

        prefBody.addView(buildFunctionRow("自主权限 · $autonomySummary", palette, surface) {
            onAutonomy()
        })
        if (!elderCare && onHandoff != null) {
            prefBody.addView(rowDivider(palette, surface))
            prefBody.addView(buildFunctionRow("转嫁当前任务", palette, surface) {
                onHandoff?.invoke()
            })
        }
        content.addView(prefBody)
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
            minHeight = dp(48)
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

    private fun buildMediaTile(
        label: String,
        iconPath: Path,
        palette: MarsPalette,
        surface: Int,
        onClick: () -> Unit,
    ): View {
        val trough = MarsColorMath.compositeOver(
            MarsColorMath.withAlpha(palette.accentPrimary, 20),
            surface,
        )
        val tile = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = dp(56)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = MarsDrawables.roundedRect(activity, trough, null, 14)
            contentDescription = label
            pressFeedback()
            setOnClickListener { onClick() }
        }
        tile.addView(OrbitLineIconView(activity, iconPath, palette.textPrimary, 1.5f),
            LinearLayout.LayoutParams(dp(22), dp(22)))
        tile.addView(TextView(activity).apply {
            text = label
            textSize = MarsType.CAPTION_SP
            setTextColor(palette.textPrimary)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(3)
        })
        return tile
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
            minimumHeight = dp(48)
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
            private set
        private var inMeasurePass = false

        fun updateMaxHeight(newPx: Int) {
            val clamped = if (newPx <= 0) Int.MAX_VALUE else newPx
            val changed = clamped != maxHeightPx
            when (cappedScrollHeightUpdateAction(changed, inMeasurePass, isInLayout)) {
                CappedScrollLayoutAction.NONE -> Unit
                CappedScrollLayoutAction.REQUEST_LAYOUT -> {
                    maxHeightPx = clamped
                    requestLayout()
                }
                CappedScrollLayoutAction.POST_REQUEST_LAYOUT -> {
                    maxHeightPx = clamped
                    post {
                        if (!isInLayout && maxHeightPx == clamped) requestLayout()
                    }
                }
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val capped = if (maxHeightPx > 0 && maxHeightPx != Int.MAX_VALUE) {
                MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            } else {
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            }
            inMeasurePass = true
            try {
                super.onMeasure(widthMeasureSpec, capped)
            } finally {
                inMeasurePass = false
            }
        }
    }
    private companion object {
        val CAMERA_ICON_PATH: Path by lazy {
            PathParser.createPathFromPathData(
                "M4 8H7L9 5H15L17 8H20V19H4Z M12 10A3.5 3.5 0 1 0 12 17A3.5 3.5 0 1 0 12 10Z",
            )
        }
        val IMAGE_ICON_PATH: Path by lazy {
            PathParser.createPathFromPathData(
                "M4 5H20V19H4Z M4 16L9 11L13 15L16 12L20 16 M8.5 8.5A1.2 1.2 0 1 0 8.5 10.9A1.2 1.2 0 1 0 8.5 8.5Z",
            )
        }
        val FILE_ICON_PATH: Path by lazy {
            PathParser.createPathFromPathData(
                "M6 3H14L19 8V21H6Z M14 3V8H19 M9 13H16 M9 17H14",
            )
        }
    }
}

internal enum class CappedScrollLayoutAction { NONE, REQUEST_LAYOUT, POST_REQUEST_LAYOUT }

/** Avoids "requestLayout() improperly called during layout" while still applying height changes. */
internal fun cappedScrollHeightUpdateAction(
    changed: Boolean,
    inMeasurePass: Boolean,
    inLayout: Boolean,
): CappedScrollLayoutAction = when {
    !changed -> CappedScrollLayoutAction.NONE
    inMeasurePass || inLayout -> CappedScrollLayoutAction.POST_REQUEST_LAYOUT
    else -> CappedScrollLayoutAction.REQUEST_LAYOUT
}