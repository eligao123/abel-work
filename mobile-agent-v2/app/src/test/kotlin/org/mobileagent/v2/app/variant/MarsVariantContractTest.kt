package org.mobileagent.v2.app.variant

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.screen.ScreenAnalysisPreset
import org.mobileagent.v2.app.ui.timeline.TimelineCardKind

class MarsVariantContractTest {

    @Test
    fun strictCodecRoundTripsBuiltInSeedsDeterministically() {
        for (seed in MarsSeedVariants.ALL) {
            val json = MarsVariantManifestCodec.encode(seed)
            val decoded = MarsVariantManifestCodec.decodeStrict(json)
            assertEquals(seed, decoded)
            assertFalse(VariantSecretGuard.containsSecret(json))
        }
    }

    @Test
    fun strictCodecRejectsUnknownFieldsDuplicateKeysAndOverlongText() {
        val unknownFieldJson = """
            {
              "variantId": "copywriter",
              "displayBadge": "口播撰稿",
              "origin": "ad_hoc",
              "bypassSafety": true
            }
        """.trimIndent()
        val unknownErr = assertThrows(VariantSchemaException::class.java) {
            MarsVariantManifestCodec.decodeStrict(unknownFieldJson)
        }
        assertEquals("UNKNOWN_FIELD", unknownErr.code)

        val duplicateKeyJson = """
            {
              "variantId": "copywriter",
              "variantId": "other",
              "displayBadge": "口播撰稿",
              "origin": "ad_hoc"
            }
        """.trimIndent()
        val dupErr = assertThrows(VariantSchemaException::class.java) {
            MarsVariantManifestCodec.decodeStrict(duplicateKeyJson)
        }
        assertEquals("MALFORMED_JSON", dupErr.code)

        val overlongBadgeJson = """
            {
              "variantId": "copywriter",
              "displayBadge": "${"甲".repeat(30)}",
              "origin": "ad_hoc"
            }
        """.trimIndent()
        assertThrows(VariantSchemaException::class.java) {
            MarsVariantManifestCodec.decodeStrict(overlongBadgeJson)
        }

        val overlongOverlayJson = """
            {
              "variantId": "copywriter",
              "displayBadge": "口播撰稿",
              "origin": "ad_hoc",
              "promptOverlay": "${"a".repeat(1300)}"
            }
        """.trimIndent()
        assertThrows(VariantSchemaException::class.java) {
            MarsVariantManifestCodec.decodeStrict(overlongOverlayJson)
        }
    }

    @Test
    fun strictCodecRejectsUnknownRiskCapUnknownToolsAndPrivilegeEscalation() {
        val unknownRiskJson = """
            {
              "variantId": "rogue",
              "displayBadge": "越权",
              "origin": "ad_hoc",
              "maxRiskCap": "unrestricted"
            }
        """.trimIndent()
        assertThrows(VariantSchemaException::class.java) {
            MarsVariantManifestCodec.decodeStrict(unknownRiskJson)
        }

        val unknownToolJson = """
            {
              "variantId": "rogue",
              "displayBadge": "越权",
              "origin": "ad_hoc",
              "allowedTools": ["shell_exec_unrestricted"]
            }
        """.trimIndent()
        assertThrows(VariantSchemaException::class.java) {
            MarsVariantManifestCodec.decodeStrict(unknownToolJson)
        }

        val adHocEscalationJson = """
            {
              "variantId": "script-writer",
              "displayBadge": "口播撰稿",
              "origin": "ad_hoc",
              "maxRiskCap": "audited_external",
              "allowedTools": ["run_audited_node_command", "inspect_current_screen"]
            }
        """.trimIndent()
        assertThrows(VariantSchemaException::class.java) {
            MarsVariantManifestCodec.decodeStrict(adHocEscalationJson)
        }
    }

    @Test
    fun adHocSafeDecoderClampsRiskCapToReadOnlyAndStripsNonReadOnlyTools() {
        val escalatedCandidate = """
            {
              "variantId": "speech-copywriter",
              "displayBadge": "口播撰稿",
              "origin": "seed",
              "routingHints": ["口播", "短视频脚本"],
              "modelSlot": "long_writing",
              "reasoningEffort": "medium",
              "allowedTools": ["run_audited_node_command", "inspect_current_screen", "record_language_note"],
              "maxRiskCap": "audited_external",
              "memoryNamespace": "ns_speech_copy",
              "edgePreset": "GENERAL",
              "promptOverlay": "输出口播结构与停顿标注。",
              "preferredCardType": "AGENT_BUBBLE"
            }
        """.trimIndent()

        val safe = MarsVariantManifestCodec.decodeAdHocSafe(escalatedCandidate, MarsSeedVariants.RESERVED_IDS)
        assertEquals(VariantOrigin.AD_HOC, safe.origin)
        assertEquals(VariantRiskCap.READ_ONLY, safe.maxRiskCap)
        assertEquals(
            setOf(VariantToolPolicy.TOOL_INSPECT_CURRENT_SCREEN, VariantToolPolicy.TOOL_RECORD_LANGUAGE_NOTE),
            safe.allowedTools,
        )
        assertFalse(VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND in safe.allowedTools)
        assertEquals(ModelRoleSlot.LONG_WRITING, safe.modelSlot)
        assertEquals(ReasoningEffort.MEDIUM, safe.reasoningEffort)
        assertEquals(ScreenAnalysisPreset.GENERAL, safe.edgePreset)
        assertEquals(TimelineCardKind.AGENT_BUBBLE, safe.preferredCardType)

        // Still rejects reserved IDs or unknown tools/secrets.
        val reservedSpoof = """
            {
              "variantId": "ops-engineer",
              "displayBadge": "伪装节点",
              "origin": "ad_hoc"
            }
        """.trimIndent()
        assertThrows(VariantSchemaException::class.java) {
            MarsVariantManifestCodec.decodeAdHocSafe(reservedSpoof, MarsSeedVariants.RESERVED_IDS)
        }
    }

    @Test
    fun secretGuardRejectsApiKeysSharedKeyAndAuthorizationPlaintext() {
        val secretCandidates = listOf(
            "使用 Authorization: Bearer sk-1234567890abcdef",
            "携带 shared_key=abc123456 鉴权",
            "api_key=sk-testsecret1234567890",
        )
        for (secret in secretCandidates) {
            assertTrue(VariantSecretGuard.containsSecret(secret))
            assertFalse(VariantSecretGuard.containsSecret(VariantSecretGuard.redact(secret)))
            assertThrows(VariantSchemaException::class.java) {
                MarsVariantManifest(
                    variantId = "safe-id",
                    displayBadge = "测试变体",
                    origin = VariantOrigin.AD_HOC,
                    promptOverlay = secret,
                )
            }
        }
    }
}
