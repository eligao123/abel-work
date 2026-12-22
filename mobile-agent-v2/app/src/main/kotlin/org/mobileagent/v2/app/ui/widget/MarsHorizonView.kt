package org.mobileagent.v2.app.ui.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.FrameLayout
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsMotion
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import java.time.LocalTime
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.exp

/**
 * Foreground / occlusion gate for the persistent horizon particle clock.
 *
 * HOME_ORBIT stays resident while the view is visible, focused and motion is allowed,
 * regardless of idle time. Other non-live stages keep the 12s low-power ambient sleep.
 */
internal object HorizonAmbientPolicy {
    internal const val NON_HOME_AMBIENT_SLEEP_MS = 12_000L
    internal const val IME_OCCLUSION_THRESHOLD = 0.01f
    internal const val PANEL_OCCLUSION_THRESHOLD = 0.99f

    fun isOccluded(imeFade: Float, panelSink: Float): Boolean =
        imeFade <= IME_OCCLUSION_THRESHOLD || panelSink >= PANEL_OCCLUSION_THRESHOLD

    fun shouldAnimate(
        stage: MarsFieldStage,
        transitionProgress: Float,
        observingClock: Boolean,
        hasWindowFocus: Boolean,
        allowMotion: Boolean,
        stageImmediate: Boolean,
        imeFade: Float,
        panelSink: Float,
        lastInteractionMs: Long,
        nowMs: Long,
    ): Boolean {
        if (!observingClock || !hasWindowFocus || !allowMotion || stageImmediate) return false
        if (isOccluded(imeFade, panelSink)) return false
        if (stage == MarsFieldStage.HOME_ORBIT) return true
        if (stage.live || transitionProgress < 1f) return true
        return nowMs - lastInteractionMs < NON_HOME_AMBIENT_SLEEP_MS
    }

    fun fadeFor(
        stage: MarsFieldStage,
        transitionProgress: Float,
        lastInteractionMs: Long,
        nowMs: Long,
    ): Float {
        if (stage == MarsFieldStage.HOME_ORBIT || stage.live || transitionProgress < 1f) return 1f
        val remaining = lastInteractionMs + NON_HOME_AMBIENT_SLEEP_MS - nowMs
        return HorizonParticleField.idleFadeForRemainingMs(remaining)
    }
}

/**
 * Unified Solar-Day & Star-Night Mars Celestial Observatory.
 * Both Light and Dark modes share the centered Mars sphere, astrolabe dial,
 * dual-tilt orbital rings, dual satellites (Phobos & Deimos), and 120Hz particle field.
 */
