package org.mobileagent.v2.app.ui.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsEstopTokens
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfaceSpec
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.timeline.CardSurface
import org.mobileagent.v2.app.ui.timeline.CardVisualSpec
import org.mobileagent.v2.app.ui.timeline.CornerRadii

/**
 * Card background: rounded surface + 1dp hairline + full-height 3dp start status rail clipped to the card
 * outline (so the rail follows the 14dp corners instead of poking out). RTL-aware via [setLayoutDirection].
 */
class MarsCardDrawable(
    private val density: Float,
    surfaceColor: Int,
    borderColor: Int,
    railColor: Int?,
    private val corners: CornerRadii,
    private val matteSpec: MarsMatteSurfaceSpec? = null,
) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = (matteSpec?.strokeWidthDp ?: MarsDimens.BORDER_WIDTH_DP.toFloat()) * density
    }
    private val bevel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
    }
    private val rail = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()
    private val rect = RectF()
    private var rtl = false
    private var showRail = railColor != null
    private var railAlpha = 1f

    var surfaceColor: Int = surfaceColor
        set(value) { field = value; invalidateSelf() }
    var borderColor: Int = borderColor
        set(value) { field = value; invalidateSelf() }
    var railColor: Int = railColor ?: 0
        set(value) { field = value; showRail = true; invalidateSelf() }

    /** Breathing animation hook (0..1), applied to the rail only so text never pulses. */
    fun setRailAlpha(alpha: Float) {
        railAlpha = alpha.coerceIn(0f, 1f)
        invalidateSelf()
    }

    override fun onLayoutDirectionChanged(layoutDirection: Int): Boolean {
        rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        rebuildPath(bounds)
        return true
    }

    override fun onBoundsChange(bounds: Rect) = rebuildPath(bounds)

    private fun radii(): FloatArray {
        // Path radii order: top-left, top-right, bottom-right, bottom-left (x,y pairs).
        val (tl, tr, br, bl) = if (rtl) {
            listOf(corners.topEnd, corners.topStart, corners.bottomStart, corners.bottomEnd)
        } else {
            listOf(corners.topStart, corners.topEnd, corners.bottomEnd, corners.bottomStart)
        }
        val ordered = intArrayOf(tl, tl, tr, tr, br, br, bl, bl)
        return FloatArray(ordered.size) { ordered[it] * density }
    }

    private fun rebuildPath(bounds: Rect) {
        val inset = stroke.strokeWidth / 2f
        rect.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset)
        path.reset()
        path.addRoundRect(rect, radii(), Path.Direction.CW)
    }

    override fun draw(canvas: Canvas) {
        fill.color = surfaceColor
        canvas.drawPath(path, fill)
        if (showRail) {
            val save = canvas.save()
            canvas.clipPath(path)
            val w = MarsDimens.STATUS_BAR_WIDTH_DP * density
            rail.color = MarsColorMath.withAlpha(railColor, (MarsColorMath.alpha(railColor) * railAlpha).toInt())
            if (rtl) {
                canvas.drawRect(bounds.right - w, bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(), rail)
            } else {
                canvas.drawRect(bounds.left.toFloat(), bounds.top.toFloat(), bounds.left + w, bounds.bottom.toFloat(), rail)
            }
            canvas.restoreToCount(save)
        }
        if (matteSpec != null && matteSpec.topBevelAlpha > 0) {
            val save = canvas.save()
            canvas.clipPath(path)
            bevel.color = MarsColorMath.withAlpha(MarsThemeTokens.SOLID_FILL_TEXT, matteSpec.topBevelAlpha)
            val topRadius = corners.topStart * density
            canvas.drawLine(rect.left + topRadius, rect.top + 0.5f, rect.right - topRadius, rect.top + 0.5f, bevel)
            canvas.restoreToCount(save)
        }
        stroke.color = borderColor
        if (MarsColorMath.alpha(borderColor) > 0) canvas.drawPath(path, stroke)
    }

    override fun getOutline(outline: Outline) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            outline.setPath(path)
        } else {
            outline.setRoundRect(bounds, corners.topStart * density)
        }
    }

    override fun setAlpha(alpha: Int) {
        fill.alpha = alpha
        stroke.alpha = alpha
        bevel.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
        stroke.colorFilter = colorFilter
        bevel.colorFilter = colorFilter
        rail.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Factory turning pure [CardVisualSpec] + [MarsPalette] into drawables. */
object MarsDrawables {

    fun forSpec(context: Context, palette: MarsPalette, spec: CardVisualSpec): MarsCardDrawable {
        val density = context.resources.displayMetrics.density
        val surface = when (spec.surface) {
            CardSurface.SURFACE -> palette.bgSurface
            CardSurface.SURFACE_ALT -> palette.bgSurfaceAlt
            CardSurface.USER_BUBBLE -> palette.bgUserBubble
            CardSurface.TRANSPARENT -> 0
        }
        val rail = if (spec.showStatusBar && spec.semantic != MarsSemantic.NEUTRAL) palette.accent(spec.semantic) else null
        val border = if (spec.showBorder) palette.border else 0
        return MarsCardDrawable(density, surface, border, rail, spec.corners)
    }

    fun chatUserBubble(context: Context, palette: MarsPalette, isRtl: Boolean): GradientDrawable =
        roundedRect(context, MarsFieldChoreographer.chatBubbleColor(palette), palette.borderSubtle, 16).apply {
            val density = context.resources.displayMetrics.density
            val radius = 16f * density
            val tail = 4f * density
            val bottomRight = if (isRtl) radius else tail
            val bottomLeft = if (isRtl) tail else radius
            cornerRadii = floatArrayOf(radius, radius, radius, radius, bottomRight, bottomRight, bottomLeft, bottomLeft)
        }

    fun matteCard(
        context: Context,
        palette: MarsPalette,
        spec: CardVisualSpec,
        reducedMotion: Boolean = false,
        elderCare: Boolean = false,
        thirdPartyOverlay: Boolean = false,
    ): MarsCardDrawable {
        val surface = when (spec.surface) {
            CardSurface.SURFACE -> palette.bgSurface
            CardSurface.SURFACE_ALT -> palette.bgSurfaceAlt
            CardSurface.USER_BUBBLE -> palette.bgUserBubble
            CardSurface.TRANSPARENT -> 0
        }
        val matte = MarsMatteSurfacePolicy.resolve(palette, reducedMotion, elderCare, thirdPartyOverlay)
            .copy(surfaceColor = MarsColorMath.withAlpha(surface, 255))
        val rail = if (spec.showStatusBar && spec.semantic != MarsSemantic.NEUTRAL) palette.accent(spec.semantic) else null
        val border = if (spec.showBorder) matte.borderColor else 0
        return MarsCardDrawable(
            context.resources.displayMetrics.density,
            matte.surfaceColor,
            border,
            rail,
            spec.corners,
            matte,
        )
    }

    fun matteCapsule(context: Context, fill: Int, stroke: Int? = null, strokeWidthDp: Float = 0.85f): GradientDrawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = MarsShape.CAPSULE_RADIUS_DP * density
            setColor(fill)
            if (stroke != null) setStroke((strokeWidthDp * density).toInt().coerceAtLeast(1), stroke)
        }
    }

    fun secondaryInfoBadge(context: Context, palette: MarsPalette): GradientDrawable {
        val fill = MarsColorMath.compositeOver(
            MarsColorMath.withAlpha(palette.accentSecondary, MarsPalette.BADGE_TINT_ALPHA),
            palette.bgSurface,
        )
        return matteCapsule(context, fill, MarsColorMath.withAlpha(palette.accentSecondary, 0x80))
    }

    fun roundedRect(
        context: Context,
        fill: Int,
        stroke: Int? = null,
        radiusDp: Int = MarsShape.CARD_RADIUS_DP,
    ): GradientDrawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(fill)
            if (stroke != null) setStroke((MarsDimens.BORDER_WIDTH_DP * density).toInt().coerceAtLeast(1), stroke)
        }
    }

    fun capsule(context: Context, fill: Int, stroke: Int? = null): GradientDrawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = MarsShape.CAPSULE_RADIUS_DP * density
            setColor(fill)
            if (stroke != null) setStroke((MarsDimens.BORDER_WIDTH_DP * density).toInt().coerceAtLeast(1), stroke)
        }
    }

    /** Low-glare semantic badge: tinted container + accent hairline. Pair with `palette.ink(semantic)` text. */
    fun badge(context: Context, palette: MarsPalette, semantic: MarsSemantic): GradientDrawable =
        capsule(context, palette.badgeContainer(semantic), MarsColorMath.withAlpha(palette.accent(semantic), 0x80))

    fun estopCapsule(context: Context, palette: MarsPalette): GradientDrawable =
        capsule(context, MarsEstopTokens.fill(palette))

    fun statusCapsule(context: Context, palette: MarsPalette): GradientDrawable =
        capsule(context, palette.bgSurfaceAlt, palette.borderSubtle)

    fun composer(context: Context, palette: MarsPalette): GradientDrawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = MarsShape.COMPOSER_RADIUS_DP * density
            setColor(palette.bgSurface)
            setStroke((0.85f * density).toInt().coerceAtLeast(1), palette.border)
        }
    }
}

