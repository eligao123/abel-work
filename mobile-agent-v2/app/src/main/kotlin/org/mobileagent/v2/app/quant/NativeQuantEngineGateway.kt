package org.mobileagent.v2.app.quant

import android.content.Context
import org.mobileagent.v2.marsnative.BacktestResultDto
import org.mobileagent.v2.marsnative.DatasetSummaryDto
import org.mobileagent.v2.marsnative.MkbFreqDto
import org.mobileagent.v2.marsnative.MkbLayoutDto
import org.mobileagent.v2.marsnative.NativeQuantException
import org.mobileagent.v2.marsnative.QuantVault
import org.mobileagent.v2.marsnative.SandboxResultDto
import org.mobileagent.v2.marsnative.TradeSideDto
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Production UniFFI implementation backed by unified `libmars_native.so`.
 *
 * Strictly defers native `.so` loading until the first background-thread operation; neither
 * static class initialization nor constructor invocation loads JNA or the Rust cdylib.
 */
class NativeQuantEngineGateway(
    val vaultDir: File,
) : QuantEngineGateway {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, VAULT_DIR_NAME))

    private val lock = Any()
    @Volatile
    private var cachedVault: QuantVault? = null
    @Volatile
    private var closed = false

    private fun requireVault(): QuantVault {
        if (closed) {
            throw QuantGatewayException(QuantErrorCode.INTERNAL_ERROR, "量化引擎已关闭")
        }
        cachedVault?.let { return it }
        return synchronized(lock) {
            if (closed) {
                throw QuantGatewayException(QuantErrorCode.INTERNAL_ERROR, "量化引擎已关闭")
            }
            cachedVault?.let { return@synchronized it }
            if (!vaultDir.exists() && !vaultDir.mkdirs() && !vaultDir.isDirectory) {
                throw QuantGatewayException(QuantErrorCode.IO_ERROR, "无法创建 quant_vault 目录")
            }
            val opened = runNative { QuantVault.open(vaultDir.canonicalPath) }
            cachedVault = opened
            opened
        }
    }

    override fun verifyAndRegister(tempFileName: String, datasetId: String): DatasetMeta {
        val validId = DatasetIdValidator.requireValid(datasetId)
        validateLocalFileName(tempFileName)

        val canonicalRoot = try {
            if (!vaultDir.exists()) vaultDir.mkdirs()
            vaultDir.canonicalFile
        } catch (e: IOException) {
            throw QuantGatewayException(QuantErrorCode.IO_ERROR, "无法解析 quant_vault 路径", e)
        }
        val tempFile = File(canonicalRoot, tempFileName).canonicalFile
        if (tempFile.parentFile != canonicalRoot || !tempFile.isFile) {
            throw QuantGatewayException(QuantErrorCode.PATH_TRAVERSAL_DENIED, "暂存文件不在仓库目录内")
        }

        // Stage under a valid temporary dataset ID so Rust verifies magic, header bounds, and
        // CRC32 BEFORE atomically replacing any existing `<datasetId>.mkb`.
        val stageId = "_stg_" + UUID.randomUUID().toString().replace("-", "").take(16)
        val stageFile = File(canonicalRoot, "$stageId.mkb")
        val targetFile = File(canonicalRoot, "$validId.mkb")

        return try {
            moveFileAtomic(tempFile, stageFile)
            val vault = requireVault()
            runNative { vault.verifyAndRegister(stageId) }
            moveFileAtomic(stageFile, targetFile)
            val summary = runNative { vault.verifyAndRegister(validId) }
            summary.toMeta()
        } finally {
            if (stageFile.exists()) {
                stageFile.delete()
            }
        }
    }

    override fun registerExisting(datasetId: String): DatasetMeta {
        val validId = DatasetIdValidator.requireValid(datasetId)
        val vault = requireVault()
        return runNative { vault.verifyAndRegister(validId) }.toMeta()
    }

    override fun runMa60Backtest(
        datasetId: String,
        symbol: String,
        params: Ma60BacktestParams,
    ): QuantBacktestResult {
        val validId = DatasetIdValidator.requireValid(datasetId)
        if (symbol.isBlank()) {
            throw QuantGatewayException(QuantErrorCode.INVALID_ARGUMENT, "标的代码不能为空")
        }
        if (params.lotSize <= 0) {
            throw QuantGatewayException(QuantErrorCode.INVALID_ARGUMENT, "整手股数必须大于 0")
        }
        val vault = requireVault()
        val dto = runNative {
            vault.runMa60Backtest(
                datasetId = validId,
                symbol = symbol.trim(),
                initialCashYuan = params.initialCashYuan,
                commissionRate = params.commissionRate,
                minFeeYuan = params.minFeeYuan,
                lotSize = params.lotSize.toUInt(),
            )
        }
        return dto.toDomain()
    }

    override fun runRhaiOnDataset(
        datasetId: String,
        symbol: String,
        script: String,
        maxOps: Long,
    ): QuantSandboxResult {
        val validId = DatasetIdValidator.requireValid(datasetId)
        if (symbol.isBlank()) {
            throw QuantGatewayException(QuantErrorCode.INVALID_ARGUMENT, "标的代码不能为空")
        }
        val boundedOps = maxOps.coerceAtLeast(1L).toULong()
        val vault = requireVault()
        val dto = runNative {
            vault.runRhaiOnDataset(
                datasetId = validId,
                symbol = symbol.trim(),
                script = script,
                maxOps = boundedOps,
            )
        }
        return dto.toDomain()
    }

    override fun evictCache() {
        // Never trigger native library loading during memory trim if the vault has not been opened.
        val vault = cachedVault ?: return
        runCatching { vault.evictCache() }
    }

    override fun close() {
        val toClose = synchronized(lock) {
            closed = true
            val existing = cachedVault
            cachedVault = null
            existing
        }
        runCatching { toClose?.close() }
    }

    private fun validateLocalFileName(name: String) {
        if (name.isEmpty() || name.length > 80 || name.contains('/') || name.contains('\\') || name.contains("..")) {
            throw QuantGatewayException(QuantErrorCode.PATH_TRAVERSAL_DENIED, "非法暂存文件名")
        }
    }

    private fun moveFileAtomic(source: File, destination: File) {
        try {
            Files.move(
                source.toPath(),
                destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            try {
                Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (e: IOException) {
                throw QuantGatewayException(QuantErrorCode.IO_ERROR, "暂存文件提交失败", e)
            }
        } catch (e: IOException) {
            throw QuantGatewayException(QuantErrorCode.IO_ERROR, "暂存文件提交失败", e)
        }
    }

    private inline fun <T> runNative(block: () -> T): T = try {
        block()
    } catch (e: NativeQuantException) {
        throw mapNativeException(e)
    } catch (e: UnsatisfiedLinkError) {
        throw QuantGatewayException(
            code = QuantErrorCode.NATIVE_LIBRARY_UNAVAILABLE,
            userMessage = "原生引擎库 libmars_native.so 不可用（需 arm64-v8a 设备与已构建产物）",
            cause = e,
        )
    } catch (e: NoClassDefFoundError) {
        throw QuantGatewayException(
            code = QuantErrorCode.NATIVE_LIBRARY_UNAVAILABLE,
            userMessage = "JNA 或原生绑定不可用",
            cause = e,
        )
    }

    private fun mapNativeException(e: NativeQuantException): QuantGatewayException = when (e) {
        is NativeQuantException.InvalidArgument ->
            QuantGatewayException(QuantErrorCode.INVALID_ARGUMENT, sanitize(e.detail), e)
        is NativeQuantException.InvalidDatasetId ->
            QuantGatewayException(QuantErrorCode.INVALID_DATASET_ID, sanitize(e.detail), e)
        is NativeQuantException.PathTraversalDenied ->
            QuantGatewayException(QuantErrorCode.PATH_TRAVERSAL_DENIED, "路径越界已被拒止", e)
        is NativeQuantException.IoException ->
            QuantGatewayException(QuantErrorCode.IO_ERROR, "数据文件读取失败", e)
        is NativeQuantException.FileTooLarge ->
            QuantGatewayException(QuantErrorCode.FILE_TOO_LARGE, "文件超过大小上限 (${e.actual} > ${e.max})", e)
        is NativeQuantException.CorruptMkbHeader ->
            QuantGatewayException(QuantErrorCode.CORRUPT_MKB_HEADER, "文件格式损坏: ${sanitize(e.detail)}", e)
        is NativeQuantException.Crc32Mismatch ->
            QuantGatewayException(QuantErrorCode.CRC32_MISMATCH, "CRC32 校验失败，数据可能被篡改或截断", e)
        is NativeQuantException.SymbolNotFound ->
            QuantGatewayException(QuantErrorCode.SYMBOL_NOT_FOUND, "未找到标的 ${sanitize(e.symbol)}", e)
        is NativeQuantException.InsufficientData ->
            QuantGatewayException(QuantErrorCode.INSUFFICIENT_DATA, "有效 K 线不足（需要 ${e.required}，实际 ${e.actual}）", e)
        is NativeQuantException.OpLimitExceeded ->
            QuantGatewayException(QuantErrorCode.OP_LIMIT_EXCEEDED, "Rhai 脚本超过步数上限 (${e.limit})", e)
        is NativeQuantException.SandboxSyntaxException ->
            QuantGatewayException(QuantErrorCode.SANDBOX_SYNTAX_ERROR, "Rhai 语法错误或禁用关键字: ${sanitize(e.detail)}", e)
        is NativeQuantException.SandboxResourceLimit ->
            QuantGatewayException(QuantErrorCode.SANDBOX_RESOURCE_LIMIT, "Rhai 超出内存/递归上限: ${sanitize(e.detail)}", e)
        is NativeQuantException.SandboxRuntimeException ->
            QuantGatewayException(QuantErrorCode.SANDBOX_RUNTIME_ERROR, "Rhai 运行拒绝: ${sanitize(e.detail)}", e)
        is NativeQuantException.NumericOverflow ->
            QuantGatewayException(QuantErrorCode.NUMERIC_OVERFLOW, "数值计算溢出", e)
        is NativeQuantException.LockPoisoned ->
            QuantGatewayException(QuantErrorCode.INTERNAL_ERROR, "内部缓存锁状态异常", e)
    }

    private fun sanitize(raw: String?): String =
        raw.orEmpty().removePrefix("detail=").replace(Regex("[\\r\\n\\t]+"), " ").trim().take(160)

    private fun DatasetSummaryDto.toMeta(): DatasetMeta = DatasetMeta(
        datasetId = datasetId,
        freq = when (freq) {
            MkbFreqDto.DAILY -> "Daily"
            MkbFreqDto.FIVE_MIN -> "5m"
        },
        layout = when (layout) {
            MkbLayoutDto.SYMBOL_MAJOR -> "SymbolMajor"
            MkbLayoutDto.TIME_MAJOR -> "TimeMajor"
        },
        numSymbols = numSymbols.toInt(),
        numBars = numBars.toInt(),
        payloadCrc32 = payloadCrc32.toLong(),
        fileBytes = fileBytes.toLong(),
        symbols = symbols.toList(),
    )

    private fun BacktestResultDto.toDomain(): QuantBacktestResult = QuantBacktestResult(
        symbol = symbol,
        barsEvaluated = barsEvaluated.toInt(),
        skippedInvalidBars = skippedInvalidBars.toInt(),
        initialCashHao = initialCashHao,
        finalCashHao = finalCashHao,
        finalShares = finalShares.toLong(),
        finalEquityHao = finalEquityHao,
        finalEquityYuan = finalEquityYuan,
        totalCommissionHao = totalCommissionHao,
        totalCommissionYuan = totalCommissionYuan,
        totalReturnPct = totalReturnPct,
        maxDrawdownPct = maxDrawdownPct,
        sharpeRatio = sharpeRatio,
        winRatePct = winRatePct,
        tradeCount = tradeCount.toInt(),
        trades = trades.map { t ->
            QuantTradeRecord(
                barIndex = t.barIndex.toInt(),
                timestamp = t.timestamp,
                side = when (t.side) {
                    TradeSideDto.BUY -> "BUY"
                    TradeSideDto.SELL -> "SELL"
                },
                shares = t.shares.toLong(),
                priceHao = t.priceHao,
                notionalHao = t.notionalHao,
                commissionHao = t.commissionHao,
            )
        },
        equityCurve = equityCurve.map { p ->
            QuantEquityPoint(
                barIndex = p.barIndex.toInt(),
                timestamp = p.timestamp,
                equityHao = p.equityHao,
                equityYuan = p.equityYuan,
            )
        },
        paritySha256 = paritySha256,
    )

    private fun SandboxResultDto.toDomain(): QuantSandboxResult = QuantSandboxResult(
        signal = signal,
        signalActive = signalActive,
        opsUsed = opsUsed.toLong(),
        elapsedMicros = elapsedMicros.toLong(),
        paritySha256 = paritySha256,
    )

    companion object {
        const val VAULT_DIR_NAME = "quant_vault"
    }
}
