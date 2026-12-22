package org.mobileagent.v2.app.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mobileagent.v2.app.QuickSlashAction
import org.mobileagent.v2.app.TaskCapsulePhase
import org.mobileagent.v2.app.agent.DefaultSubagentCoordinator
import org.mobileagent.v2.app.agent.contracts.SubagentOutcome
import org.mobileagent.v2.app.agent.contracts.SubagentSpec
import org.mobileagent.v2.app.agent.contracts.SubagentState
import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.encodeTimelineCapabilityCards
import org.mobileagent.v2.app.quickSlashActions
import org.mobileagent.v2.app.showDeveloperEntries
import org.mobileagent.v2.app.ui.composer.ComposerMorphMachine
import org.mobileagent.v2.app.ui.composer.ComposerState
import org.mobileagent.v2.app.ui.composer.TrailingAction
import org.mobileagent.v2.app.ui.composer.TypingControl
import org.mobileagent.v2.app.ui.edge.EdgeActivity
import org.mobileagent.v2.app.ui.input.HardwareKeyBindings
import org.mobileagent.v2.app.ui.input.KeyBindingAction
import org.mobileagent.v2.app.ui.input.MarsControlConfig
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.timeline.EngineStatus
import org.mobileagent.v2.app.ui.timeline.MarsWorkbenchStateModel
import org.mobileagent.v2.app.ui.timeline.MarsTimelineCardSpec
import org.mobileagent.v2.app.ui.timeline.TaskCardPhase
import org.mobileagent.v2.app.ui.timeline.TopBarStatusInputs
import org.mobileagent.v2.app.ui.timeline.WorkbenchInputAction
import org.mobileagent.v2.app.ui.widget.visibleTimelineCapabilityCards
import java.io.File

class MarsWorkbenchWiringModelTest {
    @Test
    fun developerEntriesStayGatedWhileWorkstationModeIsAvailableOutsideCareMode() {
        val developerActions = setOf(QuickSlashAction.WEBHOOK)
        val everydayActions = QuickSlashAction.entries.toSet() - developerActions
        for ((developer, care, expected) in listOf(
            Triple(false, false, false), Triple(true, false, true),
            Triple(false, true, false), Triple(true, true, false),
        )) {
            assertEquals(expected, showDeveloperEntries(developer, care))
            val actions = quickSlashActions(developer, care).toSet()
            val expectedActions = (everydayActions - if (care) setOf(QuickSlashAction.WORKSTATION_MODE) else emptySet()) +
                if (expected) developerActions else emptySet()
            assertEquals(expectedActions, actions)
            developerActions.forEach { assertEquals(expected, it.isAvailable(developer, care)) }
            assertEquals(!care, QuickSlashAction.WORKSTATION_MODE.isAvailable(developer, care))
            assertTrue(actions.containsAll(listOf(QuickSlashAction.PLAN, QuickSlashAction.DEEP, QuickSlashAction.FAST)))
        }
        listOf(MarsThemeTokens.EYE_CARE_LIGHT, MarsThemeTokens.EYE_CARE_DARK, MarsThemeTokens.EYE_CARE_DARK_WARM)
            .forEach { assertTrue(MarsColorMath.contrastRatio(it.textPrimary, it.surfaceElevated) >= 4.5) }
    }

