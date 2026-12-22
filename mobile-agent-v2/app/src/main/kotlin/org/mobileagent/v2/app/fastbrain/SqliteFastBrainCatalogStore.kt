package org.mobileagent.v2.app.fastbrain

import org.mobileagent.v2.app.InstalledAppResolver
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction

/**
 * Durable SQLite catalog store for objective local device facts:
 * 1. `local_app_catalog`
 * 2. `local_device_capabilities`
 *
 * Strictly decoupled from `skills` / `SqliteSkillRegistryStore` (never writes apps into `skills`,
 * never touches locked skills). Compatible with Android API 28 SQLite 3.22 and pure-JVM
 * `JdbcSqliteStore` (zero `org.json`, zero `ON CONFLICT DO UPDATE`).
 */
class SqliteFastBrainCatalogStore(
    private val store: SqliteStore,
) {
    init {
        store.transaction { initializeTables(this) }
    }

    /** Returns existing FastBrain catalog table names (for diagnostics & schema checks). */
    fun listFastBrainTableNames(): Set<String> = store.transaction {
        query(
            "SELECT name FROM sqlite_master WHERE type='table' AND name IN (?,?)",
            ALL_TABLES.toList(),
        ).map { it.str("name") }.toSet()
    }

    /** Returns the persisted device fingerprint key, or null if not yet bootstrapped. */
    fun storedFingerprintKey(): String? = store.transaction {
        query(
            "SELECT device_fingerprint FROM $TABLE_CAPABILITIES WHERE capability_key = ?",
            listOf(KEY_SNAPSHOT),
        ).singleOrNull()?.str("device_fingerprint")?.takeIf { it.isNotBlank() }
    }

    /**
     * Verifies whether persisted device facts match [current].
     * When the device hardware/model/OS SDK changes, atomically wipes ONLY `local_app_catalog`
     * and `local_device_capabilities` (leaving `skills` untouched) and returns `true`.
     */
    fun ensureFingerprintOrReset(current: DeviceFingerprint): Boolean = store.transaction {
        val stored = query(
            "SELECT device_fingerprint FROM $TABLE_CAPABILITIES WHERE capability_key = ?",
            listOf(KEY_SNAPSHOT),
        ).singleOrNull()?.str("device_fingerprint")
        if (stored != null && stored != current.canonicalKey) {
            execute("DELETE FROM $TABLE_APPS")
            execute("DELETE FROM $TABLE_CAPABILITIES")
            true
        } else {
            false
        }
    }

    /** Atomically replaces the entire local app catalog for [fingerprint]. */
    fun replaceAllApps(fingerprint: DeviceFingerprint, apps: List<LocalAppEntry>) {
        store.transaction {
            execute("DELETE FROM $TABLE_APPS")
            for (app in apps) {
                upsertAppInTx(this, fingerprint, app)
            }
        }
    }

    /** Incrementally inserts or updates a single package in `local_app_catalog`. */
    fun upsertApp(fingerprint: DeviceFingerprint, app: LocalAppEntry) {
        store.transaction {
            upsertAppInTx(this, fingerprint, app)
        }
    }

    /** Incrementally removes a single uninstalled package from `local_app_catalog`. */
    fun deleteApp(packageName: String): Boolean = store.transaction {
        execute("DELETE FROM $TABLE_APPS WHERE package_name = ?", listOf(packageName.trim())) > 0
    }

    fun getAppByPackage(packageName: String): LocalAppEntry? = store.transaction {
        query(
            """SELECT package_name, display_name, aliases_json, launch_activity, source, is_system_app, updated_at_ms
               FROM $TABLE_APPS WHERE package_name = ?""".trimIndent(),
            listOf(packageName.trim()),
        ).singleOrNull()?.let(::rowToAppEntry)
    }

    fun listApps(): List<LocalAppEntry> = store.transaction {
        query(
            """SELECT package_name, display_name, aliases_json, launch_activity, source, is_system_app, updated_at_ms
               FROM $TABLE_APPS ORDER BY package_name ASC""".trimIndent(),
        ).map(::rowToAppEntry)
    }

    fun countApps(): Int = store.transaction {
        query("SELECT COUNT(*) AS cnt FROM $TABLE_APPS").singleOrNull()?.num("cnt")?.toInt() ?: 0
    }

    /**
     * Millisecond lookup by exact package name, exact normalized display name/alias,
     * or normalized prefix match.
     */
    fun findAppsByQuery(rawQuery: String): List<LocalAppEntry> {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return emptyList()
        val norm = InstalledAppResolver.normalizeLabel(trimmed)
        return store.transaction {
            val exactPkg = query(
                """SELECT package_name, display_name, aliases_json, launch_activity, source, is_system_app, updated_at_ms
                   FROM $TABLE_APPS WHERE package_name = ?""".trimIndent(),
                listOf(trimmed),
            ).map(::rowToAppEntry)
            if (exactPkg.isNotEmpty()) return@transaction exactPkg

            if (norm.isEmpty()) return@transaction emptyList()
            val exactAlias = query(
                """SELECT package_name, display_name, aliases_json, launch_activity, source, is_system_app, updated_at_ms
                   FROM $TABLE_APPS
                   WHERE normalized_name = ? OR aliases_search LIKE ?
                   ORDER BY LENGTH(normalized_name) ASC, package_name ASC""".trimIndent(),
                listOf(norm, "%|$norm|%"),
            ).map(::rowToAppEntry)
            if (exactAlias.isNotEmpty()) return@transaction exactAlias

            query(
                """SELECT package_name, display_name, aliases_json, launch_activity, source, is_system_app, updated_at_ms
                   FROM $TABLE_APPS
                   WHERE normalized_name LIKE ? OR aliases_search LIKE ?
                   ORDER BY LENGTH(normalized_name) ASC, package_name ASC""".trimIndent(),
                listOf("$norm%", "%|$norm%"),
            ).map(::rowToAppEntry)
        }
    }

    /** Persists the full capability snapshot and per-capability summary rows atomically. */
    fun saveCapabilitySnapshot(snapshot: DeviceCapabilitySnapshot) {
        val encodedSnapshot = FastBrainJsonCodec.encodeSnapshot(snapshot)
        store.transaction {
            execute("DELETE FROM $TABLE_CAPABILITIES")
            insertCapabilityRow(
                tx = this,
                key = KEY_SNAPSHOT,
                fingerprint = snapshot.fingerprint.canonicalKey,
                status = CapabilityStatus.AVAILABLE.name,
                tier = CapabilityTier.NATIVE_API.name,
                payloadJson = encodedSnapshot,
                updatedAtMs = snapshot.scannedAtEpochMs,
            )
            for (probe in snapshot.allProbes()) {
                insertCapabilityRow(
                    tx = this,
                    key = "cap:${probe.key}",
                    fingerprint = snapshot.fingerprint.canonicalKey,
                    status = probe.status.name,
                    tier = probe.tier.name,
                    payloadJson = FastBrainJsonCodec.encodeProbe(probe),
                    updatedAtMs = snapshot.scannedAtEpochMs,
                )
            }
            insertCapabilityRow(
                tx = this,
                key = "cap:global_actions",
                fingerprint = snapshot.fingerprint.canonicalKey,
                status = CapabilityStatus.AVAILABLE.name,
                tier = CapabilityTier.ACCESSIBILITY_GLOBAL.name,
                payloadJson = "{\"bitmap\":${snapshot.globalActions.toBitmapInt()}}",
                updatedAtMs = snapshot.scannedAtEpochMs,
            )
        }
    }

    fun loadCapabilitySnapshot(): DeviceCapabilitySnapshot? = store.transaction {
        query(
            "SELECT payload_json FROM $TABLE_CAPABILITIES WHERE capability_key = ?",
            listOf(KEY_SNAPSHOT),
        ).singleOrNull()?.let { row ->
            FastBrainJsonCodec.decodeSnapshot(row.str("payload_json"))
        }
    }

    private fun upsertAppInTx(tx: SqliteTransaction, fingerprint: DeviceFingerprint, app: LocalAppEntry) {
        val normName = InstalledAppResolver.normalizeLabel(app.displayName).ifEmpty {
            InstalledAppResolver.normalizeLabel(app.packageName)
        }
        val normalizedAliases = buildList {
            if (normName.isNotEmpty()) add(normName)
            app.normalizedAliases
                .map(InstalledAppResolver::normalizeLabel)
                .filter { it.isNotEmpty() }
                .forEach(::add)
        }.distinct()
        val aliasesJson = FastBrainJsonCodec.encodeStringList(normalizedAliases)
        val aliasesSearch = if (normalizedAliases.isEmpty()) "|" else "|${normalizedAliases.joinToString("|")}|"
        val existing = tx.query(
            "SELECT package_name FROM $TABLE_APPS WHERE package_name = ?",
            listOf(app.packageName),
        ).singleOrNull()
        if (existing == null) {
            tx.execute(
                """INSERT INTO $TABLE_APPS (
                    package_name, device_fingerprint, display_name, normalized_name,
                    aliases_json, aliases_search, launch_activity, source, is_system_app, updated_at_ms
                ) VALUES (?,?,?,?,?,?,?,?,?,?)""".trimIndent(),
                listOf(
                    app.packageName,
                    fingerprint.canonicalKey,
                    app.displayName,
                    normName,
                    aliasesJson,
                    aliasesSearch,
                    app.launchActivity,
                    app.source,
                    if (app.isSystemApp) 1 else 0,
                    app.updatedAtEpochMs,
                ),
            )
        } else {
            tx.execute(
                """UPDATE $TABLE_APPS SET
                    device_fingerprint = ?, display_name = ?, normalized_name = ?,
                    aliases_json = ?, aliases_search = ?, launch_activity = ?,
                    source = ?, is_system_app = ?, updated_at_ms = ?
                WHERE package_name = ?""".trimIndent(),
                listOf(
                    fingerprint.canonicalKey,
                    app.displayName,
                    normName,
                    aliasesJson,
                    aliasesSearch,
                    app.launchActivity,
                    app.source,
                    if (app.isSystemApp) 1 else 0,
                    app.updatedAtEpochMs,
                    app.packageName,
                ),
            )
        }
    }

    private fun insertCapabilityRow(
        tx: SqliteTransaction,
        key: String,
        fingerprint: String,
        status: String,
        tier: String,
        payloadJson: String,
        updatedAtMs: Long,
    ) {
        tx.execute(
            """INSERT INTO $TABLE_CAPABILITIES (
                capability_key, device_fingerprint, status, tier, payload_json, updated_at_ms
            ) VALUES (?,?,?,?,?,?)""".trimIndent(),
            listOf(key, fingerprint, status, tier, payloadJson, updatedAtMs),
        )
    }

    private fun rowToAppEntry(row: Map<String, Any?>): LocalAppEntry = LocalAppEntry(
        packageName = row.str("package_name"),
        displayName = row.str("display_name"),
        normalizedAliases = FastBrainJsonCodec.decodeStringList(row.str("aliases_json")),
        launchActivity = row["launch_activity"] as? String,
        source = row.str("source").ifBlank { LocalAppEntry.SOURCE_LAUNCHER },
        isSystemApp = row.num("is_system_app") != 0L,
        updatedAtEpochMs = row.num("updated_at_ms"),
    )

    private fun initializeTables(tx: SqliteTransaction) {
        tx.execute(
            """CREATE TABLE IF NOT EXISTS $TABLE_APPS (
                package_name TEXT PRIMARY KEY,
                device_fingerprint TEXT NOT NULL,
                display_name TEXT NOT NULL,
                normalized_name TEXT NOT NULL,
                aliases_json TEXT NOT NULL,
                aliases_search TEXT NOT NULL,
                launch_activity TEXT,
                source TEXT NOT NULL,
                is_system_app INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL
            )""".trimIndent(),
        )
        tx.execute("CREATE INDEX IF NOT EXISTS idx_local_app_catalog_norm ON $TABLE_APPS(normalized_name)")
        tx.execute(
            """CREATE TABLE IF NOT EXISTS $TABLE_CAPABILITIES (
                capability_key TEXT PRIMARY KEY,
                device_fingerprint TEXT NOT NULL,
                status TEXT NOT NULL,
                tier TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL
            )""".trimIndent(),
        )
    }

    private fun Map<String, Any?>.str(key: String): String = this[key]?.toString().orEmpty()

    private fun Map<String, Any?>.num(key: String): Long = when (val v = this[key]) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull() ?: 0L
        else -> 0L
    }

    companion object {
        const val TABLE_APPS: String = "local_app_catalog"
        const val TABLE_CAPABILITIES: String = "local_device_capabilities"
        private const val KEY_SNAPSHOT: String = "__device_snapshot__"
        val ALL_TABLES: Set<String> = setOf(TABLE_APPS, TABLE_CAPABILITIES)
    }
}

