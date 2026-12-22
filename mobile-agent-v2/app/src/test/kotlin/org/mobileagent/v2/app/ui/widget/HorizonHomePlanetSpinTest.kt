package org.mobileagent.v2.app.ui.widget

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

class HorizonHomePlanetSpinTest {

    @Test
    fun homeOrbitAtRestMatchesMorphSphereBaselineAndResetRestoresDepth() {
        val field = HorizonParticleField()
        field.updateRibbon(
            centerY = HorizonParticleField.SPHERE_CENTER_Y,
            spreadX = 1f,
            spreadY = 1f,
            timeSec = 0f,
            morphProgress = 0f,
            aspect = 1f,
            sphereCenterY = HorizonParticleField.SPHERE_CENTER_Y,
            sphereRadiusScale = 1f,
        )
        val radius = HorizonParticleField.SPHERE_RADIUS_RATIO
        var spherePoints = 0
        var orbitPoints = 0
        for (i in 0 until HorizonParticleField.RIBBON_POINT_COUNT) {
            val expectedX = (HorizonParticleField.SPHERE_CENTER_X + field.morphSphereX[i] * radius)
                .coerceIn(0.015f, 0.985f)
            val expectedY = (HorizonParticleField.SPHERE_CENTER_Y + field.morphSphereY[i] * radius)
                .coerceIn(0.02f, 0.98f)
            assertEquals(expectedX, field.ribbonX[i], 1e-6f, "rest ribbonX[$i]")
            assertEquals(expectedY, field.ribbonY[i], 1e-6f, "rest ribbonY[$i]")
            assertEquals(field.morphSphereZ[i], field.morphDepth[i], 0f, "rest morphDepth[$i]")
            if (field.ribbonOrbit[i] != 0.toByte()) orbitPoints++ else spherePoints++
        }
        assertTrue(spherePoints > 0 && orbitPoints > 0)

        field.applyTouchImpulse(0.5f, 0.5f, vxNorm = 0.3f, vyNorm = 0f)
        repeat(60) { field.step(1f / 60f, voiceLevel = 0f, idleFade = 1f) }
        assertTrue(field.currentRotation > 0f)
        assertTrue(field.touchSpinVelocity > 0f)
        field.reset()
        assertEquals(0f, field.currentRotation, 0f)
        assertEquals(0f, field.touchSpinVelocity, 0f)
        assertTrue(field.morphSphereZ.contentEquals(field.morphDepth))
    }

    @Test
    fun homeOrbitContinuouslySpinsSphereAndOuterRingWithLiveDepth() {
        val field = HorizonParticleField()
        field.updateRibbon(
            centerY = HorizonParticleField.SPHERE_CENTER_Y,
            spreadX = 1f,
            spreadY = 1f,
            timeSec = 0f,
            morphProgress = 0f,
            aspect = 1f,
            sphereCenterY = HorizonParticleField.SPHERE_CENTER_Y,
            sphereRadiusScale = 1f,
        )
        val baseX = field.ribbonX.copyOf()
        val baseY = field.ribbonY.copyOf()
        val baseDepth = field.morphDepth.copyOf()
        repeat(180) { field.step(1f / 60f, voiceLevel = 0f, idleFade = 1f) }
        field.updateRibbon(
            centerY = HorizonParticleField.SPHERE_CENTER_Y,
            spreadX = 1f,
            spreadY = 1f,
            timeSec = field.elapsedSec,
            morphProgress = 0f,
            aspect = 1f,
            sphereCenterY = HorizonParticleField.SPHERE_CENTER_Y,
            sphereRadiusScale = 1f,
        )
        var sphereXChanged = 0
        var sphereYChanged = 0
        var sphereDepthChanged = 0
        var orbitXChanged = 0
        var orbitYChanged = 0
        var orbitDepthChanged = 0
        for (i in 0 until HorizonParticleField.RIBBON_POINT_COUNT) {
            assertTrue(field.ribbonX[i].isFinite() && field.ribbonX[i] in 0.015f..0.985f, "ribbonX[$i]")
            assertTrue(field.ribbonY[i].isFinite() && field.ribbonY[i] in 0.02f..0.98f, "ribbonY[$i]")
            assertTrue(field.morphDepth[i].isFinite() && abs(field.morphDepth[i]) <= 1.2f, "depth[$i]")
            val xMoved = abs(field.ribbonX[i] - baseX[i]) > 1e-4f
            val yMoved = abs(field.ribbonY[i] - baseY[i]) > 1e-4f
            val depthMoved = abs(field.morphDepth[i] - baseDepth[i]) > 1e-4f
            if (field.ribbonOrbit[i] != 0.toByte()) {
                if (xMoved) orbitXChanged++
                if (yMoved) orbitYChanged++
                if (depthMoved) orbitDepthChanged++
            } else {
                if (xMoved) sphereXChanged++
                if (yMoved) sphereYChanged++
                if (depthMoved) sphereDepthChanged++
            }
        }
        assertTrue(sphereXChanged > 0 && sphereYChanged > 0 && sphereDepthChanged > 0)
        assertTrue(orbitXChanged > 0 && orbitYChanged > 0 && orbitDepthChanged > 0)
    }

