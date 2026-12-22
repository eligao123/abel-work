package org.mobileagent.v2.kernel.skill

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.skill.AssertionEvaluation
import org.mobileagent.v2.spi.skill.CapabilityCall
import org.mobileagent.v2.spi.skill.CapabilityDriver
import org.mobileagent.v2.spi.skill.CapabilityExecutionResult
import org.mobileagent.v2.spi.skill.MismatchAction
import org.mobileagent.v2.spi.skill.SkillAttachment
import org.mobileagent.v2.spi.skill.SkillAttachmentMeta
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillGateDecision
import org.mobileagent.v2.spi.skill.SkillGateVerdict
import org.mobileagent.v2.spi.skill.SkillGovernance
import org.mobileagent.v2.spi.skill.SkillLevel
import org.mobileagent.v2.spi.skill.SkillLifecycle
import org.mobileagent.v2.spi.skill.SkillOrigin
import org.mobileagent.v2.spi.skill.SkillRiskGatePort
import org.mobileagent.v2.spi.skill.SkillRiskTier
import org.mobileagent.v2.spi.skill.SkillSkeletonStep
import org.mobileagent.v2.spi.skill.SkillSlotSpec
import org.mobileagent.v2.spi.skill.SkillSpec
import org.mobileagent.v2.spi.skill.SkillStepAssertion
import org.mobileagent.v2.spi.skill.SkillTrustState
import org.mobileagent.v2.spi.skill.Tier0Index
import org.mobileagent.v2.spi.skill.Tier1Body
import java.nio.charset.StandardCharsets

class SkillMatcherAndRunnerTest {

    @Test
    fun matchesAcrossWorkstationAndGuiPriceDomainsAndDisclosesTier1AndTier2() {
        val registry = InMemorySkillRegistry()
        val wsSkill = SkillSpec(
            tier0 = Tier0Index(
                skillId = "ws.kotlin_patch_test",
                title = "Kotlin 补丁与单测",
                domain = SkillDomain.WORKSTATION,
                level = SkillLevel.L2_SKELETON,
                summary = "读取源码、打补丁并运行离线 Gradle 单测",
                triggerKeywords = listOf("gradle", "单测", "patch"),
                contextHints = listOf("repo:mobile-agent-v2"),
                requiresCapabilities = setOf("workstation.read_file", "workstation.apply_patch"),
            ),
            tier1 = Tier1Body(
                instructions = "优先使用 apply_patch 修改源码后运行离线单测",
                attachments = listOf(
                    SkillAttachmentMeta(
                        refId = "gradle_flags",
                        title = "Offline Gradle Flags",
                        sizeBytes = 21,
                        contentSha256 = SkillContentHasher.sha256Hex("--offline --no-daemon"),
                    ),
                ),
            ),
            governance = SkillGovernance(origin = SkillOrigin.AGENT_DISTILLED, lifecycle = SkillLifecycle.ACTIVE),
        )
        val guiPriceSkill = SkillSpec(
            tier0 = Tier0Index(
                skillId = "gui.price_compare",
                title = "电商跨店比价",
                domain = SkillDomain.GUI,
                level = SkillLevel.L2_SKELETON,
                summary = "按商品关键词搜索并比较各平台到手价",
                triggerKeywords = listOf("比价", "到手价", "商品"),
                contextHints = listOf("app:shopping"),
                requiresCapabilities = setOf("gui.search_price", "gui.open_item"),
            ),
            tier1 = Tier1Body(instructions = "搜索目标商品并提取价格，付款动作必须经 L2 审批"),
            governance = SkillGovernance(origin = SkillOrigin.USER_AUTHORED, lifecycle = SkillLifecycle.ACTIVE),
        )
        registry.putSkill(wsSkill)
        registry.putSkill(guiPriceSkill)
        val flagBytes = "--offline --no-daemon".toByteArray(StandardCharsets.UTF_8)
        registry.putAttachment(
            wsSkill.skillId,
            SkillAttachment(
                meta = wsSkill.tier1.attachments.single(),
                content = flagBytes,
            ),
        )

        val wsDriver = FakeWorkstationDriver()
        val guiDriver = FakeGuiDriver()
        val runner = SkillMatcherAndRunner(
            registry = registry,
            drivers = listOf(wsDriver, guiDriver),
            riskGate = allowAllExceptL2Gate(),
        )

        val allCaps = wsDriver.supportedCapabilities + guiDriver.supportedCapabilities
        val wsMatches = runner.match(
            SkillMatchRequest(
                userIntent = "帮我打 patch 然后跑 gradle 单测",
                domainHint = SkillDomain.WORKSTATION,
                contextHints = setOf("repo:mobile-agent-v2"),
                availableCapabilities = allCaps,
            ),
        )
        assertEquals("ws.kotlin_patch_test", wsMatches.first().spec.skillId)

        val guiMatches = runner.match(
            SkillMatchRequest(
                userIntent = "帮我做商品比价看到手价",
                domainHint = SkillDomain.GUI,
                contextHints = setOf("app:shopping"),
                availableCapabilities = allCaps,
            ),
        )
        assertEquals("gui.price_compare", guiMatches.first().spec.skillId)

        // Tail Tier 1 & Tier 2 disclosures
        val t1 = runner.discloseTier1(wsSkill.skillId) as Tier1DisclosureResult.Found
        assertTrue(t1.renderedTier1.contains("apply_patch"))
        val t2 = runner.discloseTier2(wsSkill.skillId, "gradle_flags") as Tier2AttachmentResult.Found
        assertEquals("--offline --no-daemon", t2.contentText)
    }

