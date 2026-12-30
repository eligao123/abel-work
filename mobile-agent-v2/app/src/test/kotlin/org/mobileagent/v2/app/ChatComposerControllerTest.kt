package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.terminal.ProjectExecutionTarget
import org.mobileagent.v2.app.terminal.WorkstationExecutionMode
import org.mobileagent.v2.app.ui.widget.ConversationInputGuidance

class ChatComposerControllerTest {
    @Test
    fun explicitAbelAddressExtractsCodingGoalWithoutMatchingOrdinaryQuestions() {
        assertEquals("修复登录单测并跑一遍", abelCodingGoal("请让电脑上的 Abel 修复登录单测并跑一遍"))
        assertEquals("修复登录单测", abelCodingGoal("让 Abel 在已配对的电脑上：修复登录单测"))
        assertEquals("fix the README test", abelCodingGoal("Use Abel on my paired computer to fix the README test"))
        assertEquals("fix the README test", abelCodingGoal("On my paired computer please use Abel to fix the README test"))
        assertEquals(null, abelCodingGoal("电脑上的 Abel 能写代码吗？"))
        assertEquals(null, abelCodingGoal("帮我解读这条失败的测试"))
        assertEquals(null, abelCodingGoal("让电脑上的 Abel"))
        assertEquals(null, abelCodingGoal("让电脑上的 Abel："))
    }

    @Test
    fun thinkingModeCycleAndResetCoverAllExistingTiers() {
        assertEquals(ReasoningEffort.LOW, ChatComposerPolicy.nextThinkingMode(ReasoningEffort.DEFAULT))
        assertEquals(ReasoningEffort.LOW, ChatComposerPolicy.nextThinkingMode(ReasoningEffort.AUTO))
        assertEquals(ReasoningEffort.HIGH, ChatComposerPolicy.nextThinkingMode(ReasoningEffort.NONE))
        assertEquals(ReasoningEffort.HIGH, ChatComposerPolicy.nextThinkingMode(ReasoningEffort.MINIMAL))
        assertEquals(ReasoningEffort.HIGH, ChatComposerPolicy.nextThinkingMode(ReasoningEffort.LOW))
        assertEquals(ReasoningEffort.AUTO, ChatComposerPolicy.nextThinkingMode(ReasoningEffort.MEDIUM))
        assertEquals(ReasoningEffort.AUTO, ChatComposerPolicy.nextThinkingMode(ReasoningEffort.HIGH))
        assertTrue(ChatComposerPolicy.isDefaultThinkingMode(null))
        assertTrue(ChatComposerPolicy.isDefaultThinkingMode(ReasoningEffort.AUTO))
        assertFalse(ChatComposerPolicy.isDefaultThinkingMode(ReasoningEffort.DEFAULT))
        assertFalse(ChatComposerPolicy.isDefaultThinkingMode(ReasoningEffort.HIGH))
        assertEquals("思考：省心自动", ChatComposerPolicy.thinkingModeLabel(ReasoningEffort.AUTO))
        assertEquals("思考：关闭", ChatComposerPolicy.thinkingModeLabel(ReasoningEffort.DEFAULT))
    }

    @Test
    fun savingFlagPreventsConcurrentThinkingModeWrites() {
        assertTrue(ChatComposerPolicy.canBeginThinkingSave(saving = false))
        assertFalse(ChatComposerPolicy.canBeginThinkingSave(saving = true))
    }

    @Test
    fun submitGuidanceBlocksOnlyDestroyedOrBlockingStates() {
        assertTrue(ChatComposerPolicy.shouldBlockSubmit(destroyed = true, guidance = null))
        assertTrue(ChatComposerPolicy.shouldBlockSubmit(false, ConversationInputGuidance.EMERGENCY_STOPPED))
        assertTrue(ChatComposerPolicy.shouldBlockSubmit(false, ConversationInputGuidance.RETRYING))
        assertFalse(ChatComposerPolicy.shouldBlockSubmit(false, ConversationInputGuidance.RUNNING))
        assertFalse(ChatComposerPolicy.shouldBlockSubmit(false, ConversationInputGuidance.ENDED))
        assertFalse(ChatComposerPolicy.shouldBlockSubmit(false, guidance = null))
    }

    @Test
    fun retryRouteBlocksEmergencyBusyAndLeasedGui() {
        assertFalse(ChatComposerPolicy.canRouteTimelineRetry(true, false, false, null))
        assertFalse(ChatComposerPolicy.canRouteTimelineRetry(false, true, false, null))
        assertFalse(ChatComposerPolicy.canRouteTimelineRetry(false, false, true, null))
        assertFalse(ChatComposerPolicy.canRouteTimelineRetry(false, false, false, GuiExecutionLease.Owner.MODE1_TASK))
        assertTrue(ChatComposerPolicy.canRouteTimelineRetry(false, false, false, null))
    }

