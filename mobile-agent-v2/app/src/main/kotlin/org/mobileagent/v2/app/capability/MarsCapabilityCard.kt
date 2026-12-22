package org.mobileagent.v2.app.capability

import org.mobileagent.v2.kernel.StrictJsonCodec

enum class MarsCapabilityCard(val id: String, val title: String) {
    QUANT_RECONCILE("quant_reconcile", "量化对账面板"),
    HASH_AUDIT("hash_audit", "哈希审计回放"),
    WORKSTATION_TERMINAL("workstation_terminal", "终端工作站"),
    SECURITY_RANGE("security_range", "本地安全靶场");

    private val capability get() = MarsCapabilityRegistry.capabilities.first { it.id == id }
    val summary get() = capability.description
    val requiresConfirmation get() = capability.policy == MarsCapabilityRegistry.Policy.CONFIRM_ONLY

    companion object {
        const val ABEL_HOST_INSPECT_ID = "abel_host_inspect"
        const val ABEL_HOST_TASK_ID = "abel_host_task"

        internal fun isAbelCapabilityId(id: String): Boolean =
            id == ABEL_HOST_INSPECT_ID || id == ABEL_HOST_TASK_ID

        internal fun fromId(id: String): MarsCapabilityCard? = entries.firstOrNull { it.id == id }

        internal fun encode(cards: List<MarsCapabilityCard>): String =
            StrictJsonCodec.encode(mapOf("capabilities" to cards.map { it.id }))

        internal fun decode(raw: String?): List<MarsCapabilityCard> = runCatching {
            val ids = StrictJsonCodec().parseObject(requireNotNull(raw))["capabilities"] as List<*>
            ids.mapNotNull { (it as? String)?.let(::fromId) }.distinct().take(3)
        }.getOrDefault(emptyList())
    }
}
