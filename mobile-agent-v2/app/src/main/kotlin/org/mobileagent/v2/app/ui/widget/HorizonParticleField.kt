package org.mobileagent.v2.app.ui.widget

import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsPalette
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tanh
import kotlin.math.pow

/**
 * Pure-Kotlin, zero-allocation 120Hz particle simulation for Mars Horizon.
 *
 * Drives:
 * - Dark/Voice Orbit mode: 32 elliptical dust-ring particles, 26 twinkling parallax stars,
 *   and a Phobos satellite with a 4-sample trailing wake.
 * - Light Canyon mode: 28 multi-layer floating Martian dust motes with gentle wind sway.
 * - Frame-rate-independent stepping (`dtSec`), voice RMS energy envelope, and decaying touch ripples.
 */
internal class HorizonParticleField {
    // Uniform Fibonacci sphere in model space. The same points persist through all stages.
    private val sphereX = FloatArray(SPHERE_COUNT)
    private val sphereY = FloatArray(SPHERE_COUNT)
    private val sphereZ = FloatArray(SPHERE_COUNT)
    /** 640-point deterministic surface used for sphere-to-ribbon morphs. */
    internal val morphSphereX = FloatArray(RIBBON_POINT_COUNT)
    internal val morphSphereY = FloatArray(RIBBON_POINT_COUNT)
    internal val morphSphereZ = FloatArray(RIBBON_POINT_COUNT)
    /** Live rotated Z depth for the home sphere and outer ring; mirrors morphSphereZ at rest. */
    internal val morphDepth = FloatArray(RIBBON_POINT_COUNT)
    private val morphBaseY = FloatArray(RIBBON_POINT_COUNT)
    private val morphBaseZ = FloatArray(RIBBON_POINT_COUNT)
    private val orbitBaseCos = FloatArray(RIBBON_POINT_COUNT)
    private val orbitBaseSin = FloatArray(RIBBON_POINT_COUNT)
    private val orbitBaseRadius = FloatArray(RIBBON_POINT_COUNT)
    internal val morphDelay = FloatArray(RIBBON_POINT_COUNT)
    val projectedX = FloatArray(SPHERE_COUNT)
    val projectedY = FloatArray(SPHERE_COUNT)
    val projectedDepth = FloatArray(SPHERE_COUNT)
    private var rotation = 0f
    internal val currentRotation: Float get() = rotation
    internal var touchSpinVelocity: Float = 0f
        private set

    // Orbit dust-ring particles
    val orbitAngles = FloatArray(ORBIT_COUNT)
    val orbitRadialOffsets = FloatArray(ORBIT_COUNT)
    val orbitAngularSpeeds = FloatArray(ORBIT_COUNT)
    val orbitSizesDp = FloatArray(ORBIT_COUNT)
    val orbitColorIndices = IntArray(ORBIT_COUNT)

    // Parallax ambient stars
    val starX = FloatArray(STAR_COUNT)
    val starY = FloatArray(STAR_COUNT)
    val starSizesDp = FloatArray(STAR_COUNT)
    val starPhases = FloatArray(STAR_COUNT)
    val starTwinkleSpeeds = FloatArray(STAR_COUNT)
    val starColorIndices = IntArray(STAR_COUNT)

    // Daylight canyon floating dust motes (3 depth layers)
    val moteX = FloatArray(MOTE_COUNT)
    val moteY = FloatArray(MOTE_COUNT)
    val moteVy = FloatArray(MOTE_COUNT)
    val moteSwayAmp = FloatArray(MOTE_COUNT)
    val moteSwayFreq = FloatArray(MOTE_COUNT)
    val motePhases = FloatArray(MOTE_COUNT)
    val moteSizesDp = FloatArray(MOTE_COUNT)
    val moteLayers = IntArray(MOTE_COUNT)
    val moteColorIndices = IntArray(MOTE_COUNT)

