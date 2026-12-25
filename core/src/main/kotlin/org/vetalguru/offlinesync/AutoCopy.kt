package org.vetalguru.offlinesync

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The automatic copy for people: the app's own readable file, written into a
 * folder outside the app when the records changed. Each copy is a new file,
 * so a failed write never spoils the one before it. The newest [keep] copies
 * of this device stay; those of another device in the same folder are left
 * alone.
 *
 * @param app the start of the names, such as `babylog`.
 */
class AutoCopy(
    private val folder: Storage,
    private val app: String,
    device: String,
    private val keep: Int = 10,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    /** What a run did: [written] is the new copy's name, or null when nothing changed since [hash]. */
    data class Saved(val written: String?, val hash: String)

    /** A copy found in the folder. */
    data class Found<T>(val name: String, val copy: T)

    private val mine = "$app-auto-${device.filter { it.isLetterOrDigit() }.take(DEVICE_CHARS)}-"

    /**
     * Writes a copy unless the records are the ones of [lastHash] and a copy
     * is still there. [text] makes the file for a time; two calls with the
     * same time and records must give the same text.
     */
    fun run(at: Long, lastHash: String?, text: (at: Long) -> String): Saved {
        val hash = text(0).toByteArray().sha256()
        val names = folder.list("").map { it.name }.filter { it.startsWith(mine) && it.endsWith(SUFFIX) }
        if (hash == lastHash && names.isNotEmpty()) return Saved(null, hash)
        val name = mine + stamp.format(Instant.ofEpochMilli(at).atZone(zone)) + SUFFIX
        folder.write(name, text(at).toByteArray())
        (names + name).distinct().sortedDescending().drop(keep).forEach(folder::delete)
        return Saved(name, hash)
    }

    /** The newest copy that [parse] can read (it returns null for others): automatic or saved by hand, of any device. */
    fun <T : Any> newest(parse: (String) -> T?): Found<T>? = folder.list("")
        .filter { it.name.startsWith(app) && it.name.endsWith(SUFFIX) && !it.folder }
        .sortedWith(compareByDescending<Storage.Entry> { it.modified ?: 0 }.thenByDescending { it.name })
        .firstNotNullOfOrNull { e -> parse(folder.read(e.name).decodeToString())?.let { Found(e.name, it) } }

    private companion object {
        const val SUFFIX = ".json"
        const val DEVICE_CHARS = 8
        val stamp: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss")
    }
}
