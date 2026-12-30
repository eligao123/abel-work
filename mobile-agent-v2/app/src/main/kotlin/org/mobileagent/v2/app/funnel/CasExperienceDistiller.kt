package org.mobileagent.v2.app.funnel

import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.ObservedSurface
import java.text.Normalizer
import java.util.Locale

data class SessionStepObservation(
    val stepIndex: Int,
    val beforeSurface: ObservedSurface,
    val proposal: ActionProposal,
    val subgoalTag: String,
    val brainTier: String,
    val executed: Boolean = true,
    val hadRetryOrDrift: Boolean = false,
    val hadSecurityAlert: Boolean = false,
    var afterSurface: ObservedSurface? = null,
)

data class DistillationResult(
    val distilledEdges: Int,
    val promotedEdges: Int,
    val trajectoriesSaved: Int,
    val rejectedBlacklist: Int,
    val skippedReason: String? = null,
)

/**
 * Normalizes free-form Chinese/English steps into stable symbolic subgoal tags
 * (e.g., OPEN_SEARCH, TYPE_SEARCH_QUERY, SUBMIT_SEARCH, SELECT_RIDE_TAB, SCROLL_LIST).
 */
object SubgoalTagNormalizer {
    fun infer(goal: String, surface: ObservedSurface, proposal: ActionProposal): String {
        val node = proposal.nodeId?.let(surface::nodeById)
        val label = PathwayAnchorSignature.sanitizeStaticLabel(node?.text ?: node?.contentDescription).orEmpty()
        val combined = Normalizer.normalize("$label ${proposal.text.orEmpty()}", Normalizer.Form.NFKC)
        return when (proposal.actionKind) {
            ActionKind.BACK -> "NAVIGATE_BACK"
            ActionKind.SWIPE -> "SCROLL_LIST"
            ActionKind.TYPE_TEXT -> when {
                SEARCH_CUE.containsMatchIn(combined) || node?.editable == true -> "TYPE_SEARCH_QUERY"
                else -> "TYPE_INPUT"
            }
            ActionKind.TAP, ActionKind.LONG_PRESS -> when {
                RIDE_TAB_CUE.containsMatchIn(combined) -> "SELECT_RIDE_TAB"
                SEARCH_SUBMIT_CUE.matches(label.trim()) -> "SUBMIT_SEARCH"
                SEARCH_CUE.containsMatchIn(combined) -> "OPEN_SEARCH"
                CART_CUE.containsMatchIn(combined) -> "OPEN_CART"
                ADD_ITEM_CUE.containsMatchIn(combined) -> "ADD_TO_CART"
                label.isNotBlank() -> {
                    val slug = label.uppercase(Locale.ROOT)
                        .replace(Regex("[^A-Z0-9\\u4E00-\\u9FA5]+"), "_")
                        .trim('_')
                        .take(24)
                    if (slug.isNotEmpty()) "TAP_$slug" else "TAP_NODE"
                }
                else -> "TAP_${(node?.semanticRole ?: "NODE").uppercase(Locale.ROOT).take(16)}"
            }
            else -> "OTHER_${proposal.actionKind.name}"
        }
    }

    fun goalSubgoalHints(goal: String): Set<String> {
        val normalized = Normalizer.normalize(goal, Normalizer.Form.NFKC)
        val hints = linkedSetOf<String>()
        if (Regex("(?:打车|叫车|快车|专车|出租车|导航|去)").containsMatchIn(normalized)) {
            hints += "SELECT_RIDE_TAB"
            hints += "OPEN_SEARCH"
            hints += "TYPE_SEARCH_QUERY"
            hints += "SUBMIT_SEARCH"
        }
        if (Regex("(?:搜|查|找|买|点|咖啡|外卖|奶茶|商品)").containsMatchIn(normalized)) {
            hints += "OPEN_SEARCH"
            hints += "TYPE_SEARCH_QUERY"
            hints += "SUBMIT_SEARCH"
            hints += "ADD_TO_CART"
        }
        return hints
    }