    // Deterministic 20x32 ribbon cloud. Rows are budgeted 11/7/2 for far/mid/crest.
    val ribbonBaseX = FloatArray(RIBBON_POINT_COUNT)
    val ribbonBaseY = FloatArray(RIBBON_POINT_COUNT)
    val ribbonPhase = FloatArray(RIBBON_POINT_COUNT)
    val ribbonDepth = FloatArray(RIBBON_POINT_COUNT)
    val ribbonProjection = FloatArray(RIBBON_POINT_COUNT)
    val ribbonX = FloatArray(RIBBON_POINT_COUNT)
    val ribbonY = FloatArray(RIBBON_POINT_COUNT)
    val ribbonSize = FloatArray(RIBBON_POINT_COUNT)
    val ribbonLayer = ByteArray(RIBBON_POINT_COUNT)
    /** About one seventh of the points trace a tilted outer orbit in the home sphere state. */
    val ribbonOrbit = ByteArray(RIBBON_POINT_COUNT)

    // Phobos & Deimos satellites + 4-sample Phobos wake
    var phobosAngle: Float = DEFAULT_PHOBOS_ANGLE
        private set
    var deimosAngle: Float = DEFAULT_DEIMOS_ANGLE
        private set
    val phobosTrailAngles = FloatArray(PHOBOS_TRAIL_COUNT)

    // Dynamic physics envelopes (zero heap churn)
    var smoothedVoiceEnergy: Float = 0f
        private set
    var ribbonVoiceEnergy: Float = 0f
        private set
    var ribbonVoiceTrail: Float = 0f
        private set
    var rippleX: Float = 0.5f
        private set
    var rippleY: Float = 0.5f
        private set
    var rippleRadiusNorm: Float = 0f
        private set
    var rippleStrength: Float = 0f
        private set
    var windBiasX: Float = 0f
        private set
    var windBiasY: Float = 0f
        private set
    var elapsedSec: Float = 0f
        private set

    init {
        val goldenAngle = PI * (3.0 - sqrt(5.0))
        for (i in 0 until SPHERE_COUNT) {
            val y = 1f - 2f * (i + 0.5f) / SPHERE_COUNT
            val latitudeRadius = sqrt(1f - y * y)
            sphereX[i] = latitudeRadius * cos(goldenAngle * i).toFloat()
            sphereY[i] = y
            sphereZ[i] = latitudeRadius * sin(goldenAngle * i).toFloat()
        }
        val tilt = -20.0 * PI / 180.0
        val tiltCos = cos(tilt)
        val tiltSin = sin(tilt)
        val tiltCosF = tiltCos.toFloat()
        val tiltSinF = tiltSin.toFloat()
        for (i in 0 until RIBBON_POINT_COUNT) {
            val y = 1f - 2f * (i + 0.5f) / RIBBON_POINT_COUNT
            val ring = sqrt(1f - y * y)
            val angle = goldenAngle * i
            val x = ring * cos(angle).toFloat()
            val z = ring * sin(angle).toFloat()
            morphBaseY[i] = y
            morphBaseZ[i] = z
            morphSphereX[i] = x
            morphSphereY[i] = (y * tiltCos - z * tiltSin).toFloat()
            morphSphereZ[i] = (y * tiltSin + z * tiltCos).toFloat()
            if (i % 7 == 0) {
                ribbonOrbit[i] = 1
                val orbitAngle = hash(i * 127 + 83) * (2f * PI.toFloat())
                val radialJitter = 1f - ORBIT_RING_RADIAL_SPREAD + hash(i * 139 + 97) * ORBIT_RING_RADIAL_SPREAD * 2f
                val orbitRadius = ORBIT_RING_MAJOR_RATIO * radialJitter
                val baseCos = kotlin.math.cos(orbitAngle)
                val baseSin = kotlin.math.sin(orbitAngle)
                orbitBaseCos[i] = baseCos
                orbitBaseSin[i] = baseSin
                orbitBaseRadius[i] = orbitRadius
                val ringX = baseCos * orbitRadius
                val ringY = baseSin * orbitRadius * ORBIT_RING_MINOR_RATIO
                morphSphereX[i] = ringX * tiltCosF - ringY * tiltSinF
                morphSphereY[i] = ringX * tiltSinF + ringY * tiltCosF
                morphSphereZ[i] = baseSin * ORBIT_RING_DEPTH_RATIO
            }
            val edge = abs(morphSphereY[i])
            morphDelay[i] = (0.22f * (1f - edge) + hash(i * 131 + 101) * 0.035f).coerceIn(0f, 0.22f)
        }
        for (i in 0 until RIBBON_POINT_COUNT) {
            val row = i / RIBBON_COLUMNS
            val column = i % RIBBON_COLUMNS
            val jx = hash(i * 37 + 17)
            val jy = hash(i * 53 + 29)
            ribbonBaseX[i] = (column + 0.18f + jx * 0.64f) / RIBBON_COLUMNS
            ribbonBaseY[i] = (row + 0.12f + jy * 0.76f) / RIBBON_ROWS
            ribbonPhase[i] = hash(i * 71 + 43) * 0.45f + row * 0.17f
            ribbonDepth[i] = hash(i * 97 + 73) * 2f - 1f
            ribbonLayer[i] = when { row < 11 -> 0; row < 18 -> 1; else -> 2 }.toByte()
            val sizeVariation = hash(i * 89 + 61)
            ribbonSize[i] = when (ribbonLayer[i].toInt()) {
                0 -> 0.85f + sizeVariation * 0.25f
                1 -> 1.10f + sizeVariation * 0.30f
                else -> 1.40f + sizeVariation * 0.40f
            }
            ribbonX[i] = ribbonBaseX[i]
            ribbonY[i] = ribbonBaseY[i]
            ribbonProjection[i] = 1f
        }
        reset()
    }

