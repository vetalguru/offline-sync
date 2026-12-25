package org.vetalguru.offlinesync

import java.io.Closeable
import java.io.IOException

/**
 * A folder somewhere: on this computer, a NAS or in a cloud. Paths are
 * relative, with `/`, of plain lower-case names. Every call blocks and throws
 * a [StorageException]. What a storage must promise: docs/storages.md.
 */
interface Storage : Closeable {
    /** A file or folder in a listing. [modified] is by the storage's clock (ms), or null when it does not say. */
    data class Entry(val name: String, val size: Long, val modified: Long? = null, val folder: Boolean = false)

    /** What is in [dir]; empty when there is no such folder. */
    fun list(dir: String): List<Entry>

    fun read(path: String): ByteArray

    /** Writes a whole file and makes the folders on the way. When it fails, a part of the file may stay. */
    fun write(path: String, bytes: ByteArray)

    /** Deletes a file. Fine when it is gone already. */
    fun delete(path: String)

    override fun close() = Unit
}

/** Why a storage failed, by who can help. */
sealed class StorageException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    /** No network, or the storage does not answer: try later. */
    class Offline(message: String, cause: Throwable? = null) : StorageException(message, cause)

    /** Wrong sign-in or no permission: the person has to act. */
    class Denied(message: String, cause: Throwable? = null) : StorageException(message, cause)

    /** No space left. */
    class Full(message: String, cause: Throwable? = null) : StorageException(message, cause)

    class NotFound(message: String, cause: Throwable? = null) : StorageException(message, cause)

    /** Anything else. */
    class Broken(message: String, cause: Throwable? = null) : StorageException(message, cause)
}
