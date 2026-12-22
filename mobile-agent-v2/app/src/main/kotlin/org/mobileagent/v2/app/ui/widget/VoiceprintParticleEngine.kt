package org.mobileagent.v2.app.ui.widget

import org.mobileagent.v2.app.runtime.DeviceTier
import org.mobileagent.v2.app.ui.composer.VoiceAudioRmsMath
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsPalette
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

enum class VoiceprintVisualState(val wireName: String) {
    CHAT("chat"),
    CONNECTING("connecting"),
    LISTENING("listening"),
    THINKING("thinking"),
    SPEAKING("speaking"),
    MUTED("muted"),
    ESTOP("estop");

    companion object {
        fun fromWire(raw: String?): VoiceprintVisualState? =
            entries.firstOrNull { it.wireName.equals(raw?.trim(), ignoreCase = true) }
    }
}

enum class VoiceprintMorph(val wireName: String, val label: String) {
    SPECTRUM("spectrum", "频谱点阵"),
    WAVE("wave", "流体声浪"),
    SPHERE("sphere", "立体声纹球");

    fun next(): VoiceprintMorph = entries[(ordinal + 1) % entries.size]

    companion object {
        fun fromWire(raw: String?): VoiceprintMorph =
            entries.firstOrNull { it.wireName.equals(raw?.trim(), ignoreCase = true) || it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: SPECTRUM
    }
}

data class VoiceprintStateFlags(
    val isEstopKilled: Boolean,
    val isVoiceActive: Boolean,
    val typingDismissed: Boolean,
    val isConnecting: Boolean,
    val isSpeaking: Boolean,
    val isMuted: Boolean,
    val isThinking: Boolean,
)

/** 7-state priority pure resolver matching HTML L901-909. */
object VoiceprintVisualStateResolver {
    fun resolve(flags: VoiceprintStateFlags): VoiceprintVisualState = when {
        flags.isEstopKilled -> VoiceprintVisualState.ESTOP
        !flags.isVoiceActive || flags.typingDismissed -> VoiceprintVisualState.CHAT
        flags.isConnecting -> VoiceprintVisualState.CONNECTING
        flags.isSpeaking -> VoiceprintVisualState.SPEAKING
        flags.isMuted -> VoiceprintVisualState.MUTED
        flags.isThinking -> VoiceprintVisualState.THINKING
        else -> VoiceprintVisualState.LISTENING
    }

    fun isSleepExempt(state: VoiceprintVisualState): Boolean =
        state == VoiceprintVisualState.CONNECTING ||
            state == VoiceprintVisualState.LISTENING ||
            state == VoiceprintVisualState.THINKING ||
            state == VoiceprintVisualState.SPEAKING
}

/** Anti-bounce UI latch for "dismiss to typing while keeping voice call alive (muted)". */
class ImmersiveVoiceUiLatch {
    var typingDismissed: Boolean = false
        private set
    var estopLockOwnedByVoiceStage: Boolean = false
        private set
    var savedScrollY: Int = 0
        private set

    fun onVoiceStarted() {
        typingDismissed = false
    }

    fun onDismissToTyping(currentScrollY: Int) {
        savedScrollY = currentScrollY.coerceAtLeast(0)
        typingDismissed = true
        estopLockOwnedByVoiceStage = false
    }

    fun onReturnToVoice() {
        typingDismissed = false
    }

    fun onVoiceSessionEnded() {
        typingDismissed = false
        estopLockOwnedByVoiceStage = false
    }

    fun onEmergencyStop(wasVoiceActiveOrImmersive: Boolean) {
        typingDismissed = false
        estopLockOwnedByVoiceStage = wasVoiceActiveOrImmersive
    }

    fun onEmergencyReset() {
        typingDismissed = false
        estopLockOwnedByVoiceStage = false
    }

    fun shouldShowImmersiveStage(
        elderCare: Boolean,
        activeTabIsChat: Boolean,
        voiceActive: Boolean,
        connecting: Boolean,
        emergencyKilled: Boolean,
    ): Boolean {
        if (elderCare || !activeTabIsChat) return false
        if (emergencyKilled) return estopLockOwnedByVoiceStage
        if (typingDismissed) return false
        return voiceActive || connecting
    }

    fun shouldShowReturnPill(
        elderCare: Boolean,
        activeTabIsChat: Boolean,
        voiceActive: Boolean,
        emergencyKilled: Boolean,
    ): Boolean = !elderCare && activeTabIsChat && voiceActive && typingDismissed && !emergencyKilled
}

object VoiceprintParticlePolicy {
    fun renderStrideFor(tier: DeviceTier): Int = when (tier) {
        DeviceTier.HIGH -> 1
        DeviceTier.MID -> 2
        DeviceTier.LOW -> 3
    }