    fun reset() {
        elapsedSec = 0f
        rotation = 0f
        touchSpinVelocity = 0f
        morphSphereZ.copyInto(morphDepth)
        projectSphere()
        smoothedVoiceEnergy = 0f
        ribbonVoiceEnergy = 0f
        ribbonVoiceTrail = 0f
        for (i in 0 until RIBBON_POINT_COUNT) {
            ribbonX[i] = ribbonBaseX[i]
            ribbonY[i] = ribbonBaseY[i]
            ribbonProjection[i] = 1f
        }
        rippleStrength = 0f
        rippleRadiusNorm = 0f
        windBiasX = 0f
        windBiasY = 0f
        phobosAngle = DEFAULT_PHOBOS_ANGLE
        deimosAngle = DEFAULT_DEIMOS_ANGLE
        for (i in 0 until PHOBOS_TRAIL_COUNT) {
            phobosTrailAngles[i] = DEFAULT_PHOBOS_ANGLE - (i + 1) * 0.045f
        }
        for (i in 0 until ORBIT_COUNT) {
            val h1 = hash(i * 31 + 7)
            val h2 = hash(i * 47 + 13)
            val h3 = hash(i * 67 + 19)
            orbitAngles[i] = (i.toFloat() / ORBIT_COUNT) * TWO_PI + (h1 - 0.5f) * 0.14f
            orbitRadialOffsets[i] = 0.84f + h2 * 0.34f
            orbitAngularSpeeds[i] = (0.14f + h3 * 0.16f) * (1.1f - (orbitRadialOffsets[i] - 0.84f) * 0.5f)
            orbitSizesDp[i] = 0.7f + h1 * 1.1f
            orbitColorIndices[i] = i % 4
        }
        for (i in 0 until STAR_COUNT) {
            val h1 = hash(i * 53 + 11)
            val h2 = hash(i * 79 + 29)
            val h3 = hash(i * 97 + 41)
            starX[i] = 0.05f + 0.90f * ((i + 0.35f + 0.4f * h1) / STAR_COUNT)
            starY[i] = 0.06f + 0.78f * h2
            starSizesDp[i] = 0.65f + h3 * 0.95f
            starPhases[i] = h1 * TWO_PI
            starTwinkleSpeeds[i] = 0.8f + h2 * 1.4f
            starColorIndices[i] = i % 4
        }
        for (i in 0 until MOTE_COUNT) {
            val h1 = hash(i * 43 + 17)
            val h2 = hash(i * 71 + 23)
            val h3 = hash(i * 89 + 37)
            val layer = i % 3
            moteLayers[i] = layer
            moteX[i] = 0.04f + 0.92f * h1
            moteY[i] = 0.14f + 0.82f * h2
            moteVy[i] = -(0.012f + layer * 0.008f + h3 * 0.008f)
            moteSwayAmp[i] = 0.006f + layer * 0.004f
            moteSwayFreq[i] = 0.7f + h2 * 0.9f
            motePhases[i] = h3 * TWO_PI
            moteSizesDp[i] = 0.8f + layer * 0.55f + h1 * 0.45f
            moteColorIndices[i] = i % 4
        }
    }

