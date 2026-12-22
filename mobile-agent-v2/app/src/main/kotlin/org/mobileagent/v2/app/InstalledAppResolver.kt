package org.mobileagent.v2.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.provider.ContactsContract
import android.provider.Settings
import org.mobileagent.v2.app.fastbrain.DeviceEnvironmentAppCatalog
import org.mobileagent.v2.app.fastbrain.DeviceEnvironmentDetector
import java.text.Normalizer
import java.util.Locale
import java.util.TimeZone

/** Lightweight descriptor for an installed launchable application entry. */
data class InstalledAppEntry(
    val packageName: String,
    val label: String,
    val activityName: String? = null,
    val isSystemApp: Boolean = false,
)

/** Deterministic resolution outcome emitted by [InstalledAppResolver]. */
sealed class AppResolveResult {
    data class Resolved(
        val packageName: String,
        val displayLabel: String,
        val matchedBy: String,
        val activityName: String? = null,
        val standardIntentUri: String? = null,
    ) : AppResolveResult()

    data class Blocked(
        val reasonCode: String,
        val detail: String,
    ) : AppResolveResult()

    data class NotInstalled(
        val query: String,
        val detail: String,
    ) : AppResolveResult()
}

/** Deterministic launch outcome emitted by [InstalledAppResolver.launch]. */
sealed class AppLaunchOutcome {
    data class Launched(val packageName: String, val displayLabel: String) : AppLaunchOutcome()
    data class NotInstalled(val query: String, val detail: String) : AppLaunchOutcome()
    data class Blocked(val reasonCode: String, val detail: String) : AppLaunchOutcome()
    data class Failed(val packageName: String, val detail: String) : AppLaunchOutcome()
}

/**
 * Pure-JVM testable, fail-closed dynamic app resolver & launcher.
 *
 * 1. Queries installed `ACTION_MAIN` + `CATEGORY_LAUNCHER` apps first and matches normalized
 *    display names (case/space/punctuation-insensitive across Chinese & English).
 * 2. Falls back to curated high-frequency app package aliases checked via `hasLaunchablePackage`
 *    (`PackageManager.getLaunchIntentForPackage`) so `targetSdk = 35` package visibility limits
 *    are handled gracefully without adding `QUERY_ALL_PACKAGES` to `AndroidManifest.xml`.
 * 3. Strictly rejects own-package, blacklisted/dangerous system packages, and active emergency stop.
 */
