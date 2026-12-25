package org.vetalguru.offlinesync.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import org.vetalguru.offlinesync.Storage
import org.vetalguru.offlinesync.StorageException

/**
 * A network folder: SMB 2 and 3, as on Windows, QNAP, Synology and Samba. It
 * works at home or through a VPN. The connection stays open between calls;
 * [close] it when the sync is over.
 *
 * @param path the folder inside the share, with `/`; it is made when missing.
 */
class SmbFolder(
    private val host: String,
    private val share: String,
    path: String = "",
    private val user: String,
    private val password: String,
    private val domain: String = "",
    private val port: Int = SMBClient.DEFAULT_PORT,
) : Storage {
    private val root = path.split('/', '\\').filter { it.isNotEmpty() }
    private val client = SMBClient(
        SmbConfig.builder()
            .withTimeout(ANSWER_SECONDS, TimeUnit.SECONDS)
            .withSoTimeout(ANSWER_SECONDS, TimeUnit.SECONDS)
            // Encrypted where the server can (SMB 3), signed where it asks: a server may demand either.
            .withEncryptData(true)
            .withSigningEnabled(true)
            .withSigningRequired(false)
            .build(),
    )
    private var open: DiskShare? = null

    override fun list(dir: String): List<Storage.Entry> = use(dir) { s ->
        try {
            s.list(full(dir))
        } catch (e: SMBApiException) {
            if (e.status in MISSING) return@use emptyList()
            throw e
        }.filter { it.fileName != "." && it.fileName != ".." }.map {
            val folder = it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L
            Storage.Entry(it.fileName, if (folder) 0 else it.endOfFile, it.lastWriteTime.toEpochMillis(), folder)
        }
    }

    override fun read(path: String): ByteArray = use(path) { s ->
        file(s, path, AccessMask.GENERIC_READ, SMB2CreateDisposition.FILE_OPEN).use { f -> f.inputStream.use { it.readBytes() } }
    }

    override fun write(path: String, bytes: ByteArray) = use(path) { s ->
        val f = try {
            file(s, path, AccessMask.GENERIC_WRITE, SMB2CreateDisposition.FILE_OVERWRITE_IF)
        } catch (e: SMBApiException) {
            if (e.status !in MISSING) throw e
            makeFolders(s, root + path.split('/').dropLast(1))
            file(s, path, AccessMask.GENERIC_WRITE, SMB2CreateDisposition.FILE_OVERWRITE_IF)
        }
        f.use { it.outputStream.use { out -> out.write(bytes) } }
    }

    override fun delete(path: String) = use(path) { s ->
        try {
            s.rm(full(path))
        } catch (e: SMBApiException) {
            if (e.status !in MISSING) throw e
        }
    }

    @Synchronized
    override fun close() {
        open = null
        client.close()
    }

    private fun full(path: String) = (root + path.split('/').filter { it.isNotEmpty() }).joinToString("\\")

    private fun file(s: DiskShare, path: String, access: AccessMask, disposition: SMB2CreateDisposition): File = s.openFile(
        full(path),
        EnumSet.of(access),
        null,
        EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
        disposition,
        EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
    )

    private fun makeFolders(s: DiskShare, folders: List<String>) {
        for (n in 1..folders.size) {
            try {
                s.mkdir(folders.take(n).joinToString("\\"))
            } catch (e: SMBApiException) {
                if (e.status != NtStatus.STATUS_OBJECT_NAME_COLLISION) throw e
            }
        }
    }

    /** Runs [block] on the open share. When a connection that was idle turns out dead, tries once more on a new one. */
    @Synchronized
    private fun <T> use(path: String, block: (DiskShare) -> T): T {
        val idle = open?.takeIf { it.isConnected }
        if (idle != null) {
            try {
                return block(idle)
            } catch (e: SMBApiException) {
                throw failure(path, e)
            } catch (_: SMBRuntimeException) {
                open = null
            } catch (_: IOException) {
                open = null
            }
        }
        return try {
            block(connect().also { open = it })
        } catch (e: SMBApiException) {
            throw failure(path, e)
        } catch (e: SMBRuntimeException) {
            open = null
            throw StorageException.Offline("$host does not answer: ${e.message}", e)
        } catch (e: IOException) {
            open = null
            throw StorageException.Offline("$host does not answer: ${e.message}", e)
        }
    }

    private fun connect(): DiskShare {
        val session = client.connect(host, port).authenticate(AuthenticationContext(user, password.toCharArray(), domain))
        return session.connectShare(share) as? DiskShare ?: throw StorageException.Denied("$share is not a folder")
    }

    private fun failure(path: String, e: SMBApiException): StorageException {
        val what = "//$host/$share/$path: ${e.status}"
        return when (e.status) {
            in MISSING -> StorageException.NotFound(what, e)
            NtStatus.STATUS_BAD_NETWORK_NAME -> StorageException.Denied("$what: there is no such share", e)
            in SIGN_IN -> StorageException.Denied("$what: wrong name or password", e)
            NtStatus.STATUS_ACCESS_DENIED -> StorageException.Denied("$what: no permission", e)
            NtStatus.STATUS_DISK_FULL -> StorageException.Full(what, e)
            else -> StorageException.Broken(what, e)
        }
    }

    private companion object {
        const val ANSWER_SECONDS = 60L
        val MISSING = setOf(
            NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
            NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
            NtStatus.STATUS_NO_SUCH_FILE,
        )
        val SIGN_IN = setOf(NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_ACCOUNT_DISABLED, NtStatus.STATUS_PASSWORD_EXPIRED)
    }
}