    fun applyTouchImpulse(normX: Float, normY: Float, vxNorm: Float = 0f, vyNorm: Float = 0f) {
        rippleX = normX.coerceIn(0f, 1f)
        rippleY = normY.coerceIn(0f, 1f)
        rippleRadiusNorm = 0.02f
        rippleStrength = 1f
        windBiasX = (windBiasX * 0.4f + vxNorm.coerceIn(-0.4f, 0.4f)).coerceIn(-0.45f, 0.45f)
        windBiasY = (windBiasY * 0.4f + vyNorm.coerceIn(-0.4f, 0.4f)).coerceIn(-0.45f, 0.45f)
        val safeVx = if (vxNorm.isFinite()) vxNorm else 0f
        val spinImpulse = (safeVx * TOUCH_SPIN_GAIN).coerceIn(-MAX_TOUCH_SPIN_RAD_PER_SEC, MAX_TOUCH_SPIN_RAD_PER_SEC)
        touchSpinVelocity = (touchSpinVelocity * TOUCH_SPIN_BLEND + spinImpulse)
            .coerceIn(-MAX_TOUCH_SPIN_RAD_PER_SEC, MAX_TOUCH_SPIN_RAD_PER_SEC)
    }

    fun step(dtSec: Float, voiceLevel: Float, idleFade: Float = 1f) =
        step(dtSec, voiceLevel, idleFade, speedMultiplier = 1f)

    fun step(dtSec: Float, voiceLevel: Float, idleFade: Float, speedMultiplier: Float, frozen: Boolean = false) {
        if (frozen) return
        val clampedDt = dtSec.coerceIn(0f, MAX_DT_SEC)
        if (clampedDt <= 0f) return
        val fade = idleFade.coerceIn(0f, 1f)
        val clampedVoice = if (voiceLevel.isFinite()) voiceLevel.coerceIn(0f, 1f) else 0f

        // Asymmetric exponential voice envelope (fast attack, smooth release)
        val tau = if (clampedVoice > smoothedVoiceEnergy) VOICE_ATTACK_TAU else VOICE_RELEASE_TAU
        val alpha = 1f - exp(-clampedDt / tau)
        smoothedVoiceEnergy += (clampedVoice - smoothedVoiceEnergy) * alpha
        val gatedVoice = if (clampedVoice <= RIBBON_VOICE_GATE) 0f else
            ((clampedVoice - RIBBON_VOICE_GATE) / (1f - RIBBON_VOICE_GATE)).coerceIn(0f, 1f).pow(0.72f)
        ribbonVoiceEnergy += (gatedVoice - ribbonVoiceEnergy) * (1f - exp(-clampedDt / if (gatedVoice > ribbonVoiceEnergy) RIBBON_ATTACK_SEC else RIBBON_RELEASE_SEC))
        ribbonVoiceTrail += (ribbonVoiceEnergy - ribbonVoiceTrail) * (1f - exp(-clampedDt / RIBBON_TRAIL_SEC))

        // Smooth decay of touch ripple and wind impulse even as idleFade eases down
        if (rippleStrength > 0.001f) {
            rippleStrength *= exp(-clampedDt * RIPPLE_DECAY_RATE)
            rippleRadiusNorm = (rippleRadiusNorm + clampedDt * 0.55f).coerceAtMost(0.95f)
            if (rippleStrength <= 0.001f) rippleStrength = 0f
        }
        val windDecay = exp(-clampedDt * 2.8f)
        windBiasX *= windDecay
        windBiasY *= windDecay
        touchSpinVelocity *= exp(-clampedDt * TOUCH_SPIN_DECAY_RATE)
        if (abs(touchSpinVelocity) < TOUCH_SPIN_EPSILON) touchSpinVelocity = 0f

        val effectiveDt = clampedDt * fade * speedMultiplier.coerceIn(0f, 2f)
        if (effectiveDt <= 0f) return
        elapsedSec += effectiveDt

        val orbitSpeedScale = 1f + 1.20f * smoothedVoiceEnergy + 0.85f * rippleStrength
        rotation = wrapAngle(
            rotation + effectiveDt * (DEFAULT_SPIN_RAD_PER_SEC * orbitSpeedScale + touchSpinVelocity),
        )
        projectSphere()
        val phobosStep = PHOBOS_BASE_SPEED * orbitSpeedScale * effectiveDt
        for (i in PHOBOS_TRAIL_COUNT - 1 downTo 1) {
            phobosTrailAngles[i] = phobosTrailAngles[i - 1]
        }
        phobosTrailAngles[0] = phobosAngle
        phobosAngle = wrapAngle(phobosAngle + phobosStep)
        deimosAngle = wrapAngle(deimosAngle + DEIMOS_BASE_SPEED * orbitSpeedScale * effectiveDt)

        for (i in 0 until ORBIT_COUNT) {
            orbitAngles[i] = wrapAngle(orbitAngles[i] + orbitAngularSpeeds[i] * orbitSpeedScale * effectiveDt)
        }

        for (i in 0 until STAR_COUNT) {
            starPhases[i] = wrapAngle(starPhases[i] + starTwinkleSpeeds[i] * effectiveDt)
        }

        for (i in 0 until MOTE_COUNT) {
            motePhases[i] = wrapAngle(motePhases[i] + moteSwayFreq[i] * effectiveDt)
            val swayVx = moteSwayAmp[i] * sin(motePhases[i])
            val layerScale = 0.7f + moteLayers[i] * 0.35f
            var nx = moteX[i] + (swayVx + windBiasX * 0.35f * layerScale) * effectiveDt
            var ny = moteY[i] + (moteVy[i] + windBiasY * 0.25f * layerScale) * effectiveDt
            if (ny < 0.08f) ny += 0.88f
            if (ny > 0.96f) ny -= 0.88f
            if (nx < 0.02f) nx += 0.96f
            if (nx > 0.98f) nx -= 0.96f
            moteX[i] = nx
            moteY[i] = ny
        }
    }

