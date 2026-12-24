package org.mobileagent.v2.app.model

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.Executor

class LocalModelPackageManagerLlmCatalogTest {
    @Test
    fun `offline llm and knowledge base descriptors expose metadata without fabricated digests`() {
        val qwen = DefaultLocalModelManifest.MANIFEST.find(
            LocalModelCategory.OFFLINE_LLM,
            DefaultLocalModelManifest.MODEL_QWEN3_4B_Q4_K_M,
        )!!
        assertTrue(qwen.recommended)
        assertEquals(4.0, qwen.parameterBillions)
        assertEquals(6, qwen.minRamGb)
        assertEquals(4096, qwen.contextLength)
        assertEquals("chatml", qwen.promptTemplate)
        assertEquals(listOf("qwen3-4b-instruct-q4_k_m.gguf"), qwen.entryFiles)
        assertEquals("qwen3-4b-instruct-q4_k_m.gguf", qwen.primaryGgufFileName())
        assertEquals("qwen3-4b-instruct-q4_k_m.gguf", qwen.primaryAssetFileName())
        assertEquals(listOf("4B", "中文推荐", "百科", "离线"), qwen.tags)
        assertEquals(0L, qwen.sizeBytes)
        assertEquals("", qwen.sha256)

        val gemma = DefaultLocalModelManifest.MANIFEST.find(
            LocalModelCategory.OFFLINE_LLM,
            DefaultLocalModelManifest.MODEL_GEMMA3_4B_Q4_K_M,
        )!!
        assertFalse(gemma.recommended)
        assertEquals(4.0, gemma.parameterBillions)
        assertEquals(6, gemma.minRamGb)
        assertEquals(4096, gemma.contextLength)
        assertEquals("gemma3", gemma.promptTemplate)
        assertEquals(listOf("gemma-3-4b-it-q4_k_m.gguf"), gemma.entryFiles)
        assertEquals("gemma-3-4b-it-q4_k_m.gguf", gemma.primaryAssetFileName())
        assertEquals(listOf("4B", "多语备选", "百科", "离线"), gemma.tags)
        assertEquals(0L, gemma.sizeBytes)
        assertEquals("", gemma.sha256)

        val kb = DefaultLocalModelManifest.MANIFEST.find(
            LocalModelCategory.KNOWLEDGE_BASE,
            DefaultLocalModelManifest.MODEL_KB_ZH_EMERGENCY_FULL,
        )!!
        assertEquals(LocalModelCategory.KNOWLEDGE_BASE, kb.category)
        assertEquals(listOf("kb_zh.db"), kb.entryFiles)
        assertEquals("kb_zh.db", kb.primaryAssetFileName())
        assertNull(kb.primaryGgufFileName())
        assertEquals(0L, kb.sizeBytes)
        assertEquals("", kb.sha256)
        assertTrue(DefaultLocalModelManifest.OFFLINE_LLM_MODELS.contains(qwen))
        assertTrue(DefaultLocalModelManifest.OFFLINE_LLM_MODELS.contains(gemma))
        assertTrue(DefaultLocalModelManifest.KNOWLEDGE_BASE_MODELS.contains(kb))
        assertEquals(
            "https://raw.githubusercontent.com/eligao123/abel-work/main/catalog/models-manifest.json",
            DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL,
        )

        val parsed = LocalModelManifest.parseJson(
            """
            {"schemaVersion":1,"catalogRevision":9,"publishedAtMs":123456,
             "signatureB64":"c2ln","trustSource":"OFFICIAL_SIGNED",
             "models":[{"modelId":"llm-meta","category":"OFFLINE_LLM","displayName":"Meta",
               "quantization":"Q4","sizeBytes":0,"sha256":"","downloadUrls":[],
               "entryFiles":["meta.gguf"],"contextLength":8192,"minRamGb":8,
               "parameterBillions":7.5,"promptTemplate":"gemma3","recommended":true,
               "releasedAt":"2026-01-01","tags":["离线","多语"]}]}
            """.trimIndent(),
        )
        assertEquals(9L, parsed.catalogRevision)
        assertEquals(123456L, parsed.publishedAtMs)
        assertEquals("c2ln", parsed.signatureB64)
        assertEquals("OFFICIAL_SIGNED", parsed.trustSource)
        val meta = parsed.find(LocalModelCategory.OFFLINE_LLM, "llm-meta")!!
        assertEquals(8192, meta.contextLength)
        assertEquals(8, meta.minRamGb)
        assertEquals(7.5, meta.parameterBillions)
        assertEquals("gemma3", meta.promptTemplate)
        assertTrue(meta.recommended)
        assertEquals("2026-01-01", meta.releasedAt)
        assertEquals(listOf("离线", "多语"), meta.tags)

        val merged = LocalModelManifest.merge(
            DefaultLocalModelManifest.MANIFEST,
            LocalModelManifest(
                models = listOf(
                    LocalModelPackageItem(
                        modelId = DefaultLocalModelManifest.MODEL_QWEN3_4B_Q4_K_M,
                        category = LocalModelCategory.OFFLINE_LLM,
                        displayName = "Qwen Updated",
                        quantization = "Q4_K_M",
                        sizeBytes = 1024L,
                        sha256 = "a".repeat(64),
                        downloadUrls = emptyList(),
                        entryFiles = listOf("qwen3-4b-instruct-q4_k_m.gguf"),
                        minRamGb = 8,
                        parameterBillions = 4.5,
                        promptTemplate = "chatml",
                        recommended = false,
                        releasedAt = "2026-02-02",
                        tags = listOf("更新"),
                        contextLength = 8192,
                    ),
                ),
                catalogRevision = 11L,
                publishedAtMs = 999L,
                signatureB64 = "c2ln",
                trustSource = "OFFICIAL_SIGNED",
            ),
        )
        val mergedQwen = merged.find(LocalModelCategory.OFFLINE_LLM, DefaultLocalModelManifest.MODEL_QWEN3_4B_Q4_K_M)!!
        assertEquals("Qwen Updated", mergedQwen.displayName)
        assertEquals(8, mergedQwen.minRamGb)
        assertEquals(4.5, mergedQwen.parameterBillions)
        assertEquals(8192, mergedQwen.contextLength)
        assertEquals("2026-02-02", mergedQwen.releasedAt)
        assertEquals(listOf("更新"), mergedQwen.tags)
        assertEquals(1024L, mergedQwen.sizeBytes)
        assertEquals(11L, merged.catalogRevision)
        assertEquals(999L, merged.publishedAtMs)
        assertEquals("c2ln", merged.signatureB64)
        assertEquals("OFFICIAL_SIGNED", merged.trustSource)
    }

