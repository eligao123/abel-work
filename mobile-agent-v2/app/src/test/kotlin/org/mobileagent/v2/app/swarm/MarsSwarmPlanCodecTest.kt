package org.mobileagent.v2.app.swarm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.model.ModelCapability
import org.mobileagent.v2.app.model.ModelTier
import org.mobileagent.v2.app.variant.VariantRiskCap
import org.mobileagent.v2.app.variant.VariantToolPolicy

class MarsSwarmPlanCodecTest {

    @Test
    fun parsesValidDagPlanAndForciblyPrunesNonReadOnlyTools() {
        val raw = """
            {
              "shouldUseSwarm": true,
              "goalSummary": "多角度对比架构方案与成本",
              "roles": [
                {
                  "roleId": "arch-analyst",
                  "displayRole": "架构分析",
                  "objective": "分析系统扩展性与耦合度",
                  "preferredTier": "balanced",
                  "requiredCapabilities": ["code"],
                  "requestedTools": ["run_audited_node_command", "compare_product_prices", "unknown_shell_exec"],
                  "dependsOn": [],
                  "maxOutputChars": 900
                },
                {
                  "roleId": "cost-reviewer",
                  "displayRole": "成本审校",
                  "objective": "基于架构结论评估资源成本与风险",
                  "preferredTier": "deep_reasoning",
                  "requiredCapabilities": ["long_context"],
                  "requestedTools": ["run_audited_node_command"],
                  "dependsOn": ["arch-analyst"]
                }
              ],
              "aggregationHint": "合并架构与成本结论并给出推荐方案"
            }
        """.trimIndent()

        val plan = MarsSwarmPlanCodec.decodeStrict(raw)
        assertTrue(plan.shouldUseSwarm)
        assertEquals(2, plan.roles.size)

        val arch = plan.roles[0]
        assertEquals(ModelTier.BALANCED, arch.preferredTier)
        assertEquals(VariantRiskCap.READ_ONLY, arch.maxRiskCap)
        // run_audited_node_command & unknown_shell_exec are forcibly stripped; only READ_ONLY tool remains.
        assertEquals(setOf(VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES), arch.requestedTools)
        assertTrue(ModelCapability.TOOLS in arch.requiredCapabilities)
        assertTrue(ModelCapability.CODE in arch.requiredCapabilities)

        val reviewer = plan.roles[1]
        assertEquals(ModelTier.DEEP_REASONING, reviewer.preferredTier)
        assertTrue(reviewer.requestedTools.isEmpty())
        assertEquals(listOf("arch-analyst"), reviewer.dependsOn)

        val waves = MarsSwarmPlanCodec.topologicalWaves(plan.roles)
        assertEquals(2, waves.size)
        assertEquals(listOf("arch-analyst"), waves[0].map { it.roleId })
        assertEquals(listOf("cost-reviewer"), waves[1].map { it.roleId })
    }

    @Test
    fun rejectsUnknownFieldsAndExcessiveRoleCount() {
        val unknownFieldJson = """
            {
              "shouldUseSwarm": false,
              "goalSummary": "直答",
              "roles": [],
              "extraField": "forbidden"
            }
        """.trimIndent()
        val unknownErr = assertThrows(SwarmPlanSchemaException::class.java) {
            MarsSwarmPlanCodec.decodeStrict(unknownFieldJson)
        }
        assertEquals("UNKNOWN_FIELD", unknownErr.code)

        val fiveRolesJson = """
            {
              "shouldUseSwarm": true,
              "goalSummary": "超限角色",
              "roles": [
                {"roleId": "r1", "displayRole": "R1", "objective": "obj1"},
                {"roleId": "r2", "displayRole": "R2", "objective": "obj2"},
                {"roleId": "r3", "displayRole": "R3", "objective": "obj3"},
                {"roleId": "r4", "displayRole": "R4", "objective": "obj4"},
                {"roleId": "r5", "displayRole": "R5", "objective": "obj5"}
              ]
            }
        """.trimIndent()
        val countErr = assertThrows(SwarmPlanSchemaException::class.java) {
            MarsSwarmPlanCodec.decodeStrict(fiveRolesJson, SwarmBudget(maxRoles = 4))
        }
        assertEquals("TOO_MANY_ROLES", countErr.code)
    }

