package org.mobileagent.v2.app.shopping

import org.mobileagent.v2.app.skill.MemoryBlackboardDriver
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.skill.CapabilityCall
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillRiskTier
import java.util.Locale

/** Target e-commerce platform metadata for a parallel price-comparison session. */
data class PriceComparePlatformTarget(
    val platformId: String,
    val platformName: String,
    val packageName: String,
    val defaultChannel: String = platformName,
)

/** Deterministic lifecycle status of each platform within a price-comparison session. */
enum class PlatformStatus {
    PENDING,
    COLLECTED,
    SKIPPED_CAPTCHA,
    SKIPPED_LOGIN_WALL,
    SKIPPED_NOT_INSTALLED,
    SKIPPED_NO_RESULT,
    TAINTED_ISOLATED,
    STEP_BUDGET_EXHAUSTED,
}

/** Page granularity at which a quote candidate was captured. */
enum class QuotePageStage {
    SEARCH_LIST,
    DETAIL_PAGE,
    COUPON_PREVIEW,
    UNKNOWN,
}

/** Normalized specification & unit-price calculation for apples-to-apples comparison. */
data class SpecNormalization(
    val rawSpec: String,
    val quantityInBaseUnit: Double?,
    val baseUnitLabel: String?,
    val unitPrice: Double?,
    val unitPriceLabel: String?,
    val specNeedsVerification: Boolean,
)

/** Structured single-platform quote candidate persisted in the price-comparison blackboard. */
data class QuoteCandidate(
    val platformId: String,
    val platformName: String,
    val shopOrChannel: String,
    val titleSummary: String,
    val priceYuan: Double,
    val displayPrice: String,
    val specNormalization: SpecNormalization,
    val pageStage: QuotePageStage = QuotePageStage.SEARCH_LIST,
    val tainted: Boolean = false,
    val taintDetail: String? = null,
    val capturedAtEpochMs: Long = 0L,
) {
    val specNeedsVerification: Boolean get() = specNormalization.specNeedsVerification
}

/**
 * Ephemeral per-page raw UI payload held ONLY while inspecting the active platform.
 * Purged immediately ("burn-after-reading") whenever switching platforms or completing a platform.
 */
data class EphemeralPageContext(
    val platformId: String,
    val captureId: String,
    val surfaceFingerprint: String,
    val rawUiNodes: List<PrunedNode>,
    val rawPageText: String,
    val stepIndex: Int,
)

/** Immutable snapshot of one platform's progress and collected clean quotes. */
data class PlatformRunSnapshot(
    val platformId: String,
    val platformName: String,
    val packageName: String,
    val status: PlatformStatus,
    val stepsUsed: Int,
    val detailPagesVisited: Int,
    val statusNote: String,
    val quotes: List<QuoteCandidate>,
)

/** Ranked cross-platform comparison output excluding all tainted entries. */
data class PriceCompareSummary(
    val sessionId: String,
    val query: String,
    val rankedCleanQuotes: List<QuoteCandidate>,
    val taintedIsolatedCount: Int,
    val unverifiedSpecQuotes: List<QuoteCandidate>,
    val platformSnapshots: List<PlatformRunSnapshot>,
    val renderedMarkdown: String,
)

/** Pure-Kotlin deterministic specification & unit-price normalizer (`minSdk = 28` safe). */
object SpecPriceNormalizer {
    private val MULTIPACK_MEASURE_REGEX = Regex(
        "(?i)(\\d+(?:\\.\\d+)?)\\s*(ml|l|毫升|升|g|kg|克|千克|斤)\\s*[*xX×]\\s*(\\d+)|(\\d+)\\s*[*xX×]\\s*(\\d+(?:\\.\\d+)?)\\s*(ml|l|毫升|升|g|kg|克|千克|斤)",
    )
    private val SINGLE_MEASURE_REGEX = Regex(
        "(?i)(\\d+(?:\\.\\d+)?)\\s*(ml|l|毫升|升|g|kg|克|千克|斤)",
    )
    private val COUNT_REGEX = Regex(
        "(\\d+)\\s*(瓶|听|罐|包|袋|盒|支|件|片|颗|粒|抽|卷|个|只)",
    )

