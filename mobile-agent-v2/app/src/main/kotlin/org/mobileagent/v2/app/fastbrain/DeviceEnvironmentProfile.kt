package org.mobileagent.v2.app.fastbrain

import org.mobileagent.v2.app.InstalledAppEntry
import org.mobileagent.v2.app.InstalledAppResolver
import java.util.Currency
import java.util.Locale
import java.util.TimeZone

enum class AppCategory(val key: String) {
    SHOPPING("shopping"),
    LOCAL_LIFE("local_life"),
    TRAVEL_MAP("travel_map"),
    SOCIAL("social"),
    PAYMENT("payment"),
    CONTENT("content"),
    BROWSER("browser"),
}

/** Device metadata and visible app labels frozen for one task. */
data class DeviceEnvironmentProfile(
    val localeTag: String,
    val languageCode: String,
    val regionCode: String,
    val timeZoneId: String,
    val currencyCode: String,
    val oemBrand: String,
    val androidSdkInt: Int,
    val hasPlayStore: Boolean,
    val appsByCategory: Map<AppCategory, List<String>>,
    val otherInstalledApps: List<String>,
    private val packagesByLabel: Map<String, String> = emptyMap(),
) {
    fun summaryLine(): String =
        "locale=${summaryValue(localeTag, 48)} region=${summaryValue(regionCode, 7)} " +
            "tz=${summaryValue(timeZoneId, 64)} currency=${summaryValue(currencyCode, 7)} " +
            "play_store=$hasPlayStore oem=${summaryValue(oemBrand, 32)}"

    fun formatForPlanner(): String = buildString {
        append("DEVICE_ENV ").append(summaryLine())
        append("\nINSTALLED_APPS_BY_CATEGORY")
        for ((category, labels) in plannerCategories) {
            val names = labels.joinToString(", ", transform = ::quoteAppLabel).ifEmpty { "(none reported)" }
            append('\n').append(category.key).append(": ").append(names)
        }
        if (plannerOtherApps.isNotEmpty()) {
            append("\nOTHER_INSTALLED_APPS\n")
            append(plannerOtherApps.joinToString(", ", transform = ::quoteAppLabel))
        }
    }

    private val plannerCategories = AppCategory.entries.associateWith { category ->
        cleanLabels(appsByCategory[category].orEmpty(), MAX_CATEGORY_APPS)
    }
    private val plannerOtherApps = cleanLabels(otherInstalledApps, MAX_OTHER_APPS)

    internal fun installedAppLabels(): List<String> =
        (plannerCategories.values.flatten() + plannerOtherApps).distinct()

    internal fun packageForAppLabel(label: String): String? = packagesByLabel[cleanAppLabel(label)]

    companion object {
        internal const val MAX_CATEGORY_APPS = 6
        internal const val MAX_OTHER_APPS = 12
        internal const val MAX_APP_LABEL_CHARS = 32
        internal const val MAX_SUMMARY_CHARS = 240
        internal const val UNKNOWN = "UNKNOWN"
        private val LABEL_SEPARATORS = Regex("""[\s\p{Z}\p{Cc}<>\u202A-\u202E\u2066-\u2069]+""")
        private val UNSAFE_SUMMARY_CHARS = Regex("""[^a-zA-Z0-9._/+:=-]+""")

        internal fun cleanAppLabel(raw: String): String = LABEL_SEPARATORS.replace(raw, " ")
            .trim()
            .take(MAX_APP_LABEL_CHARS)
            .trimEnd { it.isWhitespace() || it.isHighSurrogate() }

        internal fun cleanSummary(raw: String?): String? = raw
            ?.let { UNSAFE_SUMMARY_CHARS.replace(it, " ") }
            ?.trim()
            ?.take(MAX_SUMMARY_CHARS)
            ?.takeIf(String::isNotEmpty)

        private fun summaryValue(raw: String, limit: Int): String = UNSAFE_SUMMARY_CHARS
            .replace(raw.replace('=', '_'), "_").trim('_').take(limit).ifEmpty { UNKNOWN }

        private fun cleanLabels(labels: List<String>, limit: Int): List<String> = labels.asSequence()
            .map(::cleanAppLabel)
            .filter(String::isNotEmpty)
            .distinct()
            .take(limit)
            .toList()

        internal fun formatInstalledAppLabels(labels: List<String>): String =
            cleanLabels(labels, AppCategory.entries.size * MAX_CATEGORY_APPS + MAX_OTHER_APPS)
                .joinToString(", ", transform = ::quoteAppLabel)
                .ifEmpty { "(none reported)" }

        private fun quoteAppLabel(label: String): String =
            "\"" + label.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }
}

