package org.mobileagent.v2.app

import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.security.keystore.KeyProperties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.kernel.EcdsaP256TokenSigner
import org.mobileagent.v2.kernel.EcdsaP256TokenVerifier

class L2DualModeAuthTest {
    @Test
    fun authenticationTypeMapsToExpectedL2AuthMethod() {
        assertEquals(
            L2AuthMethod.BIOMETRIC,
            L2AuthMethod.fromAuthenticationType(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC),
        )
        assertEquals("auth=BIOMETRIC", L2AuthMethod.BIOMETRIC.auditTag())

        assertEquals(
            L2AuthMethod.DEVICE_CREDENTIAL,
            L2AuthMethod.fromAuthenticationType(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL),
        )
        assertEquals("auth=DEVICE_CREDENTIAL", L2AuthMethod.DEVICE_CREDENTIAL.auditTag())

        assertEquals(L2AuthMethod.UNKNOWN, L2AuthMethod.fromAuthenticationType(-1))
        assertEquals(L2AuthMethod.UNKNOWN, L2AuthMethod.fromAuthenticationType(0))
        assertEquals(L2AuthMethod.UNKNOWN, L2AuthMethod.fromAuthenticationType(999))
        assertEquals(L2AuthMethod.UNKNOWN, L2AuthMethod.fromAuthenticationType(-42))
        assertEquals("auth=UNKNOWN", L2AuthMethod.UNKNOWN.auditTag())
    }

