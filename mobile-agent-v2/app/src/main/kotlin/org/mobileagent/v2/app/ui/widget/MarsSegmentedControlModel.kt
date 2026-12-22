package org.mobileagent.v2.app.ui.widget

/** Pure state model used by [MarsSegmentedControlView] and JVM contract tests. */
data class MarsSegmentedControlModel(
    val optionCount: Int,
    val selectedIndex: Int = 0,
) {
    init {
        require(optionCount > 0)
        require(selectedIndex in 0 until optionCount)
    }

    fun select(index: Int): MarsSegmentedControlModel = copy(selectedIndex = index.coerceIn(0, optionCount - 1))
}
