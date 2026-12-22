package org.mobileagent.v2.app.ui.widget

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.StateListAnimator
import android.animation.ValueAnimator
import android.provider.Settings
import android.view.View
import android.view.animation.PathInterpolator
import org.mobileagent.v2.app.ui.theme.MarsEasing
import org.mobileagent.v2.app.ui.theme.MarsMotion

internal fun View.motionEnabled() = ValueAnimator.areAnimatorsEnabled() &&
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f

/** Keep text opaque. Small changes settle in place, new groups rise in reading order. */
internal fun View.revealChange(index: Int = 0, compact: Boolean = false) {
    animate().cancel()
    translationY = 0f
    if (!motionEnabled()) return
    val easing = MarsEasing.EMPHASIZED_DECELERATE
    val distance = MarsMotion.CARD_ENTER_TRANSLATE_DP * resources.displayMetrics.density
    translationY = if (compact) distance / 3 else distance
    animate().translationY(0f)
        .setStartDelay(index.coerceIn(0, 3) * MarsMotion.COMPOSER_CROSSFADE_MS / 4)
        .setDuration(if (compact) MarsMotion.EDGE_EXPAND_MS else MarsMotion.CARD_ENTER_MS)
        .setInterpolator(PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2)).start()
}

internal fun View.pressFeedback() {
    stateListAnimator = null
    scaleX = 1f
    scaleY = 1f
    if (!motionEnabled()) return
    fun scale(to: Float) = ObjectAnimator.ofPropertyValuesHolder(
        this, PropertyValuesHolder.ofFloat(View.SCALE_X, to), PropertyValuesHolder.ofFloat(View.SCALE_Y, to),
    ).setDuration(MarsMotion.COMPOSER_CROSSFADE_MS)
    stateListAnimator = StateListAnimator().apply {
        addState(intArrayOf(android.R.attr.state_pressed, android.R.attr.state_enabled), scale(0.97f))
        addState(intArrayOf(), scale(1f))
    }
}
