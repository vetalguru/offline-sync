package org.vetalguru.offlinesync

/** A photo or another file that a record names by its content. */
data class BlobRef(val sha256: String, val size: Long)

/** The app's files. They travel next to the records and are named by their SHA-256 (64 lower-case hex digits). */
interface Blobs {
    /** The kinds of records that name files. */
    val kinds: Set<String>

    /** The files a record names. */
    fun refs(record: Record): List<BlobRef>

    fun has(sha256: String): Boolean
    fun read(sha256: String): ByteArray
    fun write(sha256: String, bytes: ByteArray)
}
