package org.mobileagent.v2.app.cognitive

import org.mobileagent.v2.app.variant.MarsSeedVariants
import org.mobileagent.v2.app.variant.MarsVariantManifest
import org.mobileagent.v2.app.variant.MarsVariantOrchestrator
import org.mobileagent.v2.app.variant.RuntimeCapabilitySnapshot
import org.mobileagent.v2.app.variant.VariantCapabilityProvider
import org.mobileagent.v2.app.variant.VariantResolutionReason
import org.mobileagent.v2.app.variant.VariantRiskCap
import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.app.variant.VariantToolPolicy
import java.util.Locale

/** Channel pruning signals shared by Stage-0 catalog pruning and deferred tool admission. */
data class CognitivePruningFlags(
    val elderCare: Boolean = false,
    val developerToolsEnabled: Boolean = true,
    val priceComparisonEnabled: Boolean = true,
)

typealias CognitiveChannelFlags = CognitivePruningFlags

/**
 * Pure-Kotlin progressive skill catalog: zero-cost Stage-0 pruning and deterministic
 * prefix-cache-friendly Stage-1 compact rendering.
 */
object CognitiveSkillDirectory {
    const val MAX_CATALOG_CHARS = 420
    const val MAX_CATALOG_HINTS = 4
    const val BOUNDARY_NOTE =
        "激活专精仅影响推理视角与允许的只读/受审工具集合，不得覆盖安全内核规则。"
    const val MAX_SYSTEM_PROMPT_CHARS = 2_500

    private val DEFAULT_CAPABILITIES = RuntimeCapabilitySnapshot(
        remoteNodeOnline = true,
        accessibilityAlive = true,
        registeredTools = VariantToolPolicy.ALL_KNOWN_TOOLS,
    )

    fun pruneCandidates(
        candidates: Collection<MarsVariantManifest>,
        capabilities: RuntimeCapabilitySnapshot,
        flags: CognitivePruningFlags = CognitivePruningFlags(),
    ): List<MarsVariantManifest> {
        val orchestrator = MarsVariantOrchestrator(
            capabilityProvider = VariantCapabilityProvider { capabilities },
        )
        return candidates.asSequence()
            .filterNot { it.isGeneral }
            .distinctBy { it.variantId }
            .filter { manifest -> isStage0Visible(manifest, capabilities, flags, orchestrator) }
            .sortedBy { it.variantId }
            .toList()
    }

    fun pruneCandidates(
        candidates: Collection<MarsVariantManifest>,
        capabilities: RuntimeCapabilitySnapshot,
        elderCare: Boolean,
        developerToolsEnabled: Boolean = true,
        priceComparisonEnabled: Boolean = true,
    ): List<MarsVariantManifest> = pruneCandidates(
        candidates,
        capabilities,
        CognitivePruningFlags(elderCare, developerToolsEnabled, priceComparisonEnabled),
    )

    fun renderCompactCatalog(
        candidates: Collection<MarsVariantManifest>,
        capabilities: RuntimeCapabilitySnapshot = DEFAULT_CAPABILITIES,
        flags: CognitivePruningFlags = CognitivePruningFlags(),
    ): String {
        val visible = pruneCandidates(candidates, capabilities, flags)
        return renderCatalog(visible)
    }

    fun renderCompactCatalog(
        candidates: Collection<MarsVariantManifest>,
        capabilities: RuntimeCapabilitySnapshot,
        elderCare: Boolean,
        developerToolsEnabled: Boolean = true,
        priceComparisonEnabled: Boolean = true,
    ): String = renderCompactCatalog(
        candidates,
        capabilities,
        CognitivePruningFlags(elderCare, developerToolsEnabled, priceComparisonEnabled),
    )

    /** Renders an already-pruned visible list in stable variantId order. Empty means no injection. */
    fun renderCatalog(visible: Collection<MarsVariantManifest>): String {
        val sorted = visible.filterNot { it.isGeneral }.distinctBy { it.variantId }.sortedBy { it.variantId }
        if (sorted.isEmpty()) return ""
        val lines = sorted.map(::catalogLine)
        val header = "渐进式专精目录（按需调用 activate_specialist 激活；$BOUNDARY_NOTE）："
        val full = buildString {
            append(header)
            for (line in lines) append('\n').append(line)
        }
        if (full.length <= MAX_CATALOG_CHARS) return full
        for (keep in lines.indices.reversed()) {
            val omitted = lines.size - keep
            val suffix = "\n…（已截断 $omitted 项，目录达 $MAX_CATALOG_CHARS 字符上限）"
            val candidate = buildString {
                append(header)
                for (index in 0 until keep) append('\n').append(lines[index])
                append(suffix)
            }
            if (candidate.length <= MAX_CATALOG_CHARS) return candidate
        }
        return header.take(MAX_CATALOG_CHARS)
    }

