package org.vetalguru.offlinesync

/** The library's tables. They live in the app's database, so all names start with `os_`. */
internal object Schema {
    /** The columns of a version, in the order [readRecord] expects. */
    const val COLS = "space, kind, id, body, updated_at, device_id, deleted, base_at, base_by, parts"

    private const val VERSION_COLS = """
        space TEXT NOT NULL, kind TEXT NOT NULL, id TEXT NOT NULL, body TEXT NOT NULL,
        updated_at INTEGER NOT NULL, device_id TEXT NOT NULL, deleted INTEGER NOT NULL,
        base_at INTEGER NOT NULL, base_by TEXT NOT NULL, parts TEXT NOT NULL"""

    // Never edit an applied step: add a new one.
    private val STEPS = listOf(
        listOf(
            "CREATE TABLE os_spaces (id TEXT PRIMARY KEY, role TEXT NOT NULL UNIQUE)",
            // seq: the local number of the change; source: the remote it came from, or ''.
            """CREATE TABLE os_records ($VERSION_COLS, seq INTEGER NOT NULL, source TEXT NOT NULL,
                PRIMARY KEY (space, kind, id)) WITHOUT ROWID""",
            "CREATE INDEX os_records_seq ON os_records (seq)",
            "CREATE INDEX os_records_unit ON os_records (kind, id)",
            // Parts of linked records whose other parts have not come yet.
            """CREATE TABLE os_held ($VERSION_COLS,
                PRIMARY KEY (kind, id, space, updated_at, device_id)) WITHOUT ROWID""",
            """CREATE TABLE os_conflicts ($VERSION_COLS, found_at INTEGER NOT NULL,
                PRIMARY KEY (space, kind, id, updated_at, device_id)) WITHOUT ROWID""",
            "CREATE TABLE os_state (remote TEXT NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY (remote, key)) WITHOUT ROWID",
            // The files this device wrote to a folder.
            """CREATE TABLE os_files (remote TEXT NOT NULL, name TEXT NOT NULL, state TEXT NOT NULL, last INTEGER NOT NULL,
                size INTEGER NOT NULL, written_at INTEGER NOT NULL, PRIMARY KEY (remote, name)) WITHOUT ROWID""",
            // The files of others: read ('ok') or tried and found broken ('bad').
            """CREATE TABLE os_seen (remote TEXT NOT NULL, name TEXT NOT NULL, state TEXT NOT NULL,
                size INTEGER NOT NULL, at INTEGER NOT NULL, PRIMARY KEY (remote, name)) WITHOUT ROWID""",
            // How far each stream was read.
            """CREATE TABLE os_streams (remote TEXT NOT NULL, stream TEXT NOT NULL, cursor INTEGER NOT NULL,
                PRIMARY KEY (remote, stream)) WITHOUT ROWID""",
            // Photo files known to be in the folder ('there') or deleted from it ('gone').
            """CREATE TABLE os_blobs (remote TEXT NOT NULL, sha256 TEXT NOT NULL, state TEXT NOT NULL,
                PRIMARY KEY (remote, sha256)) WITHOUT ROWID""",
        ),
    )

    fun migrate(db: Db) = db.transaction {
        db.exec("CREATE TABLE IF NOT EXISTS os_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        val version = db.query("SELECT value FROM os_meta WHERE key = 'schema'") { it.text(0).toInt() }.firstOrNull() ?: 0
        check(version <= STEPS.size) { "the database is from a newer version of the app" }
        STEPS.drop(version).flatten().forEach { db.exec(it) }
        db.exec("INSERT OR REPLACE INTO os_meta (key, value) VALUES ('schema', ?)", STEPS.size.toString())
    }
}
