package org.vetalguru.offlinesync

import java.util.Base64
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Makes a space in a folder, and finds the one a code belongs to. */
object SpaceFolder {
    private const val HEADER = "space.json"
    internal const val LOG = "log"
    private const val FORMAT = "offline-sync"
    private const val VERSION = 1
    private val json = Json { ignoreUnknownKeys = true }
    private val name = Regex("[0-9a-zA-Z-]{1,64}")

    /** `space.json`, the only file that is not encrypted. [check] opens only with the space's key. */
    @Serializable
    private data class Header(
        @EncodeDefault val format: String = FORMAT,
        @EncodeDefault val version: Int = VERSION,
        val space: String,
        val app: String,
        @SerialName("created_at") val createdAt: Long,
        val check: String,
    )

    /**
     * Starts [space] in the folder and returns its new secret: show its code
     * to the person. With the [secret] of a space that is on this device
     * already, starts it again in another folder, or in one that was emptied.
     * A space that is there is left as it is.
     */
    fun create(
        storage: Storage,
        space: String,
        app: String,
        secret: SpaceSecret = SpaceSecret.random(),
        now: Long = System.currentTimeMillis(),
    ): SpaceSecret {
        require(name.matches(space)) { "the id of a space is letters, digits and dashes" }
        header(storage, space)?.let { there ->
            if (!valid(there, SpaceKey(secret, space))) throw WrongKeyException(space)
            return secret
        }
        val check = SpaceKey(secret, space).seal(HEADER, space.toByteArray())
        val header = Header(space = space, app = app, createdAt = now, check = Base64.getEncoder().encodeToString(check))
        storage.write("$space/$HEADER", json.encodeToString(Header.serializer(), header).toByteArray())
        return secret
    }

    /** The id of the space that [secret] opens, or null when none of the folder's spaces of [app] does. */
    fun find(storage: Storage, app: String, secret: SpaceSecret): String? = spaces(storage, app).firstOrNull { opens(storage, it, secret) }

    /** The spaces of [app] in the folder. */
    fun spaces(storage: Storage, app: String): List<String> = storage.list("")
        .map { it.name.trimEnd('/') }
        .filter { name.matches(it) && header(storage, it)?.app == app }

    /**
     * The newest version of every record in the space, without joining it:
     * to say what a code opens, or to take the code of another space from a
     * record. Files that do not open are left out.
     */
    fun look(storage: Storage, space: String, secret: SpaceSecret): List<Record> {
        val key = SpaceKey(secret, space)
        check(storage, space, key)
        return storage.list("$space/$LOG").mapNotNull { LogName.parse(it.name) }
            .flatMap { name ->
                try {
                    LogFile.decode(name, space, storage.read("$space/$LOG/$name"), key).orEmpty()
                } catch (_: StorageException.NotFound) {
                    emptyList()
                }
            }
            .groupBy { it.key }.values.map { it.max() }
    }

    private fun opens(storage: Storage, space: String, secret: SpaceSecret) =
        header(storage, space)?.let { valid(it, SpaceKey(secret, space)) } == true

    /** Throws when the space is not there, is not opened by [key], or is of a newer format. */
    internal fun check(storage: Storage, space: String, key: SpaceKey) {
        val header = header(storage, space) ?: throw SpaceMissingException(space)
        if (!valid(header, key)) throw WrongKeyException(space)
    }

    private fun valid(h: Header, key: SpaceKey): Boolean {
        val check = try {
            Base64.getDecoder().decode(h.check)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return key.open(HEADER, check)?.decodeToString() == h.space
    }

    private fun header(storage: Storage, space: String): Header? {
        val text = try {
            storage.read("$space/$HEADER").decodeToString()
        } catch (_: StorageException.NotFound) {
            return null
        }
        val header = try {
            json.decodeFromString(Header.serializer(), text)
        } catch (_: SerializationException) {
            return null
        }
        if (header.format != FORMAT || header.space != space) return null
        if (header.version > VERSION) throw NewerFormatException("$space/$HEADER")
        return header
    }
}

/** The code does not open this space. */
class WrongKeyException(space: String) : IllegalStateException("the code is not the one of the space $space")
