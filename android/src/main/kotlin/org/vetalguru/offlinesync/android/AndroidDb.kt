package org.vetalguru.offlinesync.android

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import org.vetalguru.offlinesync.Db

/** The phone's own SQLite. An app with Room: see `SupportDb` in android-check. */
class AndroidDb(private val db: SQLiteDatabase) : Db {
    override fun exec(sql: String, vararg args: Any?) = db.execSQL(sql, args)

    // Android binds only strings in a query; a comparison with a number
    // column turns them back into numbers.
    override fun <T> query(sql: String, vararg args: Any?, read: (Db.Row) -> T): List<T> =
        db.rawQuery(sql, args.map { it.toString() }.toTypedArray()).use { c ->
            val row = CursorRow(c)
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

    override fun close() = db.close()

    private class CursorRow(private val c: Cursor) : Db.Row {
        override fun long(i: Int): Long = c.getLong(i)
        override fun text(i: Int): String = c.getString(i)
    }

    companion object {
        fun open(context: Context, name: String): AndroidDb =
            AndroidDb(context.openOrCreateDatabase(name, Context.MODE_PRIVATE or Context.MODE_ENABLE_WRITE_AHEAD_LOGGING, null))
    }
}