    @Test
    fun enforcesRiskGateInterceptionBeforeDriverExecutionForL2AndDeny() {
        val registry = InMemorySkillRegistry()
        val priceBuySkill = SkillSpec(
            tier0 = Tier0Index(
                skillId = "gui.price_and_checkout",
                title = "比价并下单",
                domain = SkillDomain.GUI,
                level = SkillLevel.L2_SKELETON,
                summary = "搜索比价并在结算前交由 L2 强审批",
                requiresCapabilities = setOf("gui.search_price", "gui.checkout"),
            ),
            tier1 = Tier1Body(
                instructions = "先比价再提交订单",
                slots = listOf(
                    SkillSlotSpec(name = "item", description = "商品名", required = true),
                    SkillSlotSpec(name = "pay_pin", description = "支付口令", required = true, sensitive = true),
                ),
                skeleton = listOf(
                    SkillSkeletonStep(
                        stepId = "s1_search",
                        domain = SkillDomain.GUI,
                        capability = "gui.search_price",
                        arguments = mapOf("query" to "{{item}}"),
                        declaredRisk = SkillRiskTier.L0_READ_ONLY,
                        assertion = SkillStepAssertion("contains", "PRICE_FOUND"),
                    ),
                    SkillSkeletonStep(
                        stepId = "s2_checkout",
                        domain = SkillDomain.GUI,
                        capability = "gui.checkout",
                        arguments = mapOf("item" to "{{item}}", "pin" to "{{pay_pin}}"),
                        declaredRisk = SkillRiskTier.L2_HIGH,
                    ),
                ),
            ),
            governance = SkillGovernance(origin = SkillOrigin.AGENT_DISTILLED, lifecycle = SkillLifecycle.ACTIVE),
        )
        registry.putSkill(priceBuySkill)

        val guiDriver = FakeGuiDriver()
        val runner = SkillMatcherAndRunner(
            registry = registry,
            drivers = listOf(guiDriver),
            riskGate = allowAllExceptL2Gate(),
        )

        // Missing sensitive slot fails closed before any execution
        val missingSlot = runner.runSkeleton(priceBuySkill.skillId, mapOf("item" to "降噪耳机"))
        assertEquals(SkillRunStatus.INVALID_SLOTS, missingSlot.status)
        assertTrue(guiDriver.executedCalls.isEmpty())

        // With valid slots: step 1 executes, step 2 MUST suspend at RiskGate without invoking gui.checkout
        val l2Result = runner.runSkeleton(
            skillId = priceBuySkill.skillId,
            slotValues = mapOf("item" to "降噪耳机", "pay_pin" to "998877"),
            nowEpochMs = 5_000L,
        )
        assertEquals(SkillRunStatus.SUSPENDED_FOR_L2_APPROVAL, l2Result.status)
        assertNotNull(l2Result.pendingL2Call)
        assertEquals("gui.checkout", l2Result.pendingL2Call?.capability)
        assertEquals(listOf("gui.search_price"), guiDriver.executedCalls.map { it.capability })

        // Hard DENY blocks execution immediately
        val denyRunner = SkillMatcherAndRunner(
            registry = registry,
            drivers = listOf(guiDriver),
            riskGate = object : SkillRiskGatePort {
                override fun check(call: CapabilityCall): SkillGateDecision = SkillGateDecision(
                    verdict = SkillGateVerdict.DENY,
                    effectiveRisk = SkillRiskTier.L2_HIGH,
                    reasonCode = "HARD_POLICY_DENY",
                    detail = "Denied in test",
                )
            },
        )
        val beforeCount = guiDriver.executedCalls.size
        val denied = denyRunner.runSkeleton(
            skillId = priceBuySkill.skillId,
            slotValues = mapOf("item" to "降噪耳机", "pay_pin" to "998877"),
        )
        assertEquals(SkillRunStatus.DENIED_BY_GATE, denied.status)
        assertEquals(beforeCount, guiDriver.executedCalls.size)
    }

