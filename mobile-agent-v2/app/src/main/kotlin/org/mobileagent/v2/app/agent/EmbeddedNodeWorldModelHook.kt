package org.mobileagent.v2.app.agent

import org.mobileagent.v2.app.agent.contracts.CasDecisionTriple
import org.mobileagent.v2.app.agent.contracts.TransitionRisk
import org.mobileagent.v2.app.agent.contracts.WorldModelAdvice
import org.mobileagent.v2.app.agent.contracts.WorldModelHook
import org.mobileagent.v2.app.node.EmbeddedNodeClient

internal class EmbeddedNodeWorldModelHook(
    private val client: EmbeddedNodeClient,
) : WorldModelHook {
    override fun advise(stateHash: String, candidateOptions: List<String>): WorldModelAdvice =
        advise(stateHash, candidateOptions, lastStateHash = null, lastAction = null, appVersionCode = 0L)

    override fun advise(
        stateHash: String,
        candidateOptions: List<String>,
        lastStateHash: String?,
        lastAction: String?,
        appVersionCode: Long,
    ): WorldModelAdvice =
        runCatching {
            client.adviseWorldModel(stateHash, candidateOptions, lastStateHash, lastAction)
        }.getOrNull()
            ?: WorldModelAdvice(
                isDeterministicSkip = false,
                surpriseScore = 0f,
                predictedRisk = TransitionRisk.LOW,
            )

    override fun recordDecision(triple: CasDecisionTriple) {
        runCatching { client.recordWorldDecision(triple) }
    }
}