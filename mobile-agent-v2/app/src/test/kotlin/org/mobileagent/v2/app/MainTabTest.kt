package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.ui.input.MarsControlConfig

class MainTabTest {
    @Test
    fun `enum exposes unique stable indices names and display titles`() {
        val expected = listOf(
            "CHAT" to "对话",
            "AUDIT" to "哈希审计回放",
            "SETTINGS" to "设置",
            "SANDBOX" to "本地安全靶场",
            "QUANT" to "量化对账面板",
            "WORKSTATION" to "终端工作站",
            "PRICE_COMPARISON" to "比价看板",
        )
        assertEquals(expected, MainTab.entries.map { it.name to it.title })
        assertEquals((0..6).toList(), MainTab.entries.map { it.index })
        assertEquals(7, MainTab.entries.size)
        assertEquals(7, MainTab.entries.map { it.name }.toSet().size)
        assertEquals(7, MainTab.entries.map { it.index }.toSet().size)
        assertEquals(7, MainTab.entries.map { it.title }.toSet().size)
    }

    @Test
    fun `availability and drawer tabs respect developer and price comparison gates`() {
        val defaults = MarsControlConfig()
        assertTrue(MainTab.CHAT.isAvailable(defaults))
        assertTrue(MainTab.SETTINGS.isAvailable(defaults))
        assertFalse(MainTab.SANDBOX.isAvailable(defaults))
        assertFalse(MainTab.AUDIT.isAvailable(defaults))
        assertFalse(MainTab.QUANT.isAvailable(defaults))
        assertFalse(MainTab.WORKSTATION.isAvailable(defaults))
        assertFalse(MainTab.PRICE_COMPARISON.isAvailable(defaults))
        assertEquals(listOf(MainTab.SETTINGS), MainTab.drawerTabs(defaults))

        val developer = MarsControlConfig(developerToolsEnabled = true)
        for (tab in listOf(MainTab.SANDBOX, MainTab.AUDIT, MainTab.QUANT, MainTab.WORKSTATION)) {
            assertTrue(tab.isAvailable(developer), tab.name)
        }
        assertFalse(MainTab.PRICE_COMPARISON.isAvailable(developer))
        assertEquals(
            listOf(MainTab.SETTINGS, MainTab.SANDBOX, MainTab.AUDIT, MainTab.QUANT, MainTab.WORKSTATION),
            MainTab.drawerTabs(developer),
        )

        val experimental = MarsControlConfig(developerToolsEnabled = true, priceComparisonEnabled = true)
        assertTrue(MainTab.PRICE_COMPARISON.isAvailable(experimental))
        assertEquals(MainTab.drawerTabs(developer) + MainTab.PRICE_COMPARISON, MainTab.drawerTabs(experimental))

        val priceOnly = MarsControlConfig(priceComparisonEnabled = true)
        assertFalse(MainTab.PRICE_COMPARISON.isAvailable(priceOnly))
        assertEquals(listOf(MainTab.SETTINGS), MainTab.drawerTabs(priceOnly))
    }

    @Test
    fun `capability cards map exhaustively to their destination tab`() {
        assertEquals(MainTab.QUANT, MainTab.forCapability(MarsCapabilityCard.QUANT_RECONCILE))
        assertEquals(MainTab.AUDIT, MainTab.forCapability(MarsCapabilityCard.HASH_AUDIT))
        assertEquals(MainTab.WORKSTATION, MainTab.forCapability(MarsCapabilityCard.WORKSTATION_TERMINAL))
        assertEquals(MainTab.SANDBOX, MainTab.forCapability(MarsCapabilityCard.SECURITY_RANGE))
        assertEquals(MarsCapabilityCard.entries.size, listOf(
            MarsCapabilityCard.QUANT_RECONCILE,
            MarsCapabilityCard.HASH_AUDIT,
            MarsCapabilityCard.WORKSTATION_TERMINAL,
            MarsCapabilityCard.SECURITY_RANGE,
        ).map { MainTab.forCapability(it) }.toSet().size)
    }

    @Test
    fun `index lookup and saved-key resolution handle boundaries and malformed keys`() {
        for (tab in MainTab.entries) {
            assertEquals(tab, MainTab.fromIndex(tab.index))
            assertEquals(tab, MainTab.resolve(tab.name))
            assertEquals(tab, MainTab.resolve("  ${tab.name.lowercase()}  "))
            assertEquals(tab, MainTab.resolve(tab.index.toString()))
        }
        assertEquals(MainTab.CHAT, MainTab.fromIndex(-1))
        assertEquals(MainTab.CHAT, MainTab.fromIndex(MainTab.entries.size))
        assertEquals(MainTab.CHAT, MainTab.fromIndex(Int.MAX_VALUE))
        assertEquals(MainTab.QUANT, MainTab.resolve(" ", runtimeFallback = MainTab.QUANT))
        assertEquals(MainTab.QUANT, MainTab.resolve("unknown", runtimeFallback = MainTab.QUANT))
        assertEquals(MainTab.QUANT, MainTab.resolve("999", runtimeFallback = MainTab.QUANT))
        assertEquals(MainTab.CHAT, MainTab.resolve("unknown", runtimeFallback = null))
        assertEquals(MainTab.CHAT, MainTab.resolve(null, runtimeFallback = null))
    }
}