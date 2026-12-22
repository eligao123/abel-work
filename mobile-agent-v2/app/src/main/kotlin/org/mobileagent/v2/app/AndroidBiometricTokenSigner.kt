package org.mobileagent.v2.app

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.security.keystore.UserNotAuthenticatedException
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.InvalidAlgorithmParameterException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.ProviderException
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.kernel.EcdsaP256TokenVerifier
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.SignedActionToken
import org.mobileagent.v2.spi.TokenSignatureVerifier
import org.mobileagent.v2.app.tool.approval.HighRiskApprovalBinding

class InvalidatedL2SigningKey(cause: Throwable) :
    IllegalStateException("硬件签名密钥已因生物识别或锁屏凭据变更失效", cause)

class MissingDeviceCredentialException(cause: Throwable? = null) :
    IllegalStateException("设备未设置锁屏凭据（PIN/图案/密码），无法生成或使用 L2 硬件签名密钥", cause)

class StrongBoxRequiredException(cause: Throwable? = null) :
    IllegalStateException("L2 硬件签发仅允许 StrongBox 密钥，当前设备不支持或暂不可用", cause)

enum class L2AuthMethod {
    BIOMETRIC,
    DEVICE_CREDENTIAL,
    UNKNOWN;

    fun auditTag(): String = "auth=$name"

    companion object {
        @SuppressLint("InlinedApi")
        fun fromAuthenticationType(authenticationType: Int): L2AuthMethod = when (authenticationType) {
            BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC -> BIOMETRIC
            BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL -> DEVICE_CREDENTIAL
            else -> UNKNOWN
        }
    }
}

data class L2ApprovalResult(
    val token: SignedActionToken?,
    val authMethod: L2AuthMethod = L2AuthMethod.UNKNOWN,
    val failureReason: String? = null,
) {
    companion object {
        fun approved(token: SignedActionToken, authMethod: L2AuthMethod): L2ApprovalResult =
            L2ApprovalResult(token = token, authMethod = authMethod)

        fun refused(failureReason: String? = null): L2ApprovalResult =
            L2ApprovalResult(token = null, authMethod = L2AuthMethod.UNKNOWN, failureReason = failureReason)
    }
}

internal data class L2KeyGenPolicy(
    val baseAlias: String = DEFAULT_KEY_ALIAS,
    val legacyBaseAliases: List<String> = listOf(LEGACY_KEY_ALIAS),
    val keyGeneration: Int = 0,
    val curveName: String = "secp256r1",
    val keySizeBits: Int = 256,
    val digest: String = KeyProperties.DIGEST_SHA256,
    val userAuthenticationRequired: Boolean = true,
    val authenticationValidityTimeoutSeconds: Int = 0,
    val allowedUserAuthTypes: Int = REQUIRED_USER_AUTH_TYPES,
    val invalidatedByBiometricEnrollment: Boolean = true,
    val strongBoxOnly: Boolean = true,
) {
    init {
        require(keyGeneration >= 0) { "keyGeneration must be non-negative" }
    }

    val strongBoxAlias: String get() = aliasForGeneration(keyGeneration)
    val teeAlias: String get() = "$baseAlias.tee"
    val legacyReadOnlyAliases: List<String>
        get() = buildList {
            for (gen in 0 until keyGeneration) {
                add(aliasForGeneration(gen))
            }
            add(teeAlias)
            legacyBaseAliases.forEach { legacy ->
                add("$legacy.strongbox")
                add("$legacy.tee")
                add(legacy)
            }
        }.distinct()

    fun aliasForGeneration(generation: Int): String =
        if (generation == 0) "$baseAlias.strongbox" else "$baseAlias.r$generation.strongbox"

    @SuppressLint("InlinedApi")
    fun isAllowedHardwareSecurityLevel(securityLevel: Int): Boolean =
        securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX

    fun matchesKeyInfo(
        userAuthenticationRequired: Boolean,
        userAuthenticationValidityDurationSeconds: Int,
        userAuthenticationType: Int,
        userAuthenticationValidWhileOnBody: Boolean,
        userAuthenticationRequirementEnforcedBySecureHardware: Boolean,
        keySize: Int,
        digests: Set<String>,
    ): Boolean =
        userAuthenticationRequired &&
            userAuthenticationValidityDurationSeconds <= 0 &&
            userAuthenticationType == allowedUserAuthTypes &&
            !userAuthenticationValidWhileOnBody &&
            userAuthenticationRequirementEnforcedBySecureHardware &&
            keySize == keySizeBits &&
            digests == setOf(digest)

    companion object {
        const val DEFAULT_KEY_ALIAS = "mars_v2_l2_p256_bio_or_cred"
        const val LEGACY_KEY_ALIAS = "org.mobileagent.v2.app.l2.p256"
        @SuppressLint("InlinedApi")
        const val REQUIRED_USER_AUTH_TYPES =
            KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL
    }
}

