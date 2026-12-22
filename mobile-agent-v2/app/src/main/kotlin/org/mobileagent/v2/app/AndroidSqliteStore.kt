package org.mobileagent.v2.app

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteProgram
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction

/** Android SQLite adapter for the kernel's database boundary. */
class AndroidSqliteStore(
    context: Context,
    name: String = "v2-kernel.db",
) : SqliteStore, AutoCloseable {
    private val helper = KernelDatabaseHelper(context.applicationContext, name).apply {
        setWriteAheadLoggingEnabled(true)
    }
    private val database: SQLiteDatabase = helper.writableDatabase

    init {
        check(database.isWriteAheadLoggingEnabled) { "kernel SQLite requires WAL" }
    }

    override fun <T> transaction(block: SqliteTransaction.() -> T): T {
        synchronized(database) {
            check(!database.inTransaction()) { "nested SQLite transactions are not supported" }
            beginTransactionImmediate()
            return try {
                val result = AndroidTransaction(database).block()
                database.setTransactionSuccessful()
                result
            } finally {
                database.endTransaction()
            }
        }
    }

    private fun beginTransactionImmediate() {
        // SQLiteDatabase does not expose BEGIN IMMEDIATE as a public method.
        // A non-exclusive transaction is Android's WAL-backed equivalent and
        // acquires the writer reservation before the kernel reads its CAS row.
        database.beginTransactionNonExclusive()
    }

    override fun close() {
        synchronized(database) {
            check(!database.inTransaction()) { "cannot close SQLite during a transaction" }
            helper.close()
        }
    }

    private class KernelDatabaseHelper(
        context: Context,
        name: String,
    ) : SQLiteOpenHelper(context, name, null, 1) {
        override fun onCreate(db: SQLiteDatabase) = Unit

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    private class AndroidTransaction(
        private val database: SQLiteDatabase,
    ) : SqliteTransaction {
        override fun execute(sql: String, args: List<Any?>): Int =
            database.compileStatement(sql).use { statement ->
                statement.bind(args)
                when (sql.trimStart().takeWhile { it.isLetter() }.uppercase()) {
                    "INSERT", "UPDATE", "DELETE", "REPLACE" -> statement.executeUpdateDelete()
                    else -> {
                        statement.execute()
                        0
                    }
                }
            }

        override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> =
            database.rawQueryWithFactory(
                { _, driver, editTable, query ->
                    query.bind(args)
                    SQLiteCursor(driver, editTable, query)
                },
                sql,
                emptyArray<String>(),
                "",
            ).use { cursor -> cursor.toRows() }

        private fun SQLiteProgram.bind(args: List<Any?>) {
            args.forEachIndexed { index, value ->
                val position = index + 1
                when (value) {
                    null -> bindNull(position)
                    is ByteArray -> bindBlob(position, value)
                    is Float -> bindDouble(position, value.toDouble())
                    is Double -> bindDouble(position, value)
                    is Number -> bindLong(position, value.toLong())
                    is Boolean -> bindLong(position, if (value) 1L else 0L)
                    is String -> bindString(position, value)
                    else -> error("unsupported SQLite bind type: ${value::class.simpleName}")
                }
            }
        }

        private fun Cursor.toRows(): List<Map<String, Any?>> {
            val rows = ArrayList<Map<String, Any?>>(count)
            while (moveToNext()) {
                val row = LinkedHashMap<String, Any?>(columnCount)
                for (index in 0 until columnCount) {
                    row[getColumnName(index)] = when (getType(index)) {
                        Cursor.FIELD_TYPE_NULL -> null
                        Cursor.FIELD_TYPE_INTEGER -> getLong(index)
                        Cursor.FIELD_TYPE_FLOAT -> getDouble(index)
                        Cursor.FIELD_TYPE_BLOB -> getBlob(index)
                        else -> getString(index)
                    }
                }
                rows += row
            }
            return rows
        }
    }
}
