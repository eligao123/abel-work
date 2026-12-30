package org.mobileagent.v2.app.video

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tanh
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.kernel.JdbcSqliteStore

class VideoAudioClipsEngineTest {

    // ---------------------------------------------------------------- Sherpa local neural TTS

    @Test
    fun sherpaModelDiscoveryRecognizesKokoroVitsMatchaEmptyAndNestedRoot(@TempDir tempDir: Path) {
        fun touch(dir: File, vararg names: String) {
            assertTrue(dir.mkdirs() || dir.isDirectory)
            names.forEach { File(dir, it).writeBytes(byteArrayOf(1, 2, 3)) }
        }

        val kokoro = tempDir.resolve("kokoro-zh").toFile()
        touch(kokoro, "model.onnx", "voices.bin", "tokens.txt", "lexicon.txt")
        val kokoroSpec = SherpaNeuralTtsSynthesizer.discoverModelSpec(kokoro)
        assertNotNull(kokoroSpec)
        assertEquals(SherpaTtsModelFamily.KOKORO, kokoroSpec!!.family)
        assertTrue(kokoroSpec.modelPath.endsWith("model.onnx"))
        assertTrue(kokoroSpec.voicesPath!!.endsWith("voices.bin"))
        assertTrue(kokoroSpec.tokensPath.endsWith("tokens.txt"))
        assertTrue(kokoroSpec.lexiconPath!!.endsWith("lexicon.txt"))
        assertEquals("zh", kokoroSpec.lang)

        val vits = tempDir.resolve("vits-zh-hf-fanchen").toFile()
        touch(vits, "vits-zh-hf-fanchen.onnx", "tokens.txt", "lexicon.txt")
        val vitsSpec = SherpaNeuralTtsSynthesizer.discoverModelSpec(vits)
        assertNotNull(vitsSpec)
        assertEquals(SherpaTtsModelFamily.VITS, vitsSpec!!.family)
        assertTrue(vitsSpec.modelPath.endsWith("vits-zh-hf-fanchen.onnx"))
        assertNull(vitsSpec.voicesPath)
        assertNull(vitsSpec.vocoderPath)

        val matcha = tempDir.resolve("matcha-icefall-zh-baker").toFile()
        touch(matcha, "model-steps-3.onnx", "vocos-22khz-univ.onnx", "tokens.txt", "lexicon.txt")
        assertTrue(File(matcha, "espeak-ng-data").mkdirs())
        val matchaSpec = SherpaNeuralTtsSynthesizer.discoverModelSpec(matcha)
        assertNotNull(matchaSpec)
        assertEquals(SherpaTtsModelFamily.MATCHA, matchaSpec!!.family)
        assertTrue(matchaSpec.modelPath.endsWith("model-steps-3.onnx"))
        assertTrue(matchaSpec.vocoderPath!!.endsWith("vocos-22khz-univ.onnx"))
        assertTrue(matchaSpec.dataDirPath!!.endsWith("espeak-ng-data"))

        // model.onnx + tokens.txt without voices.bin must resolve as VITS, not Kokoro.
        val plainVits = tempDir.resolve("plain-vits").toFile()
        touch(plainVits, "model.onnx", "tokens.txt")
        assertEquals(
            SherpaTtsModelFamily.VITS,
            SherpaNeuralTtsSynthesizer.discoverModelSpec(plainVits)?.family,
        )

        // Empty / non-existent directories never throw and return null.
        val empty = tempDir.resolve("empty-tts").toFile().apply { mkdirs() }
        assertNull(SherpaNeuralTtsSynthesizer.discoverModelSpec(empty))
        assertNull(SherpaNeuralTtsSynthesizer.discoverModelSpec(File(tempDir.toFile(), "missing")))

        // Model root with only child directories should discover the nested Chinese model.
        val root = tempDir.resolve("models-tts").toFile()
        assertTrue(File(root, "aaa-empty").mkdirs())
        val nestedKokoro = File(root, "kokoro-zh")
        assertTrue(nestedKokoro.mkdirs())
        touch(nestedKokoro, "model.onnx", "voices.bin", "tokens.txt")
        val rootSpec = SherpaNeuralTtsSynthesizer.discoverModelSpec(root)
        assertNotNull(rootSpec)
        assertEquals(SherpaTtsModelFamily.KOKORO, rootSpec!!.family)
        assertTrue(rootSpec.modelPath.startsWith(nestedKokoro.path))
    }

    // ---------------------------------------------------------------- focal point / cover crop