    /**
     * Updates the preallocated deterministic ribbon positions for the current visual stage.
     *
     * [aspect] is canvas width / height. The home sphere and its tilted outer ring are
     * projected with a shared pixel unit of `min(w, h)` so they remain isotropic on any
     * viewport; the morphProgress -> 1f ribbon still spans the full canvas width.
     */
    fun updateRibbon(
        centerY: Float, spreadX: Float, spreadY: Float, timeSec: Float,
        voiceMix: Float = 0f, swarmNodes: Int = 0, amplitudeScale: Float = 1f,
        morphProgress: Float = 1f,
        aspect: Float = 1f,
        sphereCenterY: Float = SPHERE_CENTER_Y,
        sphereRadiusScale: Float = 1f,
    ) {
        val safeAspect = if (aspect.isFinite() && aspect > 0f) aspect else 1f
        val safeSphereScale = if (sphereRadiusScale.isFinite()) sphereRadiusScale.coerceIn(0.20f, 1f) else 1f
        val safeSphereCenterY = if (sphereCenterY.isFinite()) sphereCenterY.coerceIn(0.04f, 0.96f) else SPHERE_CENTER_Y
        val sphereRadiusY = SPHERE_RADIUS_RATIO * minOf(1f, safeAspect) * safeSphereScale
        val sphereRadiusX = sphereRadiusY / safeAspect
        val voice = (ribbonVoiceEnergy * 0.72f + ribbonVoiceTrail * 0.28f) * voiceMix.coerceIn(0f, 1f)
        val safeAmplitude = amplitudeScale.coerceIn(0f, 1f)
        val nodes = swarmNodes.coerceIn(0, 4)
        val cosRotation = cos(rotation)
        val sinRotation = sin(rotation)
        val orbitDelta = rotation * ORBIT_SPIN_MULTIPLIER
        val cosOrbit = cos(orbitDelta)
        val sinOrbit = sin(orbitDelta)
        val atRest = rotation == 0f && rippleStrength == 0f
        val breath = if (rippleStrength > 0f) 1f + RIPPLE_BREATH_GAIN * rippleStrength.coerceIn(0f, 1f) else 1f
        val tiltCosF = TILT_COS.toFloat()
        val tiltSinF = TILT_SIN.toFloat()
        for (i in 0 until RIBBON_POINT_COUNT) {
            val x = ribbonBaseX[i]
            val y = ribbonBaseY[i] - 0.5f
            val layer = ribbonLayer[i].toInt()
            val depth = ribbonDepth[i]
            val perspective = 1f / (1f - depth * 0.12f)
            ribbonProjection[i] = perspective
            val phase = timeSec * (0.75f + layer * 0.18f) + ribbonPhase[i]
            val harmonic = sin(phase + x * 7.5f) * 0.58f + sin(phase * 1.61f - x * 12.5f) * 0.29f + sin(phase * 2.13f + x * 18f) * 0.13f
            var cluster = 0f
            if (nodes > 0) {
                for (node in 0 until nodes) {
                    val center = (node + 1f) / (nodes + 1f)
                    val distance = (x - center) / 0.13f
                    cluster += exp(-distance * distance * 0.5f)
                }
                cluster = cluster.coerceAtMost(1f)
            }
            val voiceWave = voice * (0.035f * sin(phase * 1.3f) + 0.022f * sin(phase * 2.1f + 1.2f))
            var dx = (harmonic * (0.012f + 0.018f * voice) + voiceWave) * safeAmplitude
            val dy = (y * spreadY * 0.13f + harmonic * (0.045f + 0.045f * voice) + cluster * 0.030f) * safeAmplitude
            val rippleDx = x - rippleX
            val rippleDy = (centerY + dy) - rippleY
            val rippleDistance = sqrt(rippleDx * rippleDx + rippleDy * rippleDy)
            if (rippleStrength > 0f) {
                val wave = sin((rippleDistance - rippleRadiusNorm) * 24f) * exp(-abs(rippleDistance - rippleRadiusNorm) * 8f)
                dx += wave * rippleStrength * 0.018f * safeAmplitude
            }
            val localMorph = ((morphProgress - morphDelay[i]) / (1f - morphDelay[i]).coerceAtLeast(0.001f)).coerceIn(0f, 1f)
            val ribbonTargetX = 0.5f + (x - 0.5f) * spreadX * perspective + dx
            val totalDy = dy + rippleStrength * exp(-rippleDistance * 18f) * 0.012f
            val room = if (totalDy >= 0f) (0.98f - centerY).coerceAtLeast(0.001f) else (centerY - 0.02f).coerceAtLeast(0.001f)
            val ribbonTargetY = centerY + room * tanh(totalDy / room) * perspective
            if (localMorph < 1f) {
                val sx: Float
                val sy: Float
                val sz: Float
                if (atRest) {
                    sx = morphSphereX[i]
                    sy = morphSphereY[i]
                    sz = morphSphereZ[i]
                } else if (ribbonOrbit[i] != 0.toByte()) {
                    val baseCos = orbitBaseCos[i]
                    val baseSin = orbitBaseSin[i]
                    val cosA = baseCos * cosOrbit - baseSin * sinOrbit
                    val sinA = baseSin * cosOrbit + baseCos * sinOrbit
                    val radius = orbitBaseRadius[i]
                    val ringX = cosA * radius
                    val ringY = sinA * radius * ORBIT_RING_MINOR_RATIO
                    sx = ringX * tiltCosF - ringY * tiltSinF
                    sy = ringX * tiltSinF + ringY * tiltCosF
                    sz = sinA * ORBIT_RING_DEPTH_RATIO
                } else {
                    val baseX = morphSphereX[i]
                    val baseY = morphBaseY[i]
                    val baseZ = morphBaseZ[i]
                    val rotX = baseX * cosRotation + baseZ * sinRotation
                    val rotZ = baseZ * cosRotation - baseX * sinRotation
                    sx = rotX
                    sy = (baseY * TILT_COS - rotZ * TILT_SIN).toFloat()
                    sz = (baseY * TILT_SIN + rotZ * TILT_COS).toFloat()
                }
                morphDepth[i] = sz
                val sphereX = SPHERE_CENTER_X + sx * breath * sphereRadiusX
                val sphereY = safeSphereCenterY + sy * breath * sphereRadiusY
                ribbonX[i] = (sphereX + (ribbonTargetX - sphereX) * localMorph).coerceIn(0.015f, 0.985f)
                ribbonY[i] = (sphereY + (ribbonTargetY - sphereY) * localMorph).coerceIn(0.02f, 0.98f)
            } else {
                ribbonX[i] = ribbonTargetX.coerceIn(0.015f, 0.985f)
                ribbonY[i] = ribbonTargetY.coerceIn(0.02f, 0.98f)
            }
        }
    }