    private val SEARCH_CUE = Regex("""(?i)(?:搜索|搜一搜|查找|输入目的地|去哪儿|你要去哪|搜索商品|搜索商家|search)""")
    private val SEARCH_SUBMIT_CUE = Regex("""(?i)^(?:搜索|查找|确定|前往|出发|search)$""")
    private val RIDE_TAB_CUE = Regex("""(?i)(?:打车|叫车|出行|快车|顺风车)""")
    private val CART_CUE = Regex("""(?i)(?:购物车|已选商品|选好了)""")
    private val ADD_ITEM_CUE = Regex("""(?i)(?:加入购物车|加购|\+|添加)""")
}

/**
 * Offline asynchronous CAS experience distiller.
 * Consumes clean completed session observations, enforces 100% high-risk blacklist refusal,
 * updates `v2_semantic_pathways` (`CANDIDATE` -> `PROMOTED` at >= 3 distinct sessions),
 * and persists PII-free training trajectories into `v2_pathway_trajectories`.
 */
class CasExperienceDistiller(
    private val store: SemanticPathwayStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val appVersionProvider: (String) -> Long = { 0L },
) {
    fun distillSession(
        sessionId: String,
        goal: String,
        completed: Boolean,
        hadSecurityAlerts: Boolean,
        observations: List<SessionStepObservation>,
    ): DistillationResult {
        if (!completed) {
            return DistillationResult(0, 0, 0, 0, skippedReason = "SESSION_NOT_COMPLETED")
        }
        if (hadSecurityAlerts) {
            return DistillationResult(0, 0, 0, 0, skippedReason = "SESSION_HAD_SECURITY_ALERTS")
        }
        if (observations.isEmpty()) {
            return DistillationResult(0, 0, 0, 0, skippedReason = "NO_OBSERVATIONS")
        }

        var distilled = 0
        var promoted = 0
        var trajectories = 0
        var rejectedBlacklist = 0

        for (obs in observations) {
            if (!obs.executed || obs.hadRetryOrDrift || obs.hadSecurityAlert) continue
            val after = obs.afterSurface ?: continue
            // Skip no-op steps whose surface did not advance at all.
            if (after.surfaceFingerprint == obs.beforeSurface.surfaceFingerprint &&
                after.packageName == obs.beforeSurface.packageName
            ) {
                continue
            }

            val targetNode = obs.proposal.nodeId?.let(obs.beforeSurface::nodeById)
            val refusal = PathwaySafetyBlacklist.refusalReasonForRecording(
                surface = obs.beforeSurface,
                proposal = obs.proposal,
                targetNode = targetNode,
            )
            if (refusal != null) {
                rejectedBlacklist++
                continue
            }

            val anchor = extractAnchor(obs.beforeSurface, obs.proposal, targetNode, goal) ?: continue
            val beforeSkeleton = SurfaceSkeletonFingerprint.extract(obs.beforeSurface)
            val afterSkeleton = SurfaceSkeletonFingerprint.extract(after)
            val appVersionCode = runCatching {
                appVersionProvider(obs.beforeSurface.packageName)
            }.getOrDefault(0L)
            val edge = store.recordCleanObservation(
                sessionId = sessionId,
                packageName = obs.beforeSurface.packageName,
                fromSurfaceFp = obs.beforeSurface.surfaceFingerprint,
                subgoalTag = obs.subgoalTag,
                actionType = obs.proposal.actionKind,
                anchor = anchor,
                expectedNextFp = after.surfaceFingerprint,
                fromSkeletonFp = beforeSkeleton.skeletonFingerprint,
                expectedNextSkeletonFp = afterSkeleton.skeletonFingerprint,
                appVersionCode = appVersionCode,
                anchorTokens = beforeSkeleton.anchorTokens,
                fromSemanticAnchorHash = beforeSkeleton.semanticAnchorHash,
                expectedNextSemanticAnchorHash = afterSkeleton.semanticAnchorHash,
            )
            distilled++
            if (edge.status == PathwayStatus.PROMOTED) promoted++

            // Save sanitized, PII-free training trajectory sample for future 1.7B fine-tuning.
            store.appendTrajectory(
                PathwayTrajectorySample(
                    sessionId = sessionId,
                    packageName = obs.beforeSurface.packageName,
                    goalTag = obs.subgoalTag,
                    compactStateJson = buildSanitizedCompactStateJson(obs.beforeSurface, anchor, after.surfaceFingerprint),
                    decisionKind = obs.brainTier,
                    actionType = obs.proposal.actionKind.name,
                    outcomeCode = "CLEAN_TRANSITION",
                    createdAtMs = nowMs(),
                ),
            )
            trajectories++
        }

        return DistillationResult(
            distilledEdges = distilled,
            promotedEdges = promoted,
            trajectoriesSaved = trajectories,
            rejectedBlacklist = rejectedBlacklist,
        )
    }

    private fun extractAnchor(
        surface: ObservedSurface,
        proposal: ActionProposal,
        targetNode: org.mobileagent.v2.spi.PrunedNode?,
        goal: String,
    ): PathwayAnchorSignature? {
        if (proposal.actionKind == ActionKind.BACK) {
            return PathwayAnchorSignature(semanticRole = "system_back")
        }
        if (proposal.actionKind == ActionKind.SWIPE) {
            val sx = proposal.xPx ?: (surface.viewportWidthPx / 2)
            val sy = proposal.yPx ?: (surface.viewportHeightPx * 3 / 4)
            val ex = proposal.metadata["endXPx"]?.toIntOrNull() ?: sx
            val ey = proposal.metadata["endYPx"]?.toIntOrNull() ?: (surface.viewportHeightPx / 4)
            return PathwayAnchorSignature(
                semanticRole = "swipe",
                scrollable = true,
                viewportBucketX = PathwayAnchorSignature.normalizeBucket(sx, surface.viewportWidthPx),
                viewportBucketY = PathwayAnchorSignature.normalizeBucket(sy, surface.viewportHeightPx),
                swipeEndBucketX = PathwayAnchorSignature.normalizeBucket(ex, surface.viewportWidthPx),
                swipeEndBucketY = PathwayAnchorSignature.normalizeBucket(ey, surface.viewportHeightPx),
            )
        }
        // Require a real PrunedNode anchor for TAP / LONG_PRESS / TYPE_TEXT (never lock onto raw coordinates alone).
        val node = targetNode ?: return null
        if (node.sensitive) return null

        val cx = (node.bounds.left + node.bounds.right) / 2
        val cy = (node.bounds.top + node.bounds.bottom) / 2
        val typedTemplate = if (proposal.actionKind == ActionKind.TYPE_TEXT) {
            val typed = proposal.text?.trim().orEmpty()
            if (typed.isBlank()) return null
            val extractedGoalQuery = PathwayMatcher.extractQueryFromGoal(goal)
            if (extractedGoalQuery != null &&
                (typed.equals(extractedGoalQuery, ignoreCase = true) ||
                    extractedGoalQuery.contains(typed, ignoreCase = true) ||
                    typed.contains(extractedGoalQuery, ignoreCase = true))
            ) {
                PathwayAnchorSignature.GOAL_QUERY_PLACEHOLDER
            } else {
                PathwayAnchorSignature.sanitizeStaticLabel(typed) ?: return null
            }
        } else null

        return PathwayAnchorSignature(
            semanticRole = node.semanticRole?.trim()?.takeIf { it.isNotEmpty() },
            classSimpleName = node.className?.substringAfterLast('.')?.trim()?.takeIf { it.isNotEmpty() },
            sanitizedLabel = PathwayAnchorSignature.sanitizeStaticLabel(node.text ?: node.contentDescription),
            clickable = node.clickable,
            editable = node.editable,
            scrollable = node.scrollable,
            viewportBucketX = PathwayAnchorSignature.normalizeBucket(cx, surface.viewportWidthPx),
            viewportBucketY = PathwayAnchorSignature.normalizeBucket(cy, surface.viewportHeightPx),
            typedTextTemplate = typedTemplate,
        )
    }

    private fun buildSanitizedCompactStateJson(
        surface: ObservedSurface,
        anchor: PathwayAnchorSignature,
        nextFp: String,
    ): String = StrictJsonCodec.encode(
        mapOf(
            "pkg" to surface.packageName,
            "fp" to surface.surfaceFingerprint.take(32),
            "next_fp" to nextFp.take(32),
            "node_count" to surface.nodes.size,
            "anchor" to anchor.shortLabel(),
        ),
    )
}
