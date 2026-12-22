package org.mobileagent.v2.app.ui.widget

import android.annotation.SuppressLint
import android.content.Context
import android.database.ContentObserver
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.R
import org.mobileagent.v2.app.runtime.DeviceTierPolicy
import org.mobileagent.v2.app.ui.composer.VoiceDuplexLevelArbiter
import org.mobileagent.v2.app.ui.composer.VoiceLevelSignal
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import kotlin.math.roundToInt

/**
 * Full-screen Plan C immersive voiceprint particle stage (non-elderCare).
 * Zero pure B/W, chroma <= 8, MarsMatteSurfacePolicy alpha = 255 solid matte chrome,
 * in-place IntArray(720) depth sort with zero per-frame allocations, and strict 0-fps gates
 * for ESTOP settled, 18s non-active idle sleep, ANIMATOR_DURATION_SCALE == 0, and background/unfocused.
 */
@SuppressLint("ViewConstructor")
internal class MarsVoiceprintStageView(
    context: Context,
    private val arbiter: VoiceDuplexLevelArbiter,
) : FrameLayout(context) {
    var onToggleMute: (() -> Unit)? = null
    var onDismissToTyping: (() -> Unit)? = null
    var onHangUp: (() -> Unit)? = null
    var onMorphSelected: ((VoiceprintMorph) -> Unit)? = null
    var onReleaseEmergencyStop: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val engine = VoiceprintParticleEngine()
    private val runtimeTierStride: Int = VoiceprintParticlePolicy.renderStrideFor(DeviceTierPolicy.fromContext(context).tier)
    private var forceFullDensity = false
    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var currentState: VoiceprintVisualState = VoiceprintVisualState.MUTED
    private var isMuted: Boolean = false
    private var immersiveActive: Boolean = false
    private var previewForcedLevel: Float? = null
    private var customSubtitleOverride: String? = null

    private val canvasView = ParticleStageCanvasView(context)
    private val bottomOverlay = LinearLayout(context)
    private val morphCapsule = TextView(context)
    private val subtitleWrap = LinearLayout(context)
    private val subtitleMain = TextView(context)
    private val subtitleSub = TextView(context)
    private val actionRow = LinearLayout(context)
    private val muteButton = ImageView(context)
    private val keyboardButton = ImageView(context)
    private val hangupButton = ImageView(context)
    private val estopReleaseWrap = FrameLayout(context)
    private val estopReleaseBtn = TextView(context)

    init {
        isClickable = true
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES

        addView(canvasView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        bottomOverlay.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(20), 0, dp(20), dp(24))
        }

        morphCapsule.apply {
            gravity = Gravity.CENTER
            textSize = 11f
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            setOnClickListener {
                if (currentState == VoiceprintVisualState.ESTOP) return@setOnClickListener
                val next = engine.morph.next()
                setMorph(next)
                onMorphSelected?.invoke(next)
            }
        }
        bottomOverlay.addView(
            morphCapsule,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(5)
            },
        )

        subtitleWrap.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = false
            isFocusable = false
        }
        subtitleMain.apply {
            gravity = Gravity.CENTER_HORIZONTAL
            textSize = 15f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        subtitleSub.apply {
            gravity = Gravity.CENTER_HORIZONTAL
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        subtitleWrap.addView(subtitleMain, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        subtitleWrap.addView(
            subtitleSub,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            },
        )
        bottomOverlay.addView(
            subtitleWrap,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(22)
            },
        )

        actionRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val circleSize = dp(60)
        val circleGap = dp(26)
        muteButton.apply {
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = "静音或取消静音"
            setOnClickListener { onToggleMute?.invoke() }
        }
        keyboardButton.apply {
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = "切回打字并静音保留通话"
            setOnClickListener { onDismissToTyping?.invoke() }
        }
        hangupButton.apply {
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = "挂断通话"
            setOnClickListener { onHangUp?.invoke() }
        }
        actionRow.addView(muteButton, LinearLayout.LayoutParams(circleSize, circleSize))
        actionRow.addView(
            keyboardButton,
            LinearLayout.LayoutParams(circleSize, circleSize).apply {
                marginStart = circleGap
                marginEnd = circleGap
            },
        )
        actionRow.addView(hangupButton, LinearLayout.LayoutParams(circleSize, circleSize))
        bottomOverlay.addView(actionRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        estopReleaseWrap.apply {
            visibility = View.GONE
        }
        estopReleaseBtn.apply {
            gravity = Gravity.CENTER
            minHeight = dp(56)
            minWidth = dp(132)
            text = "解除急停"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(38), 0, dp(38), 0)
            contentDescription = "解除急停并恢复待命"
            setOnClickListener { onReleaseEmergencyStop?.invoke() }
        }
        estopReleaseWrap.addView(
            estopReleaseBtn,
            LayoutParams(LayoutParams.WRAP_CONTENT, dp(56), Gravity.CENTER),
        )
        bottomOverlay.addView(estopReleaseWrap, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        addView(bottomOverlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        applyPalette(palette)
        renderChrome()
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        setBackgroundColor(next.bgCanvas)
        renderChrome()
        canvasView.invalidate()
    }

    fun setMorph(morph: VoiceprintMorph) {
        engine.setMorph(morph)
        renderChrome()
        canvasView.wakeAndSchedule()
    }

    fun currentMorph(): VoiceprintMorph = engine.morph

    fun setImmersiveActive(active: Boolean) {
        if (immersiveActive == active) return
        immersiveActive = active
        if (!active) {
            previewForcedLevel = null
            canvasView.stopLoop()
            keepScreenOn = false
        } else {
            canvasView.wakeAndSchedule()
        }
        syncKeepScreenOn()
    }

    fun bindVisualState(
        state: VoiceprintVisualState,
        muted: Boolean,
        subtitleOverride: String? = null,
    ) {
        val stateChanged = currentState != state
        currentState = state
        isMuted = muted
        customSubtitleOverride = subtitleOverride?.takeIf { it.isNotBlank() }
        engine.setState(state)
        if (!canvasView.isMotionEnabled()) {
            engine.snapToTargets()
        } else if (stateChanged) {
            canvasView.wakeAndSchedule()
        }
        renderChrome()
        syncKeepScreenOn()
        canvasView.invalidate()
    }

    fun onVoiceLevelSignal(signal: VoiceLevelSignal) {
        if (signal.level > 0.02f || signal.isBargeIn) {
            engine.wakeFromIdle()
            if (immersiveActive) canvasView.wakeAndSchedule()
        }
    }

    fun setForceFullDensity(enabled: Boolean) {
        forceFullDensity = enabled
        canvasView.invalidate()
    }

    fun setPreviewAudioLevel(level: Float?) {
        previewForcedLevel = level?.coerceIn(0f, 1f)
        canvasView.invalidate()
    }

    /** Deterministic frame advance for debug screenshot verification across all states/morphs. */
    fun stepFramesForPreview(frameCount: Int, dtSec: Double, level: Double) {
        previewForcedLevel = level.toFloat().coerceIn(0f, 1f)
        for (i in 0 until frameCount.coerceAtLeast(0)) {
            if (!engine.step(dtSec, level)) break
        }
        syncKeepScreenOn()
        canvasView.invalidate()
    }

    fun snapForPreview() {
        engine.snapToTargets()
        syncKeepScreenOn()
        canvasView.invalidate()
    }

    fun releaseKeepScreenOn() {
        keepScreenOn = false
    }

    fun currentEngineState(): VoiceprintVisualState = engine.state
    fun isSleeping(): Boolean = engine.sleeping
    fun isEstopSettled(): Boolean = engine.estopSettled

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible) {
            canvasView.stopLoop()
            keepScreenOn = false
        } else if (immersiveActive) {
            canvasView.wakeAndSchedule()
            syncKeepScreenOn()
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            canvasView.stopLoop()
            keepScreenOn = false
        } else if (immersiveActive) {
            canvasView.wakeAndSchedule()
            syncKeepScreenOn()
        }
    }

    private fun syncKeepScreenOn() {
        val activeStage = immersiveActive &&
            isShown &&
            hasWindowFocus() &&
            currentState != VoiceprintVisualState.CHAT &&
            !engine.sleeping &&
            !(currentState == VoiceprintVisualState.ESTOP && engine.estopSettled)
        if (keepScreenOn != activeStage) {
            keepScreenOn = activeStage
        }
    }

    private fun renderChrome() {
        val matte = MarsMatteSurfacePolicy.resolve(
            palette = palette,
            reducedMotion = !canvasView.isMotionEnabled(),
            elderCare = false,
        )
        val isEstop = currentState == VoiceprintVisualState.ESTOP

        morphCapsule.visibility = if (isEstop) View.GONE else View.VISIBLE
        morphCapsule.text = "形态：${engine.morph.label}"
        morphCapsule.setTextColor(palette.textSecondary)
        val pillDrawable = MarsDrawables.matteCapsule(
            context,
            matte.surfaceColor,
            matte.borderColor,
            matte.strokeWidthDp,
        )
        morphCapsule.background = InsetDrawable(pillDrawable, 0, dp(9), 0, dp(9))
        morphCapsule.setPadding(dp(14), dp(9), dp(14), dp(9))

        actionRow.visibility = if (isEstop) View.GONE else View.VISIBLE
        estopReleaseWrap.visibility = if (isEstop) View.VISIBLE else View.GONE

        val muteFill = if (isMuted) VoiceprintParticlePolicy.muteActiveFillColor(palette) else palette.bgSurfaceAlt
        val muteStroke = if (isMuted) palette.textPrimary else null
        muteButton.background = circleMatteDrawable(
            fill = MarsColorMath.withAlpha(muteFill, 255),
            stroke = muteStroke,
            strokeDp = 1.5f,
        )
        muteButton.setImageDrawable(
            context.marsIcon(
                if (isMuted) R.drawable.horizon_mic_off else R.drawable.horizon_mic,
                palette.textPrimary,
                24,
            ),
        )

        keyboardButton.background = circleMatteDrawable(
            fill = MarsColorMath.withAlpha(palette.bgSurfaceAlt, 255),
            stroke = null,
            strokeDp = 0f,
        )
        keyboardButton.setImageDrawable(context.marsIcon(R.drawable.horizon_keyboard, palette.textPrimary, 24))

        hangupButton.background = circleMatteDrawable(
            fill = MarsColorMath.withAlpha(palette.textPrimary, 255),
            stroke = null,
            strokeDp = 0f,
        )
        hangupButton.setImageDrawable(context.marsIcon(R.drawable.horizon_close, palette.onFill, 24))

        estopReleaseBtn.setTextColor(palette.onFill)
        estopReleaseBtn.background = MarsDrawables.matteCapsule(
            context,
            MarsColorMath.withAlpha(palette.textPrimary, 255),
            null,
            0f,
        )

        val (mainCopy, subCopy) = when (currentState) {
            VoiceprintVisualState.CHAT -> "" to ""
            VoiceprintVisualState.CONNECTING -> "连接中…" to "正在建立加密语音链路"
            VoiceprintVisualState.LISTENING -> "正在听" to "可直接开口说话或打断播报"
            VoiceprintVisualState.THINKING -> "思考中…" to "正在推理与生成回复"
            VoiceprintVisualState.SPEAKING -> if (isMuted) {
                "AI 播报中（麦已静音）" to "播报结束后将回到已静音"
            } else {
                "AI 播报中" to "开口说话可随时打断"
            }
            VoiceprintVisualState.MUTED -> "已静音" to "取消静音后可继续说话"
            VoiceprintVisualState.ESTOP -> "已急停锁定" to "录音与操控已全部中止"
        }
        val resolvedMain = customSubtitleOverride ?: mainCopy
        subtitleMain.text = resolvedMain
        subtitleMain.setTextColor(palette.textPrimary)
        subtitleSub.text = subCopy
        subtitleSub.setTextColor(palette.textSecondary)
        val maxTextWidth = (resources.displayMetrics.widthPixels * 0.90f).toInt().coerceAtLeast(dp(220))
        subtitleMain.maxWidth = maxTextWidth
        subtitleSub.maxWidth = maxTextWidth
    }

    private fun circleMatteDrawable(fill: Int, stroke: Int?, strokeDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(MarsColorMath.withAlpha(fill, 255))
            if (stroke != null && strokeDp > 0f) {
                setStroke((strokeDp * density).roundToInt().coerceAtLeast(1), stroke)
            }
        }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    private inner class ParticleStageCanvasView(context: Context) : View(context) {
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private var running = false
        private var lastFrameMs = 0L
        private var allowMotion = queryMotionEnabled()
        private var observing = false
        private var dragActive = false
        private var dragStartX = 0f
        private var dragStartY = 0f

        private val motionObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                allowMotion = queryMotionEnabled()
                if (!allowMotion) {
                    engine.snapToTargets()
                    stopLoop()
                    renderChrome()
                    invalidate()
                } else if (immersiveActive) {
                    wakeAndSchedule()
                }
            }
        }

        private fun queryMotionEnabled(): Boolean =
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f

        fun isMotionEnabled(): Boolean = allowMotion

        fun wakeAndSchedule() {
            allowMotion = queryMotionEnabled()
            if (!allowMotion || !immersiveActive || !isShown || !hasWindowFocus()) return
            if (engine.state == VoiceprintVisualState.ESTOP && engine.estopSettled) return
            if (!running) {
                running = true
                lastFrameMs = SystemClock.uptimeMillis()
                postInvalidateOnAnimation()
            }
        }

        fun stopLoop() {
            running = false
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (!observing) {
                observing = true
                context.contentResolver.registerContentObserver(
                    Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
                    false,
                    motionObserver,
                )
            }
            allowMotion = queryMotionEnabled()
        }

        override fun onDetachedFromWindow() {
            stopLoop()
            if (observing) {
                observing = false
                context.contentResolver.unregisterContentObserver(motionObserver)
            }
            super.onDetachedFromWindow()
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (engine.state == VoiceprintVisualState.ESTOP) return true
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return super.onTouchEvent(event)
            val minDim = minOf(w, h)
            val cy = resolvedCenterY(h, minDim)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val nx = (event.x - w * 0.5f) / minDim
                    val ny = (event.y - cy) / minDim
                    engine.addRipple(nx.toDouble(), ny.toDouble())
                    dragActive = true
                    dragStartX = event.x
                    dragStartY = event.y
                    wakeAndSchedule()
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> if (dragActive) {
                    val dx = ((event.x - dragStartX) / minDim * 0.35f).toDouble()
                    val dy = ((event.y - dragStartY) / minDim * 0.35f).toDouble()
                    engine.setTargetDrag(dx, dy)
                    wakeAndSchedule()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragActive = false
                    engine.endDrag()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            canvas.drawColor(palette.bgCanvas)

            var activeStep = false
            if (running) {
                if (!allowMotion || !immersiveActive || !isShown || !hasWindowFocus()) {
                    running = false
                } else {
                    val now = SystemClock.uptimeMillis()
                    val dtSec = if (lastFrameMs > 0L) ((now - lastFrameMs).coerceIn(1L, 50L)) / 1000.0 else 1.0 / 60.0
                    lastFrameMs = now
                    val resolved = arbiter.resolve(
                        nowMs = System.currentTimeMillis(),
                        isMuted = isMuted,
                        timeSecForNoPcmTts = engine.time,
                    )
                    val level = previewForcedLevel ?: resolved.effectiveLevel
                    activeStep = engine.step(dtSec, level.toDouble())
                    if (!activeStep) {
                        running = false
                        syncKeepScreenOn()
                    }
                }
            }

            val minDim = minOf(w, h)
            val cx = w * 0.5f + (engine.dragX * minDim).toFloat()
            val cy = resolvedCenterY(h, minDim) + (engine.dragY * minDim).toFloat()

            engine.sortDepthInsertion()

            val inkColor = palette.textPrimary
            val mutedColor = VoiceprintParticlePolicy.mutedRingColor(palette)
            val ir = MarsColorMath.red(inkColor)
            val ig = MarsColorMath.green(inkColor)
            val ib = MarsColorMath.blue(inkColor)
            val mr = MarsColorMath.red(mutedColor)
            val mg = MarsColorMath.green(mutedColor)
            val mb = MarsColorMath.blue(mutedColor)
            val stride = if (forceFullDensity) 1 else runtimeTierStride
            val minDotRadiusPx = 0.85f * density

            for (k in 0 until VoiceprintParticleEngine.PARTICLE_COUNT) {
                val i = engine.order[k]
                if (stride > 1 && (i % stride) != 0) continue
                val denom = maxOf(0.4, VoiceprintParticleEngine.PERSPECTIVE_FOCAL - engine.z[i])
                val pScale = VoiceprintParticleEngine.PERSPECTIVE_FOCAL / denom
                val drawX = cx + (engine.x[i] * minDim * pScale).toFloat()
                val drawY = cy + (engine.y[i] * minDim * pScale).toFloat()
                val dotR = maxOf(minDotRadiusPx, (engine.size[i] * minDim * pScale).toFloat())

                val mix = engine.colorMix[i].coerceIn(0.0, 1.0)
                val r = (ir + (mr - ir) * mix).roundToInt().coerceIn(0, 255)
                val g = (ig + (mg - ig) * mix).roundToInt().coerceIn(0, 255)
                val b = (ib + (mb - ib) * mix).roundToInt().coerceIn(0, 255)
                val a = (engine.alpha[i].coerceIn(0.0, 1.0) * 255.0).roundToInt().coerceIn(0, 255)
                if (a == 0) continue

                dotPaint.color = (a shl 24) or (r shl 16) or (g shl 8) or b
                canvas.drawCircle(drawX, drawY, dotR, dotPaint)
            }

            if (running && activeStep) {
                postInvalidateOnAnimation()
            }
        }

        private fun resolvedCenterY(canvasHeight: Float, minDim: Float): Float {
            val fraction = if (engine.state == VoiceprintVisualState.CHAT) {
                VoiceprintParticleEngine.CENTER_Y_CHAT
            } else {
                VoiceprintParticleEngine.CENTER_Y_VOICE
            }
            val rawCy = (canvasHeight * fraction).toFloat()
            val chromeHeight = bottomOverlay.height
            if (chromeHeight <= 0) return rawCy
            val ringHalfPx = (VoiceprintParticleEngine.ESTOP_OUTER_RATIO * minDim).toFloat()
            val minCenterY = ringHalfPx + dp(8).toFloat()
            val maxCenterY = (canvasHeight - chromeHeight - ringHalfPx - dp(10)).coerceAtLeast(minCenterY)
            return rawCy.coerceIn(minCenterY, maxCenterY)
        }
    }
}
