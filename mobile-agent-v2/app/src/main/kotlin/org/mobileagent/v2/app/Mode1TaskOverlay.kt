package org.mobileagent.v2.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.DisplayMetrics
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.CompletableFuture
import org.mobileagent.v2.app.Mode1BannerState.Presentation
import org.mobileagent.v2.app.progress.TaskProgressTracker
import org.mobileagent.v2.app.ui.ResponsiveInsetsAndroidAdapter
import org.mobileagent.v2.app.ui.computeExpandedOverlayMaxHeightPx
import org.mobileagent.v2.app.ui.input.DynamicIslandConfig
import org.mobileagent.v2.app.ui.resolveLegacySafeInsets
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.teaching.GuiTeachingOverlaySnapshot
import org.mobileagent.v2.app.ui.widget.revealChange
import org.mobileagent.v2.app.teaching.GuiTeachingRecorder
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import org.mobileagent.v2.app.ui.timeline.CornerRadii
import org.mobileagent.v2.app.ui.widget.MarsCardDrawable
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import org.mobileagent.v2.kernel.Gate1TaintScanner
import kotlin.math.abs
import kotlin.math.ceil

internal const val TEACHING_REVIEW = "mars.teaching.review"

internal fun highlightedCheckoutText(summary: String, palette: MarsPalette): SpannableString =
    SpannableString(summary).apply {
        for (range in CheckoutSummaryHighlighter.findPayableAmountRanges(summary)) {
            val end = range.last + 1
            setSpan(StyleSpan(Typeface.BOLD), range.first, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(RelativeSizeSpan(1.16f), range.first, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(palette.inkPrimary), range.first, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

internal data class Mode1OverlayControls(val mode: MarsExperienceMode) {
    val elderCare: Boolean get() = mode == MarsExperienceMode.ELDER_CARE
    val minTouchDp: Int get() = if (elderCare) 52 else MarsDimens.MIN_TOUCH_TARGET_DP
    val compactTextSp: Float get() = if (elderCare) 16f else 12f
    val actionTextSp: Float get() = if (elderCare) 23f else 12f
    val panelTextSp: Float get() = if (elderCare) 23f else 15f

    fun minTouchPx(density: Float): Int = ceil(minTouchDp * density).toInt()
}

/** Main-thread window and notification owned by the connected accessibility service. */
internal class Mode1TaskOverlay(private val service: Mode1AccessibilityService) {
    private val windows = service.getSystemService(WindowManager::class.java)
    private val notifications = service.getSystemService(NotificationManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var colors = MarsThemeController(service).palette(service.resources.configuration)
    private var controls = Mode1OverlayControls(MarsExperiencePreferences(service).mode)
    private val touchSize: Int get() = controls.minTouchPx(service.resources.displayMetrics.density)
    private val banner = Mode1BannerState()
    private var islandConfig: DynamicIslandConfig = MarsControlPrefsStore.load(service).dynamicIsland
    @Volatile private var root: BannerView? = null
    private var passThrough: CompletableFuture<Boolean>? = null
    private var notified: Pair<String, Long>? = null
    private var autoDismissTask: Runnable? = null
    val isAttached: Boolean get() = root != null

    private val placement = WindowManager.LayoutParams(
        -2, -2, Mode1BannerLayout.TYPE, Mode1BannerLayout.FLAGS, PixelFormat.TRANSLUCENT,
    ).apply {
        setTitle("Abel task controls")
        gravity = Mode1BannerLayout.GRAVITY
        layoutInDisplayCutoutMode = Mode1BannerLayout.cutoutMode()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            setFitInsetsTypes(0)
            setFitInsetsIgnoringVisibility(true)
        }
    }

    // Separate, always below the system bars (Tier 2), independent of island / notification geometry.
    private var teachingPill: TextView? = null
    private val dismissTeaching = Runnable { clearTeaching() }

    fun clearTeaching() {
        mainHandler.removeCallbacks(dismissTeaching)
        teachingPill?.let { runCatching { windows.removeViewImmediate(it) } }
        teachingPill = null
    }

    fun bindTeaching(snapshot: GuiTeachingOverlaySnapshot, toggle: () -> Unit) {
        val blocked = snapshot.blockMessage
        if (snapshot.phase != GuiTeachingRecorder.Phase.RECORDING && blocked == null) return clearTeaching()
        val pill = teachingPill ?: TextView(service).apply {
            gravity = Gravity.CENTER
            minHeight = maxOf(touchSize, service.dp(MarsDimens.MIN_TOUCH_TARGET_DP))
            maxWidth = safeDisplayWidth()
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setPadding(service.dp(16), service.dp(4), service.dp(16), service.dp(4))
            val params = WindowManager.LayoutParams(-2, -2, Mode1BannerLayout.TYPE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = service.dp(6)
            }
            if (runCatching { windows.addView(this, params) }.isFailure) return
            teachingPill = this
        }
        if (pill.tag == (snapshot to colors)) return
        if (blocked == null) pill.revealChange(compact = true)
        pill.tag = snapshot to colors
        mainHandler.removeCallbacks(dismissTeaching)
        val matte = MarsMatteSurfacePolicy.resolve(colors, thirdPartyOverlay = true)
        pill.background = MarsDrawables.matteCapsule(service, matte.surfaceColor, matte.borderColor, matte.strokeWidthDp)
        pill.setTextColor(if (blocked == null) colors.textPrimary else colors.inkDanger)
        pill.text = blocked ?: SpannableString(snapshot.pillLabel).apply {
            setSpan(ForegroundColorSpan(colors.accentPrimary), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        pill.setOnClickListener { if (blocked == null) toggle() else clearTeaching() }
        if (blocked != null) mainHandler.postDelayed(dismissTeaching, 3500L)
    }

    private fun setInputFocusable(focusable: Boolean) {
        placement.flags = Mode1BannerLayout.flags(passThrough != null, focusable)
        placement.softInputMode = if (focusable) {
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        } else {
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        }
        root?.let { view -> runCatching { windows.updateViewLayout(view, placement) } }
    }

    private fun hideInputAndRestoreFlags() {
        root?.releaseInputFocus()
        service.getSystemService(InputMethodManager::class.java)?.let { imm ->
            root?.windowToken?.let { imm.hideSoftInputFromWindow(it, 0) }
        }
        setInputFocusable(false)
    }

    fun applyIslandConfig(next: DynamicIslandConfig) {
        val clamped = next.clamped()
        if (islandConfig == clamped) return
        islandConfig = clamped
        root?.let { view ->
            if (view.isPreviewMode) view.showPreview(clamped, view.isPreviewExpanded)
            updatePlacement(view)
        }
    }

    fun applyAppearance(palette: MarsPalette, nextControls: Mode1OverlayControls) {
        colors = palette
        controls = nextControls
        root?.applyAppearance()
    }

    fun render(
        run: Mode1UserPause,
        snapshot: TaskProgressTracker.Snapshot?,
        pending: Mode1InterventionPrompt?,
        externalForeground: Boolean,
        pendingLoop: Mode1LoopPrompt?,
        loopForeground: Boolean,
        voiceRelayUi: OverlayVoiceRelayController.UiState = OverlayVoiceRelayController.UiState(),
        onVoiceMicClick: () -> Unit = {},
        onLoopDecision: (Mode1LoopPrompt, TaskLoopDecision) -> Unit,
        onOpenLoopChat: (Mode1LoopPrompt) -> Unit,
        respond: (Mode1InterventionPrompt, Mode1InterventionDecision?) -> Boolean,
    ) {
        cancelAutoDismiss()
        val state = run.snapshot
        val presentation = banner.update(
            run, state.state, externalForeground, pending, EmergencyStopBus.GLOBAL.isKilled(), pendingLoop, loopForeground,
        )
        if (presentation == Presentation.HIDDEN) {
            removeWindow()
            clearNotification()
            return
        }
        val view = root ?: attach() ?: return
        val prompt = banner.prompt
        val loop = banner.loop
        val loopContent = loop?.let { Mode1LoopOverlayContent(it.pause) }
        val interaction = Mode1OverlayIntervention.forForeground(prompt?.request, externalForeground, prompt?.checkoutAcknowledged == true)
        view.bind(run, state, snapshot, interaction?.title, prompt != null, loopContent, voiceRelayUi, onVoiceMicClick)
        if (loop != null && loopContent != null) {
            view.bindLoop(loop, loopContent, voiceRelayUi, onVoiceMicClick, onLoopDecision, onOpenLoopChat)
        } else {
            view.bindIntervention(prompt, interaction, voiceRelayUi, onVoiceMicClick) { current, decision ->
                if (respond(current, decision)) {
                    banner.responseAccepted(current)
                    service.refreshTaskOverlay()
                }
            }
        }
        view.show(presentation)
        if (state.state == Mode1UserPause.State.PAUSED_BY_USER && prompt == null && loop == null) publishPause(run, state)
        else clearNotification()
    }

    fun renderPreview(expanded: Boolean = false) {
        cancelAutoDismiss()
        clearNotification()
        val view = root ?: attach() ?: return
        view.showPreview(islandConfig, expanded)
        updatePlacement(view)
    }

    fun renderNotification(
        item: DynamicIslandNotification,
        onDismissLocal: () -> Unit,
        onDismissSystem: (String) -> Unit,
    ): Boolean {
        if (item.isMarsAlert && passThrough != null) return false
        clearNotification()
        val view = root ?: attach() ?: return false
        val icon = resolveAppIcon(item.packageName)
        view.showNotification(
            item = item,
            appIcon = icon,
            onExpandChanged = { expanded ->
                if (expanded) cancelAutoDismiss() else scheduleAutoDismiss(onDismissLocal)
                updatePlacement(view)
            },
            onDismissLocal = {
                cancelAutoDismiss()
                onDismissLocal()
            },
            onDismissSystem = { key ->
                cancelAutoDismiss()
                onDismissSystem(key)
            },
        )
        if (!updatePlacement(view)) {
            cancelAutoDismiss()
            removeWindow()
            return false
        }
        if (view.isIslandCompact) scheduleAutoDismiss(onDismissLocal) else cancelAutoDismiss()
        return true
    }

    private fun scheduleAutoDismiss(onDismiss: () -> Unit) {
        cancelAutoDismiss()
        val task = Runnable {
            autoDismissTask = null
            onDismiss()
        }
        autoDismissTask = task
        mainHandler.postDelayed(task, islandConfig.autoDismissSec * 1_000L)
    }

    private fun cancelAutoDismiss() {
        autoDismissTask?.let(mainHandler::removeCallbacks)
        autoDismissTask = null
    }

    private fun resolveAppIcon(pkg: String): Drawable? =
        runCatching { service.packageManager.getApplicationIcon(pkg) }.getOrNull()

    private fun attach(): BannerView? {
        val view = BannerView()
        val geom = currentIslandGeometry()
        view.applyGeometry(geom)
        placement.width = geom.islandWidthPx
        placement.height = WindowManager.LayoutParams.WRAP_CONTENT
        placement.y = geom.islandTopPx
        view.setOnApplyWindowInsetsListener { _, insets ->
            view.post { if (root === view) updatePlacement(view) }
            insets
        }
        return runCatching { windows.addView(view, placement) }.fold(
            onSuccess = { view.also { root = it } },
            onFailure = { null },
        )
    }

    private fun currentIslandGeometry(): Mode1BannerLayout.DynamicIslandGeometry {
        val density = service.resources.displayMetrics.density
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windows.currentWindowMetrics
            val displayWidth = metrics.bounds.width()
            val topCutout = metrics.windowInsets.displayCutout?.boundingRects?.firstOrNull {
                it.width() > 0 && it.height() > 0 && it.top <= service.dp(16)
            }
            return Mode1BannerLayout.computeIslandGeometry(
                displayWidthPx = displayWidth,
                density = density,
                cutoutLeftPx = topCutout?.left ?: 0,
                cutoutTopPx = topCutout?.top ?: 0,
                cutoutRightPx = topCutout?.right ?: 0,
                cutoutBottomPx = topCutout?.bottom ?: 0,
                config = islandConfig,
            )
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windows.defaultDisplay.getMetrics(metrics)
        return Mode1BannerLayout.computeIslandGeometry(
            displayWidthPx = metrics.widthPixels,
            density = density,
            config = islandConfig,
        )
    }

    @Suppress("DEPRECATION")
    private fun safeDisplayWidth(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windows.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            // The overlay is centered, so protect both sides even with an asymmetric landscape inset.
            metrics.bounds.width() - 2 * maxOf(insets.left, insets.right)
        } else {
            val metrics = DisplayMetrics()
            windows.defaultDisplay.getMetrics(metrics)
            val rootInsets = root?.rootWindowInsets
            val cutout = rootInsets?.displayCutout
            val legacy = resolveLegacySafeInsets(
                cutoutLeftPx = cutout?.safeInsetLeft ?: 0,
                cutoutRightPx = cutout?.safeInsetRight ?: 0,
                systemWindowInsetLeftPx = rootInsets?.systemWindowInsetLeft ?: 0,
                systemWindowInsetRightPx = rootInsets?.systemWindowInsetRight ?: 0,
            )
            (metrics.widthPixels - 2 * legacy.maxHorizontalPx).coerceAtLeast(1)
        }
    private fun updatePlacement(view: BannerView): Boolean {
        val geom = currentIslandGeometry()
        val safeWidth = safeDisplayWidth()
        val density = service.resources.displayMetrics.density
        val expandedWidth = if (view.isNotificationSizedExpanded) {
            Mode1BannerLayout.notificationExpandedWidth(safeWidth, density, islandConfig)
        } else {
            Mode1BannerLayout.width(safeWidth, density)
        }
        val width = if (view.isIslandCompact) view.layoutIsland(geom, safeWidth) else expandedWidth
        view.applyGeometry(geom)
        if (!view.isIslandCompact) {
            view.layoutExpandedHeader(width)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val metrics = windows.currentWindowMetrics
                val barBottom = metrics.windowInsets.getInsets(WindowInsets.Type.systemBars()).bottom
                val imeBottom = view.rootWindowInsets?.getInsets(WindowInsets.Type.ime())?.bottom ?: 0
                val availableHeight = computeExpandedOverlayMaxHeightPx(
                    screenHeightPx = metrics.bounds.height(),
                    anchorTopPx = geom.islandTopPx,
                    systemBarBottomPx = barBottom,
                    imeBottomPx = imeBottom,
                    minHeightPx = touchSize,
                )
                val targetMaxHeight = if (view.isNotificationSizedExpanded) {
                    Mode1BannerLayout.notificationExpandedMaxHeightPx(availableHeight, density, islandConfig)
                } else {
                    availableHeight
                }
                view.limitExpandedHeight(targetMaxHeight)
            } else {
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                windows.defaultDisplay.getMetrics(metrics)
                val rootInsets = view.rootWindowInsets
                val legacy = ResponsiveInsetsAndroidAdapter.resolveLegacySafeInsets(service, rootInsets)
                @Suppress("DEPRECATION")
                val imeBottom = rootInsets?.systemWindowInsetBottom?.coerceAtLeast(0) ?: 0
                val availableHeight = computeExpandedOverlayMaxHeightPx(
                    screenHeightPx = metrics.heightPixels,
                    anchorTopPx = maxOf(geom.islandTopPx, legacy.topPx),
                    systemBarBottomPx = legacy.bottomPx,
                    imeBottomPx = imeBottom,
                    minHeightPx = touchSize,
                )
                val targetMaxHeight = if (view.isNotificationSizedExpanded) {
                    Mode1BannerLayout.notificationExpandedMaxHeightPx(availableHeight, density, islandConfig)
                } else {
                    availableHeight
                }
                view.limitExpandedHeight(targetMaxHeight)
            }
        }
        val height = WindowManager.LayoutParams.WRAP_CONTENT
        val topY = geom.islandTopPx
        if (placement.width == width && placement.height == height && placement.y == topY) {
            view.requestLayout()
            return true
        }
        placement.width = width
        placement.height = height
        placement.y = topY
        return runCatching { windows.updateViewLayout(view, placement) }.isSuccess
    }

    fun prepareGesture(x: Int, y: Int, ready: CompletableFuture<Boolean>) {
        if (ready.isDone) return
        val view = root
        if (view != null && !view.isLaidOut) {
            afterWindowTraversal { prepareGesture(x, y, ready) }
            return
        }
        if (view == null || !view.shouldAvoidScreenPoint(x, y)) {
            ready.complete(true)
            return
        }
        if (passThrough != null) {
            ready.complete(false)
            return
        }
        hideInputAndRestoreFlags()
        placement.flags = Mode1BannerLayout.flags(passThrough = true)
        view.visibility = View.INVISIBLE
        if (runCatching { windows.updateViewLayout(view, placement) }.isFailure) {
            placement.flags = Mode1BannerLayout.flags(passThrough = false)
            view.visibility = View.VISIBLE
            ready.complete(false)
            return
        }
        passThrough = ready
        // Wait two choreographer frames so SurfaceFlinger/InputDispatcher commits FLAG_NOT_TOUCHABLE + INVISIBLE.
        afterWindowTraversal {
            if (passThrough === ready && !ready.isDone) {
                afterWindowTraversal { ready.complete(true) }
            }
        }
    }

    private fun afterWindowTraversal(action: () -> Unit) {
        Choreographer.getInstance().postFrameCallback { service.mainExecutor.execute { action() } }
    }

    fun finishGesture(ready: CompletableFuture<Boolean>) {
        if (passThrough !== ready) return
        try {
            passThrough = null
            placement.flags = Mode1BannerLayout.flags(passThrough = false)
            root?.let { view ->
                view.visibility = View.VISIBLE
                if (runCatching { windows.updateViewLayout(view, placement) }.isFailure) removeWindow()
            }
        } finally {
            placement.flags = Mode1BannerLayout.flags(passThrough = false)
            root?.visibility = View.VISIBLE
        }
    }

    private enum class HostMode { TASK, PREVIEW, NOTIFICATION }

    private inner class BannerView : LinearLayout(service) {
        private val islandIcon = ImageView(service).apply {
            setImageResource(R.mipmap.ic_launcher_round)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val islandDot = View(service).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(this@Mode1TaskOverlay.colors.inkSuccess)
            }
        }
        private val islandStatus = TextView(service).apply {
            setTextColor(colors.textPrimary)
            textSize = controls.compactTextSp
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val cutoutBridge = View(service).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val islandRightSummary = TextView(service).apply {
            setTextColor(colors.textSecondary)
            textSize = controls.compactTextSp
            typeface = Typeface.DEFAULT_BOLD
            fontFeatureSettings = MarsType.TABULAR_NUMS
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        private val islandMic = islandPillButton("语音").apply {
            contentDescription = "途中语音改口或说话"
        }
        private val islandToggle = islandPillButton("暂停")
        private val islandStop = islandPillButton("急停", colors.dangerFill, colors.onFill).apply {
            contentDescription = "全局急停"
            setOnClickListener { EmergencyStopBus.GLOBAL.triggerKill(EmergencyStopSource.FLOATING_PILL) }
        }
        private val islandRow = LinearLayout(service).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(service.dp(8), 0, service.dp(8), 0)
        }
        private val islandContainer = LinearLayout(service).apply { orientation = VERTICAL }
        private val leftWing = LinearLayout(service).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
        }
        private val rightWing = LinearLayout(service).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
        }
        private val islandActions = LinearLayout(service).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
        }
        private val expandedContainer = LinearLayout(service).apply {
            orientation = VERTICAL
        }
        private val notificationExpandedContainer = LinearLayout(service).apply {
            orientation = VERTICAL
            visibility = View.GONE
        }
        private val notifCardIcon = ImageView(service).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val notifCardApp = label(12f, colors.textSecondary).apply {
            maxLines = 1
            fontFeatureSettings = MarsType.TABULAR_NUMS
        }
        private val notifCardTitle = label(15f, colors.textPrimary).apply {
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val notifCardBody = label(13f, colors.textSecondary).apply {
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
        }
        private val notifCardProgress = ProgressBar(service, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(colors.accentPrimary)
            progressBackgroundTintList = ColorStateList.valueOf(colors.borderSubtle)
            visibility = View.GONE
        }
        private val notifCardActions = LinearLayout(service).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        private val notifClose = islandPillButton("收起").apply {
            setOnClickListener { collapseToIsland() }
        }

        private val status = label(14f, colors.textPrimary).apply { typeface = Typeface.DEFAULT_BOLD }
        private val phase = label(12f, colors.textSecondary)
        private val pauseReason = label(12f, colors.textSecondary)
        private val progress = ProgressBar(service, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(colors.accentPrimary)
            progressBackgroundTintList = ColorStateList.valueOf(colors.borderSubtle)
        }
        private val toggle = actionButton("暂停", colors.primaryActionFill, colors.textPrimary)
        private val stop = actionButton("急停", colors.dangerFill, colors.onFill).apply {
            setOnClickListener { EmergencyStopBus.GLOBAL.triggerKill(EmergencyStopSource.FLOATING_PILL) }
        }
        private val chevron = ImageView(service).apply {
            setImageResource(R.drawable.ic_mars_chevron_down)
            setColorFilter(colors.textSecondary)
            scaleType = ImageView.ScaleType.CENTER
            background = MarsLegacyPanelStyler.ripple(colors)
        }
        private val identity = LinearLayout(service).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        private val taskHeader = LinearLayout(service).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        private val taskHeaderActions = LinearLayout(service).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
        }
        private val panel = LinearLayout(service).apply {
            orientation = VERTICAL
            setPadding(0, service.dp(8), 0, 0)
        }
        private val intervention = panelScroll()
        private val pausedDetails = LinearLayout(service).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(pauseReason, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        }
        private val end = actionButton("结束").also { pausedDetails.addView(it, spacedAction()) }
        private val copyHandoff = actionButton("复制卡点发给家人").apply {
            visibility = View.GONE
        }
        private var hostMode: HostMode = HostMode.TASK
        private var handoffType: HumanHandoffBlockerDetector.Type? = null
        private var paused = false
        private var manualExpanded = false
        private var notifExpanded = false
        private var previewExpanded = false
        private var activeNotification: DynamicIslandNotification? = null
        private var onNotifExpandChanged: ((Boolean) -> Unit)? = null
        private var onNotifDismissLocal: (() -> Unit)? = null
        private var onNotifDismissSystem: ((String) -> Unit)? = null
        private var lastPresentation: Presentation = Presentation.COMPACT
        private var boundVoiceRelayUi: OverlayVoiceRelayController.UiState = OverlayVoiceRelayController.UiState()
        private var boundPrompt: Mode1InterventionPrompt? = null
        private var boundContent: Mode1OverlayIntervention? = null
        private var interventionCountdown: Mode1InterventionCountdownView? = null
        private var boundLoop: Mode1LoopPrompt? = null
        private var panelAppearanceChanged = false
        private var appearancePalette = colors
        private var appearanceControls = controls
        private var appearanceDensity = service.resources.displayMetrics.density
        private var appearanceFontScale = service.resources.configuration.fontScale
        private var chromeKey: Pair<Boolean, Int>? = null
        private var maxExpandedHeight = Int.MAX_VALUE
        private var notifScrollMaxHeightPx = service.dp(DynamicIslandConfig.DEFAULT_EXPANDED_MAX_HEIGHT_DP)
        private val notifScroll = object : ScrollView(service) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cap = notifScrollMaxHeightPx
                val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) cap
                    else minOf(cap, MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
            }
        }
        private var syntheticTouch = false
        private var geometry = Mode1BannerLayout.computeIslandGeometry(1080, service.resources.displayMetrics.density, config = islandConfig)
        private var clarificationInput: EditText? = null

        val isPreviewMode: Boolean get() = hostMode == HostMode.PREVIEW
        val isPreviewExpanded: Boolean get() = previewExpanded
        val isNotificationSizedExpanded: Boolean
            get() = (hostMode == HostMode.NOTIFICATION && notifExpanded) ||
                (hostMode == HostMode.PREVIEW && previewExpanded)

        val isIslandCompact: Boolean
            get() = when (hostMode) {
                HostMode.PREVIEW -> !previewExpanded
                HostMode.NOTIFICATION -> !notifExpanded
                HostMode.TASK -> lastPresentation.usesCompactWindow(paused, manualExpanded)
            }

        init {
            orientation = VERTICAL
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            clipToPadding = false
            clipChildren = false
            setOnClickListener { if (isIslandCompact) handleIslandTap() }
            setOnTouchListener(createSwipeListener())

            // Compact Dynamic Island row wrapping the centered front punch-hole camera.
            leftWing.apply {
                addView(islandIcon, LayoutParams(service.dp(18), service.dp(18)).apply { marginEnd = service.dp(5) })
                addView(islandDot, LayoutParams(service.dp(6), service.dp(6)).apply { marginEnd = service.dp(4) })
                addView(islandStatus, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                setOnClickListener { handleIslandTap() }
                setOnTouchListener(createSwipeListener())
            }
            rightWing.apply {
                addView(islandRightSummary, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                setOnClickListener {
                    if (hostMode == HostMode.NOTIFICATION || (hostMode == HostMode.TASK && lastPresentation == Presentation.FOLDED)) {
                        handleIslandTap()
                    }
                }
                setOnTouchListener(createSwipeListener())
            }
            islandActions.addView(islandMic, spacedAction())
            islandActions.addView(islandToggle, spacedAction())
            islandActions.addView(islandStop, spacedAction())
            rightWing.addView(islandActions, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            islandRow.addView(leftWing, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            islandRow.addView(cutoutBridge, LayoutParams(0, 0))
            islandRow.addView(rightWing, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            islandContainer.addView(islandRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(islandContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

            // Expanded Notification Card (no E-stop button; supports Open, safe Actions, and Clear).
            val notifHeader = LinearLayout(service).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(notifCardIcon, LayoutParams(service.dp(22), service.dp(22)).apply { marginEnd = service.dp(8) })
                addView(notifCardApp, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                addView(notifClose, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
                setOnTouchListener(createSwipeListener())
            }
            notificationExpandedContainer.addView(notifHeader, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            notificationExpandedContainer.addView(notifScroll.apply {
                addView(LinearLayout(service).apply {
                    orientation = VERTICAL
                    addView(notifCardTitle, panelRow())
                    addView(notifCardBody, panelRow())
                    addView(notifCardProgress, LayoutParams(LayoutParams.MATCH_PARENT, service.dp(3)).apply {
                        topMargin = service.dp(6)
                    })
                    addView(notifCardActions, panelRow())
                }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(notificationExpandedContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

            // Expanded Task Card (grows cleanly below the camera cutout when paused/prompted/tapped).
            identity.apply {
                minimumHeight = touchSize
                addView(ImageView(service).apply {
                    setImageResource(R.mipmap.ic_launcher_round)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LayoutParams(service.dp(26), service.dp(26)).apply { marginEnd = service.dp(8) })
                addView(status, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                setOnClickListener { collapseToIsland() }
                setOnTouchListener(createSwipeListener())
            }
            taskHeaderActions.apply {
                addView(toggle, spacedAction())
                addView(stop, spacedAction())
                addView(chevron, LayoutParams(touchSize, touchSize))
                chevron.setOnClickListener { collapseToIsland() }
                chevron.setOnTouchListener(createSwipeListener())
            }
            taskHeader.addView(taskHeaderActions, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            taskHeader.addView(identity, 0, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            expandedContainer.addView(taskHeader, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            intervention.addView(LinearLayout(service).apply {
                orientation = VERTICAL
                addView(phase, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = service.dp(6)
                })
                addView(progress, LayoutParams(LayoutParams.MATCH_PARENT, service.dp(3)))
                addView(pausedDetails, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                addView(copyHandoff, panelRow())
                addView(panel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            expandedContainer.addView(intervention, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(expandedContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

            applySurfaceChrome(compact = true)
        }

        fun applyGeometry(next: Mode1BannerLayout.DynamicIslandGeometry) {
            geometry = next
            val hasInlineActions = hostMode == HostMode.TASK && islandStop.visibility == View.VISIBLE
            val rowHeight = Mode1BannerLayout.compactVisualHeightPx(
                geometry = next,
                hasInlineActionButtons = hasInlineActions,
                minTouchPx = touchSize,
            )
            if (islandRow.minimumHeight != rowHeight) islandRow.minimumHeight = rowHeight
            val rowParams = islandRow.layoutParams
            val targetRowHeight = if (!hasInlineActions && !controls.elderCare) rowHeight else LayoutParams.WRAP_CONTENT
            if (rowParams != null && rowParams.height != targetRowHeight) {
                rowParams.height = targetRowHeight
                islandRow.layoutParams = rowParams
            }
            val outerMinHeight = if (isIslandCompact) maxOf(rowHeight, touchSize) else 0
            if (minimumHeight != outerMinHeight) minimumHeight = outerMinHeight
            val bodyMaxLines = Mode1BannerLayout.notificationBodyMaxLines(islandConfig)
            if (notifCardBody.maxLines != bodyMaxLines) notifCardBody.maxLines = bodyMaxLines
            val bridgeParams = cutoutBridge.layoutParams
            if (bridgeParams.width != next.cutoutGapPx) {
                bridgeParams.width = next.cutoutGapPx
                cutoutBridge.layoutParams = bridgeParams
            }
            applySurfaceChrome(compact = isIslandCompact)
        }

        fun limitExpandedHeight(availableHeight: Int) {
            val limit = availableHeight.coerceAtLeast(touchSize + paddingTop + paddingBottom)
            var changed = false
            if (maxExpandedHeight != limit) {
                maxExpandedHeight = limit
                changed = true
            }
            if (isNotificationSizedExpanded && notifScrollMaxHeightPx != limit) {
                notifScrollMaxHeightPx = limit
                changed = true
            }
            if (changed) requestLayout()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val height = if (isIslandCompact || maxExpandedHeight == Int.MAX_VALUE) heightMeasureSpec else {
                val mode = MeasureSpec.getMode(heightMeasureSpec)
                val limit = if (mode == MeasureSpec.UNSPECIFIED) maxExpandedHeight
                    else minOf(MeasureSpec.getSize(heightMeasureSpec), maxExpandedHeight)
                MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST)
            }
            super.onMeasure(widthMeasureSpec, height)
        }

        fun layoutIsland(next: Mode1BannerLayout.DynamicIslandGeometry, safeWidth: Int): Int {
            val maxWidth = (safeWidth - service.dp(16)).coerceAtLeast(1)
            val hasActions = islandStop.visibility == View.VISIBLE
            val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            val actionWidth = if (hasActions) {
                islandActions.measure(unspecified, unspecified)
                islandActions.measuredWidth
            } else 0
            val statusWidth = if (hasActions) {
                val titleWidth = ceil(islandStatus.paint.measureText(islandStatus.text.toString())).toInt()
                titleWidth + service.dp(if (islandIcon.visibility == View.VISIBLE) 33 else 10)
            } else 0
            val wingsWidth = if (next.hasCenteredCutout) 2 * maxOf(statusWidth, actionWidth)
                else statusWidth + actionWidth
            val requiredWidth = wingsWidth + next.cutoutGapPx + islandRow.paddingLeft + islandRow.paddingRight
            val stacked = hasActions && requiredWidth > maxWidth
            val actionParent = if (stacked) islandContainer else rightWing
            if (islandActions.parent !== actionParent) {
                (islandActions.parent as LinearLayout).removeView(islandActions)
                val params = if (stacked) LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                    .apply { marginEnd = service.dp(8) }
                else LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                actionParent.addView(islandActions, params)
            }
            val constrainActions = actionWidth > maxWidth - service.dp(8)
            for (button in listOf(islandMic, islandToggle, islandStop)) {
                allocateActionWidth(button, constrainActions)
            }
            val rightParams = rightWing.layoutParams as LayoutParams
            val fixedActionWing = hasActions && !stacked && !next.hasCenteredCutout
            val rightWidth = if (fixedActionWing) LayoutParams.WRAP_CONTENT else 0
            val rightWeight = if (fixedActionWing) 0f else 1f
            if (rightParams.width != rightWidth || rightParams.weight != rightWeight) {
                rightParams.width = rightWidth
                rightParams.weight = rightWeight
                rightWing.layoutParams = rightParams
            }
            return (if (stacked) maxWidth else maxOf(next.islandWidthPx, requiredWidth)).coerceAtMost(maxWidth)
        }

        fun layoutExpandedHeader(width: Int) {
            if (hostMode != HostMode.TASK) return
            val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            taskHeaderActions.measure(unspecified, unspecified)
            val available = width - paddingLeft - paddingRight
            val constrainActions = available < taskHeaderActions.measuredWidth
            allocateActionWidth(toggle, constrainActions)
            allocateActionWidth(stop, constrainActions)
            val stacked = available < taskHeaderActions.measuredWidth + service.dp(90)
            val orientation = if (stacked) VERTICAL else HORIZONTAL
            if (taskHeader.orientation == orientation) return
            taskHeader.orientation = orientation
            taskHeader.removeView(identity)
            if (stacked) {
                taskHeaderActions.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                taskHeader.addView(identity, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            } else {
                taskHeaderActions.layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                taskHeader.addView(identity, 0, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            }
        }

        private fun allocateActionWidth(button: TextView, constrained: Boolean) {
            val params = button.layoutParams as LayoutParams
            val width = if (constrained) 0 else LayoutParams.WRAP_CONTENT
            if (params.width == width) return
            params.width = width
            params.weight = if (constrained) 1f else 0f
            button.layoutParams = params
        }

        fun applyAppearance() {
            val density = service.resources.displayMetrics.density
            val fontScale = service.resources.configuration.fontScale
            if (appearancePalette == colors && appearanceControls == controls &&
                appearanceDensity == density && appearanceFontScale == fontScale
            ) return
            appearancePalette = colors
            appearanceControls = controls
            appearanceDensity = density
            appearanceFontScale = fontScale
            chromeKey = null
            panelAppearanceChanged = true
            clearInterventionCountdown()

            islandStatus.setTextColor(colors.textPrimary)
            islandStatus.textSize = controls.compactTextSp
            islandRightSummary.setTextColor(colors.textSecondary)
            islandRightSummary.textSize = controls.compactTextSp
            stylePillButton(islandMic)
            stylePillButton(islandToggle)
            stylePillButton(islandStop, colors.dangerFill, colors.onFill)
            stylePillButton(notifClose)
            styleActionButton(toggle, colors.primaryActionFill)
            styleActionButton(stop, colors.dangerFill, colors.onFill)
            styleActionButton(end)
            styleActionButton(copyHandoff)
            identity.minimumHeight = touchSize
            chevron.layoutParams = LayoutParams(touchSize, touchSize)
            chevron.setColorFilter(colors.textSecondary)
            chevron.background = MarsLegacyPanelStyler.ripple(colors)
            applyLabelStyle(status, 14f, colors.textPrimary)
            applyLabelStyle(phase, 12f, colors.textSecondary)
            applyLabelStyle(pauseReason, 12f, colors.textSecondary)
            applyLabelStyle(notifCardApp, 12f, colors.textSecondary)
            applyLabelStyle(notifCardTitle, 15f, colors.textPrimary)
            applyLabelStyle(notifCardBody, 13f, colors.textSecondary)
            for (bar in listOf(progress, notifCardProgress)) {
                bar.progressTintList = ColorStateList.valueOf(colors.accentPrimary)
                bar.progressBackgroundTintList = ColorStateList.valueOf(colors.borderSubtle)
            }
        }

        private fun applySurfaceChrome(compact: Boolean) {
            if (compact) {
                if (paddingLeft != 0 || paddingTop != 0 || paddingRight != 0 || paddingBottom != 0) {
                    setPadding(0, 0, 0, 0)
                }
            } else {
                val left = service.dp(12)
                val top = geometry.expandedTopPaddingPx
                val end = service.dp(10)
                if (paddingLeft != left || paddingTop != top || paddingRight != end || paddingBottom != end) {
                    setPadding(left, top, end, end)
                }
            }
            val radiusDp = if (compact) Mode1BannerLayout.compactVisualRadiusDp(islandConfig.heightDp) else 26
            val nextKey = compact to radiusDp
            if (chromeKey == nextKey) return
            chromeKey = nextKey
            val surface = islandDrawable(radiusDp = radiusDp)
            val shadow = service.dp(6).toFloat()
            if (compact) {
                background = null
                elevation = 0f
                islandContainer.background = surface
                islandContainer.elevation = shadow
            } else {
                islandContainer.background = null
                islandContainer.elevation = 0f
                background = surface
                elevation = shadow
            }
        }

        private fun islandDrawable(radiusDp: Int): MarsCardDrawable {
            val spec = MarsMatteSurfacePolicy.resolve(
                colors, reducedMotion = false, elderCare = controls.elderCare, thirdPartyOverlay = true,
            )
            return MarsCardDrawable(
                service.resources.displayMetrics.density, spec.surfaceColor, spec.borderColor,
                railColor = null, corners = CornerRadii.all(radiusDp), matteSpec = spec,
            )
        }

        private fun islandPillButton(title: String, fill: Int = colors.bgSurfaceAlt, ink: Int = colors.textPrimary) = TextView(service).apply {
            text = title
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            stylePillButton(this, fill, ink)
        }

        private fun stylePillButton(button: TextView, fill: Int = colors.bgSurfaceAlt, ink: Int = colors.textPrimary) {
            button.apply {
                setTextColor(ink)
                textSize = controls.compactTextSp
                minHeight = touchSize
                minWidth = touchSize
                setPadding(service.dp(4), service.dp(2), service.dp(4), service.dp(2))
                background = MarsLegacyPanelStyler.ripple(colors, MarsLegacyPanelStyler.rounded(service, fill, colors.borderSubtle, 18))
            }
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                service.observeOutsideTouch(event.downTime)
                return false
            }
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                syntheticTouch = service.isSyntheticPointerDown(event.downTime)
            }
            return syntheticTouch || super.dispatchTouchEvent(event)
        }

        fun shouldAvoidScreenPoint(x: Int, y: Int): Boolean {
            val location = IntArray(2)
            getLocationOnScreen(location)
            val visualBottom = if (isIslandCompact && islandContainer.height > 0) {
                location[1] + islandContainer.height
            } else {
                location[1] + height
            }
            return Mode1BannerLayout.shouldAvoidGesture(
                x = x,
                y = y,
                bannerLeft = location[0],
                bannerTop = location[1],
                bannerRight = location[0] + width,
                bannerBottom = visualBottom,
                compactIslandMaxBottomPx = maxOf(
                    Mode1BannerLayout.ISLAND_MAX_BOTTOM_PX,
                    geometry.islandTopPx + islandContainer.height + Mode1BannerLayout.AVOIDANCE_MARGIN_PX,
                ),
            )
        }

        fun releaseInputFocus() {
            clarificationInput?.clearFocus()
            clarificationInput = null
        }

        fun bind(
            run: Mode1UserPause,
            state: Mode1UserPause.Snapshot,
            snapshot: TaskProgressTracker.Snapshot?,
            interventionTitle: String?,
            hasPrompt: Boolean,
            loop: Mode1LoopOverlayContent?,
            voiceRelayUi: OverlayVoiceRelayController.UiState,
            onVoiceMicClick: () -> Unit,
        ) {
            if (loop == null && boundLoop != null) manualExpanded = false
            paused = state.state == Mode1UserPause.State.PAUSED_BY_USER
            val restoring = state.state == Mode1UserPause.State.RESTORING
            val taskStatus = when {
                loop != null -> loop.status
                voiceRelayUi.isListening -> "聆听中…"
                interventionTitle != null -> interventionTitle
                paused -> "已暂停"
                restoring -> "返回任务页面"
                snapshot?.phase == TaskProgressTracker.Phase.WAITING_L2 -> "等待审批"
                snapshot?.phase == TaskProgressTracker.Phase.ASK_USER -> "等待回复"
                else -> "执行中"
            }
            status.updateText("Abel · $taskStatus")
            val compactLabel = when {
                loop != null -> loop.status
                voiceRelayUi.isListening -> "聆听中…"
                paused -> "已暂停"
                hasPrompt || snapshot?.phase == TaskProgressTracker.Phase.ASK_USER -> "待回复"
                snapshot?.phase == TaskProgressTracker.Phase.WAITING_L2 -> "待审批"
                restoring -> "返回中"
                state.step > 0 -> "第${state.step}步"
                else -> "执行中"
            }
            islandStatus.updateText(compactLabel)
            (islandDot.background as? GradientDrawable)?.setColor(
                when {
                    loop == null && voiceRelayUi.isListening -> colors.inkPrimary
                    loop != null || paused || hasPrompt || snapshot?.phase == TaskProgressTracker.Phase.ASK_USER ||
                        snapshot?.phase == TaskProgressTracker.Phase.WAITING_L2 -> colors.inkWarning
                    else -> colors.inkSuccess
                },
            )
            val milestone = snapshot?.currentMilestone ?: "第 ${state.step} 步"
            phase.updateText(if (snapshot == null) milestone else "$milestone · ${snapshot.etaText}")
            progress.progress = snapshot?.progressPercent ?: 0
            val toggleTitle = if (paused) "继续" else "暂停"
            val toggleVis = if (loop == null && !hasPrompt && !state.delegated && !restoring) View.VISIBLE else View.GONE
            toggle.updateText(toggleTitle)
            toggle.visibility = toggleVis
            islandToggle.updateText(toggleTitle)
            islandToggle.visibility = toggleVis
            val voiceMicAvailable = voiceRelayUi.isListening || voiceRelayUi.canRetryTapToSpeak
            islandMic.visibility = if (loop == null && !restoring && !state.delegated && voiceMicAvailable) {
                View.VISIBLE
            } else {
                View.GONE
            }
            islandMic.updateText(
                when {
                    voiceRelayUi.isListening -> "聆听中"
                    voiceRelayUi.canRetryTapToSpeak -> "语音回复"
                    else -> "语音"
                },
            )
            islandMic.setOnClickListener { onVoiceMicClick() }
            val toggleClick = View.OnClickListener {
                if (paused) {
                    manualExpanded = false
                    run.requestResume(state.epoch)
                } else {
                    run.pause()
                }
            }
            toggle.setOnClickListener(toggleClick)
            islandToggle.setOnClickListener(toggleClick)
            handoffType = state.handoffType.takeIf { paused && controls.elderCare }
            val type = handoffType
            if (paused) {
                val pauseMsg = type?.let(ElderCareHandoffCopy::instruction) ?: state.message
                pauseReason.updateText(if (voiceRelayUi.isListening) "聆听中… 说「好了」自动继续 · $pauseMsg" else pauseMsg)
            }
            copyHandoff.setOnClickListener {
                if (type != null && run.snapshot.epoch == state.epoch && !EmergencyStopBus.GLOBAL.isKilled()) {
                    ElderCareHandoffCopy.copyToClipboard(service, type)
                }
            }
            end.setOnClickListener { run.end(state.epoch) }
        }

        fun bindIntervention(
            prompt: Mode1InterventionPrompt?,
            content: Mode1OverlayIntervention?,
            voiceRelayUi: OverlayVoiceRelayController.UiState,
            onVoiceMicClick: () -> Unit,
            choose: (Mode1InterventionPrompt, Mode1InterventionDecision?) -> Unit,
        ) {
            val countdown = if (prompt != null && content != null) Mode1InterventionCountdown.forPrompt(prompt) else null
            if (prompt == null || content == null) hideInputAndRestoreFlags()
            if (!panelAppearanceChanged && boundLoop == null && boundPrompt === prompt && boundContent == content &&
                boundVoiceRelayUi == voiceRelayUi && interventionCountdown?.countdown === countdown
            ) return
            val keepClarificationDraft = boundPrompt === prompt && boundContent == content && prompt != null
            val draftText = clarificationInput?.takeIf { keepClarificationDraft }?.text?.toString().orEmpty()
            val draftSelectionStart = clarificationInput?.takeIf { keepClarificationDraft }?.selectionStart ?: draftText.length
            val draftSelectionEnd = clarificationInput?.takeIf { keepClarificationDraft }?.selectionEnd ?: draftSelectionStart
            val restoreInputFocus = keepClarificationDraft && clarificationInput?.hasFocus() == true
            panelAppearanceChanged = false
            clearInterventionCountdown()
            boundLoop = null
            boundPrompt = prompt
            boundContent = content
            boundVoiceRelayUi = voiceRelayUi
            panel.removeAllViews()
            clarificationInput = null
            intervention.scrollTo(0, 0)
            if (prompt == null || content == null) return
            val checkoutReview = content.endLabel == "取消"
            if (countdown != null) {
                val countdownLabel = Mode1InterventionCountdownView(
                    service, prompt, countdown, colors, controls.panelTextSp,
                )
                interventionCountdown = countdownLabel
                countdownLabel.setPadding(service.dp(8), service.dp(4), service.dp(8), service.dp(4))
                panel.addView(countdownLabel, panelRow())
            }
            panel.addView(label(15f, colors.textPrimary).apply {
                if (checkoutReview) {
                    text = highlightedCheckoutText(content.explanation, colors)
                    background = MarsLegacyPanelStyler.rounded(service, colors.surfaceElevated, colors.accentWarning, 14, 1.25f)
                } else {
                    text = content.explanation
                    typeface = Typeface.DEFAULT_BOLD
                }
                setPadding(service.dp(8), service.dp(7), service.dp(8), service.dp(7))
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, panelRow())
            if (voiceRelayUi.isListening) {
                panel.addView(label(12f, colors.inkPrimary).apply {
                    text = "聆听中… 请直接说出选择，或点下方按钮"
                    setPadding(service.dp(8), service.dp(4), service.dp(8), service.dp(4))
                }, panelRow())
            } else if (voiceRelayUi.canRetryTapToSpeak) {
                panel.addView(actionButton("点击重新语音回复", colors.bgSurfaceAlt, colors.textPrimary).apply {
                    setOnClickListener { onVoiceMicClick() }
                }, panelRow())
            }
            content.choices.forEachIndexed { index, choice ->
                val primary = checkoutReview || index == 0
                val fill = if (primary) colors.accentPrimary else colors.primaryActionFill
                val ink = if (primary) colors.onFill else colors.textPrimary
                panel.addView(actionButton(choice.label, fill, ink).apply {
                    setOnClickListener {
                        hideInputAndRestoreFlags()
                        choose(prompt, choice.decision)
                    }
                }, panelRow())
            }
            if (Mode1OverlayIntervention.allowsFreeText(prompt.request)) {
                val answerInput = EditText(service).apply {
                    hint = "也可以直接输入你的答案"
                    setTextColor(colors.textPrimary)
                    setHintTextColor(colors.textHint)
                    textSize = controls.panelTextSp
                    minHeight = touchSize
                    maxLines = 3
                    background = MarsLegacyPanelStyler.rounded(service, colors.surfaceInput, colors.borderSubtle, 12)
                    setPadding(service.dp(10), service.dp(4), service.dp(10), service.dp(4))
                    setOnFocusChangeListener { _, focused ->
                        if (focused) {
                            setInputFocusable(true)
                            post {
                                service.getSystemService(InputMethodManager::class.java)
                                    ?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                            }
                        }
                    }
                    setOnClickListener {
                        setInputFocusable(true)
                        requestFocus()
                        service.getSystemService(InputMethodManager::class.java)
                            ?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                    }
                    if (keepClarificationDraft && draftText.isNotEmpty()) {
                        setText(draftText)
                        val start = draftSelectionStart.coerceIn(0, draftText.length)
                        val end = draftSelectionEnd.coerceIn(0, draftText.length)
                        setSelection(minOf(start, end), maxOf(start, end))
                    }
                }
                clarificationInput = answerInput
                val inputRow = LinearLayout(service).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(answerInput, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                    addView(actionButton("发送", colors.accentPrimary, colors.onFill).apply {
                        setOnClickListener {
                            val answer = answerInput.text?.toString()?.trim().orEmpty()
                            when {
                                answer.isBlank() -> Toast.makeText(service, "请输入回复", Toast.LENGTH_SHORT).show()
                                EmergencyStopBus.GLOBAL.isKilled() -> Toast.makeText(service, "急停已触发，无法提交", Toast.LENGTH_SHORT).show()
                                Gate1TaintScanner.containsTaint(answer) -> Toast.makeText(service, "安全检查已拦截这条回复", Toast.LENGTH_SHORT).show()
                                else -> {
                                    hideInputAndRestoreFlags()
                                    choose(prompt, Mode1InterventionDecision.ClarificationAnswer(answer))
                                }
                            }
                        }
                    }, spacedAction())
                }
                panel.addView(inputRow, panelRow())
                if (restoreInputFocus) {
                    answerInput.post {
                        if (clarificationInput === answerInput && isAttachedToWindow) {
                            setInputFocusable(true)
                            answerInput.requestFocus()
                            service.getSystemService(InputMethodManager::class.java)
                                ?.showSoftInput(answerInput, InputMethodManager.SHOW_IMPLICIT)
                        }
                    }
                }
            }
            if (checkoutReview) {
                panel.addView(actionButton("取消", colors.dangerFill, colors.onFill).apply {
                    setOnClickListener {
                        hideInputAndRestoreFlags()
                        choose(prompt, Mode1InterventionDecision.Cancel)
                    }
                }, panelRow())
            }
            panel.addView(LinearLayout(service).apply {
                addView(actionButton("回 Abel").apply {
                    setOnClickListener {
                        hideInputAndRestoreFlags()
                        runCatching { service.startActivity(Mode1InterventionNotifier.openIntent(service, prompt.request)) }
                    }
                }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                addView(actionButton("结束", ink = colors.inkDanger).apply {
                    background = MarsLegacyPanelStyler.ripple(colors, MarsDrawables.badge(service, colors, MarsSemantic.DANGER))
                    setOnClickListener {
                        hideInputAndRestoreFlags()
                        choose(prompt, Mode1InterventionDecision.Cancel)
                    }
                }, spacedAction())
            }, panelRow())
        }

        fun bindLoop(
            pending: Mode1LoopPrompt,
            content: Mode1LoopOverlayContent,
            voiceRelayUi: OverlayVoiceRelayController.UiState,
            onVoiceMicClick: () -> Unit,
            choose: (Mode1LoopPrompt, TaskLoopDecision) -> Unit,
            openChat: (Mode1LoopPrompt) -> Unit,
        ) {
            hideInputAndRestoreFlags()
            if (!panelAppearanceChanged && boundLoop === pending && boundVoiceRelayUi == voiceRelayUi) return
            panelAppearanceChanged = false
            clearInterventionCountdown()
            boundLoop = pending
            boundPrompt = null
            boundContent = null
            boundVoiceRelayUi = voiceRelayUi
            panel.removeAllViews()
            intervention.scrollTo(0, 0)

            panel.addView(label(15f, colors.inkWarning).apply {
                text = content.title
                typeface = Typeface.DEFAULT_BOLD
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, panelRow())
            panel.addView(label(15f, colors.textPrimary).apply { text = content.reason }, panelRow())
            panel.addView(label(15f, colors.textSecondary).apply { text = content.guidance }, panelRow())
            if (voiceRelayUi.isListening) {
                panel.addView(label(12f, colors.inkPrimary).apply {
                    text = "聆听中… 直接说「继续」或「结束任务」"
                    setPadding(service.dp(8), service.dp(4), service.dp(8), service.dp(4))
                }, panelRow())
            } else if (voiceRelayUi.canRetryTapToSpeak) {
                panel.addView(actionButton("再听一次", colors.bgSurfaceAlt, colors.textPrimary).apply {
                    setOnClickListener { onVoiceMicClick() }
                }, panelRow())
            }
            panel.addView(loopButton("我已处理，继续", fill = colors.primaryActionFill) {
                choose(pending, TaskLoopDecision.CONTINUE)
            }, panelRow())
            val actions = LinearLayout(service)
            actions.addView(loopButton("回 Abel") { openChat(pending) }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            actions.addView(
                loopButton("结束任务", ink = colors.inkDanger) { choose(pending, TaskLoopDecision.END) },
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = service.dp(5) },
            )
            panel.addView(actions, panelRow())
        }

        fun clearInterventionCountdown() {
            interventionCountdown?.dispose()
            interventionCountdown = null
        }

        private fun loopButton(
            title: String,
            fill: Int = colors.bgSurfaceAlt,
            ink: Int = colors.textPrimary,
            onClick: () -> Unit,
        ) = actionButton(title, fill, ink).apply {
            setOnClickListener {
                if (banner.loop === boundLoop && boundLoop?.decision?.isDone == false) onClick()
            }
        }

        fun show(presentation: Presentation) {
            hostMode = HostMode.TASK
            notifExpanded = false
            previewExpanded = false
            activeNotification = null
            islandIcon.setImageResource(R.mipmap.ic_launcher_round)
            islandDot.visibility = View.VISIBLE
            islandRightSummary.visibility = View.GONE
            islandStop.visibility = View.VISIBLE
            lastPresentation = presentation
            if (presentation == Presentation.FOLDED || presentation == Presentation.HIDDEN) {
                manualExpanded = false
            }
            val compact = isIslandCompact
            val showingLoop = boundLoop != null
            islandIcon.visibility = if (showingLoop) View.GONE else View.VISIBLE
            islandStatus.maxLines = if (showingLoop || controls.elderCare) 2 else 1
            islandContainer.visibility = if (compact) View.VISIBLE else View.GONE
            expandedContainer.visibility = if (compact) View.GONE else View.VISIBLE
            notificationExpandedContainer.visibility = View.GONE
            phase.visibility = if (compact || showingLoop) View.GONE else View.VISIBLE
            progress.visibility = phase.visibility
            intervention.visibility = if (compact) View.GONE else View.VISIBLE
            panel.visibility = if (presentation.showsPromptPanel) View.VISIBLE else View.GONE
            pausedDetails.visibility = if (!compact && paused && presentation == Presentation.COMPACT) View.VISIBLE else View.GONE
            copyHandoff.visibility = if (handoffType != null && pausedDetails.visibility == View.VISIBLE) View.VISIBLE else View.GONE
            chevron.rotation = if (compact) 0f else 180f
            chevron.contentDescription = if (compact) "展开灵动岛卡片" else "收起为灵动岛胶囊"
            updatePlacement(this)
        }

        fun showPreview(config: DynamicIslandConfig, expanded: Boolean = false) {
            hostMode = HostMode.PREVIEW
            previewExpanded = expanded
            notifExpanded = false
            manualExpanded = false
            islandIcon.setImageResource(R.mipmap.ic_launcher_round)
            islandIcon.visibility = View.VISIBLE
            islandStatus.maxLines = 1
            islandDot.visibility = View.GONE
            islandMic.visibility = View.GONE
            islandToggle.visibility = View.GONE
            islandStop.visibility = View.GONE
            if (!expanded) {
                islandStatus.updateText("消息预览")
                islandRightSummary.updateText("${config.widthDp}×${config.heightDp}")
                islandRightSummary.visibility = View.VISIBLE
                islandContainer.visibility = View.VISIBLE
                expandedContainer.visibility = View.GONE
                notificationExpandedContainer.visibility = View.GONE
            } else {
                notifCardIcon.setImageResource(R.mipmap.ic_launcher_round)
                notifCardApp.updateText("展开预览 · ${config.expandedWidthDp}×${config.expandedMaxHeightDp}dp")
                notifCardTitle.updateText("示例消息 · 展开尺寸预览")
                notifCardBody.updateText(
                    "拖动下方滑块可实时调节收到消息时的展开宽度与高度上限。内容较长时会自动按高度调整显示行数，并在超出上限后支持卡片内滚动查看完整正文。",
                )
                notifCardBody.visibility = View.VISIBLE
                notifCardBody.maxLines = Mode1BannerLayout.notificationBodyMaxLines(config)
                notifCardProgress.visibility = View.GONE
                notifCardActions.removeAllViews()
                notifCardActions.orientation = if (controls.elderCare) VERTICAL else HORIZONTAL
                notifCardActions.addView(
                    actionButton("打开", colors.primaryActionFill, colors.textPrimary),
                    notificationActionParams(),
                )
                notifCardActions.addView(
                    actionButton("关闭", colors.bgSurfaceAlt, colors.textSecondary),
                    if (controls.elderCare) panelRow() else LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
                )
                notifScroll.scrollTo(0, 0)
                islandContainer.visibility = View.GONE
                expandedContainer.visibility = View.GONE
                notificationExpandedContainer.visibility = View.VISIBLE
            }
            applySurfaceChrome(compact = !expanded)
        }

        fun showNotification(
            item: DynamicIslandNotification,
            appIcon: Drawable?,
            onExpandChanged: (Boolean) -> Unit,
            onDismissLocal: () -> Unit,
            onDismissSystem: (String) -> Unit,
        ) {
            val sameKey = activeNotification?.key == item.key
            hostMode = HostMode.NOTIFICATION
            previewExpanded = false
            activeNotification = item
            onNotifExpandChanged = onExpandChanged
            onNotifDismissLocal = onDismissLocal
            onNotifDismissSystem = onDismissSystem
            if (!sameKey) notifExpanded = false

            islandIcon.visibility = View.VISIBLE
            islandStatus.maxLines = 1
            if (appIcon != null) {
                islandIcon.setImageDrawable(appIcon)
                notifCardIcon.setImageDrawable(appIcon)
            } else {
                islandIcon.setImageResource(R.mipmap.ic_launcher_round)
                notifCardIcon.setImageResource(R.mipmap.ic_launcher_round)
            }
            islandDot.visibility = View.GONE
            islandStatus.updateText(item.appLabel)
            val rightText = when {
                item.progressPercent != null -> "${item.progressPercent}%"
                item.sensitive && item.body == NotificationPrivacyFilter.REDACTED_BODY -> "新通知"
                else -> item.title
            }
            islandRightSummary.updateText(rightText)
            islandRightSummary.visibility = View.VISIBLE
            // Hide E-Stop & task pause buttons in notification mode (hardware volume-down double-press remains active).
            islandMic.visibility = View.GONE
            islandToggle.visibility = View.GONE
            islandStop.visibility = View.GONE

            notifCardApp.updateText(item.appLabel)
            notifCardTitle.updateText(item.title)
            notifCardBody.updateText(item.body)
            notifCardBody.visibility = if (item.body.isNotBlank()) View.VISIBLE else View.GONE
            if (item.progressPercent != null) {
                notifCardProgress.progress = item.progressPercent
                notifCardProgress.visibility = View.VISIBLE
            } else {
                notifCardProgress.visibility = View.GONE
            }
            notifCardActions.removeAllViews()
            notifCardActions.orientation = if (controls.elderCare) VERTICAL else HORIZONTAL
            for (action in item.actions) {
                notifCardActions.addView(
                    actionButton(action.label, colors.primaryActionFill, colors.textPrimary).apply {
                        setOnClickListener {
                            runCatching { action.intent?.send() }
                            onDismissLocal()
                        }
                    },
                    notificationActionParams(),
                )
            }
            if (item.isMarsAlert || item.contentIntent != null) {
                notifCardActions.addView(
                    actionButton("打开", colors.primaryActionFill, colors.textPrimary).apply {
                        setOnClickListener {
                            val opened = item.open()
                            if (opened || !item.isMarsAlert) onDismissLocal()
                        }
                    },
                    notificationActionParams(),
                )
            }
            notifCardActions.addView(
                actionButton(if (item.isMarsAlert) "关闭" else "清除", colors.bgSurfaceAlt, colors.textSecondary).apply {
                    setOnClickListener { onDismissSystem(item.key) }
                },
                if (controls.elderCare) panelRow() else LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
            )

            renderNotificationMode()
        }

        private fun notificationActionParams() = if (controls.elderCare) panelRow() else
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = service.dp(5) }

        private fun renderNotificationMode() {
            val compact = !notifExpanded
            islandContainer.visibility = if (compact) View.VISIBLE else View.GONE
            expandedContainer.visibility = View.GONE
            notificationExpandedContainer.visibility = if (compact) View.GONE else View.VISIBLE
            applySurfaceChrome(compact = compact)
        }

        private fun handleIslandTap() {
            when (hostMode) {
                HostMode.PREVIEW -> Unit
                HostMode.NOTIFICATION -> {
                    notifExpanded = !notifExpanded
                    renderNotificationMode()
                    onNotifExpandChanged?.invoke(notifExpanded)
                }
                HostMode.TASK -> toggleExpandedFromIsland()
            }
        }

        private fun toggleExpandedFromIsland() {
            if (hostMode == HostMode.NOTIFICATION) {
                if (!notifExpanded) {
                    notifExpanded = true
                    renderNotificationMode()
                    onNotifExpandChanged?.invoke(true)
                }
                return
            }
            if (hostMode != HostMode.TASK) return
            if (banner.presentation == Presentation.FOLDED) {
                banner.setFolded(false)
            }
            manualExpanded = banner.presentation == Presentation.COMPACT
            show(banner.presentation)
        }

        private fun collapseToIsland() {
            hideInputAndRestoreFlags()
            if (hostMode == HostMode.PREVIEW) {
                if (previewExpanded) {
                    previewExpanded = false
                    showPreview(islandConfig, expanded = false)
                    updatePlacement(this)
                }
                return
            }
            if (hostMode == HostMode.NOTIFICATION) {
                if (notifExpanded) {
                    notifExpanded = false
                    renderNotificationMode()
                    onNotifExpandChanged?.invoke(false)
                } else {
                    val key = activeNotification?.key
                    if (key != null) onNotifDismissSystem?.invoke(key) else onNotifDismissLocal?.invoke()
                }
                return
            }
            if (hostMode != HostMode.TASK) return
            manualExpanded = false
            if (paused || banner.presentation.showsPromptPanel) {
                banner.setFolded(true)
            }
            show(banner.presentation)
        }

        private fun fold(folded: Boolean) {
            if (folded) collapseToIsland() else toggleExpandedFromIsland()
        }

        private fun createSwipeListener(): View.OnTouchListener {
            val slop = ViewConfiguration.get(service).scaledTouchSlop.coerceAtLeast(service.dp(16))
            var startX = 0f
            var startY = 0f
            var moved = false
            return View.OnTouchListener { view, event ->
                val dx = event.rawX - startX
                val dy = event.rawY - startY
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = event.rawX
                        startY = event.rawY
                        moved = false
                    }
                    MotionEvent.ACTION_MOVE -> moved = moved || abs(dx) >= slop || abs(dy) >= slop
                    MotionEvent.ACTION_POINTER_DOWN -> moved = true
                    MotionEvent.ACTION_UP -> {
                        val direction = mode1BannerSwipe(dx, dy, slop)
                        if (direction != null) fold(direction)
                        else if (!moved && abs(dx) < slop && abs(dy) < slop) view.performClick()
                    }
                }
                true
            }
        }
    }

    private fun label(size: Float, ink: Int) = TextView(service).apply { applyLabelStyle(this, size, ink) }

    private fun applyLabelStyle(label: TextView, size: Float, ink: Int) {
        label.setTextColor(ink)
        label.textSize = if (controls.elderCare) controls.panelTextSp else size
    }

    private fun actionButton(title: String, fill: Int = colors.bgSurfaceAlt, ink: Int = colors.textPrimary) = Button(service).apply {
        text = title
        isAllCaps = false
        typeface = Typeface.DEFAULT_BOLD
        stateListAnimator = null
        styleActionButton(this, fill, ink)
    }

    private fun styleActionButton(button: Button, fill: Int = colors.bgSurfaceAlt, ink: Int = colors.textPrimary) {
        button.apply {
            textSize = controls.actionTextSp
            minHeight = touchSize
            minimumHeight = touchSize
            minWidth = touchSize
            minimumWidth = touchSize
            setTextColor(ink)
            backgroundTintList = null
            background = MarsLegacyPanelStyler.ripple(colors, MarsLegacyPanelStyler.rounded(service, fill, colors.borderSubtle, 18))
            setPadding(service.dp(8), service.dp(2), service.dp(8), service.dp(2))
        }
    }

    private fun spacedAction() = LinearLayout.LayoutParams(-2, -2).apply { marginStart = service.dp(5) }
    private fun panelRow() = LinearLayout.LayoutParams(-1, -2).apply { topMargin = service.dp(5) }

    private fun panelScroll() = object : ScrollView(service) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cap = service.dp(276)
            val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) cap
                else minOf(cap, MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
        }
    }

    private fun TextView.updateText(value: String) {
        if (text != value) text = value
    }

    private fun publishPause(run: Mode1UserPause, state: Mode1UserPause.Snapshot) {
        val key = run.taskId to state.epoch
        if (notified == key) return
        runCatching {
            // Use IMPORTANCE_LOW so the ongoing shade notification never pops a heads-up bar behind the floating banner.
            notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Abel 控机暂停", NotificationManager.IMPORTANCE_LOW))
            val icon = Icon.createWithResource(service, android.R.drawable.ic_media_pause)
            val notification = Notification.Builder(service, CHANNEL)
                .setSmallIcon(icon)
                .setContentTitle(state.message)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .addAction(Notification.Action.Builder(icon, "继续执行", action(run, state.epoch, RESUME)).build())
                .addAction(Notification.Action.Builder(icon, "结束", action(run, state.epoch, END)).build())
                .build()
            notifications.notify(NOTIFICATION_ID, notification)
            notified = key
        }
    }

    private fun action(run: Mode1UserPause, epoch: Long, choice: String): PendingIntent {
        val intent = Intent(actionName(service)).setPackage(service.packageName).apply {
            data = Uri.fromParts(ACTION_SCHEME, "${run.taskId}:$epoch:$choice", null)
            putExtra(TASK, run.taskId)
            putExtra(EPOCH, epoch)
            putExtra(CHOICE, choice)
        }
        return PendingIntent.getBroadcast(service, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    fun handleAction(run: Mode1UserPause?, intent: Intent) {
        if (run == null || run.taskId != intent.getStringExtra(TASK) || EmergencyStopBus.GLOBAL.isKilled()) return
        val epoch = intent.getLongExtra(EPOCH, -1)
        when (intent.getStringExtra(CHOICE)) {
            RESUME -> run.requestResume(epoch)
            END -> run.end(epoch)
        }
    }

    private fun clearNotification() {
        if (notified != null) runCatching { notifications.cancel(NOTIFICATION_ID) }
        notified = null
    }

    private fun removeWindow() {
        val view = root ?: return
        hideInputAndRestoreFlags()
        root = null
        view.clearInterventionCountdown()
        runCatching { windows.removeViewImmediate(view) }
    }

    fun clear() {
        cancelAutoDismiss()
        banner.clear()
        removeWindow()
        passThrough?.complete(false)
        passThrough = null
        placement.flags = Mode1BannerLayout.flags(passThrough = false)
        clearNotification()
    }

    companion object {
        private const val ACTION_SCHEME = "mars-mode1"
        private const val CHANNEL = "mars_mode1_paused_quiet"
        private const val NOTIFICATION_ID = 0x5402
        private const val TASK = "task"
        private const val EPOCH = "epoch"
        private const val CHOICE = "choice"
        private const val RESUME = "resume"
        private const val END = "end"

        private fun actionName(context: Context) = "${context.packageName}.MODE1_PAUSE_ACTION"

        fun actionFilter(context: Context) = IntentFilter(actionName(context)).apply { addDataScheme(ACTION_SCHEME) }
    }
}
