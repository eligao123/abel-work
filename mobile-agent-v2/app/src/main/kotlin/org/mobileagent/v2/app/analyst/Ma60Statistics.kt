package org.mobileagent.v2.app.analyst

import java.time.LocalDate

internal enum class DeviationBucket { B_DEEP_BELOW, B_SOFT_BELOW, B_NEAR_MA60, B_SOFT_ABOVE, B_EXT_ABOVE }
internal enum class BreadthGrade { G_UNKNOWN, G_BROAD_WEAK, G_MIXED_TRANS, G_CONSTRUCTIVE, G_BROAD_STRONG }
internal enum class Coverage { OK, INSUFFICIENT_DATA, STALE }
internal enum class Crossing { UP, DOWN, NONE, UNKNOWN }
internal enum class Slope { FALLING, FLAT, RISING, UNKNOWN }
internal enum class TrendRegime { REGIME_BULL_ALIGN, REGIME_PULLBACK, REGIME_REBOUND, REGIME_BEAR_ALIGN, REGIME_UNKNOWN }
internal enum class PriceSeriesMode { QFQ, RAW_FALLBACK }
internal enum class CalibrationStatus { GOOD, MARGINAL, DEGRADED, INSUFFICIENT }

internal data class DailyClose(val day: LocalDate, val price: Double?)
internal data class DailyBar(
    val day: LocalDate,
    val open: Double?,
    val high: Double?,
    val low: Double?,
    val close: Double?,
    val volume: Double?,
)
internal data class CalibrationSummary(
    val samples: Int,
    val brierScore: Double?,
    val baselineBrier: Double?,
    val skillScore: Double?,
    val status: CalibrationStatus,
)
internal data class Ma60State(
    val day: LocalDate,
    val price: Double,
    val ma60: Double,
    val deviation: Double,
    val bucket: DeviationBucket,
    val ma20: Double? = null,
    val trendRegime: TrendRegime = TrendRegime.REGIME_UNKNOWN,
    val vol20: Double? = null,
    val volZScore: Double? = null,
    val volumeRatio20: Double? = null,
    val drawdown60: Double? = null,
    val atrRatio14: Double? = null,
    val volEffective: Double? = null,
    val volatilityMethod: String? = null,
    val efficiencyRatio20: Double? = null,
)

internal data class TransitionRow(val counts: Map<DeviationBucket, Int>) {
    val sampleSize = counts.values.sum()
    val weight = sampleSize / (sampleSize + Ma60Statistics.ALPHA)
    val probabilities = DeviationBucket.entries.associateWith {
        (counts.getValue(it) + Ma60Statistics.ALPHA / DeviationBucket.entries.size) /
            (sampleSize + Ma60Statistics.ALPHA)
    }
    val bullish = probabilities.getValue(DeviationBucket.B_SOFT_ABOVE) +
        probabilities.getValue(DeviationBucket.B_EXT_ABOVE)
    val bearish = probabilities.getValue(DeviationBucket.B_SOFT_BELOW) +
        probabilities.getValue(DeviationBucket.B_DEEP_BELOW)
    val neutral = probabilities.getValue(DeviationBucket.B_NEAR_MA60)
}

internal data class Transition5dRow(
    val counts: Map<DeviationBucket, Int>,
    val prior: Map<DeviationBucket, Double>,
) {
    val sampleSize = counts.values.sum()
    val weight = sampleSize / (sampleSize + Ma60Statistics.ALPHA_5D)
    val probabilities = DeviationBucket.entries.associateWith {
        (counts.getValue(it) + Ma60Statistics.ALPHA_5D * prior.getValue(it)) /
            (sampleSize + Ma60Statistics.ALPHA_5D)
    }
    val bullish = probabilities.getValue(DeviationBucket.B_SOFT_ABOVE) + probabilities.getValue(DeviationBucket.B_EXT_ABOVE)
    val bearish = probabilities.getValue(DeviationBucket.B_SOFT_BELOW) + probabilities.getValue(DeviationBucket.B_DEEP_BELOW)
    val neutral = probabilities.getValue(DeviationBucket.B_NEAR_MA60)
}