    @Test
    fun horizontalTouchImpulseAddsSpinThatDecaysBackToSteadyRotation() {
        val control = HorizonParticleField()
        val touched = HorizonParticleField()
        assertEquals(0f, touched.touchSpinVelocity, 0f)
        touched.applyTouchImpulse(0.5f, 0.5f, vxNorm = 0.25f, vyNorm = 0f)
        assertTrue(touched.touchSpinVelocity > 0.5f)
        repeat(120) {
            control.step(1f / 60f, voiceLevel = 0f, idleFade = 1f)
            touched.step(1f / 60f, voiceLevel = 0f, idleFade = 1f)
        }
        assertTrue(touched.currentRotation > control.currentRotation + 0.15f)
        assertTrue(touched.touchSpinVelocity > 0f)

        repeat(360) { touched.step(1f / 60f, voiceLevel = 0f, idleFade = 1f) }
        assertEquals(0f, touched.touchSpinVelocity, 1e-4f)
        val before = touched.currentRotation
        repeat(60) { touched.step(1f / 60f, voiceLevel = 0f, idleFade = 1f) }
        val delta = angularDelta(before, touched.currentRotation)
        assertEquals(HorizonParticleField.DEFAULT_SPIN_RAD_PER_SEC, delta, 0.02f)
    }

    @Test
    fun homeOrbitStaysResidentWhileForegroundAndHardStopsWhenOccludedOrDisabled() {
        assertTrue(animateHome(nowMs = 25_000L))
        assertTrue(animateHome(nowMs = 90_000L))
        assertEquals(
            1f,
            HorizonAmbientPolicy.fadeFor(
                stage = MarsFieldStage.HOME_ORBIT,
                transitionProgress = 1f,
                lastInteractionMs = 0L,
                nowMs = 90_000L,
            ),
            0f,
        )
        assertFalse(animateHome(nowMs = 1_000L, observingClock = false))
        assertFalse(animateHome(nowMs = 1_000L, hasWindowFocus = false))
        assertFalse(animateHome(nowMs = 1_000L, allowMotion = false))
        assertFalse(animateHome(nowMs = 1_000L, stageImmediate = true))
        assertFalse(animateHome(nowMs = 1_000L, imeFade = 0.01f))
        assertTrue(animateHome(nowMs = 1_000L, imeFade = 0.02f))
        assertFalse(animateHome(nowMs = 1_000L, panelSink = 0.99f))
        assertTrue(animateHome(nowMs = 1_000L, panelSink = 0.98f))

        assertTrue(animate(stage = MarsFieldStage.CHAT_AMBIENT, nowMs = 11_999L))
        assertFalse(animate(stage = MarsFieldStage.CHAT_AMBIENT, nowMs = 12_000L))
        assertTrue(animate(stage = MarsFieldStage.CHAT_AMBIENT, transitionProgress = 0.5f, nowMs = 60_000L))
        assertTrue(animate(stage = MarsFieldStage.THINKING_PULSE, nowMs = 60_000L))
        assertEquals(
            1f,
            HorizonAmbientPolicy.fadeFor(
                stage = MarsFieldStage.THINKING_PULSE,
                transitionProgress = 1f,
                lastInteractionMs = 0L,
                nowMs = 60_000L,
            ),
            0f,
        )
    }

    private fun animateHome(
        nowMs: Long,
        observingClock: Boolean = true,
        hasWindowFocus: Boolean = true,
        allowMotion: Boolean = true,
        stageImmediate: Boolean = false,
        imeFade: Float = 1f,
        panelSink: Float = 0f,
    ): Boolean = animate(
        stage = MarsFieldStage.HOME_ORBIT,
        nowMs = nowMs,
        observingClock = observingClock,
        hasWindowFocus = hasWindowFocus,
        allowMotion = allowMotion,
        stageImmediate = stageImmediate,
        imeFade = imeFade,
        panelSink = panelSink,
    )

    private fun animate(
        stage: MarsFieldStage,
        nowMs: Long,
        transitionProgress: Float = 1f,
        observingClock: Boolean = true,
        hasWindowFocus: Boolean = true,
        allowMotion: Boolean = true,
        stageImmediate: Boolean = false,
        imeFade: Float = 1f,
        panelSink: Float = 0f,
    ): Boolean = HorizonAmbientPolicy.shouldAnimate(
        stage = stage,
        transitionProgress = transitionProgress,
        observingClock = observingClock,
        hasWindowFocus = hasWindowFocus,
        allowMotion = allowMotion,
        stageImmediate = stageImmediate,
        imeFade = imeFade,
        panelSink = panelSink,
        lastInteractionMs = 0L,
        nowMs = nowMs,
    )

    private fun angularDelta(from: Float, to: Float): Float {
        val twoPi = (Math.PI * 2.0).toFloat()
        var delta = (to - from) % twoPi
        if (delta < 0f) delta += twoPi
        return delta
    }
}
