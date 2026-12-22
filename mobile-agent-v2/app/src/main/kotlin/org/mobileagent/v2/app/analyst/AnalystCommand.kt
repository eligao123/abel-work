package org.mobileagent.v2.app.analyst

import java.util.Locale

internal object AnalystCommand {
    const val NAME = "/analyst"
    const val USAGE = "用法：/analyst 或 /analyst sh510300 sz159915（最多 5 个沪深标的）"
    const val READ_ONLY = "仅作只读统计观察。无券商登录、无自动下单、无支付。"

    val defaultSymbols = listOf("sh510300", "sh510500", "sz159915", "sh588000", "sz159845")
    private val separator = Regex("[\\s,，、]+")
    private val symbolPattern = Regex("(sh|sz)[0-9]{6}")

    fun matches(text: String): Boolean {
        val goal = text.trimStart()
        return goal.startsWith(NAME, ignoreCase = true) &&
            (goal.length == NAME.length || goal[NAME.length].isWhitespace())
    }

    fun symbols(text: String): List<String>? {
        if (!matches(text) || text.length > 128) return null
        val args = text.trim().drop(NAME.length).trim()
        if (args.isEmpty()) return defaultSymbols
        val symbols = args.lowercase(Locale.ROOT).split(separator)
        if (symbols.size > 5 || symbols.any { !isSymbol(it) }) return null
        return symbols.distinct()
    }

    fun isSymbol(value: String): Boolean = symbolPattern.matches(value)
}
