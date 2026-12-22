package org.mobileagent.v2.app.ui.widget

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.MainTab
import org.mobileagent.v2.app.ui.input.MarsControlConfig
import java.io.File

class MarsWorkbenchDrawerLayoutTest {
    @Test
    fun drawerHasFixedHeaderBodyAndDockWithOnlyTheBodyUsingRemainingHeight() {
        assertEquals(
            listOf(
                MarsWorkbenchDrawerZone.HEADER,
                MarsWorkbenchDrawerZone.SCROLLABLE_BODY,
                MarsWorkbenchDrawerZone.BOTTOM_DOCK,
            ),
            MarsWorkbenchDrawerLayout.zones,
        )
        assertEquals(1f, MarsWorkbenchDrawerLayout.BODY_WEIGHT)

        val source = drawerViewSource()
        assertTrue(source.contains("private val headerArea = LinearLayout(context)"))
        assertTrue(source.contains("private val bodyScroll = ScrollView(context)"))
        assertTrue(source.contains("private val bottomDock = LinearLayout(context)"))
        assertTrue(
            source.contains(
                "LayoutParams.MATCH_PARENT,\n                0,\n                MarsWorkbenchDrawerLayout.BODY_WEIGHT,",
            ),
        )
        assertTrue(source.contains("MarsWorkbenchDrawerLayout.dockTabs(control, elderCare)"))
        assertTrue(source.contains("点击上方「新建对话」开始记录。"))
    }

    @Test
    fun dockFailsClosedForDeveloperToolsAndElderCare() {
        val standard = MarsControlConfig()
        val developer = MarsControlConfig(
            developerToolsEnabled = true,
            priceComparisonEnabled = true,
        )

        assertEquals(listOf(MainTab.SETTINGS), MarsWorkbenchDrawerLayout.dockTabs(standard, elderCare = false))

        val developerTabs = MarsWorkbenchDrawerLayout.dockTabs(developer, elderCare = false)
        assertTrue(developerTabs.containsAll(listOf(MainTab.SANDBOX, MainTab.AUDIT, MainTab.QUANT, MainTab.WORKSTATION)))
        assertTrue(MainTab.PRICE_COMPARISON in developerTabs)

        for (control in listOf(standard, developer, developer.copy(priceComparisonEnabled = false))) {
            assertEquals(listOf(MainTab.SETTINGS), MarsWorkbenchDrawerLayout.dockTabs(control, elderCare = true))
            assertFalse(MainTab.WORKSTATION in MarsWorkbenchDrawerLayout.dockTabs(control, elderCare = true))
        }
        assertFalse(
            MainTab.PRICE_COMPARISON in MarsWorkbenchDrawerLayout.dockTabs(
                developer.copy(priceComparisonEnabled = false),
                elderCare = false,
            ),
        )
    }

    private fun drawerViewSource(): String {
        val root = sequenceOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first(File::isDirectory)
        return File(root, "org/mobileagent/v2/app/ui/widget/MarsWorkbenchDrawerView.kt").readText()
    }
}
