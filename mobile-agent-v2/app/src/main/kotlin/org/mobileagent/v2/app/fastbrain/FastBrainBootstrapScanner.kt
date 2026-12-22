package org.mobileagent.v2.app.fastbrain

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.provider.CalendarContract
import android.provider.MediaStore
import org.mobileagent.v2.app.InstalledAppResolver

/** Standard Android intents probed strictly via metadata (`resolveActivity`) without launching UI. */
enum class StandardIntentSpec {
    CAMERA_PREVIEW,
    RECORDER_SOUND,
    DIALER_DRAFT,
    SMS_DRAFT,
    CALENDAR_DRAFT,
    MAP_GEO,
    BROWSER_HTTPS,
    QR_SCANNER,
}

/**
 * Pure-JVM injectable system metadata probe.
 * Strictly scans ONLY system capability metadata (PackageManager, standard Intents, hardware
 * interfaces, Accessibility global action flags). NEVER scans `/sdcard` or user files.
 */
interface FastBrainSystemProbe {
    fun deviceFingerprint(): DeviceFingerprint
    fun ownPackageName(): String
    fun queryLauncherApps(): List<LocalAppEntry>
    fun hasLaunchablePackage(packageName: String): Boolean
    fun probeLocaleTag(): String = java.util.Locale.getDefault().toLanguageTag()
    fun probeRegionCode(): String = java.util.Locale.getDefault().country
    fun probeTimeZoneId(): String = java.util.TimeZone.getDefault().id
    fun probeHasPlayStore(): Boolean = hasLaunchablePackage("com.android.vending")
    fun resolveIntentHandler(intentSpec: StandardIntentSpec): String?
    fun probeTorchCameraId(): String?
    fun probeAudioControlAvailable(): Boolean
    fun probeBatteryAvailable(): Boolean
    fun probeStorageMemoryAvailable(): Boolean
    fun probeThermalApiAvailable(): Boolean
    fun probeAccessibilityGlobalActions(): GlobalActionCapabilities
    fun isTargetSdkVisibilityRestricted(): Boolean
}

/**
 * Cross-OEM 4-layer local device capability self-discovery scanner:
 * 1. Installed application catalog (`ACTION_MAIN` + `CATEGORY_LAUNCHER` + high-frequency alias fallback)
 * 2. Standard Intent dynamic resolution (standard actions first, multi-OEM aliases only as fallback)
 * 3. Hardware & OS status primitives (`CameraManager` torch, `AudioManager`, `BatteryManager`,
 *    internal `StatFs`/`ActivityManager`, API 29+ guarded `PowerManager` thermal status)
 * 4. Accessibility global action bitmap + OEM checkup profile (`OemCheckupProfile`)
 *
 * Strictly zero `/sdcard` or user-file scanning; never modifies `skills` table.
 */