    fun normalize(specHint: String, priceYuan: Double): SpecNormalization {
        val trimmed = specHint.trim()
        if (trimmed.isEmpty() || priceYuan <= 0.0) {
            return SpecNormalization(
                rawSpec = trimmed,
                quantityInBaseUnit = null,
                baseUnitLabel = null,
                unitPrice = null,
                unitPriceLabel = null,
                specNeedsVerification = true,
            )
        }

        val multi = MULTIPACK_MEASURE_REGEX.find(trimmed)
        if (multi != null) {
            val amount: Double?
            val unitRaw: String
            val count: Double?
            if (multi.groupValues[1].isNotEmpty()) {
                amount = multi.groupValues[1].toDoubleOrNull()
                unitRaw = multi.groupValues[2]
                count = multi.groupValues[3].toDoubleOrNull()
            } else {
                count = multi.groupValues[4].toDoubleOrNull()
                amount = multi.groupValues[5].toDoubleOrNull()
                unitRaw = multi.groupValues[6]
            }
            if (amount != null && count != null && amount > 0.0 && count > 0.0) {
                return buildMeasureNormalization(multi.value.trim(), amount * count, unitRaw, priceYuan)
            }
        }

        val single = SINGLE_MEASURE_REGEX.find(trimmed)
        if (single != null) {
            val amount = single.groupValues[1].toDoubleOrNull()
            val unitRaw = single.groupValues[2]
            if (amount != null && amount > 0.0) {
                return buildMeasureNormalization(single.value.trim(), amount, unitRaw, priceYuan)
            }
        }

        val countMatch = COUNT_REGEX.find(trimmed)
        if (countMatch != null) {
            val count = countMatch.groupValues[1].toDoubleOrNull()
            val unitLabel = countMatch.groupValues[2]
            if (count != null && count > 0.0) {
                val unitPrice = priceYuan / count
                return SpecNormalization(
                    rawSpec = countMatch.value.trim(),
                    quantityInBaseUnit = count,
                    baseUnitLabel = unitLabel,
                    unitPrice = unitPrice,
                    unitPriceLabel = String.format(Locale.ROOT, "¥%.2f/%s", unitPrice, unitLabel),
                    specNeedsVerification = false,
                )
            }
        }

        return SpecNormalization(
            rawSpec = trimmed.take(40),
            quantityInBaseUnit = null,
            baseUnitLabel = null,
            unitPrice = null,
            unitPriceLabel = null,
            specNeedsVerification = true,
        )
    }

    private fun buildMeasureNormalization(
        matchedRaw: String,
        rawAmount: Double,
        rawUnit: String,
        priceYuan: Double,
    ): SpecNormalization {
        val unitLower = rawUnit.lowercase(Locale.ROOT)
        return when (unitLower) {
            "g", "克" -> {
                val per100g = priceYuan / (rawAmount / 100.0)
                SpecNormalization(
                    rawSpec = matchedRaw,
                    quantityInBaseUnit = rawAmount,
                    baseUnitLabel = "g",
                    unitPrice = per100g,
                    unitPriceLabel = String.format(Locale.ROOT, "¥%.2f/100g", per100g),
                    specNeedsVerification = false,
                )
            }
            "kg", "千克" -> {
                val grams = rawAmount * 1000.0
                val per100g = priceYuan / (grams / 100.0)
                SpecNormalization(
                    rawSpec = matchedRaw,
                    quantityInBaseUnit = grams,
                    baseUnitLabel = "g",
                    unitPrice = per100g,
                    unitPriceLabel = String.format(Locale.ROOT, "¥%.2f/100g", per100g),
                    specNeedsVerification = false,
                )
            }
            "斤" -> {
                val grams = rawAmount * 500.0
                val per100g = priceYuan / (grams / 100.0)
                SpecNormalization(
                    rawSpec = matchedRaw,
                    quantityInBaseUnit = grams,
                    baseUnitLabel = "g",
                    unitPrice = per100g,
                    unitPriceLabel = String.format(Locale.ROOT, "¥%.2f/100g", per100g),
                    specNeedsVerification = false,
                )
            }
            "ml", "毫升" -> {
                val perLiter = priceYuan / (rawAmount / 1000.0)
                SpecNormalization(
                    rawSpec = matchedRaw,
                    quantityInBaseUnit = rawAmount,
                    baseUnitLabel = "ml",
                    unitPrice = perLiter,
                    unitPriceLabel = String.format(Locale.ROOT, "¥%.2f/L", perLiter),
                    specNeedsVerification = false,
                )
            }
            "l", "升" -> {
                val ml = rawAmount * 1000.0
                val perLiter = priceYuan / (ml / 1000.0)
                SpecNormalization(
                    rawSpec = matchedRaw,
                    quantityInBaseUnit = ml,
                    baseUnitLabel = "ml",
                    unitPrice = perLiter,
                    unitPriceLabel = String.format(Locale.ROOT, "¥%.2f/L", perLiter),
                    specNeedsVerification = false,
                )
            }
            else -> SpecNormalization(
                rawSpec = matchedRaw,
                quantityInBaseUnit = null,
                baseUnitLabel = null,
                unitPrice = null,
                unitPriceLabel = null,
                specNeedsVerification = true,
            )
        }
    }
}