    @Test
    fun focalPointCoverCropKeepsFaceHeadroomAndClampsIntoBounds() {
        // Portrait source -> square destination: full width cropped, face anchor biased upwards
        // so the top of the head is kept inside the frame.
        val portraitSquare = MediaFocalPointDetector.computeCoverCropRect(
            srcW = 1080,
            srcH = 1920,
            dstW = 720,
            dstH = 720,
            focal = FocalPoint(0.5f, 0.42f, hasFace = true),
        )
        assertEquals(1080, portraitSquare.width)
        assertEquals(1080, portraitSquare.height)
        assertEquals(0, portraitSquare.left)
        assertEquals(1080, portraitSquare.right)
        val faceCenterY = (0.42f * 1920).toInt()
        assertTrue(portraitSquare.top < faceCenterY - 320, "headroom above face: top=${portraitSquare.top}")
        assertTrue(portraitSquare.bottom > faceCenterY)
        assertTrue(portraitSquare.top < 480, "top of head (~25% height) must remain in frame")
        assertTrue(portraitSquare.right <= 1080 && portraitSquare.bottom <= 1920)

        // Landscape source -> portrait destination: horizontal crop centered around focal.x.
        val landscapePortrait = MediaFocalPointDetector.computeCoverCropRect(
            srcW = 1920,
            srcH = 1080,
            dstW = 720,
            dstH = 1280,
            focal = FocalPoint(0.35f, 0.42f, hasFace = false),
        )
        assertEquals(1080, landscapePortrait.height)
        assertEquals(608, landscapePortrait.width)
        assertEquals(0, landscapePortrait.top)
        val expectedLeft = (0.35f * 1920 - landscapePortrait.width / 2f).toInt()
        assertTrue(abs(landscapePortrait.left - expectedLeft) <= 2, "left=${landscapePortrait.left} expected≈$expectedLeft")
        assertTrue(landscapePortrait.left >= 0 && landscapePortrait.right <= 1920)

        // Out-of-range focal values are safely clamped into [0.15, 0.85] and stay in bounds.
        val clampedLeft = MediaFocalPointDetector.computeCoverCropRect(
            srcW = 1000,
            srcH = 1000,
            dstW = 1000,
            dstH = 500,
            focal = FocalPoint(-2f, 99f, hasFace = false),
        )
        assertEquals(500, clampedLeft.height)
        assertTrue(clampedLeft.top >= 0 && clampedLeft.bottom <= 1000)
        assertEquals(1000, clampedLeft.width)
        // clamped y=0.85 -> center 850 - 250 = 600, bounded to 1000-500=500.
        assertEquals(500, clampedLeft.top)
        assertEquals(0.15f, FocalPoint(-1f, 0.5f).clamped().x, 0.0001f)
        assertEquals(0.85f, FocalPoint(0.5f, 2f).clamped().y, 0.0001f)

        // Same aspect ratio keeps the whole frame; degenerate sizes return an empty rect.
        val full = MediaFocalPointDetector.computeCoverCropRect(1080, 1920, 720, 1280, FocalPoint.CENTER)
        assertEquals(CropRectInt(0, 0, 1080, 1920), full)
        assertEquals(CropRectInt(0, 0, 0, 0), MediaFocalPointDetector.computeCoverCropRect(0, 100, 10, 10, FocalPoint.CENTER))
        assertEquals(CropRectInt(0, 0, 0, 0), MediaFocalPointDetector.computeCoverCropRect(100, 100, 0, 10, FocalPoint.CENTER))
    }

    // ---------------------------------------------------------------- subtitle VAD aligner

