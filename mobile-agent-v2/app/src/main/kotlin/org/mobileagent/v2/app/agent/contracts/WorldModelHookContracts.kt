package org.mobileagent.v2.app.agent.contracts

enum class TransitionRisk {
    LOW,
    HIGH_RISK_GATE2,
    UNEXPECTED_POPUP,
}

data class WorldModelAdvice(
    val isDeterministicSkip: Boolean,
    val surpriseScore: Float,
    val predictedRisk: TransitionRisk,
    val shortHint: String? = null,
)

data class CasDecisionTriple(
    val stateHash: String,
    val userAction: String,
    val deltaNextStateHash: String,
    val timestampMs: Long,
)

interface WorldModelHook {
    fun advise(stateHash: String, candidateOptions: List<String>): WorldModelAdvice
    fun recordDecision(triple: CasDecisionTriple)
}

object NoOpWorldModelHook : WorldModelHook {
    override fun advise(stateHash: String, candidateOptions: List<String>): WorldModelAdvice =
        WorldModelAdvice(
            isDeterministicSkip = false,
            surpriseScore = 0f,
            predictedRisk = TransitionRisk.LOW,
        )

    override fun recordDecision(triple: CasDecisionTriple) {}
}