internal data class SymbolAnalysis(
    val symbol: String,
    val coverage: Coverage,
    val validDays: Int,
    val lastDay: LocalDate?,
    val fetchFailed: Boolean,
    val state: Ma60State? = null,
    val slope: Slope = Slope.UNKNOWN,
    val crossing: Crossing = Crossing.UNKNOWN,
    val unusualMove: Boolean? = null,
    val transitions: Map<DeviationBucket, TransitionRow> = emptyMap(),
    val priceSeriesMode: PriceSeriesMode = PriceSeriesMode.QFQ,
    val calibration: CalibrationSummary = CalibrationSummary(0, null, null, null, CalibrationStatus.INSUFFICIENT),
    val transitions5d: Map<DeviationBucket, Transition5dRow> = emptyMap(),
    val calibration5d: CalibrationSummary = CalibrationSummary(0, null, null, null, CalibrationStatus.INSUFFICIENT),
)

internal data class MarketBreadth(val valid: Int, val above: Int, val crossings: Map<Crossing, Int>) {
    val ratio = if (valid == 0) null else above.toDouble() / valid
    val grade = when {
        ratio == null -> BreadthGrade.G_UNKNOWN
        ratio < 0.35 -> BreadthGrade.G_BROAD_WEAK
        ratio < 0.55 -> BreadthGrade.G_MIXED_TRANS
        ratio < 0.75 -> BreadthGrade.G_CONSTRUCTIVE
        else -> BreadthGrade.G_BROAD_STRONG
    }
}

internal object Ma60Statistics {
    const val WINDOW = 60
    const val TAU1 = 0.02
    const val TAU2 = 0.06
    const val ALPHA = 5.0
    const val ALPHA_5D = 20.0
    private const val SLOPE_THRESHOLD = 0.005
    private const val SLOPE_SESSIONS = 5L
    private const val CALIBRATION_WARMUP = 30

    fun bucket(deviation: Double): DeviationBucket = when {
        deviation <= -TAU2 -> DeviationBucket.B_DEEP_BELOW
        deviation < -TAU1 -> DeviationBucket.B_SOFT_BELOW
        deviation <= TAU1 -> DeviationBucket.B_NEAR_MA60
        deviation < TAU2 -> DeviationBucket.B_SOFT_ABOVE
        else -> DeviationBucket.B_EXT_ABOVE
    }

    fun analyze(symbol: String, raw: List<DailyClose>, asOf: LocalDate, fetchFailed: Boolean = false): SymbolAnalysis {
        return analyzeBars(symbol, raw.map { DailyBar(it.day, null, null, null, it.price, null) }, asOf, fetchFailed)
    }