    @Test
    fun subtitleVadAlignerSnapsToSilenceValleyAndFallsBackWhenFlat() {
        val sr = WavPcmParser.TARGET_SAMPLE_RATE
        // 2 chunks of equal length -> expected boundary 0.5; real silence valley sits at 0.50..0.60s.
        val valleyPcm = ShortArray(sr * 2) { idx ->
            val ms = idx * 1000 / sr
            if (ms in 1000 until 1200) 0 else 9000
        }
        val chunks = listOf("今天我们来介绍端侧剪辑", "然后看看静音卡点效果")
        val aligned = SubtitleVadAligner.alignChunksToPcm(chunks, valleyPcm, sr)
        assertEquals(2, aligned.size)
        assertEquals(chunks[0], aligned[0].text)
        assertEquals(chunks[1], aligned[1].text)
        assertEquals(0f, aligned[0].startProgress, 0.0001f)
        assertEquals(1f, aligned[1].endProgress, 0.0001f)
        assertEquals(aligned[0].endProgress, aligned[1].startProgress, 0.0001f)
        assertTrue(
            aligned[0].endProgress in 0.52f..0.58f,
            "boundary should snap into silence valley center (~0.55), got ${aligned[0].endProgress}",
        )

        // Three uneven chunks: valleys at 0.40 and 0.60 should be chosen over char-ratio 0.333 / 0.556.
        val multiPcm = ShortArray(sr * 2) { idx ->
            val ms = idx * 1000 / sr
            if (ms in 760 until 840 || ms in 1160 until 1240) 0 else 8000
        }
        val multi = SubtitleVadAligner.alignChunksToPcm(listOf("一二三", "四五", "六七八九"), multiPcm, sr)
        assertEquals(3, multi.size)
        assertEquals(0f, multi.first().startProgress, 0.0001f)
        assertEquals(1f, multi.last().endProgress, 0.0001f)
        assertTrue(multi[0].endProgress in 0.39f..0.41f, "first boundary=${multi[0].endProgress}")
        assertTrue(multi[1].endProgress in 0.59f..0.61f, "second boundary=${multi[1].endProgress}")
        assertTrue(multi[0].endProgress < multi[1].startProgress + 0.0001f)
        assertTrue(multi[0].endProgress <= multi[1].startProgress + 1e-4f)

        // No audio -> proportional by character count (3 : 2 : 4).
        val fallback = SubtitleVadAligner.alignChunksToPcm(listOf("一二三", "四五", "六七八九"), null, sr)
        assertEquals(3, fallback.size)
        assertEquals(3f / 9f, fallback[0].endProgress, 0.002f)
        assertEquals(5f / 9f, fallback[1].endProgress, 0.002f)

        // Flat constant energy -> fallback proportional spans, still monotonic & covering 0..1.
        val flatPcm = ShortArray(sr * 2) { 500 }
        val flat = SubtitleVadAligner.alignChunksToPcm(listOf("前半句", "后半句"), flatPcm, sr)
        assertEquals(2, flat.size)
        assertEquals(0f, flat[0].startProgress, 0.0001f)
        assertEquals(1f, flat[1].endProgress, 0.0001f)
        assertEquals(0.5f, flat[0].endProgress, 0.003f)
        assertTrue(flat[0].endProgress <= flat[1].startProgress + 1e-5f)

        // Single chunk & empty input edge cases.
        val single = SubtitleVadAligner.alignChunksToPcm(listOf("唯一一句"), valleyPcm, sr)
        assertEquals(1, single.size)
        assertEquals(0f, single.single().startProgress, 0.0001f)
        assertEquals(1f, single.single().endProgress, 0.0001f)
        assertTrue(SubtitleVadAligner.alignChunksToPcm(emptyList(), valleyPcm, sr).isEmpty())
    }

    // ---------------------------------------------------------------- 3-tier narration routing