class InstalledAppResolver(
    private val ownPackageName: String,
    private val queryLauncherEntries: () -> List<InstalledAppEntry>,
    private val hasLaunchablePackage: (String) -> Boolean,
    private val launchByPackage: (packageName: String, activityName: String?) -> Boolean,
    private val emergencyKilled: () -> Boolean = { false },
    private val dispatchGuard: ((() -> Boolean) -> Boolean?)? = null,
    private val blockedPackages: Set<String> = DEFAULT_BLOCKED_PACKAGES,
    private val aliasPackages: Map<String, List<String>> = DEFAULT_APP_ALIASES,
    private val labelAliases: Map<String, List<String>> = DEFAULT_SYSTEM_LABEL_ALIASES,
    private val launchContactsIntent: (() -> Boolean)? = null,
    private val probeLaunchableEntry: ((String) -> InstalledAppEntry?)? = null,
) {
    private val normalizedAliases: Map<String, List<String>> = aliasPackages
        .entries
        .associate { (k, v) -> normalizeLabel(k) to v }

    private val normalizedLabelAliases: Map<String, List<String>> = labelAliases
        .entries
        .associate { (k, v) -> normalizeLabel(k) to v.map(::normalizeLabel) }

    fun isBlockedPackage(packageName: String): Boolean {
        val norm = packageName.trim().lowercase(Locale.ROOT)
        return norm == ownPackageName.trim().lowercase(Locale.ROOT) || norm in blockedPackages
    }

    /** Resolves an explicit [packageName] and/or [appName] without mutating device state. */
    fun resolve(packageName: String? = null, appName: String? = null): AppResolveResult {
        val cleanPkg = packageName?.trim()?.takeIf { it.isNotEmpty() }
        val cleanName = appName?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanPkg == null && cleanName == null) {
            return AppResolveResult.Blocked("INVALID_LAUNCH_TARGET", "packageName and appName must not both be blank")
        }

        val installedEntries = runCatching { queryLauncherEntries() }.getOrDefault(emptyList())

        if (cleanPkg != null) {
            if (!isValidPackageSyntax(cleanPkg)) {
                return AppResolveResult.Blocked("INVALID_PACKAGE_NAME", "Invalid package name syntax: $cleanPkg")
            }
            if (isBlockedPackage(cleanPkg)) {
                return AppResolveResult.Blocked("BLOCKED_PACKAGE", "Launching blocked or self package '$cleanPkg' is forbidden")
            }
            val directEntry = installedEntries.firstOrNull { it.packageName == cleanPkg }
            if (directEntry != null) {
                return AppResolveResult.Resolved(
                    packageName = directEntry.packageName,
                    displayLabel = directEntry.label.ifBlank { cleanName ?: directEntry.packageName },
                    matchedBy = MATCH_EXACT_PACKAGE,
                    activityName = directEntry.activityName,
                )
            }
            if (runCatching { hasLaunchablePackage(cleanPkg) }.getOrDefault(false)) {
                return AppResolveResult.Resolved(
                    packageName = cleanPkg,
                    displayLabel = cleanName ?: cleanPkg,
                    matchedBy = MATCH_EXACT_PACKAGE,
                )
            }
            return AppResolveResult.NotInstalled(
                query = cleanPkg,
                detail = "目标应用未安装或无可启动入口 ($cleanPkg)",
            )
        }

        // cleanName is non-null here; allow callers that passed a package name in appName too.
        val targetQuery = cleanName!!
        if (isValidPackageSyntax(targetQuery)) {
            return resolve(packageName = targetQuery, appName = null)
        }

        val normQuery = normalizeLabel(targetQuery)
        if (normQuery.isEmpty()) {
            return AppResolveResult.Blocked("INVALID_LAUNCH_TARGET", "Normalized app name is empty")
        }

        // 1. Dynamic match against PackageManager launcher entries first.
        val allowedEntries = installedEntries.filterNot { isBlockedPackage(it.packageName) }
        val exactMatches = allowedEntries.filter { normalizeLabel(it.label) == normQuery }
        if (exactMatches.isNotEmpty()) {
            val aliasPreferred = normalizedAliases[normQuery].orEmpty()
            val picked = exactMatches.firstOrNull { it.packageName in aliasPreferred } ?: exactMatches.first()
            return AppResolveResult.Resolved(
                packageName = picked.packageName,
                displayLabel = picked.label.ifBlank { targetQuery },
                matchedBy = MATCH_LAUNCHER_LABEL,
                activityName = picked.activityName,
            )
        }

        // Prefix / normalized contains match on launcher labels (e.g. "美团" matching "美团-美好生活小帮手").
        val prefixMatches = allowedEntries
            .filter { entry ->
                val normLabel = normalizeLabel(entry.label)
                normLabel.isNotEmpty() && (normLabel.startsWith(normQuery) || normQuery.startsWith(normLabel))
            }
            .sortedBy { normalizeLabel(it.label).length }
        if (prefixMatches.size == 1) {
            val picked = prefixMatches.single()
            return AppResolveResult.Resolved(
                packageName = picked.packageName,
                displayLabel = picked.label.ifBlank { targetQuery },
                matchedBy = MATCH_LAUNCHER_LABEL,
                activityName = picked.activityName,
            )
        }

        // 1.5. Curated system label aliases (e.g. Samsung "联系人"/"联络人" for "通讯录", "设定" for "设置").
        val labelCandidates = normalizedLabelAliases[normQuery].orEmpty()
        if (labelCandidates.isNotEmpty()) {
            val aliasPreferred = normalizedAliases[normQuery].orEmpty()
            for (candidateLabel in labelCandidates) {
                val labelMatches = allowedEntries.filter { normalizeLabel(it.label) == candidateLabel }
                if (labelMatches.isNotEmpty()) {
                    val picked = labelMatches.firstOrNull { it.packageName in aliasPreferred } ?: labelMatches.first()
                    return AppResolveResult.Resolved(
                        packageName = picked.packageName,
                        displayLabel = picked.label.ifBlank { targetQuery },
                        matchedBy = MATCH_ALIAS_FALLBACK,
                        activityName = picked.activityName,
                    )
                }
            }
        }

        // 2. Curated alias fallback probed through hasLaunchablePackage (getLaunchIntentForPackage).
        val aliasCandidates = normalizedAliases[normQuery]
            ?: normalizedAliases.entries
                .filter { (aliasKey, _) -> aliasKey.length >= 2 && normQuery == aliasKey }
                .flatMap { it.value }
        if (aliasCandidates.isNotEmpty()) {
            for (candidatePkg in aliasCandidates) {
                if (isBlockedPackage(candidatePkg)) {
                    return AppResolveResult.Blocked("BLOCKED_PACKAGE", "Alias target '$candidatePkg' is blocked")
                }
                val entry = allowedEntries.firstOrNull { it.packageName == candidatePkg }
                if (entry != null) {
                    return AppResolveResult.Resolved(
                        packageName = entry.packageName,
                        displayLabel = entry.label.ifBlank { targetQuery },
                        matchedBy = MATCH_ALIAS_FALLBACK,
                        activityName = entry.activityName,
                    )
                }
                if (runCatching { hasLaunchablePackage(candidatePkg) }.getOrDefault(false)) {
                    return AppResolveResult.Resolved(
                        packageName = candidatePkg,
                        displayLabel = targetQuery,
                        matchedBy = MATCH_ALIAS_FALLBACK,
                    )
                }
            }
            if (normQuery in CONTACTS_ALIAS_KEYS && launchContactsIntent != null) {
                return AppResolveResult.Resolved(
                    packageName = "",
                    displayLabel = targetQuery,
                    matchedBy = MATCH_STANDARD_INTENT_FALLBACK,
                    activityName = null,
                    standardIntentUri = CONTACTS_INTENT_URI,
                )
            }
            return AppResolveResult.NotInstalled(
                query = targetQuery,
                detail = "未检测到已安装的应用「$targetQuery」(候选包 ${aliasCandidates.joinToString("/")} 均未安装)",
            )
        }

        // 3. Standard Android Contacts Intent fallback when no launcher entry or candidate package matched.
        if (normQuery in CONTACTS_ALIAS_KEYS && launchContactsIntent != null) {
            return AppResolveResult.Resolved(
                packageName = "",
                displayLabel = targetQuery,
                matchedBy = MATCH_STANDARD_INTENT_FALLBACK,
                activityName = null,
                standardIntentUri = CONTACTS_INTENT_URI,
            )
        }

        // Check if query matched a blocked own/system app so we return Blocked rather than NotInstalled.
        if (installedEntries.any { isBlockedPackage(it.packageName) && normalizeLabel(it.label) == normQuery }) {
            return AppResolveResult.Blocked("BLOCKED_PACKAGE", "Application '$targetQuery' is blocked from direct launch")
        }

        return AppResolveResult.NotInstalled(
            query = targetQuery,
            detail = "未找到已安装的应用「$targetQuery」，请确认该应用已安装",
        )
    }

    /**
     * Resolves an opening intent embedded in a natural-language task goal (e.g. "打开美团买个咖啡",
     * "帮我打开淘宝搜机械键盘", "open Meituan and order coffee").
     * Returns `null` when the goal does not express an app-opening intent or matches no known app.
     */
    fun resolveFromGoal(goal: String): AppResolveResult.Resolved? {
        val trimmed = goal.trim()
        val match = GOAL_OPEN_INTENT.find(trimmed) ?: return null
        val remainder = trimmed.substring(match.range.last + 1).trimStart()
        if (remainder.isEmpty()) return null

        val installedEntries = runCatching { queryLauncherEntries() }
            .getOrDefault(emptyList())
            .filterNot { isBlockedPackage(it.packageName) }

        // 1. Longest installed launcher label matching at the start of the post-verb phrase.
        val matchedEntries = installedEntries
            .filter { it.label.isNotBlank() && matchesGoalPrefix(remainder, it.label) }
            .sortedByDescending { normalizeLabel(it.label).length }
        if (matchedEntries.isNotEmpty()) {
            val bestLen = normalizeLabel(matchedEntries.first().label).length
            val top = matchedEntries.filter { normalizeLabel(it.label).length == bestLen }
                .distinctBy { it.packageName }
            if (top.size == 1) {
                val chosen = top.single()
                return AppResolveResult.Resolved(
                    packageName = chosen.packageName,
                    displayLabel = chosen.label,
                    matchedBy = MATCH_LAUNCHER_LABEL,
                    activityName = chosen.activityName,
                )
            }
        }

        // 2. Longest built-in alias matching at the start of the post-verb phrase.
        val aliasMatches = aliasPackages.entries
            .filter { (aliasName, _) -> matchesGoalPrefix(remainder, aliasName) }
            .sortedByDescending { normalizeLabel(it.key).length }
        for ((aliasName, pkgs) in aliasMatches) {
            val normAlias = normalizeLabel(aliasName)
            val labelCandidates = normalizedLabelAliases[normAlias].orEmpty()
            for (candidateLabel in labelCandidates) {
                val labelMatches = installedEntries.filter { normalizeLabel(it.label) == candidateLabel }
                if (labelMatches.isNotEmpty()) {
                    val picked = labelMatches.firstOrNull { it.packageName in pkgs } ?: labelMatches.first()
                    return AppResolveResult.Resolved(
                        packageName = picked.packageName,
                        displayLabel = picked.label.ifBlank { aliasName },
                        matchedBy = MATCH_ALIAS_FALLBACK,
                        activityName = picked.activityName,
                    )
                }
            }
            for (pkg in pkgs) {
                if (isBlockedPackage(pkg)) continue
                val installed = installedEntries.firstOrNull { it.packageName == pkg }
                if (installed != null) {
                    return AppResolveResult.Resolved(
                        packageName = installed.packageName,
                        displayLabel = installed.label.ifBlank { aliasName },
                        matchedBy = MATCH_ALIAS_FALLBACK,
                        activityName = installed.activityName,
                    )
                }
                if (runCatching { hasLaunchablePackage(pkg) }.getOrDefault(false)) {
                    return AppResolveResult.Resolved(
                        packageName = pkg,
                        displayLabel = aliasName,
                        matchedBy = MATCH_ALIAS_FALLBACK,
                    )
                }
            }
            if (normAlias in CONTACTS_ALIAS_KEYS && launchContactsIntent != null) {
                return AppResolveResult.Resolved(
                    packageName = "",
                    displayLabel = aliasName,
                    matchedBy = MATCH_STANDARD_INTENT_FALLBACK,
                    activityName = null,
                    standardIntentUri = CONTACTS_INTENT_URI,
                )
            }
        }
        return null
    }

    /** Returns sanitized distinct installed app labels visible to launcher or alias probing for task planning. */
    fun installedAppLabelsForPlanning(limit: Int = 32): List<String> {
        if (limit <= 0) return emptyList()
        val seen = LinkedHashSet<String>()
        val launcherEntries = runCatching { queryLauncherEntries() }
            .getOrDefault(emptyList())
            .filterNot { isBlockedPackage(it.packageName) }
        for (entry in launcherEntries) {
            val clean = entry.label.replace(Regex("[\\r\\n]+"), " ").trim()
            if (clean.isNotEmpty()) {
                seen += clean
                if (seen.size >= limit) return seen.toList()
            }
        }
        val probedAliases = listOf(
            "淘宝", "京东", "拼多多", "美团", "抖音", "小红书", "闲鱼", "饿了么",
            "微信", "支付宝", "高德地图", "百度地图", "浏览器", "携程", "滴滴出行", "大众点评",
        )
        for (alias in probedAliases) {
            if (seen.size >= limit) break
            if (seen.any { normalizeLabel(it) == normalizeLabel(alias) }) continue
            val pkgs = normalizedAliases[normalizeLabel(alias)].orEmpty()
            val installed = pkgs.any { pkg ->
                !isBlockedPackage(pkg) && runCatching { hasLaunchablePackage(pkg) }.getOrDefault(false)
            }
            if (installed) seen += alias
        }
        return seen.toList()
    }

    /** Returns live launcher metadata and confirmed package probes for the current market. */
    fun installedAppEntriesForPlanning(limit: Int = 48): List<InstalledAppEntry> {
        if (limit <= 0) return emptyList()
        val byPackage = linkedMapOf<String, InstalledAppEntry>()
        fun allowed(pkg: String): Boolean =
            isValidPackageSyntax(pkg) && !isBlockedPackage(pkg) &&
                pkg.lowercase(Locale.ROOT) !in DEFAULT_BLOCKED_PACKAGES

        val launcherEntries = runCatching { queryLauncherEntries() }.getOrDefault(emptyList())
        for (entry in launcherEntries) {
            if (allowed(entry.packageName)) byPackage.putIfAbsent(entry.packageName.lowercase(Locale.ROOT), entry)
        }
        val region = DeviceEnvironmentDetector.resolveRegion(Locale.getDefault().country, TimeZone.getDefault().id)
        for ((pkg, label) in DeviceEnvironmentAppCatalog.candidateLabels(region)) {
            val key = pkg.lowercase(Locale.ROOT)
            if (key in byPackage || !allowed(pkg)) continue
            val entry = runCatching {
                if (probeLaunchableEntry != null) {
                    probeLaunchableEntry.invoke(pkg)
                } else if (hasLaunchablePackage(pkg)) {
                    InstalledAppEntry(pkg, label)
                } else {
                    null
                }
            }.getOrNull()
            if (entry?.packageName == pkg) byPackage[key] = entry
        }
        val (categorized, other) = byPackage.values
            .sortedWith(compareBy(InstalledAppEntry::isSystemApp, InstalledAppEntry::packageName))
            .partition { DeviceEnvironmentAppCatalog.categories(it.packageName, it.label).isNotEmpty() }
        return (categorized + other).take(limit)
    }

    /** Resolves and launches the requested app strictly underneath emergency stop and dispatch guard. */
    fun launch(packageName: String? = null, appName: String? = null): AppLaunchOutcome {
        if (emergencyKilled() || Thread.currentThread().isInterrupted) {
            return AppLaunchOutcome.Blocked("HALTED_USER_KILL", "Emergency stop is active")
        }
        return when (val resolved = resolve(packageName = packageName, appName = appName)) {
            is AppResolveResult.Blocked -> AppLaunchOutcome.Blocked(resolved.reasonCode, resolved.detail)
            is AppResolveResult.NotInstalled -> AppLaunchOutcome.NotInstalled(resolved.query, resolved.detail)
            is AppResolveResult.Resolved -> {
                if (emergencyKilled() || Thread.currentThread().isInterrupted) {
                    return AppLaunchOutcome.Blocked("HALTED_USER_KILL", "Emergency stop is active")
                }
                val isStandardContactsIntent = resolved.standardIntentUri == CONTACTS_INTENT_URI &&
                    launchContactsIntent != null
                val started = try {
                    val guard = dispatchGuard
                    val action: () -> Boolean = if (isStandardContactsIntent) {
                        { launchContactsIntent?.invoke() == true }
                    } else {
                        { launchByPackage(resolved.packageName, resolved.activityName) }
                    }
                    if (guard != null) {
                        guard(action) == true
                    } else {
                        action()
                    }
                } catch (_: RuntimeException) {
                    false
                }
                if (started) {
                    AppLaunchOutcome.Launched(resolved.packageName, resolved.displayLabel)
                } else if (emergencyKilled() || Thread.currentThread().isInterrupted) {
                    AppLaunchOutcome.Blocked("HALTED_USER_KILL", "Emergency stop interrupted app launch")
                } else if (isStandardContactsIntent) {
                    AppLaunchOutcome.Failed(CONTACTS_INTENT_URI, "无法通过标准通讯录 Intent 打开「${resolved.displayLabel}」")
                } else {
                    AppLaunchOutcome.Failed(resolved.packageName, "无法拉起目标应用 (${resolved.packageName})")
                }
            }
        }
    }

    private fun matchesGoalPrefix(remainder: String, candidateLabel: String): Boolean {
        val trimmedLabel = candidateLabel.trim()
        if (trimmedLabel.isEmpty()) return false
        if (remainder.startsWith(trimmedLabel, ignoreCase = true)) {
            val suffix = remainder.substring(trimmedLabel.length)
            return isGoalBoundary(suffix, trimmedLabel)
        }
        val normRem = normalizeLabel(remainder)
        val normLabel = normalizeLabel(trimmedLabel)
        if (normLabel.isEmpty() || !normRem.startsWith(normLabel)) return false
        val suffix = normRem.substring(normLabel.length)
        return isGoalBoundary(suffix, normLabel)
    }

    private fun isGoalBoundary(suffix: String, matchedLabel: String): Boolean {
        if (suffix.isEmpty()) return true
        val first = suffix.first()
        if (first.isWhitespace() || first in ",，。:：;；!！?？") return true
        if (GOAL_CONTINUATIONS.any { suffix.startsWith(it) }) return true
        // For CJK app names (e.g. "美团买个咖啡", "京东搜耳机"), prevent false match on suffix words like "插件"/"版"/"助手".
        val isCjk = matchedLabel.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
        if (isCjk && FORBIDDEN_APP_SUFFIX_TOKENS.none { suffix.startsWith(it) }) {
            return CJK_ACTION_VERBS.any { suffix.startsWith(it) }
        }
        return false
    }

    companion object {
        const val MATCH_EXACT_PACKAGE: String = "EXACT_PACKAGE"
        const val MATCH_LAUNCHER_LABEL: String = "LAUNCHER_LABEL"
        const val MATCH_ALIAS_FALLBACK: String = "ALIAS_FALLBACK"
        const val MATCH_STANDARD_INTENT_FALLBACK: String = "STANDARD_INTENT_FALLBACK"
        const val CONTACTS_INTENT_URI: String = "content://com.android.contacts/contacts"

        private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+$")
        private val LABEL_STRIP_REGEX = Regex("[\\p{Punct}\\p{Z}\\s·•・—–\\-_]+")
        private val GOAL_OPEN_INTENT = Regex("^(?:请|帮我|帮我先|先)?(?:打开|进入|启动|open\\s+)", RegexOption.IGNORE_CASE)
        private val GOAL_CONTINUATIONS = listOf("然后", "并", "后", "查看", "查找", "搜索", "调整", "检查", "去", "里", "中")
        private val CJK_ACTION_VERBS = listOf("买", "点", "查", "搜", "看", "逛", "订", "比价", "找", "选", "下单", "发", "聊", "听", "打车", "导航")
        private val FORBIDDEN_APP_SUFFIX_TOKENS = listOf("插件", "助手", "版", "外卖", "企业", "极速", "国际", "商家", "骑手", "pro", "lite")

        val DEFAULT_BLOCKED_PACKAGES: Set<String> =
            OemSystemPackages.PACKAGE_INSTALLER_PACKAGES.toSet() + setOf(
                "com.android.shell",
                "com.android.vpndialogs",
                "com.android.certinstaller",
            )

        private val CONTACTS_ALIASES = OemSystemPackages.CONTACTS_PACKAGES
        private val SMS_ALIASES = OemSystemPackages.SMS_PACKAGES
        private val DIALER_ALIASES = OemSystemPackages.DIALER_PACKAGES
        private val CALCULATOR_ALIASES = OemSystemPackages.CALCULATOR_PACKAGES
        private val CLOCK_ALIASES = OemSystemPackages.CLOCK_PACKAGES
        private val CAMERA_ALIASES = OemSystemPackages.CAMERA_PACKAGES
        private val GALLERY_ALIASES = OemSystemPackages.GALLERY_PACKAGES
        private val BROWSER_ALIASES = OemSystemPackages.BROWSER_PACKAGES

        val DEFAULT_APP_ALIASES: Map<String, List<String>> = linkedMapOf(
            "美团" to listOf("com.sankuai.meituan"),
            "meituan" to listOf("com.sankuai.meituan"),
            "美团外卖" to listOf("com.sankuai.meituan.takeoutnew", "com.sankuai.meituan"),
            "淘宝" to listOf("com.taobao.taobao"),
            "手机淘宝" to listOf("com.taobao.taobao"),
            "taobao" to listOf("com.taobao.taobao"),
            "京东" to listOf("com.jingdong.app.mall"),
            "jingdong" to listOf("com.jingdong.app.mall"),
            "jd" to listOf("com.jingdong.app.mall"),
            "拼多多" to listOf("com.xunmeng.pinduoduo"),
            "pinduoduo" to listOf("com.xunmeng.pinduoduo"),
            "pdd" to listOf("com.xunmeng.pinduoduo"),
            "微信" to listOf("com.tencent.mm"),
            "wechat" to listOf("com.tencent.mm"),
            "weixin" to listOf("com.tencent.mm"),
            "支付宝" to listOf("com.eg.android.AlipayGphone"),
            "alipay" to listOf("com.eg.android.AlipayGphone"),
            "系统设置" to listOf("com.android.settings"),
            "设置" to listOf("com.android.settings"),
            "设定" to listOf("com.android.settings"),
            "settings" to listOf("com.android.settings"),
            "通讯录" to CONTACTS_ALIASES,
            "电话本" to CONTACTS_ALIASES,
            "联系人" to CONTACTS_ALIASES,
            "联络人" to CONTACTS_ALIASES,
            "contacts" to CONTACTS_ALIASES,
            "短信" to SMS_ALIASES,
            "信息" to SMS_ALIASES,
            "讯息" to SMS_ALIASES,
            "短消息" to SMS_ALIASES,
            "messages" to SMS_ALIASES,
            "sms" to SMS_ALIASES,
            "电话" to DIALER_ALIASES,
            "拨号" to DIALER_ALIASES,
            "通话" to DIALER_ALIASES,
            "phone" to DIALER_ALIASES,
            "dialer" to DIALER_ALIASES,
            "饿了么" to listOf("me.ele"),
            "eleme" to listOf("me.ele"),
            "抖音" to listOf("com.ss.android.ugc.aweme"),
            "douyin" to listOf("com.ss.android.ugc.aweme"),
            "小红书" to listOf("com.xingin.xhs"),
            "xiaohongshu" to listOf("com.xingin.xhs"),
            "高德地图" to listOf("com.autonavi.minimap"),
            "高德" to listOf("com.autonavi.minimap"),
            "amap" to listOf("com.autonavi.minimap"),
            "百度地图" to listOf("com.baidu.BaiduMap"),
            "哔哩哔哩" to listOf("tv.danmaku.bili"),
            "bilibili" to listOf("tv.danmaku.bili"),
            "b站" to listOf("tv.danmaku.bili"),
            "微博" to listOf("com.sina.weibo"),
            "weibo" to listOf("com.sina.weibo"),
            "网易云音乐" to listOf("com.netease.cloudmusic"),
            "qq音乐" to listOf("com.tencent.qqmusic"),
            "qq" to listOf("com.tencent.mobileqq"),
            "瑞幸咖啡" to listOf("com.lucky.luckyclient"),
            "瑞幸" to listOf("com.lucky.luckyclient"),
            "luckin" to listOf("com.lucky.luckyclient"),
            "星巴克" to listOf("com.starbucks.cn"),
            "滴滴出行" to listOf("com.sdu.didi.psnger"),
            "滴滴" to listOf("com.sdu.didi.psnger"),
            "铁路12306" to listOf("com.MobileTicket"),
            "12306" to listOf("com.MobileTicket"),
            "携程" to listOf("ctrip.android.view"),
            "携程旅行" to listOf("ctrip.android.view"),
            "飞书" to listOf("com.ss.android.lark"),
            "钉钉" to listOf("com.alibaba.android.rimet"),
            "计算器" to CALCULATOR_ALIASES,
            "calculator" to CALCULATOR_ALIASES,
            "时钟" to CLOCK_ALIASES,
            "clock" to CLOCK_ALIASES,
            "相机" to CAMERA_ALIASES,
            "camera" to CAMERA_ALIASES,
            "相册" to GALLERY_ALIASES,
            "相簿" to GALLERY_ALIASES,
            "图库" to GALLERY_ALIASES,
            "照片" to GALLERY_ALIASES,
            "gallery" to GALLERY_ALIASES,
            "photos" to listOf("com.google.android.apps.photos", "com.sec.android.gallery3d"),
            "浏览器" to BROWSER_ALIASES,
            "browser" to BROWSER_ALIASES,
        )

        private val CONTACTS_LABELS = listOf("联系人", "联络人", "通讯录", "电话本", "contacts")
        private val GALLERY_LABELS = listOf("相册", "相簿", "图库", "照片", "gallery", "photos")
        private val SETTINGS_LABELS = listOf("设置", "系统设置", "设定", "settings")
        private val MESSAGES_LABELS = listOf("信息", "讯息", "短信", "短消息", "messages")
        private val DIALER_LABELS = listOf("电话", "通话", "拨号", "phone")

        val DEFAULT_SYSTEM_LABEL_ALIASES: Map<String, List<String>> = linkedMapOf(
            "通讯录" to CONTACTS_LABELS,
            "电话本" to CONTACTS_LABELS,
            "联系人" to CONTACTS_LABELS,
            "联络人" to CONTACTS_LABELS,
            "contacts" to CONTACTS_LABELS,
            "相册" to GALLERY_LABELS,
            "相簿" to GALLERY_LABELS,
            "图库" to GALLERY_LABELS,
            "照片" to GALLERY_LABELS,
            "gallery" to GALLERY_LABELS,
            "photos" to GALLERY_LABELS,
            "设置" to SETTINGS_LABELS,
            "系统设置" to SETTINGS_LABELS,
            "设定" to SETTINGS_LABELS,
            "settings" to SETTINGS_LABELS,
            "短信" to MESSAGES_LABELS,
            "信息" to MESSAGES_LABELS,
            "讯息" to MESSAGES_LABELS,
            "短消息" to MESSAGES_LABELS,
            "messages" to MESSAGES_LABELS,
            "sms" to MESSAGES_LABELS,
            "电话" to DIALER_LABELS,
            "拨号" to DIALER_LABELS,
            "通话" to DIALER_LABELS,
            "phone" to DIALER_LABELS,
            "dialer" to DIALER_LABELS,
        )

        private val CONTACTS_ALIAS_KEYS: Set<String> = CONTACTS_LABELS.map(::normalizeLabel).toSet()

        fun isValidPackageSyntax(value: String): Boolean =
            value.length <= 128 && PACKAGE_NAME_REGEX.matches(value)

        fun normalizeLabel(raw: String): String {
            val nfkc = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
            return LABEL_STRIP_REGEX.replace(nfkc, "").lowercase(Locale.ROOT)
        }

        @Suppress("DEPRECATION")
        internal fun forContext(
            context: Context,
            bus: EmergencyStopBus,
            generation: Any? = bus.dispatchGeneration(),
            submitNavigation: (String, () -> Boolean) -> Boolean = { _, start -> start() },
        ): InstalledAppResolver {
            val pm = context.packageManager
            return InstalledAppResolver(
                ownPackageName = context.packageName,
                queryLauncherEntries = {
                    val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    pm.queryIntentActivities(mainIntent, 0).mapNotNull { info ->
                        val activity = info.activityInfo?.takeIf { it.exported } ?: return@mapNotNull null
                        InstalledAppEntry(
                            packageName = activity.packageName,
                            label = info.loadLabel(pm).toString().trim(),
                            activityName = activity.name,
                            isSystemApp = (activity.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                        )
                    }
                },
                hasLaunchablePackage = { pkg ->
                    pm.getLaunchIntentForPackage(pkg) != null ||
                        (pkg == "com.android.settings" &&
                            pm.resolveActivity(Intent(Settings.ACTION_SETTINGS), PackageManager.MATCH_DEFAULT_ONLY) != null)
                },
                launchByPackage = { pkg, activityName ->
                    val intent = pm.getLaunchIntentForPackage(pkg)?.apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    } ?: if (!activityName.isNullOrBlank()) {
                        Intent(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_LAUNCHER)
                            .setComponent(ComponentName(pkg, activityName))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    } else if (pkg == "com.android.settings") {
                        Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    } else {
                        null
                    }
                    if (intent == null) {
                        false
                    } else {
                        try {
                            submitNavigation(pkg) {
                                context.startActivity(intent)
                                true
                            }
                        } catch (_: android.content.ActivityNotFoundException) {
                            false
                        } catch (_: SecurityException) {
                            false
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
                launchContactsIntent = {
                    val intent = Intent(Intent.ACTION_VIEW, ContactsContract.Contacts.CONTENT_URI).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        val pkg = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
                            ?: CONTACTS_INTENT_URI
                        submitNavigation(pkg) {
                            context.startActivity(intent)
                            true
                        }
                    } catch (_: android.content.ActivityNotFoundException) {
                        false
                    } catch (_: SecurityException) {
                        false
                    }
                },
                probeLaunchableEntry = { pkg ->
                    pm.getLaunchIntentForPackage(pkg)?.let { intent ->
                        val app = pm.getApplicationInfo(pkg, 0)
                        InstalledAppEntry(
                            packageName = pkg,
                            label = pm.getApplicationLabel(app).toString().trim(),
                            activityName = intent.component?.className,
                            isSystemApp = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                        )
                    }
                },
            )
        }
    }
}