    @Test
    fun `remote catalog merge caches atomically reloads across instances and keeps cache on failed refresh`(@TempDir tempDir: File) {
        val storageRoot = File(tempDir, "models")
        val remoteJson = """
            {
              "schemaVersion": 1,
              "catalogRevision": 5,
              "publishedAtMs": 1764000000000,
              "models": [
                {
                  "modelId": "remote-llm",
                  "category": "OFFLINE_LLM",
                  "displayName": "Remote LLM",
                  "quantization": "Q4_K_M",
                  "sizeBytes": 0,
                  "sha256": "",
                  "downloadUrls": [],
                  "entryFiles": ["remote.gguf"],
                  "contextLength": 8192,
                  "minRamGb": 8,
                  "parameterBillions": 7.0,
                  "promptTemplate": "chatml",
                  "recommended": true,
                  "releasedAt": "2026-01-01",
                  "tags": ["离线"]
                }
              ]
            }
        """.trimIndent()
        var fetchJson = remoteJson
        var activeIds = ActiveLocalModelIds()
        val manager = LocalModelPackageManager(
            storageRoot = storageRoot,
            initialManifest = DefaultLocalModelManifest.MANIFEST,
            loadActiveIds = { activeIds },
            saveActiveIds = { activeIds = it },
            manifestFetcher = { fetchJson },
            executor = Executor { it.run() },
        )
        var refreshResult: Result<LocalModelManifest>? = null
        manager.refreshManifestFromRemoteAsync(
            catalogUrl = "https://mirror.example.com/catalog/models-manifest.json",
            allowUnsignedCustom = true,
        ) { refreshResult = it }
        assertTrue(refreshResult?.isSuccess == true)
        val refreshed = manager.manifest()
        assertEquals(5L, refreshed.catalogRevision)
        assertEquals("CUSTOM_UNSIGNED_MIRROR", refreshed.trustSource)
        val remote = refreshed.find(LocalModelCategory.OFFLINE_LLM, "remote-llm")
        assertNotNull(remote)
        assertEquals(8192, remote!!.contextLength)
        assertEquals(8, remote.minRamGb)
        assertEquals(7.0, remote.parameterBillions)
        assertEquals("chatml", remote.promptTemplate)
        assertTrue(remote.recommended)
        assertEquals(listOf("离线"), remote.tags)
        assertNotNull(refreshed.find(LocalModelCategory.OFFLINE_LLM, DefaultLocalModelManifest.MODEL_QWEN3_4B_Q4_K_M))
        assertNotNull(refreshed.find(LocalModelCategory.KNOWLEDGE_BASE, DefaultLocalModelManifest.MODEL_KB_ZH_EMERGENCY_FULL))

        val cacheFile = File(storageRoot, LocalModelPackageManager.REMOTE_MANIFEST_CACHE_FILE)
        assertTrue(cacheFile.isFile)
        val cached = LocalModelManifest.parseJson(cacheFile.readText(StandardCharsets.UTF_8))
        assertEquals(5L, cached.catalogRevision)
        assertNotNull(cached.find(LocalModelCategory.OFFLINE_LLM, "remote-llm"))

        // New manager instance auto-loads cache merged over DefaultLocalModelManifest.MANIFEST.
        val reloadedManager = LocalModelPackageManager(
            storageRoot = storageRoot,
            initialManifest = DefaultLocalModelManifest.MANIFEST,
            loadActiveIds = { activeIds },
            saveActiveIds = { activeIds = it },
            manifestFetcher = { fetchJson },
            executor = Executor { it.run() },
        )
        val reloadedManifest = reloadedManager.manifest()
        assertEquals(5L, reloadedManifest.catalogRevision)
        assertNotNull(reloadedManifest.find(LocalModelCategory.OFFLINE_LLM, "remote-llm"))
        assertNotNull(reloadedManifest.find(LocalModelCategory.OFFLINE_LLM, DefaultLocalModelManifest.MODEL_QWEN3_4B_Q4_K_M))
        assertNotNull(reloadedManifest.find(LocalModelCategory.KNOWLEDGE_BASE, DefaultLocalModelManifest.MODEL_KB_ZH_EMERGENCY_FULL))

        // Failed rollback refresh preserves both in-memory manifest and last-known-good cache.
        val cacheBefore = cacheFile.readText(StandardCharsets.UTF_8)
        fetchJson = remoteJson.replace("\"catalogRevision\": 5", "\"catalogRevision\": 4")
        var failedResult: Result<LocalModelManifest>? = null
        reloadedManager.refreshManifestFromRemoteAsync(
            catalogUrl = "https://mirror.example.com/catalog/models-manifest.json",
            allowUnsignedCustom = true,
        ) { failedResult = it }
        assertTrue(failedResult?.isFailure == true)
        assertTrue(failedResult?.exceptionOrNull() is SecurityException)
        assertEquals(cacheBefore, cacheFile.readText(StandardCharsets.UTF_8))
        assertEquals(5L, reloadedManager.manifest().catalogRevision)
        assertNotNull(reloadedManager.manifest().find(LocalModelCategory.OFFLINE_LLM, "remote-llm"))

        // Failed non-HTTPS custom URL is rejected before touching the cache.
        var rejectedResult: Result<LocalModelManifest>? = null
        reloadedManager.refreshManifestFromRemoteAsync(
            catalogUrl = "http://example.com/catalog/models-manifest.json",
            allowUnsignedCustom = true,
        ) { rejectedResult = it }
        assertTrue(rejectedResult?.isFailure == true)
        assertEquals(cacheBefore, cacheFile.readText(StandardCharsets.UTF_8))
    }