    @Test
    fun compositeNarrationRoutesCloudNeuralLocalAndHonorsLocalOnly() {
        val cloud = RecordingSynth { inputs ->
            inputs.map { if (it == "句一") ShortArray(10) { 1 } else null }
        }
        val neural = RecordingSynth { inputs -> inputs.map { ShortArray(20) { 2 } } }
        val local = RecordingSynth { inputs -> inputs.map { ShortArray(30) { 3 } } }

        val composite = CompositeNarrationSynthesizer(cloud, local, neural)
        val merged = composite.synthesizeSlides(
            listOf("句一", "句二"),
            VideoVoiceStyle.WARM_NARRATOR,
            localOnly = false,
        ) { false }
        assertEquals(2, merged.size)
        assertEquals(10, merged[0]?.size)
        assertEquals(20, merged[1]?.size)
        assertEquals(1, cloud.calls.size)
        assertEquals(listOf("句一", "句二"), cloud.calls[0].inputs)
        assertFalse(cloud.calls[0].localOnly)
        assertEquals(1, neural.calls.size)
        assertEquals(listOf("句二"), neural.calls[0].inputs)
        assertTrue(neural.calls[0].localOnly)
        assertTrue(local.calls.isEmpty(), "local TTS must not run when neural voice already filled")

        // Cloud fails everything, neural only fills the first missing slide, local fills the rest.
        val failingCloud = RecordingSynth { inputs -> inputs.map { null } }
        val partialNeural = RecordingSynth { inputs ->
            inputs.mapIndexed { idx, _ -> if (idx == 0) ShortArray(21) { 4 } else null }
        }
        val local2 = RecordingSynth { inputs -> inputs.map { ShortArray(31) { 5 } } }
        val composite2 = CompositeNarrationSynthesizer(failingCloud, local2, partialNeural)
        val merged2 = composite2.synthesizeSlides(listOf("甲", "乙", "丙"), VideoVoiceStyle.CRISP_HOST, localOnly = false) { false }
        assertEquals(21, merged2[0]?.size)
        assertEquals(31, merged2[1]?.size)
        assertEquals(31, merged2[2]?.size)
        assertEquals(listOf("甲", "乙", "丙"), partialNeural.calls.single().inputs)
        assertEquals(listOf("乙", "丙"), local2.calls.single().inputs)

        // localOnly=true must never touch the cloud tier, even when neural fills everything.
        val forbiddenCloud = RecordingSynth { throw AssertionError("cloud must not be called when localOnly=true") }
        val neuralAll = RecordingSynth { inputs -> inputs.map { ShortArray(22) { 6 } } }
        val local3 = RecordingSynth { inputs -> inputs.map { ShortArray(33) { 7 } } }
        val localOnlyResult = CompositeNarrationSynthesizer(forbiddenCloud, local3, neuralAll)
            .synthesizeSlides(listOf("保密句"), VideoVoiceStyle.WARM_NARRATOR, localOnly = true) { false }
        assertEquals(22, localOnlyResult.single()?.size)
        assertTrue(forbiddenCloud.calls.isEmpty())
        assertTrue(local3.calls.isEmpty())
        assertEquals(listOf("保密句"), neuralAll.calls.single().inputs)
        assertTrue(neuralAll.calls.single().localOnly)

        // Backward-compatible 2-arg constructor still routes cloud -> local.
        val localStub = RecordingSynth { inputs -> inputs.map { ShortArray(44) { 8 } } }
        val legacyComposite = CompositeNarrationSynthesizer(RecordingSynth { inputs -> inputs.map { null } }, localStub)
        assertEquals(44, legacyComposite.synthesizeSlides(listOf("句子"), VideoVoiceStyle.WARM_NARRATOR, localOnly = false) { false }.single()?.size)

        // SILENT style short-circuits all tiers.
        val silentCloud = RecordingSynth { inputs -> inputs.map { ShortArray(1) } }
        val silentNeural = RecordingSynth { inputs -> inputs.map { ShortArray(1) } }
        val silentLocal = RecordingSynth { inputs -> inputs.map { ShortArray(1) } }
        val silent = CompositeNarrationSynthesizer(silentCloud, silentLocal, silentNeural)
            .synthesizeSlides(listOf("句子"), VideoVoiceStyle.SILENT, localOnly = false) { false }
        assertNull(silent.single())
        assertTrue(silentCloud.calls.isEmpty() && silentNeural.calls.isEmpty() && silentLocal.calls.isEmpty())
    }

    // ---------------------------------------------------------------- J-Cut alignment + frame RMS envelope

