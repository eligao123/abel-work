package org.mobileagent.v2.app.agent.contracts

enum class SubagentState {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
    NEEDS_GATE2,
}

data class SubagentSpec(
    val id: String,
    val role: String,
    val prompt: String,
    val allowNetwork: Boolean = false,
)

data class SubagentOutcome(
    val id: String,
    val state: SubagentState,
    val briefSummary: String,
    val requiresGate2Reason: String? = null,
)

interface SubagentCoordinator {
    fun submit(spec: SubagentSpec, block: suspend () -> SubagentOutcome): String
    fun cancel(id: String)
    fun activeCount(): Int
    fun latestOutcome(id: String): SubagentOutcome?
}
