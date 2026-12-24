package org.mobileagent.v2.app.ui.widget

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Build
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.PathParser
import org.mobileagent.v2.app.MainDialogHost
import org.mobileagent.v2.app.R
import org.mobileagent.v2.app.capability.HorizonTool
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsEasing
import org.mobileagent.v2.app.ui.theme.MarsMatteLevel
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsMotion
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsType

internal class HorizonToolSheet(private val activity: Activity, private val palette: MarsPalette) {
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + .5f).toInt()

    private fun label(value: String, size: Float, color: Int) = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(color)
        fontFeatureSettings = MarsType.TABULAR_NUMS
        gravity = Gravity.CENTER_VERTICAL
    }

    private inner class GlyphView(
        private val path: Path,
        ink: Int,
        private val fraction: Float = 0.68f,
        private val tinted: Boolean = false,
    ) : View(activity) {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.75f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = ink
        }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            applyTint(ink)
        }

        private fun applyTint(nextInk: Int) {
            pen.color = nextInk
            if (tinted) {
                background = MarsDrawables.roundedRect(
                    activity,
                    MarsColorMath.compositeOver(MarsColorMath.withAlpha(nextInk, 28), palette.bgCanvas),
                )
            }
        }

        fun applyInk(nextInk: Int) {
            applyTint(nextInk)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val checkpoint = canvas.save()
            val side = minOf(width, height) * fraction
            canvas.translate((width - side) / 2f, (height - side) / 2f)
            canvas.scale(side / 24f, side / 24f)
            canvas.drawPath(path, pen)
            canvas.restoreToCount(checkpoint)
        }
    }

    private fun vectorIcon(path: Path, ink: Int, fraction: Float = 0.68f, tinted: Boolean = false): GlyphView =
        GlyphView(path, ink, fraction, tinted)

    private fun symbol(tool: HorizonTool, ink: Int, tinted: Boolean = false): GlyphView =
        vectorIcon(toolPaths.getValue(tool), ink, fraction = if (tinted) 0.54f else 0.68f, tinted = tinted)

    internal inner class FavoritesRailView(
        initialPalette: MarsPalette,
        private val choose: (HorizonTool) -> Unit,
        private val more: () -> Unit,
    ) : LinearLayout(activity) {
        private val glyphs = mutableListOf<GlyphView>()
        private val labels = mutableListOf<TextView>()

        init {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val touch = dp(HorizonInteraction.touch(false))
            val railHeight = dp(56)
            minimumHeight = railHeight
            setPadding(0, dp(5), 0, dp(5))

            fun addShortcut(title: String, description: String, icon: GlyphView, click: () -> Unit) {
                val titleLabel = label(title, MarsType.CAPTION_SP, initialPalette.textPrimary).apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                glyphs += icon
                labels += titleLabel
                val item = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    minimumWidth = touch
                    minimumHeight = railHeight
                    contentDescription = description
                    isFocusable = true
                    addView(icon, LinearLayout.LayoutParams(dp(24), dp(24)))
                    addView(titleLabel, LinearLayout.LayoutParams(-1, -2))
                    pressFeedback()
                    setOnClickListener { click() }
                }
                addView(item, LinearLayout.LayoutParams(0, -2, 1f))
            }

            HorizonTool.favorites.forEach { tool ->
                val title = if (tool == HorizonTool.SCREEN) "看屏幕" else tool.title
                addShortcut(title, "${tool.title}，${tool.detail}", symbol(tool, initialPalette.textPrimary)) { choose(tool) }
            }
            addShortcut("更多", "打开全部工具", vectorIcon(chevronRightPath, initialPalette.textPrimary), more)
            applyPalette(initialPalette)
        }

        fun applyPalette(next: MarsPalette) {
            val matte = MarsMatteSurfacePolicy.resolve(next, reducedMotion = !motionEnabled(), elevated = true)
            background = InsetDrawable(MarsDrawables.matteCapsule(activity, matte.surfaceColor, matte.borderColor), 0, dp(5), 0, dp(5))
            glyphs.forEach { it.applyInk(next.textPrimary) }
            labels.forEach { it.setTextColor(next.textPrimary) }
        }
    }

    fun favorites(choose: (HorizonTool) -> Unit, more: () -> Unit): FavoritesRailView =
        FavoritesRailView(palette, choose, more)

    fun show(
        host: MainDialogHost,
        prices: Boolean,
        developer: Boolean,
        meetingRecording: Boolean = false,
        choose: (HorizonTool) -> Unit,
    ) {
        val density = activity.resources.displayMetrics.density
        val baseBottomPad = dp(12)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), baseBottomPad)
        }
        val matte = MarsMatteSurfacePolicy.resolve(palette, !root.motionEnabled(), elevated = true)
        root.addView(
            View(activity).apply {
                background = MarsDrawables.capsule(activity, matte.borderColor)
            },
            LinearLayout.LayoutParams(dp(44), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(4)
            },
        )
        val close = vectorIcon(closePath, palette.textSecondary, fraction = 0.42f).apply {
            contentDescription = "关闭"
            isClickable = true
            isFocusable = true
            minimumWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            pressFeedback()
        }
        root.addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(
                label("全部工具", 20f, palette.textPrimary).apply { typeface = Typeface.DEFAULT_BOLD },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            addView(close, LinearLayout.LayoutParams(dp(MarsDimens.MIN_TOUCH_TARGET_DP), dp(MarsDimens.MIN_TOUCH_TARGET_DP)))
        })

        val search = EditText(activity).apply {
            hint = "搜索工具，或说说想做的事"
            background = null
            isSingleLine = true
            textSize = MarsType.BODY_SP
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            filters = arrayOf(InputFilter.LengthFilter(80))
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textHint)
            setPadding(dp(8), 0, dp(4), 0)
        }
        val clearSearch = vectorIcon(closePath, palette.textSecondary, fraction = 0.36f).apply {
            contentDescription = "清空搜索"
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            minimumWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            pressFeedback()
            setOnClickListener { search.text.clear() }
        }
        val searchCapsule = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(14), 0, dp(4), 0)
            val capsuleStroke = if (matte.level == MarsMatteLevel.DEGRADED_HIGH_CONTRAST) matte.borderColor else null
            background = MarsDrawables.matteCapsule(activity, palette.bgSurfaceAlt, capsuleStroke, matte.strokeWidthDp)
            addView(vectorIcon(searchPath, palette.textHint, fraction = 0.78f), LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(search, LinearLayout.LayoutParams(0, -2, 1f))
            addView(clearSearch, LinearLayout.LayoutParams(dp(MarsDimens.MIN_TOUCH_TARGET_DP), dp(MarsDimens.MIN_TOUCH_TARGET_DP)))
        }
        root.addView(searchCapsule, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(4)
            bottomMargin = dp(10)
        })

        val results = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply {
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(20))
            isVerticalScrollBarEnabled = false
            addView(results)
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val strokePx = maxOf(1, (matte.strokeWidthDp * density).toInt())
        val sheetBg = GradientDrawable().apply {
            val r = dp(MarsShape.COMPOSER_RADIUS_DP).toFloat()
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setColor(matte.surfaceColor)
            setStroke(strokePx, matte.borderColor)
        }
        root.background = InsetDrawable(sheetBg, -strokePx, 0, -strokePx, -strokePx)
        root.setPadding(dp(16), dp(10), dp(16), baseBottomPad)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val navBottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            view.setPadding(dp(16), dp(10), dp(16), baseBottomPad + navBottom)
            insets
        }

        val config = activity.resources.configuration
        val columns = HorizonInteraction.toolColumns(config.screenWidthDp, config.fontScale)
        var renderedTools: List<HorizonTool>? = null
        lateinit var dialog: android.app.AlertDialog
        fun render(query: String) {
            clearSearch.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE
            val tools = HorizonTool.available(query, elder = false, prices, developer)
            if (renderedTools == tools) return
            renderedTools = tools
            results.removeAllViews()
            scroll.scrollTo(0, 0)
            if (tools.isEmpty()) {
                results.addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(16), dp(36), dp(16), dp(24))
                    addView(vectorIcon(searchPath, palette.textHint, fraction = 0.72f), LinearLayout.LayoutParams(dp(36), dp(36)))
                    addView(label("没有匹配的工具", MarsType.BODY_SP, palette.textSecondary).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, dp(10), 0, dp(12))
                        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    })
                    addView(label("清空搜索", MarsType.TABLE_SP, palette.inkPrimary).apply {
                        typeface = Typeface.DEFAULT_BOLD
                        gravity = Gravity.CENTER
                        minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                        minWidth = dp(112)
                        setPadding(dp(18), 0, dp(18), 0)
                        background = MarsDrawables.badge(activity, palette, org.mobileagent.v2.app.ui.theme.MarsSemantic.ACCENT)
                        pressFeedback()
                        setOnClickListener { search.text.clear() }
                    }, LinearLayout.LayoutParams(-2, -2))
                })
                return
            }
            tools.groupBy { it.group }.forEach { (group, items) ->
                if (results.childCount > 0) {
                    results.addView(
                        View(activity).apply { setBackgroundColor(matte.borderColor) },
                        LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(4); bottomMargin = dp(4) },
                    )
                }
                val ink = when (items.first()) {
                    HorizonTool.SAFETY, HorizonTool.PRICES, HorizonTool.NOTES -> palette.inkSuccess
                    HorizonTool.REMOTE, HorizonTool.FILES, HorizonTool.TEACH -> palette.inkSecondary
                    else -> palette.inkPrimary
                }
                results.addView(label(group, MarsType.TABLE_SP, palette.textPrimary).apply {
                    typeface = Typeface.DEFAULT_BOLD
                    minHeight = dp(40)
                })
                items.chunked(columns).forEach { row ->
                    results.addView(LinearLayout(activity).apply {
                        weightSum = columns.toFloat()
                        row.forEach { tool ->
                            val isActiveRecording = tool == HorizonTool.NOTES && meetingRecording
                            val cellInk = if (isActiveRecording) palette.inkPrimary else ink
                            addView(LinearLayout(activity).apply {
                                orientation = LinearLayout.VERTICAL
                                gravity = Gravity.CENTER
                                minimumHeight = dp(76)
                                setPadding(dp(4), dp(6), dp(4), dp(8))
                                addView(symbol(tool, cellInk), LinearLayout.LayoutParams(dp(34), dp(34)))
                                addView(label(tool.title, MarsType.TABLE_SP, palette.textPrimary).apply {
                                    gravity = Gravity.CENTER
                                })
                                if (isActiveRecording) {
                                    addView(label("● 录音中", MarsType.BADGE_SP, palette.inkPrimary).apply {
                                        gravity = Gravity.CENTER
                                    })
                                }
                                contentDescription = if (isActiveRecording) {
                                    "${tool.title}，录音进行中，${tool.detail}"
                                } else {
                                    "${tool.title}，${tool.detail}"
                                }
                                pressFeedback()
                                setOnClickListener {
                                    if (!dialog.isShowing || activity.isDestroyed || activity.isFinishing) return@setOnClickListener
                                    dialog.dismiss()
                                    choose(tool)
                                }
                            }, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
                        }
                    })
                }
            }
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = render(s.toString())
        })
        render("")
        dialog = host.showThemed(host.panelDialog().setView(root), developerSensitive = true)
        dialog.window?.apply {
            decorView.setPadding(0, 0, 0, 0)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(if (palette.isDark) 0.62f else 0.36f)
            setGravity(Gravity.BOTTOM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                minOf(dp(596), (activity.resources.displayMetrics.heightPixels * 0.86f).toInt()),
            )
        }
        root.requestApplyInsets()
        if (root.motionEnabled()) {
            root.alpha = 0f
            root.translationY = dp(28).toFloat()
            val easing = MarsEasing.EMPHASIZED_DECELERATE
            root.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(MarsMotion.CARD_ENTER_MS)
                .setInterpolator(PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2))
                .start()
        }
        close.setOnClickListener { dialog.dismiss() }
    }

    companion object {
        private val closePath: Path by lazy {
            PathParser.createPathFromPathData("M6,6L18,18 M18,6L6,18")
        }
        private val searchPath: Path by lazy {
            PathParser.createPathFromPathData("M3 10a7 7 0 1 0 14 0a7 7 0 1 0 -14 0 M15 15L21 21")
        }
        private val chevronRightPath: Path by lazy {
            PathParser.createPathFromPathData("M9,6L15,12L9,18")
        }
        private val toolPaths: Map<HorizonTool, Path> by lazy {
            HorizonTool.entries.associateWith { tool ->
                PathParser.createPathFromPathData(
                    when (tool) {
                        HorizonTool.SCREEN -> "M2 8V5Q2 2 5 2H8 M16 2H19Q22 2 22 5V8 M22 16V19Q22 22 19 22H16 M8 22H5Q2 22 2 19V16 M6 10H18 M6 14H14"
                        HorizonTool.LIBRARY -> "M4 2H20V22H4Z M8 2V22 M12 7H17 M12 11H15"
                        HorizonTool.REPORT -> "M9 5a3 3 0 1 1 6 0a3 3 0 1 1 -6 0 M1 19a3 3 0 1 1 6 0a3 3 0 1 1 -6 0 M17 19a3 3 0 1 1 6 0a3 3 0 1 1 -6 0 M7 19H17 M5 16L10 8 M14 8L19 16"
                        HorizonTool.SAFETY -> "M12 2L21 6V12Q21 17 12 22Q3 17 3 12V6Z M8 12L11 15L16 10"
                        HorizonTool.PRICES -> "M3 8H21L17 4 M21 16H3L7 20"
                        HorizonTool.NOTES -> "M9 5a3 3 0 0 1 6 0V11a3 3 0 0 1 -6 0Z M5 11a7 7 0 0 0 14 0 M12 18V22"
                        HorizonTool.REMOTE, HorizonTool.WORKSTATION -> "M2 4H22V18H2Z M12 18V22 M7 22H17 M6 8L9 11L6 14 M12 14H17"
                        HorizonTool.FILES -> "M2 4H10L13 7H22V20H2Z M2 10H22"
                        HorizonTool.TEACH -> "M4 4H9V9H4Z M15 4H20V9H15Z M4 15H9V20H4Z M15 15H20V20H15Z"
                        HorizonTool.SEARCH -> "M3 10a7 7 0 1 0 14 0a7 7 0 1 0 -14 0 M15 15L21 21"
                        HorizonTool.PLAN -> "M3 6L5 8L8 4 M11 6H21 M3 13L5 15L8 11 M11 13H21 M11 20H21"
                        HorizonTool.SHORTCUTS -> "M14 2L4 14H11L10 22L20 10H13Z"
                        HorizonTool.SETTINGS -> "M3 7H8 M12 7H21 M8 5H12V9H8Z M3 17H13 M17 17H21 M13 15H17V19H13Z"
                        HorizonTool.AUDIT -> "M3 4V10H9 M3 10A9 9 0 1 1 5 18 M12 7V12L16 14"
                        HorizonTool.QUANT -> "M4 3V20H21 M8 16V12 M13 16V6 M18 16V9"
                        HorizonTool.SANDBOX -> "M2 7L12 2L22 7V17L12 22L2 17Z M2 7L12 12L22 7 M12 12V22"
                    },
                )
            }
        }
        internal fun pathFor(tool: HorizonTool): Path = toolPaths.getValue(tool)
        internal fun closeIconPath(): Path = closePath
    }
}