    @Test
    fun keyRotationPolicyEnforcesNewAliasDualModeAuthAndZeroTimeout() {
        val policy = L2KeyGenPolicy()

        assertEquals("mars_v2_l2_p256_bio_or_cred", AndroidBiometricTokenSigner.DEFAULT_KEY_ALIAS)
        assertEquals("org.mobileagent.v2.app.l2.p256", AndroidBiometricTokenSigner.LEGACY_KEY_ALIAS)
        assertNotEquals(AndroidBiometricTokenSigner.LEGACY_KEY_ALIAS, AndroidBiometricTokenSigner.DEFAULT_KEY_ALIAS)

        assertEquals("mars_v2_l2_p256_bio_or_cred.strongbox", policy.strongBoxAlias)
        assertEquals("mars_v2_l2_p256_bio_or_cred.tee", policy.teeAlias)
        assertTrue(policy.strongBoxOnly)
        assertTrue(policy.isAllowedHardwareSecurityLevel(KeyProperties.SECURITY_LEVEL_STRONGBOX))
        assertFalse(policy.isAllowedHardwareSecurityLevel(KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT))
        assertTrue(policy.legacyReadOnlyAliases.contains("mars_v2_l2_p256_bio_or_cred.tee"))
        assertTrue(policy.legacyReadOnlyAliases.contains("org.mobileagent.v2.app.l2.p256.strongbox"))
        assertTrue(policy.legacyReadOnlyAliases.contains("org.mobileagent.v2.app.l2.p256.tee"))

        val rotatedPolicy = L2KeyGenPolicy(keyGeneration = 2)
        assertEquals("mars_v2_l2_p256_bio_or_cred.r2.strongbox", rotatedPolicy.strongBoxAlias)
        assertTrue(rotatedPolicy.legacyReadOnlyAliases.contains("mars_v2_l2_p256_bio_or_cred.strongbox"))
        assertTrue(rotatedPolicy.legacyReadOnlyAliases.contains("mars_v2_l2_p256_bio_or_cred.r1.strongbox"))
        assertTrue(rotatedPolicy.legacyReadOnlyAliases.contains("mars_v2_l2_p256_bio_or_cred.tee"))

        assertEquals("secp256r1", policy.curveName)
        assertEquals(256, policy.keySizeBits)
        assertEquals(KeyProperties.DIGEST_SHA256, policy.digest)
        assertTrue(policy.userAuthenticationRequired)
        assertEquals(0, policy.authenticationValidityTimeoutSeconds)
        assertEquals(
            KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
            policy.allowedUserAuthTypes,
        )

        // KeyInfo reports -1 for timeout=0 auth-per-use keys on Android.
        assertTrue(
            policy.matchesKeyInfo(
                userAuthenticationRequired = true,
                userAuthenticationValidityDurationSeconds = -1,
                userAuthenticationType = KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
                userAuthenticationValidWhileOnBody = false,
                userAuthenticationRequirementEnforcedBySecureHardware = true,
                keySize = 256,
                digests = setOf(KeyProperties.DIGEST_SHA256),
            ),
        )
        assertTrue(
            policy.matchesKeyInfo(
                userAuthenticationRequired = true,
                userAuthenticationValidityDurationSeconds = 0,
                userAuthenticationType = KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
                userAuthenticationValidWhileOnBody = false,
                userAuthenticationRequirementEnforcedBySecureHardware = true,
                keySize = 256,
                digests = setOf(KeyProperties.DIGEST_SHA256),
            ),
        )

        // Biometric-only legacy auth type must not pass the rotated dual-mode KeyInfo check.
        assertFalse(
            policy.matchesKeyInfo(
                userAuthenticationRequired = true,
                userAuthenticationValidityDurationSeconds = -1,
                userAuthenticationType = KeyProperties.AUTH_BIOMETRIC_STRONG,
                userAuthenticationValidWhileOnBody = false,
                userAuthenticationRequirementEnforcedBySecureHardware = true,
                keySize = 256,
                digests = setOf(KeyProperties.DIGEST_SHA256),
            ),
        )
        // Positive timeout must be rejected (must remain per-use timeout=0).
        assertFalse(
            policy.matchesKeyInfo(
                userAuthenticationRequired = true,
                userAuthenticationValidityDurationSeconds = 30,
                userAuthenticationType = KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
                userAuthenticationValidWhileOnBody = false,
                userAuthenticationRequirementEnforcedBySecureHardware = true,
                keySize = 256,
                digests = setOf(KeyProperties.DIGEST_SHA256),
            ),
        )
        // Dropping auth requirement or secure hardware enforcement must be rejected.
        assertFalse(
            policy.matchesKeyInfo(
                userAuthenticationRequired = false,
                userAuthenticationValidityDurationSeconds = -1,
                userAuthenticationType = KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
                userAuthenticationValidWhileOnBody = false,
                userAuthenticationRequirementEnforcedBySecureHardware = true,
                keySize = 256,
                digests = setOf(KeyProperties.DIGEST_SHA256),
            ),
        )
        assertFalse(
            policy.matchesKeyInfo(
                userAuthenticationRequired = true,
                userAuthenticationValidityDurationSeconds = -1,
                userAuthenticationType = KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
                userAuthenticationValidWhileOnBody = false,
                userAuthenticationRequirementEnforcedBySecureHardware = false,
                keySize = 256,
                digests = setOf(KeyProperties.DIGEST_SHA256),
            ),
        )
        assertFalse(
            policy.matchesKeyInfo(
                userAuthenticationRequired = true,
                userAuthenticationValidityDurationSeconds = -1,
                userAuthenticationType = KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
                userAuthenticationValidWhileOnBody = true,
                userAuthenticationRequirementEnforcedBySecureHardware = true,
                keySize = 256,
                digests = setOf(KeyProperties.DIGEST_SHA256),
            ),
        )
    }