    @Test
    fun assembleAlignedPcmTrackSupportsJcutSoftOverlapAndFrameRmsEnvelope() {
        val sr = WavPcmParser.TARGET_SAMPLE_RATE
        val slide0 = ShortArray(sr) { 12_000 }
        val slide1 = ShortArray(sr) { 8_000 }
        // Requested 1000ms slides; audio 1000ms + 250ms tail pad => each segment is 1250ms.
        val expectedDurations = listOf(1_250L, 1_250L)
        val segmentSamples = sr * 1250 / 1000

        val baseline = WavPcmParser.assembleAlignedPcmTrack(
            requestedDurationsMs = listOf(1_000L, 1_000L),
            slideAudioPcm = listOf(slide0, slide1),
            jCutLeadMs = 0L,
        )
        assertEquals(expectedDurations, baseline.slideDurationsMs)
        assertEquals(segmentSamples * 2, baseline.pcmSamples.size)
        assertEquals(12_000.toShort(), baseline.pcmSamples[0])
        assertEquals(8_000.toShort(), baseline.pcmSamples[segmentSamples], "jCutLeadMs=0 keeps original slide boundary")

        val jcut = WavPcmParser.assembleAlignedPcmTrack(
            requestedDurationsMs = listOf(1_000L, 1_000L),
            slideAudioPcm = listOf(slide0, slide1),
            jCutLeadMs = 300L,
        )
        assertEquals(expectedDurations, jcut.slideDurationsMs, "J-Cut must not alter slide durations")
        assertEquals(baseline.pcmSamples.size, jcut.pcmSamples.size)
        val leadSamples = sr * 300 / 1000
        val shiftedStart = segmentSamples - leadSamples
        assertEquals(20_000.toShort(), jcut.pcmSamples[shiftedStart], "next slide narration starts 300ms early over previous tail")
        assertEquals(12_000.toShort(), jcut.pcmSamples[shiftedStart - 1])
        assertEquals(20_000.toShort(), jcut.pcmSamples[sr - 100], "overlap softly sums previous + next narration")
        assertEquals(8_000.toShort(), jcut.pcmSamples[sr + 1], "after previous audio ends only the early narration remains")
        assertEquals(8_000.toShort(), jcut.pcmSamples[segmentSamples + 100])
        assertEquals(0.toShort(), jcut.pcmSamples[shiftedStart + sr], "shifted narration finishes early inside next slide")

        // Loud overlap must soft-limit instead of wrapping/clipping hard at Short.MAX_VALUE.
        val loud0 = ShortArray(sr) { 30_000 }
        val loud1 = ShortArray(sr) { 30_000 }
        val loudJcut = WavPcmParser.assembleAlignedPcmTrack(listOf(1_000L, 1_000L), listOf(loud0, loud1), jCutLeadMs = 300L)
        val overlapSample = loudJcut.pcmSamples[sr - 100].toInt()
        assertTrue(overlapSample in 20_000..32_766, "soft mix expected, got $overlapSample")
        assertTrue(loudJcut.pcmSamples.all { abs(it.toInt()) < 32_767 })

        // Per-frame RMS envelope: first half silent, second half loud.
        val envelopePcm = ShortArray(1_000) { if (it < 500) 0 else 16_000 }
        val envelope = WavPcmParser.computeFrameRmsEnvelope(envelopePcm, 10)
        assertEquals(10, envelope.size)
        for (i in 0 until 5) assertEquals(0f, envelope[i], 0.0001f)
        for (i in 5 until 10) assertTrue(envelope[i] > 0.95f, "frame $i should be near 1.0 but was ${envelope[i]}")
        assertEquals(1f, envelope.maxOrNull() ?: 0f, 0.0001f)
        assertTrue(envelope.all { it in 0f..1f })
        assertTrue(WavPcmParser.computeFrameRmsEnvelope(ShortArray(0), 4).all { it == 0f })
        assertEquals(0, WavPcmParser.computeFrameRmsEnvelope(envelopePcm, 0).size)
    }

    // ---------------------------------------------------------------- procedural audio upgrades

