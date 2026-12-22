package org.mobileagent.v2.app.quant

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class QuantRuntimeModuleTest {
    @Test
    fun `select route follows fast orchestrator local preference and cloud configuration`() {
        val cases = listOf(
            RouteCase(false, false, false, false, QuantBackendRoute.FALLBACK_NONE),
            RouteCase(false, true, true, true, QuantBackendRoute.FALLBACK_NONE),
            RouteCase(true, true, true, false, QuantBackendRoute.LOCAL_EMBEDDED),
            RouteCase(true, true, true, true, QuantBackendRoute.LOCAL_EMBEDDED),
            RouteCase(true, true, false, true, QuantBackendRoute.CLOUD_FLASH),
            RouteCase(true, false, true, true, QuantBackendRoute.CLOUD_FLASH),
            RouteCase(true, false, false, true, QuantBackendRoute.CLOUD_FLASH),
            RouteCase(true, true, false, false, QuantBackendRoute.FALLBACK_NONE),
            RouteCase(true, false, false, false, QuantBackendRoute.FALLBACK_NONE),
            RouteCase(true, false, true, false, QuantBackendRoute.FALLBACK_NONE),
        )
        for (case in cases) {
            assertEquals(
                case.expected,
                QuantRuntimePolicy.selectRoute(
                    fastOrchestratorEnabled = case.fastEnabled,
                    preferLocalModel = case.preferLocal,
                    localModelReady = case.localReady,
                    cloudConfigured = case.cloudConfigured,
                ),
                case.toString(),
            )
        }
    }

    @Test
    fun `local model unload threshold starts at ui hidden boundary`() {
        assertEquals(20, QuantRuntimePolicy.TRIM_MEMORY_UI_HIDDEN_LEVEL)
        for (level in listOf(Int.MIN_VALUE, -1, 0, 5, 19)) {
            assertFalse(QuantRuntimePolicy.shouldUnloadLocalModel(level), "level=$level")
        }
        for (level in listOf(20, 21, 40, 60, 80, 100, Int.MAX_VALUE)) {
            assertTrue(QuantRuntimePolicy.shouldUnloadLocalModel(level), "level=$level")
        }
    }

    @Test
    fun `route enum exposes explicit fallback sentinel`() {
        assertEquals(
            listOf("LOCAL_EMBEDDED", "CLOUD_FLASH", "FALLBACK_NONE"),
            QuantBackendRoute.entries.map { it.name },
        )
    }

    private data class RouteCase(
        val fastEnabled: Boolean,
        val preferLocal: Boolean,
        val localReady: Boolean,
        val cloudConfigured: Boolean,
        val expected: QuantBackendRoute,
    )
}