class FastBrainBootstrapScanner(
    private val catalogStore: SqliteFastBrainCatalogStore,
    private val probe: FastBrainSystemProbe,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
) {
    /**
     * Runs 4-layer metadata discovery on first launch, device/OS fingerprint change, or when
     * [forceRescan] is true. Returns cached snapshot immediately when fingerprint is unchanged.
     */
    @Synchronized
    fun bootstrapIfNeeded(forceRescan: Boolean = false): DeviceCapabilitySnapshot {
        val fingerprint = probe.deviceFingerprint()
        val resetTriggered = catalogStore.ensureFingerprintOrReset(fingerprint)
        if (!forceRescan && !resetTriggered) {
            catalogStore.loadCapabilitySnapshot()?.let { cached ->
                if (cached.fingerprint.canonicalKey == fingerprint.canonicalKey) {
                    return cached
                }
            }
        }
        return runFullScan(fingerprint)
    }

    /** Incrementally refreshes or deletes a single package in `local_app_catalog`. */
    @Synchronized
    fun refreshSinglePackage(packageName: String): Boolean {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty() || cleanPkg == probe.ownPackageName() || cleanPkg in InstalledAppResolver.DEFAULT_BLOCKED_PACKAGES) {
            return false
        }
        val fingerprint = probe.deviceFingerprint()
        val now = nowEpochMs()
        val liveEntry = probe.queryLauncherApps().firstOrNull { it.packageName == cleanPkg }
        return if (liveEntry != null) {
            catalogStore.upsertApp(fingerprint, enrichAliases(liveEntry, now))
            true
        } else if (probe.hasLaunchablePackage(cleanPkg)) {
            val fallbackLabel = aliasNamesForPackage(cleanPkg).firstOrNull() ?: cleanPkg
            catalogStore.upsertApp(
                fingerprint,
                enrichAliases(
                    LocalAppEntry(
                        packageName = cleanPkg,
                        displayName = fallbackLabel,
                        normalizedAliases = aliasNamesForPackage(cleanPkg),
                        source = LocalAppEntry.SOURCE_ALIAS_FALLBACK,
                        updatedAtEpochMs = now,
                    ),
                    now,
                ),
            )
            true
        } else {
            catalogStore.deleteApp(cleanPkg)
        }
    }

    private fun runFullScan(fingerprint: DeviceFingerprint): DeviceCapabilitySnapshot {
        val now = nowEpochMs()
        val ownPkg = probe.ownPackageName()

        // Layer 1: Installed app catalog (PackageManager launcher query + curated alias fallback for targetSdk=35)
        val byPackage = linkedMapOf<String, LocalAppEntry>()
        for (raw in probe.queryLauncherApps()) {
            if (raw.packageName.isBlank() ||
                raw.packageName == ownPkg ||
                raw.packageName in InstalledAppResolver.DEFAULT_BLOCKED_PACKAGES
            ) {
                continue
            }
            byPackage[raw.packageName] = enrichAliases(raw, now)
        }
        val limitedVisibility = probe.isTargetSdkVisibilityRestricted()
        for ((aliasName, candidatePkgs) in InstalledAppResolver.DEFAULT_APP_ALIASES) {
            for (pkg in candidatePkgs) {
                if (pkg == ownPkg || pkg in InstalledAppResolver.DEFAULT_BLOCKED_PACKAGES) continue
                if (pkg in byPackage) continue
                if (runCatching { probe.hasLaunchablePackage(pkg) }.getOrDefault(false)) {
                    byPackage[pkg] = enrichAliases(
                        LocalAppEntry(
                            packageName = pkg,
                            displayName = aliasName,
                            normalizedAliases = aliasNamesForPackage(pkg),
                            source = LocalAppEntry.SOURCE_ALIAS_FALLBACK,
                            updatedAtEpochMs = now,
                        ),
                        now,
                    )
                }
            }
        }
        val apps = byPackage.values.toList()
        catalogStore.replaceAllApps(fingerprint, apps)

        // Layer 4 early read for 3-tier fallback computation
        val globalActions = probe.probeAccessibilityGlobalActions()
        val oemProfile = OemCheckupProfile.forManufacturer(fingerprint.manufacturer, fingerprint.sdkInt)

        // Layer 2: Standard Intent dynamic probing (standard actions first, multi-OEM alias fallback only when needed)
        val cameraPreview = probeStandardIntent("camera_preview", StandardIntentSpec.CAMERA_PREVIEW)
        val recorderUi = probeRecorderCrossOem()
        val dialerDraft = probeStandardIntent("dialer_draft", StandardIntentSpec.DIALER_DRAFT)
        val smsDraft = probeStandardIntent("sms_draft", StandardIntentSpec.SMS_DRAFT)
        val calendarDraft = probeStandardIntent("calendar_draft", StandardIntentSpec.CALENDAR_DRAFT)
        val mapGeo = probeStandardIntent("map_geo", StandardIntentSpec.MAP_GEO)
        val browserHttps = probeStandardIntent("browser_https", StandardIntentSpec.BROWSER_HTTPS)
        val qrScanner = probeQrScanner(byPackage.keys)

        // Layer 3: Hardware & OS status primitives
        val torchCameraId = runCatching { probe.probeTorchCameraId() }.getOrNull()?.takeIf { it.isNotBlank() }
        val torchCapability = when {
            torchCameraId != null -> CapabilityProbeEntry(
                key = "torch",
                status = CapabilityStatus.AVAILABLE,
                tier = CapabilityTier.NATIVE_API,
                detail = "cameraId=$torchCameraId",
            )
            globalActions.quickSettings -> CapabilityProbeEntry(
                key = "torch",
                status = CapabilityStatus.DEGRADED,
                tier = CapabilityTier.ACCESSIBILITY_GLOBAL,
                detail = "no rear torch cameraId; fallback to GLOBAL_ACTION_QUICK_SETTINGS",
            )
            else -> CapabilityProbeEntry(
                key = "torch",
                status = CapabilityStatus.UNAVAILABLE,
                tier = CapabilityTier.UNAVAILABLE,
                detail = "no rear torch and quick settings unavailable",
            )
        }
        val audioControl = boolProbe("audio_control", probe.probeAudioControlAvailable(), "AudioManager ready")
        val batteryStatus = boolProbe("battery_status", probe.probeBatteryAvailable(), "BatteryManager ready")
        val storageMemory = boolProbe("storage_memory_status", probe.probeStorageMemoryAvailable(), "Internal StatFs/ActivityManager ready")
        val thermalStatus = if (fingerprint.sdkInt >= 29 && probe.probeThermalApiAvailable()) {
            CapabilityProbeEntry("thermal_status", CapabilityStatus.AVAILABLE, CapabilityTier.NATIVE_API, "PowerManager thermal API (API 29+)")
        } else {
            CapabilityProbeEntry(
                key = "thermal_status",
                status = CapabilityStatus.UNAVAILABLE,
                tier = CapabilityTier.UNAVAILABLE,
                detail = if (fingerprint.sdkInt < 29) "Requires Android 10 (API 29+)" else "Thermal status unavailable",
            )
        }

        val snapshot = DeviceCapabilitySnapshot(
            fingerprint = fingerprint,
            torchCameraId = torchCameraId,
            torchCapability = torchCapability,
            cameraPreview = cameraPreview,
            recorderUi = recorderUi,
            dialerDraft = dialerDraft,
            smsDraft = smsDraft,
            calendarDraft = calendarDraft,
            mapGeo = mapGeo,
            browserHttps = browserHttps,
            qrScanner = qrScanner,
            audioControl = audioControl,
            batteryStatus = batteryStatus,
            storageMemoryStatus = storageMemory,
            thermalStatus = thermalStatus,
            globalActions = globalActions,
            oemProfile = oemProfile,
            scannedAtEpochMs = now,
            appCount = apps.size,
            targetSdkLimitedVisibility = limitedVisibility,
        )
        catalogStore.saveCapabilitySnapshot(snapshot)
        return snapshot
    }

    private fun probeStandardIntent(key: String, spec: StandardIntentSpec): CapabilityProbeEntry {
        val pkg = runCatching { probe.resolveIntentHandler(spec) }.getOrNull()?.takeIf { it.isNotBlank() }
        return if (pkg != null) {
            CapabilityProbeEntry(
                key = key,
                status = CapabilityStatus.AVAILABLE,
                tier = CapabilityTier.NATIVE_API,
                detail = "resolved via standard intent ${spec.name}",
                targetPackage = pkg,
            )
        } else {
            CapabilityProbeEntry(
                key = key,
                status = CapabilityStatus.UNAVAILABLE,
                tier = CapabilityTier.UNAVAILABLE,
                detail = "no handler for ${spec.name}",
            )
        }
    }

    /** Standard RECORD_SOUND_ACTION first; multi-OEM recorder package aliases only as fallback. */
    private fun probeRecorderCrossOem(): CapabilityProbeEntry {
        val standardPkg = runCatching { probe.resolveIntentHandler(StandardIntentSpec.RECORDER_SOUND) }
            .getOrNull()?.takeIf { it.isNotBlank() }
        if (standardPkg != null) {
            return CapabilityProbeEntry(
                key = "recorder_ui",
                status = CapabilityStatus.AVAILABLE,
                tier = CapabilityTier.NATIVE_API,
                detail = "resolved via standard RECORD_SOUND_ACTION",
                targetPackage = standardPkg,
            )
        }
        val oemFallbackPkg = RECORDER_OEM_FALLBACK_PACKAGES.firstOrNull { pkg ->
            runCatching { probe.hasLaunchablePackage(pkg) }.getOrDefault(false)
        }
        return if (oemFallbackPkg != null) {
            CapabilityProbeEntry(
                key = "recorder_ui",
                status = CapabilityStatus.DEGRADED,
                tier = CapabilityTier.NATIVE_API,
                detail = "resolved via OEM recorder package fallback",
                targetPackage = oemFallbackPkg,
            )
        } else {
            CapabilityProbeEntry(
                key = "recorder_ui",
                status = CapabilityStatus.UNAVAILABLE,
                tier = CapabilityTier.UNAVAILABLE,
                detail = "no system voice recorder detected",
            )
        }
    }

    private fun probeQrScanner(knownPackages: Set<String>): CapabilityProbeEntry {
        val stdPkg = runCatching { probe.resolveIntentHandler(StandardIntentSpec.QR_SCANNER) }
            .getOrNull()?.takeIf { it.isNotBlank() }
        if (stdPkg != null) {
            return CapabilityProbeEntry(
                key = "qr_scanner",
                status = CapabilityStatus.AVAILABLE,
                tier = CapabilityTier.NATIVE_API,
                detail = "resolved via scanner intent",
                targetPackage = stdPkg,
            )
        }
        val fallbackPkg = QR_SCANNER_FALLBACK_PACKAGES.firstOrNull { pkg ->
            pkg in knownPackages || runCatching { probe.hasLaunchablePackage(pkg) }.getOrDefault(false)
        }
        return if (fallbackPkg != null) {
            CapabilityProbeEntry(
                key = "qr_scanner",
                status = CapabilityStatus.DEGRADED,
                tier = CapabilityTier.NATIVE_API,
                detail = "fallback via installed scanner-capable app",
                targetPackage = fallbackPkg,
            )
        } else {
            CapabilityProbeEntry(
                key = "qr_scanner",
                status = CapabilityStatus.UNAVAILABLE,
                tier = CapabilityTier.UNAVAILABLE,
                detail = "no scanner handler available",
            )
        }
    }

    private fun boolProbe(key: String, available: Boolean, okDetail: String): CapabilityProbeEntry =
        if (available) {
            CapabilityProbeEntry(key, CapabilityStatus.AVAILABLE, CapabilityTier.NATIVE_API, okDetail)
        } else {
            CapabilityProbeEntry(key, CapabilityStatus.UNAVAILABLE, CapabilityTier.UNAVAILABLE, "$key unavailable")
        }

    private fun enrichAliases(entry: LocalAppEntry, nowEpochMs: Long): LocalAppEntry {
        val merged = buildList {
            add(InstalledAppResolver.normalizeLabel(entry.displayName))
            entry.normalizedAliases.map(InstalledAppResolver::normalizeLabel).forEach(::add)
            aliasNamesForPackage(entry.packageName).map(InstalledAppResolver::normalizeLabel).forEach(::add)
        }.filter { it.isNotEmpty() }.distinct()
        return entry.copy(
            normalizedAliases = merged,
            updatedAtEpochMs = nowEpochMs,
        )
    }

    private fun aliasNamesForPackage(packageName: String): List<String> =
        InstalledAppResolver.DEFAULT_APP_ALIASES.entries
            .filter { (_, pkgs) -> packageName in pkgs }
            .map { it.key }

    companion object {
        val RECORDER_OEM_FALLBACK_PACKAGES: List<String> = listOf(
            "com.sec.android.app.voicenote",
            "com.android.soundrecorder",
            "com.miui.soundrecorder",
            "com.coloros.soundrecorder",
            "com.oneplus.soundrecorder",
            "com.vivo.soundrecorder",
            "com.hihonor.soundrecorder",
            "com.oplus.soundrecorder",
            "com.huawei.soundrecorder",
            "com.huawei.hmos.soundrecorder",
            "com.google.android.apps.recorder",
        )

        private val QR_SCANNER_FALLBACK_PACKAGES: List<String> = listOf(
            "com.tencent.mm",
            "com.eg.android.AlipayGphone",
            "com.sec.android.app.camera",
            "com.android.camera2",
            "com.miui.camera",
            "com.oplus.camera",
            "com.vivo.camera",
            "com.huawei.camera",
            "com.hihonor.camera",
        )
    }
}

