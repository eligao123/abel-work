package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.chat.ChatAttachmentPicker
import org.mobileagent.v2.app.orchestration.conversationIdentity
import org.mobileagent.v2.app.orchestration.recalledCapabilities
import org.mobileagent.v2.app.progress.TaskProgressTracker
import org.mobileagent.v2.app.progress.statusText
import org.mobileagent.v2.app.ui.composer.ComposerEffect
import org.mobileagent.v2.app.ui.composer.ComposerEvent
import org.mobileagent.v2.app.ui.composer.ComposerMorphMachine
import org.mobileagent.v2.app.ui.composer.ComposerState
import org.mobileagent.v2.app.ui.composer.TrailingAction
import org.mobileagent.v2.app.ui.input.MarsControlConfig
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage

class B4IntegrationTest {
    @Test
    fun conversationIdentityUsesOnlineStatusAndOnlyTheRelevantCapabilityContext() {
        val greeting = conversationIdentity(true, "你好")
        assertTrue(recalledCapabilities("你好").isEmpty())
        assertTrue("无障碍在线，可控机" in greeting && "相关能力" !in greeting && "已注册能力" !in greeting)
        val meta = conversationIdentity(false, "你的边界是什么")
        assertTrue("无障碍离线" in meta && "已注册能力：" in meta && "防御核查" in meta)
        val related = conversationIdentity(true, "解释一下哈希审计")
        assertTrue("相关能力：hash_audit [READ_ONLY]" in related)
        for (spoken in listOf(true, false)) {
            val request = CloudSlowBrainProtocol.buildVoiceConversationRequestJson(
                "fixture", "你能做什么", ReasoningEffort.DEFAULT, "api.example.test",
                spokenReply = spoken, identity = conversationIdentity(true, "你能做什么"),
            )
            val system = ((StrictJsonCodec().parseObject(request)["messages"] as List<*>).first() as Map<*, *>)["content"]
            assertTrue(system is String && "无障碍在线，可控机" in system && "已注册能力：" in system)
        }
    }

    @Test
    fun developerDestinationsAreHiddenByDefaultAndThePickerOnlyOffersAttachments() {
        val defaults = MarsControlConfig()
        assertEquals(listOf(MainTab.SETTINGS), MainTab.drawerTabs(defaults))
        val developer = defaults.copy(developerToolsEnabled = true)
        assertEquals(
            setOf(MainTab.QUANT, MainTab.AUDIT, MainTab.WORKSTATION, MainTab.SANDBOX),
            MarsCapabilityCard.entries.map(MainTab::forCapability).toSet(),
        )
        for (card in MarsCapabilityCard.entries) {
            val destination = MainTab.forCapability(card)
            assertFalse(destination.isAvailable(defaults))
            assertTrue(destination in MainTab.drawerTabs(developer))
        }
        assertEquals(listOf("拍照", "选择图片", "选择文件"), ChatAttachmentPicker.entries.map { it.label })
        assertTrue(ChatAttachmentPicker.CAMERA.accepts("photo.jpg"))
        val camName = ChatAttachmentPicker.buildCameraFilename(nowMs = 1_700_000_000_000L, randomLetters = "abCD")
        assertTrue(Regex("^photo-[a-z]{4}-\\d{4}\\.jpg$").matches(camName), camName)
        assertEquals(camName, org.mobileagent.v2.kernel.SensitiveTextRedactor.redact(camName))
        assertTrue(ChatAttachmentPicker.IMAGE.accepts("image.JPG"))
        assertTrue(ChatAttachmentPicker.FILE.accepts("data.csv"))
        assertTrue(ChatAttachmentPicker.FILE.accepts("document.pdf"))
        assertTrue(ChatAttachmentPicker.FILE.accepts("report.docx"))
        assertFalse(ChatAttachmentPicker.FILE.accepts("installer.exe"))
        assertFalse(ChatAttachmentPicker.IMAGE.accepts("image.png.exe"))
    }

