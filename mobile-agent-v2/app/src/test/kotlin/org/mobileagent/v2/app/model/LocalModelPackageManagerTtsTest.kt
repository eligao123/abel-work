package org.mobileagent.v2.app.model

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.NEURAL_TTS_CARD_CAPTION
import org.mobileagent.v2.app.NEURAL_TTS_CARD_TITLE
import org.mobileagent.v2.app.formatNeuralTtsPrimaryAction
import org.mobileagent.v2.app.formatNeuralTtsStatusText
import org.mobileagent.v2.app.video.SherpaNeuralTtsSynthesizer
import org.mobileagent.v2.app.video.SherpaTtsModelFamily

class LocalModelPackageManagerTtsTest {
    private val matchaId = DefaultLocalModelManifest.MODEL_TTS_MATCHA_ZH_BAKER
    private val vitsId = DefaultLocalModelManifest.MODEL_TTS_VITS_MELO_ZH_EN

    @Test
    fun `tts category is registered and default descriptors avoid fabricated checksums`() {
        assertEquals(LocalModelCategory.TTS, LocalModelCategory.fromWire("TTS"))
        assertEquals("TTS", LocalModelCategory.TTS.wireName)
        assertEquals("tts", LocalModelCategory.TTS.dirName)
        assertEquals("离线神经配音", LocalModelCategory.TTS.labelZh)

        val manifest = DefaultLocalModelManifest.MANIFEST
        val matcha = requireNotNull(manifest.find(LocalModelCategory.TTS, matchaId))
        val vits = requireNotNull(manifest.find(LocalModelCategory.TTS, vitsId))
        assertEquals(listOf(matcha, vits), manifest.modelsFor(LocalModelCategory.TTS))
        assertEquals(listOf(matcha, vits), DefaultLocalModelManifest.TTS_MODELS)

        assertTrue(matcha.recommended)
        assertEquals("Matcha 中文女声（推荐）", matcha.displayName)
        assertEquals("中文自然女声", matcha.quantization)
        assertEquals("断网也能给视频配出自然中文女声，可下载或从文件导入。", matcha.summary)
        assertEquals(
            listOf("model-steps-3.onnx", "vocos-22khz-univ.onnx", "tokens.txt", "lexicon.txt"),
            matcha.entryFiles,
        )
        assertEquals("tts/$matchaId/$matchaId.zip", matcha.marsOpsRelativePath)
        assertTrue(matcha.downloadUrls.all { it.endsWith("/tts/$matchaId/$matchaId.zip") })

        assertFalse(vits.recommended)
        assertEquals("MeloTTS 中英双语", vits.displayName)
        assertEquals("中英双语 · 轻量", vits.quantization)
        assertEquals("中英混读轻量本地配音包，可下载或从文件导入。", vits.summary)
        assertEquals(listOf("model.int8.onnx", "tokens.txt", "lexicon.txt"), vits.entryFiles)
        assertEquals("tts/$vitsId/$vitsId.zip", vits.marsOpsRelativePath)

        for (item in listOf(matcha, vits)) {
            assertEquals(LocalModelCategory.TTS, item.category)
            assertEquals(0L, item.sizeBytes)
            assertEquals("", item.sha256)
            assertTrue(item.fileArtifacts.isEmpty())
            assertTrue(item.downloadUrls.isNotEmpty())
            assertTrue(item.downloadUrls.all { it.endsWith(".zip") })
            assertTrue(item.summary.isNotBlank())
            assertTrue(item.tags.isNotEmpty())
        }
    }

