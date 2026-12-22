package org.mobileagent.v2.app

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.DehydrationFirewall
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.kernel.EcdsaP256TokenSigner
import org.mobileagent.v2.kernel.EcdsaP256TokenVerifier
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.InputActuator
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.ScreenObserver
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.spi.WindowSecurityState

class Mode1TaskReporterAndPromptTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `g1 voice reporter suppresses startup noise throttles rapid app switches and always announces critical events`() {
        var nowMs = 10_000L
        var canSpeak = true
        val spoken = mutableListOf<String>()
        val reporter = ThrottledMode1VoiceReporter(
            speak = { spoken += it },
            canSpeak = { canSpeak },
            nowMillis = { nowMs },
            minProgressIntervalMs = 5_000L,
            suppressInitialStartedAnnouncement = true,
        )

        // Started updates clock silently when suppressInitialStartedAnnouncement=true.
        reporter.onEvent(Mode1TaskEvent.Started("打开美团点咖啡"))
        assertTrue(spoken.isEmpty())

        // Rapid entry within 5s is throttled.
        nowMs += 2_000L
        reporter.onEvent(Mode1TaskEvent.TargetAppEntered(1, "com.sankuai.meituan"))
        assertTrue(spoken.isEmpty())

        // After >= 5s interval, announces mapped app name once.
        nowMs += 3_500L
        reporter.onEvent(Mode1TaskEvent.TargetAppEntered(2, "com.sankuai.meituan"))
        assertEquals(listOf("已进入 美团，正在继续操作。"), spoken)

        // Same package again even after 10s is deduplicated.
        nowMs += 10_000L
        reporter.onEvent(Mode1TaskEvent.TargetAppEntered(3, "com.sankuai.meituan"))
        assertEquals(1, spoken.size)

        // Switching to a new package after cooldown announces it.
        reporter.onEvent(Mode1TaskEvent.TargetAppEntered(4, "com.tencent.mm"))
        assertEquals(2, spoken.size)
        assertEquals("已进入 微信，正在继续操作。", spoken.last())

        // Critical clarification bypasses cooldown and redacts secrets.
        nowMs += 500L
        reporter.onEvent(
            Mode1TaskEvent.ClarificationRequested(
                step = 5,
                question = "选择哪位张三 Bearer supersecret999",
                options = listOf("张三(同事)", "张三(家人)"),
            ),
        )
        assertTrue(spoken.last().startsWith("需要您确认：选择哪位张三 [已脱敏]"))
        assertFalse("supersecret999" in spoken.last())
        assertTrue("张三(同事)，张三(家人)" in spoken.last())

        // Critical payment auth bypasses cooldown immediately.
        reporter.onEvent(Mode1TaskEvent.PaymentAuthRequired(6, "com.tencent.mm", "检测到指纹验证"))
        assertEquals("已到达支付或身份认证界面，已暂停自动点击，请您本人完成指纹或密码验证。", spoken.last())

        // Emergency stop halt must stay completely silent.
        val countBeforeStop = spoken.size
        reporter.onEvent(Mode1TaskEvent.Halted(6, "HALTED_USER_KILL", emergencyKilled = true))
        assertEquals(countBeforeStop, spoken.size)

        // Normal timeout halt and completion speak clearly.
        reporter.onEvent(Mode1TaskEvent.Halted(6, Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT, emergencyKilled = false))
        assertEquals("等待您确认超时，任务已安全暂停。", spoken.last())

        reporter.onEvent(Mode1TaskEvent.Completed(7, "已确认支付"))
        assertEquals("任务已完成：已确认支付", spoken.last())