/** Zero-dependency pure-Kotlin JSON codec for FastBrain SQLite serialization (`minSdk = 28` & JVM safe). */
internal object FastBrainJsonCodec {

    fun encodeStringList(items: List<String>): String =
        items.joinToString(prefix = "[", postfix = "]", separator = ",") { quote(it) }

    fun decodeStringList(json: String): List<String> {
        val parsed = MiniJsonParser(json).parse() as? List<*> ?: return emptyList()
        return parsed.mapNotNull { it as? String }
    }

    fun encodeProbe(probe: CapabilityProbeEntry): String = buildString {
        append('{')
        append("\"key\":").append(quote(probe.key)).append(',')
        append("\"status\":").append(quote(probe.status.name)).append(',')
        append("\"tier\":").append(quote(probe.tier.name)).append(',')
        append("\"detail\":").append(quote(probe.detail)).append(',')
        append("\"targetPackage\":").append(probe.targetPackage?.let(::quote) ?: "null")
        append('}')
    }

    fun encodeSnapshot(s: DeviceCapabilitySnapshot): String = buildString {
        append('{')
        append("\"brand\":").append(quote(s.fingerprint.brand)).append(',')
        append("\"model\":").append(quote(s.fingerprint.model)).append(',')
        append("\"sdkInt\":").append(s.fingerprint.sdkInt).append(',')
        append("\"manufacturer\":").append(quote(s.fingerprint.manufacturer)).append(',')
        append("\"torchCameraId\":").append(s.torchCameraId?.let(::quote) ?: "null").append(',')
        append("\"torchCapability\":").append(encodeProbe(s.torchCapability)).append(',')
        append("\"cameraPreview\":").append(encodeProbe(s.cameraPreview)).append(',')
        append("\"recorderUi\":").append(encodeProbe(s.recorderUi)).append(',')
        append("\"dialerDraft\":").append(encodeProbe(s.dialerDraft)).append(',')
        append("\"smsDraft\":").append(encodeProbe(s.smsDraft)).append(',')
        append("\"calendarDraft\":").append(encodeProbe(s.calendarDraft)).append(',')
        append("\"mapGeo\":").append(encodeProbe(s.mapGeo)).append(',')
        append("\"browserHttps\":").append(encodeProbe(s.browserHttps)).append(',')
        append("\"qrScanner\":").append(encodeProbe(s.qrScanner)).append(',')
        append("\"audioControl\":").append(encodeProbe(s.audioControl)).append(',')
        append("\"batteryStatus\":").append(encodeProbe(s.batteryStatus)).append(',')
        append("\"storageMemoryStatus\":").append(encodeProbe(s.storageMemoryStatus)).append(',')
        append("\"thermalStatus\":").append(encodeProbe(s.thermalStatus)).append(',')
        append("\"globalActionsBitmap\":").append(s.globalActions.toBitmapInt()).append(',')
        append("\"scannedAtEpochMs\":").append(s.scannedAtEpochMs).append(',')
        append("\"appCount\":").append(s.appCount).append(',')
        append("\"targetSdkLimitedVisibility\":").append(s.targetSdkLimitedVisibility)
        append('}')
    }

