package org.mobileagent.v2.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings

/** A local navigation shortcut driven solely by the user's initial goal. */
class FastAppLauncher internal constructor(
    private val ownPackageName: String,
    private val settingsTarget: () -> Target?,
    private val installedTargets: () -> List<Target>,
    private val emergencyKilled: () -> Boolean,
    private val dispatchGuard: ((() -> Boolean) -> Boolean?)? = null,
    private val start: (Target) -> Boolean,
) {
    internal constructor(
        ownPackageName: String,
        settingsTarget: () -> Target?,
        installedTargets: () -> List<Target>,
        emergencyKilled: () -> Boolean,
        start: (Target) -> Boolean,
    ) : this(ownPackageName, settingsTarget, installedTargets, emergencyKilled, null, start)

    data class Target(val packageName: String, val activityName: String, val label: String, val settings: Boolean = false)

    fun resolve(goal: String): Target? {
        val goalText = goal.trim()
        val leading = OPEN_INTENT.find(goalText) ?: return null
        val name = goalText.substring(leading.range.last + 1).trimStart()
        if (name.isBlank()) return null
        val settingsName = SETTINGS_NAMES.filter { matchesOpening(name, it) }.maxByOrNull(String::length)
        val matches = installedTargets().filter {
            it.packageName != ownPackageName && it.label.isNotBlank() && matchesOpening(name, it.label)
        }
        if (settingsName != null && matches.none { it.label.length > settingsName.length }) {
            return settingsTarget()?.takeUnless { it.packageName == ownPackageName }
        }
        val longest = matches.maxOfOrNull { it.label.length } ?: return null
        return matches.filter { it.label.length == longest }.distinctBy { it.packageName to it.activityName }.singleOrNull()
    }

    fun launch(target: Target): Boolean {
        if (target.packageName == ownPackageName || Thread.currentThread().isInterrupted || emergencyKilled()) {
            return false
        }
        val guard = dispatchGuard
        return if (guard != null) {
            guard { start(target) } == true
        } else {
            start(target)
        }
    }

    private fun matchesOpening(text: String, label: String): Boolean {
        if (!text.startsWith(label, ignoreCase = true)) return false
        val suffix = text.substring(label.length)
        return suffix.isEmpty() || suffix.first().isWhitespace() || suffix.first() in ",，。:：;；" ||
            CHINESE_CONTINUATIONS.any(suffix::startsWith)
    }

    companion object {
        private val OPEN_INTENT = Regex("^(?:打开|进入|启动|open\\s+)", RegexOption.IGNORE_CASE)
        private val SETTINGS_NAMES = listOf("系统设置", "设置", "Settings")
        private val CHINESE_CONTINUATIONS = listOf("然后", "并", "后", "查看", "查找", "搜索", "调整", "检查")

        internal fun launcherPackageForHomeActivity(packageName: String, activityName: String?): String? =
            packageName.takeUnless {
                // Settings registers a boot-time fallback in the HOME candidate list.
                it == "com.android.settings" && activityName?.substringAfterLast('.') == "FallbackHome"
            }

        @Suppress("DEPRECATION")
        internal fun forContext(
            context: Context,
            bus: EmergencyStopBus,
            generation: Any? = bus.dispatchGeneration(),
            submitNavigation: (String, () -> Boolean) -> Boolean = { _, start -> start() },
        ): FastAppLauncher {
            val manager = context.packageManager
            return FastAppLauncher(
                ownPackageName = context.packageName,
                settingsTarget = {
                    manager.resolveActivity(
                        Intent(Settings.ACTION_SETTINGS),
                        PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY,
                    )?.activityInfo?.takeIf { it.exported && it.packageName != "android" }?.let {
                        Target(it.packageName, it.name, "Settings", settings = true)
                    }
                },
                installedTargets = {
                    manager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                        .mapNotNull { entry ->
                            entry.activityInfo?.takeIf { it.exported }?.let {
                                Target(it.packageName, it.name, entry.loadLabel(manager).toString().trim())
                            }
                        }
                },
                emergencyKilled = {
                    generation == null || bus.dispatchGeneration() !== generation
                },
                dispatchGuard = { submit ->
                    if (generation == null) {
                        false
                    } else {
                        bus.withDispatchGuard(generation, submit) == true
                    }
                },
                start = { target ->
                    val intent = if (target.settings) Intent(Settings.ACTION_SETTINGS)
                    else Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    intent.component = ComponentName(target.packageName, target.activityName)
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        submitNavigation(target.packageName) {
                            context.startActivity(intent)
                            true
                        }
                    } catch (_: android.content.ActivityNotFoundException) {
                        false
                    } catch (_: SecurityException) {
                        false
                    }
                },
            )
        }
    }
}
