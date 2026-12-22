package org.mobileagent.v2.app.ui

/**
 * Pure-Kotlin decision model for palette changes over long-lived timeline views.
 *
 * The policy is intentionally free of Android imports so the slot-reuse, reduce-motion and
 * generation-superseding rules can be exercised by plain JVM tests. Views only need to follow the
 * emitted [ThemeBindingPlan]: same theme keys are a no-op, existing slots are rebound in place,
 * extra tail slots are hidden for reuse instead of clearing the whole container, and older
 * crossfade callbacks are rejected once a newer generation has been applied.
 */
enum class ThemeApplyDecision { NO_OP, REBIND_IN_PLACE }

/** Whether the request only swaps colors or also changes the underlying timeline structure. */
enum class ThemeChangeScope { NONE, APPEARANCE_ONLY, STRUCTURE_CHANGED }

/** Per-slot instruction for a mounted or pooled timeline row. */
enum class ThemeSlotAction { REBIND_IN_PLACE, ALLOCATE, HIDE_EXCESS }

data class ThemeBindingPlan(
    val decision: ThemeApplyDecision,
    val generation: Int,
    val scope: ThemeChangeScope,
    val slotActions: List<ThemeSlotAction>,
    val animate: Boolean,
    val durationMillis: Long,
    val initialAlpha: Float,
    val finalAlpha: Float,
) {
    val reboundSlotCount: Int
        get() = slotActions.count { it == ThemeSlotAction.REBIND_IN_PLACE }

    val allocatedSlotCount: Int
        get() = slotActions.count { it == ThemeSlotAction.ALLOCATE }

    val hiddenExcessSlotCount: Int
        get() = slotActions.count { it == ThemeSlotAction.HIDE_EXCESS }
}

data class ThemeTransitionState(
    val generation: Int,
    val active: Boolean,
    val alpha: Float,
)

data class ThemeTransitionFrame(
    val accepted: Boolean,
    val generation: Int,
    val alpha: Float,
    val settled: Boolean,
)

class ThemeCrossfadePolicy(
    private val defaultDurationMillis: Long = DEFAULT_DURATION_MILLIS,
) {
    var themeGeneration: Int = 0
        private set

    var activeThemeKey: String? = null
        private set

    var currentAlpha: Float = OPAQUE_ALPHA
        private set

    var isTransitioning: Boolean = false
        private set

    private var activeStructureKey: String? = null
    private var transitionGeneration: Int = 0

    /**
     * Decide how an incoming palette should be applied to [existingSlotCount] mounted/pooled views
     * for [itemCount] visible items. Repeating the active theme key is always [ThemeApplyDecision.NO_OP].
     */
    fun applyTheme(
        themeKey: String,
        itemCount: Int,
        existingSlotCount: Int,
        structureKey: String? = null,
        reduceMotion: Boolean = false,
        durationMillis: Long = defaultDurationMillis,
    ): ThemeBindingPlan {
        if (activeThemeKey == themeKey) {
            return ThemeBindingPlan(
                decision = ThemeApplyDecision.NO_OP,
                generation = themeGeneration,
                scope = ThemeChangeScope.NONE,
                slotActions = emptyList(),
                animate = false,
                durationMillis = 0L,
                initialAlpha = currentAlpha,
                finalAlpha = OPAQUE_ALPHA,
            )
        }
        val scope = if (activeStructureKey != null && structureKey != null && structureKey != activeStructureKey) {
            ThemeChangeScope.STRUCTURE_CHANGED
        } else {
            ThemeChangeScope.APPEARANCE_ONLY
        }
        themeGeneration += 1
        activeThemeKey = themeKey
        activeStructureKey = structureKey ?: activeStructureKey

        val visible = itemCount.coerceAtLeast(0)
        val existing = existingSlotCount.coerceAtLeast(0)
        val actions = ArrayList<ThemeSlotAction>(maxOf(visible, existing))
        for (index in 0 until visible) {
            actions += if (index < existing) ThemeSlotAction.REBIND_IN_PLACE else ThemeSlotAction.ALLOCATE
        }
        for (index in visible until existing) {
            actions += ThemeSlotAction.HIDE_EXCESS
        }

        val animate = !reduceMotion && durationMillis > 0L
        transitionGeneration = themeGeneration
        isTransitioning = animate
        currentAlpha = if (animate) START_ALPHA else OPAQUE_ALPHA
        return ThemeBindingPlan(
            decision = ThemeApplyDecision.REBIND_IN_PLACE,
            generation = themeGeneration,
            scope = scope,
            slotActions = actions,
            animate = animate,
            durationMillis = if (animate) durationMillis else 0L,
            initialAlpha = currentAlpha,
            finalAlpha = OPAQUE_ALPHA,
        )
    }

    /** Starts (or immediately settles) the transition for [generation]. */
    fun beginTransition(
        generation: Int = themeGeneration,
        reduceMotion: Boolean = false,
        durationMillis: Long = defaultDurationMillis,
    ): ThemeTransitionState {
        if (generation != themeGeneration) {
            return ThemeTransitionState(themeGeneration, isTransitioning, currentAlpha)
        }
        transitionGeneration = generation
        if (reduceMotion || durationMillis <= 0L) {
            currentAlpha = OPAQUE_ALPHA
            isTransitioning = false
            return ThemeTransitionState(generation, active = false, alpha = OPAQUE_ALPHA)
        }
        currentAlpha = START_ALPHA
        isTransitioning = true
        return ThemeTransitionState(generation, active = true, alpha = currentAlpha)
    }

    /**
     * Reports progress for [generation]. Frames from superseded generations are ignored so an old
     * animator cannot overwrite the new palette or leave a half-transparent alpha behind.
     */
    fun transitionFrame(generation: Int, fraction: Float): ThemeTransitionFrame {
        if (generation != themeGeneration || generation != transitionGeneration) {
            return ThemeTransitionFrame(
                accepted = false,
                generation = themeGeneration,
                alpha = currentAlpha,
                settled = !isTransitioning,
            )
        }
        val clamped = fraction.coerceIn(0f, 1f)
        currentAlpha = START_ALPHA + (OPAQUE_ALPHA - START_ALPHA) * clamped
        val settled = clamped >= 1f
        if (settled) {
            currentAlpha = OPAQUE_ALPHA
            isTransitioning = false
        }
        return ThemeTransitionFrame(
            accepted = true,
            generation = generation,
            alpha = currentAlpha,
            settled = settled,
        )
    }

    /** Completes a current transition at opaque alpha; stale completions are rejected. */
    fun completeTransition(generation: Int): ThemeTransitionFrame {
        if (generation != themeGeneration || generation != transitionGeneration) {
            return ThemeTransitionFrame(
                accepted = false,
                generation = themeGeneration,
                alpha = currentAlpha,
                settled = !isTransitioning,
            )
        }
        currentAlpha = OPAQUE_ALPHA
        isTransitioning = false
        return ThemeTransitionFrame(
            accepted = true,
            generation = generation,
            alpha = OPAQUE_ALPHA,
            settled = true,
        )
    }

    /** Forces the opaque resting state, e.g. when an animation is cancelled by the host. */
    fun settle(): Float {
        currentAlpha = OPAQUE_ALPHA
        isTransitioning = false
        return currentAlpha
    }

    companion object {
        const val DEFAULT_DURATION_MILLIS = 180L
        const val START_ALPHA = 0.88f
        const val OPAQUE_ALPHA = 1f
    }
}
