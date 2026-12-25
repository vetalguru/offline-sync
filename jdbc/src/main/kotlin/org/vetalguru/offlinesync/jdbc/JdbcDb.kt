package org.vetalguru.offlinesync.jdbc

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import org.vetalguru.offlinesync.Db

/** SQLite on a computer. One connection, one caller at a time. */
class JdbcDb private constructor(private val conn: Connection) : Db {
    private var inTransaction = false

    override fun exec(sql: String, vararg args: Any?) {
        synchronized(conn) { conn.prepareStatement(sql).use { it.bind(args).execute() } }
    }

    override fun <T> query(sql: String, vararg args: Any?, read: (Db.Row) -> T): List<T> = synchronized(conn) {
        conn.prepareStatement(sql).use { st ->
            st.bind(args).executeQuery().use { rs ->
                val row = JdbcRow(rs)
                buildList { while (rs.next()) add(read(row)) }
            }
        }
    }

    override fun <T> transaction(block: () -> T): T = synchronized(conn) {
        if (inTransaction) return block()
        inTransaction = true
        conn.autoCommit = false
        var done = false
        try {
            block().also { done = true }
        } finally {
            if (done) conn.commit() else conn.rollback()
            conn.autoCommit = true
            inTransaction = false
        }
    }

    override fun close() = conn.close()

    private fun PreparedStatement.bind(args: Array<out Any?>) = apply {
        args.forEachIndexed { i, a -> setObject(i + 1, a) }
    }

    private class JdbcRow(private val rs: ResultSet) : Db.Row {
        override fun long(i: Int): Long = rs.getLong(i + 1)
        override fun text(i: Int): String = rs.getString(i + 1)
    }

    companion object {
        fun open(file: File): JdbcDb {
            file.absoluteFile.parentFile.mkdirs()
            return open("jdbc:sqlite:${file.absolutePath}").also { it.exec("PRAGMA journal_mode = WAL") }
        }

        /** A database that is gone when it is closed. */
        fun inMemory(): JdbcDb = open("jdbc:sqlite::memory:")

        private fun open(url: String) = JdbcDb(DriverManager.getConnection(url))
    }
}
