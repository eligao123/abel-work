package org.mobileagent.v2.app.remote.tunnel

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

private const val APPROVAL_TEST_NOW = 1_800_000_000_000L
private const val APPROVAL_TEST_EXPIRES = APPROVAL_TEST_NOW + 120_000L
private val APPROVAL_TEST_HOST = "c".repeat(64)
private const val APPROVAL_TEST_INTENT = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
private const val APPROVAL_TEST_REV = "0123456789abcdef0123456789abcdef01234567"
private const val APPROVAL_TEST_NONCE = "nonce-7f3c9a2b4d6e8f10"

private fun approvalPending(
    approvalId: String = "appr-001",
    summary: String = "创建一份周报草稿",
    toolName: String = "files.write",
    scope: String = "local_only",
    nonce: String = APPROVAL_TEST_NONCE,
    expiresAtMs: Long = APPROVAL_TEST_EXPIRES,
    ledgerSeqId: Long = 42L,
) = HostApprovalPendingEvent(
    approvalId = approvalId,
    sessionId = "session-001",
    backendKind = "local_agent",
    toolName = toolName,
    summary = summary,
    intentHash = APPROVAL_TEST_INTENT,
    workspaceBaseRev = APPROVAL_TEST_REV,
    dataEgressScope = scope,
    nonce = nonce,
    expiresAtMs = expiresAtMs,
    ledgerSeqId = ledgerSeqId,
)

private fun ecKeyPair(): KeyPair {
    val generator = KeyPairGenerator.getInstance("EC")
    generator.initialize(ECGenParameterSpec("secp256r1"))
    return generator.generateKeyPair()
}

private fun signDerBase64(payload: ByteArray, keyPair: KeyPair): String {
    val signer = Signature.getInstance("SHA256withECDSA")
    signer.initSign(keyPair.private)
    signer.update(payload)
    return Base64.getEncoder().encodeToString(signer.sign())
}

private fun verifyDerBase64(payload: ByteArray, signatureB64: String, keyPair: KeyPair): Boolean {
    val verifier = Signature.getInstance("SHA256withECDSA")
    verifier.initVerify(keyPair.public)
    verifier.update(payload)
    return verifier.verify(Base64.getDecoder().decode(signatureB64))
}