    @Test
    fun rejectsSelfDependencyCyclesAndSecrets() {
        val selfCycleJson = """
            {
              "shouldUseSwarm": true,
              "goalSummary": "自依赖",
              "roles": [
                {"roleId": "r1", "displayRole": "R1", "objective": "obj1", "dependsOn": ["r1"]},
                {"roleId": "r2", "displayRole": "R2", "objective": "obj2"}
              ]
            }
        """.trimIndent()
        val selfErr = assertThrows(SwarmPlanSchemaException::class.java) {
            MarsSwarmPlanCodec.decodeStrict(selfCycleJson)
        }
        assertEquals("DAG_CYCLE_DETECTED", selfErr.code)

        val multiCycleJson = """
            {
              "shouldUseSwarm": true,
              "goalSummary": "互环依赖",
              "roles": [
                {"roleId": "r1", "displayRole": "R1", "objective": "obj1", "dependsOn": ["r2"]},
                {"roleId": "r2", "displayRole": "R2", "objective": "obj2", "dependsOn": ["r3"]},
                {"roleId": "r3", "displayRole": "R3", "objective": "obj3", "dependsOn": ["r1"]}
              ]
            }
        """.trimIndent()
        val cycleErr = assertThrows(SwarmPlanSchemaException::class.java) {
            MarsSwarmPlanCodec.decodeStrict(multiCycleJson)
        }
        assertEquals("DAG_CYCLE_DETECTED", cycleErr.code)

        val secretJson = """
            {
              "shouldUseSwarm": true,
              "goalSummary": "泄露凭据",
              "roles": [
                {"roleId": "r1", "displayRole": "R1", "objective": "使用 Authorization: Bearer sk-secret-token-123456 执行"},
                {"roleId": "r2", "displayRole": "R2", "objective": "总结结果"}
              ]
            }
        """.trimIndent()
        val secretErr = assertThrows(SwarmPlanSchemaException::class.java) {
            MarsSwarmPlanCodec.decodeStrict(secretJson)
        }
        assertEquals("SECRET_REJECTED", secretErr.code)
        assertFalse(secretErr.message!!.contains("sk-secret-token-123456"))
    }

    @Test
    fun parsesWorkerAliasesAndReasoningEffortAndRejectsInvalidOnes() {
        val validSingleTurn = """
            {
              "shouldUseSwarm": false,
              "goalSummary": "单轮点将",
              "roles": [],
              "singleTurnWorkerAlias": "deep-pro.1",
              "singleTurnReasoningEffort": "MEDIUM"
            }
        """.trimIndent()
        val parsedSingle = MarsSwarmPlanCodec.decodeStrict(validSingleTurn)
        assertFalse(parsedSingle.shouldUseSwarm)
        assertEquals("deep-pro.1", parsedSingle.singleTurnWorkerAlias)
        assertEquals(ReasoningEffort.MEDIUM, parsedSingle.singleTurnReasoningEffort)

        val validSwarm = """
            {
              "shouldUseSwarm": true,
              "goalSummary": "按花名册点将",
              "roles": [
                {"roleId": "r1", "displayRole": "R1", "objective": "obj1", "preferredWorkerAlias": "fast-1", "reasoningEffort": "NONE"},
                {"roleId": "r2", "displayRole": "R2", "objective": "obj2", "preferredWorkerAlias": "deep-1", "reasoningEffort": "HIGH"}
              ]
            }
        """.trimIndent()
        val parsedSwarm = MarsSwarmPlanCodec.decodeStrict(validSwarm)
        assertEquals("fast-1", parsedSwarm.roles[0].preferredWorkerAlias)
        assertEquals(ReasoningEffort.NONE, parsedSwarm.roles[0].reasoningEffort)
        assertEquals("deep-1", parsedSwarm.roles[1].preferredWorkerAlias)
        assertEquals(ReasoningEffort.HIGH, parsedSwarm.roles[1].reasoningEffort)

        val urlAliasJson = """
            {
              "shouldUseSwarm": false,
              "goalSummary": "非法URL别名",
              "roles": [],
              "singleTurnWorkerAlias": "https://evil.test/v1"
            }
        """.trimIndent()
        assertThrows(SwarmPlanSchemaException::class.java) {
            MarsSwarmPlanCodec.decodeStrict(urlAliasJson)
        }

        val badEffortJson = """
            {
              "shouldUseSwarm": false,
              "goalSummary": "非法思考深度",
              "roles": [],
              "singleTurnReasoningEffort": "ULTRA_EXTREME"
            }
        """.trimIndent()
        assertThrows(SwarmPlanSchemaException::class.java) {
            MarsSwarmPlanCodec.decodeStrict(badEffortJson)
        }
    }
}