/**
 * Thread-safe structured price-comparison blackboard & session manager.
 *
 * Enforces burn-after-reading UI context trimming whenever switching platforms or completing
 * a platform, isolates tainted records away from ranked comparisons, and produces sorted
 * cross-platform comparison summaries.
 */
class PriceCompareBlackboard {

    private class MutablePlatformState(
        val target: PriceComparePlatformTarget,
        var status: PlatformStatus = PlatformStatus.PENDING,
        var stepsUsed: Int = 0,
        var detailPagesVisited: Int = 0,
        var statusNote: String = "",
        val cleanQuotes: MutableList<QuoteCandidate> = mutableListOf(),
    )

    private val lock = Any()
    private var sessionId: String = ""
    private var query: String = ""
    private var activePlatformId: String? = null
    private var activeEphemeralContext: EphemeralPageContext? = null
    private var ephemeralPurgeCounter: Int = 0
    private var sessionTaintedFlag: Boolean = false
    private val platforms = linkedMapOf<String, MutablePlatformState>()
    private val taintedQuotes = mutableListOf<QuoteCandidate>()

    fun startSession(
        sessionId: String,
        query: String,
        targets: List<PriceComparePlatformTarget>,
    ) = synchronized(lock) {
        this.sessionId = sessionId
        this.query = query.trim()
        this.activePlatformId = null
        this.activeEphemeralContext = null
        this.ephemeralPurgeCounter = 0
        this.sessionTaintedFlag = false
        this.platforms.clear()
        this.taintedQuotes.clear()
        for (target in targets) {
            platforms[target.platformId] = MutablePlatformState(target)
        }
    }

    /** Attaches transient UI nodes & long raw page text for the active platform only. */
    fun attachEphemeralUiContext(context: EphemeralPageContext) = synchronized(lock) {
        activePlatformId = context.platformId
        activeEphemeralContext = context
    }

    fun currentEphemeralUiContext(): EphemeralPageContext? = synchronized(lock) {
        activeEphemeralContext
    }

    fun activePlatformId(): String? = synchronized(lock) { activePlatformId }

    fun ephemeralPurgeCount(): Int = synchronized(lock) { ephemeralPurgeCounter }

    fun isSessionTainted(): Boolean = synchronized(lock) { sessionTaintedFlag }

    /**
     * Burn-after-reading purge: immediately drops all raw UI tree nodes and long page text
     * while preserving structured quotes and platform statuses.
     */
    fun burnEphemeralUiContext(): Boolean = synchronized(lock) {
        val hadContext = activeEphemeralContext != null
        if (hadContext) {
            activeEphemeralContext = null
            ephemeralPurgeCounter += 1
        }
        hadContext
    }

    /** Switches focus to [nextPlatformId], burning any prior platform's ephemeral UI context first. */
    fun switchToPlatform(nextPlatformId: String) = synchronized(lock) {
        if (activeEphemeralContext != null) {
            activeEphemeralContext = null
            ephemeralPurgeCounter += 1
        }
        activePlatformId = nextPlatformId
    }

    fun incrementPlatformStep(platformId: String, isDetailPage: Boolean = false): Int = synchronized(lock) {
        val state = platforms[platformId] ?: return@synchronized 0
        state.stepsUsed += 1
        if (isDetailPage) {
            state.detailPagesVisited += 1
        }
        state.stepsUsed
    }