    @Test
    fun passiveCapabilityEntriesFollowDeveloperModeAndExplicitRequestsRetainUnlock() {
        val cards = listOf(MarsCapabilityCard.HASH_AUDIT)
        val passive = encodeTimelineCapabilityCards(cards, explicitlyRequested = false)
        val explicit = encodeTimelineCapabilityCards(cards, explicitlyRequested = true)
        val reply = ChatMessage("reply", "chat", ChatRole.ASSISTANT, ChatMessageKind.TEXT, "哈希审计", passive, 42)
        val request = reply.copy(messageId = "request", role = ChatRole.USER, content = "看一下哈希审计", cardJson = null)
        assertEquals(cards, MarsCapabilityCard.decode(passive))
        assertEquals(cards, MarsCapabilityCard.decode(explicit))
        assertEquals(emptyList<MarsCapabilityCard>(), visibleTimelineCapabilityCards(cards, reply, request, false, false))
        assertEquals(cards, visibleTimelineCapabilityCards(cards, reply, null, true, false))
        assertEquals(cards, visibleTimelineCapabilityCards(cards, reply.copy(cardJson = explicit), null, false, false))
        assertEquals(emptyList<MarsCapabilityCard>(), visibleTimelineCapabilityCards(cards, reply.copy(cardJson = explicit), request, true, true))

        val legacy = reply.copy(cardJson = MarsCapabilityCard.encode(cards))
        assertEquals(cards, visibleTimelineCapabilityCards(cards, legacy, request, false, false))
        assertEquals(cards, visibleTimelineCapabilityCards(
            cards, legacy, request.copy(kind = ChatMessageKind.VOICE_TRANSCRIPT, createdAtMs = 41), false, false,
        ))
        for (unrelated in listOf(null, request.copy(content = "你好"), request.copy(createdAtMs = 41), request.copy(sessionId = "other"))) {
            assertEquals(emptyList<MarsCapabilityCard>(), visibleTimelineCapabilityCards(cards, legacy, unrelated, false, false))
        }
    }

    @Test
    @Timeout(5)
    fun subagentCountKeepsTheCapsuleRunningUntilAllWorkIsIdle() = runBlocking {
        val statuses = mutableListOf<EngineStatus>()
        var inputs = TopBarStatusInputs()
        val coordinator = DefaultSubagentCoordinator(this) { count ->
            inputs = inputs.copy(activeSubagentCount = count)
            statuses += MarsWorkbenchStateModel.resolveEngineStatus(inputs)
        }
        val finish = CompletableDeferred<Unit>()
        val first = coordinator.submit(SubagentSpec("first", "review", "")) {
            finish.await()
            SubagentOutcome("first", SubagentState.COMPLETED, "完成")
        }
        coordinator.submit(SubagentSpec("second", "review", "")) {
            finish.await()
            SubagentOutcome("second", SubagentState.COMPLETED, "完成")
        }
        coordinator.cancel(first)
        finish.complete(Unit)
        coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() }

