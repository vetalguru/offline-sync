package org.vetalguru.offlinesync

import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** A change to a record that has a part in a space not open here; see docs/design.md, "Operations in two spaces". */
class UnseenPartException(val key: Key) : IllegalStateException("${key.kind} ${key.id} has a part in a space that is not open here")

/** A change made on some device that lost to one that had not seen it. */
data class Conflict(val lost: Record, val foundAt: Long)

/**
 * The records on this device. Every change is written at once, with no
 * network; [FolderSync] and [ServerSync] exchange what others have not seen.
 *
 * @param linked kinds whose records with one id in several spaces are one operation: they change and win together.
 * @param projection the app's own tables, kept in the same transactions.
 */
class RecordStore(
    internal val db: Db,
    private val linked: Set<String> = emptySet(),
    private val projection: Projection = Projection.None,
    internal val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    /**
     * Called after a change is in the database, on the thread that made it,
     * with the records to read again. Two threads may call it at once.
     */
    @Volatile
    var onChange: ((Set<Key>) -> Unit)? = null

    // Of the transaction that runs now; only one runs at a time.
    private var changed: MutableSet<Key>? = null

    init {
        Schema.migrate(db)
        db.transaction { if (meta(DEVICE) == null) setMeta(DEVICE, newId()) }
    }

    val deviceId: String get() = meta(DEVICE)!!

    /** Several changes as one: all or none, and one call of [onChange] after them. */
    fun <T> together(block: () -> T): T {
        var tell: Set<Key> = emptySet()
        val result = db.transaction {
            if (changed != null) return@transaction block()
            val keys = LinkedHashSet<Key>().also { changed = it }
            try {
                block().also { tell = keys }
            } finally {
                changed = null
            }
        }
        if (tell.isNotEmpty()) onChange?.invoke(tell)
        return result
    }

    // --- Spaces ----------------------------------------------------------

    fun spaces(): List<Space> = db.query("SELECT id, role FROM os_spaces ORDER BY role") { Space(it.text(0), it.text(1)) }

    fun space(role: String): Space? = spaces().find { it.role == role }

    /** Opens a new space, or one with a known [id]. */
    fun openSpace(role: String, id: String = newId()): Space = db.transaction {
        check(space(role) == null) { "the space $role is open already" }
        db.exec("INSERT INTO os_spaces (id, role) VALUES (?, ?)", id, role)
        Space(id, role)
    }

    /**
     * Gives the space of [role] the id [to] of a space that exists elsewhere,
     * before this device joins it. The records keep their stamps, so the ones
     * both have meet as one. [edit] changes bodies that name the old id, and
     * [editId] record ids that are made from it.
     */
    fun moveSpace(role: String, to: String, editId: (String) -> String = { it }, edit: (JsonObject) -> JsonObject = { it }) =
        change { out ->
            val from = checkNotNull(space(role)) { "the space $role is not open" }.id
            if (from == to) return@change
            check(spaces().none { it.id == to }) { "the space $to is open already" }
            db.exec("UPDATE os_spaces SET id = ? WHERE id = ?", to, from)
            db.exec("DELETE FROM os_held")
            db.exec("DELETE FROM os_conflicts WHERE space = ?", from)
            val ids = { s: String -> if (s == from) to else s }
            for (r in all(deleted = null)) {
                val moved = r.copy(space = ids(r.space), id = editId(r.id), body = edit(r.body), parts = r.parts.map(ids).sorted())
                if (moved == r) continue
                delete(r.key, out)
                write(moved, "", out)
            }
        }

    // --- Reading ---------------------------------------------------------

    fun get(key: Key): Record? = select("space = ? AND kind = ? AND id = ?", key.space, key.kind, key.id).firstOrNull()

    /** The records, by kind and id. [deleted] null means both. */
    fun all(space: String? = null, kind: String? = null, deleted: Boolean? = false): List<Record> {
        val where = listOfNotNull(
            space?.let { "space = ?" to it },
            kind?.let { "kind = ?" to it },
        )
        val live = deleted?.let { " AND deleted = " + (if (it) 1 else 0) }.orEmpty()
        val cond = where.joinToString(" AND ") { it.first }.ifEmpty { "1 = 1" }
        return select("$cond$live ORDER BY kind, id, space", *where.map { it.second }.toTypedArray())
    }

    /** Linked parts that wait for their other parts. Usually 0; a number that stays means a device did not finish a sync. */
    val waiting: Int get() = db.query("SELECT count(*) FROM os_held") { it.long(0).toInt() }.single()

    /** Changes that lost to others made at the same time, newest first. */
    fun conflicts(): List<Conflict> =
        db.query("SELECT ${Schema.COLS}, found_at FROM os_conflicts ORDER BY found_at DESC, updated_at DESC") {
            Conflict(record(it), it.long(COL_NEXT))
        }

    fun dismiss(c: Conflict) = c.lost.run {
        db.exec(
            "DELETE FROM os_conflicts WHERE space = ? AND kind = ? AND id = ? AND updated_at = ? AND device_id = ?",
            space,
            kind,
            id,
            stamp.at,
            stamp.by,
        )
    }

    // --- Changes made here -----------------------------------------------

    /**
     * Saves records as one change: all or none, with one stamp. For a linked
     * kind give all parts of an operation; a part it had before and has no
     * more is deleted.
     */
    fun save(drafts: List<Draft>): List<Record> = change { out ->
        val open = spaces().map { it.id }.toSet()
        for (d in drafts) check(d.space in open) { "the space ${d.space} is not open" }
        check(drafts.map { it.key }.toSet().size == drafts.size) { "a record is given twice" }
        val units = drafts.groupBy { unitOf(it.key) }.map { (key, given) ->
            val here = if (key.space.isEmpty()) unit(key.kind, key.id) else listOfNotNull(get(key))
            here.find { r -> !r.deleted && r.parts.any { it !in open } }?.let { throw UnseenPartException(it.key) }
            val gone = here.filter { r -> !r.deleted && given.none { it.space == r.space } }
            (given + gone.map { Draft(it.space, it.kind, it.id, it.body, deleted = true) }) to here.maxOfOrNull { it.stamp }
        }
        // Never earlier than what it replaces, even if the clock went back.
        val time = maxOf(now(), MIN_TIME, units.maxOfOrNull { (_, base) -> (base?.at ?: 0) + 1 } ?: 0)
        val stamp = Stamp(time, deviceId)
        units.flatMap { (parts, base) ->
            val spaces = if (parts.size > 1) parts.map { it.space }.sorted() else emptyList()
            parts.map { Record(it.space, it.kind, it.id, canonical(it.body), stamp, it.deleted, base, spaces) }
        }.onEach {
            write(it, "", out)
            db.exec("DELETE FROM os_held WHERE kind = ? AND id = ? AND updated_at < ?", it.kind, it.id, time)
        }
    }

    fun save(draft: Draft): Record = save(listOf(draft)).single { it.space == draft.space }

    /**
     * Records every new installation starts with. Their ids are fixed and
     * their stamp is the oldest possible, so those of two devices turn out to
     * be the same, and any change ever made to them wins. A record that is
     * here already stays.
     */
    fun seed(drafts: List<Draft>, by: String = "starter") = change { out ->
        for (d in drafts) {
            if (get(d.key) == null) write(Record(d.space, d.kind, d.id, canonical(d.body), Stamp(MIN_TIME, by)), "", out)
        }
    }

    /**
     * Takes in records that have their stamps: a copy from a file, or an
     * app's own table on the first start with this library. Of two versions
     * the later stays. Returns how many records it changed.
     */
    fun load(records: List<Record>): Int = change { out ->
        val open = spaces().map { it.id }.toSet()
        for (r in records) check(r.space in open) { "the space ${r.space} is not open" }
        val loaded = aligned(records.map { it.copy(body = canonical(it.body)) })
        take(loaded, "", out)
        // A part that was given up before the last change of its operation. It
        // shows nothing, but a server or another device may not know of it yet.
        for (r in loaded) if (r.deleted && get(r.key) == null) write(r, "", out)
        out.put.size
    }

    // --- For the sync ----------------------------------------------------

    /** Takes in versions that came from [source]. Spaces that are not open are skipped. */
    internal fun merge(records: List<Record>, source: String): Int = change { out ->
        val open = spaces().map { it.id }.toSet()
        take(records.filter { it.space in open }, source, out)
        out.put.size
    }

    /**
     * Takes in the answer of a server, which has decided already: each record
     * by itself, linked ones too, and on equal stamps the server's text.
     * [dropped] are pushed versions that the server refused and has none of.
     */
    internal fun mergeDecided(records: List<Record>, dropped: List<Record>, source: String): Int = change { out ->
        for (r in records) {
            val here = get(r.key)
            when {
                here == null || here.stamp < r.stamp -> write(r.copy(parts = here?.parts.orEmpty()), source, out)
                here.stamp == r.stamp && (here.body != r.body || here.deleted != r.deleted) -> write(
                    r.copy(parts = here.parts),
                    source,
                    out,
                )
                here.stamp == r.stamp -> setSource(r.key, source)
            }
        }
        for (d in dropped) if (get(d.key)?.stamp == d.stamp) delete(d.key, out)
        if (linked.isNotEmpty() && records.any { it.kind in linked }) setMeta(MIXED, "1")
        out.put.size
    }

    /** Changes a remote has not seen; [upTo] is what it has seen after them. */
    internal class Batch(val records: List<Record>, val upTo: Long, val more: Boolean)

    /**
     * What came after [sent] and not from [remote], oldest first, at most
     * [limit]. With [whole], linked records come with all their open parts.
     */
    internal fun pending(remote: String, sent: Long, limit: Int, space: String? = null, whole: Boolean = false): Batch = db.transaction {
        val rows = db.query(
            "SELECT ${Schema.COLS}, seq FROM os_records WHERE seq > ? AND source <> ? AND space LIKE ? ORDER BY seq LIMIT ${limit + 1}",
            sent,
            remote,
            space ?: "%",
        ) { record(it) to it.long(COL_NEXT) }
        val more = rows.size > limit
        val taken = rows.take(limit)
        val records = taken.map { it.first }
        Batch(
            records = if (whole) records.flatMap(::wholeUnit).distinctBy { it.key } else records.map(::withParts),
            upTo = if (more) taken.last().second else lastSeq(),
            more = more,
        )
    }

    /** How many changes came after [sent] and not from [remote]. */
    internal fun unsent(remote: String, sent: Long, space: String? = null): Int = db.query(
        "SELECT count(*) FROM os_records WHERE seq > ? AND source <> ? AND space LIKE ?",
        sent,
        remote,
        space ?: "%",
    ) { it.long(0).toInt() }.single()

    /** Everything known of a space, with the number it reaches. */
    internal fun snapshot(space: String): Batch =
        db.transaction { Batch(all(space, deleted = null).map(::withParts), lastSeq(), more = false) }

    /**
     * A server decides the parts of an operation one by one and may leave
     * them with different stamps. In a folder one operation has one stamp:
     * the parts take the latest.
     */
    internal fun alignLinked() {
        if (meta(MIXED) == null) return
        change { out ->
            for (kind in linked) {
                val before = all(kind = kind, deleted = null)
                val here = before.associateBy { it.key }
                aligned(before).filter { it != here[it.key] }.forEach { write(it, "", out) }
            }
            db.exec("DELETE FROM os_meta WHERE key = ?", MIXED)
        }
    }

    /** Gives records stamped after [limit] the current time: a server refuses them, and with them the whole push. */
    internal fun capFuture(limit: Long): Int = change { out ->
        select("updated_at > ?", limit).forEach { write(it.copy(stamp = Stamp(now(), deviceId), base = null), "", out) }
        out.put.size
    }

    /** This database turned out to be a copy of another device's. */
    internal fun renewDevice() = setMeta(DEVICE, newId())

    /** A random name for a file, from a new random id. */
    internal fun randomHex(chars: Int) = newId().toByteArray().sha256().take(chars)

    // --- Merging ---------------------------------------------------------

    /** What a transaction changed, for the projection. */
    private class Changes {
        val put = LinkedHashMap<Key, Record>()
        val removed = LinkedHashSet<Key>()
    }

    private fun take(records: List<Record>, source: String, out: Changes) {
        val (parts, single) = records.partition { it.kind in linked }
        for (r in single) takeOne(r, source, out)
        for ((unit, rs) in parts.groupBy { it.kind to it.id }) takeUnit(unit.first, unit.second, rs, source, out)
    }

    private fun takeOne(r: Record, source: String, out: Changes) {
        val here = get(r.key)
        val order = if (here == null) 1 else r.compareTo(here)
        when {
            order > 0 -> {
                here?.let { lost(it, r) }
                write(r, source, out)
            }
            order < 0 -> lost(r, here!!)
            else -> setSource(r.key, source)
        }
    }

    /**
     * Decides an operation from all versions known: the newest complete one
     * is shown; newer ones wait for their other parts; older ones go.
     */
    private fun takeUnit(kind: String, id: String, incoming: List<Record>, source: String, out: Changes) {
        val open = spaces().map { it.id }.toSet()
        val here = unit(kind, id).associateBy { it.space }
        val versions = (here.values + held(kind, id) + incoming)
            .groupBy { it.space to it.stamp }
            .map { (_, same) -> same.max().copy(parts = same.flatMap { it.parts }.distinct().sorted()) }
            .groupBy { it.stamp }
            .toSortedMap(reverseOrder())
            .values.toList()

        fun isHere(r: Record) = here[r.space]?.compareTo(r) == 0
        val winner = versions.indexOfFirst { v ->
            v.any(::isHere) || v.flatMap { it.parts }.all { part -> part !in open || v.any { it.space == part } }
        }
        val waiting = if (winner < 0) versions else versions.take(winner)
        db.exec("DELETE FROM os_held WHERE kind = ? AND id = ?", kind, id)
        waiting.flatten().forEach { insert("os_held", it, "", "") }
        if (winner < 0) return

        val won = versions[winner]
        val parts = won.flatMap { it.parts }.toSet()
        versions.drop(winner + 1).flatten().forEach { lost(it, won.first()) }
        for (r in won) {
            when {
                !isHere(r) -> write(r, source, out)
                here[r.space]!!.parts != r.parts -> db.exec(
                    "UPDATE os_records SET parts = ? WHERE space = ? AND kind = ? AND id = ?",
                    r.parts.joinToString(" "),
                    r.space,
                    kind,
                    id,
                )
            }
            if (incoming.any { it.space == r.space && it.compareTo(r) == 0 }) setSource(r.key, source)
        }
        // Parts the winner did not write are deleted, so that people who see
        // only that space agree. Every device makes the same version of it.
        val written = parts + won.map { it.space }
        for (old in versions.drop(winner + 1).flatten().groupBy { it.space }.values.map { it.max() }) {
            val shown = here[old.space]?.deleted == false
            if (old.space in written || (old.deleted && !shown)) continue
            write(old.copy(stamp = won.first().stamp, deleted = true, base = old.stamp, parts = (written + old.space).sorted()), "", out)
        }
    }

    /** Keeps [loser] when the author of [winner] had not seen it. */
    private fun lost(loser: Record, winner: Record) {
        val base = winner.base ?: return
        if (loser.deleted || loser.stamp <= base || loser.stamp >= winner.stamp) return
        insert("os_conflicts", loser, ", found_at", ", ${now()}")
        db.exec(
            """DELETE FROM os_conflicts WHERE found_at < (SELECT found_at FROM os_conflicts
                ORDER BY found_at DESC LIMIT 1 OFFSET $MAX_CONFLICTS)""",
        )
    }

    /** Live parts of one operation get the latest stamp among them. */
    private fun aligned(records: List<Record>): List<Record> = records.groupBy { unitOf(it.key) }.values.flatMap { rs ->
        val live = rs.filter { !it.deleted }
        if (live.map { it.space }.toSet().size < 2) return@flatMap rs
        val stamp = live.maxOf { it.stamp }
        val parts = live.map { it.space }.distinct().sorted()
        rs.map { if (it.deleted) it else it.copy(stamp = stamp, parts = (it.parts + parts).distinct().sorted()) }
    }

    /** What changes as one: a record, or all parts of a linked one, whatever their space. */
    private fun unitOf(key: Key) = if (key.kind in linked) key.copy(space = "") else key

    private fun unit(kind: String, id: String) = select("kind = ? AND id = ?", kind, id)

    private fun held(kind: String, id: String) =
        db.query("SELECT ${Schema.COLS} FROM os_held WHERE kind = ? AND id = ?", kind, id) { record(it) }

    /** Names the other open parts too, where the version came without them (from a server or an old table). */
    private fun withParts(r: Record): Record {
        if (r.kind !in linked) return r
        val same = unit(r.kind, r.id).filter { it.stamp == r.stamp }.map { it.space }
        val parts = (r.parts + same).distinct().sorted()
        return if (parts.size > 1) r.copy(parts = parts) else r
    }

    private fun wholeUnit(r: Record): List<Record> =
        if (r.kind !in linked) listOf(r) else unit(r.kind, r.id).filter { it.stamp == r.stamp || it.key == r.key }

    // --- Database --------------------------------------------------------

    private fun <T> change(block: (Changes) -> T): T = together {
        val out = Changes()
        block(out).also {
            if (out.removed.isNotEmpty()) projection.remove(out.removed.toList())
            if (out.put.isNotEmpty()) projection.put(out.put.values.toList())
            changed!! += out.removed + out.put.keys
        }
    }

    private fun write(r: Record, source: String, out: Changes) {
        val seq = lastSeq() + 1
        setMeta(SEQ, seq.toString())
        insert("os_records", r, ", seq, source", ", $seq, ?", source)
        out.put[r.key] = r
    }

    private fun delete(key: Key, out: Changes) {
        db.exec("DELETE FROM os_records WHERE space = ? AND kind = ? AND id = ?", key.space, key.kind, key.id)
        out.put.remove(key)
        out.removed += key
    }

    private fun insert(table: String, r: Record, cols: String, values: String, vararg more: Any) = db.exec(
        "INSERT OR REPLACE INTO $table (${Schema.COLS}$cols) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?$values)",
        r.space,
        r.kind,
        r.id,
        r.body.toString(),
        r.stamp.at,
        r.stamp.by,
        if (r.deleted) 1L else 0L,
        r.base?.at ?: 0L,
        r.base?.by.orEmpty(),
        r.parts.joinToString(" "),
        *more,
    )

    /** The remote has this very version: no need to send it there. */
    private fun setSource(key: Key, source: String) {
        if (source.isEmpty()) return
        db.exec(
            "UPDATE os_records SET source = ? WHERE space = ? AND kind = ? AND id = ? AND source = ''",
            source,
            key.space,
            key.kind,
            key.id,
        )
    }

    private fun select(where: String, vararg args: Any): List<Record> =
        db.query("SELECT ${Schema.COLS} FROM os_records WHERE $where", *args) { record(it) }

    private fun record(r: Db.Row) = Record(
        space = r.text(COL_SPACE),
        kind = r.text(COL_KIND),
        id = r.text(COL_ID),
        body = Json.parseToJsonElement(r.text(COL_BODY)) as JsonObject,
        stamp = Stamp(r.long(COL_AT), r.text(COL_BY)),
        deleted = r.long(COL_DELETED) != 0L,
        base = r.text(COL_BASE_BY).takeIf { it.isNotEmpty() }?.let { Stamp(r.long(COL_BASE_AT), it) },
        parts = r.text(COL_PARTS).split(' ').filter { it.isNotEmpty() },
    )

    private fun lastSeq(): Long = meta(SEQ)?.toLong() ?: 0

    private fun meta(key: String): String? = db.query("SELECT value FROM os_meta WHERE key = ?", key) { it.text(0) }.firstOrNull()
    private fun setMeta(key: String, value: String) = db.exec("INSERT OR REPLACE INTO os_meta (key, value) VALUES (?, ?)", key, value)

    companion object {
        /** 2000-01-01: no change is older, and starting records have this very time. */
        const val MIN_TIME = 946_684_800_000L

        private const val DEVICE = "device_id"
        private const val SEQ = "seq"
        private const val MIXED = "mixed"
        private const val MAX_CONFLICTS = 500

        private const val COL_SPACE = 0
        private const val COL_KIND = 1
        private const val COL_ID = 2
        private const val COL_BODY = 3
        private const val COL_AT = 4
        private const val COL_BY = 5
        private const val COL_DELETED = 6
        private const val COL_BASE_AT = 7
        private const val COL_BASE_BY = 8
        private const val COL_PARTS = 9
        private const val COL_NEXT = 10

        /** The body as every device writes it, so that equal bodies are equal texts. */
        private fun canonical(body: JsonObject) = Json.parseToJsonElement(body.toString()) as JsonObject
    }
}