/** Uses only system metadata and app entries that the caller has observed on this device. */
object DeviceEnvironmentDetector {
    private val ISO_REGIONS = Locale.getISOCountries().toSet()

    fun detect(
        installedEntries: List<InstalledAppEntry>,
        ownPackageName: String,
        fingerprint: DeviceFingerprint,
        localeTag: String = Locale.getDefault().toLanguageTag(),
        regionCode: String = Locale.forLanguageTag(localeTag).country,
        timeZoneId: String = TimeZone.getDefault().id,
        hasPlayStore: Boolean = false,
    ): DeviceEnvironmentProfile {
        val locale = Locale.forLanguageTag(localeTag)
        val region = resolveRegion(regionCode, timeZoneId)
        val currency = runCatching { Currency.getInstance(Locale.Builder().setRegion(region).build())?.currencyCode }
            .getOrNull()
            ?: DeviceEnvironmentProfile.UNKNOWN
        val ownPackage = ownPackageName.trim().lowercase(Locale.ROOT)
        val apps = installedEntries
            .filter { entry ->
                val pkg = entry.packageName.lowercase(Locale.ROOT)
                InstalledAppResolver.isValidPackageSyntax(entry.packageName) &&
                    pkg != ownPackage && pkg !in InstalledAppResolver.DEFAULT_BLOCKED_PACKAGES
            }
            .sortedWith(compareBy(InstalledAppEntry::isSystemApp, InstalledAppEntry::packageName, InstalledAppEntry::label))
            .distinctBy { it.packageName.lowercase(Locale.ROOT) }
        val labelsByCategory = mutableMapOf<AppCategory, LinkedHashSet<String>>()
        val other = linkedSetOf<String>()
        val packagesByLabel = linkedMapOf<String, String>()
        for (app in apps) {
            val label = DeviceEnvironmentProfile.cleanAppLabel(app.label.ifBlank { app.packageName })
            if (label.isEmpty() || label in packagesByLabel) continue
            val categories = DeviceEnvironmentAppCatalog.categories(app.packageName, app.label)
            var reported = false
            if (categories.isEmpty()) {
                if (other.size < DeviceEnvironmentProfile.MAX_OTHER_APPS) reported = other.add(label)
            } else {
                for (category in categories) {
                    val labels = labelsByCategory.getOrPut(category, ::linkedSetOf)
                    if (labels.size < DeviceEnvironmentProfile.MAX_CATEGORY_APPS && labels.add(label)) {
                        reported = true
                    }
                }
            }
            if (reported) packagesByLabel[label] = app.packageName
        }
        return DeviceEnvironmentProfile(
            localeTag = locale.toLanguageTag(),
            languageCode = locale.language.ifBlank { locale.toLanguageTag().substringBefore('-') },
            regionCode = region,
            timeZoneId = timeZoneId.trim().ifEmpty { DeviceEnvironmentProfile.UNKNOWN },
            currencyCode = currency,
            oemBrand = fingerprint.brand,
            androidSdkInt = fingerprint.sdkInt,
            hasPlayStore = hasPlayStore,
            appsByCategory = labelsByCategory.mapValues { (_, labels) -> labels.toList() },
            otherInstalledApps = other.toList(),
            packagesByLabel = packagesByLabel.toMap(),
        )
    }

    internal fun resolveRegion(regionCode: String, timeZoneId: String): String =
        regionCode.trim().uppercase(Locale.ROOT).takeIf(ISO_REGIONS::contains)
            ?: timeZoneRegions[timeZoneId.trim()]?.takeIf(ISO_REGIONS::contains)
            ?: DeviceEnvironmentProfile.UNKNOWN

    private val timeZoneRegions by lazy {
        DeviceEnvironmentDetector::class.java.getResourceAsStream("time-zone-regions.txt")
            ?.bufferedReader(Charsets.US_ASCII)
            ?.useLines { lines ->
                lines.filter { it.isNotBlank() && !it.startsWith('#') }
                    .associate { line -> line.substringBefore('\t') to line.substringAfter('\t') }
            }
            .orEmpty()
    }
}