    @Test
    fun `missing sha256 blocks remote tts downloads fail closed before opening stream`(@TempDir tempDir: File) {
        var openerCalls = 0
        var activeIds = ActiveLocalModelIds()
        val manager = manager(
            tempDir = tempDir,
            manifest = DefaultLocalModelManifest.MANIFEST,
            loadActive = { activeIds },
            saveActive = { activeIds = it },
            opener = {
                openerCalls += 1
                ByteArray(0)
            },
        )
        for (item in DefaultLocalModelManifest.TTS_MODELS) {
            val error = assertThrows(LocalModelPackageException::class.java) {
                manager.downloadAndInstallBlocking(item)
            }
            assertEquals(LocalModelErrorCode.SHA256_MISMATCH, error.code)
            assertEquals(0, openerCalls)
            assertNull(manager.installedModel(LocalModelCategory.TTS, item.modelId))
            assertFalse(File(tempDir, "models/tts/${item.modelId}").exists())
        }
        assertNull(activeIds.activeTtsModelId)
        assertNull(manager.snapshot().activeIdFor(LocalModelCategory.TTS))
        assertNull(manager.activeInstalledTtsDirectory())
    }

    @Test
    fun `blank digest never matches for tts descriptors`() {
        val anchor = "a".repeat(64)
        for (item in DefaultLocalModelManifest.TTS_MODELS) {
            assertFalse(item.matchesDigest(anchor))
            assertFalse(item.matchesDigest(""))
            assertTrue(item.copy(sha256 = anchor).matchesDigest(anchor.uppercase()))
        }
    }

    @Test
    fun `verified remote tts archive installs atomically and activates`(@TempDir tempDir: File) {
        val zipBytes = buildZip(
            mapOf(
                "matcha-zh-baker/model-steps-3.onnx" to "matcha-acoustic".toByteArray(),
                "matcha-zh-baker/vocos-22khz-univ.onnx" to "matcha-vocoder".toByteArray(),
                "matcha-zh-baker/tokens.txt" to "tokens".toByteArray(),
                "matcha-zh-baker/lexicon.txt" to "lexicon".toByteArray(),
            ),
        )
        val item = DefaultLocalModelManifest.TTS_MATCHA_ZH_BAKER.copy(
            modelId = "matcha-zh-baker-remote",
            sha256 = sha256(zipBytes),
            sizeBytes = zipBytes.size.toLong(),
            downloadUrls = listOf("http://127.0.0.1:9100/models/tts/matcha-zh-baker-remote.zip"),
        )
        var openerCalls = 0
        var activeIds = ActiveLocalModelIds()
        val manager = manager(
            tempDir = tempDir,
            manifest = LocalModelManifest(models = listOf(item)),
            loadActive = { activeIds },
            saveActive = { activeIds = it },
            opener = {
                openerCalls += 1
                zipBytes
            },
        )

        val installed = manager.downloadAndInstallBlocking(item)
        assertEquals(1, openerCalls)
        assertEquals(File(tempDir, "models/tts/${item.modelId}"), installed.directory)
        assertTrue(File(installed.directory, "model-steps-3.onnx").isFile)
        assertTrue(File(installed.directory, "vocos-22khz-univ.onnx").isFile)
        assertTrue(File(installed.directory, "tokens.txt").isFile)
        assertTrue(File(installed.directory, LocalModelPackageManager.METADATA_FILE).isFile)
        assertEquals(item.modelId, activeIds.activeTtsModelId)
        assertEquals(item.modelId, manager.snapshot().activeIdFor(LocalModelCategory.TTS))
        assertEquals(item.modelId, manager.activeInstalledModel(LocalModelCategory.TTS)?.item?.modelId)
        assertEquals(installed.directory, manager.activeInstalledTtsDirectory())
        assertTrue(File(tempDir, "models/.tmp").listFiles().orEmpty().isEmpty())
        assertFalse(File(tempDir, "models/tts/.staging-${item.modelId}").exists())
    }