    /** Plan C muted ring neutral gray (chroma <= 5, zero pure B/W). */
    fun mutedRingColor(palette: MarsPalette): Int =
        if (palette.isDark) 0xFF7A7A75.toInt() else 0xFF8A8A85.toInt()

    /** Plan C mute-active button fill (surface3). */
    fun muteActiveFillColor(palette: MarsPalette): Int =
        if (palette.isDark) 0xFF343431.toInt() else 0xFFD4D4D0.toInt()

    /** Audits every Plan C surface, ink, button and ring color for zero pure B/W and chroma <= 8. */
    fun auditPalette(palette: MarsPalette): List<String> {
        val candidates = linkedMapOf(
            "bgCanvas" to palette.bgCanvas,
            "bgSurface" to palette.bgSurface,
            "bgSurfaceAlt" to palette.bgSurfaceAlt,
            "borderSubtle" to palette.borderSubtle,
            "textPrimary" to palette.textPrimary,
            "textSecondary" to palette.textSecondary,
            "textHint" to palette.textHint,
            "onFill" to palette.onFill,
            "ringMuted" to mutedRingColor(palette),
            "muteActiveFill" to muteActiveFillColor(palette),
        )
        val violations = mutableListOf<String>()
        for ((name, color) in candidates) {
            val r = MarsColorMath.red(color)
            val g = MarsColorMath.green(color)
            val b = MarsColorMath.blue(color)
            val chroma = maxOf(r, g, b) - minOf(r, g, b)
            if ((r == 0 && g == 0 && b == 0) || (r == 255 && g == 255 && b == 255)) {
                violations += "$name=pure(${MarsColorMath.toHex(color)})"
            } else if (chroma > 8) {
                violations += "$name=chroma$chroma(${MarsColorMath.toHex(color)})"
            }
        }
        return violations
    }
}

/** Deterministic PRNG identical to JS `mulberry32(seed)` in SSOT HTML L849-858. */
class Mulberry32(seed: Int = VoiceprintParticleEngine.RNG_SEED) {
    private var state: Int = seed

    fun nextDouble(): Double {
        state = state + 0x6D2B79F5
        var t = (state xor (state ushr 15)) * (1 or state)
        t = (t + ((t xor (t ushr 7)) * (61 or t))) xor t
        val unsigned = (t xor (t ushr 14)).toUInt().toDouble()
        return unsigned / 4294967296.0
    }
}

/**
 * Pure-Kotlin 720-particle 3D Plan C voiceprint simulation engine.
 * 1:1 mathematical parity with `/tmp/mars_voiceprint_plan_c_demo.html`, double-precision spring
 * integration, and zero heap allocations during `step()`, `computeTargets()`, and `sortDepthInsertion()`.
 */
class VoiceprintParticleEngine {
    class RippleSlot {
        var active: Boolean = false
        var x: Double = 0.0
        var y: Double = 0.0
        var age: Double = 0.0
        var strength: Double = 0.0
    }

    val x = DoubleArray(PARTICLE_COUNT)
    val y = DoubleArray(PARTICLE_COUNT)
    val z = DoubleArray(PARTICLE_COUNT)
    val vx = DoubleArray(PARTICLE_COUNT)
    val vy = DoubleArray(PARTICLE_COUNT)
    val vz = DoubleArray(PARTICLE_COUNT)
    val tx = DoubleArray(PARTICLE_COUNT)
    val ty = DoubleArray(PARTICLE_COUNT)
    val tz = DoubleArray(PARTICLE_COUNT)

    val size = DoubleArray(PARTICLE_COUNT)
    val targetSize = DoubleArray(PARTICLE_COUNT)
    val alpha = DoubleArray(PARTICLE_COUNT)
    val targetAlpha = DoubleArray(PARTICLE_COUNT)
    val colorMix = DoubleArray(PARTICLE_COUNT)
    val targetColorMix = DoubleArray(PARTICLE_COUNT)

    val order = IntArray(PARTICLE_COUNT)

    private val seedA = DoubleArray(PARTICLE_COUNT)
    private val seedB = DoubleArray(PARTICLE_COUNT)
    private val fibX = DoubleArray(SPHERE_CORE_COUNT)
    private val fibY = DoubleArray(SPHERE_CORE_COUNT)
    private val fibZ = DoubleArray(SPHERE_CORE_COUNT)
    private val ringAng = DoubleArray(SPHERE_RING_COUNT)
    private val ringRadJit = DoubleArray(SPHERE_RING_COUNT)
    private val history = DoubleArray(HISTORY_BINS)
    private val ripples = arrayOf(RippleSlot(), RippleSlot())

    var time: Double = 0.0
        private set
    private var histTimer: Double = 0.0
    private var histHead: Int = 0

    var state: VoiceprintVisualState = VoiceprintVisualState.MUTED
        private set
    var morph: VoiceprintMorph = VoiceprintMorph.SPECTRUM
        private set

