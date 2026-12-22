package org.mobileagent.v2.app.ui.widget

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import kotlin.math.abs

class HorizonParticleFieldTest {

    @Test
    fun morphSphereHasDeterministic640PointFibonacciLayoutAndStagger() {
        val first = HorizonParticleField()
        val second = HorizonParticleField()
        assertEquals(640, first.morphSphereX.size)
        assertTrue(first.morphSphereX.contentEquals(second.morphSphereX))
        assertTrue(first.morphSphereY.contentEquals(second.morphSphereY))
        assertTrue(first.morphDelay.contentEquals(second.morphDelay))
        assertTrue(first.morphDelay.min() >= 0f)
        assertTrue(first.morphDelay.max() <= 0.22f)
    }

    @Test
    fun sphereToRibbonMorphMovesContinuouslyBetweenEndpoints() {
        val field = HorizonParticleField()
        field.updateRibbon(0.5f, 1f, 1f, 0f, morphProgress = 0f)
        val sphereX = field.ribbonX.copyOf()
        val sphereY = field.ribbonY.copyOf()
        field.updateRibbon(0.84f, 1.65f, 0.62f, 0.2f, morphProgress = 0.5f)
        val middleX = field.ribbonX.copyOf()
        field.updateRibbon(0.84f, 1.65f, 0.62f, 0.2f, morphProgress = 1f)
        assertTrue(!sphereX.contentEquals(field.ribbonX))
        assertTrue(!sphereY.contentEquals(field.ribbonY))
        for (index in middleX.indices) {
            assertTrue(middleX[index] >= minOf(sphereX[index], field.ribbonX[index]) - 0.1f)
            assertTrue(middleX[index] <= maxOf(sphereX[index], field.ribbonX[index]) + 0.1f)
        }
    }

    @Test
    fun fibonacciProjectionHasDepthAndRemainsStableAcrossFrameRates() {
        val at60Hz = HorizonParticleField()
        val at120Hz = HorizonParticleField()
        val startingX = at60Hz.projectedX.copyOf()
        val startingDepth = at60Hz.projectedDepth.copyOf()
        assertTrue(startingDepth.min() < 0.05f)
        assertTrue(startingDepth.max() > 0.95f)
        repeat(60) { at60Hz.step(1f / 60f, 0f) }
        repeat(120) { at120Hz.step(1f / 120f, 0f) }
        assertTrue(!startingX.contentEquals(at60Hz.projectedX))
        for (index in 0 until HorizonParticleField.SPHERE_COUNT) {
            assertEquals(at60Hz.projectedX[index], at120Hz.projectedX[index], 1e-4f)
            assertEquals(at60Hz.projectedY[index], at120Hz.projectedY[index], 1e-4f)
            assertEquals(at60Hz.projectedDepth[index], at120Hz.projectedDepth[index], 1e-4f)
        }
        at60Hz.reset()
        assertTrue(startingX.contentEquals(at60Hz.projectedX))
        assertTrue(startingDepth.contentEquals(at60Hz.projectedDepth))
    }

    @Test
    fun paletteColorsNeverContainPureBlackOrPureWhite() {
        val palettes = listOf(
            MarsThemeTokens.EYE_CARE_LIGHT,
            MarsThemeTokens.EYE_CARE_DARK,
            MarsThemeTokens.EYE_CARE_DARK_WARM,
        )
        for (palette in palettes) {
            for (orbit in listOf(false, true)) {
                val colors = HorizonParticleField.resolvePaletteColors(palette, orbit)
                assertEquals(4, colors.size)
                assertTrue(colors.all { it == palette.textPrimary || it == palette.textSecondary || it == palette.textHint })
                for (color in colors) {
                    val rgb = color and 0xFFFFFF
                    assertNotEquals(0x000000, rgb)
                    assertNotEquals(0xFFFFFF, rgb)
                }
            }
        }
    }

