package org.vetalguru.offlinesync

import com.google.crypto.tink.subtle.AesGcmJce
import com.google.crypto.tink.subtle.Hkdf
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The secret of a space. [code] is what a person keeps and types on a new
 * device: seven groups of four characters with a check against typing errors.
 */
class SpaceSecret private constructor(internal val bytes: ByteArray) {
    val code: String get() {
        val all = bytes + check(bytes)
        // 16 bytes of secret and 12 bits of check: 28 characters of 5 bits.
        val bits = all.joinToString("") { (it.toInt() and BYTE).toString(2).padStart(Byte.SIZE_BITS, '0') }.take(CODE_CHARS * CHAR_BITS)
        return bits.chunked(CHAR_BITS).joinToString("") { ALPHABET[it.toInt(2)].toString() }.chunked(GROUP).joinToString("-")
    }

    override fun equals(other: Any?) = other is SpaceSecret && MessageDigest.isEqual(bytes, other.bytes)
    override fun hashCode() = bytes.contentHashCode()

    /** Never the code: this ends up in logs. */
    override fun toString() = "SpaceSecret"

    companion object {
        private const val SECRET_BYTES = 16
        private const val CODE_CHARS = 28
        private const val CHAR_BITS = 5
        private const val GROUP = 4
        private const val BYTE = 0xff

        /** Crockford's base32: no I, L, O and U. */
        private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

        fun random(): SpaceSecret = SpaceSecret(ByteArray(SECRET_BYTES).also { SecureRandom().nextBytes(it) })

        /** Null when [code] is not a code: a character is missing or wrong. Case, spaces and dashes do not matter. */
        fun parse(code: String): SpaceSecret? {
            val text = code.uppercase().filter { !it.isWhitespace() && it != '-' }.replace('O', '0').replace('I', '1').replace('L', '1')
            if (text.length != CODE_CHARS || text.any { it !in ALPHABET }) return null
            val bits = text.map { ALPHABET.indexOf(it).toString(2).padStart(CHAR_BITS, '0') }.joinToString("")
            val secret =
                SpaceSecret(
                    bits.take(SECRET_BYTES * Byte.SIZE_BITS).chunked(Byte.SIZE_BITS) {
                        it.toString().toInt(2).toByte()
                    }.toByteArray(),
                )
            return secret.takeIf { it.code.replace("-", "") == text }
        }

        private fun check(secret: ByteArray) =
            MessageDigest.getInstance("SHA-256").digest("offline-sync code".toByteArray() + secret).copyOf(2)
    }
}

/** The keys of one space, made from its secret: docs/design.md, "The key". */
internal class SpaceKey(secret: SpaceSecret, private val space: String) {
    private val files = AesGcmJce(derive(secret, "files"))
    private val names = derive(secret, "names")

    private fun derive(secret: SpaceSecret, use: String) =
        Hkdf.computeHkdf("HMACSHA256", secret.bytes, "offline-sync/1".toByteArray(), "$use/$space".toByteArray(), KEY_BYTES)

    /** [name] is bound to the content: a file under another name does not open. */
    fun seal(name: String, plain: ByteArray): ByteArray = MAGIC + files.encrypt(plain, context(name))

    /** Null when the file is incomplete, damaged or not of this space. */
    fun open(name: String, sealed: ByteArray): ByteArray? {
        if (sealed.size < MAGIC.size) return null
        val magic = MAGIC.size - 1
        if (!sealed.copyOf(magic).contentEquals(MAGIC.copyOf(magic))) return null
        if (sealed[magic] > MAGIC[magic]) throw NewerFormatException(name)
        return try {
            files.decrypt(sealed.copyOfRange(MAGIC.size, sealed.size), context(name))
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    /** The name of a photo in the folder. */
    fun blobName(sha256: String): String = Hkdf.computeHkdf("HMACSHA256", names, ByteArray(0), sha256.toByteArray(), BLOB_NAME_BYTES).hex()

    private fun context(name: String) = "offline-sync/1/$space/$name".toByteArray()

    companion object {
        private const val KEY_BYTES = 32
        private const val BLOB_NAME_BYTES = 16
        private const val NONCE_BYTES = 12
        private const val TAG_BYTES = 16

        /** "OSYN" and the version of the format. */
        private val MAGIC = "OSYN".toByteArray() + 1

        /** How many bytes longer a file is than its content. */
        val OVERHEAD = MAGIC.size + NONCE_BYTES + TAG_BYTES
    }
}

/** The folder was written by a newer version of the app: update this one. Nothing was written. */
class NewerFormatException(file: String) : IllegalStateException("$file is of a newer format")