@SuppressLint("InlinedApi")
internal object L2PromptPolicy {
    const val ALLOWED_AUTHENTICATORS: Int =
        BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
    const val CONFIRMATION_REQUIRED: Boolean = true
    const val NEGATIVE_BUTTON_ALLOWED: Boolean = false

    fun unavailableReason(canAuthenticateResult: Int): String? = when (canAuthenticateResult) {
        BiometricManager.BIOMETRIC_SUCCESS -> null
        BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> L2SigningFailureClassifier.CODE_DEVICE_CREDENTIAL_NOT_SET
        BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE,
        BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> L2SigningFailureClassifier.CODE_BIOMETRIC_HW_UNAVAILABLE
        BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED -> L2SigningFailureClassifier.CODE_SECURITY_UPDATE_REQUIRED
        else -> L2SigningFailureClassifier.CODE_SIGNING_UNAVAILABLE
    }

    fun authErrorReason(errorCode: Int): String = when (errorCode) {
        BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL -> L2SigningFailureClassifier.CODE_DEVICE_CREDENTIAL_NOT_SET
        BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS -> L2SigningFailureClassifier.CODE_NO_BIOMETRICS_ENROLLED
        BiometricPrompt.BIOMETRIC_ERROR_CANCELED,
        BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED -> L2SigningFailureClassifier.CODE_USER_CANCELED
        BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT,
        BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT_PERMANENT -> L2SigningFailureClassifier.CODE_AUTH_LOCKOUT
        BiometricPrompt.BIOMETRIC_ERROR_TIMEOUT -> L2SigningFailureClassifier.CODE_AUTH_TIMEOUT
        BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT,
        BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE -> L2SigningFailureClassifier.CODE_BIOMETRIC_HW_UNAVAILABLE
        else -> "AUTH_ERROR_$errorCode"
    }
}

internal object L2SigningFailureClassifier {
    const val CODE_KEY_INVALIDATED = "KEY_PERMANENTLY_INVALIDATED"
    const val CODE_DEVICE_CREDENTIAL_NOT_SET = "DEVICE_CREDENTIAL_NOT_SET"
    const val CODE_NO_BIOMETRICS_ENROLLED = "NO_BIOMETRICS_ENROLLED"
    const val CODE_USER_NOT_AUTHENTICATED = "USER_NOT_AUTHENTICATED"
    const val CODE_USER_CANCELED = "USER_CANCELED"
    const val CODE_AUTH_LOCKOUT = "AUTH_LOCKOUT"
    const val CODE_AUTH_TIMEOUT = "AUTH_TIMEOUT"
    const val CODE_BIOMETRIC_HW_UNAVAILABLE = "BIOMETRIC_HW_UNAVAILABLE"
    const val CODE_SECURITY_UPDATE_REQUIRED = "SECURITY_UPDATE_REQUIRED"
    const val CODE_STRONGBOX_UNAVAILABLE = "STRONGBOX_UNAVAILABLE"
    const val CODE_SIGNING_UNAVAILABLE = "L2_SIGNING_UNAVAILABLE"

    fun isKeyPermanentlyInvalidated(error: Throwable): Boolean =
        causeChain(error).any {
            it is InvalidatedL2SigningKey ||
                it is KeyPermanentlyInvalidatedException ||
                it::class.java.name == "android.security.keystore.KeyPermanentlyInvalidatedException"
        }

    fun isDeviceCredentialMissing(error: Throwable): Boolean =
        causeChain(error).any { cause ->
            cause is MissingDeviceCredentialException ||
                (cause is IllegalStateException && cause.message?.contains("lock screen", ignoreCase = true) == true)
        }

    fun isUserNotAuthenticated(error: Throwable): Boolean =
        causeChain(error).any {
            it is UserNotAuthenticatedException ||
                it::class.java.name == "android.security.keystore.UserNotAuthenticatedException"
        }

