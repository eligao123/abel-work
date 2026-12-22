package org.mobileagent.v2.app.ui.widget

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.composer.VoiceAudioRmsMath
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Numerical 1:1 golden parity against `/tmp/mars_voiceprint_plan_c_demo.html` (via node.exe JSON baseline).
 * Asserts single-frame formula error < 0.5% and N-frame normalized bounding-box / alpha distribution error < 1%.
 */
class VoiceprintPlanCGoldenParityTest {

    @Suppress("UNCHECKED_CAST")
    private fun loadGolden(): Map<String, Any?> {
        val stream = javaClass.classLoader?.getResourceAsStream("voiceprint_plan_c_golden.json")
        val raw = if (stream != null) {
            stream.bufferedReader().use { it.readText() }
        } else {
            val file = listOf(
                File("src/test/resources/voiceprint_plan_c_golden.json"),
                File("app/src/test/resources/voiceprint_plan_c_golden.json"),
            ).first(File::isFile)
            file.readText()
        }
        return StrictJsonCodec().parseObject(raw)
    }

    private fun Any?.asDouble(): Double = when (this) {
        is StrictJsonCodec.JsonNumber -> asDoubleOrNull() ?: error("Invalid JsonNumber: $raw")
        is Number -> toDouble()
        else -> error("Expected number, got $this")
    }

    private fun Any?.asInt(): Int = when (this) {
        is StrictJsonCodec.JsonNumber -> asIntOrNull() ?: asDouble().toInt()
        is Number -> toInt()
        else -> error("Expected int, got $this")
    }

    @Test
    fun mulberry32AndRmsSoftThresholdMatchHtmlExactly() {
        val golden = loadGolden()
        @Suppress("UNCHECKED_CAST")
        val rngGolden = golden["rngFirst20"] as List<Any?>
        val rng = Mulberry32(VoiceprintParticleEngine.RNG_SEED)
        for (i in rngGolden.indices) {
            val actual = rng.nextDouble()
            val expected = rngGolden[i].asDouble()
            assertTrue(abs(actual - expected) < 1e-12, "mulberry32[$i] actual=$actual expected=$expected")
        }

        @Suppress("UNCHECKED_CAST")
        val rmsGolden = golden["pcmRmsToLevel"] as List<Map<String, Any?>>
        for (entry in rmsGolden) {
            val rawRms = entry["rms"]
            val rms = if (rawRms == "NaN") Double.NaN else rawRms.asDouble()
            val expected = entry["level"].asDouble()
            val actual = VoiceAudioRmsMath.pcmRmsToLevel(rms).toDouble()
            assertTrue(abs(actual - expected) < 1e-6, "pcmRmsToLevel($rawRms) actual=$actual expected=$expected")
        }
    }