    fun projectSphere(depthScale: Float = 1f, voiceMix: Float = 0f) {
        val cosine = cos(rotation)
        val sine = sin(rotation)
        for (i in 0 until SPHERE_COUNT) {
            val x = sphereX[i] * cosine + sphereZ[i] * sine
            val z = sphereZ[i] * cosine - sphereX[i] * sine
            val wave = if (voiceMix > 0f) 1f + 0.16f * smoothedVoiceEnergy * voiceMix *
                (0.65f + 0.35f * sin(sphereY[i] * 4f + elapsedSec * 6f)) else 1f
            val depth = (z * 0.9396926f - sphereY[i] * 0.3420201f) * depthScale * wave
            val y = sphereY[i] * 0.9396926f + z * 0.3420201f
            val perspective = 1f / (1f - depth / 3.2f)
            projectedX[i] = x * wave * perspective
            projectedY[i] = y * wave * perspective
            projectedDepth[i] = (depth + 1f).coerceIn(0f, 2f) * 0.5f
        }
    }

    fun ringRadiusMultiplier(): Float = 1f + 0.08f * smoothedVoiceEnergy + 0.03f * rippleStrength

    fun glowIntensityMultiplier(): Float = 1f + 0.45f * smoothedVoiceEnergy + 0.30f * rippleStrength