    var envFast: Double = 0.0
        private set
    var envMid: Double = 0.0
    var envSlow: Double = 0.0
    var rawLevel: Double = 0.0
        private set

    var idleElapsed: Double = 0.0
        private set
    var sleeping: Boolean = false
        private set

    var estopElapsed: Double = 0.0
        private set
    var estopSettled: Boolean = false
        private set
    var estopBrakeMs: Double = 0.0
        private set

    var dragX: Double = 0.0
        private set
    var dragY: Double = 0.0
        private set
    private var dragVx: Double = 0.0
    private var dragVy: Double = 0.0
    var targetDragX: Double = 0.0
    var targetDragY: Double = 0.0

    init {
        val rng = Mulberry32(RNG_SEED)
        val goldenAngle = PI * (3.0 - sqrt(5.0))
        for (i in 0 until SPHERE_CORE_COUNT) {
            val yy = 1.0 - (i.toDouble() / (SPHERE_CORE_COUNT - 1)) * 2.0
            val r = sqrt(maxOf(0.0, 1.0 - yy * yy))
            val theta = goldenAngle * i
            fibX[i] = cos(theta) * r
            fibY[i] = yy
            fibZ[i] = sin(theta) * r
        }
        for (i in 0 until SPHERE_RING_COUNT) {
            ringAng[i] = (i.toDouble() / SPHERE_RING_COUNT) * PI * 2.0 + (rng.nextDouble() - 0.5) * 0.025
            ringRadJit[i] = 1.0 + (rng.nextDouble() - 0.5) * 0.06
        }
        for (i in 0 until PARTICLE_COUNT) {
            seedA[i] = rng.nextDouble()
            seedB[i] = rng.nextDouble()
            order[i] = i
            size[i] = 0.0042
            targetSize[i] = 0.0042
            alpha[i] = 0.72
            targetAlpha[i] = 0.72
            colorMix[i] = 0.0
            targetColorMix[i] = 0.0
        }

        // Default initial snap to muted 16-segment dashed ring matching HTML L1495-1503.
        computeTargets(VoiceprintVisualState.MUTED, VoiceprintMorph.SPECTRUM, 0.0)
        for (i in 0 until PARTICLE_COUNT) {
            x[i] = tx[i]
            y[i] = ty[i]
            z[i] = tz[i]
            size[i] = targetSize[i]
            alpha[i] = targetAlpha[i]
            colorMix[i] = targetColorMix[i]
        }
    }

    internal fun setEnvelopesForTest(fast: Double, mid: Double, slow: Double) {
        envFast = fast
        envMid = mid
        envSlow = slow
    }

    private fun sampleHistory(normIdx: Double): Double {
        val idxF = VoiceAudioRmsMath.clamp01(normIdx) * (HISTORY_BINS - 1)
        val i0 = floor(idxF).toInt()
        val i1 = minOf(HISTORY_BINS - 1, i0 + 1)
        val frac = idxF - i0
        val p0 = (histHead - i0 + HISTORY_BINS) % HISTORY_BINS
        val p1 = (histHead - i1 + HISTORY_BINS) % HISTORY_BINS
        return history[p0] * (1.0 - frac) + history[p1] * frac
    }

