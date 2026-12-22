package org.mobileagent.v2.app.ui.widget

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import java.time.LocalTime

class HorizonDaypartTest {
    @Test fun skyChangesAtLocalBoundariesIncludingMidnight() {
        val boundaries = listOf(
            "00:00" to HorizonDaypart.NIGHT,
            "04:59" to HorizonDaypart.NIGHT,
            "05:00" to HorizonDaypart.DAWN,
            "08:59" to HorizonDaypart.DAWN,
            "09:00" to HorizonDaypart.DAY,
            "16:59" to HorizonDaypart.DAY,
            "17:00" to HorizonDaypart.DUSK,
            "19:59" to HorizonDaypart.DUSK,
            "20:00" to HorizonDaypart.NIGHT,
            "23:59" to HorizonDaypart.NIGHT,
        )
        boundaries.forEach { (clock, expected) ->
            assertEquals(expected, HorizonTime.at(LocalTime.parse(clock)).daypart, clock)
        }
    }

    @Test fun greetingUpdatesEvenIfSkyStaysTheSame() {
        val morning = HorizonTime.at(LocalTime.of(10, 59))
        val midday = HorizonTime.at(LocalTime.of(11, 0))
        val afternoon = HorizonTime.at(LocalTime.of(14, 0))
        assertEquals(morning.daypart, midday.daypart)
        assertEquals(midday.daypart, afternoon.daypart)
        assertEquals("早上好。", morning.greeting)
        assertEquals("中午好。", midday.greeting)
        assertEquals("下午好。", afternoon.greeting)
        assertEquals("晚上好。", HorizonTime.at(LocalTime.of(18, 0)).greeting)
    }

    @Test fun homeAndVoiceGreetingsAreReadableInAllFourLooksAndBothThemes() {
        val themes = listOf(MarsThemeTokens.EYE_CARE_LIGHT, MarsThemeTokens.EYE_CARE_DARK,
            MarsThemeTokens.EYE_CARE_DARK_WARM)
        for (theme in themes) {
            for (part in HorizonDaypart.entries) {
                for (voice in listOf(false, true)) {
                    val style = part.style(theme, voice)
                    assertTrue(MarsColorMath.contrastRatio(style.ink, style.sky) >= 4.5)
                    assertEquals(255, MarsColorMath.alpha(style.sky))
                }
            }
        }
    }

    @Test fun dayAndNightShareUnifiedObservatoryDesignWithThemeAlignedBackdrop() {
        val day = MarsThemeTokens.EYE_CARE_LIGHT
        val night = MarsThemeTokens.EYE_CARE_DARK
        for (part in HorizonDaypart.entries) {
            val voiceOrbit = part.style(day, listening = true)
            assertTrue(voiceOrbit.orbit)
            assertTrue(voiceOrbit.darkBackdrop)
            assertEquals(night.textPrimary, voiceOrbit.ink)

            val darkOrbit = part.style(night, listening = false)
            assertTrue(darkOrbit.orbit)
            assertTrue(darkOrbit.darkBackdrop)
            assertEquals(night.textPrimary, darkOrbit.ink)

            val lightObservatory = part.style(day, listening = false)
            assertTrue(lightObservatory.orbit)
            assertFalse(lightObservatory.darkBackdrop)
            assertEquals(day.textPrimary, lightObservatory.ink)
        }
        assertEquals(
            4,
            HorizonDaypart.entries.map { it.style(day, listening = false).sunHalo }.distinct().size,
        )
    }

    @Test fun opticalRecipesDifferentiateAllDaypartsWithoutPureBlackOrWhite() {
        for (theme in listOf(MarsThemeTokens.EYE_CARE_LIGHT, MarsThemeTokens.EYE_CARE_DARK)) {
            val styles = HorizonDaypart.entries.map { it.style(theme, listening = false) }
            assertEquals(
                4,
                styles.map { listOf(it.saturation, it.warmth, it.zenithWash, it.sunHalo) }.distinct().size,
            )
            for (style in styles) {
                for (color in listOf(style.sky, style.ink, style.tint, style.zenithWash, style.sunHalo)) {
                    val rgb = color and 0xFFFFFF
                    if (MarsColorMath.alpha(color) > 0) {
                        assertNotEquals(0x000000, rgb)
                        assertNotEquals(0xFFFFFF, rgb)
                    }
                }
            }
        }
    }