    @Test
    fun `zip slip entries are rejected without polluting storage`(@TempDir tempDir: File) {
        var activeIds = ActiveLocalModelIds()
        val manager = manager(
            tempDir = tempDir,
            manifest = DefaultLocalModelManifest.MANIFEST,
            loadActive = { activeIds },
            saveActive = { activeIds = it },
            opener = { ByteArray(0) },
        )
        val maliciousArchives = listOf(
            buildZip(
                mapOf(
                    "../evil.onnx" to "evil".toByteArray(),
                    "matcha-zh-baker/model-steps-3.onnx" to "matcha-acoustic".toByteArray(),
                    "matcha-zh-baker/tokens.txt" to "tokens".toByteArray(),
                ),
            ),
            buildZip(
                mapOf(
                    "/evil-abs.onnx" to "evil".toByteArray(),
                    "matcha-zh-baker/model-steps-3.onnx" to "matcha-acoustic".toByteArray(),
                    "matcha-zh-baker/tokens.txt" to "tokens".toByteArray(),
                ),
            ),
        )
        for (badZip in maliciousArchives) {
            val error = assertThrows(LocalModelPackageException::class.java) {
                manager.importZipBlocking(
                    DefaultLocalModelManifest.TTS_MATCHA_ZH_BAKER,
                    ByteArrayInputStream(badZip),
                )
            }
            assertEquals(LocalModelErrorCode.ZIP_SLIP_REJECTED, error.code)
            assertFalse(File(tempDir, "evil.onnx").exists())
            assertFalse(File(tempDir, "evil-abs.onnx").exists())
            assertFalse(File(tempDir, "models/evil.onnx").exists())
            assertFalse(File(tempDir, "models/tts/evil.onnx").exists())
            assertNull(manager.installedModel(LocalModelCategory.TTS, matchaId))
            assertFalse(File(tempDir, "models/tts/.staging-$matchaId").exists())
        }
        assertNull(activeIds.activeTtsModelId)
        assertNull(manager.activeInstalledTtsDirectory())
    }

    @Test
    fun `local zip imports install matcha and vits layouts and preferred model discovery switches`(@TempDir tempDir: File) {
        var activeIds = ActiveLocalModelIds()
        val manager = manager(
            tempDir = tempDir,
            manifest = DefaultLocalModelManifest.MANIFEST,
            loadActive = { activeIds },
            saveActive = { activeIds = it },
            opener = { ByteArray(0) },
        )
        val matchaZip = buildZip(
            mapOf(
                "matcha-zh-baker/model-steps-3.onnx" to "matcha-acoustic".toByteArray(),
                "matcha-zh-baker/vocos-22khz-univ.onnx" to "matcha-vocoder".toByteArray(),
                "matcha-zh-baker/tokens.txt" to "tokens".toByteArray(),
                "matcha-zh-baker/lexicon.txt" to "lexicon".toByteArray(),
            ),
        )
        val vitsZip = buildZip(
            mapOf(
                "model.int8.onnx" to "vits-int8-model".toByteArray(),
                "tokens.txt" to "tokens".toByteArray(),
                "lexicon.txt" to "lexicon".toByteArray(),
            ),
        )

        val matchaInstalled = manager.importZipBlocking(
            DefaultLocalModelManifest.TTS_MATCHA_ZH_BAKER,
            ByteArrayInputStream(matchaZip),
        )
        assertEquals(File(tempDir, "models/tts/$matchaId"), matchaInstalled.directory)
        assertEquals(matchaId, activeIds.activeTtsModelId)

        val vitsInstalled = manager.importZipBlocking(
            DefaultLocalModelManifest.TTS_VITS_MELO_ZH_EN,
            ByteArrayInputStream(vitsZip),
            autoActivate = false,
        )
        assertEquals(File(tempDir, "models/tts/$vitsId"), vitsInstalled.directory)
        assertEquals(matchaId, activeIds.activeTtsModelId)
        assertNotNull(manager.installedModel(LocalModelCategory.TTS, vitsId))

        val root = File(tempDir, "models/tts")
        val defaultSpec = requireNotNull(SherpaNeuralTtsSynthesizer.discoverModelSpec(root))
        assertEquals(SherpaTtsModelFamily.MATCHA, defaultSpec.family)
        assertTrue(defaultSpec.vocoderPath!!.endsWith("vocos-22khz-univ.onnx"))
        assertTrue(defaultSpec.lexiconPath!!.endsWith("lexicon.txt"))

        val preferredVits = requireNotNull(SherpaNeuralTtsSynthesizer.discoverModelSpec(root, vitsId))
        assertEquals(SherpaTtsModelFamily.VITS, preferredVits.family)
        assertTrue(preferredVits.modelPath.endsWith("model.int8.onnx"))
        assertTrue(preferredVits.modelPath.contains(vitsId))

        val preferredMatcha = requireNotNull(SherpaNeuralTtsSynthesizer.discoverModelSpec(root, matchaId))
        assertEquals(SherpaTtsModelFamily.MATCHA, preferredMatcha.family)
        assertTrue(preferredMatcha.modelPath.contains(matchaId))

        // Unusual preferred ids with separators or parent traversal are ignored, falling back safely.
        val traversal = requireNotNull(SherpaNeuralTtsSynthesizer.discoverModelSpec(root, "../$vitsId"))
        assertEquals(SherpaTtsModelFamily.MATCHA, traversal.family)
        val blank = requireNotNull(SherpaNeuralTtsSynthesizer.discoverModelSpec(root, "  "))
        assertEquals(SherpaTtsModelFamily.MATCHA, blank.family)
    }