class AbelHostApprovalProtocolTest {
    @Test
    fun `canonical approval payload is exact LF joined without trailing newline`() {
        val payload = buildCanonicalApprovalPayload(
            approvalId = "appr-001",
            intentHash = APPROVAL_TEST_INTENT,
            workspaceBaseRev = APPROVAL_TEST_REV,
            dataEgressScope = "cloud_byok",
            nonce = APPROVAL_TEST_NONCE,
            expiresAtMs = APPROVAL_TEST_EXPIRES,
            ledgerSeqId = 42L,
            decision = "approve",
        )
        val expected = listOf(
            "abel-approval-v1",
            "appr-001",
            APPROVAL_TEST_INTENT,
            APPROVAL_TEST_REV,
            "cloud_byok",
            APPROVAL_TEST_NONCE,
            APPROVAL_TEST_EXPIRES.toString(),
            "42",
            "approve",
        ).joinToString("\n")
        assertArrayEquals(expected.toByteArray(Charsets.UTF_8), payload)
        val decoded = String(payload, Charsets.UTF_8)
        assertFalse(decoded.endsWith("\n"))
        assertTrue(decoded.endsWith("\napprove"))
        assertEquals(
            payload.toList(),
            AbelApprovalSigner.buildCanonicalApprovalPayload(
                "appr-001",
                APPROVAL_TEST_INTENT,
                APPROVAL_TEST_REV,
                "cloud_byok",
                APPROVAL_TEST_NONCE,
                APPROVAL_TEST_EXPIRES,
                42L,
                "approve",
            ).toList(),
        )

        val badInputs = listOf<() -> ByteArray>(
            { buildCanonicalApprovalPayload("appr\n1", APPROVAL_TEST_INTENT, APPROVAL_TEST_REV, "local_only", APPROVAL_TEST_NONCE, APPROVAL_TEST_EXPIRES, 1L, "approve") },
            { buildCanonicalApprovalPayload("appr-1", "hash\ninjected", APPROVAL_TEST_REV, "local_only", APPROVAL_TEST_NONCE, APPROVAL_TEST_EXPIRES, 1L, "approve") },
            { buildCanonicalApprovalPayload("appr-1", APPROVAL_TEST_INTENT, "rev\r", "local_only", APPROVAL_TEST_NONCE, APPROVAL_TEST_EXPIRES, 1L, "approve") },
            { buildCanonicalApprovalPayload("appr-1", APPROVAL_TEST_INTENT, APPROVAL_TEST_REV, "local\nonly", APPROVAL_TEST_NONCE, APPROVAL_TEST_EXPIRES, 1L, "approve") },
            { buildCanonicalApprovalPayload("appr-1", APPROVAL_TEST_INTENT, APPROVAL_TEST_REV, "local_only", "nonce\nfake", APPROVAL_TEST_EXPIRES, 1L, "approve") },
            { buildCanonicalApprovalPayload("appr-1", APPROVAL_TEST_INTENT, APPROVAL_TEST_REV, "local_only", APPROVAL_TEST_NONCE, APPROVAL_TEST_EXPIRES, 1L, "approve\n") },
            { buildCanonicalApprovalPayload("", APPROVAL_TEST_INTENT, APPROVAL_TEST_REV, "local_only", APPROVAL_TEST_NONCE, APPROVAL_TEST_EXPIRES, 1L, "approve") },
            { buildCanonicalApprovalPayload("appr-1", "", APPROVAL_TEST_REV, "local_only", APPROVAL_TEST_NONCE, APPROVAL_TEST_EXPIRES, 1L, "approve") },
            { buildCanonicalApprovalPayload("appr-1", APPROVAL_TEST_INTENT, APPROVAL_TEST_REV, "local_only", "", APPROVAL_TEST_EXPIRES, 1L, "approve") },
            { buildCanonicalApprovalPayload("appr-1", APPROVAL_TEST_INTENT, APPROVAL_TEST_REV, "local_only", APPROVAL_TEST_NONCE, -1L, 1L, "approve") },
            { buildCanonicalApprovalPayload("appr-1", APPROVAL_TEST_INTENT, APPROVAL_TEST_REV, "local_only", APPROVAL_TEST_NONCE, APPROVAL_TEST_EXPIRES, -1L, "approve") },
            { buildCanonicalApprovalPayload("appr-1", APPROVAL_TEST_INTENT, APPROVAL_TEST_REV, "local_only", APPROVAL_TEST_NONCE, APPROVAL_TEST_EXPIRES, 1L, "allow") },
        )
        badInputs.forEach { call ->
            val error = assertThrows(AbelTunnelException::class.java) { call() }
            assertEquals(AbelTunnelErrors.INVALID_REQUEST, error.errorCode)
        }
    }

    @Test
    fun `jca p256 signature verifies canonical payload and detects tampering`() {
        val keyPair = ecKeyPair()
        val provider = ApprovalSignatureProvider { payload ->
            SignedApprovalTicket(
                signatureDerBase64 = signDerBase64(payload, keyPair),
                pubkeySpkiBase64 = Base64.getEncoder().encodeToString(keyPair.public.encoded),
                isStrongBoxBacked = true,
            )
        }
        val card = cardStateFromApprovalPending(APPROVAL_TEST_HOST, approvalPending(scope = "cloud_byok"))
        assertEquals(
            card,
            AbelChatHostJobCoordinator.cardStateFromApprovalPending(
                APPROVAL_TEST_HOST,
                approvalPending(scope = "cloud_byok"),
            ),
        )
        assertEquals(HostJobRiskTier.HIGH_RISK, card.riskTier)
        val request = buildSignedApprovalDecideRequest(card, "approve", APPROVAL_TEST_NOW, provider)
        assertEquals(card.proposalId, request.approvalId)
        assertEquals("approve", request.decision)
        assertEquals(APPROVAL_TEST_NONCE, request.nonce)
        assertEquals(APPROVAL_TEST_EXPIRES, request.expiresAtMs)
        assertTrue(request.isStrongBoxBacked == true)
        assertNotNull(request.pubkeySpkiB64)

        val canonical = buildCanonicalApprovalPayload(
            approvalId = card.proposalId,
            intentHash = APPROVAL_TEST_INTENT,
            workspaceBaseRev = APPROVAL_TEST_REV,
            dataEgressScope = "cloud_byok",
            nonce = APPROVAL_TEST_NONCE,
            expiresAtMs = APPROVAL_TEST_EXPIRES,
            ledgerSeqId = 42L,
            decision = "approve",
        )
        assertTrue(verifyDerBase64(canonical, request.signatureDerB64, keyPair))
        val spki = Base64.getDecoder().decode(request.pubkeySpkiB64)
        val decodedKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
        val verifier = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(decodedKey)
            update(canonical)
        }
        assertTrue(verifier.verify(Base64.getDecoder().decode(request.signatureDerB64)))