    @Test
    fun particlePaletteUsesThemeSlotsAndKeepsEveryAchievableReadingCapSafe() {
        val palettes = listOf(
            MarsThemeTokens.EYE_CARE_LIGHT,
            MarsThemeTokens.EYE_CARE_DARK,
            MarsThemeTokens.EYE_CARE_DARK_WARM,
        )
        val specs = palettes.map(HorizonParticlePaletteSpec::resolve)
        for (palette in palettes) {
            val spec = HorizonParticlePaletteSpec.resolve(palette)
            val colors = listOf(
                spec.farColor, spec.midColor, spec.crestColor, spec.accentColor,
                spec.secondaryColor, spec.warningColor, spec.dangerColor,
            )
            assertEquals(
                listOf(
                    if (palette.isDark) 0xFF40403D.toInt() else 0xFFBDBDB8.toInt(),
                    if (palette.isDark) 0xFF6B6B66.toInt() else 0xFF91918C.toInt(),
                    if (palette.isDark) 0xFFF2F2EF.toInt() else 0xFF161615.toInt(),
                    if (palette.isDark) 0xFFD1D1CC.toInt() else 0xFF3A3A38.toInt(),
                    if (palette.isDark) 0xFF9E9E98.toInt() else 0xFF63635F.toInt(),
                    if (palette.isDark) 0xFFD1D1CC.toInt() else 0xFF3A3A38.toInt(),
                    if (palette.isDark) 0xFFF2F2EF.toInt() else 0xFF161615.toInt(),
                ),
                colors,
            )
            for (color in colors) {
                val r = (color shr 16) and 0xFF
                val g = (color shr 8) and 0xFF
                val b = color and 0xFF
                assertTrue(maxOf(r, g, b) - minOf(r, g, b) <= 8, "particle colour must stay in the neutral monochrome ramp")
                assertTrue(r > 0 && r < 0xFF)
            }
            assertTrue(colors.all { (it and 0xFFFFFF) != 0x000000 && (it and 0xFFFFFF) != 0xFFFFFF })
            assertTrue(!spec.useAdditiveBlend)

            val readingCaps = listOf(
                spec.farReadingCap, spec.midReadingCap, spec.crestReadingCap,
                spec.semanticReadingCap, spec.semanticReadingCap,
                spec.semanticReadingCap, spec.semanticReadingCap,
            )
            val baseline = MarsColorMath.contrastRatio(palette.textPrimary, palette.bgCanvas)
            for ((color, cap) in colors.zip(readingCaps)) {
                // If a future palette drops below the requested baseline, no particle alpha
                // can repair the text/canvas contrast, so resolve() must fail closed at zero.
                if (baseline < 12.0) {
                    assertEquals(0f, cap, 0f, "infeasible baseline ${palette.textPrimary.toUInt().toString(16)}")
                    continue
                }
                val foreground = MarsColorMath.withAlpha(color, (cap * 255f).toInt())
                val once = MarsColorMath.compositeOver(foreground, palette.bgCanvas)
                val twice = MarsColorMath.compositeOver(foreground, once)
                assertTrue(MarsColorMath.contrastRatio(palette.textPrimary, once) >= 12.0)
                assertTrue(MarsColorMath.contrastRatio(palette.textPrimary, twice) >= 12.0)
            }
        }
        val dark = specs[1]
        val warm = specs[2]
        assertTrue(warm.farReadingCap < dark.farReadingCap)
        assertTrue(warm.midReadingCap < dark.midReadingCap)
        assertTrue(warm.crestReadingCap < dark.crestReadingCap)
        assertTrue(warm.semanticReadingCap < dark.semanticReadingCap)
    }