    @Test
    fun singleFrameAndMultiFramePhysicsMatchHtmlWithinStrictTolerances() {
        val golden = loadGolden()
        @Suppress("UNCHECKED_CAST")
        val singleGolden = golden["singleFrame"] as Map<String, Map<String, Map<String, Any?>>>
        @Suppress("UNCHECKED_CAST")
        val multiGolden = golden["multiFrame"] as Map<String, Map<String, Map<String, Any?>>>

        var maxSingleFrameRelErr = 0.0
        var maxMultiFrameRelErr = 0.0

        for (state in VoiceprintVisualState.entries) {
            for (morph in VoiceprintMorph.entries) {
                val engine = VoiceprintParticleEngine()
                engine.setState(state)
                engine.setMorph(morph)
                engine.setEnvelopesForTest(0.42, 0.38, 0.31)
                val sfEntry = singleGolden[state.wireName]!![morph.wireName]!!
                @Suppress("UNCHECKED_CAST")
                val samples = sfEntry["samples"] as List<Map<String, Any?>>
                @Suppress("UNCHECKED_CAST")
                val expectedBbox = sfEntry["bbox"] as Map<String, Any?>

                engine.computeTargets(state, morph, 0.75)
                for (s in samples) {
                    val idx = s["idx"].asInt()
                    val checks = listOf(
                        engine.tx[idx] to s["tx"].asDouble(),
                        engine.ty[idx] to s["ty"].asDouble(),
                        engine.tz[idx] to s["tz"].asDouble(),
                        engine.targetSize[idx] to s["size"].asDouble(),
                        engine.targetAlpha[idx] to s["alpha"].asDouble(),
                        engine.targetColorMix[idx] to s["colorMix"].asDouble(),
                    )
                    for ((actual, expected) in checks) {
                        val rel = abs(actual - expected) / maxOf(1e-6, abs(expected))
                        if (rel > maxSingleFrameRelErr) maxSingleFrameRelErr = rel
                        assertTrue(rel < 0.005, "Single-frame ${state.wireName}/${morph.wireName}[$idx] rel=$rel actual=$actual expected=$expected")
                    }
                }
                val sfMinX = engine.tx.min()
                val sfMaxX = engine.tx.max()
                val sfMinY = engine.ty.min()
                val sfMaxY = engine.ty.max()
                val wRel = abs((sfMaxX - sfMinX) - expectedBbox["width"].asDouble()) / maxOf(1e-6, expectedBbox["width"].asDouble())
                val hRel = abs((sfMaxY - sfMinY) - expectedBbox["height"].asDouble()) / maxOf(1e-6, expectedBbox["height"].asDouble())
                maxSingleFrameRelErr = maxOf(maxSingleFrameRelErr, wRel, hRel)
                assertTrue(wRel < 0.005 && hRel < 0.005)

                // Multi-frame 60-step parity for ALL 7 states x 3 morphs (including LISTENING and SPEAKING!)
                val mfEngine = VoiceprintParticleEngine()
                mfEngine.setState(state)
                mfEngine.setMorph(morph)
                val rmsSeq = doubleArrayOf(0.0, 60.0, 100.0, 650.0, 2000.0, 5000.0)
                var activeFrames = 0
                for (f in 0 until 60) {
                    val rms = rmsSeq[(f / 10) % rmsSeq.size]
                    val lvl = VoiceAudioRmsMath.pcmRmsToLevel(rms).toDouble()
                    if (mfEngine.step(1.0 / 60.0, lvl)) activeFrames++
                }
                val mfEntry = multiGolden[state.wireName]!![morph.wireName]!!
                assertEquals(mfEntry["activeFrames"].asInt(), activeFrames, "${state.wireName}/${morph.wireName} activeFrames")
                assertEquals(mfEntry["estopSettled"] as Boolean, mfEngine.estopSettled, "${state.wireName}/${morph.wireName} estopSettled")

                val minX = mfEngine.x.min()
                val maxX = mfEngine.x.max()
                val minY = mfEngine.y.min()
                val maxY = mfEngine.y.max()
                val width = maxX - minX
                val height = maxY - minY
                val aspect = if (height > 1e-9) width / height else 0.0

                val meanA = mfEngine.alpha.average()
                val minA = mfEngine.alpha.min()
                val maxA = mfEngine.alpha.max()
                val stdA = sqrt(mfEngine.alpha.map { (it - meanA) * (it - meanA) }.average())

                @Suppress("UNCHECKED_CAST")
                val mfBbox = mfEntry["bbox"] as Map<String, Any?>
                @Suppress("UNCHECKED_CAST")
                val mfAlpha = mfEntry["alphaStats"] as Map<String, Any?>

                val metrics = listOf(
                    width to mfBbox["width"].asDouble(),
                    height to mfBbox["height"].asDouble(),
                    aspect to mfBbox["aspect"].asDouble(),
                    meanA to mfAlpha["meanAlpha"].asDouble(),
                    minA to mfAlpha["minAlpha"].asDouble(),
                    maxA to mfAlpha["maxAlpha"].asDouble(),
                    stdA to mfAlpha["stdAlpha"].asDouble(),
                )
                for ((actual, expected) in metrics) {
                    val denom = maxOf(1e-4, abs(expected))
                    val rel = abs(actual - expected) / denom
                    if (rel > maxMultiFrameRelErr) maxMultiFrameRelErr = rel
                    assertTrue(rel < 0.01, "Multi-frame ${state.wireName}/${morph.wireName} rel=$rel actual=$actual expected=$expected")
                }

                // Also cross-verify LISTENING/SPEAKING 1-frame targets right after 60-step RMS sequence
                if (state == VoiceprintVisualState.LISTENING || state == VoiceprintVisualState.SPEAKING) {
                    assertTrue(mfEngine.envFast > 0.05 && mfEngine.envMid > 0.05)
                }
            }
        }

        // Report exact measured max errors to test stdout for audit traceability
        println("GOLDEN_PARITY_REPORT maxSingleFrameRelErr=$maxSingleFrameRelErr maxMultiFrameRelErr=$maxMultiFrameRelErr")
        assertTrue(maxSingleFrameRelErr < 0.005)
        assertTrue(maxMultiFrameRelErr < 0.01)
    }