    @Test
    fun `active tts directory follows selection and uninstall clears active id`(@TempDir tempDir: File) {
        var activeIds = ActiveLocalModelIds(activeTtsModelId = "stale-tts-id")
        val manager = manager(
            tempDir = tempDir,
            manifest = DefaultLocalModelManifest.MANIFEST,
            loadActive = { activeIds },
            saveActive = { activeIds = it },
            opener = { ByteArray(0) },
        )
        val matchaZip = buildZip(
            mapOf(
                "model-steps-3.onnx" to "matcha-acoustic".toByteArray(),
                "vocos-22khz-univ.onnx" to "matcha-vocoder".toByteArray(),
                "tokens.txt" to "tokens".toByteArray(),
                "lexicon.txt" to "lexicon".toByteArray(),
            ),
        )
        val vitsZip = buildZip(
            mapOf(
                "model.int8.onnx" to "vits-int8-model".toByteArray(),
                "tokens.txt" to "tokens".toByteArray(),
                "lexicon.txt" to "lexicon".toByteArray(),
            ),
        )
        assertNull(manager.activeInstalledTtsDirectory())

        manager.importZipBlocking(
            DefaultLocalModelManifest.TTS_MATCHA_ZH_BAKER,
            ByteArrayInputStream(matchaZip),
        )
        assertEquals(matchaId, activeIds.activeTtsModelId)
        assertEquals(File(tempDir, "models/tts/$matchaId"), manager.activeInstalledTtsDirectory())

        manager.importZipBlocking(
            DefaultLocalModelManifest.TTS_VITS_MELO_ZH_EN,
            ByteArrayInputStream(vitsZip),
        )
        assertEquals(matchaId, activeIds.activeTtsModelId)
        assertEquals(File(tempDir, "models/tts/$matchaId"), manager.activeInstalledTtsDirectory())

        assertTrue(manager.setActiveModel(LocalModelCategory.TTS, vitsId))
        assertEquals(vitsId, activeIds.activeTtsModelId)
        assertEquals(vitsId, manager.snapshot().activeTtsModelId)
        assertEquals(File(tempDir, "models/tts/$vitsId"), manager.activeInstalledTtsDirectory())

        assertTrue(manager.uninstall(LocalModelCategory.TTS, vitsId))
        assertEquals(matchaId, activeIds.activeTtsModelId)
        assertEquals(File(tempDir, "models/tts/$matchaId"), manager.activeInstalledTtsDirectory())

        assertTrue(manager.uninstall(LocalModelCategory.TTS, matchaId))
        assertNull(activeIds.activeTtsModelId)
        assertNull(manager.snapshot().activeIdFor(LocalModelCategory.TTS))
        assertNull(manager.activeInstalledTtsDirectory())
        assertNull(manager.activeInstalledModel(LocalModelCategory.TTS))
    }