    @Test fun chromePolicyKeepsHomeCohesiveAndCouplesVoiceOnly() {
        val light = MarsThemeTokens.EYE_CARE_LIGHT
        val dark = MarsThemeTokens.EYE_CARE_DARK

        // Light theme at any daypart keeps cohesive light top & bottom (no half-black split).
        for (part in HorizonDaypart.entries) {
            val home = HorizonChromePolicy.resolveChrome(light, homeVisible = true, daypart = part, voiceActive = false, elderCare = false)
            assertEquals(light, home.topPalette)
            assertEquals(light, home.bottomPalette)
        }

        // Voice orbit on home couples both top and bottom to dark sky.
        val voiceHome = HorizonChromePolicy.resolveChrome(light, homeVisible = true, daypart = HorizonDaypart.DAY, voiceActive = true, elderCare = false)
        assertEquals(dark, voiceHome.topPalette)
        assertEquals(dark, voiceHome.bottomPalette)

        // Leaving home restores base light theme immediately.
        val inChat = HorizonChromePolicy.resolveChrome(light, homeVisible = false, daypart = HorizonDaypart.NIGHT, voiceActive = true, elderCare = false)
        assertEquals(light, inChat.topPalette)
        assertEquals(light, inChat.bottomPalette)

        // Elder care never flips chrome automatically.
        val care = HorizonChromePolicy.resolveChrome(light, homeVisible = true, daypart = HorizonDaypart.NIGHT, voiceActive = true, elderCare = true)
        assertEquals(light, care.topPalette)
        assertEquals(light, care.bottomPalette)
    }

    @Test fun orbitPlacementCentersSymmetricallyAndDegradesGracefully() {
        val density = 3f
        for (widthDp in listOf(412, 320, 260, 220)) {
            for (heightDp in listOf(520, 340, 200, 140)) {
                for (copyDp in listOf(88, 150)) {
                    for (cramped in listOf(false, true)) {
                        for (listening in listOf(false, true)) {
                            val bottomReservedDp = if (listening) copyDp else 28
                            val p = HorizonChromePolicy.orbitPlacement(
                                widthPx = widthDp * density,
                                heightPx = heightDp * density,
                                copyBottomPx = (if (listening) 0 else copyDp) * density,
                                bottomReservedPx = bottomReservedDp * density,
                                listening = listening,
                                density = density,
                                imeOrCramped = cramped,
                            )
                            if (p.visible) {
                                assertEquals(0.50f, p.centerXFraction, 1e-4f)
                                assertTrue(p.radiusPx > 0f)
                                assertTrue(p.centerY - p.radiusPx >= 0f, "top clip $widthDp x $heightDp")
                                assertTrue(
                                    p.centerY + p.radiusPx <= (heightDp - bottomReservedDp) * density + 1f,
                                    "bottom clip $widthDp x $heightDp",
                                )
                            } else {
                                assertEquals(OrbitLayoutTier.HIDDEN, p.tier)
                            }
                        }
                    }
                }
            }
        }
        val roomy = HorizonChromePolicy.orbitPlacement(412f * density, 420f * density, 96f * density, 28f * density, false, density, false)
        assertEquals(OrbitLayoutTier.FULL, roomy.tier)
        assertEquals(0.50f, roomy.centerXFraction, 1e-4f)
        val compact = HorizonChromePolicy.orbitPlacement(412f * density, 220f * density, 96f * density, 28f * density, false, density, true)
        assertEquals(OrbitLayoutTier.COMPACT, compact.tier)
        assertTrue(compact.radiusPx < roomy.radiusPx)
        val hidden = HorizonChromePolicy.orbitPlacement(412f * density, 140f * density, 96f * density, 28f * density, false, density, true)
        assertEquals(OrbitLayoutTier.HIDDEN, hidden.tier)
        assertFalse(hidden.visible)
    }
}
