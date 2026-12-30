package org.mobileagent.v2.app

/**
 * Pure-Kotlin gate deciding when the slow cloud pre-planner LLM call can be skipped cleanly
 * because the target app is already known/pre-launched and the user gave an explicit single-app rule.
 */
internal object Mode1PrePlannerPolicy {
    private val MULTI_APP_COMPARISON_REGEX = Regex(
        "对比|比价|多个平台|多平台|分别|同时看|哪个平台更便宜|比较一下",
    )
    private val EXPLICIT_SINGLE_APP_RULE_REGEX = Regex(
        "选品规则|直接搜|不用追问|不要追问|加入.{0,8}购物车|确认订单页|只打开|在.{1,10}(?:里|中|上)(?:搜索|搜|打开|查找)",
    )

    fun shouldSkipPrePlanner(
        goal: String,
        preLaunchedPackage: String?,
        hasFastAppTarget: Boolean,
    ): Boolean {
        val trimmed = goal.trim()
        if (trimmed.isEmpty()) return false
        if (preLaunchedPackage.isNullOrBlank() && !hasFastAppTarget) return false
        if (MULTI_APP_COMPARISON_REGEX.containsMatchIn(trimmed)) return false
        return EXPLICIT_SINGLE_APP_RULE_REGEX.containsMatchIn(trimmed)
    }
}
