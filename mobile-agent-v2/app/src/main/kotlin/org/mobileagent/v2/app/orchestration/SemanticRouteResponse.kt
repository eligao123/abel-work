package org.mobileagent.v2.app.orchestration

import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.ObservedSurface

/** Carries an already parsed route through the shared SlowBrainBackend accounting contract. */
internal object SemanticRouteResponse {
    fun encode(route: SemanticRouteResult, surface: ObservedSurface, deadlineNanos: Long): BrainResponse =
        BrainResponse(
            proposal = ActionProposal(
                actionId = surface.captureId,
                sessionId = surface.captureId,
                captureId = surface.captureId,
                monotonicDeadlineNanos = deadlineNanos,
                actionKind = ActionKind.UNKNOWN,
                expectedSurfaceFingerprint = surface.surfaceFingerprint,
                metadata = buildMap {
                    put("route", route.route.name)
                    route.normalizedGoal?.let { put("normalizedGoal", it) }
                    route.targetApp?.let { put("targetApp", it) }
                    route.query?.let { put("query", it) }
                    route.clarificationOptions.forEachIndexed { index, option -> put("option$index", option) }
                },
            ),
            usage = route.usage,
            done = true,
            summary = route.reply,
        )

    fun decode(response: BrainResponse): SemanticRouteResult? {
        val metadata = response.proposal.metadata
        val route = OrchestrationRoute.entries.firstOrNull { it.name == metadata["route"] } ?: return null
        val reply = response.summary ?: return null
        return SemanticRouteResult(
            route = route,
            reply = reply,
            normalizedGoal = metadata["normalizedGoal"],
            targetApp = metadata["targetApp"],
            query = metadata["query"],
            clarificationOptions = (0..2).mapNotNull { metadata["option$it"] },
            usage = response.usage,
        )
    }
}
