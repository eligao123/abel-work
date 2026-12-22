package org.mobileagent.v2.app.ui

/**
 * Pure Kotlin lazy registry for settings section views. Builders are only invoked when a section is
 * explicitly opened, and each key is built at most once for the lifetime of the registry.
 */
internal class LazySectionRegistry<K, V>(
    initialBuilders: Map<K, () -> V> = emptyMap(),
) {
    private val builders = LinkedHashMap<K, () -> V>(initialBuilders)
    private val built = LinkedHashMap<K, V>()

    fun register(key: K, builder: () -> V): LazySectionRegistry<K, V> {
        if (!built.containsKey(key)) {
            builders[key] = builder
        }
        return this
    }

    fun contains(key: K): Boolean = builders.containsKey(key) || built.containsKey(key)

    fun isBuilt(key: K): Boolean = built.containsKey(key)

    fun getOrNull(key: K): V? = built[key]

    fun getOrBuild(key: K): Pair<V, Boolean> {
        built[key]?.let { return it to false }
        val builder = builders[key]
            ?: throw IllegalArgumentException("No builder registered for key: $key")
        val value = builder()
        built[key] = value
        return value to true
    }

    fun builtKeys(): Set<K> = built.keys.toSet()

    fun builtValues(): Collection<V> = built.values.toList()
}

/**
 * Tracks palette versions per built settings section so hidden sections are only restyled once when
 * reopened after a theme change, while the currently visible section is restyled immediately.
 */
internal class SectionPaletteVersionTracker<K> {
    var currentVersion: Int = 0
        private set

    val appliedVersions: MutableMap<K, Int> = mutableMapOf()

    fun onPaletteChanged(active: K?, builtKeys: Collection<K>): List<K> {
        currentVersion += 1
        if (active == null || active !in builtKeys) return emptyList()
        return listOf(active)
    }

    fun markSynced(key: K) {
        appliedVersions[key] = currentVersion
    }

    fun needsSync(key: K): Boolean = appliedVersions[key] != currentVersion
}

internal typealias SettingsPaletteScope<K> = SectionPaletteVersionTracker<K>