package org.mobileagent.v2.app.analyst

import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

internal fun interface MarketData {
    fun dailyCloses(symbol: String, isCurrent: () -> Boolean): List<DailyClose>

    fun dailyBars(symbol: String, isCurrent: () -> Boolean): MarketBars = MarketBars(
        dailyCloses(symbol, isCurrent).map { DailyBar(it.day, null, null, null, it.price, null) },
        PriceSeriesMode.QFQ,
    )
}

internal data class MarketBars(val bars: List<DailyBar>, val priceSeriesMode: PriceSeriesMode)

internal class TencentDailyMarketData(
    private val open: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
) : MarketData {
    override fun dailyCloses(symbol: String, isCurrent: () -> Boolean): List<DailyClose> =
        dailyBars(symbol, isCurrent).bars.map { DailyClose(it.day, it.close) }

    override fun dailyBars(symbol: String, isCurrent: () -> Boolean): MarketBars {
        require(AnalystCommand.isSymbol(symbol))
        checkAnalystCurrent(isCurrent)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        val connection = open(URL("https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param=$symbol,day,,,260,qfq"))
        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 2_500
            connection.readTimeout = 2_500
            if (connection.responseCode != 200) throw IOException("行情服务响应失败")
            if (connection.contentLength > MAX_BYTES) throw IOException("行情响应过大")
            val body = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    checkAnalystCurrent(isCurrent)
                    if (System.nanoTime() - deadline >= 0) throw SocketTimeoutException("行情请求超时")
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > MAX_BYTES - output.size()) throw IOException("行情响应过大")
                    output.write(buffer, 0, count)
                }
                output.toString(Charsets.UTF_8.name())
            }
            return parseBarsPayload(body, symbol)
        } finally {
            connection.disconnect()
        }
    }

    internal companion object {
        const val MAX_BYTES = 256 * 1024

        internal fun parsePayload(body: String, symbol: String): List<DailyClose> =
            parseBarsPayload(body, symbol).bars.map { DailyClose(it.day, it.close) }

        internal fun parseBarsPayload(body: String, symbol: String): MarketBars {
            val root = StrictJsonCodec(maxDepth = 12).parseObject(body)
            if ((root["code"] as? StrictJsonCodec.JsonNumber)?.asIntOrNull() != 0) {
                throw IOException("行情服务返回错误")
            }
            val rowSet = (root["data"] as? Map<*, *>)?.get(symbol) as? Map<*, *> ?: return MarketBars(emptyList(), PriceSeriesMode.QFQ)
            val qfqRows = rowSet["qfqday"] as? List<*>
            val rows = qfqRows ?: (rowSet["day"] as? List<*>) ?: return MarketBars(emptyList(), PriceSeriesMode.QFQ)
            val mode = if (qfqRows != null) PriceSeriesMode.QFQ else PriceSeriesMode.RAW_FALLBACK
            if (rows.size > 260) throw IOException("行情日线数超过请求上限")
            val bars = rows.mapNotNull { item ->
                val row = item as? List<*> ?: return@mapNotNull null
                val date = row.firstOrNull() as? String ?: return@mapNotNull null
                val day = try {
                    LocalDate.parse(date)
                } catch (_: DateTimeParseException) {
                    return@mapNotNull null
                }
                fun number(index: Int): Double? = when (val value = row.getOrNull(index)) {
                    is StrictJsonCodec.JsonNumber -> value.asDoubleOrNull()
                    is String -> value.toDoubleOrNull()
                    else -> null
                }
                fun nonNegative(index: Int): Double? = number(index)?.takeIf { it.isFinite() && it >= 0 }
                val close = number(2)
                DailyBar(day, nonNegative(1), nonNegative(3), nonNegative(4), close, nonNegative(5))
            }
            return MarketBars(bars, mode)
        }
    }
}

internal fun checkAnalystCurrent(isCurrent: () -> Boolean) {
    if (!isCurrent() || Thread.currentThread().isInterrupted) throw InterruptedException("分析已取消")
}