        val tamperedRev = buildCanonicalApprovalPayload(
            card.proposalId,
            APPROVAL_TEST_INTENT,
            APPROVAL_TEST_REV + "changed",
            "cloud_byok",
            APPROVAL_TEST_NONCE,
            APPROVAL_TEST_EXPIRES,
            42L,
            "approve",
        )
        assertFalse(verifyDerBase64(tamperedRev, request.signatureDerB64, keyPair))
        val tamperedIntent = buildCanonicalApprovalPayload(
            card.proposalId,
            APPROVAL_TEST_INTENT.reversed(),
            APPROVAL_TEST_REV,
            "cloud_byok",
            APPROVAL_TEST_NONCE,
            APPROVAL_TEST_EXPIRES,
            42L,
            "approve",
        )
        assertFalse(verifyDerBase64(tamperedIntent, request.signatureDerB64, keyPair))

        val denyRequest = buildSignedApprovalDecideRequest(card, "deny", APPROVAL_TEST_NOW, provider)
        assertEquals("deny", denyRequest.decision)
        val denyPayload = buildCanonicalApprovalPayload(
            card.proposalId,
            APPROVAL_TEST_INTENT,
            APPROVAL_TEST_REV,
            "cloud_byok",
            APPROVAL_TEST_NONCE,
            APPROVAL_TEST_EXPIRES,
            42L,
            "deny",
        )
        assertTrue(verifyDerBase64(denyPayload, denyRequest.signatureDerB64, keyPair))

