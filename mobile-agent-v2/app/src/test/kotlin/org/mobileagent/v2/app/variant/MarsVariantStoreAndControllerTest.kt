package org.mobileagent.v2.app.variant

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.skill.SqliteSkillRegistryStore
import org.mobileagent.v2.kernel.JdbcSqliteStore
import java.nio.file.Path

class MarsVariantStoreAndControllerTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun variantTablesCoexistWithSkillRegistryTablesWithoutInterference() {
        val dbPath = tempDir.resolve("shared.db").toString()
        JdbcSqliteStore.open(dbPath).use { db ->
            val skillStore = SqliteSkillRegistryStore(db)
            val variantStore = SqliteVariantStore(db)
            assertEquals(SqliteSkillRegistryStore.ALL_TABLES, skillStore.listSkillTableNames())
            assertEquals(SqliteVariantStore.ALL_TABLES, variantStore.listVariantTableNames())
            assertTrue(skillStore.listSkills().isEmpty())
            assertTrue(variantStore.listPromoted().isEmpty())
        }
    }

    @Test
    fun tracksMetricsTriggersPromotionSuggestionOnlyAfterThresholdAndSupportsPromoteRollbackDelete() {
        val dbPath = tempDir.resolve("variants.db").toString()
        JdbcSqliteStore.open(dbPath).use { db ->
            val store = SqliteVariantStore(db)
            val adHoc = MarsVariantManifest(
                variantId = "podcast-writer",
                displayBadge = "口播撰稿",
                origin = VariantOrigin.AD_HOC,
                routingHints = listOf("口播", "短视频脚本"),
                modelSlot = ModelRoleSlot.LONG_WRITING,
                allowedTools = setOf(VariantToolPolicy.TOOL_RECORD_LANGUAGE_NOTE),
                maxRiskCap = VariantRiskCap.READ_ONLY,
                memoryNamespace = "ns_podcast",
                promptOverlay = "输出三段式口播脚本。",
            )

            // 1-2 triggers: below threshold (3).
            store.recordTrigger(adHoc, nowMs = 100L)
            store.recordOutcome(adHoc.variantId, VariantTurnOutcome.CLEAN_COMPLETION, nowMs = 120L)
            store.recordTrigger(adHoc, nowMs = 200L)
            store.recordOutcome(adHoc.variantId, VariantTurnOutcome.CLEAN_COMPLETION, nowMs = 220L)
            assertNull(store.evaluatePromotionSuggestion(adHoc.variantId))
            assertTrue(store.listPromoted().isEmpty()) // never silently written

            // 3rd trigger with low error rate -> emits suggestion, still not persisted in promoted.
            store.recordTrigger(adHoc, nowMs = 300L)
            store.recordOutcome(adHoc.variantId, VariantTurnOutcome.CLEAN_COMPLETION, nowMs = 320L)
            val suggestion = store.evaluatePromotionSuggestion(adHoc.variantId)
            assertNotNull(suggestion)
            assertEquals(3, suggestion!!.stats.triggerCount)
            assertEquals(0.0, suggestion.stats.errorOrCorrectionRate)
            assertTrue(store.listPromoted().isEmpty())

            // High error/correction rate blocks suggestion.
            val noisyAdHoc = adHoc.copy(variantId = "noisy-writer", displayBadge = "不稳定撰稿")
            repeat(3) { idx ->
                store.recordTrigger(noisyAdHoc, nowMs = 400L + idx)
                store.recordOutcome(noisyAdHoc.variantId, VariantTurnOutcome.USER_CORRECTION, nowMs = 410L + idx)
            }
            assertNull(store.evaluatePromotionSuggestion(noisyAdHoc.variantId))

            // Explicit promotion persists v1 with READ_ONLY preserved.
            val v1 = store.promote(suggestion.candidateManifest, nowMs = 500L)
            assertEquals(1, v1.version)
            assertEquals(VariantOrigin.PROMOTED, v1.manifest.origin)
            assertEquals(VariantRiskCap.READ_ONLY, v1.manifest.maxRiskCap)
            assertFalse(v1.canRollback)
            assertNull(store.evaluatePromotionSuggestion(adHoc.variantId))

            // Updating to v2 saves v1 snapshot and allows rollback.
            val v2 = store.promote(adHoc.copy(promptOverlay = "新版四段式口播脚本"), nowMs = 600L)
            assertEquals(2, v2.version)
            assertTrue(v2.canRollback)
            assertEquals("新版四段式口播脚本", store.getPromoted(adHoc.variantId)?.manifest?.promptOverlay)

            // Rollback restores v1 cleanly.
            val rolledBack = store.rollbackPromoted(adHoc.variantId, nowMs = 700L)
            assertNotNull(rolledBack)
            assertEquals(1, rolledBack!!.version)
            assertFalse(rolledBack.canRollback)
            assertEquals("输出三段式口播脚本。", store.getPromoted(adHoc.variantId)?.manifest?.promptOverlay)

            // Delete removes promoted record and snapshots.
            assertTrue(store.deletePromoted(adHoc.variantId))
            assertNull(store.getPromoted(adHoc.variantId))
            assertTrue(store.listPromoted().isEmpty())
        }
    }

    @Test
    fun controllerFlowsRoutePromoteUseStage0PromotedAndResetCleanly() {
        val dbPath = tempDir.resolve("controller.db").toString()
        JdbcSqliteStore.open(dbPath).use { db ->
            val store = SqliteVariantStore(db)
            var routerCalls = 0
            val fastRouter = VariantFastRouterClient {
                routerCalls++
                VariantFastRouterOutcome.CandidateJson(
                    """
                    {
                      "variantId": "short-video-script",
                      "displayBadge": "口播撰稿",
                      "origin": "ad_hoc",
                      "routingHints": ["口播脚本", "分镜撰稿"],
                      "modelSlot": "long_writing",
                      "allowedTools": ["record_language_note"],
                      "maxRiskCap": "read_only",
                      "memoryNamespace": "ns_video_script",
                      "promptOverlay": "输出口播稿"
                    }
                    """.trimIndent(),
                )
            }
            val orchestrator = MarsVariantOrchestrator(
                variantStore = store,
                fastRouterClient = fastRouter,
                capabilityProvider = {
                    RuntimeCapabilitySnapshot(
                        remoteNodeOnline = false,
                        accessibilityAlive = true,
                        registeredTools = VariantToolPolicy.READ_ONLY_TOOLS,
                    )
                },
            )
            val controller = DefaultVariantSessionController(
                orchestrator = orchestrator,
                store = store,
                capabilityProvider = {
                    RuntimeCapabilitySnapshot(
                        remoteNodeOnline = false,
                        accessibilityAlive = true,
                        registeredTools = VariantToolPolicy.READ_ONLY_TOOLS,
                    )
                },
            )

            val seenSnapshots = mutableListOf<VariantUiSnapshot>()
            val removeListener = controller.addListener { seenSnapshots += it }

            // Trigger 3 times across fresh sessions to satisfy promotion threshold.
            repeat(3) { idx ->
                val resolved = controller.routeTurn(
                    "帮我写一份口播脚本",
                    VariantRoutingContext(sessionId = "sess-$idx", isNewSession = true, nowMs = 1_000L + idx),
                )
                assertEquals("short-video-script", resolved.variantId)
                controller.recordTurnOutcome(resolved.variantId, VariantTurnOutcome.CLEAN_COMPLETION, 1_100L + idx)
            }
            assertEquals(3, routerCalls)

            val suggestion = controller.currentSnapshot().promotionSuggestion
            assertNotNull(suggestion)

            // Confirm promotion -> becomes PROMOTED and Stage 0 hits directly without fast router.
            val promotedSnap = controller.confirmPromotion(suggestion!!, nowMs = 2_000L)
            assertNull(promotedSnap.promotionSuggestion)
            assertEquals(1, promotedSnap.promotedVariants.size)
            assertEquals(VariantOrigin.PROMOTED, promotedSnap.active.origin)

            val stage0Hit = controller.routeTurn(
                "再帮我改写一个口播脚本",
                VariantRoutingContext(sessionId = "sess-new", isNewSession = true, nowMs = 3_000L),
            )
            assertEquals("short-video-script", stage0Hit.variantId)
            assertEquals(VariantResolutionReason.PROMOTED_MATCH, stage0Hit.resolutionReason)
            assertEquals(3, routerCalls) // Fast router was NOT called on promoted match!

            controller.resetToGeneral(nowMs = 4_000L)
            assertTrue(controller.currentSnapshot().active.isGeneral)
            assertTrue(seenSnapshots.size >= 4)
            removeListener()
        }
    }
}