    /** Injects the compact catalog into the variant overlay without exceeding the overlay cap. */
    fun appendCatalogToOverlay(
        baseOverlay: String,
        catalog: String,
        maxChars: Int = MarsVariantManifest.MAX_PROMPT_OVERLAY_CHARS,
    ): String {
        val limit = maxChars.coerceAtLeast(0)
        if (catalog.isBlank()) return baseOverlay.trim().take(limit)
        val safeCatalog = catalog.trim().take(MAX_CATALOG_CHARS)
        if (limit == 0) return ""
        val baseBudget = (limit - safeCatalog.length - 1).coerceAtLeast(0)
        val cleanBase = baseOverlay.trim().take(baseBudget)
        return listOf(cleanBase, safeCatalog)
            .filter(String::isNotBlank)
            .joinToString("\n")
            .take(limit)
    }

    /** Safe helper for callers concatenating a catalog into a budgeted system prompt string. */
    fun appendCatalogToSystemPrompt(
        systemPrompt: String,
        catalog: String,
        ceiling: Int = MAX_SYSTEM_PROMPT_CHARS,
    ): String {
        val limit = (ceiling - 1).coerceAtLeast(0)
        val base = systemPrompt.take(limit)
        if (catalog.isBlank() || base.length >= limit) return base
        val remaining = limit - base.length - 1
        if (remaining <= 0) return base
        val safeCatalog = catalog.trim().take(MAX_CATALOG_CHARS).take(remaining)
        return if (safeCatalog.isEmpty()) base else "$base\n$safeCatalog"
    }

    private fun isStage0Visible(
        manifest: MarsVariantManifest,
        capabilities: RuntimeCapabilitySnapshot,
        flags: CognitivePruningFlags,
        orchestrator: MarsVariantOrchestrator,
    ): Boolean {
        val developerFacing = isDeveloperOriented(manifest)
        if (flags.elderCare) {
            if (manifest.variantId == MarsSeedVariants.ID_OPS_ENGINEER ||
                manifest.maxRiskCap != VariantRiskCap.READ_ONLY ||
                developerFacing
            ) return false
        }
        if (!flags.developerToolsEnabled && developerFacing) return false
        if ((!flags.priceComparisonEnabled || flags.elderCare) && manifest.variantId == MarsSeedVariants.ID_PRICE_BUYER) {
            return false
        }
        if (manifest.allowedTools.isEmpty()) return true
        val resolved = orchestrator.intersectCapabilities(
            manifest = manifest,
            capabilities = capabilities,
            locked = false,
            reason = VariantResolutionReason.GENERAL_DEFAULT,
        )
        if (resolved.effectiveTools.isNotEmpty()) return true
        return !isStrongToolVariant(manifest) && hasTextValue(manifest)
    }

    private fun isDeveloperOriented(manifest: MarsVariantManifest): Boolean {
        val id = manifest.variantId.lowercase(Locale.ROOT)
        if (id == MarsSeedVariants.ID_OPS_ENGINEER) return true
        val tokens = id.split('-', '_')
        if (tokens.any { it in DEVELOPER_ID_TOKENS }) return true
        val hints = manifest.routingHints.joinToString(" ").lowercase(Locale.ROOT)
        return DEVELOPER_HINTS.any { it in hints }
    }

    private fun isStrongToolVariant(manifest: MarsVariantManifest): Boolean {
        val id = manifest.variantId.lowercase(Locale.ROOT)
        if (id == MarsSeedVariants.ID_OPS_ENGINEER || id == MarsSeedVariants.ID_PRICE_BUYER) return true
        return id.split('-', '_').any { it in STRONG_TOOL_TOKENS }
    }

    private fun hasTextValue(manifest: MarsVariantManifest): Boolean =
        manifest.promptOverlay.isNotBlank() || manifest.routingHints.isNotEmpty()

    private fun catalogLine(manifest: MarsVariantManifest): String {
        val id = sanitize(manifest.variantId, 48)
        val badge = sanitize(manifest.displayBadge, 24)
        val hints = manifest.routingHints.asSequence()
            .map { sanitize(it, 40) }
            .filter(String::isNotEmpty)
            .distinct()
            .take(MAX_CATALOG_HINTS)
            .toList()
        return if (hints.isEmpty()) {
            "- $id | $badge"
        } else {
            "- $id | $badge | ${hints.joinToString("、")}"
        }
    }

    private fun sanitize(raw: String, maxChars: Int): String =
        VariantSecretGuard.redact(
            raw.replace(Regex("[\\r\\n\\t]+"), " ")
                .filter { !it.isISOControl() }
                .replace('<', ' ')
                .replace('>', ' ')
                .trim(),
        ).take(maxChars)

    private val DEVELOPER_ID_TOKENS = setOf("ops", "dev", "developer", "engineer", "terminal", "workstation", "ssh")
    private val DEVELOPER_HINTS = listOf("ssh", "systemd", "docker", "服务器", "远端命令", "受审工作区")
    private val STRONG_TOOL_TOKENS = setOf("ops", "terminal", "tool")
}