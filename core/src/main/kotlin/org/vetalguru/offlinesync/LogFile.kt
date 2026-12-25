package org.vetalguru.offlinesync

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** The name of a file in a space's `log`: docs/design.md, "The folder". [first] is null for a snapshot. */
internal data class LogName(val stream: String, val first: Long?, val last: Long, val random: String) {
    val isSnapshot get() = first == null

    override fun toString() = if (first == null) "$stream-$last-$random.snp" else "$stream-$first-$last-$random.chg"

    companion object {
        private val CHANGES = Regex("([0-9a-f]{16})-([0-9]{1,18})-([0-9]{1,18})-([0-9a-f]{8})\\.chg")
        private val SNAPSHOT = Regex("([0-9a-f]{16})-([0-9]{1,18})-([0-9a-f]{8})\\.snp")

        /** Null for a file that is not ours, such as a temporary one. */
        fun parse(name: String): LogName? {
            CHANGES.matchEntire(name)?.destructured?.let { (stream, first, last, random) ->
                return LogName(stream, first.toLong(), last.toLong(), random)
            }
            SNAPSHOT.matchEntire(name)?.destructured?.let { (stream, last, random) -> return LogName(stream, null, last.toLong(), random) }
            return null
        }
    }
}

/** The content of such a file: a header and the records, as lines of JSON, packed and sealed. */
internal object LogFile {
    private const val VERSION = 1

    private val json = Json {
        encodeDefaults = false
        // A newer version of the app may have written more.
        ignoreUnknownKeys = true
    }

    @Serializable
    private data class Header(
        val v: Int,
        val space: String = "",
        val stream: String = "",
        val device: String = "",
        val first: Long = 0,
        val last: Long = 0,
        val count: Int = 0,
    )

    @Serializable
    private data class Line(
        val kind: String,
        val id: String,
        @SerialName("updated_at") val updatedAt: Long,
        @SerialName("device_id") val deviceId: String,
        val deleted: Boolean = false,
        @SerialName("base_at") val baseAt: Long = 0,
        @SerialName("base_by") val baseBy: String = "",
        val parts: List<String> = emptyList(),
        val body: JsonObject,
    )

    fun encode(name: LogName, space: String, device: String, records: List<Record>, key: SpaceKey): ByteArray {
        val packed = ByteArrayOutputStream()
        GZIPOutputStream(packed).bufferedWriter().use { w ->
            val header = Header(VERSION, space, name.stream, device, name.first ?: 0, name.last, records.size)
            w.write(json.encodeToString(Header.serializer(), header) + "\n")
            for (r in records) {
                val line = Line(r.kind, r.id, r.stamp.at, r.stamp.by, r.deleted, r.base?.at ?: 0, r.base?.by.orEmpty(), r.parts, r.body)
                w.write(json.encodeToString(Line.serializer(), line) + "\n")
            }
        }
        return key.seal(name.toString(), packed.toByteArray())
    }

    /** Null when the file is incomplete or damaged. */
    fun decode(name: LogName, space: String, sealed: ByteArray, key: SpaceKey): List<Record>? {
        val packed = key.open(name.toString(), sealed) ?: return null
        return try {
            GZIPInputStream(ByteArrayInputStream(packed)).bufferedReader().useLines { lines ->
                val it = lines.iterator()
                val header = json.decodeFromString(Header.serializer(), it.next())
                if (header.v > VERSION) throw NewerFormatException(name.toString())
                val records = it.asSequence().map { line -> record(space, json.decodeFromString(Line.serializer(), line)) }.toList()
                records.takeIf { header.count == records.size }
            }
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        } catch (_: NoSuchElementException) {
            null
        }
    }

    private fun record(space: String, l: Line) = Record(
        space = space,
        kind = l.kind,
        id = l.id,
        body = l.body,
        stamp = Stamp(l.updatedAt, l.deviceId),
        deleted = l.deleted,
        base = l.baseBy.takeIf { it.isNotEmpty() }?.let { Stamp(l.baseAt, it) },
        parts = l.parts,
    )
}