    @Test
    fun guidanceVisibilityRequiresChatTabAndVisibleComposer() {
        val guidance = ConversationInputGuidance.RUNNING
        assertTrue(ChatComposerPolicy.shouldShowGuidance(guidance, activeTabIsChat = true, composerVisible = true))
        assertFalse(ChatComposerPolicy.shouldShowGuidance(guidance, activeTabIsChat = false, composerVisible = true))
        assertFalse(ChatComposerPolicy.shouldShowGuidance(guidance, activeTabIsChat = true, composerVisible = false))
        assertFalse(ChatComposerPolicy.shouldShowGuidance(null, activeTabIsChat = true, composerVisible = true))
    }

    @Test
    fun compilationRouteRequiresExecutableIntentAndKeepsConceptQuestionsInChat() {
        assertEquals(
            CompilationRoutePolicy.Decision.Execute("修复当前项目的 Gradle 编译报错"),
            CompilationRoutePolicy.decide("修复当前项目的 Gradle 编译报错", false, false, false, false),
        )
        assertEquals(
            CompilationRoutePolicy.Decision.Execute("./gradlew assembleDebug"),
            CompilationRoutePolicy.decide("/build ./gradlew assembleDebug", false, false, false, false),
        )
        assertEquals(
            CompilationRoutePolicy.Decision.Ignore,
            CompilationRoutePolicy.decide("Gradle 编译原理是什么", false, false, false, false),
        )
        assertEquals(
            CompilationRoutePolicy.Decision.Ignore,
            CompilationRoutePolicy.decide("为什么编译慢", false, false, false, false),
        )
        assertEquals(
            CompilationRoutePolicy.Decision.Ignore,
            CompilationRoutePolicy.decide("如何编译 Gradle 项目", false, false, false, false),
        )
        assertEquals(
            CompilationRoutePolicy.Decision.Ignore,
            CompilationRoutePolicy.decide("帮我解决微信登录报错", false, false, false, false),
        )
        assertEquals(
            CompilationRoutePolicy.Decision.Ignore,
            CompilationRoutePolicy.decide("修复支付失败", false, false, false, false),
        )
        assertEquals(
            CompilationRoutePolicy.Decision.Ignore,
            CompilationRoutePolicy.decide("帮我构建一个学习计划", false, false, false, false),
        )
        assertEquals(
            CompilationRoutePolicy.Decision.Ignore,
            CompilationRoutePolicy.decide("build a habit", false, false, false, false),
        )
    }

    @Test
    fun compilationRoutePreservesEmergencyTaintAttachmentAndCareBoundaries() {
        assertTrue(CompilationRoutePolicy.decide("/compile app", false, true, false, false) is CompilationRoutePolicy.Decision.Reply)
        assertTrue(CompilationRoutePolicy.decide("/compile app", false, false, true, false) is CompilationRoutePolicy.Decision.Reply)
        assertTrue(CompilationRoutePolicy.decide("/compile app", false, false, false, true) is CompilationRoutePolicy.Decision.Reply)
        assertTrue(CompilationRoutePolicy.decide("/compile app", true, false, false, false) is CompilationRoutePolicy.Decision.Reply)
        assertEquals(
            CompilationRoutePolicy.Decision.Execute("请构建这个项目"),
            CompilationRoutePolicy.decide("请构建这个项目", false, false, false, false),
        )
        assertEquals(
            CompilationRoutePolicy.Decision.Execute("帮我编译这个项目"),
            CompilationRoutePolicy.decide("帮我编译这个项目", false, false, false, false),
        )
        assertEquals(
            CompilationRoutePolicy.Decision.Execute("修复 Gradle 编译报错"),
            CompilationRoutePolicy.decide("修复 Gradle 编译报错", false, false, false, false),
        )
    }

    @Test
    fun workstationModesDriveAutoReasoningTiers() {
        assertEquals(ReasoningEffort.LOW, ReasoningEffort.resolveForBackgroundTask(ReasoningEffort.AUTO, WorkstationExecutionMode.FAST.reasoningMode()))
        assertEquals(ReasoningEffort.MEDIUM, ReasoningEffort.resolveForBackgroundTask(ReasoningEffort.AUTO, WorkstationExecutionMode.STANDARD.reasoningMode()))
        assertEquals(ReasoningEffort.HIGH, ReasoningEffort.resolveForBackgroundTask(ReasoningEffort.AUTO, WorkstationExecutionMode.DEEP.reasoningMode()))
        assertEquals(ReasoningEffort.HIGH, ReasoningEffort.resolveForBackgroundTask(ReasoningEffort.HIGH, WorkstationExecutionMode.FAST.reasoningMode()))
    }

    @Test
    fun bootstrapGuideOnlyAppliesToMissingLocalWorkstation() {
        assertTrue(CompilationRoutePolicy.shouldOpenBootstrapPicker(ProjectExecutionTarget.LocalDevice, false))
        assertFalse(CompilationRoutePolicy.shouldOpenBootstrapPicker(ProjectExecutionTarget.LocalDevice, true))
        assertFalse(
            CompilationRoutePolicy.shouldOpenBootstrapPicker(
                ProjectExecutionTarget.RemoteMarsNode("node-1", "https://node.example"), false,
            ),
        )
    }
}
