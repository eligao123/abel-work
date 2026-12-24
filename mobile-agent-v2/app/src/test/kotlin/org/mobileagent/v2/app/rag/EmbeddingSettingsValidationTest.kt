package org.mobileagent.v2.app.rag

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EmbeddingSettingsValidationTest {
    @Test
    fun `remote http is blocked while remote https and loopback http are allowed`() {
        val remoteHttp = EmbeddingSettingsValidator.validate(
            enabled = true,
            baseUrl = "http://example.com/v1",
            model = "embedding-model",
            apiKey = "unit-key-value",
        )
        assertFalse(remoteHttp.isValid)
        assertTrue(remoteHttp.baseUrlError.orEmpty().contains("HTTPS"))
        assertTrue(EmbeddingSettingsValidator.validate(true, "https://example.com/v1", "embedding-model", "unit-key-value").isValid)
        assertTrue(EmbeddingSettingsValidator.validate(true, "http://127.0.0.1:11434/v1", "embedding-model", "").isValid)
        assertTrue(EmbeddingSettingsValidator.validate(true, "http://localhost:11434/v1", "embedding-model", "").isValid)
        assertFalse(EmbeddingSettingsValidator.validate(true, "http://127.0.0.1.example.com/v1", "embedding-model", "").isValid)
    }

    @Test
    fun `enabled mode requires base url and model while disabled blank is allowed`() {
        val missingAll = EmbeddingSettingsValidator.validate(false, "", "", "")
        assertTrue(missingAll.isValid)

        val missingWhenEnabled = EmbeddingSettingsValidator.validate(true, "  ", " ", "")
        assertFalse(missingWhenEnabled.isValid)
        assertEqualsContains("Base URL", missingWhenEnabled.baseUrlError)
        assertEqualsContains("Model", missingWhenEnabled.modelError)
        assertEqualsContains("Base URL", missingWhenEnabled.firstError)

        assertTrue(EmbeddingSettingsValidator.validate(true, "https://api.example.com/v1", "embedding-model", "").isValid)
    }

    @Test
    fun `malformed url and control characters are rejected with safe inline messages`() {
        assertNotNull(EmbeddingSettingsValidator.validate(true, "not-a-url", "embedding-model", "").baseUrlError)
        assertNotNull(EmbeddingSettingsValidator.validate(true, "ftp://example.com/v1", "embedding-model", "").baseUrlError)
        assertNotNull(EmbeddingSettingsValidator.validate(true, "https://user:pass@example.com/v1", "embedding-model", "").baseUrlError)

        val secret = "unit-test-secret-value-98765"
        val keyWithControl = EmbeddingSettingsValidator.validate(true, "https://example.com/v1", "embedding-model", "$secret\n")
        assertEqualsContains("控制字符", keyWithControl.apiKeyError)
        assertFalse(keyWithControl.toString().contains(secret))
    }

    @Test
    fun `base url helper flags remote http immediately and ignores blank`() {
        assertNull(EmbeddingSettingsValidator.baseUrlError("  "))
        assertEqualsContains("HTTPS", EmbeddingSettingsValidator.baseUrlError("http://example.com/v1"))
        assertNull(EmbeddingSettingsValidator.baseUrlError("https://api.openai.com/v1"))
        assertNull(EmbeddingSettingsValidator.baseUrlError("http://127.0.0.1:11434/v1"))
    }

    @Test
    fun `reuse primary auth validates the inherited primary base url and hides custom url requirements`() {
        val valid = EmbeddingSettingsValidator.validate(
            enabled = true,
            baseUrl = "",
            model = "text-embedding-3-small",
            apiKey = "",
            reusePrimaryAuth = true,
            primaryBaseUrl = "https://api.openai.com/v1/chat/completions",
        )
        assertTrue(valid.isValid)

        val missingPrimary = EmbeddingSettingsValidator.validate(
            enabled = true,
            baseUrl = "",
            model = "text-embedding-3-small",
            apiKey = "",
            reusePrimaryAuth = true,
            primaryBaseUrl = "",
        )
        assertFalse(missingPrimary.isValid)
        assertTrue(missingPrimary.baseUrlError.orEmpty().contains("主文本模型"))

        val insecurePrimary = EmbeddingSettingsValidator.validate(
            enabled = true,
            baseUrl = "https://ignored.example.com/v1",
            model = "text-embedding-3-small",
            apiKey = "",
            reusePrimaryAuth = true,
            primaryBaseUrl = "http://example.com/v1",
        )
        assertFalse(insecurePrimary.isValid)
        assertTrue(insecurePrimary.baseUrlError.orEmpty().contains("HTTPS"))

        val blankModel = EmbeddingSettingsValidator.validate(
            enabled = true,
            baseUrl = "",
            model = " ",
            apiKey = "",
            reusePrimaryAuth = true,
            primaryBaseUrl = "https://api.openai.com/v1",
        )
        assertFalse(blankModel.isValid)
        assertNotNull(blankModel.modelError)

        val disabled = EmbeddingSettingsValidator.validate(
            enabled = false,
            baseUrl = "",
            model = "",
            apiKey = "",
            reusePrimaryAuth = true,
            primaryBaseUrl = "",
        )
        assertTrue(disabled.isValid)
    }

    @Test
    fun `provider mode disabled and local offline do not block on blank BYOK fields`() {
        for (mode in listOf(EmbeddingProviderMode.DISABLED, EmbeddingProviderMode.LOCAL_OFFLINE)) {
            val blank = EmbeddingSettingsValidator.validate(
                providerMode = mode,
                baseUrl = "",
                model = "",
                apiKey = "",
                reusePrimaryAuth = false,
                primaryBaseUrl = "",
            )
            assertTrue(blank.isValid, "$mode should allow blank BYOK fields")
            assertNull(blank.firstError)

            val staleFields = EmbeddingSettingsValidator.validate(
                providerMode = mode,
                baseUrl = "not-a-url",
                model = "",
                apiKey = "",
                reusePrimaryAuth = true,
                primaryBaseUrl = "",
            )
            assertTrue(staleFields.isValid, "$mode should not block on stale BYOK fields")

            val secret = "unit-test-secret-value-98765"
            val controlKey = EmbeddingSettingsValidator.validate(
                providerMode = mode,
                baseUrl = "",
                model = "",
                apiKey = "$secret\n",
                reusePrimaryAuth = false,
            )
            assertFalse(controlKey.isValid)
            assertEqualsContains("控制字符", controlKey.apiKeyError)
            assertFalse(controlKey.toString().contains(secret))
        }
    }

    @Test
    fun `provider mode remote byok enforces https loopback and required base url and model`() {
        val remoteHttp = EmbeddingSettingsValidator.validate(
            providerMode = EmbeddingProviderMode.REMOTE_BYOK,
            baseUrl = "http://example.com/v1",
            model = "embedding-model",
            apiKey = "unit-key-value",
        )
        assertFalse(remoteHttp.isValid)
        assertTrue(remoteHttp.baseUrlError.orEmpty().contains("HTTPS"))

        assertTrue(
            EmbeddingSettingsValidator.validate(
                providerMode = EmbeddingProviderMode.REMOTE_BYOK,
                baseUrl = "https://example.com/v1",
                model = "embedding-model",
                apiKey = "unit-key-value",
            ).isValid,
        )
        assertTrue(
            EmbeddingSettingsValidator.validate(
                providerMode = EmbeddingProviderMode.REMOTE_BYOK,
                baseUrl = "http://127.0.0.1:11434/v1",
                model = "embedding-model",
                apiKey = "",
            ).isValid,
        )
        assertTrue(
            EmbeddingSettingsValidator.validate(
                providerMode = EmbeddingProviderMode.REMOTE_BYOK,
                baseUrl = "http://localhost:11434/v1",
                model = "embedding-model",
                apiKey = "",
            ).isValid,
        )

        val blankRequired = EmbeddingSettingsValidator.validate(
            providerMode = EmbeddingProviderMode.REMOTE_BYOK,
            baseUrl = "  ",
            model = " ",
            apiKey = "",
            reusePrimaryAuth = false,
        )
        assertFalse(blankRequired.isValid)
        assertEqualsContains("Base URL", blankRequired.baseUrlError)
        assertEqualsContains("Model", blankRequired.modelError)

        val reuseValid = EmbeddingSettingsValidator.validate(
            providerMode = EmbeddingProviderMode.REMOTE_BYOK,
            baseUrl = "",
            model = "text-embedding-3-small",
            apiKey = "",
            reusePrimaryAuth = true,
            primaryBaseUrl = "https://api.openai.com/v1/chat/completions",
        )
        assertTrue(reuseValid.isValid)

        val reuseMissingPrimary = EmbeddingSettingsValidator.validate(
            providerMode = EmbeddingProviderMode.REMOTE_BYOK,
            baseUrl = "",
            model = "text-embedding-3-small",
            apiKey = "",
            reusePrimaryAuth = true,
            primaryBaseUrl = "",
        )
        assertFalse(reuseMissingPrimary.isValid)
        assertEqualsContains("主文本模型", reuseMissingPrimary.baseUrlError)

        val secret = "unit-test-secret-value-98765"
        val controlKey = EmbeddingSettingsValidator.validate(
            providerMode = EmbeddingProviderMode.REMOTE_BYOK,
            baseUrl = "https://example.com/v1",
            model = "embedding-model",
            apiKey = "$secret\n",
        )
        assertFalse(controlKey.isValid)
        assertFalse(controlKey.toString().contains(secret))
    }

    private fun assertEqualsContains(expected: String, actual: String?) {
        assertTrue(actual.orEmpty().contains(expected), "expected <$actual> to contain <$expected>")
    }
}
