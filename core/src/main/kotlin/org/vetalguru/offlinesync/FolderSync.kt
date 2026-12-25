package org.vetalguru.offlinesync

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** There is no space in the folder: a wrong path, a share that is not mounted, or a folder somebody emptied. Nothing was changed. */
class SpaceMissingException(space: String) : IllegalStateException("the space $space is not in the folder")

/**
 * Exchanges the records of one space through a folder on a [Storage]. The
 * format and the reasons are in docs/design.md. Blocks: call [sync] off the
 * screen's thread, whenever there is a network and something may be new.
 */
class FolderSync(
    private val storage: Storage,
    private val store: RecordStore,
    private val space: String,
    secret: SpaceSecret,
    private val blobs: Blobs? = null,
    private val limits: Limits = Limits(),
) {
    /** When to write snapshots, and how long to wait for a slow storage. The defaults suit both a phone and a NAS. */
    data class Limits(
        /** This many change files of a device become a snapshot. */
        val changeFiles: Int = 32,
        /** More changes than this at once are written as a snapshot. */
        val changesInFile: Int = 1000,
        /** An own file that the listing misses is lost after this time. */
        val listingDelayMs: Long = 600_000,
        /** A broken file is read again after this time, or as soon as its size changes. */
        val retryBrokenMs: Long = 3_600_000,
        /** A photo stays this long after its record was deleted. */
        val keepDeletedBlobsMs: Long = 30L * 24 * 3_600_000,
    )

    /**
     * What a sync did.
     *
     * @property broken files that do not open: half written, or damaged. Not a problem unless the same name stays for days.
     * @property waiting parts of linked records whose other parts have not come.
     * @property blobsMissing photos that are neither here nor in the folder yet.
     * @property clockSkewMs the storage's clock minus this device's. Over a few minutes the person should set the clock.
     */
    data class Report(
        val received: Int,
        val sent: Int,
        val broken: List<String>,
        val waiting: Int,
        val blobsReceived: Int = 0,
        val blobsSent: Int = 0,
        val blobsMissing: Int = 0,
        val clockSkewMs: Long = 0,
    )

    private val key = SpaceKey(secret, space)
    private val remote = "folder:$space"
    private val state = FolderState(store, remote)
    private val lock = ReentrantLock()

    /** One exchange. Steps that were done stay done when it fails; the next call goes on from there. */
    fun sync(): Report = lock.withLock {
        SpaceFolder.check(storage, space, key)
        store.alignLinked()
        val listing = list()
        checkOwn(listing)
        val broken = mutableListOf<String>()
        val received = pull(listing, broken)
        val sent = push()
        val report = Report(received, sent, broken, store.waiting, clockSkewMs = state.skew)
        blobs?.let { exchange(it, report) } ?: report
    }

    /** Changes that are not in the folder yet. */
    val pending: Boolean get() = store.pending(remote, state.sent, 1, space).records.isNotEmpty()

    /** Forgets this folder. The records stay on the device, and the folder stays as it is. */
    fun forget() = lock.withLock { state.clear() }

    private fun list(): Map<LogName, Storage.Entry> =
        storage.list("$space/$LOG").filter { !it.folder }.mapNotNull { e -> LogName.parse(e.name)?.let { it to e } }.toMap()

    // --- The own files ----------------------------------------------------

    /** Compares the own files with what this device remembers, and puts right what does not agree. */
    private fun checkOwn(listing: Map<LogName, Storage.Entry>) {
        val stream = state.stream
        val listed = listing.filterKeys { it.stream == stream }
        val own = state.own()
        if (listed.keys.any { l -> own.none { it.name == l } }) {
            // Somebody else writes as this device: the database was copied or brought back from an old state.
            store.renewDevice()
            restart()
            return
        }
        var lost = false
        for (f in own) lost = checkFile(f, listed[f.name]) || lost
        if (lost) restart() else tidy()
    }

    /** Returns true when the file was in the folder and is gone. */
    private fun checkFile(f: FolderState.Own, there: Storage.Entry?): Boolean {
        val old = store.now() - f.writtenAt !in 0..limits.listingDelayMs
        when {
            there == null && f.state == FolderState.State.DELETING -> state.dropOwn(f.name)
            there == null && f.state == FolderState.State.WRITING -> if (old) state.dropOwn(f.name)
            there == null -> return old
            f.state == FolderState.State.DELETING -> remove(f)
            there.size != f.size -> {
                // Half a file. If its changes counted as sent, a snapshot makes up for it.
                if (f.state != FolderState.State.WRITING) state.snapshotDue = 1
                remove(f)
            }
            f.state != FolderState.State.SEEN -> confirm(f, there)
        }
        return false
    }

    /** The file is in the listing, whole. That may be news: the answer to the upload can have been lost. */
    private fun confirm(f: FolderState.Own, there: Storage.Entry) = store.db.transaction {
        state.setOwn(f.copy(state = FolderState.State.SEEN))
        state.sent = maxOf(state.sent, f.name.last)
        state.filed = maxOf(state.filed, f.name.last)
        there.modified?.let { state.skew = it - f.writtenAt }
    }

    /** Deletes the own files that a snapshot in the folder covers. */
    private fun tidy() {
        val own = state.own()
        val snapshot = own.filter { it.name.isSnapshot && it.state == FolderState.State.SEEN }.maxByOrNull { it.name.last } ?: return
        own.filter {
            it.state == FolderState.State.SEEN && it.name != snapshot.name && it.name.last <= snapshot.name.last
        }.forEach(::remove)
    }

    private fun remove(f: FolderState.Own) {
        state.setOwn(f.copy(state = FolderState.State.DELETING))
        storage.delete(path(f.name))
        state.dropOwn(f.name)
    }

    private fun restart() = store.db.transaction {
        state.newStream()
        state.snapshotDue = 1
    }

    // --- Reading ----------------------------------------------------------

    private fun pull(listing: Map<LogName, Storage.Entry>, broken: MutableList<String>): Int {
        val seen = state.seen()
        val names = listing.keys.map { it.toString() }.toSet()
        state.forgetSeen(seen.keys - names)
        val mine = state.stream
        var received = 0
        for ((stream, files) in listing.keys.filter { it.stream != mine }.groupBy { it.stream }) {
            val reader = StreamReader(stream, listing, seen, broken)
            received += reader.snapshot(files) + reader.changes(files)
        }
        return received
    }

    private inner class StreamReader(
        private val stream: String,
        private val listing: Map<LogName, Storage.Entry>,
        private val seen: Map<String, FolderState.Seen>,
        private val broken: MutableList<String>,
    ) {
        private var cursor = state.cursor(stream)

        /** Reads the newest good snapshot when the change files do not reach it. */
        fun snapshot(files: List<LogName>): Int {
            val changes = files.filter { !it.isSnapshot }.sortedBy { it.first }
            val reach = changes.fold(cursor) { c, f -> if (f.first!! <= c + 1) maxOf(c, f.last) else c }
            for (s in files.filter { it.isSnapshot && it.last > reach }.sortedByDescending { it.last }) read(s)?.let { return it }
            return 0
        }

        /** Reads every change file not read before, whatever its numbers. */
        fun changes(files: List<LogName>): Int =
            files.filter { !it.isSnapshot && seen[it.toString()]?.ok != true }.sortedBy { it.first }.sumOf { read(it) ?: 0 }

        /** Returns how many records were news, or null when the file cannot be read now. */
        private fun read(name: LogName): Int? {
            val size = listing.getValue(name).size
            val before = seen[name.toString()]
            if (before != null && !before.ok && before.size == size && store.now() - before.at in 0..limits.retryBrokenMs) {
                broken += name.toString()
                return null
            }
            val sealed = try {
                storage.read(path(name))
            } catch (_: StorageException.NotFound) {
                return null // compacted since the listing
            }
            val records = LogFile.decode(name, space, sealed, key)
            if (records == null) {
                broken += name.toString()
                state.setSeen(name.toString(), FolderState.Seen(ok = false, size, store.now()))
                return null
            }
            return store.db.transaction {
                val news = store.merge(records, remote)
                state.setSeen(name.toString(), FolderState.Seen(ok = true, size, store.now()))
                if (name.isSnapshot || name.first!! <= cursor + 1) cursor = maxOf(cursor, name.last)
                state.setCursor(stream, cursor)
                news
            }
        }
    }

    // --- Writing ----------------------------------------------------------

    private fun push(): Int {
        val changes = store.pending(remote, state.sent, limits.changesInFile, space)
        val snapshot = state.snapshotDue != 0L || changes.more || looseFiles() >= limits.changeFiles
        val batch = if (snapshot) store.snapshot(space) else changes
        if (batch.records.isEmpty()) {
            store.db.transaction {
                state.sent = maxOf(state.sent, batch.upTo)
                state.snapshotDue = 0
            }
            return 0
        }
        write(LogName(state.stream, if (snapshot) null else state.filed + 1, batch.upTo, store.randomHex(FolderState.RANDOM_CHARS)), batch)
        // Look once more: is it there, whole? Only then may a snapshot replace older files.
        checkOwn(list())
        return if (snapshot) changes.records.size else batch.records.size
    }

    /** Own change files that no own snapshot covers. */
    private fun looseFiles(): Int {
        val own = state.own().map { it.name }
        val covered = own.filter { it.isSnapshot }.maxOfOrNull { it.last } ?: 0
        return own.count { !it.isSnapshot && it.last > covered }
    }

    private fun write(name: LogName, batch: RecordStore.Batch) {
        val sealed = LogFile.encode(name, space, store.deviceId, batch.records, key)
        val file = FolderState.Own(name, FolderState.State.WRITING, sealed.size.toLong(), store.now())
        state.setOwn(file)
        storage.write(path(name), sealed)
        store.db.transaction {
            state.setOwn(file.copy(state = FolderState.State.DONE))
            state.sent = batch.upTo
            state.filed = batch.upTo
            if (name.isSnapshot) state.snapshotDue = 0
        }
    }

    private fun path(name: LogName) = "$space/$LOG/$name"

    // --- Photos -----------------------------------------------------------

    private fun exchange(local: Blobs, report: Report): Report {
        val live = refs(local, deleted = false).associateBy { it.sha256 }
        val limit = store.now() - limits.keepDeletedBlobsMs
        val gone = state.blobs(GONE)
        refs(local, deleted = true, before = limit).map { it.sha256 }.distinct().filter { it !in live && it !in gone }.forEach(::deleteBlob)

        val there = state.blobs(THERE)
        val toSend = live.values.filter { it.sha256 !in there && local.has(it.sha256) }
        val toFetch = live.values.filter { !local.has(it.sha256) }
        if (toSend.isEmpty() && toFetch.isEmpty()) return report
        val listing = listBlobs()
        fun BlobRef.isThere(files: Map<String, Long>) = files[key.blobName(sha256)] == size + SpaceKey.OVERHEAD

        val fetched = toFetch.filter { it.isThere(listing) }.count { fetch(local, it) }
        val written = toSend.filter { !it.isThere(listing) }.onEach { send(local, it) }
        val after = if (written.isEmpty()) listing else listBlobs()
        toSend.filter { it.isThere(after) }.forEach { state.setBlob(it.sha256, THERE) }
        return report.copy(blobsReceived = fetched, blobsSent = written.size, blobsMissing = toFetch.size - fetched)
    }

    private fun refs(local: Blobs, deleted: Boolean, before: Long = Long.MAX_VALUE) =
        local.kinds.flatMap { store.all(space, it, deleted) }.filter { it.stamp.at < before }.flatMap(local::refs)

    private fun listBlobs() = storage.list("$space/$BLOBS").associate { it.name to it.size }

    private fun send(local: Blobs, ref: BlobRef) {
        val name = key.blobName(ref.sha256)
        storage.write("$space/$BLOBS/$name", key.seal("$BLOBS/$name", local.read(ref.sha256)))
    }

    private fun fetch(local: Blobs, ref: BlobRef): Boolean {
        val name = key.blobName(ref.sha256)
        val sealed = try {
            storage.read("$space/$BLOBS/$name")
        } catch (_: StorageException.NotFound) {
            return false
        }
        val bytes = key.open("$BLOBS/$name", sealed)?.takeIf { it.sha256() == ref.sha256 } ?: return false
        local.write(ref.sha256, bytes)
        state.setBlob(ref.sha256, THERE)
        return true
    }

    private fun deleteBlob(sha256: String) {
        storage.delete("$space/$BLOBS/${key.blobName(sha256)}")
        state.setBlob(sha256, GONE)
    }

    private companion object {
        const val LOG = "log"
        const val BLOBS = "blobs"
        const val THERE = "there"
        const val GONE = "gone"
    }
}