    @Test
    fun promptPolicyConfiguresDualModeAuthenticatorsWithoutNegativeButton() {
        assertEquals(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL,
            L2PromptPolicy.ALLOWED_AUTHENTICATORS,
        )
        assertTrue(L2PromptPolicy.CONFIRMATION_REQUIRED)
        assertFalse(L2PromptPolicy.NEGATIVE_BUTTON_ALLOWED)

        assertNull(L2PromptPolicy.unavailableReason(BiometricManager.BIOMETRIC_SUCCESS))
        assertEquals(
            L2SigningFailureClassifier.CODE_DEVICE_CREDENTIAL_NOT_SET,
            L2PromptPolicy.unavailableReason(BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED),
        )
        assertEquals(
            L2SigningFailureClassifier.CODE_BIOMETRIC_HW_UNAVAILABLE,
            L2PromptPolicy.unavailableReason(BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE),
        )
        assertEquals(
            L2SigningFailureClassifier.CODE_DEVICE_CREDENTIAL_NOT_SET,
            L2PromptPolicy.authErrorReason(BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL),
        )
        assertEquals(
            L2SigningFailureClassifier.CODE_USER_CANCELED,
            L2PromptPolicy.authErrorReason(BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED),
        )
        assertEquals(
            L2SigningFailureClassifier.CODE_AUTH_LOCKOUT,
            L2PromptPolicy.authErrorReason(BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT),
        )
    }

    @Test
    fun compositeVerifierSupportsActiveAndLegacyReadOnlyPublicKeys() {
        val activeKeys = EcdsaP256TokenVerifier.generateKeyPair()
        val legacyKeys = EcdsaP256TokenVerifier.generateKeyPair()
        val unrelatedKeys = EcdsaP256TokenVerifier.generateKeyPair()

        val activeToken = DurableActionLedger.signCanonical(
            EcdsaP256TokenSigner(activeKeys.private),
            "session-1", "action-1", "fp-1", "hash-1", 10_000L,
        )
        val legacyToken = DurableActionLedger.signCanonical(
            EcdsaP256TokenSigner(legacyKeys.private),
            "session-0", "action-0", "fp-0", "hash-0", 9_000L,
        )
        val unrelatedToken = DurableActionLedger.signCanonical(
            EcdsaP256TokenSigner(unrelatedKeys.private),
            "session-x", "action-x", "fp-x", "hash-x", 8_000L,
        )

        val activeOnly = EcdsaP256TokenVerifier(activeKeys.public)
        val historical = CompositeTokenSignatureVerifier(
            listOf(activeOnly, EcdsaP256TokenVerifier(legacyKeys.public)),
        )

        assertTrue(activeOnly.verify(activeToken.payload, activeToken.signature))
        assertFalse(activeOnly.verify(legacyToken.payload, legacyToken.signature))

        assertTrue(historical.verify(activeToken.payload, activeToken.signature))
        assertTrue(historical.verify(legacyToken.payload, legacyToken.signature))
        assertFalse(historical.verify(unrelatedToken.payload, unrelatedToken.signature))
    }

    @Test
    fun failureClassifierSanitizesErrorsWithoutLeakingCredentials() {
        assertEquals(
            L2SigningFailureClassifier.CODE_KEY_INVALIDATED,
            L2SigningFailureClassifier.sanitize(InvalidatedL2SigningKey(RuntimeException("pin=999999"))),
        )
        assertEquals(
            L2SigningFailureClassifier.CODE_DEVICE_CREDENTIAL_NOT_SET,
            L2SigningFailureClassifier.sanitize(MissingDeviceCredentialException(IllegalStateException("secret=abc"))),
        )
        assertEquals(
            L2SigningFailureClassifier.CODE_DEVICE_CREDENTIAL_NOT_SET,
            L2SigningFailureClassifier.sanitize(
                IllegalStateException("Secure lock screen must be enabled to create keys requiring user authentication"),
            ),
        )
        val generic = L2SigningFailureClassifier.sanitize(RuntimeException("user_pin_123456"))
        assertEquals(L2SigningFailureClassifier.CODE_SIGNING_UNAVAILABLE, generic)
        assertFalse(generic.contains("123456"))
        assertFalse(L2SigningFailureClassifier.userFacingMessage(generic).contains("123456"))

        val strongBox = L2SigningFailureClassifier.sanitize(StrongBoxRequiredException(RuntimeException("secret=999")))
        assertEquals(L2SigningFailureClassifier.CODE_STRONGBOX_UNAVAILABLE, strongBox)
        assertFalse(L2SigningFailureClassifier.userFacingMessage(strongBox).contains("999"))
    }
}