        // When audio channel cannot speak (e.g., voice call active), reporter emits nothing.
        canSpeak = false
        val beforeMute = spoken.size
        reporter.onEvent(Mode1TaskEvent.PaymentAuthRequired(8, "com.tencent.mm", "指纹验证"))
        assertEquals(beforeMute, spoken.size)
    }

    @Test
    fun `g2 prompt preserves static prefix byte-stability across app changes and retains SURFACE_DATA fence under compression`() {
        val firewall = DehydrationFirewall()
        val nodes = (1..25).map { idx ->
            PrunedNode(
                nodeId = "n$idx",
                text = "商品列表项第 ${idx} 号 商品名称超长描述用于模拟真实屏幕节点文本内容",
                className = "android.widget.TextView",
                bounds = RectPx(0, idx * 40, 1080, idx * 40 + 36),
                clickable = idx % 2 == 0,
            )
        }
        val surfaceA = ObservedSurface(
            captureId = "cap-a",
            monotonicNanos = 100L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2400,
            isSecureFlagSuspected = false,
            nodes = nodes,
            surfaceFingerprint = "fp-a",
        )
        val surfaceB = surfaceA.copy(captureId = "cap-b", packageName = "com.eg.android.AlipayGphone", surfaceFingerprint = "fp-b")
        val sliceA = firewall.dehydrate(surfaceA)
        val sliceB = firewall.dehydrate(surfaceB)

        val promptA = CloudSlowBrainProtocol.prompt(
            taskGoal = "点一杯冰美式",
            actionHistory = listOf("step=1 action=TAP target=首页 outcome=SUCCESS"),
            dehydrated = sliceA,
            packageName = surfaceA.packageName,
            viewportWidthPx = surfaceA.viewportWidthPx,
            viewportHeightPx = surfaceA.viewportHeightPx,
            fastBrainCapabilitySummary = "rule_v2",
            earlierSummary = "folded_steps=2 apps=com.android.launcher",
            guardrailHint = "steps_left=59 tokens_used=100/24000",
            remainingTokenBudget = 20_000L,
        )
        val promptB = CloudSlowBrainProtocol.prompt(
            taskGoal = "点一杯冰美式",
            actionHistory = listOf("step=1 action=TAP target=首页 outcome=SUCCESS"),
            dehydrated = sliceB,
            packageName = surfaceB.packageName,
            viewportWidthPx = surfaceB.viewportWidthPx,
            viewportHeightPx = surfaceB.viewportHeightPx,
            fastBrainCapabilitySummary = "rule_v2",
            earlierSummary = "folded_steps=2 apps=com.android.launcher",
            guardrailHint = "steps_left=59 tokens_used=100/24000",
            remainingTokenBudget = 20_000L,
        )

        // Verify strict 3-stage ordering.
        val idxCap = promptA.indexOf("FAST_BRAIN_CAPABILITIES ")
        val idxGoal = promptA.indexOf("TASK_GOAL\n")
        val idxEarlier = promptA.indexOf("EARLIER_SUMMARY\n")
        val idxHistory = promptA.indexOf("RECENT_ACTION_HISTORY\n")
        val idxMeta = promptA.indexOf("SURFACE_META ")
        val idxGuard = promptA.indexOf("GUARDRAIL_META ")
        val idxFence = promptA.indexOf("<SURFACE_DATA_${sliceA.nonce}>")
        assertTrue(idxCap == 0 && idxCap < idxGoal && idxGoal < idxEarlier && idxEarlier < idxHistory)
        assertTrue(idxHistory < idxMeta && idxMeta < idxGuard && idxGuard < idxFence)

        // Everything before SURFACE_META is byte-for-byte identical when packageName changes!
        assertEquals(
            promptA.substring(0, idxMeta),
            promptB.substring(0, promptB.indexOf("SURFACE_META ")),
        )

        // Tight budget triggers in-fence compression while preserving exact nonce delimiters!
        val tightPrompt = CloudSlowBrainProtocol.prompt(
            taskGoal = "点一杯冰美式",
            actionHistory = listOf("step=1 action=TAP target=首页 outcome=SUCCESS"),
            dehydrated = sliceA,
            packageName = surfaceA.packageName,
            viewportWidthPx = surfaceA.viewportWidthPx,
            viewportHeightPx = surfaceA.viewportHeightPx,
            fastBrainCapabilitySummary = "rule_v2",
            earlierSummary = "folded_steps=2 apps=com.android.launcher",
            guardrailHint = "steps_left=2 tokens_used=23600/24000",
            remainingTokenBudget = 300L,
        )
        assertTrue("<SURFACE_DATA_${sliceA.nonce}>" in tightPrompt)
        assertTrue("</SURFACE_DATA_${sliceA.nonce}>" in tightPrompt)
        assertFalse("android.widget." in tightPrompt)
        assertTrue("[TRUNCATED_TAIL_NODES]" in tightPrompt)
        assertTrue(tightPrompt.length < promptA.length)
    }

    @Test
    fun `orchestrator emits milestone events and folds older steps beyond 5 into EARLIER_SUMMARY`() {
        val dbFile = directory.resolve("g1g2.sqlite").toString()
        val store = JdbcSqliteStore.open(dbFile)
        try {
            var now = 1_000_000L
            val clock = object : Clock {
                override fun monotonicNanos(): Long = now
            }
            val keys = EcdsaP256TokenVerifier.generateKeyPair()
            val ledger = DurableActionLedger(store, clock, EcdsaP256TokenVerifier(keys.public))
            val budget = BudgetAndUsageGuard(store, 50_000, 30, 50_000, 30, clock)
            val audit = AuditLogStore(store)
            val bus = EmergencyStopBus()
            val events = mutableListOf<Mode1TaskEvent>()
            val prompts = mutableListOf<String>()

            fun makeSurface(step: Int, pkg: String = "com.sankuai.meituan"): ObservedSurface = ObservedSurface(
                captureId = "cap-$step",
                monotonicNanos = now,
                mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                packageName = pkg,
                viewportWidthPx = 1080,
                viewportHeightPx = 2400,
                isSecureFlagSuspected = false,
                nodes = listOf(
                    PrunedNode("btn-$step", text = "下一步 $step", bounds = RectPx(10, 10, 300, 100), clickable = true),
                    PrunedNode("hdr-$step", text = "标题 $step", bounds = RectPx(10, 120, 400, 200)),
                ),
                surfaceFingerprint = "fp-$step",
                windowSecurityState = WindowSecurityState.UNKNOWN,
            )

            var currentStepSurface = makeSurface(1)
            val controller = AntiDowngradeSessionController.mode1(
                object : ScreenObserver {
                    override fun observe(): ObservedSurface = currentStepSurface
                },
                object : InputActuator {
                    override fun execute(proposal: ActionProposal): ActionExecutionResult = ActionExecutionResult(true)
                },
            )
            bus.bindSession(controller)

            var captureCounter = 0
            var brainCalls = 0
            val orch = Mode1TaskOrchestrator(
                captureProvider = SurfaceCaptureProvider {
                    captureCounter++
                    val s = makeSurface((captureCounter + 1) / 2)
                    currentStepSurface = s
                    Mode1Capture(s, "ok".toByteArray())
                },
                slowBrain = object : SlowBrainBackend {
                    override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                        brainCalls++
                        prompts += prompt
                        val done = brainCalls >= 7
                        return BrainResponse(
                            proposal = ActionProposal(
                                actionId = "act-$brainCalls",
                                sessionId = "s-fold",
                                captureId = surface.captureId,
                                monotonicDeadlineNanos = now + 5_000_000_000L,
                                actionKind = if (done) ActionKind.UNKNOWN else ActionKind.TAP,
                                nodeId = if (done) null else surface.nodes.first().nodeId,
                                expectedSurfaceFingerprint = surface.surfaceFingerprint,
                            ),
                            usage = TokenUsage(5, 3),
                            done = done,
                            summary = if (done) "多步完成" else null,
                        )
                    }
                },
                budgetGuard = budget,
                session = controller,
                ledger = ledger,
                gate2 = Gate2ActionVerifier(clock),
                approval = L2ApprovalProvider { sessionId, proposal, hash, _ ->
                    val token = DurableActionLedger.signCanonical(
                        EcdsaP256TokenSigner(keys.private),
                        sessionId,
                        proposal.actionId,
                        currentStepSurface.surfaceFingerprint,
                        hash,
                        proposal.monotonicDeadlineNanos,
                    )
                    L2ApprovalResult.approved(token, L2AuthMethod.BIOMETRIC)
                },
                emergencyKilled = bus::isKilled,
                clock = clock,
                auditLog = audit,
                sleep = { delay -> now += delay * 1_000_000L },
                ownPackageName = "org.mobileagent.v2.app",
                onTaskEvent = { events += it },
            )

            val res = orch.run("t-fold", "完成多步点单", maxSteps = 10, sessionId = "s-fold")
            assertTrue(res.completed)
            assertEquals(7, brainCalls)
            // Steps 1..5 fit in MAX_ACTION_HISTORY=5; step 6 has 5 items; step 7 evicts step 1 -> folded_steps=1!
            assertFalse("EARLIER_SUMMARY" in prompts[0])
            assertTrue("EARLIER_SUMMARY\nfolded_steps=1 apps=com.sankuai.meituan" in prompts[6])
            assertTrue("GUARDRAIL_META steps_left=" in prompts[6])
            assertTrue(events.first() is Mode1TaskEvent.Started)
            assertEquals(1, events.count { it is Mode1TaskEvent.TargetAppEntered })
            assertTrue(events.last() is Mode1TaskEvent.Completed)
        } finally {
            store.close()
        }
    }
}