    @Test
    fun proceduralAudioHasFourActArcDeterministicWhooshAndSafeAmbientMix() {
        val sr = WavPcmParser.TARGET_SAMPLE_RATE
        val bgm = ProceduralAudioSynth.synthesizeBgm(VideoBgmMood.LOFI_RHODES, 12_000L, sr)
        assertEquals(sr * 12, bgm.size)
        val introRms = windowRms(bgm, sr, 100, 1_680)      // 0%..14% gentle intro
        val buildRms = windowRms(bgm, sr, 1_680, 6_600)    // 14%..55% rhythmic build
        val climaxRms = windowRms(bgm, sr, 6_600, 9_840)   // 55%..82% climax
        val outroTailRms = windowRms(bgm, sr, 11_800, 11_950) // tail end of 82%..100% warm outro fade
        assertTrue(introRms > 0.004, "intro should still be audible, rms=$introRms")
        assertTrue(climaxRms > introRms * 1.05, "climax($climaxRms) should exceed intro($introRms)")
        assertTrue(buildRms > introRms, "build($buildRms) should exceed intro($introRms)")
        assertTrue(outroTailRms < climaxRms * 0.5, "tail($outroTailRms) should fade below climax($climaxRms)")

        for (mood in listOf(VideoBgmMood.LOFI_RHODES, VideoBgmMood.WARM_PIANO, VideoBgmMood.TECH_PULSE)) {
            val short = ProceduralAudioSynth.synthesizeBgm(mood, 3_000L, sr)
            assertEquals(sr * 3, short.size, "mood=$mood")
            assertTrue(short.any { abs(it.toInt()) > 50 }, "mood=$mood must be non-silent")
            assertTrue(short.all { abs(it.toInt()) < 32_767 })
        }
        assertEquals(0, ProceduralAudioSynth.synthesizeBgm(VideoBgmMood.NONE, 3_000L, sr).size)

        // Deterministic whoosh + sub-boom accent, volume tightly capped.
        val accentA = FloatArray(sr * 2)
        val accentB = FloatArray(sr * 2)
        ProceduralAudioSynth.addTransitionAccents(accentA, listOf(1_000L), sr)
        ProceduralAudioSynth.addTransitionAccents(accentB, listOf(1_000L), sr)
        assertArrayEquals(accentA, accentB, 0.000001f)
        val peak = accentA.maxOf { abs(it) }
        assertTrue(peak > 0.01f && peak < 0.20f, "accent peak should be audible but gentle, was $peak")
        assertEquals(0f, accentA[sr * 600 / 1000], 0.000001f, "no accent energy before boundary-130ms")
        assertTrue(abs(accentA[sr * 1_100 / 1000]) > 0.005f, "sub-boom body should be present after boundary")

        // Ambient-only mix: ambient bed is preserved at clipAmbientGain through soft limiter.
        val ambient = ShortArray(sr) { 20_000 }
        val ambientOnly = ProceduralAudioSynth.mixVoiceBgmAndClipAudio(
            ShortArray(0), ShortArray(0), ambient, emptyList(), sr, 0.25f,
        )
        assertEquals(sr, ambientOnly.size)
        val expectedAmbient = tanh(20_000.0 / 32_768.0 * 0.25 * 1.08) * 31_000.0
        assertTrue(abs(ambientOnly[100].toDouble() - expectedAmbient) < 400.0, "sample=${ambientOnly[100]} expected≈$expectedAmbient")
        val mutedAmbient = ProceduralAudioSynth.mixVoiceBgmAndClipAudio(
            ShortArray(0), ShortArray(0), ambient, emptyList(), sr, 0f,
        )
        assertTrue(mutedAmbient.all { it.toInt() == 0 })

        // Full mix: voice + BGM + ambient + accents never wraps/clips.
        val voice = ShortArray(sr * 2) { if (it >= sr) 28_000 else 0 }
        val loudBgm = ShortArray(sr * 2) { 28_000 }
        val loudAmbient = ShortArray(sr * 2) { 22_000 }
        val mixed = ProceduralAudioSynth.mixVoiceBgmAndClipAudio(
            voice, loudBgm, loudAmbient, listOf(500L, 1_500L), sr, 0.25f,
        )
        assertEquals(sr * 2, mixed.size)
        assertTrue(mixed.any { it.toInt() != 0 })
        assertTrue(mixed.all { abs(it.toInt()) <= 31_001 }, "tanh soft limiter must cap output without clipping")
    }

    // ---------------------------------------------------------------- MediaCodec decoder fast path

    @Test
    fun mediaCodecAudioDecoderParsesWavFastPathAndTrims(@TempDir tempDir: Path) {
        val sr = WavPcmParser.TARGET_SAMPLE_RATE
        val pcm = ShortArray(sr) { 1_000 }
        val wav = pcmWavBytes(pcm, sr)

        val decoded = MediaCodecAudioDecoder.decodeBytes(wav)
        assertNotNull(decoded)
        val decodedOut = decoded!!
        assertEquals(sr, decodedOut.size)
        assertTrue(decodedOut.all { it.toInt() == 1_000 })

        val trimmed = MediaCodecAudioDecoder.decodeBytes(
            bytes = wav,
            tempDir = tempDir.toFile(),
            mimeHint = "audio/wav; charset=binary",
            trimStartMs = 100L,
            trimEndMs = 300L,
        )
        assertNotNull(trimmed)
        val trimmedOut = trimmed!!
        assertEquals(sr * 200 / 1000, trimmedOut.size)
        assertTrue(trimmedOut.all { it.toInt() == 1_000 })

        // 22.05 kHz WAV is resampled to 44.1 kHz mono by the pure-Kotlin parser.
        val lowRateWav = pcmWavBytes(ShortArray(22_050) { 500 }, 22_050)
        val resampled = MediaCodecAudioDecoder.decodeBytes(lowRateWav)
        assertNotNull(resampled)
        assertEquals(sr, resampled!!.size)

        assertNull(MediaCodecAudioDecoder.decodeBytes(ByteArray(0)))
        assertNull(MediaCodecAudioDecoder.decodeBytes(ByteArray(64) { 7 }), "garbage bytes return null, never throw")
        assertNull(
            MediaCodecAudioDecoder.decodeBytes(byteArrayOf(1, 2, 3, 4), tempDir = tempDir.toFile(), mimeHint = "audio/wav"),
            "invalid WAV payload hint returns null",
        )
        val tooBig = ByteArray(MediaCodecAudioDecoder.MAX_DECODE_BYTES + 1)
        assertNull(MediaCodecAudioDecoder.decodeBytes(tooBig))

        val directTrim = MediaCodecAudioDecoder.trimPcm16(ShortArray(1_000) { 3 }, 1_000, 100L, 300L)
        assertEquals(200, directTrim!!.size)
        assertNull(MediaCodecAudioDecoder.trimPcm16(ShortArray(10), 1_000, 5L, 5L))
    }