    fun computeTargets(targetState: VoiceprintVisualState, targetMorph: VoiceprintMorph, timeSec: Double) {
        val fast = envFast
        val mid = envMid
        val slow = envSlow

        if (targetState == VoiceprintVisualState.MUTED) {
            val breath = 1.0 + MUTED_BREATH_AMP * sin(timeSec * MUTED_BREATH_FREQ)
            val radius = MUTED_RADIUS_RATIO * breath
            val sector = (PI * 2.0) / MUTED_SEGMENTS
            val arcSpan = sector * MUTED_DUTY
            for (i in 0 until PARTICLE_COUNT) {
                val seg = i / MUTED_PER_SEG
                val local = i % MUTED_PER_SEG
                val frac = local.toDouble() / (MUTED_PER_SEG - 1)
                val angle = seg * sector + (sector - arcSpan) * 0.5 + frac * arcSpan
                tx[i] = cos(angle) * radius
                ty[i] = sin(angle) * radius
                tz[i] = 0.0
                targetSize[i] = 0.0033
                targetAlpha[i] = 0.72
                targetColorMix[i] = 1.0
            }
            return
        }

        if (targetState == VoiceprintVisualState.ESTOP) {
            for (i in 0 until PARTICLE_COUNT) {
                val isOuter = i < ESTOP_OUTER_COUNT
                val localIdx = if (isOuter) i else i - ESTOP_OUTER_COUNT
                val perQuad = (if (isOuter) ESTOP_OUTER_COUNT else ESTOP_INNER_COUNT) / 4
                val quad = localIdx / perQuad
                val idxInQuad = localIdx % perQuad
                val frac = idxInQuad.toDouble() / (perQuad - 1)
                val arcStart = quad * (PI * 0.5) + ESTOP_GAP_HALF_RAD
                val arcEnd = (quad + 1) * (PI * 0.5) - ESTOP_GAP_HALF_RAD
                val angle = arcStart + frac * (arcEnd - arcStart)
                val radius = if (isOuter) ESTOP_OUTER_RATIO else ESTOP_INNER_RATIO
                tx[i] = cos(angle) * radius
                ty[i] = sin(angle) * radius
                tz[i] = 0.0
                targetSize[i] = if (isOuter) 0.0044 else 0.0038
                targetAlpha[i] = 0.96
                targetColorMix[i] = 0.0
            }
            return
        }

        if (targetState == VoiceprintVisualState.CHAT) {
            val yaw = timeSec * 0.22
            val cy = cos(yaw)
            val sy = sin(yaw)
            val tiltC = cos(SPHERE_RING_TILT_RAD)
            val tiltS = sin(SPHERE_RING_TILT_RAD)
            val breath = 1.0 + 0.015 * sin(timeSec * 1.1)
            val coreR = SPHERE_CORE_RADIUS * 0.88 * breath
            val ringR = coreR * SPHERE_RING_RATIO
            for (i in 0 until PARTICLE_COUNT) {
                if (i < SPHERE_CORE_COUNT) {
                    val bx = fibX[i] * coreR
                    val by = fibY[i] * coreR
                    val bz = fibZ[i] * coreR
                    val rx = bx * cy + bz * sy
                    val rz = -bx * sy + bz * cy
                    tx[i] = rx
                    ty[i] = by
                    tz[i] = rz
                    targetSize[i] = 0.0035 + 0.0012 * ((rz + coreR) / (2.0 * coreR))
                    targetAlpha[i] = 0.56 + 0.30 * VoiceAudioRmsMath.clamp01((rz + coreR) / (2.0 * coreR))
                } else {
                    val ri = i - SPHERE_CORE_COUNT
                    val a = ringAng[ri] + timeSec * 0.28
                    val rr = ringR * ringRadJit[ri]
                    val ux = cos(a) * rr
                    val uz = sin(a) * rr
                    tx[i] = ux
                    ty[i] = uz * tiltS
                    tz[i] = uz * tiltC
                    targetSize[i] = 0.0029 + 0.0009 * VoiceAudioRmsMath.clamp01((tz[i] + ringR) / (2.0 * ringR))
                    targetAlpha[i] = 0.42 + 0.34 * VoiceAudioRmsMath.clamp01((tz[i] + ringR) / (2.0 * ringR))
                }
                targetColorMix[i] = 0.0
            }
            return
        }

        if (targetState == VoiceprintVisualState.CONNECTING) {
            val pulse = 0.88 + 0.04 * sin(timeSec * 3.0)
            for (i in 0 until PARTICLE_COUNT) {
                val frac = i.toDouble() / PARTICLE_COUNT
                val arm = i % 3
                val theta = frac * PI * 10.0 + arm * (PI * 2.0 / 3.0) - timeSec * 2.2
                val r = (0.04 + 0.27 * frac.pow(0.72)) * pulse
                val depth = sin(theta * 0.5 + timeSec * 1.4) * 0.09 * frac
                tx[i] = cos(theta) * r
                ty[i] = sin(theta) * r * 0.86
                tz[i] = depth
                targetSize[i] = 0.0031 + (1.0 - frac) * 0.002
                targetAlpha[i] = 0.38 + (1.0 - frac) * 0.50
                targetColorMix[i] = 0.0
            }
            return
        }

        if (targetState == VoiceprintVisualState.THINKING) {
            val yaw = timeSec * 0.72
            val cy = cos(yaw)
            val sy = sin(yaw)
            for (i in 0 until PARTICLE_COUNT) {
                val strand = i % 3
                val frac = i.toDouble() / PARTICLE_COUNT
                val t = frac * PI * 2.0 + timeSec * (0.9 + strand * 0.14)
                val ox = sin(t * 2.0 + strand * 2.094) * 0.22
                val oy = sin(t * 3.0 + timeSec * 0.4) * 0.145
                val oz = cos(t * 2.0 + strand * 1.047) * 0.18
                tx[i] = ox * cy + oz * sy
                ty[i] = oy
                tz[i] = -ox * sy + oz * cy
                targetSize[i] = 0.0034 + 0.0016 * VoiceAudioRmsMath.clamp01((tz[i] + 0.22) / 0.44)
                targetAlpha[i] = 0.40 + 0.48 * VoiceAudioRmsMath.clamp01((tz[i] + 0.22) / 0.44)
                targetColorMix[i] = 0.0
            }
            return
        }

        val isSpeak = targetState == VoiceprintVisualState.SPEAKING
        val drivePrimary = if (isSpeak) mid else fast
        val driveHalo = if (isSpeak) slow else mid

        if (targetMorph == VoiceprintMorph.SPECTRUM) {
            val yaw = if (isSpeak) sin(timeSec * 0.55) * 0.20 else sin(timeSec * 0.35) * 0.12
            val cy = cos(yaw)
            val sy = sin(yaw)
            for (col in 0 until SPECTRUM_COLS) {
                val u = col.toDouble() / (SPECTRUM_COLS - 1)
                val centered = u * 2.0 - 1.0
                val distCenter = abs(centered)
                val envBand = sampleHistory(distCenter * 0.92)
                val gauss = exp(-centered * centered * 2.35)
                val rippleWave = if (isSpeak) {
                    0.5 + 0.5 * sin(distCenter * 7.5 - timeSec * 5.0)
                } else {
                    0.5 + 0.5 * sin(col * 0.65 + timeSec * 6.4)
                }
                val idleRipple = 0.014 * sin(timeSec * 2.1 + col * 0.45)
                val energy = (envBand * 0.65 + drivePrimary * 0.35) * (0.55 + 0.45 * rippleWave)
                val colHeight = SPECTRUM_BASE_HEIGHT + gauss * (energy * SPECTRUM_MAX_HEIGHT + abs(idleRipple))
                val xBase = centered * (SPECTRUM_WIDTH * 0.5)

                for (row in 0 until SPECTRUM_ROWS) {
                    val idx = col * SPECTRUM_ROWS + row
                    val v = row.toDouble() / (SPECTRUM_ROWS - 1) - 0.5
                    val rowDist = abs(v) * 2.0
                    val zBase = (seedA[idx] - 0.5) * 0.09 +
                        cos(u * PI * 2.0 - timeSec * 2.0) * 0.025 * (0.3 + driveHalo)
                    tx[idx] = xBase * cy + zBase * sy
                    ty[idx] = v * colHeight * 2.0
                    tz[idx] = -xBase * sy + zBase * cy
                    val bright = VoiceAudioRmsMath.clamp01((1.0 - rowDist * 0.45) * (0.55 + 0.45 * minOf(1.0, energy * 1.4)))
                    targetSize[idx] = 0.0029 + bright * 0.0024 + drivePrimary * 0.0008
                    targetAlpha[idx] = 0.30 + bright * 0.62
                    targetColorMix[idx] = 0.0
                }
            }
            return
        }

        if (targetMorph == VoiceprintMorph.WAVE) {
            val yaw = sin(timeSec * 0.32) * 0.16
            val cy = cos(yaw)
            val sy = sin(yaw)
            for (b in 0 until WAVE_BANDS) {
                val bandNorm = b.toDouble() / (WAVE_BANDS - 1) - 0.5
                val zBand = bandNorm * 0.24
                val speed = if (isSpeak) -3.6 else 4.8
                val freq = if (isSpeak) 2.4 else 3.2
                for (k in 0 until WAVE_PER_BAND) {
                    val idx = b * WAVE_PER_BAND + k
                    val u = k.toDouble() / (WAVE_PER_BAND - 1)
                    val centered = u * 2.0 - 1.0
                    val env = exp(-centered * centered * 1.9)
                    val histVal = sampleHistory(abs(centered) * 0.85)
                    val amp = (0.02 + (drivePrimary * 0.6 + histVal * 0.4) * (if (isSpeak) 0.20 else 0.23)) * env
                    val phase = centered * PI * freq + timeSec * speed + b * 0.72
                    val yVal = sin(phase) * amp + sin(phase * 0.5 - timeSec * 1.8) * amp * 0.35 + bandNorm * 0.065
                    val xVal = centered * (WAVE_WIDTH * 0.5)
                    val zVal = zBand + cos(phase) * 0.03 * (0.3 + driveHalo)
                    tx[idx] = xVal * cy + zVal * sy
                    ty[idx] = yVal
                    tz[idx] = -xVal * sy + zVal * cy
                    val depthNorm = VoiceAudioRmsMath.clamp01((tz[idx] + 0.22) / 0.44)
                    targetSize[idx] = 0.0028 + depthNorm * 0.0022 + drivePrimary * 0.0009
                    targetAlpha[idx] = 0.32 + depthNorm * 0.60
                    targetColorMix[idx] = 0.0
                }
            }
            return
        }

        // VoiceprintMorph.SPHERE (540 Fibonacci core + 180 tilted ring)
        val yaw = timeSec * (if (isSpeak) 0.48 else 0.36)
        val cy = cos(yaw)
        val sy = sin(yaw)
        val tiltC = cos(SPHERE_RING_TILT_RAD)
        val tiltS = sin(SPHERE_RING_TILT_RAD)
        val coreScale = 1.0 + (if (isSpeak) driveHalo * 0.16 else drivePrimary * 0.22) + 0.015 * sin(timeSec * 1.8)
        val ringScale = 1.0 + (if (isSpeak) drivePrimary * 0.24 else driveHalo * 0.14)

        for (i in 0 until PARTICLE_COUNT) {
            if (i < SPHERE_CORE_COUNT) {
                val spike = sin(fibY[i] * 6.0 + timeSec * (if (isSpeak) 3.5 else 5.4) + seedA[i] * 6.28) *
                    (if (isSpeak) 0.035 * drivePrimary else 0.065 * drivePrimary)
                val rr = SPHERE_CORE_RADIUS * coreScale + spike
                val bx = fibX[i] * rr
                val by = fibY[i] * rr
                val bz = fibZ[i] * rr
                val rx = bx * cy + bz * sy
                val rz = -bx * sy + bz * cy
                tx[i] = rx
                ty[i] = by
                tz[i] = rz
                val depthNorm = VoiceAudioRmsMath.clamp01((rz + 0.30) / 0.60)
                targetSize[i] = 0.0030 + depthNorm * 0.0022 + drivePrimary * 0.0012
                targetAlpha[i] = 0.34 + depthNorm * 0.60
            } else {
                val ri = i - SPHERE_CORE_COUNT
                val a = ringAng[ri] + timeSec * (if (isSpeak) 0.56 else 0.38)
                val tidal = if (isSpeak) {
                    sin(a * 4.0 - timeSec * 5.2) * 0.042 * drivePrimary
                } else {
                    sin(a * 6.0 + timeSec * 6.0) * 0.028 * drivePrimary
                }
                val rr = SPHERE_CORE_RADIUS * SPHERE_RING_RATIO * ringRadJit[ri] * ringScale + tidal
                val ux = cos(a) * rr
                val uz = sin(a) * rr
                tx[i] = ux
                ty[i] = uz * tiltS
                tz[i] = uz * tiltC
                val depthNorm = VoiceAudioRmsMath.clamp01((tz[i] + 0.40) / 0.80)
                targetSize[i] = 0.0028 + depthNorm * 0.0018 + driveHalo * 0.0008
                targetAlpha[i] = 0.32 + depthNorm * 0.56
            }
            targetColorMix[i] = 0.0
        }
    }