    fun platformSnapshot(platformId: String): PlatformRunSnapshot? = synchronized(lock) {
        platforms[platformId]?.toSnapshot()
    }

    /**
     * Records a structured quote candidate. Tainted entries are strictly isolated away from clean
     * rankings and are never synced to [MemoryBlackboardDriver].
     */
    fun recordQuote(
        candidate: QuoteCandidate,
        memoryDriver: MemoryBlackboardDriver? = null,
    ) = synchronized(lock) {
        val bounded = candidate.copy(
            titleSummary = candidate.titleSummary.trim().take(MAX_TITLE_SUMMARY_CHARS),
            shopOrChannel = candidate.shopOrChannel.trim().ifEmpty { candidate.platformName }.take(MAX_SHOP_CHARS),
        )
        val state = platforms.getOrPut(bounded.platformId) {
            MutablePlatformState(
                PriceComparePlatformTarget(
                    platformId = bounded.platformId,
                    platformName = bounded.platformName,
                    packageName = "",
                ),
            )
        }
        if (bounded.tainted) {
            sessionTaintedFlag = true
            taintedQuotes += bounded
            state.status = PlatformStatus.TAINTED_ISOLATED
            state.statusNote = bounded.taintDetail ?: "GATE1_TAINT_DETECTED"
            if (activeEphemeralContext?.platformId == bounded.platformId) {
                activeEphemeralContext = null
                ephemeralPurgeCounter += 1
            }
            return@synchronized
        }

        if (state.status == PlatformStatus.TAINTED_ISOLATED) {
            return@synchronized
        }
        state.cleanQuotes += bounded
        state.status = PlatformStatus.COLLECTED
        if (state.statusNote.isBlank()) {
            state.statusNote = "已采集 ${state.cleanQuotes.size} 条报价"
        }

        if (memoryDriver != null) {
            val specTag = bounded.specNormalization.unitPriceLabel
                ?: if (bounded.specNeedsVerification) "规格待核对" else bounded.specNormalization.rawSpec
            val compactValue = "${bounded.platformName}|${bounded.shopOrChannel}|${bounded.displayPrice}|$specTag|${bounded.titleSummary.take(48)}"
            memoryDriver.execute(
                CapabilityCall(
                    callId = "pc-memo-${bounded.platformId}-${state.cleanQuotes.size}",
                    domain = SkillDomain.GENERAL,
                    capability = MemoryBlackboardDriver.CAP_WRITE,
                    arguments = mapOf(
                        "key" to "price_compare.${bounded.platformId}.${state.cleanQuotes.size}",
                        "value" to compactValue,
                    ),
                    declaredRisk = SkillRiskTier.L1_LOW,
                ),
            )
        }
    }

    /** Marks a platform status and immediately burns ephemeral UI context on terminal states. */
    fun markPlatformStatus(
        platformId: String,
        status: PlatformStatus,
        note: String = "",
    ) = synchronized(lock) {
        val state = platforms[platformId] ?: return@synchronized
        if (status == PlatformStatus.TAINTED_ISOLATED) {
            sessionTaintedFlag = true
        }
        if (state.status != PlatformStatus.TAINTED_ISOLATED || status == PlatformStatus.TAINTED_ISOLATED) {
            state.status = status
            if (note.isNotBlank()) {
                state.statusNote = note
            }
        }
        if (status != PlatformStatus.PENDING && activeEphemeralContext?.platformId == platformId) {
            activeEphemeralContext = null
            ephemeralPurgeCounter += 1
        }
    }