    fun decodeSnapshot(json: String): DeviceCapabilitySnapshot {
        val obj = MiniJsonParser(json).parse() as? Map<*, *>
            ?: error("Invalid capability snapshot JSON")
        val fp = DeviceFingerprint(
            brand = obj.reqStr("brand"),
            model = obj.reqStr("model"),
            sdkInt = obj.reqLong("sdkInt").toInt(),
            manufacturer = obj.optStr("manufacturer") ?: obj.reqStr("brand"),
        )
        return DeviceCapabilitySnapshot(
            fingerprint = fp,
            torchCameraId = obj.optStr("torchCameraId"),
            torchCapability = decodeProbe(obj["torchCapability"], "torch"),
            cameraPreview = decodeProbe(obj["cameraPreview"], "camera_preview"),
            recorderUi = decodeProbe(obj["recorderUi"], "recorder_ui"),
            dialerDraft = decodeProbe(obj["dialerDraft"], "dialer_draft"),
            smsDraft = decodeProbe(obj["smsDraft"], "sms_draft"),
            calendarDraft = decodeProbe(obj["calendarDraft"], "calendar_draft"),
            mapGeo = decodeProbe(obj["mapGeo"], "map_geo"),
            browserHttps = decodeProbe(obj["browserHttps"], "browser_https"),
            qrScanner = decodeProbe(obj["qrScanner"], "qr_scanner"),
            audioControl = decodeProbe(obj["audioControl"], "audio_control"),
            batteryStatus = decodeProbe(obj["batteryStatus"], "battery_status"),
            storageMemoryStatus = decodeProbe(obj["storageMemoryStatus"], "storage_memory_status"),
            thermalStatus = decodeProbe(obj["thermalStatus"], "thermal_status"),
            globalActions = GlobalActionCapabilities.fromBitmapInt(obj.reqLong("globalActionsBitmap").toInt()),
            oemProfile = OemCheckupProfile.forManufacturer(fp.manufacturer, fp.sdkInt),
            scannedAtEpochMs = obj.reqLong("scannedAtEpochMs"),
            appCount = obj.reqLong("appCount").toInt(),
            targetSdkLimitedVisibility = obj["targetSdkLimitedVisibility"] as? Boolean ?: false,
        )
    }