    fun analyzeBars(
        symbol: String,
        raw: List<DailyBar>,
        asOf: LocalDate,
        fetchFailed: Boolean = false,
        priceSeriesMode: PriceSeriesMode = PriceSeriesMode.QFQ,
    ): SymbolAnalysis {
        val closes = raw.asSequence()
            .filter { it.day <= asOf && ShanghaiSessions.isSession(it.day) }
            .mapNotNull { bar -> bar.close?.takeIf { it.isFinite() && it > 0 }?.let { bar.day to (it to bar) } }
            .groupBy({ it.first }, { it.second })
            .mapNotNull { (day, values) -> values.distinctBy { it.first }.singleOrNull()?.let { day to it } }
            .sortedBy { it.first }
        val lastDay = closes.lastOrNull()?.first
        if (closes.size < WINDOW) return SymbolAnalysis(
            symbol, Coverage.INSUFFICIENT_DATA, closes.size, lastDay, fetchFailed,
            priceSeriesMode = priceSeriesMode,
        )
        if (lastDay != asOf || fetchFailed) return SymbolAnalysis(
            symbol, Coverage.STALE, closes.size, lastDay, fetchFailed,
            priceSeriesMode = priceSeriesMode,
        )

        val historicalVols = mutableListOf<Double>()
        val states = closes.indices.drop(WINDOW - 1).map { endIndex ->
            val window = closes.subList(endIndex - WINDOW + 1, endIndex + 1)
            val (day, pair) = window.last()
            val price = pair.first
            val scale = window.maxOf { it.second.first }
            val ma60 = (window.sumOf { it.second.first / scale } / WINDOW) * scale
            val deviation = (price - ma60) / ma60
            val recent20 = window.takeLast(20).map { it.second.first }
            val ma20 = recent20.average()
            val returns = window.takeLast(21).map { it.second.first }.zipWithNext().map { (a, b) -> kotlin.math.ln(b / a) }
            val vol20 = returns.takeIf { it.size >= 2 }?.let { values ->
                val mean = values.average()
                kotlin.math.sqrt(values.sumOf { (it - mean) * (it - mean) } / (values.size - 1))
            }?.takeIf { it.isFinite() }
            val atrRatio = atrRatio14(closes, endIndex)
            val volatilityMethod = if (atrRatio != null) "ATR14/CLOSE" else "VOL20"
            val rawVol = atrRatio ?: vol20
            val absFloor = if (atrRatio != null) 0.008 else 0.006
            val recentVols = historicalVols.takeLast(200)
            val median = median(recentVols)
            val volEffective = rawVol?.let { maxOf(it, (median ?: 0.0) * 0.5, absFloor) }
            val volZ = volEffective?.let { deviation / (if (atrRatio != null) it / 1.25 else it) }?.takeIf { it.isFinite() }
            rawVol?.takeIf { it.isFinite() && it >= 0.0 }?.let(historicalVols::add)
            val volumes = window.dropLast(1)
                .mapNotNull { it.second.second.volume?.takeIf { v -> v.isFinite() && v >= 0 } }
                .takeLast(20)
            val volumeRatio = pair.second.volume?.takeIf { it.isFinite() && it >= 0 }
                ?.let { latest -> volumes.takeIf { it.size == 20 }?.average()?.takeIf { it > 0 }?.let { latest / it } }
                ?.takeIf { it.isFinite() }
            val peak = window.maxOf { row -> maxOf(row.second.first, row.second.second.high?.takeIf { it.isFinite() && it > 0 } ?: row.second.first) }
            val drawdown = ((peak - price) / peak).takeIf { it.isFinite() && it >= 0 }
            val path = closes.subList(endIndex - 20, endIndex + 1).map { it.second.first }
            val pathLength = path.zipWithNext().sumOf { (a, b) -> kotlin.math.abs(b - a) }
            val efficiencyRatio = (if (pathLength <= 1e-12) 0.0 else kotlin.math.abs(path.last() - path.first()) / pathLength)
                .coerceIn(0.0, 1.0)
            val regime = when {
                price > ma20 && ma20 > ma60 -> TrendRegime.REGIME_BULL_ALIGN
                price < ma20 && ma20 > ma60 -> TrendRegime.REGIME_PULLBACK
                price > ma20 && ma20 < ma60 -> TrendRegime.REGIME_REBOUND
                price < ma20 && ma20 < ma60 -> TrendRegime.REGIME_BEAR_ALIGN
                else -> TrendRegime.REGIME_UNKNOWN
            }
            Ma60State(day, price, ma60, deviation, bucket(deviation), ma20, regime, vol20, volZ, volumeRatio, drawdown,
                atrRatio, volEffective, volatilityMethod, efficiencyRatio)
        }
        val current = states.last()
        val previous = states.getOrNull(states.lastIndex - 1)?.takeIf { adjacent(it, current) }
        val crossing = when {
            previous == null -> Crossing.UNKNOWN
            previous.deviation <= 0.0 && current.deviation > 0.0 -> Crossing.UP
            previous.deviation >= 0.0 && current.deviation < 0.0 -> Crossing.DOWN
            else -> Crossing.NONE
        }
        val unusualMove = previous?.let {
            kotlin.math.abs(current.bucket.ordinal - it.bucket.ordinal) >= 2 ||
                crossing == Crossing.UP || crossing == Crossing.DOWN
        }
        val slopeReference = states.getOrNull(states.lastIndex - SLOPE_SESSIONS.toInt())
        val slope = if (slopeReference != null &&
            states.takeLast(SLOPE_SESSIONS.toInt() + 1).zipWithNext().all { (a, b) -> adjacent(a, b) }
        ) {
            val change = current.ma60 / slopeReference.ma60 - 1.0
            when {
                change < -SLOPE_THRESHOLD -> Slope.FALLING
                change > SLOPE_THRESHOLD -> Slope.RISING
                else -> Slope.FLAT
            }
        } else Slope.UNKNOWN
        val counts = states.zipWithNext().filter { (from, to) -> adjacent(from, to) }
            .groupingBy { (from, to) -> from.bucket to to.bucket }.eachCount()
        val transitions = DeviationBucket.entries.associateWith { from ->
            TransitionRow(DeviationBucket.entries.associateWith { to -> counts[from to to] ?: 0 })
        }
        val calibration = calibrate(states)
        val pairs5d = fiveDayPairs(states)
        val transitions5d = DeviationBucket.entries.associateWith { from ->
            val prior = priorFiveDayRow(transitions, from)
            val counts5d = DeviationBucket.entries.associateWith { to -> pairs5d.count { it.from.bucket == from && it.to.bucket == to } }
            Transition5dRow(counts5d, prior)
        }
        val calibration5d = calibrate5d(states)
        return SymbolAnalysis(symbol, Coverage.OK, closes.size, lastDay, fetchFailed, current, slope, crossing, unusualMove,
            transitions, priceSeriesMode, calibration, transitions5d, calibration5d)
    }

