package org.mobileagent.v2.app.ui.widget

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.mobileagent.v2.app.MainTab
import org.mobileagent.v2.app.MarsExperienceMode
import org.mobileagent.v2.app.MarsExperiencePreferences
import org.mobileagent.v2.app.R
import org.mobileagent.v2.app.chat.ChatSearchHit
import org.mobileagent.v2.app.chat.ChatSession
import org.mobileagent.v2.app.chat.ChatTopicCategory
import org.mobileagent.v2.app.ui.input.MarsControlConfig
import org.mobileagent.v2.app.ui.input.DrawerSwipeGesturePolicy
import org.mobileagent.v2.app.ui.motion.MarsMotionKit
import org.mobileagent.v2.app.ui.motion.MarsPerformanceMode
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsEasing
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsMotion
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import org.mobileagent.v2.app.ui.theme.MarsThemeMode
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType

/** Side drawer for session history, search and settings. */
internal class MarsWorkbenchDrawerView(context: Context) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val elderCare = MarsExperiencePreferences(context).mode == MarsExperienceMode.ELDER_CARE
    private val touchSize = dp(MarsWorkbenchLayout.touchHeightDp(elderCare))
    private val scrim = View(context)
    private val panelContainer = SwipePanelContainer(context)
    private val drawerPanel = LinearLayout(context)
    private val headerArea = LinearLayout(context)
    private val headerTitle = TextView(context)
    private val headerSubtitle = TextView(context)
    private val closeButton = ImageView(context)
    private val orbitBadge = HorizonMiniOrbitBadgeView(context)
    private val bodyScroll = ScrollView(context)
    private val bodyContent = LinearLayout(context)
    private val sessionsTitle = TextView(context)
    private val searchInput = EditText(context)
    private val searchButton = TextView(context)
    private val clearSearchButton = ImageView(context)
    private val searchResultsBox = LinearLayout(context)
    private val newSessionButton = TextView(context)
    private val inheritByIdButton = TextView(context)
    private val groupModeToggle = TextView(context)
    private val topicFilterScroll = HorizontalScrollView(context)
    private val topicFilterRow = LinearLayout(context)
    private val sessionListBox = LinearLayout(context)
    private val bottomDock = LinearLayout(context)
    private val dockSectionTitle = TextView(context)
    private val themeSegment = MarsSegmentedControlView(context)
    private val dockGrid = LinearLayout(context)

    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var activeTab = MainTab.CHAT
    private var control = MarsControlConfig()
    private var drawerOpen = false
    private var animator: ValueAnimator? = null
    private var submittedKeyword: String? = null
    private var lastSessions: List<ChatSession> = emptyList()
    private var lastActiveSessionId: String? = null
    private var selectedTopicFilter: ChatTopicCategory? = null
    private var groupByTopic: Boolean = true
    private var themeMode: MarsThemeMode = MarsThemeMode.FOLLOW_SYSTEM
    private var themeModeLabel: String = MarsThemeController.label(MarsThemeMode.FOLLOW_SYSTEM)

    var onSearchSubmit: ((String) -> Unit)? = null
    var onCreateSession: (() -> Unit)? = null
    var onInheritSessionById: (() -> Unit)? = null
    var onSelectSession: ((ChatSession) -> Unit)? = null
    var onManageSession: ((ChatSession) -> Unit)? = null
    var onOpenSearchHit: ((ChatSearchHit) -> Unit)? = null
    var onOpenSoulArchive: (() -> Unit)? = null
    var onNavigateTab: ((MainTab) -> Unit)? = null
    var onOpenEmergencyTools: (() -> Unit)? = null
    var onRequestFullExit: (() -> Unit)? = null
    var onCycleTheme: (() -> Unit)? = null
    var onSelectThemeMode: ((MarsThemeMode) -> Unit)? = null
    var onSlideOffset: ((Float) -> Unit)? = null

    val isOpen: Boolean get() = drawerOpen

    init {
        visibility = View.GONE
        isClickable = true

        scrim.setOnClickListener { close() }
        scrim.alpha = 0f
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // MainActivity.rootFrame consumes system-bar, cutout and IME insets once. Keeping the
        // drawer inset-free avoids double padding while its three regions stay inside the safe area.
        drawerPanel.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(16))
        }

        headerArea.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
        }
        drawerPanel.addView(headerArea, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val headerTopRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        headerTitle.apply {
            text = "Abel 工作台"
            textSize = sizedText(18f)
            typeface = Typeface.DEFAULT_BOLD
        }
        headerSubtitle.apply {
            text = "会话与偏好"
            textSize = sizedText(MarsType.BADGE_SP)
        }
        titleColumn.addView(headerTitle, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        titleColumn.addView(
            headerSubtitle,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) },
        )
        closeButton.apply {
            contentDescription = "关闭侧边栏"
            scaleType = ImageView.ScaleType.CENTER
            minimumWidth = touchSize
            minimumHeight = touchSize
            setOnClickListener { close() }
        }
        headerTopRow.addView(orbitBadge, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(8) })
        headerTopRow.addView(titleColumn, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        headerTopRow.addView(
            closeButton,
            LinearLayout.LayoutParams(touchSize, touchSize).apply { marginStart = dp(8) },
        )
        headerArea.addView(headerTopRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val createRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        newSessionButton.apply {
            text = "+ 新建对话"
            contentDescription = "新建对话，长按可按 ID 继承旧对话"
            setTouchTarget(MarsType.CAPTION_SP)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { onCreateSession?.invoke() }
            setOnLongClickListener {
                onInheritSessionById?.invoke()
                true
            }
        }
        inheritByIdButton.apply {
            text = "按 ID 继承"
            contentDescription = "粘贴旧对话 ID 新建并继承上下文"
            setTouchTarget(MarsType.CAPTION_SP)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { onInheritSessionById?.invoke() }
        }
        createRow.addView(
            newSessionButton,
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) },
        )
        createRow.addView(
            inheritByIdButton,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
        )
        headerArea.addView(
            createRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) },
        )

        bodyContent.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        bodyScroll.apply {
            isFillViewport = true
            clipToPadding = false
            addView(bodyContent, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        drawerPanel.addView(
            bodyScroll,
            LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT,
                0,
                MarsWorkbenchDrawerLayout.BODY_WEIGHT,
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            },
        )

        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        searchInput.apply {
            hint = "搜索会话与消息"
            isSingleLine = true
            setTouchTarget(MarsType.CAPTION_SP)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(4), dp(8), dp(4), dp(8))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    submitSearch()
                    true
                } else false
            }
        }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                clearSearchButton.visibility = if (s.isNullOrBlank()) View.GONE else View.VISIBLE
            }
        })
        searchButton.apply {
            text = "搜索"
            setTouchTarget(MarsType.CAPTION_SP)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnClickListener { submitSearch() }
        }
        clearSearchButton.apply {
            contentDescription = "清除搜索"
            scaleType = ImageView.ScaleType.CENTER
            minimumWidth = touchSize
            minimumHeight = touchSize
            visibility = View.GONE
            setOnClickListener {
                searchInput.text.clear()
                submitSearch()
            }
        }
        searchButton.visibility = View.GONE
        searchRow.addView(searchInput, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        searchRow.addView(clearSearchButton, LinearLayout.LayoutParams(touchSize, touchSize))
        searchRow.addView(searchButton, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        bodyContent.addView(searchRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        searchResultsBox.orientation = LinearLayout.VERTICAL
        searchResultsBox.visibility = View.GONE
        bodyContent.addView(
            searchResultsBox,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) },
        )

        val sessionsHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            isClickable = true
            isFocusable = true
            contentDescription = "历史会话，点击切换分组方式"
            setPadding(dp(2), dp(4), dp(2), dp(4))
            setOnClickListener {
                groupByTopic = !groupByTopic
                renderSessions(lastSessions, lastActiveSessionId)
            }
        }
        sessionsTitle.apply {
            text = "历史会话"
            textSize = sizedText(MarsType.BADGE_SP)
            typeface = Typeface.DEFAULT_BOLD
        }
        groupModeToggle.apply {
            text = "按分类"
            setTouchTarget(MarsType.BADGE_SP)
            gravity = Gravity.CENTER
            maxLines = 1
            isSingleLine = true
            setPadding(dp(14), 0, dp(14), 0)
            background = MarsDrawables.matteCapsule(context, palette.surfaceContainer, palette.border, 0.85f)
            setOnClickListener {
                groupByTopic = !groupByTopic
                renderSessions(lastSessions, lastActiveSessionId)
            }
        }
        sessionsHeader.addView(sessionsTitle, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        sessionsHeader.addView(
            groupModeToggle,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
        )
        bodyContent.addView(
            sessionsHeader,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) },
        )
        bodyContent.addView(
            View(context).apply {
                setBackgroundColor(palette.borderSubtle)
            },
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(3)).apply { topMargin = dp(8) },
        )

        topicFilterRow.orientation = LinearLayout.HORIZONTAL
        topicFilterScroll.apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(topicFilterRow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        bodyContent.addView(
            topicFilterScroll,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
                bottomMargin = dp(4)
            },
        )

        sessionListBox.orientation = LinearLayout.VERTICAL
        bodyContent.addView(
            sessionListBox,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) },
        )

        bottomDock.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
        }
        dockSectionTitle.apply {
            text = "外观与工具"
            textSize = sizedText(MarsType.BADGE_SP)
            typeface = Typeface.DEFAULT_BOLD
        }
        bottomDock.addView(dockSectionTitle, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        themeSegment.setOptions(
            options = THEME_MODES.map(MarsThemeController::label),
            selected = THEME_MODES.indexOf(themeMode).coerceAtLeast(0),
        ) { index ->
            val selected = THEME_MODES.getOrElse(index) { MarsThemeMode.FOLLOW_SYSTEM }
            themeMode = selected
            themeModeLabel = MarsThemeController.label(selected)
            onSelectThemeMode?.invoke(selected) ?: onCycleTheme?.invoke()
        }
        bottomDock.addView(
            themeSegment,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) },
        )

        dockGrid.orientation = LinearLayout.VERTICAL
        bottomDock.addView(
            dockGrid,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) },
        )
        drawerPanel.addView(bottomDock, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        panelContainer.apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            addView(drawerPanel, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        addView(panelContainer, LayoutParams(dp(MarsWorkbenchDrawerLayout.PANEL_WIDTH_DP), LayoutParams.MATCH_PARENT, Gravity.START))

        applyPalette(palette)
        renderSessions(emptyList(), null)
    }

    fun open() {
        if (drawerOpen) return
        drawerOpen = true
        visibility = View.VISIBLE
        animateDrawer()
    }

    fun close() {
        if (!drawerOpen) return
        drawerOpen = false
        animateDrawer()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxWidth = dp(MarsWorkbenchDrawerLayout.PANEL_WIDTH_DP)
        val available = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        panelContainer.layoutParams.width = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            maxWidth
        } else {
            minOf(available, maxWidth)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onDetachedFromWindow() {
        cancelDrawerAnimation()
        drawerOpen = false
        setDrawerProgress(0f)
        visibility = View.GONE
        super.onDetachedFromWindow()
    }

    private fun animateDrawer() {
        cancelDrawerAnimation()
        val target = if (drawerOpen) 1f else 0f
        if (!isAttachedToWindow || isReducedMotion()) {
            setDrawerProgress(target)
            if (!drawerOpen) visibility = View.GONE
            return
        }
        val animation = ValueAnimator.ofFloat(scrim.alpha, target).apply {
            duration = if (drawerOpen) MarsMotionKit.DURATION_MAIN_MS else 160L
            interpolator = if (drawerOpen) MarsMotionKit.primaryDecelInterpolator() else MarsMotionKit.quickSwitchInterpolator()
            addUpdateListener { setDrawerProgress(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!drawerOpen) visibility = View.GONE
                    animator = null
                }
            })
        }
        animator = animation
        animation.start()
    }

    private fun setDrawerProgress(progress: Float) {
        scrim.alpha = progress
        onSlideOffset?.invoke(progress)
        orbitBadge.setActive(progress > 0.01f && isShown && !elderCare && !isReducedMotion())
        val direction = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) 1 else -1
        panelContainer.translationX = direction * panelContainer.layoutParams.width * (1f - progress)
    }

    private fun cancelDrawerAnimation() {
        animator?.apply {
            removeAllListeners()
            removeAllUpdateListeners()
            cancel()
        }
        animator = null
    }

    private fun submitSearch() {
        val keyword = searchInput.text.toString()
        submittedKeyword = keyword
        if (keyword.isBlank()) renderSearchResults("", emptyList())
        onSearchSubmit?.invoke(keyword)
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        scrim.setBackgroundColor(next.scrim)
        panelContainer.background = matteSurface(elevated = false, radiusDp = 18)
        headerArea.background = null
        bottomDock.background = null
        orbitBadge.applyPalette(next)
        headerTitle.setTextColor(next.textPrimary)
        headerSubtitle.setTextColor(next.textSecondary)
        closeButton.setImageDrawable(context.marsIcon(R.drawable.horizon_close, next.textPrimary, 18))
        closeButton.background = MarsDrawables.matteCapsule(context, next.surfaceContainer, next.borderSubtle, 0.85f)
        sessionsTitle.setTextColor(next.textSecondary)
        dockSectionTitle.setTextColor(next.textSecondary)
        MarsLegacyPanelStyler.apply(searchInput, next)
        searchInput.setCompoundDrawablesRelative(
            context.marsIcon(R.drawable.horizon_search, next.textHint, 18), null, null, null,
        )
        searchInput.compoundDrawablePadding = dp(8)
        searchButton.setTextColor(next.inkPrimary)
        clearSearchButton.setImageDrawable(context.marsIcon(R.drawable.horizon_close, next.textSecondary, 18))
        groupModeToggle.setTextColor(next.textSecondary)
        groupModeToggle.background = MarsDrawables.matteCapsule(context, next.surfaceContainer, next.borderSubtle, 0.85f)
        newSessionButton.setTextColor(next.textPrimary)
        newSessionButton.background = MarsDrawables.matteCapsule(context, next.primaryActionFill, next.borderSubtle, 0.85f)
        inheritByIdButton.setTextColor(next.textSecondary)
        inheritByIdButton.background = MarsDrawables.matteCapsule(context, next.surfaceContainer, next.borderSubtle, 0.85f)
        themeSegment.applyPalette(next)
        if (sessionListBox.childCount != 0) {
            renderSessions(lastSessions, lastActiveSessionId)
        }
        for (index in 0 until searchResultsBox.childCount) {
            val row = searchResultsBox.getChildAt(index) as TextView
            row.setTextColor(if (row.isClickable) next.textPrimary else next.textSecondary)
            if (row.isClickable) row.background = MarsDrawables.badge(context, next, MarsSemantic.NEUTRAL)
        }
        rebuildDockItems()
    }

    fun setControlPreferences(next: MarsControlConfig) {
        if (control == next) return
        control = next
        rebuildDockItems()
    }

    fun setActiveTab(tab: MainTab) {
        activeTab = tab
        rebuildDockItems()
    }

    fun setThemeMode(mode: MarsThemeMode) {
        themeMode = mode
        themeModeLabel = MarsThemeController.label(mode)
        themeSegment.select(THEME_MODES.indexOf(mode).coerceAtLeast(0))
    }

    fun setThemeModeLabel(label: String) {
        themeModeLabel = label
        val matched = THEME_MODES.firstOrNull { MarsThemeController.label(it) == label } ?: return
        themeMode = matched
        themeSegment.select(THEME_MODES.indexOf(matched).coerceAtLeast(0))
    }

    fun renderSessions(sessions: List<ChatSession>, activeSessionId: String?) {
        lastSessions = sessions
        lastActiveSessionId = activeSessionId
        groupModeToggle.text = if (groupByTopic) "按分类" else "按时间"
        sessionListBox.removeAllViews()
        topicFilterRow.removeAllViews()
        if (sessions.isEmpty()) {
            topicFilterScroll.visibility = View.GONE
            sessionListBox.addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(12), dp(22), dp(12), dp(22))
                addView(TextView(context).apply {
                    text = "暂无历史会话"
                    textSize = sizedText(MarsType.CAPTION_SP)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(palette.textPrimary)
                })
                addView(TextView(context).apply {
                    text = "点击上方「新建对话」开始记录。"
                    textSize = sizedText(MarsType.BADGE_SP)
                    setTextColor(palette.textSecondary)
                    gravity = Gravity.CENTER
                    setPadding(0, dp(6), 0, 0)
                })
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            return
        }

        // Dynamic non-empty Topic filter chips (quiet neutral gray/soft-white).
        val counts = linkedMapOf<ChatTopicCategory, Int>()
        for (cat in ChatTopicCategory.entries) {
            val n = sessions.count { it.topicCategory == cat }
            if (n > 0) counts[cat] = n
        }
        if (selectedTopicFilter != null && selectedTopicFilter !in counts.keys) {
            selectedTopicFilter = null
        }
        if (counts.size >= 2) {
            topicFilterScroll.visibility = View.VISIBLE
            fun addChip(label: String, target: ChatTopicCategory?) {
                val active = selectedTopicFilter == target
                val chip = TextView(context).apply {
                    text = label
                    setTouchTarget(11.5f)
                    val minPx = maxOf(touchSize, dp(48))
                    minimumWidth = minPx
                    minimumHeight = minPx
                    minWidth = minPx
                    minHeight = minPx
                    isClickable = true
                    isFocusable = true
                    gravity = Gravity.CENTER
                    typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setTextColor(if (active) palette.textPrimary else palette.textSecondary)
                    background = MarsDrawables.matteCapsule(
                        context,
                        if (active) palette.primaryActionFill else palette.bgSurfaceAlt,
                        if (active) palette.accentPrimary else palette.border,
                    )
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    setOnClickListener {
                        selectedTopicFilter = target
                        renderSessions(lastSessions, lastActiveSessionId)
                    }
                }
                topicFilterRow.addView(
                    chip,
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) },
                )
            }
            addChip("全部 ${sessions.size}", null)
            counts.forEach { (cat, count) -> addChip("${cat.labelZh} $count", cat) }
        } else {
            topicFilterScroll.visibility = View.GONE
        }

        val filtered = selectedTopicFilter?.let { cat -> sessions.filter { it.topicCategory == cat } } ?: sessions
        val visible = filtered.take(24)

        fun addSessionCard(session: ChatSession) {
            val selected = session.sessionId == activeSessionId
            val prefix = buildString {
                if (session.pinned) append("置顶 · ")
                if (selected) append("● ")
            }
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = touchSize
                isSelected = selected
                background = sessionBackground(selected)
                setPadding(dp(10), dp(7), dp(10), dp(7))
                setOnClickListener {
                    onSelectSession?.invoke(session)
                    close()
                }
                setOnLongClickListener {
                    onManageSession?.invoke(session)
                    true
                }
            }
            val titleView = TextView(context).apply {
                text = "$prefix${session.title}"
                textSize = sizedText(MarsType.CAPTION_SP)
                limitPreviewLines(1)
                if (selected) typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.textPrimary)
            }
            val subText = buildString {
                append(
                    session.topicSummary.takeIf { it.isNotBlank() && it != session.title }
                        ?: session.topicCategory.labelZh,
                )
                if (selected) append(" · ID ${session.sessionId.take(8)}（长按复制/继承）")
            }
            val subView = TextView(context).apply {
                text = subText
                textSize = sizedText(MarsType.BADGE_SP)
                limitPreviewLines(1)
                setTextColor(palette.textSecondary)
            }
            card.addView(titleView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            card.addView(
                subView,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) },
            )
            sessionListBox.addView(
                card,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) },
            )
        }

        if (groupByTopic && selectedTopicFilter == null) {
            val pinned = visible.filter { it.pinned }
            val unpinned = visible.filterNot { it.pinned }
            if (pinned.isNotEmpty()) {
                sessionListBox.addView(topicGroupHeader("置顶"))
                pinned.forEach(::addSessionCard)
            }
            for (cat in ChatTopicCategory.entries) {
                val group = unpinned.filter { it.topicCategory == cat }
                if (group.isEmpty()) continue
                sessionListBox.addView(topicGroupHeader(cat.labelZh))
                group.forEach(::addSessionCard)
            }
        } else {
            visible.forEach(::addSessionCard)
        }
    }

    private fun topicGroupHeader(label: String): TextView = TextView(context).apply {
        text = label
        textSize = sizedText(MarsType.BADGE_SP)
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(palette.textSecondary)
        setPadding(dp(4), dp(8), dp(4), dp(4))
    }

    fun renderSearchResults(keyword: String, hits: List<ChatSearchHit>) {
        // A response can arrive after the user clears the field or submits a newer query.
        if (keyword.isNotBlank() && submittedKeyword?.let { it != keyword } == true) return
        searchResultsBox.removeAllViews()
        if (keyword.isBlank()) {
            searchResultsBox.visibility = View.GONE
            return
        }
        searchResultsBox.visibility = View.VISIBLE
        if (hits.isEmpty()) {
            searchResultsBox.addView(TextView(context).apply {
                text = "未找到「${keyword.take(24)}」相关记录"
                textSize = sizedText(MarsType.BADGE_SP)
                setTextColor(palette.textSecondary)
                setPadding(dp(8), dp(4), dp(8), dp(4))
            })
            return
        }
        hits.take(6).forEach { hit ->
            val item = TextView(context).apply {
                text = hit.snippet
                setTouchTarget(MarsType.BADGE_SP)
                gravity = Gravity.CENTER_VERTICAL
                limitPreviewLines(2)
                setTextColor(palette.textPrimary)
                background = MarsDrawables.badge(context, palette, MarsSemantic.NEUTRAL)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener {
                    onOpenSearchHit?.invoke(hit)
                    close()
                }
            }
            searchResultsBox.addView(
                item,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) },
            )
        }
    }

    private fun dockButton(
        label: String,
        description: String,
        textColor: Int,
        bg: android.graphics.drawable.Drawable,
        bold: Boolean = false,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = label
        contentDescription = description
        setTouchTarget(MarsType.CAPTION_SP)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        maxLines = if (elderCare) 2 else 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(8), dp(6), dp(8), dp(6))
        setTextColor(textColor)
        background = bg
        setOnClickListener { onClick() }
    }

    private fun addSymmetricDockRow(items: List<View>, topMarginDp: Int = 0) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        items.forEachIndexed { idx, child ->
            row.addView(
                child,
                LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(8)
                },
            )
        }
        if (items.size == 1) {
            row.addView(
                View(context).apply { visibility = View.INVISIBLE },
                LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(8) },
            )
        }
        dockGrid.addView(
            row,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                if (topMarginDp > 0) topMargin = dp(topMarginDp)
            },
        )
    }

    private fun rebuildDockItems() {
        dockGrid.removeAllViews()
        val tabs = MarsWorkbenchDrawerLayout.dockTabs(control, elderCare)
        val extraTabs = tabs.filter { it != MainTab.SETTINGS }
        extraTabs.chunked(2).forEachIndexed { rowIdx, pair ->
            val buttons = pair.map { tab ->
                val selected = tab == activeTab
                dockButton(
                    label = tab.title,
                    description = "切换到${tab.title}",
                    textColor = if (selected) palette.inkPrimary else palette.textPrimary,
                    bg = if (selected) {
                        MarsDrawables.badge(context, palette, MarsSemantic.ACCENT)
                    } else {
                        MarsDrawables.matteCapsule(context, palette.surfaceContainer, palette.borderSubtle, 0.85f)
                    },
                    bold = selected,
                ) {
                    onNavigateTab?.invoke(tab)
                    close()
                }
            }
            addSymmetricDockRow(buttons, topMarginDp = if (rowIdx > 0) 6 else 0)
        }

        val soulItem = dockButton(
            label = "记忆中枢",
            description = "空间、任务与偏好档案",
            textColor = palette.textPrimary,
            bg = MarsDrawables.matteCapsule(context, palette.surfaceContainer, palette.border, 0.85f),
        ) {
            onOpenSoulArchive?.invoke()
        }
        val emergencyItem = dockButton(
            label = "离线应急",
            description = "打开离线应急工具",
            textColor = palette.inkWarning,
            bg = MarsDrawables.matteCapsule(context, palette.surfaceContainer, palette.border, 0.85f),
            bold = true,
        ) {
            close()
            onOpenEmergencyTools?.invoke()
        }
        addSymmetricDockRow(listOf(soulItem, emergencyItem), topMarginDp = if (extraTabs.isNotEmpty()) 6 else 0)

        val settingsSelected = activeTab == MainTab.SETTINGS
        val settingsItem = dockButton(
            label = "设置 · 关怀",
            description = "设置与关怀",
            textColor = if (settingsSelected) palette.inkPrimary else palette.textPrimary,
            bg = if (settingsSelected) {
                MarsDrawables.badge(context, palette, MarsSemantic.ACCENT)
            } else {
                MarsDrawables.matteCapsule(context, palette.surfaceContainer, palette.borderSubtle, 0.85f)
            },
            bold = settingsSelected,
        ) {
            onNavigateTab?.invoke(MainTab.SETTINGS)
            close()
        }
        val exitItem = dockButton(
            label = "完全退出",
            description = "完全退出 Abel",
            textColor = palette.accentDanger,
            bg = MarsDrawables.badge(context, palette, MarsSemantic.DANGER),
            bold = true,
        ) {
            close()
            onRequestFullExit?.invoke()
        }
        addSymmetricDockRow(listOf(settingsItem, exitItem), topMarginDp = 6)
    }

    private fun sessionBackground(selected: Boolean) =
        if (selected) MarsDrawables.badge(context, palette, MarsSemantic.ACCENT) else null

    private fun TextView.setTouchTarget(baseSize: Float) {
        minHeight = touchSize
        minWidth = touchSize
        minimumHeight = touchSize
        minimumWidth = touchSize
        textSize = sizedText(baseSize)
    }

    private fun TextView.limitPreviewLines(lines: Int) {
        if (!elderCare) {
            maxLines = lines
            ellipsize = TextUtils.TruncateAt.END
        }
    }

    private fun sizedText(base: Float): Float = MarsWorkbenchLayout.textSizeSp(base, elderCare)

    private fun isReducedMotion(): Boolean =
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    private inner class SwipePanelContainer(context: Context) : LinearLayout(context) {
        private var downX = 0f
        private var downY = 0f
        private var closingSwipe = false

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    closingSwipe = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (drawerOpen && DrawerSwipeGesturePolicy.shouldCloseFromLeftSwipe(dx, dy, dp(DrawerSwipeGesturePolicy.TRIGGER_DX_DP).toFloat())) {
                        closingSwipe = true
                        close()
                        return true
                    }
                }
            }
            return closingSwipe || super.onInterceptTouchEvent(event)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (closingSwipe) {
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    closingSwipe = false
                }
                return true
            }
            return super.onTouchEvent(event)
        }
    }

    private fun matteSurface(elevated: Boolean, radiusDp: Int): GradientDrawable {
        val spec = MarsMatteSurfacePolicy.resolve(
            palette = palette,
            reducedMotion = isReducedMotion(),
            elderCare = elderCare,
            elevated = elevated,
        )
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(spec.surfaceColor)
            setStroke((spec.strokeWidthDp * density).toInt().coerceAtLeast(1), spec.borderColor)
        }
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    companion object {
        private val THEME_MODES = listOf(
            MarsThemeMode.FOLLOW_SYSTEM,
            MarsThemeMode.EYE_CARE_LIGHT,
            MarsThemeMode.EYE_CARE_DARK,
        )
    }
}
