package org.mobileagent.v2.app.ui.timeline

internal object AccessibilityRecovery {
    const val LABEL = "无障碍服务已断开 · 点此恢复"

    fun visible(systemEnabled: Boolean, serviceBound: Boolean): Boolean =
        !(systemEnabled && serviceBound)
}
