package org.mobileagent.v2.kernel

import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet

/**
 * Small JDBC adapter used by JVM tests and host tooling. The kernel itself
 * only depends on the SqliteStore interface, so Android can provide its own
 * adapter without bringing JDBC into the device build.
 */
class JdbcSqliteStore private constructor(
    private val connection: Connection,
) : SqliteStore, AutoCloseable {
    override fun <T> transaction(block: SqliteTransaction.() -> T): T = synchronized(connection) {
        val previousAutoCommit = connection.autoCommit
        require(previousAutoCommit) { "nested JDBC transactions are not supported" }
        try {
            // SQLite's default deferred transaction can allow two writers to
            // race until lock promotion, which produces avoidable BUSY errors
            // and leaves the CAS caller without a deterministic write lock.
            // Acquire the write reservation before any read or mutation.
            connection.createStatement().use { statement ->
                statement.execute("BEGIN IMMEDIATE")
            }
            val result = JdbcTransaction(connection).block()
            connection.createStatement().use { statement ->
                statement.execute("COMMIT")
            }
            result
        } catch (error: Throwable) {
            runCatching {
                connection.createStatement().use { statement ->
                    statement.execute("ROLLBACK")
                }
            }
            throw error
        }
    }

    override fun close() = synchronized(connection) {
        connection.close()
    }

    companion object {
        fun open(path: String): JdbcSqliteStore {
            Class.forName("org.sqlite.JDBC")
            return JdbcSqliteStore(DriverManager.getConnection("jdbc:sqlite:$path"))
        }

        fun openUrl(url: String): JdbcSqliteStore {
            Class.forName("org.sqlite.JDBC")
            return JdbcSqliteStore(DriverManager.getConnection(url))
        }
    }

    private class JdbcTransaction(private val connection: Connection) : SqliteTransaction {
        override fun execute(sql: String, args: List<Any?>): Int = connection.prepareStatement(sql).use { statement ->
            bind(statement, args)
            statement.executeUpdate()
        }

        override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> = connection.prepareStatement(sql).use { statement ->
            bind(statement, args)
            statement.executeQuery().use { resultSet -> resultSet.toRows() }
        }

        private fun bind(statement: PreparedStatement, args: List<Any?>) {
            args.forEachIndexed { index, value ->
                statement.setObject(index + 1, value)
            }
        }

        private fun ResultSet.toRows(): List<Map<String, Any?>> {
            val metadata = metaData
            val rows = ArrayList<Map<String, Any?>>()
            while (next()) {
                val row = LinkedHashMap<String, Any?>(metadata.columnCount)
                for (column in 1..metadata.columnCount) {
                    row[metadata.getColumnLabel(column)] = getObject(column)
                }
                rows += row
            }
            return rows
        }
    }
}
