package org.mobileagent.v2.app.runtime

import android.app.ActivityManager
import android.content.Context

/** Coarse device capability bucket derived from RAM, memory class and CPU cores. */
enum class DeviceTier { LOW, MID, HIGH }

/** UI cache trimming response selected for a device tier and Android trim level. */
enum class TrimAction { NONE, TRIM_UI_CACHES, TRIM_AGGRESSIVE }

/** Pure numeric resource budget associated with a [DeviceTier]. */
data class DeviceTierBudget(
    val tier: DeviceTier,
    val visualQualityTier: Int,
    val recommendedImageCacheMb: Int,
    val listCacheLimitRatio: Double,
    val panelCacheLimitRatio: Double,
    val listCacheMaxEntries: Int,
    val panelCacheMaxEntries: Int,
    val backgroundTrimSensitivity: Int,
) {
    val recommendedVisualQuality: Int get() = visualQualityTier
    val listCacheCapRatio: Double get() = listCacheLimitRatio
    val panelCacheCapRatio: Double get() = panelCacheLimitRatio
    val trimSensitivity: Int get() = backgroundTrimSensitivity
}

object DeviceTierPolicy {
    // Standard ComponentCallbacks2 integer values (kept here to avoid Android hard dependency).
    const val TRIM_MEMORY_RUNNING_MODERATE: Int = 5
    const val TRIM_MEMORY_RUNNING_LOW: Int = 10
    const val TRIM_MEMORY_RUNNING_CRITICAL: Int = 15
    const val TRIM_MEMORY_UI_HIDDEN: Int = 20
    const val TRIM_MEMORY_BACKGROUND: Int = 40
    const val TRIM_MEMORY_MODERATE: Int = 60
    const val TRIM_MEMORY_COMPLETE: Int = 80

    const val HIGH_TIER_MIN_CORES: Int = 6
    const val MID_TIER_MIN_CORES: Int = 3
    const val HIGH_TIER_MIN_MEMORY_CLASS_MB: Int = 256

    private val LOW_BUDGET = DeviceTierBudget(
        tier = DeviceTier.LOW,
        visualQualityTier = 0,
        recommendedImageCacheMb = 24,
        listCacheLimitRatio = 0.35,
        panelCacheLimitRatio = 0.40,
        listCacheMaxEntries = 24,
        panelCacheMaxEntries = 2,
        backgroundTrimSensitivity = 2,
    )

    private val MID_BUDGET = DeviceTierBudget(
        tier = DeviceTier.MID,
        visualQualityTier = 1,
        recommendedImageCacheMb = 64,
        listCacheLimitRatio = 0.60,
        panelCacheLimitRatio = 0.65,
        listCacheMaxEntries = 48,
        panelCacheMaxEntries = 4,
        backgroundTrimSensitivity = 1,
    )

    private val HIGH_BUDGET = DeviceTierBudget(
        tier = DeviceTier.HIGH,
        visualQualityTier = 2,
        recommendedImageCacheMb = 128,
        listCacheLimitRatio = 1.0,
        panelCacheLimitRatio = 1.0,
        listCacheMaxEntries = 96,
        panelCacheMaxEntries = 8,
        backgroundTrimSensitivity = 0,
    )

    fun budgetFor(tier: DeviceTier): DeviceTierBudget = when (tier) {
        DeviceTier.LOW -> LOW_BUDGET
        DeviceTier.MID -> MID_BUDGET
        DeviceTier.HIGH -> HIGH_BUDGET
    }

    fun resolveTier(
        totalRamMb: Int,
        memoryClassMb: Int = 0,
        isLowRamDevice: Boolean = false,
        cpuCores: Int = 8,
    ): DeviceTier {
        val safeRamMb = totalRamMb.coerceAtLeast(0)
        val safeCores = cpuCores.coerceAtLeast(1)
        return when {
            isLowRamDevice || safeRamMb <= 4096 || safeCores < MID_TIER_MIN_CORES -> DeviceTier.LOW
            safeRamMb <= 8192 || safeCores < HIGH_TIER_MIN_CORES -> DeviceTier.MID
            memoryClassMb in 1 until HIGH_TIER_MIN_MEMORY_CLASS_MB -> DeviceTier.MID
            else -> DeviceTier.HIGH
        }
    }

    fun fromMemoryMetrics(
        totalRamMb: Int,
        memoryClassMb: Int = 0,
        isLowRamDevice: Boolean = false,
        cpuCores: Int = 8,
    ): DeviceTierBudget = budgetFor(
        resolveTier(
            totalRamMb = totalRamMb,
            memoryClassMb = memoryClassMb,
            isLowRamDevice = isLowRamDevice,
            cpuCores = cpuCores,
        ),
    )

    /** Thin Android adapter; all decision logic above remains pure JVM testable. */
    fun fromContext(context: Context): DeviceTierBudget {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        runCatching { activityManager?.getMemoryInfo(memoryInfo) }
        val totalRamMb = if (memoryInfo.totalMem > 0L) {
            (memoryInfo.totalMem / (1024L * 1024L)).toInt()
        } else {
            0
        }
        return fromMemoryMetrics(
            totalRamMb = totalRamMb,
            memoryClassMb = activityManager?.memoryClass ?: 0,
            isLowRamDevice = activityManager?.isLowRamDevice ?: false,
            cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
        )
    }

    fun trimActionFor(tier: DeviceTier, trimLevel: Int): TrimAction =
        computeTrimAction(tier, trimLevel)
}

private fun computeTrimAction(tier: DeviceTier, trimLevel: Int): TrimAction {
    if (trimLevel <= 0) return TrimAction.NONE
    return when (tier) {
        DeviceTier.LOW -> when {
            trimLevel >= DeviceTierPolicy.TRIM_MEMORY_RUNNING_LOW -> TrimAction.TRIM_AGGRESSIVE
            trimLevel >= DeviceTierPolicy.TRIM_MEMORY_RUNNING_MODERATE -> TrimAction.TRIM_UI_CACHES
            else -> TrimAction.NONE
        }
        DeviceTier.MID -> when {
            trimLevel >= DeviceTierPolicy.TRIM_MEMORY_BACKGROUND -> TrimAction.TRIM_AGGRESSIVE
            trimLevel >= DeviceTierPolicy.TRIM_MEMORY_RUNNING_LOW -> TrimAction.TRIM_UI_CACHES
            else -> TrimAction.NONE
        }
        DeviceTier.HIGH -> when {
            trimLevel >= DeviceTierPolicy.TRIM_MEMORY_MODERATE -> TrimAction.TRIM_AGGRESSIVE
            trimLevel >= DeviceTierPolicy.TRIM_MEMORY_RUNNING_CRITICAL -> TrimAction.TRIM_UI_CACHES
            else -> TrimAction.NONE
        }
    }
}

/** Pure-JVM friendly trim action entry point. */
fun trimActionFor(tier: DeviceTier, trimLevel: Int): TrimAction =
    computeTrimAction(tier, trimLevel)
