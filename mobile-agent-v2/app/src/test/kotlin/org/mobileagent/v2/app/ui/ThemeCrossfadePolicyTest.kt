package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ThemeCrossfadePolicyTest {
    @Test
    fun sameThemeKeyProducesNoOp() {
        val policy = ThemeCrossfadePolicy()
        val first = policy.applyTheme("dark", itemCount = 4, existingSlotCount = 4, reduceMotion = true)
        assertEquals(ThemeApplyDecision.REBIND_IN_PLACE, first.decision)
        val generation = policy.themeGeneration

        val repeat = policy.applyTheme("dark", itemCount = 4, existingSlotCount = 4, reduceMotion = true)

        assertEquals(ThemeApplyDecision.NO_OP, repeat.decision)
        assertEquals(ThemeChangeScope.NONE, repeat.scope)
        assertEquals(generation, repeat.generation)
        assertEquals(generation, policy.themeGeneration)
        assertTrue(repeat.slotActions.isEmpty())
        assertFalse(repeat.animate)
    }

    @Test
    fun themeChangeIncrementsGenerationAndRebindsExistingViews() {
        val policy = ThemeCrossfadePolicy()
        val first = policy.applyTheme("dark", itemCount = 3, existingSlotCount = 3, reduceMotion = true)
        val second = policy.applyTheme("light", itemCount = 3, existingSlotCount = 3, reduceMotion = true)

        assertEquals(second.generation, first.generation + 1)
        assertEquals(2, policy.themeGeneration)
        assertEquals(ThemeApplyDecision.REBIND_IN_PLACE, second.decision)
        assertEquals(ThemeChangeScope.APPEARANCE_ONLY, second.scope)
        assertEquals(3, second.slotActions.size)
        assertEquals(3, second.reboundSlotCount)
        assertEquals(0, second.allocatedSlotCount)
        assertEquals(0, second.hiddenExcessSlotCount)
        assertTrue(second.slotActions.all { it == ThemeSlotAction.REBIND_IN_PLACE })
    }

    @Test
    fun shrinkingItemCountHidesExcessViewsWithoutRemovingAll() {
        val policy = ThemeCrossfadePolicy()
        policy.applyTheme("dark", itemCount = 5, existingSlotCount = 5, reduceMotion = true)

        val plan = policy.applyTheme("light", itemCount = 3, existingSlotCount = 5, reduceMotion = true)

        assertEquals(5, plan.slotActions.size)
        assertEquals(3, plan.reboundSlotCount)
        assertEquals(0, plan.allocatedSlotCount)
        assertEquals(2, plan.hiddenExcessSlotCount)
        assertEquals(
            listOf(
                ThemeSlotAction.REBIND_IN_PLACE,
                ThemeSlotAction.REBIND_IN_PLACE,
                ThemeSlotAction.REBIND_IN_PLACE,
                ThemeSlotAction.HIDE_EXCESS,
                ThemeSlotAction.HIDE_EXCESS,
            ),
            plan.slotActions,
        )
    }

    @Test
    fun growingItemCountReusesExistingAndAllocatesOnlyDelta() {
        val policy = ThemeCrossfadePolicy()
        policy.applyTheme("dark", itemCount = 2, existingSlotCount = 2, reduceMotion = true)

        val plan = policy.applyTheme("light", itemCount = 5, existingSlotCount = 2, reduceMotion = true)

        assertEquals(5, plan.slotActions.size)
        assertEquals(2, plan.reboundSlotCount)
        assertEquals(3, plan.allocatedSlotCount)
        assertEquals(0, plan.hiddenExcessSlotCount)
        assertEquals(
            listOf(
                ThemeSlotAction.REBIND_IN_PLACE,
                ThemeSlotAction.REBIND_IN_PLACE,
                ThemeSlotAction.ALLOCATE,
                ThemeSlotAction.ALLOCATE,
                ThemeSlotAction.ALLOCATE,
            ),
            plan.slotActions,
        )
    }

    @Test
    fun reducedMotionOrZeroDurationResolvesImmediately() {
        val reduced = ThemeCrossfadePolicy()
        val reducedPlan = reduced.applyTheme(
            "light",
            itemCount = 2,
            existingSlotCount = 2,
            reduceMotion = true,
            durationMillis = 320L,
        )
        assertFalse(reducedPlan.animate)
        assertEquals(1f, reducedPlan.initialAlpha)
        assertEquals(1f, reducedPlan.finalAlpha)
        assertEquals(1f, reducedPlan.finalAlpha)
        val reducedState = reduced.beginTransition(reducedPlan.generation, reduceMotion = true, durationMillis = 320L)
        assertFalse(reducedState.active)
        assertEquals(1f, reducedState.alpha)
        assertEquals(1f, reduced.currentAlpha)
        assertFalse(reduced.isTransitioning)

        val zero = ThemeCrossfadePolicy()
        val zeroPlan = zero.applyTheme(
            "dark",
            itemCount = 2,
            existingSlotCount = 2,
            reduceMotion = false,
            durationMillis = 0L,
        )
        assertFalse(zeroPlan.animate)
        assertEquals(1f, zeroPlan.initialAlpha)
        assertEquals(1f, zeroPlan.finalAlpha)
        val zeroState = zero.beginTransition(zeroPlan.generation, reduceMotion = false, durationMillis = 0L)
        assertFalse(zeroState.active)
        assertEquals(1f, zeroState.alpha)
        assertEquals(1f, zero.currentAlpha)
    }

    @Test
    fun rapidThemeSwitchSupersedesStaleTransition() {
        val policy = ThemeCrossfadePolicy()
        val firstPlan = policy.applyTheme("dark", itemCount = 3, existingSlotCount = 3, durationMillis = 200L)
        assertTrue(firstPlan.animate)
        assertTrue(policy.beginTransition(firstPlan.generation, durationMillis = 200L).active)
        val firstFrame = policy.transitionFrame(firstPlan.generation, 0.4f)
        assertTrue(firstFrame.accepted)
        assertTrue(firstFrame.alpha < 1f)

        val secondPlan = policy.applyTheme("light", itemCount = 3, existingSlotCount = 3, durationMillis = 200L)
        assertEquals(firstPlan.generation + 1, secondPlan.generation)
        assertTrue(secondPlan.animate)

        val staleFrame = policy.transitionFrame(firstPlan.generation, 0.9f)
        assertFalse(staleFrame.accepted)
        assertEquals(secondPlan.generation, staleFrame.generation)

        val secondFrame = policy.transitionFrame(secondPlan.generation, 0.5f)
        assertTrue(secondFrame.accepted)
        assertEquals(secondPlan.generation, secondFrame.generation)

        val settled = policy.completeTransition(secondPlan.generation)
        assertTrue(settled.accepted)
        assertTrue(settled.settled)
        assertEquals(1f, settled.alpha)
        assertEquals(1f, policy.currentAlpha)
        assertFalse(policy.isTransitioning)

        val staleComplete = policy.completeTransition(firstPlan.generation)
        assertFalse(staleComplete.accepted)
        assertEquals(1f, policy.currentAlpha)
        assertEquals(secondPlan.generation, policy.themeGeneration)
    }
}
