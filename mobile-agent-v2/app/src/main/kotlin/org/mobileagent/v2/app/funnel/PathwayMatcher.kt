package org.mobileagent.v2.app.funnel

import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import java.text.Normalizer
import java.util.UUID
import kotlin.math.abs

sealed interface PathwayMatchResult {
    data class Matched(
        val edge: SemanticPathwayEdge,
        val matchedNode: PrunedNode?,
        val score: Int,
        val resolvedText: String? = null,
    ) : PathwayMatchResult

    data class AnchorMissing(
        val edge: SemanticPathwayEdge,
        val reason: String,
    ) : PathwayMatchResult
}

/**
 * Resolution-independent semantic anchor matcher for L1 CAS Symbolic Pathways.
 * Scores visible, non-sensitive [PrunedNode]s by semantic role, class name, sanitized static label,
 * interaction flags, and normalized [0..1000] viewport region. Never blindly taps raw coordinates
 * when an anchor is missing, occluded, sensitive, or ambiguous.
 */
object PathwayMatcher {
    private const val MIN_MATCH_SCORE = 60
    private const val MIN_AMBIGUITY_MARGIN = 10

    fun match(
        surface: ObservedSurface,
        edge: SemanticPathwayEdge,
        goal: String,
    ): PathwayMatchResult {
        if (edge.actionType !in PathwaySafetyBlacklist.ALLOWED_PATHWAY_ACTIONS) {
            return PathwayMatchResult.AnchorMissing(edge, "FORBIDDEN_ACTION_KIND")
        }
        if (edge.actionType == ActionKind.BACK) {
            return PathwayMatchResult.Matched(edge, matchedNode = null, score = 100)
        }
        if (edge.actionType == ActionKind.SWIPE) {
            if (surface.viewportWidthPx <= 0 || surface.viewportHeightPx <= 0) {
                return PathwayMatchResult.AnchorMissing(edge, "INVALID_VIEWPORT")
            }
            val scrollableNode = surface.nodes.firstOrNull { !it.sensitive && it.scrollable }
            return if (scrollableNode != null || surface.nodes.isNotEmpty()) {
                PathwayMatchResult.Matched(edge, matchedNode = scrollableNode, score = 80)
            } else {
                PathwayMatchResult.AnchorMissing(edge, "EMPTY_SWIPE_SURFACE")
            }
        }

        val resolvedText = if (edge.actionType == ActionKind.TYPE_TEXT) {
            resolveTypedText(edge.anchor.typedTextTemplate, goal)
                ?: return PathwayMatchResult.AnchorMissing(edge, "DYNAMIC_TEXT_UNRESOLVED")
        } else null

        if (resolvedText != null &&
            (PathwaySafetyBlacklist.containsForbiddenText(resolvedText) || Gate1TaintScanner.containsTaint(resolvedText))
        ) {
            return PathwayMatchResult.AnchorMissing(edge, "FORBIDDEN_TYPED_TEXT")
        }

        val scored = mutableListOf<Pair<PrunedNode, Int>>()
        for (node in surface.nodes) {
            if (!node.enabled || node.sensitive) continue
            if (PathwaySafetyBlacklist.isNodeForbidden(node)) continue
            if (edge.actionType == ActionKind.TYPE_TEXT && !node.editable) continue
            val score = scoreNode(surface, node, edge.anchor, edge.actionType)
            if (score >= MIN_MATCH_SCORE) {
                scored += node to score
            }
        }
        if (scored.isEmpty()) {
            return PathwayMatchResult.AnchorMissing(edge, "ANCHOR_NOT_FOUND")
        }
        scored.sortByDescending { it.second }
        val best = scored[0]
        if (scored.size >= 2) {
            val second = scored[1]
            if (best.second - second.second < MIN_AMBIGUITY_MARGIN) {
                return PathwayMatchResult.AnchorMissing(
                    edge,
                    "ANCHOR_AMBIGUOUS(${best.second}vs${second.second})",
                )
            }
        }
        return PathwayMatchResult.Matched(
            edge = edge,
            matchedNode = best.first,
            score = best.second,
            resolvedText = resolvedText,
        )
    }

    fun selectBestMatch(
        surface: ObservedSurface,
        edges: List<SemanticPathwayEdge>,
        goal: String,
    ): PathwayMatchResult? {
        if (edges.isEmpty()) return null
        val goalTagHints = SubgoalTagNormalizer.goalSubgoalHints(goal)
        var bestMatched: PathwayMatchResult.Matched? = null
        var bestEffectiveScore = Int.MIN_VALUE
        var firstMissing: PathwayMatchResult.AnchorMissing? = null

        for (edge in edges) {
            when (val res = match(surface, edge, goal)) {
                is PathwayMatchResult.Matched -> {
                    val hintBonus = if (edge.subgoalTag in goalTagHints) 20 else 0
                    val effective = res.score + hintBonus + edge.cleanStreak.coerceAtMost(10)
                    if (effective > bestEffectiveScore) {
                        bestEffectiveScore = effective
                        bestMatched = res
                    }
                }
                is PathwayMatchResult.AnchorMissing -> {
                    if (firstMissing == null) firstMissing = res
                }
            }
        }
        return bestMatched ?: firstMissing
    }

