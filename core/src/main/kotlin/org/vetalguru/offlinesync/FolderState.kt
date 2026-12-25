package org.vetalguru.offlinesync

/** What this device remembers about one folder. */
internal class FolderState(private val store: RecordStore, private val remote: String) {
    private val db = store.db

    /** A file this device wrote. WRITING until the storage said yes; DELETING from just before it is deleted. */
    data class Own(val name: LogName, val state: State, val size: Long, val writtenAt: Long)
    enum class State { WRITING, DONE, SEEN, DELETING }

    /** The number up to which this device's changes are in the folder. */
    var sent by number("sent")

    /** The last number of the last file: the next one starts after it. */
    var filed by number("filed")

    /** 1 when the next file must be a snapshot. */
    var snapshotDue by number("snapshot_due")

    /** The storage's clock minus this device's (ms), as of the last file written. */
    var skew by number("skew")

    val stream: String get() = value("stream") ?: newStream()

    fun newStream(): String = db.transaction {
        db.exec("DELETE FROM os_files WHERE remote = ?", remote)
        // The photos may be gone together with the files: look again.
        db.exec("DELETE FROM os_blobs WHERE remote = ?", remote)
        sent = 0
        filed = 0
        store.randomHex(STREAM_CHARS).also { set("stream", it) }
    }

    fun own(): List<Own> = db.query("SELECT name, state, size, written_at FROM os_files WHERE remote = ?", remote) {
        Own(LogName.parse(it.text(0))!!, State.valueOf(it.text(1)), it.long(2), it.long(3))
    }

    fun setOwn(f: Own) = db.exec(
        "INSERT OR REPLACE INTO os_files (remote, name, state, last, size, written_at) VALUES (?, ?, ?, ?, ?, ?)",
        remote,
        f.name.toString(),
        f.state.name,
        f.name.last,
        f.size,
        f.writtenAt,
    )

    fun dropOwn(name: LogName) = db.exec("DELETE FROM os_files WHERE remote = ? AND name = ?", remote, name.toString())

    /** Files of others that were read, or tried and found broken with that size at that time. */
    data class Seen(val ok: Boolean, val size: Long, val at: Long)

    fun seen(): Map<String, Seen> = db.query("SELECT name, state, size, at FROM os_seen WHERE remote = ?", remote) {
        it.text(0) to Seen(it.text(1) == "ok", it.long(2), it.long(3))
    }.toMap()

    fun setSeen(name: String, s: Seen) = db.exec(
        "INSERT OR REPLACE INTO os_seen (remote, name, state, size, at) VALUES (?, ?, ?, ?, ?)",
        remote,
        name,
        if (s.ok) "ok" else "bad",
        s.size,
        s.at,
    )

    fun forgetSeen(names: Collection<String>) = db.transaction {
        names.forEach { db.exec("DELETE FROM os_seen WHERE remote = ? AND name = ?", remote, it) }
    }

    fun cursor(stream: String): Long =
        db.query("SELECT cursor FROM os_streams WHERE remote = ? AND stream = ?", remote, stream) { it.long(0) }.firstOrNull() ?: 0

    fun setCursor(stream: String, cursor: Long) =
        db.exec("INSERT OR REPLACE INTO os_streams (remote, stream, cursor) VALUES (?, ?, ?)", remote, stream, cursor)

    fun blobs(state: String): Set<String> =
        db.query("SELECT sha256 FROM os_blobs WHERE remote = ? AND state = ?", remote, state) { it.text(0) }.toSet()

    fun setBlob(sha256: String, state: String) =
        db.exec("INSERT OR REPLACE INTO os_blobs (remote, sha256, state) VALUES (?, ?, ?)", remote, sha256, state)

    /** Forgets everything about the folder; the records stay. */
    fun clear() = db.transaction {
        listOf("os_files", "os_seen", "os_streams", "os_blobs", "os_state").forEach { db.exec("DELETE FROM $it WHERE remote = ?", remote) }
    }

    private fun value(key: String) = db.query("SELECT value FROM os_state WHERE remote = ? AND key = ?", remote, key) {
        it.text(0)
    }.firstOrNull()
    private fun set(key: String, value: String) =
        db.exec("INSERT OR REPLACE INTO os_state (remote, key, value) VALUES (?, ?, ?)", remote, key, value)

    private fun number(key: String) = object : kotlin.properties.ReadWriteProperty<FolderState, Long> {
        override fun getValue(thisRef: FolderState, property: kotlin.reflect.KProperty<*>) = value(key)?.toLong() ?: 0
        override fun setValue(thisRef: FolderState, property: kotlin.reflect.KProperty<*>, value: Long) = set(key, value.toString())
    }

    companion object {
        const val STREAM_CHARS = 16
        const val RANDOM_CHARS = 8
    }
}