    fun addRipple(normX: Double, normY: Double) {
        if (state == VoiceprintVisualState.ESTOP) return
        var slot = ripples[0]
        if (slot.active && !ripples[1].active) {
            slot = ripples[1]
        } else if (slot.active && ripples[1].active) {
            slot = if (ripples[0].age >= ripples[1].age) ripples[0] else ripples[1]
        }
        slot.active = true
        slot.x = normX
        slot.y = normY
        slot.age = 0.0
        slot.strength = 1.0
        idleElapsed = 0.0
        sleeping = false
    }

    fun setTargetDrag(nx: Double, ny: Double) {
        if (state == VoiceprintVisualState.ESTOP) return
        targetDragX = nx.coerceIn(-0.14, 0.14)
        targetDragY = ny.coerceIn(-0.14, 0.14)
        idleElapsed = 0.0
        sleeping = false
    }

    fun endDrag() {
        targetDragX = 0.0
        targetDragY = 0.0
    }

    fun wakeFromIdle() {
        if (state == VoiceprintVisualState.ESTOP && estopSettled) return
        idleElapsed = 0.0
        sleeping = false
    }

    fun setState(nextState: VoiceprintVisualState) {
        if (nextState == state) return
        state = nextState
        idleElapsed = 0.0
        sleeping = false
        if (nextState == VoiceprintVisualState.ESTOP) {
            estopElapsed = 0.0
            estopSettled = false
            estopBrakeMs = 0.0
            targetDragX = 0.0
            targetDragY = 0.0
            ripples[0].active = false
            ripples[1].active = false
        }
    }