    @Test
    fun attachmentOnlyComposerSubmissionAndMultimodalWirePayload() {
        val draft = ComposerState(hasAttachment = true)
        assertEquals(TrailingAction.SEND, ComposerMorphMachine.visual(draft).trailing)
        val sent = ComposerMorphMachine.reduce(draft, ComposerEvent.TapTrailing)
        assertTrue(sent.effects.any { it is ComposerEffect.SubmitText && it.text.isEmpty() })
        assertFalse(sent.state.hasAttachment)
        val image = ChatAttachment.Image("photo.jpg", byteArrayOf(1, 2, 3), byteArrayOf(4))
        val raw = CloudSlowBrainProtocol.buildVoiceConversationRequestJson(
            "fixture", "", ReasoningEffort.DEFAULT, "api.example.test", spokenReply = false, attachment = image,
        )
        val streaming = StreamingChatRequest(raw, hasImage = true) {}
        val body = StrictJsonCodec().parseObject(streaming.body(includeUsage = true).decodeToString())
        val user = (body["messages"] as List<*>).last() as Map<*, *>
        val blocks = user["content"] as List<*>
        assertEquals("user", user["role"])
        assertEquals("text", (blocks[0] as Map<*, *>)["type"])
        assertEquals(mapOf("url" to "data:image/jpeg;base64,AQID"), (blocks[1] as Map<*, *>)["image_url"])
        assertTrue(StreamingChatRequest.unsupportedImage("This model does not support image_url"))
    }

    @Test
    fun checkoutAndAskUserExpandOnlyOnExternalScreensAndFreezeProgress() {
        val clarification = Mode1InterventionRequest.Clarification(2, "test.app", "还差 6 元起送，怎么处理？", listOf("换一家店"), "")
        assertNull(Mode1OverlayIntervention.forForeground(clarification, externalForeground = false, acknowledged = false))
        val expanded = checkNotNull(Mode1OverlayIntervention.forForeground(clarification, externalForeground = true, acknowledged = false))
        assertEquals(clarification.question, expanded.explanation)
        assertEquals(Mode1InterventionDecision.ClarificationAnswer("换一家店"), expanded.choices.single().decision)
        val summary = checkoutSummary(surface("order", "应付 ¥16.00"))
        val checkout = Mode1InterventionRequest.CheckoutReview(3, "test.app", summary.announcement)
        assertEquals("v2_mode1_intervention_v2", Mode1InterventionNotifier.CHANNEL_MODE1_INTERVENTION)
        assertTrue("¥16.00" in Mode1InterventionNotificationRouter.formatBody(checkout))
        val review = checkNotNull(Mode1OverlayIntervention.forForeground(checkout, externalForeground = true, acknowledged = false))
        assertEquals("允许下单", review.choices.single().label)
        assertEquals("取消", review.endLabel)

        var now = 0L
        val tracker = TaskProgressTracker(TaskProgressTracker.Template.FOOD_ORDER) { now }
        now += 2_000L
        tracker.completeMilestone(1)
        for (phase in listOf(TaskProgressTracker.Phase.ASK_USER, TaskProgressTracker.Phase.PAUSED_BY_USER, TaskProgressTracker.Phase.WAITING_L2)) {
            val paused = tracker.pause(phase)
            now += 30_000L
            assertEquals(paused, tracker.snapshot())
            assertTrue(paused.statusText().contains("约 "))
            tracker.resume()
        }
        assertEquals(25, tracker.snapshot().progressPercent)
    }

    @Test
    fun localOrderAndLoopBlockersSkipTheCloudPlanner() {
        for ((labels, pageText) in listOf(
            listOf("cart", "cart") to "还差 6 元起送",
            listOf("same", "same", "same") to "附近店铺",
            listOf("a", "b", "a", "b", "a", "b") to "附近店铺",
        )) {
            val planner = Mode1StallPlanner()
            var cloudCalls = 0
            val backend = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    cloudCalls++
                    return BrainResponse(
                        ActionProposal("fixture", "task", surface.captureId, deadlineNanos, ActionKind.TAP), TokenUsage(1, 1),
                    )
                }
            }
            var last: BrainResponse? = null
            for ((index, page) in labels.withIndex()) {
                if (index > 0) planner.noteExecuted("点击")
                last = planner.invoke(backend, surface(page, pageText), "prompt", 500)
            }
            val response = checkNotNull(last)
            assertEquals(labels.size - 1, cloudCalls)
            assertEquals(TokenUsage(0, 0), response.usage)
            val ask = checkNotNull(CloudSlowBrainProtocol.extractClarification(response))
            assertTrue(ask.options.isNotEmpty())
            if (pageText.contains("起送")) assertTrue("6元" in ask.question)
        }
    }

    private fun surface(id: String, label: String) = ObservedSurface(
        id, 10, ExecutionMode.MODE_1_ACCESSIBILITY, "test.app",
        viewportWidthPx = 200, viewportHeightPx = 200, isSecureFlagSuspected = false,
        nodes = listOf(PrunedNode("label", label, bounds = RectPx(0, 0, 100, 100))),
        surfaceFingerprint = id,
    )
}
