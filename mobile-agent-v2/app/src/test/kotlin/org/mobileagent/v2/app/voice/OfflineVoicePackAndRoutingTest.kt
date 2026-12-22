package org.mobileagent.v2.app.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.ui.input.OfflineAsrConfig
import org.mobileagent.v2.app.ui.input.OfflineAsrRoutingMode
import org.mobileagent.v2.app.voice.plugins.AsrEngineRoutingPolicy
import org.mobileagent.v2.app.voice.plugins.AsrEngineRoutingPolicy.InitialChoice
import org.mobileagent.v2.app.voice.plugins.OfflineAsrModelType
import org.mobileagent.v2.app.voice.plugins.OfflinePackAvailability
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackCatalog
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackDescriptor
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackFile
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackInstallState
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackManager
import org.mobileagent.v2.app.voice.plugins.AsrHotwordsFormatter
import org.mobileagent.v2.app.voice.plugins.AsrTextPostProcessor
import org.mobileagent.v2.app.voice.plugins.CascadeAsrConfig
import org.mobileagent.v2.app.voice.plugins.CorrectionRule
import org.mobileagent.v2.app.voice.plugins.InstalledOfflineVoicePack
import org.mobileagent.v2.app.voice.plugins.NativeLoadCrashSentinel
import org.mobileagent.v2.app.voice.plugins.SherpaOnnxAsrEngine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executor
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OfflineVoicePackAndRoutingTest {

    @Test
    fun `post processor strips tags parses bounded rules and applies literal non cascading replacements`() {
        assertEquals("你好 世界", AsrTextPostProcessor.stripControlTags("<|zh|> 你好  <|HAPPY|> 世界<|/s|>"))
        val delimiterRules = AsrTextPostProcessor.parseCorrectionRules(
            """# custom
                |错=对
                |甲=>乙
                |丙->丁
                |戊：己
                |same=same
                |=empty-source
                |""".trimMargin(),
        )
        assertTrue(delimiterRules.any { it == CorrectionRule("错", "对") })
        assertTrue(delimiterRules.any { it == CorrectionRule("甲", "乙") })
        assertTrue(delimiterRules.any { it == CorrectionRule("丙", "丁") })
        assertTrue(delimiterRules.any { it == CorrectionRule("戊", "己") })
        val rules = AsrTextPostProcessor.parseCorrectionRules((0..105).joinToString("\n") {
            "${(0x4e00 + it).toChar()}=词正$it"
        })
        assertEquals(100, rules.size)
        val nonCascading = AsrTextPostProcessor.parseCorrectionRules("a->ab\nab->c")
        assertEquals("ab", AsrTextPostProcessor.applyCorrections("a", nonCascading))
    }

    @Test
    fun `finalize text falls back to pass one when pass two is empty or only tags`() {
        val rules = listOf(CorrectionRule("错", "对"))
        assertEquals("对的", AsrTextPostProcessor.finalizeText("", "错的", rules))
        assertEquals("对的", AsrTextPostProcessor.finalizeText("<|zh|><|HAPPY|>", "错的", rules))
    }

    @Test
    fun `offline config defaults and correction length normalization are stable`() {
        val config = OfflineAsrConfig(customCorrectionsRaw = "x".repeat(5000)).normalized()
        assertFalse(config.twoPassEnabled)
        assertTrue(config.noiseSuppressionEnabled)
        assertEquals(4096, config.customCorrectionsRaw.length)
    }

    @Test
    fun `two pass manager requires both intact packs and invalidates runtime when toggled`(@TempDir tempDir: File) {
        val paraformer = OfflineVoicePackCatalog.byId(OfflineVoicePackCatalog.PACK_STREAMING_PARAFORMER)!!
        val senseVoice = OfflineVoicePackCatalog.byId(OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL)!!
        var config = OfflineAsrConfig()
        val mutated = mutableListOf<String>()
        val manager = OfflineVoicePackManager(
            storageRoot = tempDir,
            catalog = listOf(paraformer, senseVoice),
            loadConfig = { config },
            saveConfig = { config = it },
            systemOnDeviceProbe = { false },
            executor = Executor { it.run() },
            onBeforePackMutated = { mutated += it },
        )
        fun install(descriptor: OfflineVoicePackDescriptor) {
            val directory = File(tempDir, descriptor.id)
            assertTrue(directory.mkdirs())
            descriptor.files.forEach { File(directory, it.fileName).writeBytes(byteArrayOf(1)) }
        }

        install(paraformer)
        manager.setTwoPassEnabled(true)
        assertFalse(manager.snapshot().isTwoPassReady)
        assertNull(manager.twoPassPacks())
        install(senseVoice)
        val pair = manager.twoPassPacks()
        assertTrue(manager.snapshot().isTwoPassReady)
        assertEquals(paraformer.id, pair?.first?.descriptor?.id)
        assertEquals(senseVoice.id, pair?.second?.descriptor?.id)
        manager.setTwoPassEnabled(false)
        assertEquals(listOf(paraformer.id, paraformer.id), mutated)
    }

    @Test
    fun `default VAD silence is tuned to nine tenths second`() {
        assertEquals(0.9f, SherpaOnnxAsrEngine.VAD_MIN_SILENCE_DEFAULT_SEC)
        assertEquals(0.8f, SherpaOnnxAsrEngine.STREAMING_ENDPOINT_SILENCE_DEFAULT_SEC)
        assertEquals(1_200L, CascadeAsrConfig.MINIMUM_INPUT_MS)
        assertEquals(2_000L, CascadeAsrConfig.COMPLETE_SILENCE_MS)
    }

    @Test
    fun `phonetic correction fixes homophones across family terms custom targets and app aliases without cascading`() {
        val fuzzy: (String) -> List<String> = { ch ->
            when (ch) {
                "鞋", "协" -> listOf("xie")
                "盒", "和" -> listOf("he")
                "医", "衣", "一" -> listOf("yi")
                "院" -> listOf("yuan")
                "大" -> listOf("da")
                "吕", "女" -> listOf("lv")
                "儿" -> listOf("er")
                "微" -> listOf("wei")
                "性", "信" -> listOf("xin")
                "息" -> listOf("xi")
                "打" -> listOf("da")
                "开" -> listOf("kai")
                "帮" -> listOf("bang")
                "我" -> listOf("wo")
                "去" -> listOf("qu")
                "找" -> listOf("zhao")
                "单" -> listOf("dan")
                "词" -> listOf("ci")
                else -> emptyList()
            }
        }
        val explicit = listOf("协和医院", "一院", "大女儿")
        val appAndCommon = listOf("微信", "信息") // "信息" is generic and must be ignored unless explicit

        val hit1 = AsrTextPostProcessor.applyPhoneticTerms("去鞋盒医院。", explicit, appAndCommon, fuzzy)
        assertTrue(hit1.corrected)
        assertEquals("去协和医院。", hit1.text)

        val hit2 = AsrTextPostProcessor.applyPhoneticTerms("帮我打开微性, 找大吕儿", explicit, appAndCommon, fuzzy)
        assertTrue(hit2.corrected)
        assertEquals("帮我打开微信, 找大女儿", hit2.text)

        // Exact match is not flagged as corrected; generic app term "信息" is not rewritten.
        val exact = AsrTextPostProcessor.applyPhoneticTerms("去协和医院，看信息", explicit, appAndCommon, fuzzy)
        assertFalse(exact.corrected)
        assertEquals("去协和医院，看信息", exact.text)

        // Single-char terms are ignored.
        val singleIgnored = AsrTextPostProcessor.applyPhoneticTerms("去衣院", listOf("一"), emptyList(), fuzzy)
        assertFalse(singleIgnored.corrected)
        assertEquals("去衣院", singleIgnored.text)
    }

    @Test
    fun `hotwords formatter filters OOV tokens deduplicates and computes stable digest`() {
        val validTokens = setOf("协", "和", "医", "院", "微", "信", "大", "女", "儿")
        val formatted = AsrHotwordsFormatter.formatForTokenSet(
            terms = listOf("协和医院", "协和医院", "微信", "缺失词Z", "单", "大女儿"),
            validTokens = validTokens,
            score = 2.0f,
            maxTerms = 100,
        )
        assertEquals(
            "协 和 医 院 :2.0\n微 信 :2.0\n大 女 儿 :2.0",
            formatted,
        )
        assertEquals(AsrHotwordsFormatter.digestFor(formatted), AsrHotwordsFormatter.digestFor(formatted))
        assertEquals("empty", AsrHotwordsFormatter.digestFor("   "))
    }

    @Test
    fun `dual model catalog exposes Paraformer SenseVoice and Zipformer+Punct with valid SHA-256 digests and mirrors`() {
        assertEquals(3, OfflineVoicePackCatalog.ALL.size)
        val paraformer = OfflineVoicePackCatalog.byId(OfflineVoicePackCatalog.PACK_STREAMING_PARAFORMER)
        val senseVoice = OfflineVoicePackCatalog.byId(OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL)
        val zipformer = OfflineVoicePackCatalog.byId(OfflineVoicePackCatalog.PACK_STREAMING_ZIPFORMER)
        assertNotNull(paraformer)
        assertNotNull(senseVoice)
        assertNotNull(zipformer)
        assertEquals(OfflineAsrModelType.STREAMING_PARAFORMER, paraformer!!.modelType)
        assertEquals(OfflineAsrModelType.OFFLINE_SENSE_VOICE, senseVoice!!.modelType)
        assertEquals(OfflineAsrModelType.STREAMING_ZIPFORMER_PUNCT, zipformer!!.modelType)
        assertEquals(5, zipformer.files.size)
        for (pack in OfflineVoicePackCatalog.ALL) {
            assertTrue(pack.files.size >= 3, "Expected at least 3 files for ${pack.id}")
            for (file in pack.files) {
                assertEquals(64, file.sha256.length, "Expected 64-char SHA-256 for ${file.fileName}")
                assertTrue(file.expectedBytes > 0L)
                assertTrue(file.urls.size >= 2, "Expected mirror fallback URLs for ${file.fileName}")
            }
        }
        val vadSpec = senseVoice.files.first { it.fileName == "silero_vad.onnx" }
        assertTrue(vadSpec.matchesDigest(vadSpec.sha256))
        assertTrue(vadSpec.matchesDigest("9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"))
    }

    @Test
    fun `manager handles download mirror failover, SHA-256 verification, dual coexistence, active switching, persistence and cleanup`(@TempDir tempDir: File) {
        val encBytes = "paraformer-encoder-payload".toByteArray()
        val decBytes = "paraformer-decoder-payload".toByteArray()
        val tokBytes = "tokens-paraformer".toByteArray()
        val svBytes = "sensevoice-model-payload".toByteArray()
        val vadBytes = "silero-vad-payload".toByteArray()

        val packA = OfflineVoicePackDescriptor(
            id = "paraformer-test",
            displayName = "Paraformer Test",
            badge = "streaming",
            summary = "test",
            modelType = OfflineAsrModelType.STREAMING_PARAFORMER,
            approxDiskMb = 1,
            approxRamMb = "150 MB",
            files = listOf(
                OfflineVoicePackFile("encoder.int8.onnx", sha256(encBytes), encBytes.size.toLong(), listOf("https://mirror1/enc", "https://mirror2/enc")),
                OfflineVoicePackFile("decoder.int8.onnx", sha256(decBytes), decBytes.size.toLong(), listOf("https://mirror2/dec")),
                OfflineVoicePackFile("tokens.txt", sha256(tokBytes), tokBytes.size.toLong(), listOf("https://mirror2/tok")),
            ),
        )
        val packB = OfflineVoicePackDescriptor(
            id = "sensevoice-test",
            displayName = "SenseVoice Test",
            badge = "offline",
            summary = "test",
            modelType = OfflineAsrModelType.OFFLINE_SENSE_VOICE,
            approxDiskMb = 2,
            approxRamMb = "400 MB",
            files = listOf(
                OfflineVoicePackFile("model.int8.onnx", sha256(svBytes), svBytes.size.toLong(), listOf("https://mirror2/sv")),
                OfflineVoicePackFile("tokens.txt", sha256(tokBytes), tokBytes.size.toLong(), listOf("https://mirror2/tok")),
                OfflineVoicePackFile("silero_vad.onnx", sha256(vadBytes), vadBytes.size.toLong(), listOf("https://mirror2/vad")),
            ),
        )

        var persistedConfig = OfflineAsrConfig()
        val mutatedPacks = mutableListOf<String>()
        val directExecutor = Executor { it.run() }

        fun createManager(streamMap: Map<String, ByteArray>): OfflineVoicePackManager = OfflineVoicePackManager(
            storageRoot = File(tempDir, "offline-asr"),
            catalog = listOf(packA, packB),
            loadConfig = { persistedConfig },
            saveConfig = { persistedConfig = it },
            systemOnDeviceProbe = { false },
            downloadStreamOpener = { url ->
                val data = streamMap[url] ?: throw IOException("mirror unreachable: $url")
                ByteArrayInputStream(data)
            },
            executor = directExecutor,
            onBeforePackMutated = { mutatedPacks += it },
        )

        // Start at 0 MB, AUTO_FALLBACK default.
        val mgr = createManager(
            mapOf(
                "https://mirror2/enc" to encBytes, // mirror1 intentionally fails to verify failover!
                "https://mirror2/dec" to decBytes,
                "https://mirror2/tok" to tokBytes,
                "https://mirror2/sv" to svBytes,
                "https://mirror2/vad" to vadBytes,
            ),
        )
        val initialSnap = mgr.snapshot()
        assertEquals(OfflineAsrRoutingMode.AUTO_FALLBACK, initialSnap.routingMode)
        assertNull(initialSnap.activePackId)
        assertEquals(0L, initialSnap.totalInstalledBytes)
        assertEquals(OfflinePackAvailability.NOT_INSTALLED_ZERO_MB, mgr.probe(Locale.SIMPLIFIED_CHINESE).sherpaOnnxAsr)

        // Download packA -> mirror1 fails, mirror2 succeeds -> auto-selected as activePackId, routing stays AUTO_FALLBACK!
        assertTrue(mgr.startDownload(packA.id))
        val afterA = mgr.snapshot()
        assertEquals(packA.id, afterA.activePackId)
        assertEquals(OfflineAsrRoutingMode.AUTO_FALLBACK, afterA.routingMode)
        assertTrue(afterA.packStates[packA.id] is OfflineVoicePackInstallState.Installed)
        assertTrue(afterA.packStates[packB.id] is OfflineVoicePackInstallState.NotInstalled)
        assertEquals(OfflinePackAvailability.INSTALLED_READY, mgr.probe(Locale.SIMPLIFIED_CHINESE).sherpaOnnxAsr)

        // Download packB -> coexists with packA; packA remains active until user switches.
        assertTrue(mgr.startDownload(packB.id))
        assertEquals(packA.id, mgr.snapshot().activePackId)
        assertEquals(listOf(packA.id, packB.id), mgr.snapshot().installedPackIds)

        // User switches active local model to packB and toggles LOCAL_FIRST.
        assertTrue(mgr.setActivePack(packB.id))
        mgr.setRoutingMode(OfflineAsrRoutingMode.LOCAL_FIRST)
        assertEquals(packB.id, mgr.snapshot().activePackId)
        assertEquals(OfflineAsrRoutingMode.LOCAL_FIRST, mgr.snapshot().routingMode)

        // Simulate app restart with fresh manager reading same disk + persistedConfig.
        val restarted = createManager(emptyMap())
        assertEquals(packB.id, restarted.snapshot().activePackId)
        assertEquals(OfflineAsrRoutingMode.LOCAL_FIRST, restarted.snapshot().routingMode)
        assertEquals(listOf(packA.id, packB.id), restarted.snapshot().installedPackIds)

        // Delete active packB -> automatically falls back to still-installed packA.
        assertTrue(restarted.deletePack(packB.id))
        assertEquals(packA.id, restarted.snapshot().activePackId)
        assertEquals(listOf(packA.id), restarted.snapshot().installedPackIds)

        // Delete packA -> returns to 0 MB NOT_INSTALLED state.
        assertTrue(restarted.deletePack(packA.id))
        assertNull(restarted.snapshot().activePackId)
        assertEquals(0L, restarted.snapshot().totalInstalledBytes)
        assertEquals(OfflinePackAvailability.NOT_INSTALLED_ZERO_MB, restarted.probe(Locale.SIMPLIFIED_CHINESE).sherpaOnnxAsr)
        assertTrue(mutatedPacks.isNotEmpty())
    }

    @Test
    fun `manager rejects tampered SHA-256 download and Zip-Slip traversal during local zip import`(@TempDir tempDir: File) {
        val validBytes = "good-model".toByteArray()
        val pack = OfflineVoicePackDescriptor(
            id = "strict-pack",
            displayName = "Strict Pack",
            badge = "test",
            summary = "test",
            modelType = OfflineAsrModelType.STREAMING_PARAFORMER,
            approxDiskMb = 1,
            approxRamMb = "100 MB",
            files = listOf(
                OfflineVoicePackFile("model.int8.onnx", sha256(validBytes), validBytes.size.toLong(), listOf("https://mirror/model")),
            ),
        )
        var config = OfflineAsrConfig()
        val mgr = OfflineVoicePackManager(
            storageRoot = File(tempDir, "offline-asr"),
            catalog = listOf(pack),
            loadConfig = { config },
            saveConfig = { config = it },
            systemOnDeviceProbe = { false },
            downloadStreamOpener = { ByteArrayInputStream("tampered-bytes".toByteArray()) },
            executor = Executor { it.run() },
        )

        mgr.startDownload(pack.id)
        val state = mgr.snapshot().packStates[pack.id]
        assertTrue(state is OfflineVoicePackInstallState.Error, "Tampered SHA-256 must fail")
        assertNull(mgr.activeInstalledPack())

        // Zip-Slip attack must throw SecurityException and leave storage clean.
        val evilZip = buildZip(mapOf("../evil.onnx" to validBytes))
        assertThrows(SecurityException::class.java) {
            mgr.importZipBlocking(pack, ByteArrayInputStream(evilZip))
        }
        assertNull(mgr.activeInstalledPack())

        // Valid nested-folder zip imports cleanly.
        val goodZip = buildZip(mapOf("nested-dir/model.int8.onnx" to validBytes))
        val installed = mgr.importZipBlocking(pack, ByteArrayInputStream(goodZip))
        assertEquals(validBytes.size.toLong(), installed.totalBytes)
        assertTrue(installed.file("model.int8.onnx").isFile)
    }

    @Test
    fun `routing policy honors auto-fallback default, offline takeover, local-first mode, and error 12 or 2 fallback`() {
        // No local model installed -> always system recognizer.
        assertEquals(
            InitialChoice.SYSTEM_RECOGNIZER,
            AsrEngineRoutingPolicy.chooseInitialEngine(
                routingMode = OfflineAsrRoutingMode.LOCAL_FIRST,
                localReady = false,
                networkAvailable = false,
                systemRecognitionAvailable = true,
            ),
        )

        // AUTO_FALLBACK + online + system available -> system recognizer first.
        assertEquals(
            InitialChoice.SYSTEM_RECOGNIZER,
            AsrEngineRoutingPolicy.chooseInitialEngine(
                routingMode = OfflineAsrRoutingMode.AUTO_FALLBACK,
                localReady = true,
                networkAvailable = true,
                systemRecognitionAvailable = true,
            ),
        )

        // AUTO_FALLBACK + offline -> direct local sherpa takeover!
        assertEquals(
            InitialChoice.LOCAL_SHERPA,
            AsrEngineRoutingPolicy.chooseInitialEngine(
                routingMode = OfflineAsrRoutingMode.AUTO_FALLBACK,
                localReady = true,
                networkAvailable = false,
                systemRecognitionAvailable = true,
            ),
        )

        // LOCAL_FIRST + online -> direct local sherpa!
        assertEquals(
            InitialChoice.LOCAL_SHERPA,
            AsrEngineRoutingPolicy.chooseInitialEngine(
                routingMode = OfflineAsrRoutingMode.LOCAL_FIRST,
                localReady = true,
                networkAvailable = true,
                systemRecognitionAvailable = true,
            ),
        )

        // System errors 1, 2, 12, 13 fall back to local sherpa when ready; permission error 9 does not.
        for (code in listOf(1, 2, 12, 13)) {
            assertTrue(AsrEngineRoutingPolicy.shouldFallbackToLocalOnSystemError(code, localReady = true, alreadyUsingLocal = false))
            assertFalse(AsrEngineRoutingPolicy.shouldFallbackToLocalOnSystemError(code, localReady = false, alreadyUsingLocal = false))
            assertFalse(AsrEngineRoutingPolicy.shouldFallbackToLocalOnSystemError(code, localReady = true, alreadyUsingLocal = true))
        }
        assertFalse(AsrEngineRoutingPolicy.shouldFallbackToLocalOnSystemError(9, localReady = true, alreadyUsingLocal = false))
    }

    @Test
    fun `zipformer config sets cjkchar modelingUnit with hotwords and crash sentinel prevents warmup loop`(@TempDir tempDir: File) {
        val packDescriptor = OfflineVoicePackCatalog.STREAMING_ZIPFORMER_PUNCT
        val packDir = File(tempDir, packDescriptor.id).apply { assertTrue(mkdirs()) }
        val installed = InstalledOfflineVoicePack(packDescriptor, packDir, totalBytes = 100L)
        val hotwordsFile = File(packDir, "mars_hotwords.txt").apply { writeText("美 团 :2.0") }

        val withHotwords = SherpaOnnxAsrEngine.buildZipformerOnlineConfig(installed, elderCare = false, hotwordsFile = hotwordsFile)
        assertEquals("cjkchar", withHotwords.modelConfig.modelingUnit)
        assertEquals("modified_beam_search", withHotwords.decodingMethod)
        assertEquals(hotwordsFile.absolutePath, withHotwords.hotwordsFile)

        val withoutHotwords = SherpaOnnxAsrEngine.buildZipformerOnlineConfig(installed, elderCare = false, hotwordsFile = null)
        assertEquals("", withoutHotwords.modelConfig.modelingUnit)
        assertEquals("greedy_search", withoutHotwords.decodingMethod)
        assertEquals("", withoutHotwords.hotwordsFile)

        val sentinel = NativeLoadCrashSentinel(File(tempDir, SherpaOnnxAsrEngine.NATIVE_LOAD_SENTINEL_FILE))
        assertFalse(sentinel.shouldSkipWarmup(packDescriptor.id))

        // Normal return clears sentinel
        assertEquals("ok", sentinel.guard(packDescriptor.id, "d1") { "ok" })
        assertFalse(sentinel.shouldSkipWarmup(packDescriptor.id))

        // Caught JVM exception also clears sentinel
        assertThrows(IllegalStateException::class.java) {
            sentinel.guard<Unit>(packDescriptor.id, "d1") { throw IllegalStateException("jvm boom") }
        }
        assertFalse(sentinel.shouldSkipWarmup(packDescriptor.id))

        // Abrupt native exit leaves sentinel behind -> blocks warmup for that pack only
        sentinel.markInFlight(packDescriptor.id, "d1")
        assertTrue(sentinel.shouldSkipWarmup(packDescriptor.id))
        assertFalse(sentinel.shouldSkipWarmup(OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL))

        sentinel.clearIfMatching(OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL)
        assertTrue(sentinel.shouldSkipWarmup(packDescriptor.id))
        sentinel.clearIfMatching(packDescriptor.id)
        assertFalse(sentinel.shouldSkipWarmup(packDescriptor.id))
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun buildZip(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