    @Test
    fun estopHardBrakesWithin240msSettlesToZeroFpsAndIgnoresRipplesAndDrag() {
        val engine = VoiceprintParticleEngine()
        engine.setState(VoiceprintVisualState.LISTENING)
        repeat(30) { engine.step(1.0 / 60.0, 0.85) }
        engine.setState(VoiceprintVisualState.ESTOP)
        var frames = 0
        while (engine.step(1.0 / 60.0, 0.9) && frames < 30) {
            frames++
        }
        assertTrue(engine.estopSettled, "ESTOP must settle within 240ms (+1 frame step)")
        assertTrue(engine.estopBrakeMs in 80.0..260.0, "estopBrakeMs=${engine.estopBrakeMs}")
        // Once settled, subsequent step returns false (0 fps)
        assertFalse(engine.step(1.0 / 60.0, 0.9))
        // Ripples & drag are ignored in ESTOP
        engine.addRipple(0.1, 0.1)
        engine.setTargetDrag(0.12, -0.12)
        assertFalse(engine.step(1.0 / 60.0, 0.9))
        assertEquals(0.0, engine.dragX, 1e-9)
        assertEquals(0.0, engine.dragY, 1e-9)
    }

    @Test
    fun idleSleepExemptsActiveVoiceStatesAndSleepsMutedAndChatAt18Seconds() {
        for (active in listOf(
            VoiceprintVisualState.CONNECTING,
            VoiceprintVisualState.LISTENING,
            VoiceprintVisualState.THINKING,
            VoiceprintVisualState.SPEAKING,
        )) {
            val engine = VoiceprintParticleEngine()
            engine.setState(active)
            // Step 400 frames at 0.05s = 20.0s (> 18s): active voice states MUST NOT sleep
            repeat(400) {
                assertTrue(engine.step(0.05, 0.2), "$active must stay active past 18s")
            }
            assertFalse(engine.sleeping)
        }

        for (idleState in listOf(VoiceprintVisualState.MUTED, VoiceprintVisualState.CHAT)) {
            val engine = VoiceprintParticleEngine()
            engine.setState(idleState)
            var sleptAtSec = -1.0
            for (i in 1..400) {
                if (!engine.step(0.05, 0.0)) {
                    sleptAtSec = i * 0.05
                    break
                }
            }
            assertTrue(engine.sleeping, "$idleState must sleep at 18s")
            assertTrue(sleptAtSec in 17.95..18.10, "$idleState slept at $sleptAtSec")
        }
    }

    @Test
    fun inPlaceInsertionSortOrdersAll720ParticlesByAscendingDepth() {
        val engine = VoiceprintParticleEngine()
        engine.setState(VoiceprintVisualState.LISTENING)
        engine.setMorph(VoiceprintMorph.SPHERE)
        repeat(15) { engine.step(1.0 / 60.0, 0.65) }
        engine.sortDepthInsertion()
        assertEquals(VoiceprintParticleEngine.PARTICLE_COUNT, engine.order.size)
        for (k in 1 until engine.order.size) {
            assertTrue(engine.z[engine.order[k - 1]] <= engine.z[engine.order[k]])
        }
    }
}
