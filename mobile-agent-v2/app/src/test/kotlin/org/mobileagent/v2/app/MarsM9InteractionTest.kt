package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.screen.*
import org.mobileagent.v2.app.swarm.*
import org.mobileagent.v2.app.terminal.*
import org.mobileagent.v2.app.ui.edge.*
import org.mobileagent.v2.app.ui.theme.*
import org.mobileagent.v2.app.ui.widget.MarsSwarmTraceUiFormatter
import org.mobileagent.v2.app.ui.widget.VariantSheetFormatter
import org.mobileagent.v2.app.variant.MarsSeedVariants
import java.io.File

class MarsM9InteractionTest {
    private fun source(path: String) = File("src/main/kotlin/org/mobileagent/v2/app/$path.kt").readText()

    @Test fun liveRoleHandlesEmptyRunningFailureSuccessAndOversizedLabels() {
        val progress = SwarmLiveProgress("task", "目标".repeat(500), 1, 2, 0, 1, emptyList(), 0)
        val empty = MarsSwarmTraceUiFormatter.formatLiveProgress(progress)
        assertTrue(empty.goalSubtitle.length <= 61)
        assertTrue(empty.roleRows.isEmpty())
        fun role(status: SwarmLiveRoleStatus) = MarsSwarmTraceUiFormatter.formatLiveProgress(progress.copy(
            roles = listOf(SwarmLiveRoleState("r", "审".repeat(200), "均衡", status, 1234L, "worker-1")),
        ))
        val running = role(SwarmLiveRoleStatus.RUNNING).roleRows.single()
        assertTrue(running.displayRole.length <= 25)
        assertTrue(running.reasoningEffortText.contains("worker-1"))
        assertEquals(MarsSemantic.ACCENT, running.semantic)
        assertEquals(MarsSemantic.SUCCESS, role(SwarmLiveRoleStatus.SUCCEEDED).roleRows.single().semantic)
        assertNotNull(role(SwarmLiveRoleStatus.FAILED).degradedNotice)
    }

    @Test fun officeAndResearchToolsAreLocalizedEvenWhenPruned() {
        for (seed in listOf(MarsSeedVariants.OFFICE_ASSISTANT, MarsSeedVariants.DEEP_RESEARCHER)) {
            val text = VariantSheetFormatter.formatTools(seed.allowedTools, seed.allowedTools + "unlisted_tool")
            assertFalse(text.contains('_'))
            assertTrue(text.contains("已裁剪"))
            assertTrue(text.contains("知识库检索"))
        }
    }

    @Test fun careShowsLockedSwarmAndHidesAllRemoteTemplates() {
        assertTrue(QuickSlashAction.SWARM in quickSlashActions(true, true))
        assertTrue(QuickSlashAction.SWARM.locked(true))
        assertFalse(QuickSlashAction.SWARM.locked(false))
        assertTrue(QuickSlashAction.SWARM.displayLabel(true).contains("锁定"))
        assertTrue(RemoteWorkstationQuickOps.availableTemplates(true, true).isEmpty())
        assertTrue(RemoteWorkstationQuickOps.availableTemplates(false, false).isEmpty())
    }

    @Test fun quickChipsOnlyPublishValidatedManualPreviews() {
        val templates = RemoteWorkstationQuickOps.availableTemplates(true, false)
        assertTrue(templates.isNotEmpty())
        for (template in templates) {
            val result = RemoteWorkstationQuickOps.buildValidatedPlan(template.id) as RemoteAuditedCommandPlanner.Result.Ready
            val draft = RemoteAuditedCommandDrafts.Draft(RemoteNodeConnectionConfig(), Any())
            val card = RemoteCommandConfirmationCard(result.plan, draft.code)
            assertFalse(card.automatic)
            val expected = if (template.id == RemoteWorkstationQuickOps.QuickOpId.GIT_STATUS) {
                listOf("git", "--no-optional-locks", "-c", "core.fsmonitor=false", "status", "--ignore-submodules=all")
            } else template.id.command
            assertEquals(expected, card.plan.command)
            assertEquals(expected, RemoteCommandConfirmationCard.decode(card.encode())?.plan?.command)
            assertEquals(RemoteCommandConfirmationState.PENDING, card.state)
        }
        val plan = source("TaskRuntime").substringAfter("private fun planRemotePreview").substringBefore("fun confirmRemoteCommandFromChat")
        assertTrue(plan.contains("RemoteWorkstationQuickOps.buildValidatedPlan"))
        assertTrue(plan.contains("remoteCommandDrafts.publish"))
        assertFalse(plan.contains("startRemoteCommand("))
    }

    @Test fun remoteFrameRetainsBoundedPreviewThroughHistoryRoundTrip() {
        val frame = RemoteNodeEventFrame(RemoteNodeFrameKind.ARTIFACT, "demo", 1, 1,
            """{"files":[{"path":"a.diff","size_bytes":5500,"preview":"+${"行".repeat(5000)}"},{"path":"b.svg","content":"<svg><script/></svg>"},"c.bin"]}""", "")
        val target = ProjectExecutionTarget.RemoteMarsNode("demo", RemoteNodeConnectionConfig.DEFAULT_ENDPOINT_URL)
        val event = RemoteMarsNodeFrameMapper.map(frame, target) as MappedRemoteNodeEvent.DeliveryArtifact
        val encoded = event.card.encode()
        assertFalse(encoded.contains("<script"))
        val files = requireNotNull(WorkstationDeliveryCardPayload.decode(encoded)).files
        val previews = files.map { RemoteArtifactPreviewPolicy.formatDeliveryEntry(it) }
        assertEquals(ArtifactPreviewKind.DIFF, previews[0].kind)
        assertEquals(4000, previews[0].previewText?.length)
        assertTrue(previews[0].truncated)
        assertNotNull(previews[1].blockedReason)
        assertNull(previews[1].previewText)
        assertEquals(ArtifactPreviewKind.METADATA_ONLY, previews[2].kind)
        assertNull(previews[2].previewText)
    }

