package org.mobileagent.v2.app.rag

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EmbeddingSettingsUiStateTest {
    @Test
    fun `three modes are mutually exclusive and local offline never clears or sends the stored BYOK key`() {
        val remote = EmbeddingSettingsUiState(
            mode = EmbeddingProviderMode.REMOTE_BYOK,
            initialEmbeddingEnabled = true,
            reusePrimaryAuth = false,
            baseUrl = "https://embed.example.test/v1",
            model = "text-embedding-3-small",
            apiKeyInput = "unit-secret-key-12345",
            hasStoredApiKey = true,
        )
        assertTrue(remote.showByokForm)
        assertFalse(remote.showLocalSection)
        assertFalse(remote.showDisabledNotice)
        assertTrue(remote.showPrivacyNotice)

        val local = remote.withSelectedMode(EmbeddingProviderMode.LOCAL_OFFLINE)
        assertTrue(local.showLocalSection)
        assertFalse(local.showByokForm)
        assertFalse(local.showDisabledNotice)
        assertEquals(EmbeddingSettingsCopy.LOCAL_FALLBACK_GUARD, local.modeNotice)
        assertEquals("unit-secret-key-12345", local.apiKeyInput)
        assertTrue(local.hasStoredApiKey)
        assertTrue(local.showLocalSection)
        assertEquals(true, local.embeddingEnabledForPersistence)
        val localConfig = local.toEmbeddingConfig()
        assertEquals(EmbeddingProviderMode.LOCAL_OFFLINE, localConfig.providerMode)
        assertEquals("", localConfig.apiKey)
        assertTrue(localConfig.enabled)
        assertNull(EmbeddingProviderResolver.resolve(localConfig, localModelFilesResolver = { null }))

        val disabled = remote.withSelectedMode(EmbeddingProviderMode.DISABLED)
        assertTrue(disabled.showDisabledNotice)
        assertFalse(disabled.showByokForm)
        assertFalse(disabled.showLocalSection)
        assertEquals(EmbeddingSettingsCopy.DISABLED_NOTICE, disabled.modeNotice)
        assertEquals("unit-secret-key-12345", disabled.apiKeyInput)
        assertTrue(disabled.hasStoredApiKey)
        assertFalse(disabled.embeddingEnabledForPersistence)
        val disabledConfig = disabled.toEmbeddingConfig()
        assertEquals(EmbeddingProviderMode.DISABLED, disabledConfig.providerMode)
        assertFalse(disabledConfig.enabled)
        assertFalse(disabledConfig.clearStoredApiKey)
        assertEquals("https://embed.example.test/v1", disabledConfig.baseUrl)
        assertEquals("text-embedding-3-small", disabledConfig.model)

        // After DISABLED is persisted, switching to LOCAL_OFFLINE keeps the persisted false flag.
        val persistedDisabled = disabled.withSaved(keyPresent = true)
        assertEquals(false, persistedDisabled.embeddingEnabledForPersistence)
        val localFromDisabled = persistedDisabled.withSelectedMode(EmbeddingProviderMode.LOCAL_OFFLINE)
        assertFalse(localFromDisabled.embeddingEnabledForPersistence)
        assertFalse(localFromDisabled.toEmbeddingConfig().enabled)
    }

    @Test
    fun `local model status exposes ready empty loading error and checksum guard copy`() {
        val notInstalled = EmbeddingLocalModelStatus(manifestHasValidChecksum = false)
        assertEquals("端侧模型未安装", notInstalled.statusTitle)
        assertEquals(EmbeddingSettingsCopy.LOCAL_FALLBACK_GUARD, notInstalled.missingLine)
        assertEquals("需通过已签发清单或本地导入安装", notInstalled.installHint)
        assertNotNull(notInstalled.checksumDisabledLine)
        assertTrue(notInstalled.checksumDisabledLine.orEmpty().contains("SHA-256"))
        assertNull(notInstalled.sizeLine)
        assertFalse(notInstalled.canRemove)

        val loading = notInstalled.copy(loading = true)
        assertEquals("正在读取端侧模型状态…", loading.statusTitle)
        assertNull(loading.missingLine)
        assertEquals("正在读取端侧模型状态…", loading.installHint)
        assertNull(loading.checksumDisabledLine)
        assertFalse(loading.canRemove)

        val failed = notInstalled.copy(errorMessage = "读取超时")
        assertEquals("端侧模型状态读取失败", failed.statusTitle)
        assertNull(failed.missingLine)
        assertNotNull(failed.installHint)
        assertEquals("读取超时", failed.detailErrorLine)
        assertFalse(failed.canRemove)

        val bytes = (28.4 * 1024 * 1024).toLong()
        val ready = EmbeddingLocalModelStatus(
            installed = true,
            dimension = 512,
            totalBytes = bytes,
            manifestHasValidChecksum = false,
        )
        assertEquals("512 维 · 端侧离线就绪", ready.statusTitle)
        assertEquals("文件总大小：28.4 MB", ready.sizeLine)
        assertNull(ready.missingLine)
        assertNull(ready.installHint)
        assertNull(ready.checksumDisabledLine)
        assertTrue(ready.canRemove)

        val ready384 = ready.copy(dimension = 384)
        assertEquals("384 维 · 端侧离线就绪", ready384.statusTitle)
    }

    @Test
    fun `manifest checksum guard requires a non-zero 64 hex sha256`() {
        assertFalse(EmbeddingLocalModelStatus.isValidManifestSha256(""))
        assertFalse(EmbeddingLocalModelStatus.isValidManifestSha256("   "))
        assertFalse(EmbeddingLocalModelStatus.isValidManifestSha256("a".repeat(63)))
        assertFalse(EmbeddingLocalModelStatus.isValidManifestSha256("g".repeat(64)))
        assertFalse(EmbeddingLocalModelStatus.isValidManifestSha256("0".repeat(64)))
        assertTrue(EmbeddingLocalModelStatus.isValidManifestSha256("a".repeat(64)))
        assertTrue(EmbeddingLocalModelStatus.isValidManifestSha256("A1".repeat(32)))
    }

    @Test
    fun `five states cover normal empty loading error and extreme data`() {
        val normal = EmbeddingSettingsUiState(
            mode = EmbeddingProviderMode.REMOTE_BYOK,
            reusePrimaryAuth = false,
            baseUrl = "https://api.example.test/v1",
            model = "text-embedding-3-small",
            apiKeyInput = "unit-secret-value-98765",
            hasStoredApiKey = true,
        )
        assertTrue(normal.canSave)
        assertTrue(normal.saveEnabled)
        assertFalse(normal.isBusy)
        assertNull(normal.errorDisplay)
        assertNull(normal.progressText)
        assertEquals("已配置，留空保持不变", normal.keyHint)
        assertTrue(normal.clearKeyVisible)
        assertTrue(normal.canClearStoredKey)
        assertEquals("含隐私或本地锁定的记忆不会外发至云端。", EmbeddingSettingsCopy.PRIVACY_NOTICE)
        assertTrue(normal.showPrivacyNotice)
        assertFalse(normal.toString().contains("unit-secret-value-98765"))

        val empty = EmbeddingSettingsUiState(
            mode = EmbeddingProviderMode.REMOTE_BYOK,
            reusePrimaryAuth = false,
            baseUrl = "",
            model = "",
            apiKeyInput = "",
        )
        assertFalse(empty.canSave)
        assertFalse(empty.saveEnabled)
        assertNotNull(empty.validation.baseUrlError)
        assertNotNull(empty.validation.modelError)
        assertEquals("输入 Embedding API Key", empty.keyHint)
        assertTrue(empty.clearKeyVisible)
        assertFalse(empty.canClearStoredKey)
        assertTrue(empty.showPrivacyNotice)

        val loading = normal.copy(
            isLoading = true,
            progressMessage = EmbeddingSettingsCopy.LOADING_CONFIG,
        )
        assertTrue(loading.isBusy)
        assertFalse(loading.canSave)
        assertEquals("正在读取配置…", loading.progressText)
        assertFalse(loading.reuseEnabled)
        assertFalse(loading.modelEnabled)
        assertFalse(loading.baseUrlEnabled)
        assertFalse(loading.apiKeyEnabled)
        assertFalse(loading.canClearStoredKey)

        val saving = normal.copy(
            isSaving = true,
            progressMessage = EmbeddingSettingsCopy.SAVING_CONFIG,
        )
        assertTrue(saving.isBusy)
        assertFalse(saving.canSave)
        assertEquals("正在保存…", saving.progressText)

        val secret = "unit-secret-value-98765"
        val failed = normal.withError("保存失败：$secret")
        assertFalse(failed.isBusy)
        assertNotNull(failed.errorDisplay)
        assertFalse(failed.errorDisplay.orEmpty().contains(secret))
        assertTrue(failed.errorDisplay.orEmpty().contains("***"))
        assertFalse(failed.toString().contains(secret))
        assertNull(failed.savedNotice)

        val longUrl = "https://api.example.test/" + "path/".repeat(30) + "endpoint?token=" + "x".repeat(80)
        val longModel = "embedding-model-" + "segment-".repeat(20)
        val extreme = normal.copy(
            baseUrl = longUrl,
            model = longModel,
        ).withError("x".repeat(500))
        assertTrue(extreme.baseUrlDisplay.length <= EmbeddingSettingsUiState.MAX_DISPLAY_URL_CHARS)
        assertTrue(extreme.baseUrlDisplay.endsWith("…"))
        assertTrue(extreme.modelDisplay.length <= EmbeddingSettingsUiState.MAX_DISPLAY_MODEL_CHARS)
        assertTrue(extreme.modelDisplay.endsWith("…"))
        assertTrue(extreme.errorMessage.orEmpty().length <= EmbeddingSettingsUiState.MAX_ERROR_CHARS)
        assertTrue(extreme.canSave)
        assertFalse(extreme.toString().contains(secret))
    }

    @Test
    fun `loaded config maps all fields and saving clears only the draft key`() {
        val config = EmbeddingConfig(
            enabled = false,
            baseUrl = "https://embed.example.test/v1",
            model = "embed-model",
            apiKey = "stored-secret-123",
            timeoutMs = 2000,
            maxBatchSize = 4,
            reusePrimaryAuth = false,
            providerMode = EmbeddingProviderMode.LOCAL_OFFLINE,
        ).withPrimaryEndpoint("https://primary.example.test/v1", "primary.example.test")
        val loaded = EmbeddingSettingsUiState(isLoading = true, errorMessage = "old").withLoadedConfig(config)
        assertEquals(EmbeddingProviderMode.LOCAL_OFFLINE, loaded.mode)
        assertEquals("", loaded.apiKeyInput)
        assertTrue(loaded.hasStoredApiKey)
        assertEquals("已配置，留空保持不变", loaded.keyHint)
        assertFalse(loaded.isLoading)
        assertNull(loaded.errorMessage)
        assertEquals("https://embed.example.test/v1", loaded.baseUrl)
        assertEquals("embed-model", loaded.model)
        assertEquals("primary.example.test", loaded.primaryHostLabel)
        assertEquals("主模型：primary.example.test（复用接口与 API Key，密钥不在此展示）", loaded.primaryHostDisplay)
        assertFalse(loaded.reusePrimaryAuth)
        assertFalse(loaded.embeddingEnabledForPersistence)

        val saved = loaded.withSaved(keyPresent = false, notice = EmbeddingSettingsCopy.CLEARED_KEY)
        assertFalse(saved.hasStoredApiKey)
        assertEquals("", saved.apiKeyInput)
        assertNull(saved.errorMessage)
        assertEquals("已清空已存 Key", saved.savedNotice)
        assertFalse(saved.isBusy)
    }

    @Test
    fun `format and ellipsize helpers stay bounded for extreme values`() {
        assertEquals("0 B", formatEmbeddingFileSize(0))
        assertEquals("0 B", formatEmbeddingFileSize(-1))
        assertEquals("512 B", formatEmbeddingFileSize(512))
        assertEquals("1.5 KB", formatEmbeddingFileSize(1536))
        assertEquals("28.4 MB", formatEmbeddingFileSize((28.4 * 1024 * 1024).toLong()))
        assertEquals("2.00 GB", formatEmbeddingFileSize(2L * 1024 * 1024 * 1024))
        assertEquals("abc", ellipsizeSingleLine("  abc  ", 8))
        assertEquals("a…", ellipsizeSingleLine("abcdef", 2))
        assertEquals("…", ellipsizeSingleLine("abcdef", 1))
        assertEquals("a b", ellipsizeSingleLine("a\n\tb", 10))
        assertTrue(ellipsizeSingleLine("x".repeat(1000), 64).length == 64)
    }
}
