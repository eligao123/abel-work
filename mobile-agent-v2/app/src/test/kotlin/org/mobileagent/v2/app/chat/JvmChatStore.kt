package org.mobileagent.v2.app.chat

import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import java.nio.file.Files
import java.nio.file.Path

/** Test store for the chat SQL contract using JVM file I/O. */
internal class JvmChatStore(private val path: Path) : SqliteStore {
    private val json = StrictJsonCodec()
    private val tables = linkedMapOf<String, MutableList<Map<String, Any?>>>()

    init {
        if (Files.exists(path)) {
            for ((table, raw) in json.parseObject(Files.readAllBytes(path).toString(Charsets.UTF_8))) {
                tables[table] = (raw as List<*>).map { row ->
                    (row as Map<*, *>).entries.associate { (key, value) ->
                        key as String to if (value is StrictJsonCodec.JsonNumber) value.asLongOrNull() else value
                    }
                }.toMutableList()
            }
        }
    }

    override fun <T> transaction(block: SqliteTransaction.() -> T): T = synchronized(this) {
        var changed = false
        val transaction = object : SqliteTransaction {
            override fun execute(sql: String, args: List<Any?>): Int {
                if (sql.startsWith("CREATE ") || sql.startsWith("UPDATE chat_sessions")) return 0
                if (sql.startsWith("DELETE FROM soul_versions")) {
                    val versions = tables.getValue("soul_versions")
                    val count = (versions.size - 10).coerceAtLeast(0)
                    versions.subList(0, count).clear()
                    changed = changed || count > 0
                    return count
                }
                val table = sql.substringAfter("INTO ").takeWhile { !it.isWhitespace() && it != '(' }
                check(table in setOf("chat_sessions", "chat_messages", "voice_call_records", "soul_versions")) { sql }
                val columns = sql.substringAfter('(').substringBefore(')').split(',').map(String::trim)
                check(columns.size == args.size)
                val row = columns.zip(args).toMap()
                val rows = tables.getOrPut(table) { mutableListOf() }
                if (table == "soul_versions") {
                    val previous = (rows.lastOrNull()?.get("version") as? Number)?.toLong() ?: 0L
                    rows += row + ("version" to (previous + 1))
                    changed = true
                    return 1
                }
                val primary = columns.first()
                if (rows.any { it[primary] == row[primary] }) {
                    check("OR IGNORE" in sql)
                    return 0
                }
                rows += if (table == "chat_sessions") row + ("pinned" to 0L) else row
                changed = true
                return 1
            }

            override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> {
                val table = sql.substringAfter("FROM ").substringBefore(' ').substringBefore('\n')
                if (table == "soul_versions") {
                    val versions = tables[table].orEmpty().asReversed()
                    return when {
                        "WHERE version = ?" in sql -> versions.filter { it["version"] == args.single() }
                        "LIMIT 1" in sql -> versions.take(1)
                        else -> versions
                    }
                }
                val rows = tables[table].orEmpty().filter { it["session_id"] == args.firstOrNull() }
                return when (table) {
                    "chat_sessions" -> rows
                    "voice_call_records" -> rows.map { row ->
                        val summary = tables["chat_messages"].orEmpty().firstOrNull {
                            it["message_id"] == row["call_id"] && it["session_id"] == row["session_id"] &&
                                it["kind"] == "VOICE_CALL_SUMMARY"
                        }
                        row + ("summary_card_json" to summary?.get("card_json"))
                    }
                    "chat_messages" -> if ("DESC" in sql) {
                        rows.asReversed()
                            .sortedByDescending { (it["created_at_ms"] as Number).toLong() }
                            .drop((args.getOrNull(2) as? Int) ?: 0)
                            .take((args.getOrNull(1) as? Int) ?: 500)
                    } else rows
                    else -> error("Unexpected query: $sql")
                }
            }
        }
        val result = transaction.block()
        if (changed) Files.write(path, StrictJsonCodec.encode(tables).toByteArray(Charsets.UTF_8))
        result
    }
}
