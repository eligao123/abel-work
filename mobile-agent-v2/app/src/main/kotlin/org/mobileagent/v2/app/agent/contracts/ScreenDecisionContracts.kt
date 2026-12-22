package org.mobileagent.v2.app.agent.contracts

data class ScreenOption(
    val index: Int,
    val label: String,
    val nodeId: String,
    val tags: List<String> = emptyList(),
)

data class ScreenDecisionProposal(
    val screenSummary: String,
    val options: List<ScreenOption>,
    val recommendedIndex: Int?,
    val spokenQuestion: String,
)

interface ScreenDecisionAdvisor {
    fun propose(
        dehydratedScreenText: String,
        habitHints: List<String>,
        worldAdvice: WorldModelAdvice? = null,
    ): ScreenDecisionProposal?
}