        val expired = card.copy(expiresAtMs = APPROVAL_TEST_NOW)
        val expiredError = assertThrows(AbelTunnelException::class.java) {
            buildSignedApprovalDecideRequest(expired, "approve", APPROVAL_TEST_NOW, provider)
        }
        assertEquals(AbelTunnelErrors.ERR_APPROVAL_EXPIRED, expiredError.errorCode)
        val missingNonce = card.copy(approvalNonce = null)
        val missingError = assertThrows(AbelTunnelException::class.java) {
            buildSignedApprovalDecideRequest(missingNonce, "approve", APPROVAL_TEST_NOW, provider)
        }
        assertEquals(AbelTunnelErrors.INVALID_REQUEST, missingError.errorCode)
        val badDecision = assertThrows(AbelTunnelException::class.java) {
            buildSignedApprovalDecideRequest(card, "maybe", APPROVAL_TEST_NOW, provider)
        }
        assertEquals(AbelTunnelErrors.INVALID_REQUEST, badDecision.errorCode)
        val failingProvider = ApprovalSignatureProvider {
            throw IllegalStateException("keystore unavailable")
        }
        val signError = assertThrows(AbelTunnelException::class.java) {
            buildSignedApprovalDecideRequest(card, "approve", APPROVAL_TEST_NOW, failingProvider)
        }
        assertEquals(AbelTunnelErrors.ERR_SIGNATURE_INVALID, signError.errorCode)
        val emptyTicket = ApprovalSignatureProvider { SignedApprovalTicket(" ", "pub", false) }
        val emptyError = assertThrows(AbelTunnelException::class.java) {
            buildSignedApprovalDecideRequest(card, "approve", APPROVAL_TEST_NOW, emptyTicket)
        }
        assertEquals(AbelTunnelErrors.ERR_SIGNATURE_INVALID, emptyError.errorCode)
    }

    @Test
    fun `approval protocol json round trips and fail closed validation`() {
        val pending = approvalPending()
        val pendingParsed = HostApprovalPendingEvent.parse(pending.toJson())
        assertEquals(pending, pendingParsed)
        assertTrue(pending.toJson().contains("\"ledger_seq_id\":42"))

        val resolved = HostApprovalResolvedEvent(
            approvalId = "appr-001",
            state = "approved",
            readbackEvidenceSha256 = "b".repeat(64),
            updatedMs = APPROVAL_TEST_NOW + 5_000L,
        )
        assertEquals(resolved, HostApprovalResolvedEvent.parse(resolved.toJson()))
        val resolvedNoEvidence = resolved.copy(readbackEvidenceSha256 = null)
        assertEquals(resolvedNoEvidence, HostApprovalResolvedEvent.parse(resolvedNoEvidence.toJson()))

        val decide = HostApprovalDecideRequest(
            approvalId = "appr-001",
            decision = "deny",
            nonce = APPROVAL_TEST_NONCE,
            expiresAtMs = APPROVAL_TEST_EXPIRES,
            signatureDerB64 = "c2lnbmF0dXJl",
            pubkeySpkiB64 = "cHVia2V5",
            isStrongBoxBacked = false,
        )
        assertEquals(decide, HostApprovalDecideRequest.parse(decide.toJson()))
        val decideOptional = decide.copy(pubkeySpkiB64 = null, isStrongBoxBacked = null)
        assertEquals(decideOptional, HostApprovalDecideRequest.parse(decideOptional.toJson()))

        val response = HostApprovalDecideResponse(
            approvalId = "appr-001",
            state = "denied",
            ledgerSeqId = 43L,
            errorCode = AbelTunnelErrors.ERR_APPROVAL_REPLAY,
        )
        assertEquals(response, HostApprovalDecideResponse.parse(response.toJson()))
        val responseNoError = response.copy(errorCode = null)
        assertEquals(responseNoError, HostApprovalDecideResponse.parse(responseNoError.toJson()))

        val pendingMap = pending.toJsonObject().toMutableMap()
        for (key in pendingMap.keys.toList()) {
            val missing = pendingMap.toMutableMap().also { it.remove(key) }
            assertThrows(AbelTunnelException::class.java) {
                HostApprovalPendingEvent.parse(StrictJsonCodec.encode(missing))
            }
        }
        for (key in listOf("nonce", "intent_hash")) {
            val blank = pendingMap.toMutableMap().also { it[key] = "" }
            assertThrows(AbelTunnelException::class.java) {
                HostApprovalPendingEvent.parse(StrictJsonCodec.encode(blank))
            }
        }
        for (key in listOf("expires_at_ms", "ledger_seq_id")) {
            val negative = pendingMap.toMutableMap().also { it[key] = -1L }
            assertThrows(AbelTunnelException::class.java) {
                HostApprovalPendingEvent.parse(StrictJsonCodec.encode(negative))
            }
        }
        val resolvedMap = resolved.toJsonObject().toMutableMap()
        resolvedMap.remove("updated_ms")
        assertThrows(AbelTunnelException::class.java) {
            HostApprovalResolvedEvent.parse(StrictJsonCodec.encode(resolvedMap))
        }
        val negativeUpdated = resolved.toJsonObject().toMutableMap().also { it["updated_ms"] = -1L }
        assertThrows(AbelTunnelException::class.java) {
            HostApprovalResolvedEvent.parse(StrictJsonCodec.encode(negativeUpdated))
        }

        val decideMap = decide.toJsonObject().toMutableMap()
        for (key in listOf("approval_id", "decision", "nonce", "expires_at_ms", "signature_der_b64")) {
            val missing = decideMap.toMutableMap().also { it.remove(key) }
            assertThrows(AbelTunnelException::class.java) {
                HostApprovalDecideRequest.parse(StrictJsonCodec.encode(missing))
            }
        }
        for (bad in listOf("allow", "APPROVE", "approve ")) {
            val invalid = decideMap.toMutableMap().also { it["decision"] = bad }
            assertThrows(AbelTunnelException::class.java) {
                HostApprovalDecideRequest.parse(StrictJsonCodec.encode(invalid))
            }
        }
        val emptyNonce = decideMap.toMutableMap().also { it["nonce"] = " " }
        assertThrows(AbelTunnelException::class.java) {
            HostApprovalDecideRequest.parse(StrictJsonCodec.encode(emptyNonce))
        }
        val negativeExpiry = decideMap.toMutableMap().also { it["expires_at_ms"] = -5L }
        assertThrows(AbelTunnelException::class.java) {
            HostApprovalDecideRequest.parse(StrictJsonCodec.encode(negativeExpiry))
        }
        val badBool = decide.toJsonObject().toMutableMap().also { it["is_strongbox_backed"] = "true" }
        assertThrows(AbelTunnelException::class.java) {
            HostApprovalDecideRequest.parse(StrictJsonCodec.encode(badBool))
        }
        val badResponse = response.toJsonObject().toMutableMap().also { it["ledger_seq_id"] = -1L }
        assertThrows(AbelTunnelException::class.java) {
            HostApprovalDecideResponse.parse(StrictJsonCodec.encode(badResponse))
        }
        val missingResponseState = response.toJsonObject().toMutableMap().also { it.remove("state") }
        assertThrows(AbelTunnelException::class.java) {
            HostApprovalDecideResponse.parse(StrictJsonCodec.encode(missingResponseState))
        }
    }

    @Test
    fun `card mapping redacts text and grades approval risk`() {
        val secretField = "pair_" + "token"
        val secretMarker = "abc123xyz987"
        val secretSummary = "execute with $secretField=$secretMarker before done"
        val event = approvalPending(
            summary = secretSummary,
            toolName = "tool $secretField=$secretMarker",
            scope = "cloud_byok",
        )
        val card = cardStateFromApprovalPending(APPROVAL_TEST_HOST, event)
        assertEquals("appr-001", card.proposalId)
        assertEquals(APPROVAL_TEST_HOST, card.hostNodeId)
        assertEquals(HostJobApprovalStatus.PENDING, card.status)
        assertEquals(HostJobRiskTier.HIGH_RISK, card.riskTier)
        assertTrue(card.riskReasons.any { it.contains("云端") || it.contains("外发") })
        assertFalse(card.label.contains("abc123xyz987"))
        assertFalse(card.commandDisplay.contains("abc123xyz987"))
        assertTrue(card.label.contains("[已隐藏]"))
        assertEquals("cloud_byok", card.dataEgressScope)
        assertEquals(APPROVAL_TEST_REV, card.workspaceBaseRev)
        assertEquals(APPROVAL_TEST_INTENT, card.intentHash)
        assertEquals(42L, card.ledgerSeqId)
        assertEquals("local_agent", card.backendKind)
        assertEquals(APPROVAL_TEST_NONCE, card.approvalNonce)
        assertFalse(card.toString().contains(APPROVAL_TEST_NONCE))

        val localCard = cardStateFromApprovalPending(APPROVAL_TEST_HOST, event.copy(dataEgressScope = "local_only"))
        assertEquals(HostJobRiskTier.STANDARD, localCard.riskTier)
        assertTrue(localCard.riskReasons.isEmpty())
        val unknownCard = cardStateFromApprovalPending(APPROVAL_TEST_HOST, event.copy(dataEgressScope = "something_else"))
        assertEquals(HostJobRiskTier.HIGH_RISK, unknownCard.riskTier)
        assertTrue(unknownCard.riskReasons.isNotEmpty())

        val legacyCard = HostJobApprovalCardState(
            proposalId = "proposal-1",
            hostNodeId = APPROVAL_TEST_HOST,
            label = "旧卡片",
            commandDisplay = "echo hi",
            workDirDisplay = "/tmp",
            expiresAtMs = APPROVAL_TEST_EXPIRES,
            riskTier = HostJobRiskTier.STANDARD,
            riskReasons = emptyList(),
            status = HostJobApprovalStatus.PENDING,
        )
        assertNull(legacyCard.dataEgressScope)
        assertNull(legacyCard.workspaceBaseRev)
        assertNull(legacyCard.intentHash)
        assertNull(legacyCard.ledgerSeqId)
        assertNull(legacyCard.backendKind)
        assertNull(legacyCard.approvalNonce)
        assertNull(approvalAuditSummary(legacyCard))
    }

    @Test
    fun `approval audit summary handles normal empty loading error and extreme states`() {
        val normal = HostJobApprovalCardState(
            proposalId = "appr-1",
            hostNodeId = APPROVAL_TEST_HOST,
            label = "待确认",
            commandDisplay = "files.write",
            workDirDisplay = "",
            expiresAtMs = APPROVAL_TEST_EXPIRES,
            riskTier = HostJobRiskTier.STANDARD,
            riskReasons = emptyList(),
            status = HostJobApprovalStatus.PENDING,
            dataEgressScope = "local_only",
            workspaceBaseRev = "abcdef1234567890",
            intentHash = "fedcba9876543210" + "x".repeat(40),
            ledgerSeqId = 123456789L,
            backendKind = "local_agent",
            approvalNonce = APPROVAL_TEST_NONCE,
        )
        val normalSummary = approvalAuditSummary(normal)
        assertNotNull(normalSummary)
        normalSummary!!
        assertEquals("本地私有", normalSummary.scopeBadge)
        assertEquals(MarsSemantic.SUCCESS, normalSummary.scopeSemantic)
        assertTrue(normalSummary.metadataText.contains("abcdef12"))
        assertFalse(normalSummary.metadataText.contains("abcdef1234567890"))
        assertTrue(normalSummary.metadataText.contains("fedcba987654"))
        assertFalse(normalSummary.metadataText.contains("fedcba9876543210"))
        assertTrue(normalSummary.metadataText.contains("#123456789"))

        val cloudSummary = approvalAuditSummary(normal.copy(dataEgressScope = "cloud_byok"))!!
        assertEquals("云端外发", cloudSummary.scopeBadge)
        assertEquals(MarsSemantic.WARNING, cloudSummary.scopeSemantic)

        val emptySummary = approvalAuditSummary(
            normal.copy(
                dataEgressScope = null,
                workspaceBaseRev = null,
                intentHash = null,
                ledgerSeqId = null,
                backendKind = null,
                approvalNonce = null,
            ),
        )
        assertNull(emptySummary)

        val loadingSummary = approvalAuditSummary(
            normal.copy(
                dataEgressScope = "cloud_byok",
                workspaceBaseRev = null,
                intentHash = "",
                ledgerSeqId = null,
            ),
        )!!
        assertEquals("云端外发", loadingSummary.scopeBadge)
        assertTrue(loadingSummary.metadataText.contains("—"))
        assertTrue(loadingSummary.metadataText.contains("#—"))

        val errorSummary = approvalAuditSummary(normal.copy(dataEgressScope = "unexpected_scope"))!!
        assertEquals("范围未知", errorSummary.scopeBadge)
        assertEquals(MarsSemantic.DANGER, errorSummary.scopeSemantic)

        val extreme = normal.copy(
            dataEgressScope = "local_only",
            workspaceBaseRev = "R".repeat(5000) + "\n" + "tail",
            intentHash = "I".repeat(5000) + "\r\n" + "tail",
            ledgerSeqId = Long.MAX_VALUE,
        )
        val extremeSummary = approvalAuditSummary(extreme)!!
        assertEquals("本地私有", extremeSummary.scopeBadge)
        assertFalse(extremeSummary.metadataText.contains("\n"))
        assertFalse(extremeSummary.metadataText.contains("\r"))
        assertFalse(extremeSummary.metadataText.contains("R".repeat(20)))
        assertFalse(extremeSummary.metadataText.contains("I".repeat(20)))
        assertTrue(extremeSummary.metadataText.contains("RRRRRRRR"))
        assertTrue(extremeSummary.metadataText.contains("IIIIIIIIIIII"))
        assertTrue(extremeSummary.metadataText.contains("#9223372036854775807"))
        assertTrue(extremeSummary.metadataText.length < 96)

        val expiredCard = normal.copy(status = HostJobApprovalStatus.EXPIRED, expiresAtMs = APPROVAL_TEST_NOW)
        assertNotNull(approvalAuditSummary(expiredCard))
        assertEquals(AbelChatHostJobCardCopy.EXPIRED_MESSAGE, AbelChatHostJobCardCopy.expiryHint(0L))
        assertEquals(AbelChatHostJobCardCopy.EXPIRED_MESSAGE, AbelChatHostJobCardCopy.expiryHint(-10L))
        assertTrue(AbelChatHostJobCardCopy.expiryHint(9L).contains("9"))

        val root = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app/remote/tunnel"),
            File("app/src/main/kotlin/org/mobileagent/v2/app/remote/tunnel"),
        ).first(File::isDirectory)
        val source = File(root, "AbelChatHostJobCardView.kt").readText()
        assertTrue(source.contains("minimumWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)"))
        assertTrue(source.contains("minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)"))
        assertTrue(source.contains("fontFeatureSettings = MarsType.TABULAR_NUMS"))
        assertTrue(source.contains("palette.badgeContainer"))
        assertTrue(source.contains("palette.ink("))
        assertFalse(source.contains("#" + "000000", ignoreCase = true))
        assertFalse(source.contains("#" + "FFFFFF", ignoreCase = true))
        assertFalse(source.contains("Color." + "BLACK"))
        assertFalse(source.contains("Color." + "WHITE"))
        val signerSource = File(root, "AbelApprovalSigner.kt").readText()
        assertTrue(signerSource.contains("SHA256withECDSA"))
        assertTrue(signerSource.contains("secp256r1"))
        assertTrue(signerSource.contains("setIsStrongBoxBacked(true)"))
        assertTrue(signerSource.contains("StrongBoxUnavailableException"))
        assertTrue(signerSource.contains("publicKey.encoded"))
        assertTrue(signerSource.contains("AndroidKeyStore"))
    }
}