    @Test
    fun `default refresh verifies official signed catalog with pinned key`(@TempDir tempDir: File) {
        val manifestFile = listOf(
            File("catalog/models-manifest.json"),
            File("../catalog/models-manifest.json"),
            File("../../catalog/models-manifest.json"),
        ).firstOrNull { it.isFile } ?: error("catalog/models-manifest.json not found")
        val signedJson = manifestFile.readText(StandardCharsets.UTF_8)
        var activeIds = ActiveLocalModelIds()
        val manager = LocalModelPackageManager(
            storageRoot = File(tempDir, "models-official"),
            loadActiveIds = { activeIds },
            saveActiveIds = { activeIds = it },
            manifestFetcher = { signedJson },
            executor = Executor { it.run() },
        )
        var outcome: Result<LocalModelManifest>? = null
        // Intentionally omit pinnedPublicKeySpkiB64 so the default pin is exercised end-to-end.
        manager.refreshManifestFromRemoteAsync(
            catalogUrl = "http://127.0.0.1:19192/models-manifest.json",
        ) { outcome = it }
        val verified = outcome?.getOrThrow() ?: error("missing refresh result")
        assertEquals(CatalogTrustState.OFFICIAL_SIGNED.name, verified.trustSource)
    }

    @Test
    fun `stream supports HTTP 206 range resume append and 200 clean restart`(@TempDir tempDir: File) {
        val payload = ByteArray(300_000) { index -> (index % 251).toByte() }
        val expectedSha = sha256(payload)
        val item = LocalModelPackageItem(
            modelId = "llm-resume-test",
            category = LocalModelCategory.OFFLINE_LLM,
            displayName = "Resume LLM",
            quantization = "Q4_K_M",
            sizeBytes = payload.size.toLong(),
            sha256 = expectedSha,
            downloadUrls = listOf("http://127.0.0.1:9100/models/llm/llm-resume-test/model.gguf"),
            entryFiles = listOf("model.gguf"),
            promptTemplate = "chatml",
        )
        var activeIds = ActiveLocalModelIds()
        val requestedRanges = mutableListOf<Long>()
        val manager = LocalModelPackageManager(
            storageRoot = File(tempDir, "models"),
            initialManifest = LocalModelManifest(models = listOf(item)),
            loadActiveIds = { activeIds },
            saveActiveIds = { activeIds = it },
            resumableStreamOpener = { _, rangeStart ->
                requestedRanges += rangeStart
                if (requestedRanges.size == 1) {
                    val partialLength = 120_000
                    val failingStream = object : InputStream() {
                        private var pos = 0
                        override fun read(): Int {
                            if (pos >= partialLength) throw IOException("simulated connection reset")
                            return payload[pos++].toInt() and 0xFF
                        }

                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (pos >= partialLength) throw IOException("simulated connection reset")
                            val count = minOf(len, partialLength - pos)
                            System.arraycopy(payload, pos, b, off, count)
                            pos += count
                            return count
                        }
                    }
                    RemoteStreamResponse(failingStream, partialLength.toLong(), 200)
                } else {
                    val remaining = payload.copyOfRange(rangeStart.toInt(), payload.size)
                    RemoteStreamResponse(ByteArrayInputStream(remaining), remaining.size.toLong(), 206)
                }
            },
            executor = Executor { it.run() },
        )
        val installed = manager.downloadAndInstallBlocking(item)
        assertEquals(listOf(0L, 120_000L), requestedRanges)
        assertArrayEquals(payload, File(installed.directory, "model.gguf").readBytes())
        assertEquals(expectedSha, installed.primaryEntrySha256)
        assertEquals("llm-resume-test", activeIds.offlineLlmModelId)
        assertTrue(File(installed.directory, LocalModelPackageManager.METADATA_FILE).isFile)
        assertTrue(File(installed.directory, "metadata.json").isFile)
        assertTrue(File(tempDir, "models/.tmp").listFiles().orEmpty().isEmpty())

