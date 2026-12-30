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
    val noOpWarning: String? = null,
    val confidence: Float = 0f,
)

data class CasDecisionTriple(
    val stateHash: String,
    val userAction: String,
    val deltaNextStateHash: String,
    val timestampMs: Long,
    val riskTag: TransitionRisk = TransitionRisk.LOW,
    val appVersionCode: Long = 0L,
    val surfaceChanged: Boolean = true,
)

interface WorldModelHook {
    fun advise(stateHash: String, candidateOptions: List<String>): WorldModelAdvice

    fun advise(
        stateHash: String,
        candidateOptions: List<String>,
        lastStateHash: String? = null,
        lastAction: String? = null,
        appVersionCode: Long = 0L,
    ): WorldModelAdvice = advise(stateHash, candidateOptions)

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