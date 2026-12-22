package org.mobileagent.v2.app

import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.ui.input.MarsControlConfig

internal enum class MainTab(val index: Int, val title: String) {
    CHAT(0, "对话"),
    AUDIT(1, "哈希审计回放"),
    SETTINGS(2, "设置"),
    SANDBOX(3, "本地安全靶场"),
    QUANT(4, "量化对账面板"),
    WORKSTATION(5, "终端工作站"),
    PRICE_COMPARISON(6, "比价看板");

    fun isAvailable(control: MarsControlConfig): Boolean = when (this) {
        CHAT, SETTINGS -> true
        PRICE_COMPARISON -> control.canUsePriceComparison
        else -> control.developerToolsEnabled
    }

    companion object {
        fun drawerTabs(control: MarsControlConfig): List<MainTab> =
            listOf(SETTINGS, SANDBOX, AUDIT, QUANT, WORKSTATION, PRICE_COMPARISON).filter { it.isAvailable(control) }

        fun forCapability(card: MarsCapabilityCard): MainTab = when (card) {
            MarsCapabilityCard.QUANT_RECONCILE -> QUANT
            MarsCapabilityCard.HASH_AUDIT -> AUDIT
            MarsCapabilityCard.WORKSTATION_TERMINAL -> WORKSTATION
            MarsCapabilityCard.SECURITY_RANGE -> SANDBOX
        }

        fun fromIndex(index: Int): MainTab = entries.firstOrNull { it.index == index } ?: CHAT

        fun resolve(savedKey: String?, runtimeFallback: MainTab? = null): MainTab {
            val fromSaved = parseKeyOrNull(savedKey)
            return fromSaved ?: runtimeFallback ?: CHAT
        }

        private fun parseKeyOrNull(key: String?): MainTab? {
            val trimmed = key?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }?.let { return it }
            val numeric = trimmed.toIntOrNull() ?: return null
            return entries.firstOrNull { it.index == numeric }
        }
    }
}