    private data class Pair5d(val startIndex: Int, val from: Ma60State, val to: Ma60State)

    private fun fiveDayPairs(states: List<Ma60State>): List<Pair5d> = states.indices.mapNotNull { start ->
        val end = start + 5
        if (end >= states.size || (start until end).any { !adjacent(states[it], states[it + 1]) }) null
        else Pair5d(start, states[start], states[end])
    }

    private fun priorFiveDayRow(transitions: Map<DeviationBucket, TransitionRow>, from: DeviationBucket): Map<DeviationBucket, Double> {
        var row = DeviationBucket.entries.associateWith { transitions.getValue(from).probabilities.getValue(it) }
        repeat(4) {
            val prior = row
            row = DeviationBucket.entries.associateWith { to ->
                DeviationBucket.entries.sumOf { middle -> prior.getValue(middle) * transitions.getValue(middle).probabilities.getValue(to) }
            }
        }
        return row
    }

    private fun calibrate5d(states: List<Ma60State>): CalibrationSummary {
        val pairs = fiveDayPairs(states)
        if (pairs.size <= CALIBRATION_WARMUP + 5) return CalibrationSummary(0, null, null, null, CalibrationStatus.INSUFFICIENT)
        var score = 0.0
        for (t in CALIBRATION_WARMUP + 5 until pairs.size) {
            val eval = pairs[t]
            val history = pairs.takeWhile { it.startIndex <= eval.startIndex - 5 }
            val oneDay = states.zipWithNext().mapIndexedNotNull { index, (a, b) ->
                if (index < eval.startIndex && adjacent(a, b)) a.bucket to b.bucket else null
            }
            val oneDayRows = DeviationBucket.entries.associateWith { from ->
                val counts = DeviationBucket.entries.associateWith { to -> oneDay.count { it.first == from && it.second == to } }
                TransitionRow(counts)
            }
            val prior = priorFiveDayRow(oneDayRows, eval.from.bucket)
            val counts = DeviationBucket.entries.associateWith { to -> history.count { it.from.bucket == eval.from.bucket && it.to.bucket == to } }
            val predicted = Transition5dRow(counts, prior)
            val probs = doubleArrayOf(predicted.bullish, predicted.neutral, predicted.bearish)
            val actual = classIndex(eval.to.bucket)
            score += probs.indices.sumOf { (probs[it] - if (it == actual) 1.0 else 0.0).let { e -> e * e } }
        }
        return calibrationSummary(score, 2.0 / 3.0, pairs.size - (CALIBRATION_WARMUP + 5))
    }