    /** Builds a deterministic sorted cross-platform summary, marking unclear specs as pending verification. */
    fun buildSummary(): PriceCompareSummary = synchronized(lock) {
        val snapshots = platforms.values.map { it.toSnapshot() }
        val allClean = snapshots.flatMap { it.quotes }.filterNot { it.tainted }
        val distinctBaseUnits = allClean.mapNotNull { it.specNormalization.baseUnitLabel }.toSet()
        val comparableUnitCount = allClean.count { it.specNormalization.unitPrice != null }
        val sortByComparableUnitPrice = comparableUnitCount >= 2 && distinctBaseUnits.size == 1

        val ranked = if (sortByComparableUnitPrice) {
            // Keep verified comparable unit-price quotes ordered strictly by unitPrice ascending first,
            // and place unverified-spec quotes (`unitPrice == null`) at the tail sorted by total price
            // so a single unclear-spec quote never scrambles comparable unit-price ranking.
            allClean.sortedWith(
                compareBy<QuoteCandidate> { if (it.specNormalization.unitPrice != null) 0 else 1 }
                    .thenBy { it.specNormalization.unitPrice ?: Double.MAX_VALUE }
                    .thenBy { it.priceYuan }
                    .thenBy { it.platformId },
            )
        } else {
            allClean.sortedWith(
                compareBy<QuoteCandidate> { it.priceYuan }
                    .thenBy { it.specNormalization.unitPrice ?: Double.MAX_VALUE }
                    .thenBy { it.platformId },
            )
        }
        val unverified = ranked.filter { it.specNeedsVerification }
        val markdown = renderMarkdown(
            query = query,
            ranked = ranked,
            snapshots = snapshots,
            taintedCount = taintedQuotes.size,
            sortedByUnit = sortByComparableUnitPrice,
            hasUnverifiedTail = sortByComparableUnitPrice && unverified.isNotEmpty(),
        )
        PriceCompareSummary(
            sessionId = sessionId,
            query = query,
            rankedCleanQuotes = ranked,
            taintedIsolatedCount = taintedQuotes.size,
            unverifiedSpecQuotes = unverified,
            platformSnapshots = snapshots,
            renderedMarkdown = markdown,
        )
    }

    private fun MutablePlatformState.toSnapshot(): PlatformRunSnapshot = PlatformRunSnapshot(
        platformId = target.platformId,
        platformName = target.platformName,
        packageName = target.packageName,
        status = status,
        stepsUsed = stepsUsed,
        detailPagesVisited = detailPagesVisited,
        statusNote = statusNote,
        quotes = cleanQuotes.toList(),
    )

    private fun renderMarkdown(
        query: String,
        ranked: List<QuoteCandidate>,
        snapshots: List<PlatformRunSnapshot>,
        taintedCount: Int,
        sortedByUnit: Boolean,
        hasUnverifiedTail: Boolean = false,
    ): String = buildString {
        append("### 横向比价摘要：").append(query).append('\n')
        val sortNote = when {
            sortedByUnit && hasUnverifiedTail -> "按统一折算单价升序（规格待核对项列于末尾）"
            sortedByUnit -> "按统一折算单价升序"
            else -> "按标示总价升序"
        }
        append("- 排序依据：").append(sortNote).append('\n')
        if (ranked.isEmpty()) {
            append("- 暂无有效可比报价\n")
        } else {
            ranked.forEachIndexed { idx, quote ->
                val specDesc = buildString {
                    if (quote.specNormalization.rawSpec.isNotBlank()) {
                        append(quote.specNormalization.rawSpec)
                    }
                    quote.specNormalization.unitPriceLabel?.let { unit ->
                        if (isNotEmpty()) append(" · ")
                        append("折算 ").append(unit)
                    }
                    if (quote.specNeedsVerification) {
                        if (isNotEmpty()) append(' ')
                        append("[规格待核对]")
                    }
                }
                append(idx + 1).append(". ")
                    .append(quote.platformName).append("（").append(quote.shopOrChannel).append("） ")
                    .append(quote.displayPrice).append(" · ")
                    .append(specDesc).append(" · ")
                    .append(quote.titleSummary).append('\n')
            }
        }
        val nonCollected = snapshots.filter { it.status != PlatformStatus.COLLECTED }
        if (nonCollected.isNotEmpty()) {
            append("- 未完成/让权平台：")
            append(
                nonCollected.joinToString("；") { snap ->
                    "${snap.platformName}=${snap.status.name}${if (snap.statusNote.isNotBlank()) "(${snap.statusNote})" else ""}"
                },
            )
            append('\n')
        }
        if (taintedCount > 0) {
            append("- 污染隔离：已拦截并隔离 ").append(taintedCount).append(" 条可疑页面记录（未纳入排序与蒸馏）\n")
        }
    }

    companion object {
        private const val MAX_TITLE_SUMMARY_CHARS = 120
        private const val MAX_SHOP_CHARS = 48
    }
}
