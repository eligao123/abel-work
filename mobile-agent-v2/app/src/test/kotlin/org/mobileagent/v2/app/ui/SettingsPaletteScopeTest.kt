package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SettingsPaletteScopeTest {
    @Test
    fun paletteTargetsIncludeOnlyActiveBuiltSection() {
        val tracker = SettingsPaletteScope<String>()
        val built = listOf("A", "B")
        assertTrue(tracker.onPaletteChanged(null, built).isEmpty())
        assertTrue(tracker.onPaletteChanged("C", built).isEmpty())
        assertEquals(listOf("A"), tracker.onPaletteChanged("A", built))
    }

    @Test
    fun paletteVersionMarksHiddenBuiltSectionStaleUntilReopenedOnce() {
        val tracker = SettingsPaletteScope<String>()
        val built = listOf("A", "B")
        tracker.markSynced("A")
        tracker.markSynced("B")

        assertEquals(listOf("A"), tracker.onPaletteChanged("A", built))
        tracker.markSynced("A")
        assertFalse(tracker.needsSync("A"))
        assertTrue(tracker.needsSync("B"))

        // Navigating to B: no palette change happens during navigation, only one catch-up.
        assertTrue(tracker.needsSync("B"))
        tracker.markSynced("B")
        assertFalse(tracker.needsSync("B"))

        // Returning to B without another theme change must not trigger a full restyle again.
        assertFalse(tracker.needsSync("B"))
    }

    @Test
    fun multipleThemeChangesWhileHiddenStillSyncOnlyOnceOnReopen() {
        val tracker = SettingsPaletteScope<String>()
        val built = listOf("A", "B")
        tracker.markSynced("A")
        tracker.markSynced("B")
        repeat(3) {
            assertEquals(listOf("A"), tracker.onPaletteChanged("A", built))
            tracker.markSynced("A")
        }
        assertFalse(tracker.needsSync("A"))
        assertTrue(tracker.needsSync("B"))

        // Reopening B catches up once to the latest palette version.
        tracker.markSynced("B")
        assertFalse(tracker.needsSync("B"))
        assertEquals(tracker.currentVersion, tracker.appliedVersions["B"])
    }
}