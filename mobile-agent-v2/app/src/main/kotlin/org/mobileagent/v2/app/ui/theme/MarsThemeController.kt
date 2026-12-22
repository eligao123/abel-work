package org.mobileagent.v2.app.ui.theme

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.annotation.MainThread

/**
 * Android binding for the three-state eye-care theme switch.
 * Code-built views read [palette]; XML assets follow via `values-night` (API 31+ app-level night override).
 */
@MainThread
class MarsThemeController(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val listeners = LinkedHashSet<(MarsPalette) -> Unit>()

    var mode: MarsThemeMode = MarsThemeTokens.parseMode(prefs.getString(KEY_MODE, null))
        private set
    var warmNightText: Boolean = prefs.getBoolean(KEY_WARM, false)
        private set

    fun palette(configuration: Configuration = appContext.resources.configuration): MarsPalette =
        MarsThemeTokens.resolve(mode, isSystemNight(configuration), warmNightText)

    fun setMode(next: MarsThemeMode) {
        if (next == mode) return
        mode = next
        prefs.edit().putString(KEY_MODE, next.name).apply()
        notifyListeners()
    }

    fun toggleLightDark(configuration: Configuration = appContext.resources.configuration): MarsThemeMode {
        val next = if (palette(configuration).isDark) MarsThemeMode.EYE_CARE_LIGHT else MarsThemeMode.EYE_CARE_DARK
        setMode(next)
        return next
    }

    /** Drawer chip: 跟随系统 → 护眼深色 → 护眼浅色 → … */
    fun cycle(): MarsThemeMode = MarsThemeTokens.next(mode).also(::setMode)

    fun setWarmNightText(enabled: Boolean) {
        if (enabled == warmNightText) return
        warmNightText = enabled
        prefs.edit().putBoolean(KEY_WARM, enabled).apply()
        notifyListeners()
    }

    fun addListener(listener: (MarsPalette) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (MarsPalette) -> Unit) {
        listeners -= listener
    }

    /** Call from `Activity.onConfigurationChanged` / `onCreate` so FOLLOW_SYSTEM tracks the system. */
    fun onConfigurationChanged() = notifyListeners()

    /**
     * One-time startup migration: clears any legacy app-level `setApplicationNightMode` override
     * so `FOLLOW_SYSTEM` tracks the system UI mode accurately without triggering Activity recreation.
     */
    fun applyNightOverride() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (prefs.getBoolean(KEY_CLEARED_APP_NIGHT_OVERRIDE, false)) return
        runCatching {
            val manager = appContext.getSystemService(UiModeManager::class.java) ?: return
            manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_AUTO)
            prefs.edit().putBoolean(KEY_CLEARED_APP_NIGHT_OVERRIDE, true).apply()
        }
    }

    private fun notifyListeners() {
        val palette = palette()
        listeners.toList().forEach { it(palette) }
    }

    companion object {
        private const val PREFS = "mars_theme_prefs"
        private const val KEY_MODE = "theme_mode"
        private const val KEY_WARM = "warm_night_text"
        private const val KEY_CLEARED_APP_NIGHT_OVERRIDE = "cleared_app_night_override"

        fun isSystemNight(configuration: Configuration): Boolean =
            (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

        fun label(mode: MarsThemeMode): String = when (mode) {
            MarsThemeMode.FOLLOW_SYSTEM -> "跟随系统"
            MarsThemeMode.EYE_CARE_DARK -> "护眼深色"
            MarsThemeMode.EYE_CARE_LIGHT -> "护眼浅色"
        }
    }
}