    private fun decodeProbe(raw: Any?, fallbackKey: String): CapabilityProbeEntry {
        val map = raw as? Map<*, *> ?: return CapabilityProbeEntry(
            key = fallbackKey,
            status = CapabilityStatus.UNAVAILABLE,
            tier = CapabilityTier.UNAVAILABLE,
        )
        return CapabilityProbeEntry(
            key = map.optStr("key") ?: fallbackKey,
            status = runCatching { CapabilityStatus.valueOf(map.reqStr("status")) }
                .getOrDefault(CapabilityStatus.UNAVAILABLE),
            tier = runCatching { CapabilityTier.valueOf(map.reqStr("tier")) }
                .getOrDefault(CapabilityTier.UNAVAILABLE),
            detail = map.optStr("detail").orEmpty(),
            targetPackage = map.optStr("targetPackage"),
        )
    }

    private fun Map<*, *>.reqStr(key: String): String = (this[key] as? String).orEmpty()
    private fun Map<*, *>.optStr(key: String): String? = this[key] as? String
    private fun Map<*, *>.reqLong(key: String): Long = when (val v = this[key]) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull() ?: 0L
        else -> 0L
    }

    private fun quote(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }

    private class MiniJsonParser(private val input: String) {
        private var pos = 0

        fun parse(): Any? {
            skipWs()
            if (pos >= input.length) return null
            return parseValue()
        }

        private fun parseValue(): Any? {
            skipWs()
            if (pos >= input.length) error("Unexpected end of JSON")
            return when (input[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> {
                    pos += 4
                    true
                }
                'f' -> {
                    pos += 5
                    false
                }
                'n' -> {
                    pos += 4
                    null
                }
                else -> parseNumber()
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = linkedMapOf<String, Any?>()
            skipWs()
            if (pos < input.length && input[pos] == '}') {
                pos++
                return map
            }
            while (pos < input.length) {
                skipWs()
                val key = parseString()
                skipWs()
                if (pos < input.length && input[pos] == ':') pos++
                map[key] = parseValue()
                skipWs()
                if (pos < input.length && input[pos] == ',') {
                    pos++
                } else if (pos < input.length && input[pos] == '}') {
                    pos++
                    break
                } else {
                    break
                }
            }
            return map
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = mutableListOf<Any?>()
            skipWs()
            if (pos < input.length && input[pos] == ']') {
                pos++
                return list
            }
            while (pos < input.length) {
                list += parseValue()
                skipWs()
                if (pos < input.length && input[pos] == ',') {
                    pos++
                } else if (pos < input.length && input[pos] == ']') {
                    pos++
                    break
                } else {
                    break
                }
            }
            return list
        }

        private fun parseString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> if (pos < input.length) {
                        when (val esc = input[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> if (pos + 4 <= input.length) {
                                sb.append(input.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }

        private fun parseNumber(): Long {
            val start = pos
            while (pos < input.length && input[pos] in "-0123456789") pos++
            return input.substring(start, pos).toLongOrNull() ?: 0L
        }

        private fun skipWs() {
            while (pos < input.length && input[pos] in " \t\r\n") pos++
        }
    }
}
