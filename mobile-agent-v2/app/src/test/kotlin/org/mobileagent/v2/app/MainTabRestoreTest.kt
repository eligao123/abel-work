package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MainTabRestoreTest {
    @Test
    fun `resolves saved tab name or numeric index with runtime fallback and safe default`() {
        assertEquals(MainTab.QUANT, MainTab.resolve("QUANT", runtimeFallback = MainTab.CHAT))
        assertEquals(MainTab.WORKSTATION, MainTab.resolve("WORKSTATION", runtimeFallback = MainTab.CHAT))
        assertEquals(MainTab.WORKSTATION, MainTab.resolve("workstation", runtimeFallback = MainTab.QUANT))
        assertEquals(MainTab.SETTINGS, MainTab.resolve("settings", runtimeFallback = MainTab.CHAT))
        assertEquals(MainTab.AUDIT, MainTab.resolve("1", runtimeFallback = MainTab.QUANT))
        assertEquals(MainTab.QUANT, MainTab.resolve("4", runtimeFallback = MainTab.CHAT))
        assertEquals(MainTab.WORKSTATION, MainTab.resolve("5", runtimeFallback = MainTab.CHAT))

        // Invalid or missing saved keys fall back to TaskRuntime tab first, then CHAT (index 0).
        assertEquals(MainTab.WORKSTATION, MainTab.resolve(null, runtimeFallback = MainTab.WORKSTATION))
        assertEquals(MainTab.QUANT, MainTab.resolve(null, runtimeFallback = MainTab.QUANT))
        assertEquals(MainTab.SANDBOX, MainTab.resolve("", runtimeFallback = MainTab.SANDBOX))
        assertEquals(MainTab.AUDIT, MainTab.resolve("NOT_A_TAB", runtimeFallback = MainTab.AUDIT))
        assertEquals(MainTab.QUANT, MainTab.resolve("99", runtimeFallback = MainTab.QUANT))
        assertEquals(MainTab.CHAT, MainTab.resolve("-1", runtimeFallback = null))
        assertEquals(MainTab.CHAT, MainTab.resolve("BOGUS", runtimeFallback = null))

        assertEquals(MainTab.QUANT, MainTab.fromIndex(4))
        assertEquals(MainTab.WORKSTATION, MainTab.fromIndex(5))
        assertEquals(MainTab.CHAT, MainTab.fromIndex(-1))
        assertEquals(MainTab.CHAT, MainTab.fromIndex(100))
    }
}
