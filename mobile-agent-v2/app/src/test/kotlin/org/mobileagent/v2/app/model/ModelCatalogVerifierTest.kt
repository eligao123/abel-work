package org.mobileagent.v2.app.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class ModelCatalogVerifierTest {
    private val sharedFixtureJson = """
        {
          "schemaVersion": 1,
          "catalogRevision": 3,
          "publishedAtMs": 1700000000000,
          "signatureB64": "ignored-signature",
          "trustSource": "ignored-trust",
          "models": [
            {
              "modelId": "m-b",
              "category": "OFFLINE_LLM",
              "displayName": "B",
              "quantization": "Q4",
              "sizeBytes": 12,
              "sha256": "",
              "downloadUrls": ["https://example.com/b.gguf"],
              "entryFiles": ["b.gguf"],
              "contextLength": 4096,
              "minRamGb": 6,
              "parameterBillions": 4.0,
              "promptTemplate": "chatml",
              "recommended": true,
              "releasedAt": "",
              "tags": ["中文"]
            },
            {
              "modelId": "m-a",
              "category": "OFFLINE_LLM",
              "displayName": "A",
              "quantization": "Q4",
              "sizeBytes": 0,
              "sha256": "",
              "downloadUrls": [],
              "entryFiles": ["a.gguf"]
            }
          ]
        }
    """.trimIndent()

    private val sharedCanonicalFixture =
        "{\"schemaVersion\":1,\"catalogRevision\":3,\"publishedAtMs\":1700000000000,\"models\":[" +
            "{\"modelId\":\"m-a\",\"category\":\"OFFLINE_LLM\",\"displayName\":\"A\",\"quantization\":\"Q4\"," +
            "\"sizeBytes\":0,\"sha256\":\"\",\"downloadUrls\":[],\"entryFiles\":[\"a.gguf\"],\"version\":\"v1\"," +
            "\"summary\":\"\",\"embeddingDim\":512,\"fileArtifacts\":[],\"marsOpsRelativePath\":\"llm/m-a/a.gguf\"," +
            "\"maxSequenceLength\":512,\"poolingMode\":\"cls\",\"contextLength\":4096,\"minRamGb\":0," +
            "\"parameterBillions\":0.0,\"promptTemplate\":\"\",\"recommended\":false,\"releasedAt\":\"\",\"tags\":[]}," +
            "{\"modelId\":\"m-b\",\"category\":\"OFFLINE_LLM\",\"displayName\":\"B\",\"quantization\":\"Q4\"," +
            "\"sizeBytes\":12,\"sha256\":\"\",\"downloadUrls\":[\"https://example.com/b.gguf\"]," +
            "\"entryFiles\":[\"b.gguf\"],\"version\":\"v1\",\"summary\":\"\",\"embeddingDim\":512,\"fileArtifacts\":[]," +
            "\"marsOpsRelativePath\":\"llm/m-b/b.gguf\",\"maxSequenceLength\":512,\"poolingMode\":\"cls\"," +
            "\"contextLength\":4096,\"minRamGb\":6,\"parameterBillions\":4.0,\"promptTemplate\":\"chatml\"," +
            "\"recommended\":true,\"releasedAt\":\"\",\"tags\":[\"中文\"]}]}"

    private fun generateKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        return generator.generateKeyPair()
    }

    private fun sign(manifest: LocalModelManifest, keyPair: KeyPair): LocalModelManifest {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        signer.update(ModelCatalogVerifier.canonicalManifestPayload(manifest))
        val signatureB64 = Base64.getEncoder().encodeToString(signer.sign())
        return manifest.copy(signatureB64 = signatureB64, trustSource = "OFFICIAL_SIGNED")
    }

    private fun spkiB64(keyPair: KeyPair): String =
        Base64.getEncoder().encodeToString(keyPair.public.encoded)

    @Test
    fun `canonical payload matches Python signer fixture and ignores signature trust source and model order`() {
        val manifest = LocalModelManifest.parseJson(sharedFixtureJson)
        val canonical = String(ModelCatalogVerifier.canonicalManifestPayload(manifest), StandardCharsets.UTF_8)
        assertEquals(sharedCanonicalFixture, canonical)

        val mutated = manifest.copy(
            signatureB64 = "another-signature",
            trustSource = "CUSTOM_UNSIGNED_MIRROR",
            models = manifest.models.reversed(),
        )
        assertEquals(canonical, String(ModelCatalogVerifier.canonicalManifestPayload(mutated), StandardCharsets.UTF_8))
        assertNotEquals(canonical, String(ModelCatalogVerifier.canonicalManifestPayload(manifest.copy(catalogRevision = 4L)), StandardCharsets.UTF_8))
    }

    @Test
    fun `valid ephemeral P-256 signature returns OFFICIAL_SIGNED and tampered model is rejected`() {
        val keyPair = generateKeyPair()
        val publicKey = spkiB64(keyPair)
        val unsigned = LocalModelManifest.parseJson(sharedFixtureJson).copy(catalogRevision = 5L, signatureB64 = "")
        val signed = sign(unsigned, keyPair)

        val trust = ModelCatalogVerifier.verifyRemoteCatalog(
            url = DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL,
            manifest = signed,
            cachedRevision = 4L,
            pinnedPublicKeySpkiB64 = publicKey,
        )
        assertEquals(CatalogTrustState.OFFICIAL_SIGNED, trust)

        // Official catalog prefix also verifies.
        val prefixedTrust = ModelCatalogVerifier.verifyRemoteCatalog(
            url = "https://raw.githubusercontent.com/eligao123/abel-work/main/catalog/models-manifest.json",
            manifest = signed,
            cachedRevision = 5L,
            pinnedPublicKeySpkiB64 = publicKey,
        )
        assertEquals(CatalogTrustState.OFFICIAL_SIGNED, prefixedTrust)

        val tampered = signed.copy(
            models = signed.models.map { item ->
                if (item.modelId == "m-a") item.copy(displayName = "Tampered") else item
            },
        )
        assertThrows(SecurityException::class.java) {
            ModelCatalogVerifier.verifyRemoteCatalog(
                url = DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL,
                manifest = tampered,
                cachedRevision = 0L,
                pinnedPublicKeySpkiB64 = publicKey,
            )
        }

        val wrongKey = spkiB64(generateKeyPair())
        assertThrows(SecurityException::class.java) {
            ModelCatalogVerifier.verifyRemoteCatalog(
                url = DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL,
                manifest = signed,
                cachedRevision = 0L,
                pinnedPublicKeySpkiB64 = wrongKey,
            )
        }
    }

    @Test
    fun `official catalog rejects missing signature even when unsigned custom allowed`() {
        val keyPair = generateKeyPair()
        val unsigned = LocalModelManifest.parseJson(sharedFixtureJson).copy(catalogRevision = 1L, signatureB64 = "")
        assertThrows(SecurityException::class.java) {
            ModelCatalogVerifier.verifyRemoteCatalog(
                url = DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL,
                manifest = unsigned,
                cachedRevision = 0L,
                pinnedPublicKeySpkiB64 = spkiB64(keyPair),
                allowUnsignedCustom = true,
            )
        }
        assertThrows(SecurityException::class.java) {
            ModelCatalogVerifier.verifyRemoteCatalog(
                url = DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL,
                manifest = unsigned,
                cachedRevision = 0L,
                pinnedPublicKeySpkiB64 = null,
            )
        }
    }

    @Test
    fun `catalog revision rollback is rejected`() {
        val keyPair = generateKeyPair()
        val publicKey = spkiB64(keyPair)
        val signed = sign(LocalModelManifest.parseJson(sharedFixtureJson).copy(catalogRevision = 4L), keyPair)
        assertThrows(SecurityException::class.java) {
            ModelCatalogVerifier.verifyRemoteCatalog(
                url = DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL,
                manifest = signed,
                cachedRevision = 5L,
                pinnedPublicKeySpkiB64 = publicKey,
            )
        }
        assertEquals(
            CatalogTrustState.OFFICIAL_SIGNED,
            ModelCatalogVerifier.verifyRemoteCatalog(
                url = DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL,
                manifest = signed,
                cachedRevision = 4L,
                pinnedPublicKeySpkiB64 = publicKey,
            ),
        )
    }

    @Test
    fun `cleartext non-loopback HTTP catalog is rejected`() {
        val manifest = LocalModelManifest.parseJson(sharedFixtureJson)
        assertThrows(SecurityException::class.java) {
            ModelCatalogVerifier.verifyRemoteCatalog(
                url = "http://example.com/catalog/models-manifest.json",
                manifest = manifest,
                cachedRevision = 0L,
            )
        }
        assertThrows(SecurityException::class.java) {
            ModelCatalogVerifier.verifyRemoteCatalog(
                url = "http://127.0.0.1.evil.example/catalog.json",
                manifest = manifest,
                cachedRevision = 0L,
            )
        }
        assertThrows(SecurityException::class.java) {
            ModelCatalogVerifier.verifyRemoteCatalog(
                url = "ftp://example.com/catalog.json",
                manifest = manifest,
                cachedRevision = 0L,
            )
        }
    }

    @Test
    fun `unsigned local Mars Ops loopback and emulator urls return MARS_OPS_LAN`() {
        val manifest = LocalModelManifest.parseJson(sharedFixtureJson).copy(signatureB64 = "")
        assertEquals(
            CatalogTrustState.MARS_OPS_LAN,
            ModelCatalogVerifier.verifyRemoteCatalog(
                url = "http://127.0.0.1:9100/api/models/manifest",
                manifest = manifest,
                cachedRevision = 0L,
            ),
        )
        assertEquals(
            CatalogTrustState.MARS_OPS_LAN,
            ModelCatalogVerifier.verifyRemoteCatalog(
                url = "http://10.0.2.2:9100/api/models/manifest",
                manifest = manifest,
                cachedRevision = 0L,
            ),
        )
    }

    @Test
    fun `custom HTTPS unsigned catalog requires explicit opt in and signed custom verifies with pin`() {
        val keyPair = generateKeyPair()
        val publicKey = spkiB64(keyPair)
        val unsigned = LocalModelManifest.parseJson(sharedFixtureJson).copy(signatureB64 = "")
        val customUrl = "https://mirror.example.com/catalog/models-manifest.json"
        assertThrows(SecurityException::class.java) {
            ModelCatalogVerifier.verifyRemoteCatalog(
                url = customUrl,
                manifest = unsigned,
                cachedRevision = 0L,
                pinnedPublicKeySpkiB64 = publicKey,
                allowUnsignedCustom = false,
            )
        }
        assertEquals(
            CatalogTrustState.CUSTOM_UNSIGNED_MIRROR,
            ModelCatalogVerifier.verifyRemoteCatalog(
                url = customUrl,
                manifest = unsigned,
                cachedRevision = 0L,
                pinnedPublicKeySpkiB64 = publicKey,
                allowUnsignedCustom = true,
            ),
        )
        val signedCustom = sign(unsigned, keyPair)
        assertEquals(
            CatalogTrustState.OFFICIAL_SIGNED,
            ModelCatalogVerifier.verifyRemoteCatalog(
                url = customUrl,
                manifest = signedCustom,
                cachedRevision = 0L,
                pinnedPublicKeySpkiB64 = publicKey,
                allowUnsignedCustom = false,
            ),
        )
    }

    @Test
    fun `official committed models manifest verifies with pinned P-256 key`() {
        val candidates = listOf(
            java.io.File("catalog/models-manifest.json"),
            java.io.File("../catalog/models-manifest.json"),
            java.io.File("../../catalog/models-manifest.json"),
        )
        val manifestFile = candidates.firstOrNull { it.isFile }
            ?: error("catalog/models-manifest.json not found from ${java.io.File(".").absolutePath}")
        val manifest = LocalModelManifest.parseJson(manifestFile.readText(StandardCharsets.UTF_8))
        val trust = ModelCatalogVerifier.verifyRemoteCatalog(
            url = DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL,
            manifest = manifest,
            cachedRevision = 0L,
        )
        assertEquals(CatalogTrustState.OFFICIAL_SIGNED, trust)
        val hex64 = Regex("^[0-9a-f]{64}$")
        for (modelId in listOf(
            DefaultLocalModelManifest.MODEL_QWEN3_4B_Q4_K_M,
            DefaultLocalModelManifest.MODEL_GEMMA3_4B_Q4_K_M,
        )) {
            val item = manifest.models.firstOrNull { it.modelId == modelId }
                ?: error("missing $modelId in models-manifest.json")
            assertEquals(true, hex64.matches(item.sha256), "$modelId sha256 invalid")
            assertEquals(true, item.sizeBytes > 2_000_000_000L, "$modelId sizeBytes too small")
            assertEquals(true, item.downloadUrls.isNotEmpty() && item.downloadUrls.all { it.startsWith("https://") })
        }
    }
}