    @Test fun truncatedSvgIsNeverRenderedAndUnsupportedPathsStayMetadataOnly() {
        val svg = DeliveryFileEntry("plot.svg", true, 0, 0, previewText = "<svg/>")
        fun kind(entry: DeliveryFileEntry) = RemoteArtifactPreviewPolicy.formatDeliveryEntry(entry).kind
        assertEquals(ArtifactPreviewKind.SVG_GRAPHIC, kind(svg))
        assertEquals(ArtifactPreviewKind.METADATA_ONLY, kind(svg.copy(previewTruncated = true)))
        assertEquals(ArtifactPreviewKind.METADATA_ONLY, kind(svg.copy(relativePath = "archive.zip")))
        assertEquals(ArtifactPreviewKind.TEXT_LOG, kind(svg.copy(relativePath = "report.log")))
        assertEquals(ArtifactPreviewKind.MARKDOWN, kind(svg.copy(relativePath = "report.md")))
    }

    @Test fun edgeAnalysisOwnsFollowUpsOnlyForCurrentCompletedRequest() {
        val machine = EdgePanelStateMachine()
        fun state() = machine.render().analysisState
        assertEquals(EdgeAnalysisPhase.IDLE, state().phase)
        machine.onGesture(EdgeGestureSignal.Tap, 1)
        machine.onAnalyzeScreenTapped(100)
        assertEquals(EdgeAnalysisPhase.ANALYZING, state().phase)
        val preset = ScreenAnalysisPreset.GENERAL
        val success = ScreenAnalysisResult.Success(preset, "会议提醒".repeat(300), "摘要", AnalysisTrack.JSX_ONLY, elapsedMs = 200L)
        val completed = EdgeScreenAnalysisCompleted(state().requestId, preset, ScreenCaptureMode.AUTO, null, success, "已拼接 3 屏")
        machine.onScreenAnalysisCompleted(completed.copy(requestId = 99L))
        assertTrue(state().followUps.isEmpty())
        machine.onScreenAnalysisCompleted(completed)
        assertEquals(EdgeAnalysisPhase.RESULT, state().phase)
        assertEquals(completed.stitchLabel, state().stitchLabel)
        assertTrue(state().followUps.size in 1..3)
        assertTrue(state().followUps.all { it.promptOrPayload.length <= 401 })
        machine.onAnalysisDismissed()
        assertTrue(state().followUps.isEmpty())
    }

    @Test fun dayNightRiskInksBlueChipsAndDiffLinesHaveAccessibleContrast() {
        for (p in listOf(MarsThemeTokens.EYE_CARE_DARK, MarsThemeTokens.EYE_CARE_LIGHT, MarsThemeTokens.EYE_CARE_DARK_WARM)) {
            val matte = MarsMatteSurfacePolicy.resolve(p, elderCare = true)
            assertEquals(MarsMatteLevel.DEGRADED_HIGH_CONTRAST, matte.level)
            assertFalse(matte.allowAtmosphericPulse)
            for (ink in listOf(p.inkDanger, p.inkWarning, p.inkSecondary, p.inkPrimary, p.textPrimary)) {
                assertTrue(MarsColorMath.contrastRatio(ink, matte.surfaceColor) >= 4.5)
            }
            for (fill in listOf(p.primaryActionFill, p.bgSurfaceAlt, MarsColorMath.lerp(p.bgSurface, p.accentDanger, .12f),
                MarsColorMath.lerp(p.bgSurface, p.accentSuccess, .12f))) {
                assertTrue(MarsColorMath.contrastRatio(p.textPrimary, fill) >= 4.5)
            }
        }
    }

    @Test fun teachingAndSafetyViewsKeepAccessibleTargetsAndLocalGuards() {
        assertTrue(MarsDimens.MIN_TOUCH_TARGET_DP >= 48)
        val edge = source("ui/widget/MarsEdgePanelOverlayView")
        assertTrue(edge.indexOf("private val teaching =") in 1 until edge.indexOf("init {"))
        assertTrue(edge.contains("recorder.undoLastStep()"))
        assertTrue(edge.contains("snapshot.canFinish"))
        assertTrue(edge.contains("minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)"))
        val care = source("ElderPageSafetyUi")
        assertTrue(care.contains("minHeight = dp(56)"))
        assertTrue(care.contains("observeForRisk"))
        assertTrue(care.contains("verdict.spokenScriptZh"))
        assertFalse(care.contains("ACTION_CALL"))
        assertFalse(care.contains("绝对安全"))
        assertTrue(source("ui/widget/RemoteArtifactPreviewSheet").contains("minHeight = dp(48)"))
    }

    @Test fun motionResetsToFinalFrameBeforeReducedMotionExit() {
        val motion = source("ui/widget/MarsInteractionMotion")
        assertTrue(motion.contains("ANIMATOR_DURATION_SCALE"))
        assertTrue(motion.indexOf("translationY = 0f") in 1 until motion.indexOf("if (!motionEnabled()) return"))
        assertTrue(motion.contains("MarsMotion.CARD_ENTER_MS"))
        assertTrue(source("ui/widget/MarsSwarmTraceCardView").contains("?.tag == key"))
    }
}