    fun setMorph(nextMorph: VoiceprintMorph) {
        if (nextMorph == morph) return
        morph = nextMorph
        idleElapsed = 0.0
        sleeping = false
    }

    fun step(rawDtSec: Double, levelInput: Double): Boolean {
        val dt = minOf(MAX_DT_SEC, maxOf(0.0001, if (rawDtSec.isFinite()) rawDtSec else 0.016))
        val cleanLevel = if (state == VoiceprintVisualState.MUTED || state == VoiceprintVisualState.ESTOP || state == VoiceprintVisualState.CHAT) {
            0.0
        } else {
            VoiceAudioRmsMath.clamp01(levelInput)
        }
        rawLevel = cleanLevel

        if (state == VoiceprintVisualState.ESTOP && estopSettled) {
            return false
        }
        if (!VoiceprintVisualStateResolver.isSleepExempt(state) && state != VoiceprintVisualState.ESTOP) {
            idleElapsed += dt
            if (idleElapsed >= IDLE_SLEEP_SEC) {
                sleeping = true
                return false
            }
        } else {
            idleElapsed = 0.0
            sleeping = false
        }

        time += dt
        envFast = smoothEnvelope(envFast, cleanLevel, ATTACK_FAST_S, RELEASE_FAST_S, dt)
        envMid = smoothEnvelope(envMid, cleanLevel, ATTACK_MID_S, RELEASE_MID_S, dt)
        envSlow = smoothEnvelope(envSlow, cleanLevel, ATTACK_SLOW_S, RELEASE_SLOW_S, dt)

        histTimer += dt
        if (histTimer >= 0.025) {
            histTimer = 0.0
            histHead = (histHead + 1) % HISTORY_BINS
            history[histHead] = envFast
        }

        val dOmega = 10.0
        val dExp = exp(-dOmega * dt)
        val dxD = dragX - targetDragX
        val tmpX = (dragVx + dOmega * dxD) * dt
        dragX = targetDragX + (dxD + tmpX) * dExp
        dragVx = (dragVx - dOmega * tmpX) * dExp

        val dyD = dragY - targetDragY
        val tmpY = (dragVy + dOmega * dyD) * dt
        dragY = targetDragY + (dyD + tmpY) * dExp
        dragVy = (dragVy - dOmega * tmpY) * dExp

        for (r in 0 until MAX_RIPPLES) {
            val rp = ripples[r]
            if (!rp.active) continue
            rp.age += dt
            rp.strength = exp(-rp.age * RIPPLE_DECAY)
            if (rp.strength < 0.02) rp.active = false
        }

        computeTargets(state, morph, time)

        val omega = omegaForState(state)
        val expFactor = exp(-omega * dt)
        val scalarBlend = 1.0 - exp(-dt * (if (state == VoiceprintVisualState.ESTOP) 26.0 else 10.0))

        var maxDisp = 0.0
        var maxVel = 0.0

        for (i in 0 until PARTICLE_COUNT) {
            var gtx = tx[i]
            var gty = ty[i]
            val gtz = tz[i]

            if (state != VoiceprintVisualState.ESTOP) {
                for (r in 0 until MAX_RIPPLES) {
                    val rp = ripples[r]
                    if (!rp.active) continue
                    val ddx = gtx - rp.x
                    val ddy = gty - rp.y
                    val dist = hypot(ddx, ddy)
                    val ringR = rp.age * RIPPLE_SPEED
                    val diff = (dist - ringR) * 14.0
                    val wave = exp(-diff * diff) * rp.strength * RIPPLE_AMP
                    if (dist > 0.001) {
                        gtx += (ddx / dist) * wave
                        gty += (ddy / dist) * wave
                    }
                }
            }

            val dx = x[i] - gtx
            val tempX = (vx[i] + omega * dx) * dt
            x[i] = gtx + (dx + tempX) * expFactor
            vx[i] = (vx[i] - omega * tempX) * expFactor

            val dy = y[i] - gty
            val tempY = (vy[i] + omega * dy) * dt
            y[i] = gty + (dy + tempY) * expFactor
            vy[i] = (vy[i] - omega * tempY) * expFactor

            val dz = z[i] - gtz
            val tempZ = (vz[i] + omega * dz) * dt
            z[i] = gtz + (dz + tempZ) * expFactor
            vz[i] = (vz[i] - omega * tempZ) * expFactor

            size[i] += (targetSize[i] - size[i]) * scalarBlend
            alpha[i] += (targetAlpha[i] - alpha[i]) * scalarBlend
            colorMix[i] += (targetColorMix[i] - colorMix[i]) * scalarBlend

            if (state == VoiceprintVisualState.ESTOP) {
                val dx0 = x[i] - tx[i]
                val dy0 = y[i] - ty[i]
                val dz0 = z[i] - tz[i]
                val d = sqrt(dx0 * dx0 + dy0 * dy0 + dz0 * dz0)
                val v = sqrt(vx[i] * vx[i] + vy[i] * vy[i] + vz[i] * vz[i])
                if (d > maxDisp) maxDisp = d
                if (v > maxVel) maxVel = v
            }
        }

        if (state == VoiceprintVisualState.ESTOP) {
            estopElapsed += dt
            if ((maxDisp < ESTOP_SETTLE_DISP && maxVel < ESTOP_SETTLE_VEL) || estopElapsed >= ESTOP_MAX_BRAKE_SEC) {
                for (i in 0 until PARTICLE_COUNT) {
                    x[i] = tx[i]
                    y[i] = ty[i]
                    z[i] = tz[i]
                    vx[i] = 0.0
                    vy[i] = 0.0
                    vz[i] = 0.0
                    size[i] = targetSize[i]
                    alpha[i] = targetAlpha[i]
                    colorMix[i] = targetColorMix[i]
                }
                estopBrakeMs = estopElapsed * 1000.0
                estopSettled = true
            }
        }

        return true
    }