    fun isStrongBoxUnavailable(error: Throwable): Boolean =
        causeChain(error).any {
            it is StrongBoxRequiredException ||
                it is StrongBoxUnavailableException ||
                it::class.java.name == "android.security.keystore.StrongBoxUnavailableException"
        }

    fun sanitize(error: Throwable): String = when {
        isKeyPermanentlyInvalidated(error) -> CODE_KEY_INVALIDATED
        isDeviceCredentialMissing(error) -> CODE_DEVICE_CREDENTIAL_NOT_SET
        isStrongBoxUnavailable(error) -> CODE_STRONGBOX_UNAVAILABLE
        isUserNotAuthenticated(error) -> CODE_USER_NOT_AUTHENTICATED
        else -> CODE_SIGNING_UNAVAILABLE
    }

    fun userFacingMessage(code: String): String = when (code) {
        CODE_KEY_INVALIDATED -> "硬件签名密钥已因生物识别或锁屏凭据变更失效，请在设置中轮换 L2 密钥"
        CODE_DEVICE_CREDENTIAL_NOT_SET -> "设备未设置锁屏凭据（PIN/图案/密码），请先在系统设置中开启锁屏保护"
        CODE_STRONGBOX_UNAVAILABLE -> "StrongBox 硬件安全模块不可用，已拒绝降级到 TEE 签发 L2 令牌"
        CODE_USER_NOT_AUTHENTICATED -> "未完成本机认证，已拒绝签发"
        CODE_AUTH_LOCKOUT -> "认证失败次数过多，请稍后重试"
        CODE_BIOMETRIC_HW_UNAVAILABLE -> "认证硬件暂不可用，请稍后重试"
        CODE_SECURITY_UPDATE_REQUIRED -> "需要完成系统安全更新后才能使用认证"
        else -> "硬件签名不可用，请检查 StrongBox 与系统锁屏凭据设置"
    }

    private fun causeChain(error: Throwable): Sequence<Throwable> =
        generateSequence(error) { it.cause }
}

internal class CompositeTokenSignatureVerifier(
    private val verifiers: List<TokenSignatureVerifier>,
) : TokenSignatureVerifier {
    override fun verify(payload: ByteArray, signature: ByteArray): Boolean =
        verifiers.any { verifier -> runCatching { verifier.verify(payload, signature) }.getOrDefault(false) }
}