    @Test
    fun `neural tts card copy and descriptors stay short and plain`() {
        assertEquals("离线配音", NEURAL_TTS_CARD_TITLE)
        assertEquals("给视频配自然人声，没装时自动用系统语音。", NEURAL_TTS_CARD_CAPTION)
        assertTrue(NEURAL_TTS_CARD_CAPTION.length <= 40, "caption must stay within 40 chars")
        val forbidden = listOf("SHA-256", "描述符", "签发", "体积待签发", "ONNX")
        assertTrue(forbidden.none { NEURAL_TTS_CARD_CAPTION.contains(it) })
        for (item in DefaultLocalModelManifest.TTS_MODELS) {
            assertTrue(item.displayName.isNotBlank())
            assertTrue(item.summary.length <= 40, "summary too long: ${item.summary}")
            listOf(item.displayName, item.quantization, item.summary).forEach { text ->
                for (word in forbidden) {
                    assertFalse(text.contains(word), "descriptor copy contains '$word': $text")
                }
            }
            assertEquals(0L, item.sizeBytes)
            assertEquals("", item.sha256)
            assertTrue(item.fileArtifacts.isEmpty())
        }
    }

    @Test
    fun `tts status text stays under forty chars and hides jargon in normal mode`() {
        val item = DefaultLocalModelManifest.TTS_MATCHA_ZH_BAKER
        val installed = LocalModelInstallState.Installed(
            modelId = matchaId,
            category = LocalModelCategory.TTS,
            directory = File("/tmp/tts/$matchaId"),
            installedBytes = 1024L,
            primaryEntrySha256 = "a".repeat(64),
        )
        val states = listOf(
            LocalModelInstallState.NotInstalled,
            LocalModelInstallState.Downloading(downloadedBytes = 35L, totalBytes = 100L, percent = 35),
            LocalModelInstallState.Verifying,
            installed,
            LocalModelInstallState.Error(
                code = LocalModelErrorCode.SHA256_MISMATCH,
                message = "SHA-256 校验和待签发（描述符未签发，ONNX 体积待签发）",
            ),
        )
        val forbidden = listOf("SHA-256", "描述符", "签发", "体积待签发", "ONNX")
        for (state in states) {
            val status = formatNeuralTtsStatusText(item, state, state is LocalModelInstallState.Installed, developerMode = false)
            assertTrue(status.length <= 40, "status too long (${status.length}): $status")
            for (word in forbidden) {
                assertFalse(status.contains(word), "normal status leaked '$word': $status")
            }
        }
        assertEquals("离线配音：未安装，现在用的是系统语音", formatNeuralTtsStatusText(item, LocalModelInstallState.NotInstalled, false, false))
        assertEquals("正在获取配音包（35%）", formatNeuralTtsStatusText(item, states[1], false, false))
        assertEquals("正在检查语音包…", formatNeuralTtsStatusText(item, states[2], false, false))
        assertEquals("已就绪 · Matcha 中文女声（推荐）", formatNeuralTtsStatusText(item, installed, true, false))
        assertEquals("已安装 · Matcha 中文女声（推荐）", formatNeuralTtsStatusText(item, installed, false, false))
        assertEquals("暂时下载不了，可以先从文件导入", formatNeuralTtsStatusText(item, states[4], false, false))
        val developerError = formatNeuralTtsStatusText(item, states[4], false, developerMode = true)
        assertTrue(developerError.startsWith("暂时下载不了，可以先从文件导入"))
        assertTrue(developerError.contains("校验和待签发"))
    }

