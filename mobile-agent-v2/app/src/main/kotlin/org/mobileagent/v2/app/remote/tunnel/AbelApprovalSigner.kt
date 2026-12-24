package org.mobileagent.v2.app.remote.tunnel

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

internal const val APPROVAL_CANONICAL_PREFIX = "abel-approval-v1"
internal const val APPROVAL_KEY_ALIAS = "abel_approval_signing_p256_v1"

private val APPROVAL_CANONICAL_DECISIONS = setOf("approve", "deny")

internal data class SignedApprovalTicket(
    val signatureDerBase64: String,
    val pubkeySpkiBase64: String? = null,
    val isStrongBoxBacked: Boolean = false,
)

/** Pure-JVM signing seam so approval protocol tests never touch Android Keystore. */
internal fun interface ApprovalSignatureProvider {
    fun sign(payload: ByteArray): SignedApprovalTicket
}

internal fun buildCanonicalApprovalPayload(
    approvalId: String,
    intentHash: String,
    workspaceBaseRev: String,
    dataEgressScope: String,
    nonce: String,
    expiresAtMs: Long,
    ledgerSeqId: Long,
    decision: String,
): ByteArray {
    requireCanonicalApprovalField("approval_id", approvalId)
    requireCanonicalApprovalField("intent_hash", intentHash)
    requireCanonicalApprovalField("workspace_base_rev", workspaceBaseRev)
    requireCanonicalApprovalField("data_egress_scope", dataEgressScope)
    requireCanonicalApprovalField("nonce", nonce)
    if (expiresAtMs < 0L || ledgerSeqId < 0L) {
        throw AbelTunnelException(
            AbelTunnelErrors.INVALID_REQUEST,
            "审批签名参数不完整",
        )
    }
    if (decision !in APPROVAL_CANONICAL_DECISIONS) {
        throw AbelTunnelException(
            AbelTunnelErrors.INVALID_REQUEST,
            "审批决定无效",
        )
    }
    val canonical = buildString {
        append(APPROVAL_CANONICAL_PREFIX)
        append('\n')
        append(approvalId)
        append('\n')
        append(intentHash)
        append('\n')
        append(workspaceBaseRev)
        append('\n')
        append(dataEgressScope)
        append('\n')
        append(nonce)
        append('\n')
        append(expiresAtMs.toString())
        append('\n')
        append(ledgerSeqId.toString())
        append('\n')
        append(decision)
    }
    return canonical.toByteArray(Charsets.UTF_8)
}

private fun requireCanonicalApprovalField(name: String, value: String) {
    if (
        value.isBlank() ||
        value.any {
            it == '\n' || it == '\r' || it == '\u2028' || it == '\u2029' || it.isISOControl()
        }
    ) {
        throw AbelTunnelException(
            AbelTunnelErrors.INVALID_REQUEST,
            "审批签名参数无效：$name",
        )
    }
}

internal object AbelApprovalSigner {
    const val CANONICAL_PREFIX = APPROVAL_CANONICAL_PREFIX

    fun buildCanonicalApprovalPayload(
        approvalId: String,
        intentHash: String,
        workspaceBaseRev: String,
        dataEgressScope: String,
        nonce: String,
        expiresAtMs: Long,
        ledgerSeqId: Long,
        decision: String,
    ): ByteArray = org.mobileagent.v2.app.remote.tunnel.buildCanonicalApprovalPayload(
        approvalId = approvalId,
        intentHash = intentHash,
        workspaceBaseRev = workspaceBaseRev,
        dataEgressScope = dataEgressScope,
        nonce = nonce,
        expiresAtMs = expiresAtMs,
        ledgerSeqId = ledgerSeqId,
        decision = decision,
    )
}

/**
 * Signs canonical approval payloads with an Android Keystore EC P-256 key
 * (`SHA256withECDSA`). StrongBox is preferred on API 28+, with an explicit TEE/Keystore
 * fallback that is truthfully reported through [SignedApprovalTicket.isStrongBoxBacked].
 */
internal class AndroidStrongBoxApprovalSigner(
    private val keyAlias: String = APPROVAL_KEY_ALIAS,
    private val preferStrongBox: Boolean = true,
) : ApprovalSignatureProvider {
    private data class ResolvedSigningKey(
        val privateKey: PrivateKey,
        val publicKey: PublicKey,
        val strongBoxBacked: Boolean,
    )

    override fun sign(payload: ByteArray): SignedApprovalTicket {
        if (payload.isEmpty()) {
            throw AbelTunnelException(AbelTunnelErrors.ERR_SIGNATURE_INVALID, "审批签名内容为空")
        }
        val resolved = try {
            resolveSigningKey()
        } catch (e: AbelTunnelException) {
            throw e
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.ERR_SIGNATURE_INVALID, "审批签名密钥不可用", e)
        }
        val signatureBytes = try {
            Signature.getInstance("SHA256withECDSA").run {
                initSign(resolved.privateKey)
                update(payload)
                sign()
            }
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.ERR_SIGNATURE_INVALID, "审批签名失败", e)
        }
        if (signatureBytes.isEmpty()) {
            throw AbelTunnelException(AbelTunnelErrors.ERR_SIGNATURE_INVALID, "审批签名为空")
        }
        val publicKey = resolved.publicKey
        val publicBytes = publicKey.encoded
            ?: throw AbelTunnelException(AbelTunnelErrors.ERR_SIGNATURE_INVALID, "审批公钥格式不可用")
        return SignedApprovalTicket(
            signatureDerBase64 = Base64.getEncoder().encodeToString(signatureBytes),
            pubkeySpkiBase64 = Base64.getEncoder().encodeToString(publicBytes),
            isStrongBoxBacked = resolved.strongBoxBacked,
        )
    }

    private fun resolveSigningKey(): ResolvedSigningKey {
        if (preferStrongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                return loadOrCreateKey(strongBoxAlias(), installStrongBox = true)
            } catch (_: StrongBoxUnavailableException) {
                // Explicitly fall through to TEE/Keystore and report non-StrongBox below.
            } catch (_: Exception) {
                // Hardware-backed StrongBox may be unavailable on emulators/OEM devices.
            }
        }
        return loadOrCreateKey(teeAlias(), installStrongBox = false)
    }

    private fun loadOrCreateKey(alias: String, installStrongBox: Boolean): ResolvedSigningKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
        val existingKey = keyStore.getKey(alias, null) as? PrivateKey
        val existingPublic = keyStore.getCertificate(alias)?.publicKey
        if (existingKey != null && existingPublic != null) {
            return ResolvedSigningKey(existingKey, existingPublic, installStrongBox)
        }
        if (existingKey != null || existingPublic != null) {
            keyStore.deleteEntry(alias)
        }
        if (installStrongBox && Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            throw IllegalStateException("StrongBox requires API 28")
        }
        val generator = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC,
            ANDROID_KEYSTORE_PROVIDER,
        )
        val specBuilder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(false)
        if (installStrongBox) {
            specBuilder.setIsStrongBoxBacked(true)
        }
        generator.initialize(specBuilder.build())
        val keyPair = generator.generateKeyPair()
        return ResolvedSigningKey(keyPair.private, keyPair.public, installStrongBox)
    }

    private fun strongBoxAlias(): String = "$keyAlias.strongbox"
    private fun teeAlias(): String = "$keyAlias.tee"

    private companion object {
        const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
    }
}