/** A fresh, per-use hardware-authenticated Android Keystore operation is required for each signed proposal. */
class AndroidBiometricTokenSigner(
    context: Context,
    alias: String = DEFAULT_KEY_ALIAS,
    legacyAliases: List<String> = listOf(LEGACY_KEY_ALIAS),
    keyGeneration: Int = currentGeneration(context),
) {
    private val keyguardManager = context.getSystemService(KeyguardManager::class.java)
    private val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
    private val policy = L2KeyGenPolicy(
        baseAlias = alias,
        legacyBaseAliases = legacyAliases,
        keyGeneration = keyGeneration,
    )
    private val keyAlias: String
    val attestationTier: String
    val publicKey: PublicKey
    val legacyPublicKeys: List<PublicKey>

    init {
        requireDeviceSecure()
        // L2 signing strictly requires a StrongBox-backed key. Existing TEE and older keys
        // remain readable solely as historical public keys for audit verification.
        val strongBoxAlias = policy.strongBoxAlias
        synchronized(generationLock) {
            if (!keyStore.containsAlias(strongBoxAlias)) {
                try {
                    generateKey(strongBoxAlias, strongBox = true)
                } catch (error: ProviderException) {
                    deleteAlias(strongBoxAlias)
                    if (L2SigningFailureClassifier.isStrongBoxUnavailable(error)) {
                        throw StrongBoxRequiredException(error)
                    }
                    if (L2SigningFailureClassifier.isDeviceCredentialMissing(error)) {
                        throw MissingDeviceCredentialException(error)
                    }
                    throw error
                }
            }
            keyAlias = strongBoxAlias
        }
        val key = privateKey()
        val info = KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).getKeySpec(key, KeyInfo::class.java)
        // KeyInfo reports -1 for the auth-per-use form produced by timeout=0.
        @Suppress("DEPRECATION")
        val authType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            info.userAuthenticationType
        } else {
            policy.allowedUserAuthTypes
        }
        @Suppress("DEPRECATION")
        check(
            policy.matchesKeyInfo(
                userAuthenticationRequired = info.isUserAuthenticationRequired,
                userAuthenticationValidityDurationSeconds = info.userAuthenticationValidityDurationSeconds,
                userAuthenticationType = authType,
                userAuthenticationValidWhileOnBody = info.isUserAuthenticationValidWhileOnBody,
                userAuthenticationRequirementEnforcedBySecureHardware = info.isUserAuthenticationRequirementEnforcedBySecureHardware,
                keySize = info.keySize,
                digests = info.digests.toSet(),
            ),
        ) {
            "L2 key does not enforce per-use strong biometric or device credential authentication in hardware"
        }
        val publicEc = keyStore.getCertificate(keyAlias).publicKey as ECPublicKey
        val p256 = p256Params()
        check(isP256(publicEc, p256)) { "invalid L2 key curve" }
        publicKey = publicEc
        attestationTier = verifyStrongBoxTier(info)
        legacyPublicKeys = loadLegacyPublicKeys(p256)
    }

    val verifier: EcdsaP256TokenVerifier get() = EcdsaP256TokenVerifier(publicKey)

    /** Read-only verifier supporting both the rotated active key and legacy aliases for historical audit verification. */
    val historicalVerifier: TokenSignatureVerifier
        get() = CompositeTokenSignatureVerifier(
            listOf(verifier) + legacyPublicKeys.map(::EcdsaP256TokenVerifier),
        )

    fun requireAvailable() {
        // initSign requests a fresh Keystore operation and detects enrollment or lock-screen
        // changes even when the alias and public certificate are still accessible.
        newCryptoObject()
    }

    internal fun newCryptoObject(): BiometricPrompt.CryptoObject {
        requireDeviceSecure()
        return try {
            BiometricPrompt.CryptoObject(Signature.getInstance("SHA256withECDSA").apply { initSign(privateKey()) })
        } catch (error: GeneralSecurityException) {
            if (L2SigningFailureClassifier.isKeyPermanentlyInvalidated(error)) {
                throw InvalidatedL2SigningKey(error)
            }
            if (L2SigningFailureClassifier.isDeviceCredentialMissing(error)) {
                throw MissingDeviceCredentialException(error)
            }
            throw error
        } catch (error: IllegalStateException) {
            if (L2SigningFailureClassifier.isDeviceCredentialMissing(error)) {
                throw MissingDeviceCredentialException(error)
            }
            throw error
        }
    }

    internal fun signAuthenticated(
        result: BiometricPrompt.AuthenticationResult,
        expected: BiometricPrompt.CryptoObject,
        proposal: ActionProposal,
        actionSpecHash: String,
    ): L2ApprovalResult {
        val signature = checkNotNull(result.cryptoObject?.signature)
        check(signature === expected.signature) { "L2 authentication returned an unexpected CryptoObject" }
        val authMethod = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            L2AuthMethod.fromAuthenticationType(result.authenticationType)
        } else {
            L2AuthMethod.BIOMETRIC
        }
        val payload = DurableActionLedger.canonicalPayload(
            proposal.sessionId, proposal.actionId, checkNotNull(proposal.expectedSurfaceFingerprint),
            actionSpecHash, proposal.monotonicDeadlineNanos,
        )
        return try {
            signature.update(payload)
            L2ApprovalResult.approved(SignedActionToken(payload, signature.sign()), authMethod)
        } catch (error: GeneralSecurityException) {
            if (L2SigningFailureClassifier.isKeyPermanentlyInvalidated(error)) {
                throw InvalidatedL2SigningKey(error)
            }
            throw error
        }
    }

    internal fun signHighRiskAuthenticated(
        result: BiometricPrompt.AuthenticationResult,
        expected: BiometricPrompt.CryptoObject,
        binding: HighRiskApprovalBinding,
    ): SignedActionToken {
        require(attestationTier == "STRONGBOX") { "high-risk approval requires StrongBox attestation" }
        require(binding.isValid()) { "invalid high-risk approval binding" }
        val signature = checkNotNull(result.cryptoObject?.signature)
        check(signature === expected.signature) { "L2 authentication returned an unexpected CryptoObject" }
        val payload = binding.canonicalPayload()
        return try {
            signature.update(payload)
            SignedActionToken(payload, signature.sign())
        } catch (error: GeneralSecurityException) {
            if (L2SigningFailureClassifier.isKeyPermanentlyInvalidated(error)) {
                throw InvalidatedL2SigningKey(error)
            }
            throw error
        }
    }

    private fun requireDeviceSecure() {
        val manager = keyguardManager
        if (manager != null && !manager.isDeviceSecure) {
            throw MissingDeviceCredentialException()
        }
    }

    private fun loadLegacyPublicKeys(p256: ECParameterSpec): List<PublicKey> =
        policy.legacyReadOnlyAliases
            .asSequence()
            .filter { it != keyAlias }
            .mapNotNull { legacyAlias ->
                runCatching {
                    if (!keyStore.containsAlias(legacyAlias)) return@runCatching null
                    val candidate = keyStore.getCertificate(legacyAlias)?.publicKey as? ECPublicKey
                    candidate?.takeIf { isP256(it, p256) }
                }.getOrNull()
            }
            .toList()

    private fun privateKey() = checkNotNull(keyStore.getKey(keyAlias, null) as? PrivateKey)

    private fun deleteAlias(alias: String) {
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
    }

    private fun generateKey(name: String, strongBox: Boolean) {
        val builder = KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec(policy.curveName))
            .setDigests(policy.digest)
            .setUserAuthenticationRequired(policy.userAuthenticationRequired)
            .setInvalidatedByBiometricEnrollment(policy.invalidatedByBiometricEnrollment)
            .setIsStrongBoxBacked(strongBox)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setUserAuthenticationParameters(
                policy.authenticationValidityTimeoutSeconds,
                policy.allowedUserAuthTypes,
            )
        } else {
            @Suppress("DEPRECATION")
            builder.setUserAuthenticationValidityDurationSeconds(-1)
        }
        val spec = builder.build()
        try {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).apply {
                initialize(spec)
                generateKeyPair()
            }
        } catch (error: InvalidAlgorithmParameterException) {
            if (L2SigningFailureClassifier.isDeviceCredentialMissing(error) || keyguardManager?.isDeviceSecure == false) {
                throw MissingDeviceCredentialException(error)
            }
            throw error
        } catch (error: IllegalStateException) {
            if (L2SigningFailureClassifier.isDeviceCredentialMissing(error) || keyguardManager?.isDeviceSecure == false) {
                throw MissingDeviceCredentialException(error)
            }
            throw error
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyStrongBoxTier(info: KeyInfo): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!policy.isAllowedHardwareSecurityLevel(info.securityLevel)) {
                throw StrongBoxRequiredException()
            }
        } else {
            if (!info.isInsideSecureHardware || keyAlias != policy.strongBoxAlias) {
                throw StrongBoxRequiredException()
            }
        }
        return "STRONGBOX"
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = L2KeyGenPolicy.DEFAULT_KEY_ALIAS
        const val LEGACY_KEY_ALIAS = L2KeyGenPolicy.LEGACY_KEY_ALIAS
        private const val PROVIDER = "AndroidKeyStore"
        private const val META_PREFS = "v2_l2_signing_meta"
        private const val KEY_GENERATION = "strongbox_key_generation"
        private val generationLock = Any()

        internal fun currentGeneration(context: Context): Int =
            context.applicationContext
                .getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_GENERATION, 0)
                .coerceAtLeast(0)

        /**
         * Advances the active StrongBox key generation so an invalidated key can be replaced
         * without deleting prior certificates needed by [historicalVerifier].
         */
        fun rotateStrongBoxKey(context: Context): AndroidBiometricTokenSigner = synchronized(generationLock) {
            val prefs = context.applicationContext.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
            val nextGeneration = prefs.getInt(KEY_GENERATION, 0).coerceAtLeast(0) + 1
            val created = AndroidBiometricTokenSigner(context.applicationContext, keyGeneration = nextGeneration)
            prefs.edit().putInt(KEY_GENERATION, nextGeneration).apply()
            created
        }

        private fun p256Params(): ECParameterSpec =
            AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
                .getParameterSpec(ECParameterSpec::class.java)

        private fun isP256(publicEc: ECPublicKey, p256: ECParameterSpec): Boolean =
            publicEc.params.curve == p256.curve &&
                publicEc.params.generator == p256.generator &&
                publicEc.params.order == p256.order &&
                publicEc.params.cofactor == p256.cofactor
    }
}