        // A 200 OK response after a partial transfer must restart cleanly instead of appending duplicates.
        val restartDir = File(tempDir, "models-restart")
        var restartActiveIds = ActiveLocalModelIds()
        val restartRanges = mutableListOf<Long>()
        val restartManager = LocalModelPackageManager(
            storageRoot = restartDir,
            initialManifest = LocalModelManifest(models = listOf(item)),
            loadActiveIds = { restartActiveIds },
            saveActiveIds = { restartActiveIds = it },
            resumableStreamOpener = { _, rangeStart ->
                restartRanges += rangeStart
                if (restartRanges.size == 1) {
                    val partialLength = 120_000
                    val failingStream = object : InputStream() {
                        private var pos = 0
                        override fun read(): Int {
                            if (pos >= partialLength) throw IOException("simulated connection reset")
                            return payload[pos++].toInt() and 0xFF
                        }

                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (pos >= partialLength) throw IOException("simulated connection reset")
                            val count = minOf(len, partialLength - pos)
                            System.arraycopy(payload, pos, b, off, count)
                            pos += count
                            return count
                        }
                    }
                    RemoteStreamResponse(failingStream, partialLength.toLong(), 200)
                } else {
                    RemoteStreamResponse(ByteArrayInputStream(payload), payload.size.toLong(), 200)
                }
            },
            executor = Executor { it.run() },
        )
        val restarted = restartManager.downloadAndInstallBlocking(item)
        assertEquals(listOf(0L, 120_000L), restartRanges)
        assertArrayEquals(payload, File(restarted.directory, "model.gguf").readBytes())
        assertEquals(expectedSha, restarted.primaryEntrySha256)
        assertEquals("llm-resume-test", restartActiveIds.offlineLlmModelId)
    }

    @Test
    fun `disk space preflight rejects before opening remote stream`(@TempDir tempDir: File) {
        val item = LocalModelPackageItem(
            modelId = "llm-disk-test",
            category = LocalModelCategory.OFFLINE_LLM,
            displayName = "Huge LLM",
            quantization = "Q4_K_M",
            sizeBytes = Long.MAX_VALUE / 2L,
            sha256 = "a".repeat(64),
            downloadUrls = listOf("http://127.0.0.1:9100/models/llm/llm-disk-test/huge.gguf"),
            entryFiles = listOf("huge.gguf"),
        )
        var openerCalls = 0
        var activeIds = ActiveLocalModelIds()
        val manager = LocalModelPackageManager(
            storageRoot = File(tempDir, "models"),
            initialManifest = LocalModelManifest(models = listOf(item)),
            loadActiveIds = { activeIds },
            saveActiveIds = { activeIds = it },
            resumableStreamOpener = { _, _ ->
                openerCalls += 1
                RemoteStreamResponse(ByteArrayInputStream(ByteArray(0)), 0L, 200)
            },
            executor = Executor { it.run() },
        )
        val error = assertThrows(LocalModelPackageException::class.java) {
            manager.downloadAndInstallBlocking(item)
        }
        assertEquals(LocalModelErrorCode.IO_ERROR, error.code)
        assertTrue(error.message.orEmpty().contains("存储空间不足"))
        assertEquals(0, openerCalls)
        assertNull(manager.installedModel(LocalModelCategory.OFFLINE_LLM, item.modelId))
        assertTrue(File(tempDir, "models/.tmp").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `missing sha256 for offline llm and knowledge base fails closed before download`(@TempDir tempDir: File) {
        val qwen = DefaultLocalModelManifest.QWEN3_4B_Q4_K_M
        val kb = DefaultLocalModelManifest.KB_ZH_EMERGENCY_FULL
        var openerCalls = 0
        var activeIds = ActiveLocalModelIds()
        val manager = LocalModelPackageManager(
            storageRoot = File(tempDir, "models"),
            initialManifest = DefaultLocalModelManifest.MANIFEST,
            loadActiveIds = { activeIds },
            saveActiveIds = { activeIds = it },
            remoteStreamOpener = {
                openerCalls += 1
                RemoteStreamResponse(ByteArrayInputStream(ByteArray(0)), 0L)
            },
            resumableStreamOpener = { _, _ ->
                openerCalls += 1
                RemoteStreamResponse(ByteArrayInputStream(ByteArray(0)), 0L)
            },
            executor = Executor { it.run() },
        )
        for (item in listOf(qwen, kb)) {
            val error = assertThrows(LocalModelPackageException::class.java) {
                manager.downloadAndInstallBlocking(item)
            }
            assertEquals(LocalModelErrorCode.SHA256_MISMATCH, error.code)
            assertNull(manager.installedModel(item.category, item.modelId))
        }
        assertEquals(0, openerCalls)
        assertNull(activeIds.offlineLlmModelId)
        assertNull(manager.snapshot().activeIdFor(LocalModelCategory.KNOWLEDGE_BASE))
    }

    @Test
    fun `single file import validates GGUF magic computes sha and activates offline llm`(@TempDir tempDir: File) {
        val ggufBytes = "GGUF".toByteArray(StandardCharsets.US_ASCII) + ByteArray(128) { index -> (index % 127).toByte() }
        val item = LocalModelPackageItem(
            modelId = "llm-import-test",
            category = LocalModelCategory.OFFLINE_LLM,
            displayName = "LLM Import",
            quantization = "Q4_K_M",
            sizeBytes = ggufBytes.size.toLong(),
            sha256 = "",
            downloadUrls = emptyList(),
            entryFiles = listOf("model.gguf"),
            promptTemplate = "chatml",
        )
        val badMagicItem = item.copy(modelId = "llm-bad-import")
        val badShaItem = item.copy(modelId = "llm-sha-import", sha256 = sha256("other-payload".toByteArray()))
        var activeIds = ActiveLocalModelIds()
        val manager = LocalModelPackageManager(
            storageRoot = File(tempDir, "models"),
            initialManifest = LocalModelManifest(models = listOf(item, badMagicItem, badShaItem)),
            loadActiveIds = { activeIds },
            saveActiveIds = { activeIds = it },
            executor = Executor { it.run() },
        )

        val installed = manager.importSingleFileBlocking(item, ByteArrayInputStream(ggufBytes))
        assertEquals(File(tempDir, "models/llm/llm-import-test"), installed.directory)
        assertArrayEquals(ggufBytes, File(installed.directory, "model.gguf").readBytes())
        assertEquals(sha256(ggufBytes), installed.primaryEntrySha256)
        assertTrue(File(installed.directory, LocalModelPackageManager.METADATA_FILE).isFile)
        assertTrue(File(installed.directory, "metadata.json").isFile)
        assertEquals("llm-import-test", activeIds.offlineLlmModelId)
        assertEquals("llm-import-test", manager.snapshot().activeIdFor(LocalModelCategory.OFFLINE_LLM))
        assertNotNull(manager.installedModel(LocalModelCategory.OFFLINE_LLM, "llm-import-test"))

        val badMagic = assertThrows(LocalModelPackageException::class.java) {
            manager.importSingleFileBlocking(
                badMagicItem,
                ByteArrayInputStream("NOT_A_GGUF_FILE".toByteArray(StandardCharsets.US_ASCII)),
            )
        }
        assertEquals(LocalModelErrorCode.INVALID_MODEL, badMagic.code)
        assertNull(manager.installedModel(LocalModelCategory.OFFLINE_LLM, "llm-bad-import"))
        assertFalse(File(tempDir, "models/llm/llm-bad-import").exists())

        val shaMismatch = assertThrows(LocalModelPackageException::class.java) {
            manager.importSingleFileBlocking(badShaItem, ByteArrayInputStream(ggufBytes))
        }
        assertEquals(LocalModelErrorCode.SHA256_MISMATCH, shaMismatch.code)
        assertNull(manager.installedModel(LocalModelCategory.OFFLINE_LLM, "llm-sha-import"))
        assertFalse(File(tempDir, "models/llm/llm-sha-import").exists())
        assertTrue(File(tempDir, "models/.tmp").listFiles().orEmpty().isEmpty())

        // Explicit active selection and uninstall keep the OFFLINE_LLM slot consistent.
        val matchingShaItem = badShaItem.copy(
            modelId = "llm-sha-ok",
            sha256 = sha256(ggufBytes),
        )
        val managerWithMatch = LocalModelPackageManager(
            storageRoot = File(tempDir, "models"),
            initialManifest = LocalModelManifest(models = listOf(item, matchingShaItem)),
            loadActiveIds = { activeIds },
            saveActiveIds = { activeIds = it },
            executor = Executor { it.run() },
        )
        managerWithMatch.importSingleFileBlocking(matchingShaItem, ByteArrayInputStream(ggufBytes), autoActivate = false)
        assertEquals("llm-import-test", activeIds.offlineLlmModelId)
        assertTrue(managerWithMatch.setActiveModel(LocalModelCategory.OFFLINE_LLM, "llm-sha-ok"))
        assertEquals("llm-sha-ok", activeIds.offlineLlmModelId)
        assertTrue(managerWithMatch.uninstall(LocalModelCategory.OFFLINE_LLM, "llm-sha-ok"))
        assertEquals("llm-import-test", activeIds.offlineLlmModelId)
        assertNull(managerWithMatch.installedModel(LocalModelCategory.OFFLINE_LLM, "llm-sha-ok"))
        assertNotNull(managerWithMatch.installedModel(LocalModelCategory.OFFLINE_LLM, "llm-import-test"))
        assertTrue(managerWithMatch.uninstall(LocalModelCategory.OFFLINE_LLM, "llm-import-test"))
        assertNull(activeIds.offlineLlmModelId)
        assertNull(managerWithMatch.installedModel(LocalModelCategory.OFFLINE_LLM, "llm-import-test"))
    }

    @Test
    fun `single file import accepts SQLite knowledge base header and rejects corrupt db`(@TempDir tempDir: File) {
        val sqliteBytes =
            "SQLite format 3\u0000".toByteArray(StandardCharsets.US_ASCII) + ByteArray(64) { 0x2A }
        val item = LocalModelPackageItem(
            modelId = "kb-import-test",
            category = LocalModelCategory.KNOWLEDGE_BASE,
            displayName = "KB Import",
            quantization = "SQLite FTS5",
            sizeBytes = sqliteBytes.size.toLong(),
            sha256 = "",
            downloadUrls = emptyList(),
            entryFiles = listOf("kb_zh.db"),
        )
        val corruptItem = item.copy(modelId = "kb-corrupt-test")
        var activeIds = ActiveLocalModelIds()
        val manager = LocalModelPackageManager(
            storageRoot = File(tempDir, "models"),
            initialManifest = LocalModelManifest(models = listOf(item, corruptItem)),
            loadActiveIds = { activeIds },
            saveActiveIds = { activeIds = it },
            executor = Executor { it.run() },
        )

        val installed = manager.importSingleFileBlocking(item, ByteArrayInputStream(sqliteBytes))
        assertEquals(File(tempDir, "models/kb/kb-import-test"), installed.directory)
        assertArrayEquals(sqliteBytes, File(installed.directory, "kb_zh.db").readBytes())
        assertEquals(sha256(sqliteBytes), installed.primaryEntrySha256)
        assertTrue(File(installed.directory, LocalModelPackageManager.METADATA_FILE).isFile)
        assertTrue(File(installed.directory, "metadata.json").isFile)
        assertNotNull(manager.installedModel(LocalModelCategory.KNOWLEDGE_BASE, "kb-import-test"))
        assertNull(manager.snapshot().activeIdFor(LocalModelCategory.KNOWLEDGE_BASE))
        assertNull(activeIds.offlineLlmModelId)

        val corrupt = assertThrows(LocalModelPackageException::class.java) {
            manager.importSingleFileBlocking(
                corruptItem,
                ByteArrayInputStream("not a sqlite database".toByteArray(StandardCharsets.US_ASCII)),
            )
        }
        assertEquals(LocalModelErrorCode.INVALID_MODEL, corrupt.code)
        assertNull(manager.installedModel(LocalModelCategory.KNOWLEDGE_BASE, "kb-corrupt-test"))
        assertFalse(File(tempDir, "models/kb/kb-corrupt-test").exists())
        assertTrue(File(tempDir, "models/.tmp").listFiles().orEmpty().isEmpty())
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}