    fun buildProposal(
        surface: ObservedSurface,
        matched: PathwayMatchResult.Matched,
        deadlineNanos: Long,
        brainTierTag: String = "FAST_PATHWAY",
    ): ActionProposal {
        val edge = matched.edge
        val node = matched.matchedNode
        val metadata = linkedMapOf(
            META_BRAIN_TIER to brainTierTag,
            META_PATHWAY_ID to edge.pathwayId,
            META_PATHWAY_SUBGOAL to edge.subgoalTag,
            META_MATCH_SCORE to matched.score.toString(),
        )
        var xPx: Int? = null
        var yPx: Int? = null
        if (edge.actionType == ActionKind.SWIPE) {
            xPx = ((edge.anchor.viewportBucketX.toLong() * surface.viewportWidthPx) / 1000L).toInt()
            yPx = ((edge.anchor.viewportBucketY.toLong() * surface.viewportHeightPx) / 1000L).toInt()
            val ex = (((edge.anchor.swipeEndBucketX ?: edge.anchor.viewportBucketX).toLong() * surface.viewportWidthPx) / 1000L).toInt()
            val ey = (((edge.anchor.swipeEndBucketY ?: (edge.anchor.viewportBucketY - 350).coerceAtLeast(100)).toLong() * surface.viewportHeightPx) / 1000L).toInt()
            metadata["endXPx"] = ex.toString()
            metadata["endYPx"] = ey.toString()
        } else if (node != null) {
            xPx = (node.bounds.left + node.bounds.right) / 2
            yPx = (node.bounds.top + node.bounds.bottom) / 2
        }
        return ActionProposal(
            actionId = UUID.randomUUID().toString(),
            sessionId = if (brainTierTag == "FAST_PATHWAY") "fast-pathway" else "l2-orchestrator",
            captureId = surface.captureId,
            monotonicDeadlineNanos = deadlineNanos,
            actionKind = edge.actionType,
            nodeId = if (edge.actionType == ActionKind.SWIPE || edge.actionType == ActionKind.BACK) null else node?.nodeId,
            xPx = xPx,
            yPx = yPx,
            text = matched.resolvedText,
            expectedSurfaceFingerprint = surface.surfaceFingerprint,
            metadata = metadata,
        )
    }

    private fun scoreNode(
        surface: ObservedSurface,
        node: PrunedNode,
        anchor: PathwayAnchorSignature,
        actionType: ActionKind,
    ): Int {
        var score = 0

        // 1. Semantic role / class name alignment (max 25)
        val nodeRole = node.semanticRole?.trim()?.lowercase()
        val anchorRole = anchor.semanticRole?.trim()?.lowercase()
        val nodeCls = node.className?.substringAfterLast('.')?.trim()?.lowercase()
        val anchorCls = anchor.classSimpleName?.trim()?.lowercase()
        score += when {
            anchorRole != null && nodeRole == anchorRole -> 25
            anchorCls != null && nodeCls == anchorCls -> 18
            anchorRole == null && anchorCls == null -> 10
            else -> 0
        }

        // 2. Interaction capability alignment (max 15)
        score += when (actionType) {
            ActionKind.TYPE_TEXT -> if (node.editable) 15 else 0
            ActionKind.TAP, ActionKind.LONG_PRESS -> if (node.clickable == anchor.clickable) 15 else 5
            else -> 10
        }

        // 3. Sanitized static label alignment (max 45)
        val nodeLabel = PathwayAnchorSignature.sanitizeStaticLabel(node.text ?: node.contentDescription)
        val anchorLabel = anchor.sanitizedLabel
        score += when {
            anchorLabel != null && nodeLabel != null && anchorLabel.equals(nodeLabel, ignoreCase = true) -> 45
            anchorLabel != null && nodeLabel != null &&
                (nodeLabel.contains(anchorLabel, ignoreCase = true) || anchorLabel.contains(nodeLabel, ignoreCase = true)) -> 28
            anchorLabel == null && nodeLabel == null -> 15
            anchorLabel != null && nodeLabel == null -> -15
            else -> -10
        }

        // 4. Relative viewport bucket proximity [0..1000] (max 20)
        val cx = (node.bounds.left + node.bounds.right) / 2
        val cy = (node.bounds.top + node.bounds.bottom) / 2
        val bx = PathwayAnchorSignature.normalizeBucket(cx, surface.viewportWidthPx)
        val by = PathwayAnchorSignature.normalizeBucket(cy, surface.viewportHeightPx)
        val dist = abs(bx - anchor.viewportBucketX) + abs(by - anchor.viewportBucketY)
        score += when {
            dist <= 80 -> 20
            dist <= 180 -> 14
            dist <= 320 -> 6
            dist <= 480 -> 0
            else -> -15
        }

        return score
    }

    internal fun resolveTypedText(template: String?, goal: String): String? {
        if (template.isNullOrBlank()) return null
        if (template == PathwayAnchorSignature.GOAL_QUERY_PLACEHOLDER) {
            return extractQueryFromGoal(goal)
        }
        val normalizedGoal = Normalizer.normalize(goal, Normalizer.Form.NFKC)
        return if (normalizedGoal.contains(template, ignoreCase = true)) template else null
    }

    internal fun extractQueryFromGoal(goal: String): String? {
        val normalized = Normalizer.normalize(goal.trim(), Normalizer.Form.NFKC)
        if (normalized.isBlank()) return null
        val patterns = listOf(
            Regex("""(?:搜索|搜一下|搜|查一下|查|找一下|找|点一杯|买一杯|点一份|买一份|打车去|去|导航到|导航去)\s*[“"'「]?([^，。！？,.!?\n”"'」]{1,24})"""),
        )
        for (pattern in patterns) {
            val m = pattern.find(normalized)?.groupValues?.getOrNull(1)?.trim()
            if (!m.isNullOrBlank() && !PathwaySafetyBlacklist.containsForbiddenText(m)) {
                return m
            }
        }
        return null
    }

    const val META_BRAIN_TIER = "mars_brain_tier"
    const val META_PATHWAY_ID = "mars_pathway_id"
    const val META_PATHWAY_SUBGOAL = "mars_pathway_subgoal"
    const val META_MATCH_SCORE = "mars_match_score"
}
