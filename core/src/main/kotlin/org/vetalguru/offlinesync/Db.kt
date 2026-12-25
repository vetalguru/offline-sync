package org.vetalguru.offlinesync

import java.io.Closeable

/**
 * The little of SQLite the library needs, so that its tables (`os_…`) live in
 * the app's own database: Android's SQLite, Room's, or a computer's (jdbc).
 * Android 9 has SQLite 3.22: no upsert and no window functions here.
 */
interface Db : Closeable {
    /** Runs a statement; arguments are Long or String. */
    fun exec(sql: String, vararg args: Any?)

    fun <T> query(sql: String, vararg args: Any?, read: (Row) -> T): List<T>

    /** All of [block] or nothing. Inside another transaction it is a part of that one. */
    fun <T> transaction(block: () -> T): T

    interface Row {
        fun long(i: Int): Long
        fun text(i: Int): String
    }
}
