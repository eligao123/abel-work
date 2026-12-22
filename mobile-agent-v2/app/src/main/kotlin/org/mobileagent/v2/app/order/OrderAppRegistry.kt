package org.mobileagent.v2.app.order

data class OrderAppCandidate(val packageName: String, val aliases: Set<String>, val categories: Set<String>)

interface OrderAppRegistryStore {
    fun load(): Map<String, String>
    fun save(bindings: Map<String, String>)
}

fun interface OrderAppVisibilityProbe {
    fun visiblePackages(): Set<String>
}

class MemoryOrderAppRegistryStore : OrderAppRegistryStore {
    private var values: Map<String, String> = emptyMap()
    override fun load() = values.toMap()
    override fun save(bindings: Map<String, String>) { values = bindings.toMap() }
}

data class AppResolution(
    val packageName: String?,
    val shouldAsk: Boolean,
    val haltHint: String? = null,
    val awaitingSessionChoice: Boolean = false,
)

class OrderAppRegistry(
    private val store: OrderAppRegistryStore,
    candidates: List<OrderAppCandidate> = DEFAULT_CANDIDATES,
) {
    private val candidatesByPackage = candidates.associateBy { it.packageName }
    private val sessionChoices = mutableMapOf<String, String>()
    private val askedSessions = mutableSetOf<String>()

    fun bind(aliasOrPackage: String, packageName: String) {
        require(packageName in candidatesByPackage)
        val key = aliasOrPackage.trim().lowercase()
        require(key.isNotEmpty())
        store.save(store.load() + (key to packageName))
    }

    fun resolve(sessionId: String, requested: String?, visiblePackages: Set<String>): AppResolution {
        sessionChoices[sessionId]?.let { return AppResolution(it, false) }
        val bindings = store.load()
        val requestedKey = requested?.trim()?.lowercase()
        val explicit = requestedKey?.let { key ->
            bindings[key] ?: candidatesByPackage.values.firstOrNull {
                it.packageName == key || it.aliases.any { alias -> alias.equals(key, true) }
            }?.packageName
        }
        if (explicit != null) {
            return if (explicit in visiblePackages) remember(sessionId, explicit)
            else AppResolution(null, false, "The selected app is unavailable. Choose an installed supported app.")
        }
        val available = visiblePackages.intersect(candidatesByPackage.keys)
        if (available.isEmpty()) return AppResolution(null, false, "Install or select a supported app to continue.")
        if (available.size == 1) return remember(sessionId, available.single())
        val firstAsk = askedSessions.add(sessionId)
        return AppResolution(
            packageName = null,
            shouldAsk = firstAsk,
            awaitingSessionChoice = !firstAsk,
        )
    }

    fun resolve(sessionId: String, requested: String?, probe: OrderAppVisibilityProbe): AppResolution =
        resolve(sessionId, requested, probe.visiblePackages())

    fun chooseForSession(sessionId: String, packageName: String): AppResolution {
        require(packageName in candidatesByPackage)
        return remember(sessionId, packageName)
    }

    private fun remember(sessionId: String, packageName: String) = AppResolution(packageName, false).also {
        sessionChoices[sessionId] = packageName
    }

    companion object {
        val DEFAULT_CANDIDATES = listOf(
            OrderAppCandidate("com.sankuai.meituan", setOf("meituan", "美团"), setOf("takeout", "shopping")),
            OrderAppCandidate("me.ele", setOf("eleme", "饿了么"), setOf("takeout")),
            OrderAppCandidate("com.jingdong.app.mall", setOf("jd", "京东"), setOf("shopping")),
            OrderAppCandidate("com.taobao.taobao", setOf("taobao", "淘宝"), setOf("shopping")),
            OrderAppCandidate("com.xunmeng.pinduoduo", setOf("pdd", "拼多多"), setOf("shopping")),
        )
    }
}