    fun starTwinkleAlpha(index: Int, baseAlpha: Float): Float {
        val wave = 0.55f + 0.45f * sin(starPhases[index])
        return (baseAlpha * wave).coerceIn(0f, 1f)
    }

    fun moteCopyFade(normY: Float, copyBottomFraction: Float): Float {
        if (copyBottomFraction <= 0f) return 1f
        val startFade = (copyBottomFraction - 0.06f).coerceAtLeast(0f)
        val endFade = (copyBottomFraction + 0.10f).coerceAtMost(1f)
        return when {
            normY <= startFade -> 0.10f
            normY >= endFade -> 1f
            else -> {
                val t = (normY - startFade) / maxOf(0.01f, endFade - startFade)
                0.10f + 0.90f * t
            }
        }
    }

    fun isBehindPlanet(angle: Float): Boolean = sin(angle) < 0f && abs(kotlin.math.cos(angle)) <= 0.62f

    companion object {
        const val SPHERE_COUNT = 128
        const val ORBIT_COUNT = 32
        const val STAR_COUNT = 26
        const val MOTE_COUNT = 28
        const val PHOBOS_TRAIL_COUNT = 4
        const val RIBBON_ROWS = 20
        const val RIBBON_COLUMNS = 32
        const val RIBBON_POINT_COUNT = RIBBON_ROWS * RIBBON_COLUMNS
        const val DEFAULT_PHOBOS_ANGLE = 0.58f
        internal const val DEFAULT_DEIMOS_ANGLE = 3.65f
        internal const val SPHERE_CENTER_X = 0.5f
        internal const val SPHERE_CENTER_Y = 0.58f
        /** Sphere radius as a fraction of min(width, height); diameter is ~53% of the short side. */
        internal const val SPHERE_RADIUS_RATIO = 0.266f
        private const val HOME_COPY_CLEARANCE_DP = 14f
        private const val HOME_BOTTOM_CLEARANCE_DP = 8f
        private const val HOME_PARTICLE_PAD_DP = 2f

        /**
         * Fits the HOME_ORBIT sphere and tilted ring into the band between the greeting copy
         * and the composer reserve. Returns `[centerYFraction, radiusScale]`. The copy clearance
         * is kept above the requested 12dp so the visible sphere top always clears the text.
         */
        fun homeSpherePlacement(
            widthPx: Float,
            heightPx: Float,
            density: Float,
            copyBottomPx: Float,
            bottomReservedPx: Float,
        ): FloatArray {
            if (!widthPx.isFinite() || !heightPx.isFinite() || widthPx <= 0f || heightPx <= 0f) {
                return floatArrayOf(SPHERE_CENTER_Y, 1f)
            }
            val safeDensity = if (density.isFinite() && density > 0f) density else 1f
            val topClearance = HOME_COPY_CLEARANCE_DP * safeDensity
            val bottomClearance = HOME_BOTTOM_CLEARANCE_DP * safeDensity
            val pad = HOME_PARTICLE_PAD_DP * safeDensity
            val safeTop = if (copyBottomPx > 0f) {
                (copyBottomPx + topClearance).coerceAtMost(heightPx)
            } else {
                topClearance
            }
            val safeBottom = if (bottomReservedPx > 0f) {
                (heightPx - bottomReservedPx - bottomClearance).coerceAtLeast(safeTop)
            } else {
                (heightPx - bottomClearance).coerceAtLeast(safeTop)
            }
            val bandPx = safeBottom - safeTop
            if (bandPx <= pad * 2f) {
                return floatArrayOf(SPHERE_CENTER_Y, 0.32f)
            }
            val baseRadiusPx = SPHERE_RADIUS_RATIO * minOf(widthPx, heightPx)
            val maxRadiusPx = (bandPx * 0.5f - pad).coerceAtLeast(safeDensity * 8f)
            val scale = (maxRadiusPx / baseRadiusPx).coerceIn(0.20f, 1f)
            val centerPx = (safeTop + safeBottom) * 0.5f
            return floatArrayOf((centerPx / heightPx).coerceIn(0.04f, 0.96f), scale)
        }
        // Tilted outer ring: major axis is proportional to the sphere radius and stays inside the
        // portrait safe band so its projected endpoints sit within xNorm 0.10..0.90.
        internal const val ORBIT_RING_MAJOR_RATIO = 1.54f
        internal const val ORBIT_RING_MINOR_RATIO = 0.38f
        private const val ORBIT_RING_RADIAL_SPREAD = 0.03f
        private const val ORBIT_RING_DEPTH_RATIO = 0.55f
        private const val TWO_PI = (2.0 * PI).toFloat()
        private const val MAX_DT_SEC = 0.05f
        private const val RIBBON_VOICE_GATE = 0.03f
        private const val RIBBON_ATTACK_SEC = 0.045f
        private const val RIBBON_RELEASE_SEC = 0.240f
        private const val RIBBON_TRAIL_SEC = 0.550f
        private const val VOICE_ATTACK_TAU = 0.08f
        private const val VOICE_RELEASE_TAU = 0.28f
        private const val RIPPLE_DECAY_RATE = 3.5f
        private const val RIPPLE_BREATH_GAIN = 0.035f
        private const val PHOBOS_BASE_SPEED = (2.0 * PI / 24.0).toFloat()
        private const val DEIMOS_BASE_SPEED = -(2.0 * PI / 38.0).toFloat()
        internal const val DEFAULT_SPIN_RAD_PER_SEC = 0.23f
        internal const val ORBIT_SPIN_MULTIPLIER = 1.35f
        private const val TOUCH_SPIN_GAIN = 3.2f
        private const val TOUCH_SPIN_BLEND = 0.55f
        private const val TOUCH_SPIN_DECAY_RATE = 1.8f
        private const val TOUCH_SPIN_EPSILON = 0.001f
        internal const val MAX_TOUCH_SPIN_RAD_PER_SEC = 2.4f
        private val TILT_RADIANS = -20.0 * PI / 180.0
        private val TILT_COS = cos(TILT_RADIANS)
        private val TILT_SIN = sin(TILT_RADIANS)

        private fun wrapAngle(a: Float): Float {
            var v = a % TWO_PI
            if (v < 0f) v += TWO_PI
            return v
        }

        private fun hash(seed: Int): Float {
            var x = seed
            x = (x xor (x shl 13))
            x = (x xor (x ushr 17))
            x = (x xor (x shl 5))
            return ((x and 0x7FFFFFFF) % 10_000) / 10_000f
        }

        /** Returns neutral particle inks from the active semantic palette. */
        fun resolvePaletteColors(palette: MarsPalette, darkBackdrop: Boolean): IntArray {
            val primaryInk = palette.textPrimary
            val secondaryInk = if (darkBackdrop) palette.textSecondary else palette.textHint
            return intArrayOf(primaryInk, secondaryInk, primaryInk, secondaryInk)
        }

        fun idleFadeForRemainingMs(remainingMs: Long, fadeWindowMs: Long = 1_500L): Float {
            if (remainingMs <= 0L) return 0f
            if (remainingMs >= fadeWindowMs) return 1f
            val t = remainingMs.toFloat() / fadeWindowMs.toFloat()
            return t * t * (3f - 2f * t)
        }

        fun safeAlpha(color: Int, alpha: Int): Int = MarsColorMath.withAlpha(color, alpha.coerceIn(0, 255))
    }
}