    fun snapToTargets() {
        computeTargets(state, morph, time)
        for (i in 0 until PARTICLE_COUNT) {
            x[i] = tx[i]
            y[i] = ty[i]
            z[i] = tz[i]
            vx[i] = 0.0
            vy[i] = 0.0
            vz[i] = 0.0
            size[i] = targetSize[i]
            alpha[i] = targetAlpha[i]
            colorMix[i] = targetColorMix[i]
        }
        if (state == VoiceprintVisualState.ESTOP) {
            estopSettled = true
        }
    }

    /** In-place insertion sort on preallocated `order` (`IntArray(720)`), zero heap allocations. */
    fun sortDepthInsertion() {
        val n = order.size
        for (i in 1 until n) {
            val key = order[i]
            val keyZ = z[key]
            var j = i - 1
            while (j >= 0 && z[order[j]] > keyZ) {
                order[j + 1] = order[j]
                j--
            }
            order[j + 1] = key
        }
    }

    companion object {
        const val PARTICLE_COUNT = 720
        const val RNG_SEED = 20261218

        const val HISTORY_BINS = 24
        const val ATTACK_FAST_S = 0.022
        const val RELEASE_FAST_S = 0.110
        const val ATTACK_MID_S = 0.028
        const val RELEASE_MID_S = 0.160
        const val ATTACK_SLOW_S = 0.065
        const val RELEASE_SLOW_S = 0.280

        const val MAX_DT_SEC = 0.05
        const val IDLE_SLEEP_SEC = 18.0
        const val ESTOP_MAX_BRAKE_SEC = 0.24
        const val ESTOP_SETTLE_DISP = 0.0012
        const val ESTOP_SETTLE_VEL = 0.004

        const val OMEGA_CHAT = 6.2
        const val OMEGA_CONNECTING = 8.4
        const val OMEGA_LISTENING = 12.0
        const val OMEGA_THINKING = 7.8
        const val OMEGA_SPEAKING = 9.5
        const val OMEGA_MUTED = 6.0
        const val OMEGA_ESTOP = 36.0

        const val PERSPECTIVE_FOCAL = 2.6
        const val CENTER_Y_VOICE = 0.44
        const val CENTER_Y_CHAT = 0.46

        const val SPHERE_CORE_COUNT = 540
        const val SPHERE_RING_COUNT = 180
        const val SPHERE_CORE_RADIUS = 0.21
        const val SPHERE_RING_RATIO = 1.54
        const val SPHERE_RING_TILT_RAD = -20.0 * PI / 180.0

        const val SPECTRUM_COLS = 36
        const val SPECTRUM_ROWS = 20
        const val SPECTRUM_WIDTH = 0.68
        const val SPECTRUM_BASE_HEIGHT = 0.045
        const val SPECTRUM_MAX_HEIGHT = 0.46

        const val WAVE_BANDS = 6
        const val WAVE_PER_BAND = 120
        const val WAVE_WIDTH = 0.72

        const val MUTED_SEGMENTS = 16
        const val MUTED_PER_SEG = 45
        const val MUTED_RADIUS_RATIO = 0.28
        const val MUTED_DUTY = 0.62
        const val MUTED_BREATH_AMP = 0.012
        const val MUTED_BREATH_FREQ = 1.4

        const val ESTOP_OUTER_COUNT = 400
        const val ESTOP_INNER_COUNT = 320
        const val ESTOP_OUTER_RATIO = 0.305
        const val ESTOP_INNER_RATIO = 0.235
        const val ESTOP_GAP_HALF_RAD = 9.0 * PI / 180.0

        const val MAX_RIPPLES = 2
        const val RIPPLE_SPEED = 0.95
        const val RIPPLE_DECAY = 1.8
        const val RIPPLE_AMP = 0.048

        fun smoothEnvelope(
            current: Double,
            target: Double,
            attackSec: Double,
            releaseSec: Double,
            dtSec: Double,
        ): Double {
            val tau = if (target > current) attackSec else releaseSec
            val alpha = 1.0 - exp(-dtSec / maxOf(0.001, tau))
            return current + (target - current) * alpha
        }

        fun omegaForState(state: VoiceprintVisualState): Double = when (state) {
            VoiceprintVisualState.CHAT -> OMEGA_CHAT
            VoiceprintVisualState.CONNECTING -> OMEGA_CONNECTING
            VoiceprintVisualState.LISTENING -> OMEGA_LISTENING
            VoiceprintVisualState.THINKING -> OMEGA_THINKING
            VoiceprintVisualState.SPEAKING -> OMEGA_SPEAKING
            VoiceprintVisualState.MUTED -> OMEGA_MUTED
            VoiceprintVisualState.ESTOP -> OMEGA_ESTOP
        }
    }
}
