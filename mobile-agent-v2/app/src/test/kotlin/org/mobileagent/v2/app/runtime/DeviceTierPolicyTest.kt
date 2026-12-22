package org.mobileagent.v2.app.runtime

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DeviceTierPolicyTest {

    @Test
    fun `3gb and 4gb devices map to low tier`() {
        assertEquals(DeviceTier.LOW, DeviceTierPolicy.fromMemoryMetrics(3072, 192, false, 8).tier)
        assertEquals(DeviceTier.LOW, DeviceTierPolicy.fromMemoryMetrics(4096, 256, false, 8).tier)
    }

    @Test
    fun `6gb and 8gb devices map to mid tier`() {
        assertEquals(DeviceTier.MID, DeviceTierPolicy.fromMemoryMetrics(6144, 256, false, 8).tier)
        assertEquals(DeviceTier.MID, DeviceTierPolicy.fromMemoryMetrics(8192, 384, false, 8).tier)
    }

    @Test
    fun `12gb and 16gb flagships with enough cores map to high tier`() {
        assertEquals(DeviceTier.HIGH, DeviceTierPolicy.fromMemoryMetrics(12288, 512, false, 8).tier)
        assertEquals(DeviceTier.HIGH, DeviceTierPolicy.fromMemoryMetrics(16384, 512, false, 8).tier)
    }

    @Test
    fun `isLowRamDevice forces low tier even on high ram hardware`() {
        val budget = DeviceTierPolicy.fromMemoryMetrics(12288, 512, isLowRamDevice = true, cpuCores = 8)
        assertEquals(DeviceTier.LOW, budget.tier)
        assertEquals(DeviceTierPolicy.budgetFor(DeviceTier.LOW), budget)
    }

    @Test
    fun `low cpu core count acts as a safety fallback`() {
        assertEquals(DeviceTier.MID, DeviceTierPolicy.fromMemoryMetrics(12288, 512, false, 4).tier)
        assertEquals(DeviceTier.MID, DeviceTierPolicy.fromMemoryMetrics(16384, 512, false, 5).tier)
        assertEquals(DeviceTier.LOW, DeviceTierPolicy.fromMemoryMetrics(16384, 512, false, 2).tier)
        assertEquals(DeviceTier.LOW, DeviceTierPolicy.fromMemoryMetrics(16384, 512, false, 0).tier)
    }

    @Test
    fun `small app memory class prevents high tier`() {
        assertEquals(DeviceTier.MID, DeviceTierPolicy.fromMemoryMetrics(12288, 128, false, 8).tier)
        assertEquals(DeviceTier.HIGH, DeviceTierPolicy.fromMemoryMetrics(12288, 256, false, 8).tier)
    }

    @Test
    fun `tier budgets expose monotonic visual and cache limits`() {
        val low = DeviceTierPolicy.budgetFor(DeviceTier.LOW)
        val mid = DeviceTierPolicy.budgetFor(DeviceTier.MID)
        val high = DeviceTierPolicy.budgetFor(DeviceTier.HIGH)

        assertTrue(low.visualQualityTier < mid.visualQualityTier)
        assertTrue(mid.visualQualityTier < high.visualQualityTier)
        assertTrue(low.listCacheLimitRatio < mid.listCacheLimitRatio)
        assertTrue(mid.listCacheLimitRatio < high.listCacheLimitRatio)
        assertTrue(low.panelCacheLimitRatio < mid.panelCacheLimitRatio)
        assertTrue(mid.panelCacheLimitRatio < high.panelCacheLimitRatio)
        assertTrue(low.listCacheMaxEntries < mid.listCacheMaxEntries)
        assertTrue(mid.listCacheMaxEntries < high.listCacheMaxEntries)
        assertTrue(low.backgroundTrimSensitivity > high.backgroundTrimSensitivity)
        assertTrue(low.recommendedImageCacheMb > 0)
        assertEquals(low, DeviceTierPolicy.fromMemoryMetrics(3072, 192, false, 8))
        assertNotEquals(mid, high)
    }

    @Test
    fun `trim action table for low tier trims early and aggressively`() {
        val cases = listOf(
            DeviceTierPolicy.TRIM_MEMORY_RUNNING_MODERATE to TrimAction.TRIM_UI_CACHES,
            DeviceTierPolicy.TRIM_MEMORY_RUNNING_LOW to TrimAction.TRIM_AGGRESSIVE,
            DeviceTierPolicy.TRIM_MEMORY_UI_HIDDEN to TrimAction.TRIM_AGGRESSIVE,
            DeviceTierPolicy.TRIM_MEMORY_BACKGROUND to TrimAction.TRIM_AGGRESSIVE,
            DeviceTierPolicy.TRIM_MEMORY_COMPLETE to TrimAction.TRIM_AGGRESSIVE,
        )
        for ((level, expected) in cases) {
            assertEquals(expected, trimActionFor(DeviceTier.LOW, level), "level=$level")
            assertEquals(expected, DeviceTierPolicy.trimActionFor(DeviceTier.LOW, level), "policy level=$level")
        }
    }

    @Test
    fun `trim action table for mid tier balances cache and background cleanup`() {
        val cases = listOf(
            DeviceTierPolicy.TRIM_MEMORY_RUNNING_MODERATE to TrimAction.NONE,
            DeviceTierPolicy.TRIM_MEMORY_RUNNING_LOW to TrimAction.TRIM_UI_CACHES,
            DeviceTierPolicy.TRIM_MEMORY_UI_HIDDEN to TrimAction.TRIM_UI_CACHES,
            DeviceTierPolicy.TRIM_MEMORY_BACKGROUND to TrimAction.TRIM_AGGRESSIVE,
            DeviceTierPolicy.TRIM_MEMORY_COMPLETE to TrimAction.TRIM_AGGRESSIVE,
        )
        for ((level, expected) in cases) {
            assertEquals(expected, trimActionFor(DeviceTier.MID, level), "level=$level")
        }
    }

    @Test
    fun `trim action table for high tier preserves foreground smoothness`() {
        val cases = listOf(
            DeviceTierPolicy.TRIM_MEMORY_RUNNING_MODERATE to TrimAction.NONE,
            DeviceTierPolicy.TRIM_MEMORY_RUNNING_LOW to TrimAction.NONE,
            DeviceTierPolicy.TRIM_MEMORY_UI_HIDDEN to TrimAction.TRIM_UI_CACHES,
            DeviceTierPolicy.TRIM_MEMORY_BACKGROUND to TrimAction.TRIM_UI_CACHES,
            DeviceTierPolicy.TRIM_MEMORY_COMPLETE to TrimAction.TRIM_AGGRESSIVE,
        )
        for ((level, expected) in cases) {
            assertEquals(expected, trimActionFor(DeviceTier.HIGH, level), "level=$level")
        }
    }

    @Test
    fun `non positive trim levels are no-ops`() {
        for (tier in DeviceTier.entries) {
            assertEquals(TrimAction.NONE, trimActionFor(tier, 0))
            assertEquals(TrimAction.NONE, trimActionFor(tier, -1))
        }
    }
}