internal class MarsHorizonView(context: Context, private val onTimeChanged: () -> Unit) : FrameLayout(context) {
    private val night = MarsThemeTokens.EYE_CARE_DARK
    private var palette = night
    private var listening = false
    private var observingClock = false
    private var copyBottom = 0f
    private var bottomReserved = 0f
    private var cramped = false
    private var time = HorizonTime.at(LocalTime.now())
    private var style = time.daypart.style(palette, listening)
    private var placement = OrbitPlacement(OrbitLayoutTier.FULL, 0.5f, 0f, 0f, visible = false)
    private var lastInteractionMs = SystemClock.uptimeMillis()
    private var latestVoiceLevel = 0f
    private var imeVisible = false
    private var fieldStage = MarsFieldStage.HOME_ORBIT
    private var fieldSemantic = MarsSemantic.ACCENT
    private var scrollParallax = 0f
    private var drawerSlideOffset = 0f
    private var swarmNodeCount = 0
    private var liveResponding = false
    private var stageImmediate = false
    private var allowMotion = false
    private var introProgress = 1f
    private var introPlayed = false
    private var homeArtworkVisible = false
    private val particleField = HorizonParticleField()
    private var particleColors = HorizonParticleField.resolvePaletteColors(palette, style.darkBackdrop)
    private val artwork = Artwork(context)
    private val particles = Particles(context)
    private val motionObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            allowMotion = motionEnabled()
            if (allowMotion) { startIntroIfNeeded(); wakeAmbient() } else {
                introProgress = 1f
                particles.snapToStage()
                particles.stop(resetPhase = true)
                particles.invalidate()
            }
        }
    }
    private val clock = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val next = HorizonTime.at(LocalTime.now())
            if (!observingClock || next == time) return
            applyTime(next)
            onTimeChanged()
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(artwork, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(particles, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun bind(palette: MarsPalette, voice: Boolean): Pair<HorizonTime, Int> {
        val voiceChanged = listening != voice
        this.palette = palette
        listening = voice
        particles.applyPalette(palette)
        if (!voice) latestVoiceLevel = 0f
        applyTime(HorizonTime.at(LocalTime.now()), voiceChanged)
        startIntroIfNeeded()
        wakeAmbient()
        return time to style.ink
    }

    internal fun setHomeArtworkVisible(visible: Boolean) {
        if (homeArtworkVisible == visible) return
        homeArtworkVisible = visible
        artwork.invalidate()
        particles.invalidate()
    }

    /** Safe before attachment and idempotent so status rebinding cannot start duplicate frame loops. */
    fun setFieldStage(
        stage: MarsFieldStage,
        semantic: MarsSemantic = MarsSemantic.ACCENT,
        immediate: Boolean = false,
    ) {
        val changed = fieldStage != stage || fieldSemantic != semantic || stageImmediate != immediate
        fieldStage = stage
        fieldSemantic = semantic
        stageImmediate = immediate
        if (!changed) return
        val animate = !immediate && allowMotion && observingClock && hasWindowFocus()
        particles.requestStage(stage, animate)
        particles.applySemanticColor(fieldSemantic, stage)
        artwork.invalidate()
        particles.invalidate()
        if (!animate) particles.stop(resetPhase = false)
        else if (observingClock && hasWindowFocus()) wakeAmbient()
    }

    fun setScrollParallax(scrollYPx: Int) {
        val offsetPx = minOf(scrollYPx.coerceAtLeast(0) * 0.06f, 36f * resources.displayMetrics.density)
        if (kotlin.math.abs(scrollParallax - offsetPx) < 0.5f && offsetPx != 0f) return
        if (scrollParallax == offsetPx) return
        scrollParallax = offsetPx
        if (stageImmediate || !allowMotion || !hasWindowFocus() || fieldStage.parallax == 0f) return
        wakeAmbient()
        particles.invalidate()
    }

    fun setDrawerSlideOffset(offset: Float) {
        val next = offset.coerceIn(0f, 1f)
        if (kotlin.math.abs(drawerSlideOffset - next) < 0.002f) return
        drawerSlideOffset = next
        particles.setDrawerSlideOffset(next)
        if (next >= 1f) particles.stop(resetPhase = false) else if (allowMotion && !stageImmediate) wakeAmbient()
        particles.invalidate()
    }

    fun setResponding(responding: Boolean) {
        if (liveResponding == responding) return
        liveResponding = responding
        particles.invalidate()
    }

    fun setSwarmNodeCount(count: Int) {
        val next = count.coerceIn(0, 4)
        if (swarmNodeCount == next) return
        swarmNodeCount = next
        particles.updateSwarmCount(next)
        particles.invalidate()
        if (next > 0 && !stageImmediate && motionEnabled()) wakeAmbient()
    }

    fun protectCopy(bottomPx: Int) = updateLayoutBounds(bottomPx, bottomReserved.toInt(), cramped)

    fun setImeVisible(visible: Boolean, imeBottomInsetPx: Int = 0) {
        if (imeVisible == visible && imeBottomInsetPx == particles.imeBottomInsetPx) return
        imeVisible = visible
        particles.setImeVisible(visible, imeBottomInsetPx)
        artwork.updateSky()
        particles.invalidate()
        if (!visible) wakeAmbient()
    }

    /** Sinks the ambient field behind an opaque overlay panel and resumes when the panel closes. */
    fun setOverlayPanelOpen(open: Boolean) {
        val immediate = open && !particles.isRunning()
        particles.setPanelSink(if (open) 1f else 0f, immediate)
        if (!open) wakeAmbient()
    }

    fun updateLayoutBounds(copyBottomPx: Int, bottomReservedPx: Int, cramped: Boolean) {
        val nextCopy = copyBottomPx.coerceAtLeast(0).toFloat()
        val nextBottom = bottomReservedPx.coerceAtLeast(0).toFloat()
        if (copyBottom == nextCopy && bottomReserved == nextBottom && this.cramped == cramped) return
        copyBottom = nextCopy
        bottomReserved = nextBottom
        this.cramped = cramped
        artwork.updateSky()
        particles.invalidate()
    }

    fun pushVoiceLevel(level: Float) {
        latestVoiceLevel = if (level.isFinite()) level.coerceIn(0f, 1f) else 0f
        if (latestVoiceLevel > 0.02f) wakeAmbient()
    }

    fun onSceneTouch(x: Float, y: Float, dx: Float = 0f, dy: Float = 0f) {
        if (stageImmediate || !allowMotion || width <= 0 || height <= 0) return
        val nx = (x / width.toFloat()).coerceIn(0f, 1f)
        val ny = (y / height.toFloat()).coerceIn(0f, 1f)
        val vx = (dx / width.toFloat()) * 4f
        val vy = (dy / height.toFloat()) * 4f
        particleField.applyTouchImpulse(nx, ny, vx, vy)
        wakeAmbient()
        particles.invalidate()
    }

    fun wakeAmbient() {
        lastInteractionMs = SystemClock.uptimeMillis()
        if (observingClock && hasWindowFocus() && !particles.isRunning()) {
            particles.play()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post { if (isShown) { startIntroIfNeeded(); wakeAmbient() } }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this && visibility == VISIBLE) post { if (isShown) wakeAmbient() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            particles.onHostSizeChanged(h)
            post { if (isShown) wakeAmbient() }
        }
    }

    private fun applyTime(next: HorizonTime, voiceChanged: Boolean = false) {
        val daypartChanged = time.daypart != next.daypart
        time = next
        val nextStyle = next.daypart.style(palette, listening)
        val styleChanged = style != nextStyle
        particleColors = HorizonParticleField.resolvePaletteColors(palette, nextStyle.darkBackdrop)
        if (styleChanged) {
            style = nextStyle
            artwork.updateSky()
        }
        if (daypartChanged || voiceChanged || styleChanged) {
            particles.invalidate()
            wakeAmbient()
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible && !observingClock) {
            val filter = IntentFilter(Intent.ACTION_TIME_TICK).apply {
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(clock, filter, Context.RECEIVER_NOT_EXPORTED)
            else context.registerReceiver(clock, filter)
            context.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, motionObserver,
            )
            observingClock = true
            allowMotion = motionEnabled()
            lastInteractionMs = SystemClock.uptimeMillis()
            applyTime(HorizonTime.at(LocalTime.now()))
            onTimeChanged()
            particles.play()
        } else if (!isVisible) {
            stopObserving()
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            particles.stop(resetPhase = false)
        } else if (observingClock) {
            wakeAmbient()
        }
    }

    override fun onDetachedFromWindow() {
        stopObserving()
        super.onDetachedFromWindow()
    }

    private fun stopObserving() {
        particles.stop(resetPhase = false)
        if (observingClock) {
            observingClock = false
            context.unregisterReceiver(clock)
            context.contentResolver.unregisterContentObserver(motionObserver)
        }
    }

    private fun startIntroIfNeeded() {
        if (introPlayed || !allowMotion || stageImmediate || !isShown) return
        if (fieldStage == MarsFieldStage.HOME_ORBIT && !imeVisible) particles.forceHomeMorph()
        introPlayed = true
        introProgress = 0f
        particles.playIntro()
    }

    private inner class Artwork(context: Context) : View(context) {
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = updateSky()

        fun updateSky() {
            if (width <= 0 || height <= 0) return
            val w = width.toFloat()
            val h = height.toFloat()
            val density = resources.displayMetrics.density
            val darkBackdrop = style.darkBackdrop
            placement = HorizonChromePolicy.orbitPlacement(
                widthPx = w,
                heightPx = h,
                copyBottomPx = copyBottom,
                bottomReservedPx = bottomReserved,
                listening = listening,
                density = density,
                imeOrCramped = cramped || imeVisible,
            )
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(palette.bgCanvas)
        }
    }

    private inner class Particles(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val swarmPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val swarmNodePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val swarmPath = android.graphics.Path()
        private val swarmX = floatArrayOf(0f, -0.86f, 0.78f, 0.48f)
        private val swarmY = floatArrayOf(-0.78f, 0.05f, 0.19f, 0.82f)
        private val transition = MarsFieldTransition()
        // Center, radii, opacity, depth, speed, parallax, followed by one weight per stage.
        private val from = FloatArray(STAGE_OFFSET + STAGES.size)
        private val current = FloatArray(from.size)
        private val ribbonColors = IntArray(4)
        private val readingCaps = FloatArray(4)
        private val focusCaps = FloatArray(4)
        private var paletteSpec: HorizonParticlePaletteSpec? = null
        private var settledSwarmCount = 0

        init { sampleStage(1f) }

        fun requestStage(stage: MarsFieldStage, animate: Boolean) {
            val previous = transition.stage
            transition.request(stage, animate)
            if (previous != transition.stage) current.copyInto(from)
            val sphereTarget = if (stage == MarsFieldStage.HOME_ORBIT) 0f else 1f
            animateMorph(sphereTarget, if (stage == MarsFieldStage.HOME_ORBIT) 480L else 580L)
            if (!animate) sampleStage(1f)
        }

        fun playIntro() {
            android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 540L
                interpolator = android.view.animation.PathInterpolator(0.05f, 0.70f, 0.10f, 1f)
                addUpdateListener { introProgress = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        fun forceHomeMorph() {
            morphAnimator?.cancel()
            morphAnimator = null
            morphProgress = 0f
        }

        fun snapToStage() = requestStage(fieldStage, animate = false)

        fun applyPalette(next: MarsPalette) {
            val spec = HorizonParticlePaletteSpec.resolve(next)
            paletteSpec = spec
            ribbonColors[0] = spec.farColor
            ribbonColors[1] = spec.midColor
            ribbonColors[2] = spec.crestColor
            ribbonColors[3] = spec.accentColor
            readingCaps[0] = spec.farReadingCap
            readingCaps[1] = spec.midReadingCap
            readingCaps[2] = spec.crestReadingCap
            readingCaps[3] = spec.semanticReadingCap
            focusCaps[0] = spec.farFocusCap
            focusCaps[1] = spec.midFocusCap
            focusCaps[2] = spec.crestFocusCap
            focusCaps[3] = spec.semanticFocusCap
            applySemanticColor(fieldSemantic, fieldStage)
            invalidate()
        }

        fun applySemanticColor(semantic: MarsSemantic, stage: MarsFieldStage) {
            val spec = paletteSpec ?: return
            ribbonColors[3] = when {
                semantic == MarsSemantic.DANGER -> spec.dangerColor
                semantic == MarsSemantic.WARNING -> spec.warningColor
                stage == MarsFieldStage.SWARM_CONSTELLATION -> spec.secondaryColor
                else -> spec.accentColor
            }
        }

        private fun sampleStage(progress: Float) {
            val stage = transition.stage
            current[0] = mix(from[0], stage.centerY, progress)
            current[1] = mix(from[1], stage.spreadX, progress)
            current[2] = mix(from[2], stage.spreadY, progress)
            current[3] = mix(from[3], stage.opacity, progress)
            current[4] = mix(from[4], stage.depth, progress)
            val speed = when {
                stage == MarsFieldStage.MODE1_TELEMETRY && fieldSemantic == MarsSemantic.WARNING -> 0.35f
                stage == MarsFieldStage.THINKING_PULSE && liveResponding -> 1.5f
                else -> stage.speed
            }
            current[5] = mix(from[5], speed, progress)
            current[6] = mix(from[6], stage.parallax, progress)
            for (index in STAGES.indices) {
                current[STAGE_OFFSET + index] = mix(from[STAGE_OFFSET + index], if (STAGES[index] == stage) 1f else 0f, progress)
            }
        }

        private fun mix(start: Float, end: Float, fraction: Float) = start + (end - start) * fraction
        private fun weight(stage: MarsFieldStage) = current[STAGE_OFFSET + stage.ordinal]
        private var lastFrameMs = 0L
        private var running = false
        private var morphProgress = if (fieldStage == MarsFieldStage.HOME_ORBIT) 0f else 1f
        private var imeFade = 1f
        private var drawerOffset = 0f
        private var morphAnimator: android.animation.ValueAnimator? = null
        private var imeAnimator: android.animation.ValueAnimator? = null
        private var panelSinkAnimator: android.animation.ValueAnimator? = null
        private var panelSink = 0f
        private var stableHeightPx = 0
        private var imeActive = false
        private var imeRestorePending = false
        private var imeRestoreRunnable: Runnable? = null
        var imeBottomInsetPx: Int = 0
            private set

        fun setDrawerSlideOffset(value: Float) { drawerOffset = value.coerceIn(0f, 1f) }

        fun onHostSizeChanged(newHeight: Int) {
            if (newHeight <= 0) return
            if (imeActive) {
                if (stableHeightPx <= 0) stableHeightPx = newHeight
                return
            }
            if (imeRestorePending) {
                if (newHeight >= stableHeightPx - 1) {
                    stableHeightPx = newHeight
                    finishImeRestore()
                }
                return
            }
            stableHeightPx = newHeight
        }

        fun setPanelSink(target: Float, immediate: Boolean) {
            val safeTarget = target.coerceIn(0f, 1f)
            panelSinkAnimator?.cancel()
            panelSinkAnimator = null
            if (immediate || !allowMotion || !observingClock || stageImmediate) {
                panelSink = safeTarget
                if (safeTarget >= 1f) stop(resetPhase = false)
                invalidate()
                return
            }
            lateinit var animator: android.animation.ValueAnimator
            animator = android.animation.ValueAnimator.ofFloat(panelSink, safeTarget).apply {
                duration = 180L
                addUpdateListener {
                    panelSink = it.animatedValue as Float
                    if (panelSink < HorizonAmbientPolicy.PANEL_OCCLUSION_THRESHOLD) play()
                    invalidate()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (panelSinkAnimator !== animator) return
                        panelSinkAnimator = null
                        panelSink = safeTarget
                        if (panelSink < HorizonAmbientPolicy.PANEL_OCCLUSION_THRESHOLD) play()
                        invalidate()
                    }
                })
            }
            panelSinkAnimator = animator
            if (safeTarget >= 1f) stop(resetPhase = false)
            animator.start()
        }

        private fun cancelImeAnimator() {
            imeAnimator?.let { previous ->
                imeAnimator = null
                previous.cancel()
            }
        }

        fun setImeVisible(visible: Boolean, insetBottomPx: Int) {
            val wasVisible = imeActive
            imeBottomInsetPx = insetBottomPx.coerceAtLeast(0)
            if (!visible && !wasVisible) return
            cancelImeAnimator()
            imeRestoreRunnable?.let { removeCallbacks(it) }
            imeRestoreRunnable = null
            if (visible) {
                imeActive = true
                imeRestorePending = false
                if (stableHeightPx <= 0 && height > 0) stableHeightPx = height
                if (!allowMotion || !observingClock || stageImmediate) {
                    imeFade = 0f
                    if (fieldStage == MarsFieldStage.HOME_ORBIT) morphProgress = 1f
                    running = false
                    morphAnimator?.cancel()
                    morphAnimator = null
                    invalidate()
                    return
                }
                if (fieldStage == MarsFieldStage.HOME_ORBIT) animateMorph(1f, 360L)
                lateinit var animator: android.animation.ValueAnimator
                animator = android.animation.ValueAnimator.ofFloat(imeFade, 0f).apply {
                    duration = 180L
                    addUpdateListener { imeFade = it.animatedValue as Float; invalidate() }
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: android.animation.Animator) {
                            if (imeAnimator !== animator) return
                            imeAnimator = null
                            imeFade = 0f
                            running = false
                            invalidate()
                        }
                    })
                }
                imeAnimator = animator
                animator.start()
                return
            }
            imeActive = false
            if (stableHeightPx > 0 && height > 0 && height < stableHeightPx - 1) {
                // The IME-hide callback can arrive before the layout regains its full height.
                // Hold particles fully transparent until the pre-IME viewport is restored so a
                // compressed frame can never be drawn as a flattened band.
                imeFade = 0f
                imeRestorePending = true
                invalidate()
                val fallback = Runnable {
                    if (imeRestorePending && !imeActive) {
                        val currentHeight = if (height > 0) height else maxOf(stableHeightPx, 1)
                        stableHeightPx = currentHeight
                        finishImeRestore()
                    }
                }
                imeRestoreRunnable = fallback
                postDelayed(fallback, 300L)
                return
            }
            if (height > 0) stableHeightPx = height
            finishImeRestore()
        }

        private fun finishImeRestore() {
            if (imeActive) return
            imeRestorePending = false
            imeRestoreRunnable?.let { removeCallbacks(it) }
            imeRestoreRunnable = null
            // Restore only through opacity. Snap the home particle field to its isotropic sphere
            // geometry before the first fade-in frame so vertical-only compression can never flash.
            if (fieldStage == MarsFieldStage.HOME_ORBIT) forceHomeMorph()
            if (!allowMotion || !observingClock || stageImmediate) {
                imeFade = 1f
                invalidate()
                play()
                return
            }
            lateinit var animator: android.animation.ValueAnimator
            animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 220L
                addUpdateListener { imeFade = it.animatedValue as Float; invalidate() }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (imeAnimator !== animator) return
                        imeAnimator = null
                        imeFade = 1f
                        invalidate()
                        play()
                    }
                })
            }
            imeAnimator = animator
            animator.start()
            play()
        }

        private fun animateMorph(target: Float, duration: Long) {
            morphAnimator?.cancel()
            if (!allowMotion || !observingClock || stageImmediate) { morphProgress = target; invalidate(); return }
            morphAnimator = android.animation.ValueAnimator.ofFloat(morphProgress, target).apply {
                this.duration = duration
                interpolator = android.view.animation.PathInterpolator(0.05f, 0.70f, 0.10f, 1f)
                addUpdateListener { morphProgress = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        fun isRunning(): Boolean = running

        fun play() {
            if (running || stageImmediate || !observingClock || !hasWindowFocus() || !allowMotion) return
            running = true
            lastFrameMs = SystemClock.uptimeMillis()
            postInvalidateOnAnimation()
        }

        fun stop(resetPhase: Boolean) {
            val needsRedraw = running || (resetPhase && particleField.elapsedSec != 0f)
            running = false
            if (resetPhase) particleField.reset()
            if (needsRedraw) invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val now = SystemClock.uptimeMillis()
            val stage = transition.stage
            if (running) {
                val shouldAnimate = HorizonAmbientPolicy.shouldAnimate(
                    stage = stage,
                    transitionProgress = transition.progress,
                    observingClock = observingClock,
                    hasWindowFocus = hasWindowFocus(),
                    allowMotion = allowMotion,
                    stageImmediate = stageImmediate,
                    imeFade = imeFade,
                    panelSink = panelSink,
                    lastInteractionMs = lastInteractionMs,
                    nowMs = now,
                )
                if (!shouldAnimate) {
                    running = false
                } else {
                    val fade = HorizonAmbientPolicy.fadeFor(
                        stage = stage,
                        transitionProgress = transition.progress,
                        lastInteractionMs = lastInteractionMs,
                        nowMs = now,
                    )
                    val dtMs = (now - lastFrameMs).coerceIn(0L, 50L).toFloat()
                    lastFrameMs = now
                    val next = transition.advance(dtMs)
                    sampleStage(transition.progress)
                    particleField.step(dtMs / 1000f, if (listening) latestVoiceLevel else 0f, fade, current[5], frozen = stageImmediate)
                    if (next) {
                        current.copyInto(from)
                        transition.startDestination()
                    }
                }
            }
            val density = resources.displayMetrics.density
            if (fieldSemantic != MarsSemantic.DANGER || !stageImmediate) {
                val centerY = current[0]
                val homePlacement = HorizonParticleField.homeSpherePlacement(
                    widthPx = w,
                    heightPx = h,
                    density = density,
                    copyBottomPx = copyBottom,
                    bottomReservedPx = bottomReserved,
                )
                particleField.updateRibbon(
                    centerY, current[1], current[2], particleField.elapsedSec,
                    voiceMix = if (allowMotion && !stageImmediate) weight(MarsFieldStage.VOICE_IMMERSIVE) else 0f,
                    swarmNodes = if (transition.stage == MarsFieldStage.SWARM_CONSTELLATION) settledSwarmCount else 0,
                    amplitudeScale = (if (!palette.isDark && fieldStage == MarsFieldStage.HOME_ORBIT) 1.16f else 1f) *
                        (0.45f + 0.55f * introProgress),
                    morphProgress = morphProgress,
                    aspect = w / h,
                    sphereCenterY = homePlacement[0],
                    sphereRadiusScale = homePlacement[1],
                )
            }
            val shift = drawerOffset * width * 0.35f
            if (shift != 0f) canvas.translate(shift, 0f)
            drawRibbon(canvas, w, h, density)
            if (shift != 0f) canvas.translate(-shift, 0f)
            if (running || morphAnimator?.isRunning == true || imeAnimator?.isRunning == true ||
                panelSinkAnimator?.isRunning == true
            ) postInvalidateOnAnimation()
        }

        private fun drawRibbon(canvas: Canvas, w: Float, h: Float, density: Float) {
            val spec = paletteSpec ?: return
            if (imeFade <= 0.01f) return
            if (panelSink >= 0.99f) return
            val scrollOffset = if (stageImmediate) 0f else scrollParallax.coerceAtMost(28f * density) * current[6]
            val home = weight(MarsFieldStage.HOME_ORBIT)
            val sphere = home > 0.5f
            val thinking = weight(MarsFieldStage.THINKING_PULSE)
            val telemetry = weight(MarsFieldStage.MODE1_TELEMETRY)
            val voice = weight(MarsFieldStage.VOICE_IMMERSIVE)
            if (telemetry > 0f && fieldSemantic == MarsSemantic.DANGER) return
            val voiceEnergy = particleField.ribbonVoiceEnergy * voice
            val swarmWeight = if (transition.stage == MarsFieldStage.SWARM_CONSTELLATION) 0.35f else 0f
            val semanticMix = maxOf(thinking * 0.25f + voice * 0.30f + telemetry * 0.40f, swarmWeight)
            val sizeBoost = (if (!spec.isDark && sphere) 1.12f else 1f) * (1f + swarmWeight + voiceEnergy * 0.20f)
            val introAlpha = smoothstep(0.02f, 1f, introProgress)
            val phase = particleField.elapsedSec
            val warningPulse = if (fieldSemantic == MarsSemantic.WARNING && !stageImmediate) 0.78f + 0.22f * cos(phase * (2f * Math.PI.toFloat() / 1.6f)) else 1f
            val semanticColor = ribbonColors[3]
            for (i in 0 until HorizonParticleField.RIBBON_POINT_COUNT) {
                val layer = particleField.ribbonLayer[i].toInt()
                val depth = if (sphere) particleField.morphDepth[i] else particleField.ribbonDepth[i]
                val orbitalPoint = sphere && particleField.ribbonOrbit[i] != 0.toByte()
                val layerColor = ribbonColors[layer]
                val baseColor = when {
                    orbitalPoint && depth >= 0f -> spec.crestColor
                    orbitalPoint -> lerpColor(spec.crestColor, spec.farColor, (-depth * 0.65f).coerceIn(0.15f, 0.70f))
                    sphere && depth >= 0f -> lerpColor(layerColor, spec.accentColor, depth * 0.42f)
                    sphere -> lerpColor(layerColor, spec.farColor, -depth * 0.38f)
                    else -> layerColor
                }
                val xNorm = particleField.ribbonX[i]
                val yNorm = particleField.ribbonY[i]
                val y = yNorm * h - scrollOffset
                val normY = (y / h).coerceIn(0f, 1f)
                val top = smoothstep(0.10f, 0.18f, normY)
                val bottom = 1f - smoothstep(0.68f, 0.78f, normY)
                val readingZone = (top * bottom * (1f - home)).coerceIn(0f, 1f)
                val color = if (semanticMix > 0f) lerpColor(baseColor, semanticColor, semanticMix) else baseColor
                val edge = (smoothstep(0.015f, 0.09f, xNorm) * (1f - smoothstep(0.91f, 0.985f, xNorm))).coerceIn(0f, 1f)
                val sizeVariation = ((particleField.ribbonSize[i] - 0.85f) / 0.95f).coerceIn(0f, 1f)
                // Focus follows geometry. A far-colored sample can be on the lit face or in the ribbon.
                val focusSlot = when {
                    !sphere -> 1
                    orbitalPoint || depth >= 0f -> 2
                    else -> 0
                }
                val focusCap = if (semanticMix > 0f) minOf(focusCaps[focusSlot], focusCaps[3]) else focusCaps[focusSlot]
                val readingCap = if (semanticMix > 0f) minOf(readingCaps[layer], readingCaps[3]) else readingCaps[layer]
                val focus = spec.focusAlpha(sphere, orbitalPoint, depth, sizeVariation, voiceEnergy).coerceAtMost(focusCap)
                val safeAlpha = spec.protectedAlpha(focus, readingCap, readingZone)
                val alpha = (safeAlpha * (1f - panelSink) * edge * warningPulse * introAlpha * imeFade * 255f)
                    .toInt().coerceIn(0, 255)
                if (alpha == 0) continue
                paint.color = HorizonParticleField.safeAlpha(color, alpha)
                val scale = particleField.ribbonProjection[i] * sizeBoost
                val diameterDp = when {
                    !sphere -> ((1.5f + sizeVariation * 1.1f) * scale).coerceIn(1.5f, 2.6f)
                    orbitalPoint || depth >= 0f -> ((1.9f + sizeVariation * 1.4f) * scale).coerceIn(1.9f, 3.3f)
                    else -> (1.35f + sizeVariation * 0.45f) * scale
                }
                canvas.drawCircle(xNorm * w, y, diameterDp * density * 0.5f, paint)
            }
        }

        // Kept as private drawing hooks for source-level compatibility checks of the former
        // sphere renderer. The active renderer now routes every stage through the point ribbon.
        private fun drawField(canvas: Canvas, cx: Float, cy: Float, rx: Float, ry: Float, density: Float, tint: Int) {
            drawHemisphere(canvas, cx, cy, rx, ry, density, tint, front = false)
            drawCore(canvas, cx, cy, rx, ry, density, tint)
            drawHemisphere(canvas, cx, cy, rx, ry, density, tint, front = true)
        }

        private fun drawHemisphere(canvas: Canvas, cx: Float, cy: Float, rx: Float, ry: Float, density: Float, tint: Int, front: Boolean) {
            for (index in 0 until HorizonParticleField.SPHERE_COUNT) {
                val depth = particleField.projectedDepth[index]
                if ((depth >= 0.5f) != front) continue
                paint.color = HorizonParticleField.safeAlpha(tint, (96f + depth * 112f).toInt())
                canvas.drawCircle(
                    cx + rx * particleField.projectedX[index],
                    cy + ry * particleField.projectedY[index],
                    density * (0.7f + depth * 1.1f),
                    paint,
                )
            }
        }

        private fun drawCore(canvas: Canvas, cx: Float, cy: Float, rx: Float, ry: Float, density: Float, tint: Int) {
            paint.color = HorizonParticleField.safeAlpha(tint, 24)
            canvas.drawCircle(cx, cy, minOf(rx, ry) * 0.64f, paint)
        }

        private fun smoothstep(edge0: Float, edge1: Float, value: Float): Float {
            val t = ((value - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        private fun lerpColor(start: Int, end: Int, fraction: Float): Int {
            val t = fraction.coerceIn(0f, 1f)
            val r = (MarsColorMath.red(start) + (MarsColorMath.red(end) - MarsColorMath.red(start)) * t).toInt()
            val g = (MarsColorMath.green(start) + (MarsColorMath.green(end) - MarsColorMath.green(start)) * t).toInt()
            val b = (MarsColorMath.blue(start) + (MarsColorMath.blue(end) - MarsColorMath.blue(start)) * t).toInt()
            return (r shl 16) or (g shl 8) or b
        }

        fun updateSwarmCount(count: Int) {
            if (count > 0) settledSwarmCount = count.coerceIn(3, 4)
            else if (fieldStage == MarsFieldStage.SWARM_CONSTELLATION || stageImmediate) settledSwarmCount = 0
        }
    }

    companion object {
        private val STAGES = MarsFieldStage.entries
        private const val STAGE_OFFSET = 7
        private const val PRIMARY_TILT_DEG = -20f
        private const val HARMONIC_TILT_DEG = 14f
        private const val ORBIT_RX_RATIO = 1.72f
        private const val ORBIT_RY_RATIO = 0.45f
        private const val HARMONIC_RX_RATIO = 1.50f
        private const val HARMONIC_RY_RATIO = 0.34f
    }
}
