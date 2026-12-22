package org.mobileagent.v2.app.ui.widget

import org.mobileagent.v2.app.MainTab
import org.mobileagent.v2.app.ui.input.MarsControlConfig

/** Stable vertical regions of the workbench drawer. */
internal enum class MarsWorkbenchDrawerZone {
    HEADER,
    SCROLLABLE_BODY,
    BOTTOM_DOCK,
}

/**
 * Pure drawer layout and visibility policy.
 *
 * The View only renders this policy; control preferences and elder-care state remain owned by
 * their existing sources and are passed in as immutable snapshots.
 */
internal object MarsWorkbenchDrawerLayout {
    const val PANEL_WIDTH_DP = 304
    const val BODY_WEIGHT = 1f

    val zones: List<MarsWorkbenchDrawerZone> = listOf(
        MarsWorkbenchDrawerZone.HEADER,
        MarsWorkbenchDrawerZone.SCROLLABLE_BODY,
        MarsWorkbenchDrawerZone.BOTTOM_DOCK,
    )

    fun dockTabs(control: MarsControlConfig, elderCare: Boolean): List<MainTab> =
        if (elderCare) {
            listOf(MainTab.SETTINGS)
        } else {
            MainTab.drawerTabs(control)
        }
}