/**
 * Android metadata-only implementation of [FastBrainSystemProbe].
 * Strictly avoids `/sdcard` and user-file scanning; guards API 29+ thermal API cleanly for `minSdk = 28`.
 */
class AndroidFastBrainSystemProbe(
    context: Context,
) : FastBrainSystemProbe {
    private val appContext = context.applicationContext
    private val packageManager: PackageManager = appContext.packageManager

    override fun deviceFingerprint(): DeviceFingerprint = DeviceFingerprint(
        brand = Build.BRAND.orEmpty().ifBlank { "unknown" },
        model = Build.MODEL.orEmpty().ifBlank { "unknown" },
        sdkInt = Build.VERSION.SDK_INT,
        manufacturer = Build.MANUFACTURER.orEmpty().ifBlank { Build.BRAND.orEmpty().ifBlank { "unknown" } },
    )

    override fun ownPackageName(): String = appContext.packageName

    @Suppress("DEPRECATION")
    override fun queryLauncherApps(): List<LocalAppEntry> {
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return runCatching {
            packageManager.queryIntentActivities(mainIntent, 0).mapNotNull { info ->
                val act = info.activityInfo?.takeIf { it.exported } ?: return@mapNotNull null
                val label = info.loadLabel(packageManager).toString().trim().ifEmpty { act.packageName }
                val isSystem = (act.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                LocalAppEntry(
                    packageName = act.packageName,
                    displayName = label,
                    normalizedAliases = listOf(InstalledAppResolver.normalizeLabel(label)),
                    launchActivity = act.name,
                    source = LocalAppEntry.SOURCE_LAUNCHER,
                    isSystemApp = isSystem,
                )
            }
        }.getOrDefault(emptyList())
    }

    override fun hasLaunchablePackage(packageName: String): Boolean =
        runCatching { packageManager.getLaunchIntentForPackage(packageName) != null }.getOrDefault(false)

    override fun probeLocaleTag(): String = java.util.Locale.getDefault().toLanguageTag()

    override fun probeRegionCode(): String = java.util.Locale.getDefault().country

    override fun probeTimeZoneId(): String = java.util.TimeZone.getDefault().id

    @Suppress("DEPRECATION")
    override fun probeHasPlayStore(): Boolean =
        runCatching { packageManager.getApplicationInfo("com.android.vending", 0) }.isSuccess

    @Suppress("DEPRECATION")
    override fun resolveIntentHandler(intentSpec: StandardIntentSpec): String? {
        val intent = when (intentSpec) {
            StandardIntentSpec.CAMERA_PREVIEW -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            StandardIntentSpec.RECORDER_SOUND -> Intent(MediaStore.Audio.Media.RECORD_SOUND_ACTION)
            StandardIntentSpec.DIALER_DRAFT -> Intent(Intent.ACTION_DIAL, Uri.parse("tel:"))
            StandardIntentSpec.SMS_DRAFT -> Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:"))
            StandardIntentSpec.CALENDAR_DRAFT -> Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
            StandardIntentSpec.MAP_GEO -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0"))
            StandardIntentSpec.BROWSER_HTTPS -> Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))
            StandardIntentSpec.QR_SCANNER -> Intent("com.google.zxing.client.android.SCAN")
        }
        return runCatching {
            packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo
                ?.packageName
                ?.takeIf { it.isNotBlank() && it != "android" }
        }.getOrNull()
    }

    override fun probeTorchCameraId(): String? = runCatching {
        val cm = appContext.getSystemService(CameraManager::class.java) ?: return null
        cm.cameraIdList.firstOrNull { id ->
            val chars = cm.getCameraCharacteristics(id)
            val facingBack = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            facingBack && hasFlash
        }
    }.getOrNull()

    override fun probeAudioControlAvailable(): Boolean =
        appContext.getSystemService(AudioManager::class.java) != null

    override fun probeBatteryAvailable(): Boolean =
        appContext.getSystemService(BatteryManager::class.java) != null

    override fun probeStorageMemoryAvailable(): Boolean = runCatching {
        // Strictly queries internal app data StatFs & ActivityManager RAM — never /sdcard or external storage.
        val stat = StatFs(appContext.filesDir.absolutePath)
        val am = appContext.getSystemService(ActivityManager::class.java)
        stat.availableBytes >= 0L && am != null
    }.getOrDefault(false)

    override fun probeThermalApiAvailable(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            val pm = appContext.getSystemService(PowerManager::class.java) ?: return false
            pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_NONE
        }.getOrDefault(false)
    }

    override fun probeAccessibilityGlobalActions(): GlobalActionCapabilities =
        GlobalActionCapabilities.forSdk(Build.VERSION.SDK_INT)

    override fun isTargetSdkVisibilityRestricted(): Boolean =
        appContext.applicationInfo.targetSdkVersion >= 30
}
