package org.mobileagent.v2.app.quant

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber

data class StrategySnapshot(
    val versionId: String,
    val timestampMs: Long,
    val summary: String,
    val datasetId: String,
    val symbol: String,
    val backtestParitySha256: String?,
    val sandboxParitySha256: String?,
    val signal: Double?,
    val signalActive: Boolean?,
    val opsUsed: Long?,
    val totalReturnPct: Double?,
    val maxDrawdownPct: Double?,
    val tradeCount: Int?,
)

/**
 * Atomic file-backed Rhai strategy snapshot store under `filesDir/quant_strategies/`.
 *
 * Layout:
 * - `active.rhai` (active strategy script)
 * - `active_version.txt` (active version ID)
 * - `snapshots/<versionId>.rhai`
 * - `snapshots/<versionId>.json`
 *
 * Every mutation writes `.tmp` -> `flush()` + `fd.sync()` -> atomic rename, cleaning `.tmp` in `finally`.
 */
class StrategyVersionStore(
    val rootDir: File,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, STORE_DIR_NAME))

    private val lock = Any()
    private val snapshotsDir: File get() = File(rootDir, SNAPSHOTS_DIR_NAME)
    private val activeFile: File get() = File(rootDir, ACTIVE_SCRIPT_NAME)
    private val activeVersionFile: File get() = File(rootDir, ACTIVE_VERSION_NAME)

    fun ensureBaselineInitialized(baselineScriptProvider: () -> String): StrategySnapshot = synchronized(lock) {
        ensureDirectories()
        cleanupStaleTemps()
        if (!activeFile.isFile) {
            val script = baselineScriptProvider()
            val check = RhaiCandidateGuard.precheck(script)
            if (!check.accepted) {
                throw QuantGatewayException(
                    code = QuantErrorCode.INVALID_ARGUMENT,
                    userMessage = "基线策略预检失败: ${check.detail}",
                )
            }
            val baseline = StrategySnapshot(
                versionId = BASELINE_VERSION_ID,
                timestampMs = nowMillis(),
                summary = "初始基线策略 (ma60.rhai)",
                datasetId = GoldenParityExpected.DATASET_ID,
                symbol = GoldenParityExpected.SYMBOL,
                backtestParitySha256 = GoldenParityExpected.EXPECTED_BACKTEST_SHA256,
                sandboxParitySha256 = GoldenParityExpected.EXPECTED_SANDBOX_SHA256,
                signal = 1.0,
                signalActive = true,
                opsUsed = 11L,
                totalReturnPct = null,
                maxDrawdownPct = null,
                tradeCount = null,
            )
            writeSnapshotFiles(baseline, script)
            writeActiveFiles(BASELINE_VERSION_ID, script)
            return@synchronized baseline
        }
        val activeId = readActiveVersionIdOrDefault()
        return@synchronized readSnapshotMeta(activeId) ?: StrategySnapshot(
            versionId = activeId,
            timestampMs = activeFile.lastModified(),
            summary = "当前激活策略",
            datasetId = GoldenParityExpected.DATASET_ID,
            symbol = GoldenParityExpected.SYMBOL,
            backtestParitySha256 = null,
            sandboxParitySha256 = null,
            signal = null,
            signalActive = null,
            opsUsed = null,
            totalReturnPct = null,
            maxDrawdownPct = null,
            tradeCount = null,
        )
    }

    fun activeScript(): String = synchronized(lock) {
        if (!activeFile.isFile) {
            throw QuantGatewayException(QuantErrorCode.IO_ERROR, "尚未初始化激活策略脚本")
        }
        try {
            activeFile.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            throw QuantGatewayException(QuantErrorCode.IO_ERROR, "读取激活策略失败", e)
        }
    }

    fun activeVersionId(): String = synchronized(lock) {
        readActiveVersionIdOrDefault()
    }

    fun listSnapshots(): List<StrategySnapshot> = synchronized(lock) {
        if (!snapshotsDir.isDirectory) return@synchronized emptyList()
        val files = snapshotsDir.listFiles { file -> file.isFile && file.name.endsWith(".json") }.orEmpty()
        files.mapNotNull { file ->
            runCatching { decodeSnapshotJson(file.readText(Charsets.UTF_8)) }.getOrNull()
        }.sortedWith(compareByDescending<StrategySnapshot> { it.timestampMs }.thenByDescending { it.versionId })
    }

    fun previousVersionId(): String? = synchronized(lock) {
        val current = readActiveVersionIdOrDefault()
        listSnapshots().firstOrNull { it.versionId != current }?.versionId
    }

    fun promoteCandidate(
        candidateScript: String,
        summary: String,
        datasetId: String,
        symbol: String,
        sandboxResult: QuantSandboxResult,
        backtestResult: QuantBacktestResult? = null,
        versionId: String? = null,
    ): StrategySnapshot = synchronized(lock) {
        ensureDirectories()
        cleanupStaleTemps()
        val precheck = RhaiCandidateGuard.precheck(candidateScript)
        if (!precheck.accepted) {
            throw QuantGatewayException(
                code = QuantErrorCode.INVALID_ARGUMENT,
                userMessage = "晋级拒绝：${precheck.detail}",
            )
        }
        val metricsCheck = RhaiCandidateGuard.validateSandboxMetrics(sandboxResult, backtestResult)
        if (!metricsCheck.accepted) {
            throw QuantGatewayException(
                code = QuantErrorCode.INVALID_ARGUMENT,
                userMessage = "晋级拒绝：${metricsCheck.detail}",
            )
        }
        val ts = nowMillis()
        val resolvedId = versionId?.also(::requireValidVersionId) ?: nextVersionId(ts)
        val snapshot = StrategySnapshot(
            versionId = resolvedId,
            timestampMs = ts,
            summary = summary.trim().ifBlank { "AI 调优候选晋级" }.take(200),
            datasetId = DatasetIdValidator.requireValid(datasetId),
            symbol = symbol.trim().ifBlank { GoldenParityExpected.SYMBOL },
            backtestParitySha256 = backtestResult?.paritySha256,
            sandboxParitySha256 = sandboxResult.paritySha256,
            signal = sandboxResult.signal,
            signalActive = sandboxResult.signalActive,
            opsUsed = sandboxResult.opsUsed,
            totalReturnPct = backtestResult?.totalReturnPct,
            maxDrawdownPct = backtestResult?.maxDrawdownPct,
            tradeCount = backtestResult?.tradeCount,
        )
        writeSnapshotFiles(snapshot, candidateScript)
        writeActiveFiles(resolvedId, candidateScript)
        snapshot
    }

    fun rollbackTo(versionId: String): StrategySnapshot = synchronized(lock) {
        requireValidVersionId(versionId)
        ensureDirectories()
        cleanupStaleTemps()
        val canonicalSnapshots = snapshotsDir.canonicalFile
        val scriptFile = File(canonicalSnapshots, "$versionId.rhai").canonicalFile
        if (scriptFile.parentFile != canonicalSnapshots || !scriptFile.isFile) {
            throw QuantGatewayException(
                code = QuantErrorCode.INVALID_ARGUMENT,
                userMessage = "未找到目标历史快照: $versionId",
            )
        }
        val script = try {
            scriptFile.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            throw QuantGatewayException(QuantErrorCode.IO_ERROR, "读取历史快照脚本失败", e)
        }
        val check = RhaiCandidateGuard.precheck(script)
        if (!check.accepted) {
            throw QuantGatewayException(
                code = QuantErrorCode.INVALID_ARGUMENT,
                userMessage = "历史快照脚本未通过安全预检: ${check.detail}",
            )
        }
        writeActiveFiles(versionId, script)
        readSnapshotMeta(versionId) ?: StrategySnapshot(
            versionId = versionId,
            timestampMs = scriptFile.lastModified(),
            summary = "已回退至 $versionId",
            datasetId = GoldenParityExpected.DATASET_ID,
            symbol = GoldenParityExpected.SYMBOL,
            backtestParitySha256 = null,
            sandboxParitySha256 = null,
            signal = null,
            signalActive = null,
            opsUsed = null,
            totalReturnPct = null,
            maxDrawdownPct = null,
            tradeCount = null,
        )
    }

    fun cleanupStaleTemps() {
        for (dir in listOf(rootDir, snapshotsDir)) {
            if (!dir.isDirectory) continue
            dir.listFiles { file -> file.isFile && file.name.endsWith(".tmp") }
                ?.forEach { it.delete() }
        }
    }

    private fun ensureDirectories() {
        if (!rootDir.exists() && !rootDir.mkdirs() && !rootDir.isDirectory) {
            throw QuantGatewayException(QuantErrorCode.IO_ERROR, "无法创建策略目录")
        }
        if (!snapshotsDir.exists() && !snapshotsDir.mkdirs() && !snapshotsDir.isDirectory) {
            throw QuantGatewayException(QuantErrorCode.IO_ERROR, "无法创建策略快照目录")
        }
    }

    private fun nextVersionId(timestampMs: Long): String {
        val existingCount = snapshotsDir.listFiles { f -> f.isFile && f.name.endsWith(".rhai") }?.size ?: 0
        var seq = existingCount + 1
        while (true) {
            val candidate = "v${seq}_${timestampMs}"
            if (!File(snapshotsDir, "$candidate.rhai").exists()) return candidate
            seq++
        }
    }

    private fun readActiveVersionIdOrDefault(): String {
        if (!activeVersionFile.isFile) return BASELINE_VERSION_ID
        val raw = runCatching { activeVersionFile.readText(Charsets.UTF_8).trim() }.getOrNull().orEmpty()
        return if (VERSION_ID_PATTERN.matches(raw)) raw else BASELINE_VERSION_ID
    }

    private fun readSnapshotMeta(versionId: String): StrategySnapshot? {
        if (!VERSION_ID_PATTERN.matches(versionId)) return null
        val file = File(snapshotsDir, "$versionId.json")
        if (!file.isFile) return null
        return runCatching { decodeSnapshotJson(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun writeSnapshotFiles(snapshot: StrategySnapshot, script: String) {
        val scriptTarget = File(snapshotsDir, "${snapshot.versionId}.rhai")
        val metaTarget = File(snapshotsDir, "${snapshot.versionId}.json")
        writeAtomic(scriptTarget, script.toByteArray(Charsets.UTF_8))
        writeAtomic(metaTarget, encodeSnapshotJson(snapshot).toByteArray(Charsets.UTF_8))
    }

    private fun writeActiveFiles(versionId: String, script: String) {
        writeAtomic(activeFile, script.toByteArray(Charsets.UTF_8))
        writeAtomic(activeVersionFile, versionId.toByteArray(Charsets.UTF_8))
    }

    internal fun writeAtomic(target: File, bytes: ByteArray) {
        val parent = target.parentFile
            ?: throw QuantGatewayException(QuantErrorCode.IO_ERROR, "无效目标路径")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw QuantGatewayException(QuantErrorCode.IO_ERROR, "无法创建目录")
        }
        val tmp = File(parent, "${target.name}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: IOException) {
            throw QuantGatewayException(QuantErrorCode.IO_ERROR, "原子写入策略文件失败", e)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun requireValidVersionId(versionId: String) {
        if (!VERSION_ID_PATTERN.matches(versionId)) {
            throw QuantGatewayException(
                code = QuantErrorCode.INVALID_ARGUMENT,
                userMessage = "非法策略版本 ID: $versionId",
            )
        }
    }

    companion object {
        const val STORE_DIR_NAME = "quant_strategies"
        const val SNAPSHOTS_DIR_NAME = "snapshots"
        const val ACTIVE_SCRIPT_NAME = "active.rhai"
        const val ACTIVE_VERSION_NAME = "active_version.txt"
        const val BASELINE_VERSION_ID = "v1_baseline"
        private val VERSION_ID_PATTERN = Regex("^[a-zA-Z0-9_-]{1,64}$")

        internal fun encodeSnapshotJson(s: StrategySnapshot): String = buildString {
            append("{\n")
            append("  \"versionId\": ").append(quoteJson(s.versionId)).append(",\n")
            append("  \"timestampMs\": ").append(s.timestampMs).append(",\n")
            append("  \"summary\": ").append(quoteJson(s.summary)).append(",\n")
            append("  \"datasetId\": ").append(quoteJson(s.datasetId)).append(",\n")
            append("  \"symbol\": ").append(quoteJson(s.symbol)).append(",\n")
            append("  \"backtestParitySha256\": ").append(s.backtestParitySha256?.let(::quoteJson) ?: "null").append(",\n")
            append("  \"sandboxParitySha256\": ").append(s.sandboxParitySha256?.let(::quoteJson) ?: "null").append(",\n")
            append("  \"signal\": ").append(s.signal?.let { String.format(Locale.US, "%.8f", it) } ?: "null").append(",\n")
            append("  \"signalActive\": ").append(s.signalActive?.toString() ?: "null").append(",\n")
            append("  \"opsUsed\": ").append(s.opsUsed?.toString() ?: "null").append(",\n")
            append("  \"totalReturnPct\": ").append(s.totalReturnPct?.let { String.format(Locale.US, "%.8f", it) } ?: "null").append(",\n")
            append("  \"maxDrawdownPct\": ").append(s.maxDrawdownPct?.let { String.format(Locale.US, "%.8f", it) } ?: "null").append(",\n")
            append("  \"tradeCount\": ").append(s.tradeCount?.toString() ?: "null").append("\n")
            append("}\n")
        }

        internal fun decodeSnapshotJson(json: String): StrategySnapshot {
            val map = FlatJsonCodec.parseObject(json)
            return StrategySnapshot(
                versionId = map.stringValue("versionId") ?: error("missing versionId"),
                timestampMs = map.longValue("timestampMs") ?: error("missing timestampMs"),
                summary = map.stringValue("summary").orEmpty(),
                datasetId = map.stringValue("datasetId") ?: GoldenParityExpected.DATASET_ID,
                symbol = map.stringValue("symbol") ?: GoldenParityExpected.SYMBOL,
                backtestParitySha256 = map.stringValue("backtestParitySha256"),
                sandboxParitySha256 = map.stringValue("sandboxParitySha256"),
                signal = map.doubleValue("signal"),
                signalActive = map.boolValue("signalActive"),
                opsUsed = map.longValue("opsUsed"),
                totalReturnPct = map.doubleValue("totalReturnPct"),
                maxDrawdownPct = map.doubleValue("maxDrawdownPct"),
                tradeCount = map.longValue("tradeCount")?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt(),
            )
        }

        internal fun quoteJson(value: String): String = StrictJsonCodec.quote(value)
    }
}

internal object FlatJsonCodec {
    private val jsonCodec = StrictJsonCodec(maxDepth = 1)

    fun parseObject(input: String): Map<String, Any?> = jsonCodec.parseObject(input).also { fields ->
        require(fields.values.none { it is Map<*, *> || it is List<*> }) { "expected a flat JSON object" }
    }
}

private fun Map<String, Any?>.stringValue(key: String): String? = this[key] as? String
private fun Map<String, Any?>.boolValue(key: String): Boolean? = this[key] as? Boolean
private fun Map<String, Any?>.longValue(key: String): Long? = when (val value = this[key]) {
    is JsonNumber -> value.asLongOrNull()
    is String -> value.toLongOrNull()
    else -> null
}
private fun Map<String, Any?>.doubleValue(key: String): Double? = when (val value = this[key]) {
    is JsonNumber -> value.asDoubleOrNull()
    is String -> value.toDoubleOrNull()?.takeIf { it.isFinite() }
    else -> null
}
