package org.vetalguru.offlinesync

import java.util.TreeMap
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.vetalguru.offlinesync.jdbc.JdbcDb

const val HOME = "11111111-1111-4111-8111-111111111111"
const val MINE = "22222222-2222-4222-8222-222222222222"

fun body(text: String): JsonObject = buildJsonObject { put("text", text) }
val Record.text get() = (body["text"] as JsonPrimitive).content

/** A clock that a test moves. */
class Clock(var now: Long = 1_766_656_800_000)

/** One device: a store, and its way to a folder. */
class Device(
    name: String,
    val storage: Storage,
    private val clock: Clock,
    private val secret: SpaceSecret,
    private val limits: FolderSync.Limits = FolderSync.Limits(),
    val db: JdbcDb = JdbcDb.inMemory(),
    val skew: Long = 0,
    linked: Set<String> = setOf("tx"),
    blobs: Blobs? = null,
    roles: Map<String, String> = mapOf("home" to HOME),
) {
    private var ids = 0
    val store = RecordStore(db, linked, now = { clock.now + skew }, newId = { "$name-${ids++}" }).also { s ->
        roles.forEach { (role, id) -> if (s.space(role) == null) s.openSpace(role, id) }
    }
    val syncs = roles.values.map { FolderSync(storage, store, it, secret, blobs, limits) }

    fun sync(): FolderSync.Report = syncs.map { it.sync() }.last()
    fun note(id: String, text: String) = store.save(Draft(HOME, "note", id, body(text)))
    fun text(id: String): String? = store.get(Key(HOME, "note", id))?.takeIf { !it.deleted }?.text
    fun notes(): Map<String, String> = store.all(HOME, "note").associate { it.id to it.text }
}

/** A storage in memory that a test can break. */
class MemoryStorage(private val clock: Clock) : Storage {
    class File(val bytes: ByteArray, val at: Long)

    val files = TreeMap<String, File>()
    var fault: (call: String, path: String) -> Fault = { _, _ -> Fault.NONE }

    enum class Fault {
        NONE,

        /** Fails before anything happens. */
        OFFLINE,

        /** Does it, but the answer is lost. */
        ANSWER_LOST,

        /** Writes half of the file and fails. */
        HALF,

        /** Writes half of the file and says it went well. */
        HALF_SILENT,

        /** A listing without the files of the last minutes. */
        STALE,
    }

    override fun list(dir: String): List<Storage.Entry> {
        val f = fault("list", dir)
        if (f == Fault.OFFLINE) throw StorageException.Offline("list")
        val prefix = if (dir.isEmpty()) "" else "$dir/"
        return files.filterKeys { it.startsWith(prefix) }
            .filterValues { f != Fault.STALE || it.at < clock.now - STALE_MS }
            .map { (path, file) -> path.removePrefix(prefix) to file }
            .groupBy { it.first.substringBefore('/') }
            .map { (name, inside) ->
                val folder = inside.any { '/' in it.first }
                Storage.Entry(name, if (folder) 0 else inside.single().second.bytes.size.toLong(), inside.first().second.at, folder)
            }
    }

    override fun read(path: String): ByteArray {
        if (fault("read", path) == Fault.OFFLINE) throw StorageException.Offline("read")
        return files[path]?.bytes ?: throw StorageException.NotFound(path)
    }

    override fun write(path: String, bytes: ByteArray) {
        val f = fault("write", path)
        if (f == Fault.OFFLINE) throw StorageException.Offline("write")
        val half = f == Fault.HALF || f == Fault.HALF_SILENT
        files[path] = File(if (half) bytes.copyOf(bytes.size / 2) else bytes, clock.now)
        if (f == Fault.HALF || f == Fault.ANSWER_LOST) throw StorageException.Offline("write")
    }

    override fun delete(path: String) {
        val f = fault("delete", path)
        if (f == Fault.OFFLINE) throw StorageException.Offline("delete")
        files.remove(path)
        if (f == Fault.ANSWER_LOST) throw StorageException.Offline("delete")
    }

    internal fun log(space: String = HOME) = files.keys.filter { it.startsWith("$space/log/") }.map { LogName.parse(it.substringAfterLast('/'))!! }

    companion object {
        const val STALE_MS = 300_000L
    }
}