    @Test
    fun routesAllThreeOnMismatchStrategiesAndIncrementsConsecutiveMismatches() {
        val registry = InMemorySkillRegistry()
        val wsDriver = FakeWorkstationDriver(failStepIds = setOf("s1_fail"))
        val runner = SkillMatcherAndRunner(
            registry = registry,
            drivers = listOf(wsDriver),
            riskGate = allowAllExceptL2Gate(),
        )

        // 1. DEGRADE_TO_PLANNER
        val degradeSkill = mismatchSkill("ws.degrade", MismatchAction.DEGRADE_TO_PLANNER)
        registry.putSkill(degradeSkill)
        val res1 = runner.runSkeleton(degradeSkill.skillId, nowEpochMs = 100L)
        assertEquals(SkillRunStatus.DEGRADED_TO_PLANNER, res1.status)
        assertEquals(1, res1.stepOutcomes.size)
        assertEquals(1, registry.getSkill(degradeSkill.skillId)?.telemetry?.consecutiveMismatches)

        // 2. HALT_FOR_USER
        val haltSkill = mismatchSkill("ws.halt", MismatchAction.HALT_FOR_USER)
        registry.putSkill(haltSkill)
        val res2 = runner.runSkeleton(haltSkill.skillId, nowEpochMs = 200L)
        assertEquals(SkillRunStatus.HALTED_FOR_USER, res2.status)
        assertEquals(1, res2.stepOutcomes.size)
        assertEquals(1, registry.getSkill(haltSkill.skillId)?.telemetry?.consecutiveMismatches)

        // 3. SKIP_AND_MARK -> skips failing step, marks it, executes step 2, increments mismatch counter
        val skipSkill = mismatchSkill("ws.skip", MismatchAction.SKIP_AND_MARK)
        registry.putSkill(skipSkill)
        val res3 = runner.runSkeleton(skipSkill.skillId, nowEpochMs = 300L)
        assertEquals(SkillRunStatus.COMPLETED, res3.status)
        assertEquals(listOf("s1_fail"), res3.skippedStepIds)
        assertEquals(2, res3.stepOutcomes.size)
        assertTrue(res3.stepOutcomes[0].skippedAndMarked)
        assertTrue(res3.stepOutcomes[1].assertionEvaluation?.passed == true)
        assertEquals(1, registry.getSkill(skipSkill.skillId)?.telemetry?.consecutiveMismatches)
    }

