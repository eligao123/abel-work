package org.mobileagent.v2.app.model

import org.mobileagent.v2.kernel.StrictJsonCodec
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale

/** Trust provenance of the active local model catalog. */
enum class CatalogTrustState(val labelZh: String) {
    BUILTIN("内置默认目录"),
    OFFICIAL_SIGNED("已验签官方源"),
    MARS_OPS_LAN("Mars Ops 局域网源"),
    CUSTOM_UNSIGNED_MIRROR("未签名自定义源"),
}

/**
 * Pure-JVM verifier for continuously updatable model catalogs.
 *
 * Canonical payload rules are shared with `scripts/offline-kb/sign_model_catalog.py`:
 * UTF-8 compact JSON with fixed key order, sorted models, and signatures over
 * `schemaVersion`, `catalogRevision`, `publishedAtMs`, and `models` only
 * (`signatureB64` / `trustSource` are intentionally excluded).
 */
object ModelCatalogVerifier {
    const val OFFICIAL_CATALOG_PREFIX = "https://raw.githubusercontent.com/eligao123/abel-work/main/catalog/"

    /** Release-time pin hook: official ECDSA P-256 X.509 SPKI Base64 public key. */
    @Volatile
    var OFFICIAL_PUBLIC_KEY_SPKI_B64: String? =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEPGoJhuXlIyM30oof5gAmVMYhI/mqCk3TpoWHpyWeFabW9p5LqL/o8HZHy3wVgf5wgR2XFOmTaScppbIs1jgfpg=="

    private const val LOCAL_MARS_OPS_HOST = "127.0.0.1"
    private const val EMULATOR_MARS_OPS_HOST = "10.0.2.2"

    fun canonicalManifestPayload(manifest: LocalModelManifest): ByteArray {
        val sortedModels = manifest.models.sortedWith(
            compareBy<LocalModelPackageItem> { it.category.wireName }.thenBy { it.modelId },
        )
        val canonicalRoot = linkedMapOf<String, Any?>(
            "schemaVersion" to manifest.schemaVersion,
            "catalogRevision" to manifest.catalogRevision,
            "publishedAtMs" to manifest.publishedAtMs,
            "models" to sortedModels.map(::canonicalModelMap),
        )
        return StrictJsonCodec.encode(canonicalRoot).toByteArray(StandardCharsets.UTF_8)
    }

    private fun canonicalModelMap(item: LocalModelPackageItem): Map<String, Any?> =
        linkedMapOf(
            "modelId" to item.modelId,
            "category" to item.category.wireName,
            "displayName" to item.displayName,
            "quantization" to item.quantization,
            "sizeBytes" to item.sizeBytes,
            "sha256" to item.sha256,
            "downloadUrls" to item.downloadUrls,
            "entryFiles" to item.entryFiles,
            "version" to item.version,
            "summary" to item.summary,
            "embeddingDim" to item.embeddingDim,
            "fileArtifacts" to item.fileArtifacts.map { artifact ->
                linkedMapOf<String, Any?>(
                    "fileName" to artifact.fileName,
                    "sizeBytes" to artifact.sizeBytes,
                    "sha256" to artifact.sha256,
                    "downloadUrls" to artifact.downloadUrls,
                )
            },
            "marsOpsRelativePath" to item.marsOpsRelativePath,
            "maxSequenceLength" to item.maxSequenceLength,
            "poolingMode" to item.poolingMode,
            "contextLength" to item.contextLength,
            "minRamGb" to item.minRamGb,
            "parameterBillions" to item.parameterBillions,
            "promptTemplate" to item.promptTemplate,
            "recommended" to item.recommended,
            "releasedAt" to item.releasedAt,
            "tags" to item.tags,
        )