    // ---------------------------------------------------------------- asset repository upgrade

    @Test
    fun videoAssetRepositoryMigratesLegacySchemaSupportsVideoClipsAndEvictsPosters(@TempDir tempDir: Path) {
        val assetsDir = File(tempDir.toFile(), "assets").apply { mkdirs() }
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            // Simulate an old schema (no media_kind / duration / focal / poster columns) with a legacy row.
            val legacyFile = File(assetsDir, "legacy.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            sqlite.transaction {
                execute(
                    """CREATE TABLE video_studio_assets (
                        asset_id TEXT PRIMARY KEY NOT NULL,
                        label TEXT NOT NULL,
                        file_path TEXT NOT NULL,
                        width_px INTEGER NOT NULL,
                        height_px INTEGER NOT NULL,
                        orientation TEXT NOT NULL,
                        file_size_bytes INTEGER NOT NULL,
                        sha256 TEXT NOT NULL,
                        created_at_ms INTEGER NOT NULL
                    )""",
                )
                execute(
                    "INSERT INTO video_studio_assets VALUES ('legacy_1', '旧照片', ?, 1080, 1920, 'PORTRAIT', 4, 'abcd', 10)",
                    listOf(legacyFile.path),
                )
            }

            var clock = 100L
            val repo = VideoAssetRepository(sqlite, assetsDir = assetsDir, maxAssets = 3, nowMs = { ++clock })
            // Migration is idempotent and old rows read back with safe defaults.
            VideoAssetRepository(sqlite, assetsDir = assetsDir, maxAssets = 3, nowMs = { ++clock })
            val legacy = repo.get("legacy_1")
            assertNotNull(legacy)
            assertEquals(AssetMediaKind.PHOTO, legacy!!.mediaKind)
            assertEquals(0L, legacy.durationMs)
            assertEquals(0.5f, legacy.focalX, 0.0001f)
            assertEquals(0.42f, legacy.focalY, 0.0001f)
            assertNull(legacy.posterPath)

            val image = repo.storeSanitizedImageBytes(byteArrayOf(5, 6, 7), "新照片", 1080, 1920)!!
            val video = repo.storeSanitizedVideoClipBytes(
                mp4Bytes = byteArrayOf(9, 8, 7, 6),
                label = "实拍片段",
                widthPx = 1920,
                heightPx = 1080,
                durationMs = 12_345L,
                focalX = 0.99f,
                focalY = 0.01f,
            )
            assertNotNull(video)
            assertEquals(AssetMediaKind.VIDEO_CLIP, video!!.mediaKind)
            assertEquals(12_345L, video.durationMs)
            assertEquals(AssetOrientation.LANDSCAPE, video.orientation)
            assertEquals(0.85f, video.focalX, 0.0001f, "focalX clamps to [0.15, 0.85]")
            assertEquals(0.15f, video.focalY, 0.0001f, "focalY clamps to [0.15, 0.85]")
            assertNull(video.posterPath)
            assertTrue(File(video.filePath).isFile)

            // Mixed media persisted together, newest first.
            val listed = repo.list(limit = 10).map { it.assetId }
            assertEquals(listOf(video.assetId, image.assetId, "legacy_1"), listed)
            assertEquals(1, repo.list(limit = 10).count { it.mediaKind == AssetMediaKind.VIDEO_CLIP })

            // Bounds: empty bytes, zero dims, >60s duration and >40MB payload are rejected.
            assertNull(repo.storeSanitizedVideoClipBytes(ByteArray(0), "空", 1080, 1920, 1_000L))
            assertNull(repo.storeSanitizedVideoClipBytes(byteArrayOf(1), "零宽", 0, 1920, 1_000L))
            assertNull(repo.storeSanitizedVideoClipBytes(byteArrayOf(1), "超长", 1080, 1920, 60_001L))
            val okAtLimit = repo.storeSanitizedVideoClipBytes(byteArrayOf(1, 2), "刚好60秒", 1080, 1920, 60_000L)
            assertNotNull(okAtLimit)
            val oversized = ByteArray(VideoAssetRepository.MAX_VIDEO_CLIP_BYTES + 1)
            assertNull(repo.storeSanitizedVideoClipBytes(oversized, "超大", 1080, 1920, 1_000L))
            repo.delete(okAtLimit!!.assetId)

            // Deleting a video clip removes both the MP4 and its poster frame from the sandbox.
            val poster = File(assetsDir, "poster_manual.jpg").apply { writeBytes(byteArrayOf(4, 3)) }
            val clipFile = File(assetsDir, "clip_manual.mp4").apply { writeBytes(byteArrayOf(1, 2)) }
            repo.upsert(
                VideoMediaAsset(
                    assetId = "clip_poster_1",
                    label = "带海报片段",
                    filePath = clipFile.path,
                    widthPx = 1080,
                    heightPx = 1920,
                    orientation = AssetOrientation.PORTRAIT,
                    fileSizeBytes = 2,
                    sha256 = "deadbeef",
                    createdAtMs = 5_000L,
                    mediaKind = AssetMediaKind.VIDEO_CLIP,
                    durationMs = 4_000L,
                    focalX = 0.5f,
                    focalY = 0.42f,
                    posterPath = poster.path,
                ),
            )
            assertTrue(repo.delete("clip_poster_1"))
            assertFalse(poster.exists())
            assertFalse(clipFile.exists())

            // Eviction over maxAssets also cleans the evicted clip's poster.
            val evictDir = File(tempDir.toFile(), "evict_assets").apply { mkdirs() }
            val evictRepo = VideoAssetRepository(sqlite, assetsDir = evictDir, maxAssets = 2, nowMs = { ++clock })
            val poster2 = File(evictDir, "poster_evict.jpg").apply { writeBytes(byteArrayOf(1)) }
            val clip2 = File(evictDir, "clip_evict.mp4").apply { writeBytes(byteArrayOf(2)) }
            evictRepo.upsert(
                VideoMediaAsset(
                    assetId = "evict_1",
                    label = "将被淘汰",
                    filePath = clip2.path,
                    widthPx = 1920,
                    heightPx = 1080,
                    orientation = AssetOrientation.LANDSCAPE,
                    fileSizeBytes = 1,
                    sha256 = "x",
                    createdAtMs = 1L,
                    mediaKind = AssetMediaKind.VIDEO_CLIP,
                    durationMs = 1_000L,
                    posterPath = poster2.path,
                ),
            )
            evictRepo.storeSanitizedImageBytes(byteArrayOf(1), "图A", 800, 800)
            evictRepo.storeSanitizedImageBytes(byteArrayOf(2), "图B", 800, 800)
            assertNull(evictRepo.get("evict_1"))
            assertFalse(poster2.exists())
            assertFalse(clip2.exists())
        }
    }

    // ---------------------------------------------------------------- helpers

    private class RecordingSynth(
        private val responder: (List<String>) -> List<ShortArray?>,
    ) : NarrationSynthesizer {
        data class Call(val inputs: List<String>, val style: VideoVoiceStyle, val localOnly: Boolean)

        val calls = mutableListOf<Call>()

        override fun synthesizeSlides(narrations: List<String>, isCancelled: () -> Boolean): List<ShortArray?> =
            synthesizeSlides(narrations, VideoVoiceStyle.WARM_NARRATOR, localOnly = false, isCancelled = isCancelled)

        override fun synthesizeSlides(
            narrations: List<String>,
            voiceStyle: VideoVoiceStyle,
            localOnly: Boolean,
            isCancelled: () -> Boolean,
        ): List<ShortArray?> {
            calls += Call(narrations.toList(), voiceStyle, localOnly)
            return responder(narrations)
        }
    }

    private fun pcmWavBytes(pcm: ShortArray, sampleRate: Int, channels: Int = 1): ByteArray {
        val dataSize = pcm.size * channels * 2
        val out = ByteArrayOutputStream(44 + dataSize)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(sampleRate * channels * 2)
        header.putShort((channels * 2).toShort())
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)
        out.write(header.array())
        val data = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
        for (i in pcm.indices) {
            repeat(channels) { data.putShort(pcm[i]) }
        }
        out.write(data.array())
        return out.toByteArray()
    }

    private fun windowRms(pcm: ShortArray, sampleRate: Int, startMs: Int, endMs: Int): Double {
        val start = ((sampleRate.toLong() * startMs) / 1000L).toInt().coerceIn(0, pcm.size)
        val end = ((sampleRate.toLong() * endMs) / 1000L).toInt().coerceIn(start, pcm.size)
        if (end <= start) return 0.0
        var sum = 0.0
        for (i in start until end) {
            val v = pcm[i].toDouble() / 32_768.0
            sum += v * v
        }
        return sqrt(sum / (end - start).toDouble())
    }
}