        assertEquals(
            listOf(EngineStatus.RUNNING, EngineStatus.RUNNING, EngineStatus.RUNNING, EngineStatus.READY),
            statuses,
        )
        assertEquals(EngineStatus.RUNNING, MarsWorkbenchStateModel.resolveEngineStatus(inputs.copy(voiceActive = true)))
        assertEquals(
            EngineStatus.RUNNING,
            MarsWorkbenchStateModel.resolveEngineStatus(inputs.copy(foregroundTaskRunning = true)),
        )
    }

    @Test
    fun emergencyStopAppearsBesideSendOnlyForAnActiveSession() {
        val idle = MarsWorkbenchStateModel.emergencyStopControls(TopBarStatusInputs())
        assertFalse(idle.showComposer)
        assertEquals(listOf(TypingControl.VOICE_OR_SEND), ComposerMorphMachine.typingControls(idle.showComposer))

        val sources = listOf(
            TopBarStatusInputs(foregroundTaskRunning = true),
            TopBarStatusInputs(voiceActive = true),
            TopBarStatusInputs(backgroundResearchCount = 1),
            TopBarStatusInputs(activeSubagentCount = 1),
        )
        for (inputs in sources) {
            assertTrue(inputs.isSessionActive, inputs.toString())
            val controls = MarsWorkbenchStateModel.emergencyStopControls(inputs)
            assertTrue(controls.showComposer)
            assertFalse(controls.showStopGeneration)
            assertEquals(8, controls.composerGapDp)
            assertEquals(
                listOf(TypingControl.EMERGENCY_STOP, TypingControl.VOICE_OR_SEND),
                ComposerMorphMachine.typingControls(controls.showComposer, controls.showStopGeneration),
            )
            assertFalse(MarsWorkbenchStateModel.emergencyStopControls(inputs.copy(emergencyKilled = true)).showComposer)
        }
        val streamingOnly = TopBarStatusInputs(assistantGenerating = true)
        assertTrue(streamingOnly.isSessionActive)
        val generation = MarsWorkbenchStateModel.emergencyStopControls(streamingOnly)
        assertFalse(generation.showComposer)
        assertTrue(generation.showStopGeneration)
        assertEquals(
            listOf(TypingControl.EMERGENCY_STOP, TypingControl.VOICE_OR_SEND),
            ComposerMorphMachine.typingControls(generation.showComposer, generation.showStopGeneration),
        )
        val mixed = MarsWorkbenchStateModel.emergencyStopControls(
            streamingOnly.copy(foregroundTaskRunning = true),
        )
        assertTrue(mixed.showComposer)
        assertFalse(mixed.showStopGeneration)
        assertFalse(MarsWorkbenchStateModel.emergencyStopControls(streamingOnly.copy(emergencyKilled = true)).showStopGeneration)
        assertEquals(TrailingAction.SEND, ComposerMorphMachine.visual(ComposerState(draft = "正在输入")).trailing)
    }

    @Test
    fun navigationBarsHaveNoEmergencyStopAndMainStatusIsCentered() {
        val root = sequenceOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first(File::isDirectory)
        val topBar = File(root, "org/mobileagent/v2/app/ui/widget/MarsTopBarView.kt").readText()
        val activity = File(root, "org/mobileagent/v2/app/MainActivity.kt").readText()
        assertFalse("ic_mars_stop" in topBar)
        assertFalse("onEmergencyStopClick" in topBar)
        assertTrue("LayoutParams.WRAP_CONTENT, Gravity.CENTER)" in topBar)
        assertTrue("setPadding(dp(4), 0, dp(4), 0)" in topBar)
        val secondaryBarSetup = activity.substringAfter("subPageBanner = LinearLayout(this)").substringBefore("val sandbox =")
        assertFalse("急停" in secondaryBarSetup)
        assertFalse("triggerStop" in secondaryBarSetup)
        assertEquals(1, Regex("onEmergencyStopClick = ::triggerStop").findAll(activity).count())
        assertEquals(1, Regex("onStopGenerationClick = ::stopActiveTextGeneration").findAll(activity).count())
    }

    @Test
    fun completedCancelledFailedAndStoppedDeviceCardsHaveShortTitlesAndNoPauseAction() {
        val receipts = mapOf(
            TaskCardPhase.COMPLETED to "任务完成",
            TaskCardPhase.CANCELLED to "CANCELLED_BY_USER",
            TaskCardPhase.FAILED to "页面校验失败",
            TaskCardPhase.EMERGENCY_STOPPED to "HALTED_USER_KILL",
        )
        for ((phase, receipt) in receipts) {
            assertNull(MarsTimelineCardSpec.pauseAction(phase, canControlTask = true))
            assertEquals("控机 · 17:54 · ${phase.label}", MarsTimelineCardSpec.controlTitle("17:54", phase))
            assertEquals(phase, MarsTimelineCardSpec.receiptPhase(null, receipt))
            assertEquals(phase, MarsTimelineCardSpec.receiptPhase(phase.name, "历史卡片详情"))
        }
        assertEquals("暂停", MarsTimelineCardSpec.pauseAction(TaskCardPhase.RUNNING, canControlTask = true))
        assertNull(MarsTimelineCardSpec.pauseAction(TaskCardPhase.RUNNING, canControlTask = false))
    }

    @Test
    fun resolvesTopBarEngineStatusWithStrictPriority() {
        assertEquals(
            EngineStatus.EMERGENCY_HALTED,
            MarsWorkbenchStateModel.resolveEngineStatus(
                TopBarStatusInputs(emergencyKilled = true, backgroundResearchCount = 2, voiceActive = true),
            ),
        )
        assertEquals(
            EngineStatus.RUNNING,
            MarsWorkbenchStateModel.resolveEngineStatus(
                TopBarStatusInputs(backgroundResearchCount = 2, priceCompareRunning = true),
            ),
        )
        assertEquals(
            EngineStatus.RUNNING,
            MarsWorkbenchStateModel.resolveEngineStatus(
                TopBarStatusInputs(voiceActive = true, modelConfigured = false),
            ),
        )
        assertEquals(
            EngineStatus.READY,
            MarsWorkbenchStateModel.resolveEngineStatus(
                TopBarStatusInputs(modelConfigured = true),
            ),
        )
        assertEquals(
            EngineStatus.MODEL_UNCONFIGURED,
            MarsWorkbenchStateModel.resolveEngineStatus(TopBarStatusInputs(modelConfigured = false)),
        )
    }

    @Test
    fun routesComposerTextToSteeringWhenForegroundTaskRuns() {
        assertEquals(
            WorkbenchInputAction.REJECT_EMERGENCY_STOPPED,
            MarsWorkbenchStateModel.routeComposerText(emergencyKilled = true, foregroundTaskRunning = true),
        )
        assertEquals(
            WorkbenchInputAction.STEER_ACTIVE_TASK,
            MarsWorkbenchStateModel.routeComposerText(emergencyKilled = false, foregroundTaskRunning = true),
        )
        assertEquals(
            WorkbenchInputAction.SUBMIT_NEW_OR_CHAT,
            MarsWorkbenchStateModel.routeComposerText(emergencyKilled = false, foregroundTaskRunning = false),
        )
    }

    @Test
    fun mapsTaskCapsulePhaseAndVoiceToEdgePanelActivityAndEnforcesFailClosedIdleHiding() {
        assertEquals(
            EdgeActivity.HALTED,
            MarsWorkbenchStateModel.resolveEdgeActivity(TaskCapsulePhase.Executing(1, "TAP"), voiceActive = true, emergencyKilled = true),
        )
        assertEquals(
            EdgeActivity.ATTENTION,
            MarsWorkbenchStateModel.resolveEdgeActivity(TaskCapsulePhase.AwaitingApproval(2), voiceActive = false, emergencyKilled = false),
        )
        assertEquals(
            EdgeActivity.ATTENTION,
            MarsWorkbenchStateModel.resolveEdgeActivity(TaskCapsulePhase.AwaitingUser(2, "待人工"), voiceActive = false, emergencyKilled = false),
        )
        assertEquals(
            EdgeActivity.RUNNING,
            MarsWorkbenchStateModel.resolveEdgeActivity(TaskCapsulePhase.Executing(3, "TAP"), voiceActive = false, emergencyKilled = false),
        )
        assertEquals(
            EdgeActivity.VOICE_LIVE,
            MarsWorkbenchStateModel.resolveEdgeActivity(TaskCapsulePhase.Idle, voiceActive = true, emergencyKilled = false),
        )
        assertEquals(
            EdgeActivity.IDLE,
            MarsWorkbenchStateModel.resolveEdgeActivity(TaskCapsulePhase.Idle, voiceActive = false, emergencyKilled = false),
        )

        // Default custom key bindings are OFF; idle hide is strictly blocked fail-closed until a key is bound.
        val defaultCfg = MarsControlConfig()
        assertFalse(defaultCfg.bindings.anyActive)
        assertFalse(defaultCfg.copy(hideEdgeHandleWhenIdle = true).toEdgePanelConfig().effectiveHideWhenIdle)

        val boundCfg = MarsControlConfig(
            bindings = HardwareKeyBindings(volumeDownTriple = KeyBindingAction.EMERGENCY_STOP),
            hideEdgeHandleWhenIdle = true,
        )
        assertTrue(boundCfg.toEdgePanelConfig().effectiveHideWhenIdle)
    }
}