    @Test
    fun `tts primary action follows get cancel and active states with overflow menu`() {
        val installed = LocalModelInstallState.Installed(
            modelId = matchaId,
            category = LocalModelCategory.TTS,
            directory = File("/tmp/tts/$matchaId"),
            installedBytes = 1024L,
            primaryEntrySha256 = "a".repeat(64),
        )
        assertEquals("获取", formatNeuralTtsPrimaryAction(LocalModelInstallState.NotInstalled, false))
        assertEquals(
            "获取",
            formatNeuralTtsPrimaryAction(
                LocalModelInstallState.Error(LocalModelErrorCode.SHA256_MISMATCH, "校验失败"),
                false,
            ),
        )
        assertEquals(
            "取消（35%）",
            formatNeuralTtsPrimaryAction(
                LocalModelInstallState.Downloading(downloadedBytes = 35L, totalBytes = 100L, percent = 35),
                false,
            ),
        )
        assertEquals("检查中…", formatNeuralTtsPrimaryAction(LocalModelInstallState.Verifying, false))
        assertEquals("启用", formatNeuralTtsPrimaryAction(installed, false))
        assertEquals("使用中 ✓", formatNeuralTtsPrimaryAction(installed, true))

        val section = source("SettingsLocalModelSection.kt")
        val card = section.substringAfter("fun SettingsPanelSection.buildLocalTtsCatalogCard()")
            .substringBefore("internal fun SettingsPanelSection.selectedNeuralTtsItem")
        assertEquals(2, Regex("""action\(""").findAll(card).count(), "card must keep only primary + overflow buttons")
        assertTrue(card.contains("\"⋯\""))
        assertTrue(card.contains("contentDescription = \"更多配音操作\""))
        assertTrue(card.contains("LinearLayout.LayoutParams(0, -2, 1f)"))
        assertTrue(card.contains("minWidth = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)"))
        assertTrue(card.contains("minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)"))
        assertTrue(section.contains("showNeuralTtsOverflowMenu"))
        assertTrue(section.contains("从文件导入（.zip）"))
        assertTrue(section.contains("切换语音包"))
        assertTrue(section.contains("设为当前"))
        assertTrue(section.contains("installedCount > 1 && !isActive"))
        assertTrue(section.contains("重新获取"))
        assertTrue(section.contains("卸载"))
        for (oldField in listOf(
            "ttsSpinner",
            "ttsStatusBadge",
            "ttsStatusText",
            "ttsRecommendedBadge",
            "ttsMetaText",
            "ttsCancelButton",
            "ttsActivateButton",
            "ttsUninstallButton",
            "ttsImportButton",
            "ttsStateText",
            "ttsDownloadButton",
        )) {
            assertFalse(section.contains(oldField), "stale stacked TTS field remains: $oldField")
            assertFalse(source("SettingsPanelSection.kt").contains(oldField), "stale panel field remains: $oldField")
        }
        val ttsSource = section.substringAfter("internal const val NEURAL_TTS_CARD_TITLE")
        for (word in listOf("SHA-256", "描述符", "签发", "体积待签发", "ONNX")) {
            assertFalse(ttsSource.contains(word), "TTS UI source must not show engineering term '$word'")
        }
    }

    @Test
    fun `describe neural tts status includes manual models tts fallback probing`() {
        val section = source("SettingsLocalModelSection.kt")
        val describe = section.substringAfter("fun SettingsPanelSection.describeNeuralTtsStatus(): String {")
            .substringBefore("internal fun SettingsPanelSection.showNeuralTtsPackDialog()")
        assertTrue(describe.contains("activeInstalledTtsDirectory()"))
        assertTrue(describe.contains("activeTtsModelId"))
        assertTrue(describe.contains("File(activity.filesDir, \"models/tts\")"))
        assertTrue(describe.contains("SherpaNeuralTtsSynthesizer.discoverModelSpec(manualRoot)"))
    }

    private fun source(path: String): String {
        val root = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app"),
            File("app/src/main/kotlin/org/mobileagent/v2/app"),
        ).first(File::isDirectory)
        return File(root, path).readText()
    }

    private fun manager(
        tempDir: File,
        manifest: LocalModelManifest,
        loadActive: () -> ActiveLocalModelIds,
        saveActive: (ActiveLocalModelIds) -> Unit,
        opener: () -> ByteArray,
    ): LocalModelPackageManager = LocalModelPackageManager(
        storageRoot = File(tempDir, "models"),
        initialManifest = manifest,
        loadActiveIds = loadActive,
        saveActiveIds = saveActive,
        remoteStreamOpener = {
            val payload = opener()
            RemoteStreamResponse(ByteArrayInputStream(payload), payload.size.toLong())
        },
        resumableStreamOpener = { _, _ ->
            val payload = opener()
            RemoteStreamResponse(ByteArrayInputStream(payload), payload.size.toLong())
        },
        executor = Executor { it.run() },
    )

    private fun buildZip(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}