    @Test
    fun particleBudgetsRespectVisualCeilingsAndDoubleLayerContrast() {
        val limits = listOf(
            MarsThemeTokens.EYE_CARE_LIGHT to listOf(0.36f, 0.10f, 0.09f, 0.10f, 0.40f),
            MarsThemeTokens.EYE_CARE_DARK to listOf(0.38f, 0.09f, 0.07f, 0.09f, 0.45f),
            MarsThemeTokens.EYE_CARE_DARK_WARM to listOf(0.14f, 0.04f, 0.035f, 0.04f, 0.40f),
        )
        for ((palette, reading) in limits) {
            val spec = HorizonParticlePaletteSpec.resolve(palette)
            val darkCaps = listOf(0.42f, 0.88f, 0.96f, 0.96f)
            val lightCaps = listOf(0.40f, 0.85f, 0.95f, 0.95f)
            val expectedFocusCaps = if (palette.isDark) darkCaps else lightCaps
            val actualFocusCaps = listOf(spec.farFocusCap, spec.midFocusCap, spec.crestFocusCap, spec.semanticFocusCap)
            assertEquals(expectedFocusCaps, actualFocusCaps)
            assertEquals(reading.last(), spec.readingZoneFade)
            val readingCaps = listOf(spec.farReadingCap, spec.midReadingCap, spec.crestReadingCap, spec.semanticReadingCap)
            val groups = listOf(
                listOf(spec.farColor), listOf(spec.midColor), listOf(spec.crestColor),
                listOf(spec.accentColor, spec.secondaryColor, spec.warningColor, spec.dangerColor),
            )
            for ((index, colors) in groups.withIndex()) {
                fun safe(contrast: Double) = colors.minOf {
                    HorizonParticlePaletteSpec.maxSafeAlpha(it, palette.bgCanvas, palette.textPrimary, contrast)
                }
                assertEquals(minOf(reading[index], safe(12.0)), readingCaps[index])
                assertTrue(actualFocusCaps[index] > readingCaps[index] && readingCaps[index] > 0f)
                // Bright focus caps are for unlabelled space. Keep the two-layer text safety
                // check for every slot at the solver's text-safe limit and in the rendered reading band.
                val textLimit = minOf(actualFocusCaps[index], safe(4.5))
                val readingAlpha = spec.protectedAlpha(actualFocusCaps[index], readingCaps[index], 1f)
                assertTrue(readingAlpha > 0f && readingAlpha <= textLimit)
                for (color in colors) {
                    for ((cap, minimum) in listOf(textLimit to 4.5, readingAlpha to 12.0)) {
                        val foreground = MarsColorMath.withAlpha(color, (cap * 255f).toInt())
                        var background = palette.bgCanvas
                        repeat(2) {
                            background = MarsColorMath.compositeOver(foreground, background)
                            assertTrue(MarsColorMath.contrastRatio(palette.textPrimary, background) >= minimum)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun particleFocusAlphaStaysInsideSphereAndRibbonTargetsAndReadingProtectionTapers() {
        for (palette in listOf(
            MarsThemeTokens.EYE_CARE_DARK,
            MarsThemeTokens.EYE_CARE_DARK_WARM,
            MarsThemeTokens.EYE_CARE_LIGHT,
        )) {
            val spec = HorizonParticlePaletteSpec.resolve(palette)
            val orbit = spec.focusAlpha(sphere = true, orbit = true, depth = 0f, size = 1f, voice = 0f)
            val lit = spec.focusAlpha(sphere = true, orbit = false, depth = 1f, size = 1f, voice = 0f)
            val shadow = spec.focusAlpha(sphere = true, orbit = false, depth = -1f, size = 0f, voice = 0f)
            val ribbonBack = spec.focusAlpha(sphere = false, orbit = false, depth = -1f, size = 0f, voice = 0f)
            val ribbonFront = spec.focusAlpha(sphere = false, orbit = false, depth = 1f, size = 1f, voice = 1f)
            assertTrue(orbit in 0.82f..0.98f)
            assertTrue(lit in 0.72f..0.95f)
            assertTrue(shadow in 0.22f..0.38f)
            assertTrue(ribbonBack in 0.55f..0.85f)
            assertTrue(ribbonFront in 0.55f..0.85f)
            assertTrue(spec.protectedAlpha(ribbonFront, 0.1f, 1f) <= 0.1f)
            assertTrue(spec.protectedAlpha(ribbonFront, 0.1f, 0f) == ribbonFront)
            assertTrue(spec.protectedAlpha(ribbonFront, 0.1f, 0.5f) in 0.11f..0.84f)
            for (step in 0..100) {
                val t = step / 100f
                fun drawn(alpha: Float, cap: Float) = (minOf(alpha, cap) * 255f).toInt() / 255f
                assertTrue(drawn(spec.focusAlpha(true, true, 0f, t, 0f), spec.crestFocusCap) in 0.82f..0.98f)
                assertTrue(drawn(spec.focusAlpha(true, false, t, t, 0f), spec.crestFocusCap) in 0.72f..0.95f)
                if (t > 0f) assertTrue(drawn(spec.focusAlpha(true, false, -t, t, 0f), spec.farFocusCap) in 0.22f..0.38f)
                assertTrue(drawn(spec.focusAlpha(false, false, 2f * t - 1f, t, 0f), spec.midFocusCap) in 0.55f..0.85f)
            }
        }
    }

    @Test
    fun warmNightReadingCapsStayPositiveAndPreserveTwelveToOneContrastAcrossTwoLayers() {
        val palette = MarsThemeTokens.EYE_CARE_DARK_WARM
        val spec = HorizonParticlePaletteSpec.resolve(palette, minReadingContrast = 12.0, overlapLayers = 2)
        val slots = listOf(
            spec.farColor to spec.farReadingCap,
            spec.midColor to spec.midReadingCap,
            spec.crestColor to spec.crestReadingCap,
            spec.accentColor to spec.semanticReadingCap,
            spec.secondaryColor to spec.semanticReadingCap,
            spec.warningColor to spec.semanticReadingCap,
            spec.dangerColor to spec.semanticReadingCap,
        )
        assertTrue(listOf(spec.farReadingCap, spec.midReadingCap, spec.crestReadingCap, spec.semanticReadingCap).all { it > 0f })
        for ((color, cap) in slots) {
            val foreground = MarsColorMath.withAlpha(color, (cap * 255f).toInt())
            var background = palette.bgCanvas
            repeat(2) {
                background = MarsColorMath.compositeOver(foreground, background)
                assertTrue(MarsColorMath.contrastRatio(palette.textPrimary, background) >= 12.0)
            }
        }
    }

    @Test
    fun ribbonParticleSizesFollowTheirDepthBands() {
        val field = HorizonParticleField()
        for (index in field.ribbonSize.indices) {
            when (field.ribbonLayer[index].toInt()) {
                0 -> assertTrue(field.ribbonSize[index] in 0.85f..1.10f)
                1 -> assertTrue(field.ribbonSize[index] in 1.10f..1.40f)
                else -> assertTrue(field.ribbonSize[index] in 1.40f..1.80f)
            }
        }
    }

    @Test
    fun homeSphereAndTiltedRingStayIsotropicAcrossWideAndTallViewports() {
        // Includes the requested screen viewports and the actual content-canvas
        // proportions where the horizon view is laid out.
        val viewports = listOf(
            1800f to 2200f,
            720f to 1280f,
            1800f to 1484f,
            720f to 669f,
        )
        val ringRatios = mutableListOf<Pair<Float, Float>>()
        for ((width, height) in viewports) {
            val field = HorizonParticleField()
            field.updateRibbon(0.58f, 1f, 1f, 0f, morphProgress = 0f, aspect = width / height)
            var sphereMinX = Float.MAX_VALUE
            var sphereMaxX = -Float.MAX_VALUE
            var sphereMinY = Float.MAX_VALUE
            var sphereMaxY = -Float.MAX_VALUE
            var ringMinX = Float.MAX_VALUE
            var ringMaxX = -Float.MAX_VALUE
            var ringMinY = Float.MAX_VALUE
            var ringMaxY = -Float.MAX_VALUE
            for (index in 0 until HorizonParticleField.RIBBON_POINT_COUNT) {
                val px = field.ribbonX[index] * width
                val py = field.ribbonY[index] * height
                if (field.ribbonOrbit[index] == 0.toByte()) {
                    sphereMinX = minOf(sphereMinX, px)
                    sphereMaxX = maxOf(sphereMaxX, px)
                    sphereMinY = minOf(sphereMinY, py)
                    sphereMaxY = maxOf(sphereMaxY, py)
                } else {
                    ringMinX = minOf(ringMinX, px)
                    ringMaxX = maxOf(ringMaxX, px)
                    ringMinY = minOf(ringMinY, py)
                    ringMaxY = maxOf(ringMaxY, py)
                }
            }
            val sphereWidth = sphereMaxX - sphereMinX
            val sphereHeight = sphereMaxY - sphereMinY
            val sphereRatio = sphereWidth / sphereHeight
            assertEquals(1f, sphereRatio, 0.04f, "sphere ${width}x${height} ratio=$sphereRatio")
            // Entire visible home particle cloud now follows the tilted 1.54x ring envelope,
            // which stays consistent on every viewport while remaining clearly wider than the sphere.
            val visualRatio = (maxOf(sphereMaxX, ringMaxX) - minOf(sphereMinX, ringMinX)) /
                (maxOf(sphereMaxY, ringMaxY) - minOf(sphereMinY, ringMinY))
            assertEquals(1.483f, visualRatio, 0.025f, "home cloud ${width}x${height} ratio=$visualRatio")
            // The tilted outer ring remains a proportionally scaled wide ellipse and is clearly visible.
            val ringWidth = ringMaxX - ringMinX
            val ringHeight = ringMaxY - ringMinY
            assertTrue(ringWidth > ringHeight)
            assertEquals(1.925f, ringWidth / ringHeight, 0.03f)
            val ringToSphere = ringWidth / sphereWidth
            assertTrue(ringToSphere in 1.48f..1.55f, "ring width / sphere width ${width}x${height}=$ringToSphere")
            assertEquals(1.487f, ringToSphere, 0.02f, "ring envelope ${width}x${height}")
            ringRatios += ringToSphere to (ringHeight / sphereHeight)
            val minSide = minOf(width, height)
            assertEquals(0.53f, sphereWidth / minSide, 0.02f)
            if (width < height) {
                val ringMinNormX = ringMinX / width
                val ringMaxNormX = ringMaxX / width
                assertTrue(ringMinNormX in 0.10f..0.90f, "ring left xNorm ${width}x${height}=$ringMinNormX")
                assertTrue(ringMaxNormX in 0.10f..0.90f, "ring right xNorm ${width}x${height}=$ringMaxNormX")
                assertTrue(ringMinNormX >= 0.09f && ringMaxNormX <= 0.91f)
            }
        }
        for (ratio in ringRatios.drop(1)) {
            assertEquals(ringRatios[0].first, ratio.first, 0.05f)
            assertEquals(ringRatios[0].second, ratio.second, 0.05f)
        }
    }

    @Test
    fun homeSpherePlacementShrinksAndMovesBelowGreetingCopyWithTwelveDpClearance() {
        val density = 2f
        val width = 720f
        val height = 669f
        val copyBottom = 187f
        val bottomReserved = 136f
        val placement = HorizonParticleField.homeSpherePlacement(
            widthPx = width,
            heightPx = height,
            density = density,
            copyBottomPx = copyBottom,
            bottomReservedPx = bottomReserved,
        )
        val centerY = placement[0]
        val scale = placement[1]
        assertTrue(scale < 1f)
        val radiusPx = HorizonParticleField.SPHERE_RADIUS_RATIO * minOf(width, height) * scale
        val sphereTop = centerY * height - radiusPx
        assertTrue(sphereTop - copyBottom >= 12f * density - 0.01f,
            "top gap=${(sphereTop - copyBottom) / density}dp")
        val sphereBottom = centerY * height + radiusPx
        assertTrue(sphereBottom <= height - bottomReserved)
        val field = HorizonParticleField()
        field.updateRibbon(0.58f, 1f, 1f, 0f, morphProgress = 0f, aspect = width / height,
            sphereCenterY = centerY, sphereRadiusScale = scale)
        var minX = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (index in 0 until HorizonParticleField.RIBBON_POINT_COUNT) {
            if (field.ribbonOrbit[index] != 0.toByte()) continue
            val px = field.ribbonX[index] * width
            val py = field.ribbonY[index] * height
            minX = minOf(minX, px); maxX = maxOf(maxX, px)
            minY = minOf(minY, py); maxY = maxOf(maxY, py)
        }
        assertEquals(1f, (maxX - minX) / (maxY - minY), 0.04f)
    }

    @Test
    fun ribbonMorphStillSpreadsAcrossFullCanvasWidthOnEveryAspect() {
        val square = HorizonParticleField()
        val tall = HorizonParticleField()
        square.updateRibbon(0.84f, 1.65f, 0.62f, 0.2f, morphProgress = 1f, aspect = 1f)
        tall.updateRibbon(0.84f, 1.65f, 0.62f, 0.2f, morphProgress = 1f, aspect = 720f / 1280f)
        for (index in 0 until HorizonParticleField.RIBBON_POINT_COUNT) {
            assertEquals(square.ribbonX[index], tall.ribbonX[index], 1e-5f)
            assertEquals(square.ribbonY[index], tall.ribbonY[index], 1e-5f)
        }
    }

    @Test
    fun homeOrbitUsesAStableTwelveToFifteenPercentOrbitalParticleBand() {
        val field = HorizonParticleField()
        val orbitalPoints = field.ribbonOrbit.count { it != 0.toByte() }
        val ratio = orbitalPoints.toFloat() / HorizonParticleField.RIBBON_POINT_COUNT
        assertTrue(ratio in 0.12f..0.15f)
        assertEquals(HorizonParticleField.RIBBON_POINT_COUNT, field.ribbonOrbit.size)
    }

    @Test
    fun steppingIsFrameRateIndependentBetween60HzAnd120Hz() {
        val field60 = HorizonParticleField()
        val field120 = HorizonParticleField()
        repeat(60) { field60.step(1f / 60f, voiceLevel = 0f, idleFade = 1f) }
        repeat(120) { field120.step(1f / 120f, voiceLevel = 0f, idleFade = 1f) }

        assertEquals(field60.elapsedSec, field120.elapsedSec, 1e-3f)
        assertEquals(field60.phobosAngle, field120.phobosAngle, 1e-3f)
        assertEquals(field60.deimosAngle, field120.deimosAngle, 1e-3f)
        assertTrue(field60.deimosAngle != HorizonParticleField.DEFAULT_DEIMOS_ANGLE)
        for (i in 0 until HorizonParticleField.ORBIT_COUNT) {
            assertEquals(field60.orbitAngles[i], field120.orbitAngles[i], 1e-3f)
        }
        for (i in 0 until HorizonParticleField.MOTE_COUNT) {
            assertEquals(field60.moteX[i], field120.moteX[i], 1e-3f)
            assertEquals(field60.moteY[i], field120.moteY[i], 1e-3f)
        }
    }

    @Test
    fun ribbonCloudIsDeterministicLayeredAndFrameRateIndependent() {
        val first = HorizonParticleField()
        val second = HorizonParticleField()
        assertEquals(640, first.ribbonX.size)
        assertTrue(first.ribbonX.contentEquals(second.ribbonX))
        assertTrue(first.ribbonY.contentEquals(second.ribbonY))
        assertEquals(352, first.ribbonLayer.count { it.toInt() == 0 })
        assertEquals(224, first.ribbonLayer.count { it.toInt() == 1 })
        assertEquals(64, first.ribbonLayer.count { it.toInt() == 2 })
        repeat(60) { first.step(1f / 60f, 0.65f) }
        repeat(120) { second.step(1f / 120f, 0.65f) }
        assertEquals(first.ribbonVoiceEnergy, second.ribbonVoiceEnergy, 1e-4f)
        assertEquals(first.ribbonVoiceTrail, second.ribbonVoiceTrail, 1e-3f)
        first.updateRibbon(0.6f, 1f, 1f, first.elapsedSec, voiceMix = 1f)
        second.updateRibbon(0.6f, 1f, 1f, second.elapsedSec, voiceMix = 1f)
        for (index in first.ribbonX.indices) {
            assertEquals(first.ribbonX[index], second.ribbonX[index], 1e-4f)
            assertEquals(first.ribbonY[index], second.ribbonY[index], 1e-4f)
        }
    }

    @Test
    fun ribbonVoiceUsesGateFastAttackSlowReleaseAndFrozenStepKeepsCoordinates() {
        val field = HorizonParticleField()
        repeat(60) { field.step(1f / 60f, 0.02f) }
        assertEquals(0f, field.ribbonVoiceEnergy, 1e-6f)
        field.step(0.045f, 0.9f)
        val attack = field.ribbonVoiceEnergy
        assertTrue(attack > 0.45f && attack < 0.75f)
        field.updateRibbon(0.6f, 1f, 1f, field.elapsedSec, voiceMix = 1f)
        val x = field.ribbonX.copyOf()
        val y = field.ribbonY.copyOf()
        field.step(0.05f, 0f, 1f, 1f, frozen = true)
        assertTrue(x.contentEquals(field.ribbonX))
        assertTrue(y.contentEquals(field.ribbonY))
        repeat(10) { field.step(0.05f, 0f) }
        assertTrue(field.ribbonVoiceEnergy < attack)
        assertTrue(field.ribbonVoiceTrail > field.ribbonVoiceEnergy)
    }

    @Test
    fun touchImpulseRaisesRippleAndDampsSmoothly() {
        val field = HorizonParticleField()
        assertEquals(0f, field.rippleStrength)
        field.applyTouchImpulse(0.4f, 0.6f, vxNorm = 0.25f, vyNorm = -0.15f)
        assertEquals(1f, field.rippleStrength)
        val initialGlow = field.glowIntensityMultiplier()
        assertTrue(initialGlow > 1f)

        repeat(45) { field.step(1f / 60f, voiceLevel = 0f, idleFade = 1f) }
        assertTrue(field.rippleStrength < 0.2f)
        assertTrue(field.rippleRadiusNorm > 0.2f)
        repeat(90) { field.step(1f / 60f, voiceLevel = 0f, idleFade = 1f) }
        assertEquals(0f, field.rippleStrength, 1e-3f)
    }

    @Test
    fun voiceEnergyBoostsOrbitalSpeedAndDecaysWhenSilent() {
        val calm = HorizonParticleField()
        val voiced = HorizonParticleField()
        repeat(30) {
            calm.step(1f / 60f, voiceLevel = 0f, idleFade = 1f)
            voiced.step(1f / 60f, voiceLevel = 0.85f, idleFade = 1f)
        }
        assertTrue(voiced.smoothedVoiceEnergy > 0.7f)
        assertTrue(voiced.phobosAngle > calm.phobosAngle)
        assertTrue(voiced.ringRadiusMultiplier() > 1.04f)
        assertTrue(voiced.glowIntensityMultiplier() > calm.glowIntensityMultiplier())

        repeat(90) { voiced.step(1f / 60f, voiceLevel = 0f, idleFade = 1f) }
        assertTrue(voiced.smoothedVoiceEnergy < 0.02f)
    }

    @Test
    fun idleFadeZeroFreezesParticleMotionForSleep() {
        val field = HorizonParticleField()
        field.step(0.2f, voiceLevel = 0f, idleFade = 1f)
        val frozenPhobos = field.phobosAngle
        val frozenMoteY = field.moteY[0]
        val frozenElapsed = field.elapsedSec

        repeat(30) { field.step(1f / 60f, voiceLevel = 0f, idleFade = 0f) }
        assertEquals(frozenPhobos, field.phobosAngle)
        assertEquals(frozenMoteY, field.moteY[0])
        assertEquals(frozenElapsed, field.elapsedSec)
        assertEquals(0f, HorizonParticleField.idleFadeForRemainingMs(0L))
        assertEquals(1f, HorizonParticleField.idleFadeForRemainingMs(2_000L))
        assertTrue(abs(HorizonParticleField.idleFadeForRemainingMs(750L) - 0.5f) < 0.05f)
    }
}
