package org.mobileagent.v2.app.order

import android.content.Context

class SharedPreferencesOrderAppRegistryStore(context: Context) : OrderAppRegistryStore {
    private val prefs = context.applicationContext.getSharedPreferences("order_app_registry", Context.MODE_PRIVATE)
    override fun load(): Map<String, String> = prefs.all.mapNotNull { (key, value) ->
        (value as? String)?.let { key to it }
    }.toMap()
    override fun save(bindings: Map<String, String>) {
        prefs.edit().clear().also { editor -> bindings.forEach(editor::putString) }.apply()
    }
}

class AndroidOrderAppVisibilityProbe(context: Context) : OrderAppVisibilityProbe {
    private val packageManager = context.applicationContext.packageManager
    override fun visiblePackages(): Set<String> = OrderAppRegistry.DEFAULT_CANDIDATES.asSequence()
        .map { it.packageName }
        .filter { packageName -> packageManager.getLaunchIntentForPackage(packageName) != null }
        .toSet()
}