    fun verifyRemoteCatalog(
        url: String,
        manifest: LocalModelManifest,
        cachedRevision: Long,
        pinnedPublicKeySpkiB64: String? = OFFICIAL_PUBLIC_KEY_SPKI_B64,
        allowUnsignedCustom: Boolean = false,
    ): CatalogTrustState {
        val uri = validateRemoteCatalogUrl(url)
        if (manifest.catalogRevision < 0L) {
            throw SecurityException("模型目录版本号非法")
        }
        if (manifest.catalogRevision < cachedRevision) {
            throw SecurityException("模型目录版本回退已拒绝：${manifest.catalogRevision} < $cachedRevision")
        }

        val officialSource = isOfficialCatalogUrl(url)
        val hasPinnedKeyAndSignature = !pinnedPublicKeySpkiB64.isNullOrBlank() && manifest.signatureB64.isNotBlank()
        if (officialSource || hasPinnedKeyAndSignature) {
            if (manifest.signatureB64.isBlank()) {
                throw SecurityException("官方模型目录缺少签名，已拒绝")
            }
            val pinnedKey = pinnedPublicKeySpkiB64?.trim()?.takeIf { it.isNotEmpty() }
                ?: OFFICIAL_PUBLIC_KEY_SPKI_B64?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw SecurityException("官方模型目录缺少固定公钥，已拒绝")
            verifyEcdsaP256Signature(canonicalManifestPayload(manifest), manifest.signatureB64, pinnedKey)
            return CatalogTrustState.OFFICIAL_SIGNED
        }

        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        if (host == LOCAL_MARS_OPS_HOST || host == EMULATOR_MARS_OPS_HOST) {
            return CatalogTrustState.MARS_OPS_LAN
        }
        if (uri.scheme.equals("https", ignoreCase = true) && allowUnsignedCustom) {
            return CatalogTrustState.CUSTOM_UNSIGNED_MIRROR
        }
        throw SecurityException("未签名的自定义模型目录已拒绝")
    }

    fun isOfficialCatalogUrl(url: String): Boolean {
        val clean = url.trim()
        return clean == DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL || clean.startsWith(OFFICIAL_CATALOG_PREFIX)
    }

    fun validateRemoteCatalogUrl(rawUrl: String): URI {
        if (rawUrl.isBlank() || rawUrl.any(Char::isISOControl)) {
            throw SecurityException("模型目录地址为空或包含非法字符")
        }
        val uri = runCatching { URI(rawUrl.trim()) }
            .getOrElse { throw SecurityException("模型目录地址无效") }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
            ?: throw SecurityException("模型目录地址缺少协议")
        if (scheme != "https" && scheme != "http") {
            throw SecurityException("模型目录仅支持 HTTPS 或本地 Mars Ops HTTP")
        }
        val host = uri.host?.trim()
        if (host.isNullOrEmpty() || !uri.rawUserInfo.isNullOrEmpty()) {
            throw SecurityException("模型目录地址主机非法")
        }
        if (scheme == "http") {
            val normalizedHost = host.lowercase(Locale.ROOT)
            if (normalizedHost != LOCAL_MARS_OPS_HOST && normalizedHost != EMULATOR_MARS_OPS_HOST) {
                throw SecurityException("明文 HTTP 模型目录仅允许本地 Mars Ops 主机")
            }
        }
        return uri
    }

    fun verifyEcdsaP256Signature(payload: ByteArray, signatureB64: String, publicKeySpkiB64: String) {
        if (signatureB64.isBlank() || publicKeySpkiB64.isBlank()) {
            throw SecurityException("模型目录签名或公钥为空")
        }
        try {
            val keyBytes = Base64.getDecoder().decode(publicKeySpkiB64.trim())
            val decodedKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(keyBytes))
            val ecKey = decodedKey as? ECPublicKey
                ?: throw SecurityException("模型目录公钥不是 EC P-256 公钥")
            val fieldSize = runCatching { ecKey.params.curve.field.fieldSize }.getOrDefault(0)
            if (fieldSize != 256) {
                throw SecurityException("模型目录公钥必须为 EC P-256")
            }
            val signatureBytes = Base64.getDecoder().decode(signatureB64.trim())
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(ecKey)
            verifier.update(payload)
            if (!verifier.verify(signatureBytes)) {
                throw SecurityException("模型目录 ECDSA P-256 签名校验失败")
            }
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            throw SecurityException("模型目录 ECDSA P-256 签名校验失败", e)
        }
    }
}

var OFFICIAL_PUBLIC_KEY_SPKI_B64: String?
    get() = ModelCatalogVerifier.OFFICIAL_PUBLIC_KEY_SPKI_B64
    set(value) {
        ModelCatalogVerifier.OFFICIAL_PUBLIC_KEY_SPKI_B64 = value
    }

fun canonicalManifestPayload(manifest: LocalModelManifest): ByteArray =
    ModelCatalogVerifier.canonicalManifestPayload(manifest)

fun verifyRemoteCatalog(
    url: String,
    manifest: LocalModelManifest,
    cachedRevision: Long,
    pinnedPublicKeySpkiB64: String? = OFFICIAL_PUBLIC_KEY_SPKI_B64,
    allowUnsignedCustom: Boolean = false,
): CatalogTrustState = ModelCatalogVerifier.verifyRemoteCatalog(
    url = url,
    manifest = manifest,
    cachedRevision = cachedRevision,
    pinnedPublicKeySpkiB64 = pinnedPublicKeySpkiB64,
    allowUnsignedCustom = allowUnsignedCustom,
)