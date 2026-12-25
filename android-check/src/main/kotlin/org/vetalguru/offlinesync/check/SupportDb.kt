package org.vetalguru.offlinesync.check

import androidx.sqlite.db.SupportSQLiteDatabase
import org.vetalguru.offlinesync.Db

/**
 * The library's tables in a Room database: copy this class into the app and
 * give it `roomDatabase.openHelper.writableDatabase`. Room does not mind the
 * tables, and a change of the library and the app's own in one
 * `runInTransaction` are saved together.
 */
class SupportDb(private val db: SupportSQLiteDatabase) : Db {
    override fun exec(sql: String, vararg args: Any?) = db.execSQL(sql, args)

    override fun <T> query(sql: String, vararg args: Any?, read: (Db.Row) -> T): List<T> = db.query(sql, args).use { c ->
        val row = object : Db.Row {
            override fun long(i: Int): Long = c.getLong(i)
            override fun text(i: Int): String = c.getString(i)
        }
        buildList(c.count) { while (c.moveToNext()) add(read(row)) }
    }

    override fun <T> transaction(block: () -> T): T {
        db.beginTransaction()
        try {
            return block().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    /** The app closes its database itself. */
    override fun close() = Unit
}
