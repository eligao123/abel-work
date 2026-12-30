package org.mobileagent.v2.app.ui.widget

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.StateListAnimator
import android.animation.ValueAnimator
import android.provider.Settings
import android.view.View
import org.mobileagent.v2.app.ui.motion.MarsMotionKit
import org.mobileagent.v2.app.ui.motion.attachSpringPress
import org.mobileagent.v2.app.ui.theme.MarsMotion

internal fun View.motionEnabled() = ValueAnimator.areAnimatorsEnabled() &&
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f

/** Keep text opaque. Small changes settle in place, new groups rise in reading order. */
internal fun View.revealChange(index: Int = 0, compact: Boolean = false) {
    animate().cancel()
    translationY = 0f
    if (!motionEnabled()) return
    val distance = MarsMotion.CARD_ENTER_TRANSLATE_DP * resources.displayMetrics.density
    translationY = if (compact) distance / 3 else distance
    animate().translationY(0f)
        .setStartDelay(index.coerceIn(0, 3) * MarsMotion.COMPOSER_CROSSFADE_MS / 4)
        .setDuration(if (compact) MarsMotion.EDGE_EXPAND_MS else MarsMotion.CARD_ENTER_MS)
        .setInterpolator(MarsMotionKit.primaryDecelInterpolator()).start()
}

internal fun View.pressFeedback() {
    attachSpringPress(MarsMotionKit.PRESS_SCALE_DOWN)
}