    private fun mismatchSkill(skillId: String, action: MismatchAction): SkillSpec = SkillSpec(
        tier0 = Tier0Index(
            skillId = skillId,
            title = "Mismatch Test $skillId",
            domain = SkillDomain.WORKSTATION,
            level = SkillLevel.L2_SKELETON,
            summary = "Tests on_mismatch routing",
            requiresCapabilities = setOf("workstation.read_file", "workstation.run_command"),
        ),
        tier1 = Tier1Body(
            instructions = "run two steps",
            skeleton = listOf(
                SkillSkeletonStep(
                    stepId = "s1_fail",
                    domain = SkillDomain.WORKSTATION,
                    capability = "workstation.run_command",
                    arguments = mapOf("command" to "check_precondition"),
                    declaredRisk = SkillRiskTier.L1_LOW,
                    assertion = SkillStepAssertion("exit_code", "0"),
                    onMismatch = action,
                ),
                SkillSkeletonStep(
                    stepId = "s2_next",
                    domain = SkillDomain.WORKSTATION,
                    capability = "workstation.read_file",
                    arguments = mapOf("path" to "README.md"),
                    declaredRisk = SkillRiskTier.L0_READ_ONLY,
                    assertion = SkillStepAssertion("non_empty", "true"),
                    onMismatch = MismatchAction.DEGRADE_TO_PLANNER,
                ),
            ),
        ),
        governance = SkillGovernance(
            origin = SkillOrigin.AGENT_DISTILLED,
            trustState = SkillTrustState.TRUSTED,
            lifecycle = SkillLifecycle.ACTIVE,
        ),
    )

    private fun allowAllExceptL2Gate(): SkillRiskGatePort = object : SkillRiskGatePort {
        override fun check(call: CapabilityCall): SkillGateDecision {
            if (call.declaredRisk == SkillRiskTier.L2_HIGH || call.capability == "gui.checkout") {
                return SkillGateDecision(
                    verdict = SkillGateVerdict.REQUIRE_L2_APPROVAL,
                    effectiveRisk = SkillRiskTier.L2_HIGH,
                    reasonCode = "L2_REQUIRED",
                    detail = "High risk capability requires human approval",
                )
            }
            return SkillGateDecision(
                verdict = SkillGateVerdict.ALLOW,
                effectiveRisk = call.declaredRisk,
                reasonCode = "L0_L1_ALLOWED",
                detail = "Allowed",
            )
        }
    }

    private class FakeWorkstationDriver(
        private val failStepIds: Set<String> = emptySet(),
    ) : CapabilityDriver {
        override val domain: SkillDomain = SkillDomain.WORKSTATION
        override val supportedCapabilities: Set<String> = setOf(
            "workstation.read_file",
            "workstation.apply_patch",
            "workstation.run_command",
        )
        val executedCalls = mutableListOf<CapabilityCall>()

        override fun execute(call: CapabilityCall): CapabilityExecutionResult {
            executedCalls += call
            if (call.stepId in failStepIds) {
                return CapabilityExecutionResult(success = false, output = "exit=1", errorCode = "EXIT_1")
            }
            return CapabilityExecutionResult(success = true, output = "OK:${call.capability}")
        }

        override fun evaluateAssertion(
            assertion: SkillStepAssertion,
            call: CapabilityCall,
            result: CapabilityExecutionResult,
        ): AssertionEvaluation = when (assertion.assertionType) {
            "exit_code" -> AssertionEvaluation(result.success, if (result.success) "exit=0" else "exit!=0")
            "non_empty" -> AssertionEvaluation(result.output.isNotEmpty(), "len=${result.output.length}")
            else -> AssertionEvaluation(result.success, "default")
        }
    }

    private class FakeGuiDriver : CapabilityDriver {
        override val domain: SkillDomain = SkillDomain.GUI
        override val supportedCapabilities: Set<String> = setOf(
            "gui.search_price",
            "gui.open_item",
            "gui.checkout",
        )
        val executedCalls = mutableListOf<CapabilityCall>()

        override fun execute(call: CapabilityCall): CapabilityExecutionResult {
            executedCalls += call
            return CapabilityExecutionResult(success = true, output = "PRICE_FOUND:299")
        }

        override fun evaluateAssertion(
            assertion: SkillStepAssertion,
            call: CapabilityCall,
            result: CapabilityExecutionResult,
        ): AssertionEvaluation = when (assertion.assertionType) {
            "contains" -> AssertionEvaluation(
                passed = result.output.contains(assertion.expected),
                detail = "output=${result.output}",
            )
            else -> AssertionEvaluation(result.success, "default")
        }
    }
}