    private fun calibrate(states: List<Ma60State>): CalibrationSummary {
        val pairs = states.zipWithNext().filter { (a, b) -> adjacent(a, b) }
        if (pairs.size <= CALIBRATION_WARMUP) return CalibrationSummary(0, null, null, null, CalibrationStatus.INSUFFICIENT)
        var score = 0.0
        var baseline = 0.0
        var samples = 0
        for (t in CALIBRATION_WARMUP until pairs.size) {
            val history = pairs.subList(0, t)
            val fromBucket = pairs[t].first.bucket
            val counts = DeviationBucket.entries.associateWith { bucket -> history.count { it.first.bucket == fromBucket && it.second.bucket == bucket } }
            val row = TransitionRow(counts)
            val predicted = doubleArrayOf(row.bullish, row.neutral, row.bearish)
            val actualBucket = pairs[t].second.bucket
            val actualClass = when(actualBucket) {
                DeviationBucket.B_SOFT_ABOVE, DeviationBucket.B_EXT_ABOVE -> 0
                DeviationBucket.B_NEAR_MA60 -> 1
                else -> 2
            }
            score += predicted.indices.sumOf { (predicted[it] - if (it == actualClass) 1.0 else 0.0).let { e -> e * e } }
            // Uniform three-class prior is the fixed naive baseline for every scored step.
            baseline += 2.0 / 3.0
            samples++
        }
        return calibrationSummary(score, baseline / samples, samples)
    }

    private fun calibrationSummary(score: Double, baselineBrier: Double, samples: Int): CalibrationSummary {
        val brier = score / samples
        val skill = if (baselineBrier <= 1e-9) null else 1.0 - brier / baselineBrier
        val status = when {
            skill == null -> CalibrationStatus.INSUFFICIENT
            skill > 0.02 -> CalibrationStatus.GOOD
            skill >= -0.02 -> CalibrationStatus.MARGINAL
            else -> CalibrationStatus.DEGRADED
        }
        return CalibrationSummary(samples, brier, baselineBrier, skill, status)
    }

    private fun classIndex(bucket: DeviationBucket) = when (bucket) {
        DeviationBucket.B_SOFT_ABOVE, DeviationBucket.B_EXT_ABOVE -> 0
        DeviationBucket.B_NEAR_MA60 -> 1
        else -> 2
    }

    private fun median(values: List<Double>): Double? = values.takeIf { it.isNotEmpty() }?.sorted()?.let {
        if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2.0
    }

    private fun atrRatio14(closes: List<Pair<LocalDate, Pair<Double, DailyBar>>>, end: Int): Double? {
        if (end < 14) return null
        val initialRanges = mutableListOf<Double>()
        var atr: Double? = null
        for (i in 1..end) {
            val bar = closes[i].second.second
            val previous = closes[i - 1].second.first
            val high = bar.high?.takeIf { it.isFinite() && it > 0.0 }
            val low = bar.low?.takeIf { it.isFinite() && it > 0.0 }
            if (high == null || low == null || high < low || !adjacentDays(closes[i - 1].first, closes[i].first)) {
                initialRanges.clear()
                atr = null
                continue
            }
            val trueRange = maxOf(high - low, kotlin.math.abs(high - previous), kotlin.math.abs(low - previous))
            if (atr == null) {
                initialRanges += trueRange
                if (initialRanges.size == 14) atr = initialRanges.average()
            } else {
                atr = (atr!! * 13.0 + trueRange) / 14.0
            }
        }
        return atr?.let { (it / closes[end].second.first).takeIf { ratio -> ratio.isFinite() && ratio >= 0.0 } }
    }

    private fun adjacentDays(a: LocalDate, b: LocalDate) = a == ShanghaiSessions.previousSession(b)

    fun breadth(symbols: List<SymbolAnalysis>): MarketBreadth {
        val valid = symbols.filter { it.coverage == Coverage.OK }
        return MarketBreadth(
            valid.size,
            valid.count { it.state!!.deviation > 0.0 },
            Crossing.entries.associateWith { crossing -> valid.count { it.crossing == crossing } },
        )
    }

    private fun adjacent(a: Ma60State, b: Ma60State): Boolean = a.day == ShanghaiSessions.previousSession(b.day)
}
