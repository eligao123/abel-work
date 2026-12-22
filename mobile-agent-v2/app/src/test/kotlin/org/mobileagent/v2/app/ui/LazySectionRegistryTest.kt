package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LazySectionRegistryTest {
    private val sections = listOf("MODEL_ORCHESTRATION", "VOICE_PERSONA", "APPEARANCE_ISLAND", "SECURITY_STORAGE", "DEVELOPER_DIAGNOSTICS")

    @Test
    fun buildHomeOnlyLeavesOtherSectionsUnbuilt() {
        val calls = sections.associateWith { 0 }.toMutableMap()
        val registry = LazySectionRegistry<String, String>()
        sections.forEach { section ->
            registry.register(section) {
                calls[section] = calls.getValue(section) + 1
                "view-$section"
            }
        }
        assertTrue(registry.builtKeys().isEmpty())
        assertTrue(registry.builtValues().isEmpty())
        assertTrue(sections.all { calls.getValue(it) == 0 })
        assertTrue(sections.all { registry.contains(it) })
        sections.forEach { assertNull(registry.getOrNull(it)) }
    }

    @Test
    fun openSectionBuildsExactlyOnceAndReusesView() {
        var calls = 0
        val registry = LazySectionRegistry<String, String>()
        registry.register("MODEL_ORCHESTRATION") {
            calls += 1
            "model-view"
        }
        val (first, createdNow) = registry.getOrBuild("MODEL_ORCHESTRATION")
        assertTrue(createdNow)
        assertEquals(1, calls)
        val (second, createdAgain) = registry.getOrBuild("MODEL_ORCHESTRATION")
        assertFalse(createdAgain)
        assertEquals(1, calls)
        assertSame(first, second)
        assertSame(first, registry.getOrNull("MODEL_ORCHESTRATION"))
        assertEquals(setOf("MODEL_ORCHESTRATION"), registry.builtKeys())
    }

    @Test
    fun openThenHomeThenReopenKeepsBuiltCache() {
        var calls = 0
        var activeSection: String? = null
        val registry = LazySectionRegistry<String, String>()
        registry.register("APPEARANCE_ISLAND") {
            calls += 1
            "appearance-view"
        }
        // Home is shown first; the section builder stays idle.
        assertEquals(0, calls)
        activeSection = "APPEARANCE_ISLAND"
        val (first, createdNow) = registry.getOrBuild(activeSection)
        assertTrue(createdNow)
        // Return to home without building anything else.
        activeSection = null
        assertEquals(1, calls)
        // Reopen the same section: reuse cached view and keep builder count at 1.
        activeSection = "APPEARANCE_ISLAND"
        val (again, createdAgain) = registry.getOrBuild(activeSection)
        assertFalse(createdAgain)
        assertSame(first, again)
        assertEquals(1, calls)
    }
}