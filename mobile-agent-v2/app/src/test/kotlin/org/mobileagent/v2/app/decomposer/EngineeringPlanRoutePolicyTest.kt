package org.mobileagent.v2.app.decomposer

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class EngineeringPlanRoutePolicyTest {
    @Test
    fun explicitPlanRequiresGoalAndNeverFallsThroughOnEmptyBody() {
        assertEquals(
            EngineeringPlanRoutePolicy.ExplicitPlanResult.Goal("整理日志，然后归档报告"),
            EngineeringPlanRoutePolicy.parseExplicitPlan("  /plan 整理日志，然后归档报告  "),
        )
        assertTrue(EngineeringPlanRoutePolicy.parseExplicitPlan("/plan") is EngineeringPlanRoutePolicy.ExplicitPlanResult.Error)
        assertTrue(EngineeringPlanRoutePolicy.parseExplicitPlan("/plan   ") is EngineeringPlanRoutePolicy.ExplicitPlanResult.Error)
        assertSame(EngineeringPlanRoutePolicy.ExplicitPlanResult.NotPlanCommand,
            EngineeringPlanRoutePolicy.parseExplicitPlan("/planner something"))
    }

    @Test
    fun decomposesOnlyClearlyMultiStepGoals() {
        assertTrue(EngineeringPlanRoutePolicy.shouldDecompose("请先检查现有配置，然后修复问题，最后验证改动并整理结果，确保过程安全、步骤完整，而且每一步的结果都要记录清楚。"))
        assertTrue(EngineeringPlanRoutePolicy.shouldDecompose("请完成以下事项：1. 检查配置是否完整并记录原因 2. 修复发现的问题并说明改动 3. 验证改动是否符合预期"))
        assertFalse(EngineeringPlanRoutePolicy.shouldDecompose("请帮我检查一下配置。"))
        assertFalse(EngineeringPlanRoutePolicy.shouldDecompose("先检查一下配置"))
    }
}