class MarsAtmosphericRingDrawable(
    private val density: Float,
    fillColor: Int,
    restingBorderColor: Int,
    gradientColors: List<Int>,
    private val cornerRadiusDp: Float = MarsShape.COMPOSER_RADIUS_DP.toFloat(),
    private val strokeWidthDp: Float = 0.85f,
    private val activeStrokeWidthDp: Float = 1.6f,
) : Drawable() {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rect = RectF()
    private var fill = fillColor
    private var restingBorder = restingBorderColor
    private var gradient = gradientColors.toList()
    private var active = false
    private var glowAlpha = 1f
    private var activeShader: LinearGradient? = null

    fun setPalette(fill: Int, restingBorder: Int, gradient: List<Int>) {
        this.fill = fill
        this.restingBorder = restingBorder
        this.gradient = gradient.toList()
        rebuildShader()
        invalidateSelf()
    }

    fun setActive(active: Boolean) {
        this.active = active
        invalidateSelf()
    }

    fun setGlowAlpha(alpha: Float) {
        glowAlpha = alpha.coerceIn(0f, 1f)
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) {
        val inset = activeStrokeWidthDp * density / 2f
        rect.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset)
        rebuildShader()
    }

    private fun rebuildShader() {
        activeShader = if (rect.width() > 0f && gradient.size >= 2) {
            LinearGradient(
                rect.left, rect.top, rect.right, rect.top, gradient.toIntArray(), null, Shader.TileMode.CLAMP,
            )
        } else {
            null
        }
    }

    override fun draw(canvas: Canvas) {
        val radius = cornerRadiusDp * density
        fillPaint.color = MarsColorMath.withAlpha(fill, 255)
        canvas.drawRoundRect(rect, radius, radius, fillPaint)

        borderPaint.color = restingBorder
        borderPaint.strokeWidth = strokeWidthDp * density
        canvas.drawRoundRect(rect, radius, radius, borderPaint)
        if (active) {
            activePaint.strokeWidth = activeStrokeWidthDp * density
            activePaint.alpha = (glowAlpha * 255f).toInt()
            if (activeShader != null) {
                activePaint.shader = activeShader
            } else {
                activePaint.shader = null
                activePaint.color = gradient.firstOrNull() ?: restingBorder
            }
            canvas.drawRoundRect(rect, radius, radius, activePaint)
            activePaint.shader = null
        }
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        borderPaint.alpha = alpha
        activePaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        borderPaint.colorFilter = colorFilter
        activePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
