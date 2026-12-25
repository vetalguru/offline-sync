package org.vetalguru.offlinesync.smb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Before
import org.junit.Test
import org.vetalguru.offlinesync.StorageContract
import org.vetalguru.offlinesync.StorageException
import org.vetalguru.offlinesync.jdbc.JdbcDb

/** Against a real Samba: `.github/scripts/samba.sh` starts one with an empty share. */
class SmbServerTest {
    private val port: Int? = System.getenv("SMB_PORT")?.toInt()

    private fun folder(path: String = "a/b", password: String = "sync-password", share: String = "share") = SmbFolder("127.0.0.1", share, path, "syncuser", password, port = port!!)

    @Before
    fun needsAServer() = assumeNotNull(port)

    @Test
    fun itKeepsWhatStoragesPromise() = folder("contract").use { StorageContract.check(it, JdbcDb::inMemory) }

    @Test
    fun problemsSayWhoCanHelp() {
        assertThrows(StorageException.Denied::class.java) { folder(password = "wrong").list("") }
        assertThrows(StorageException.Denied::class.java) { folder(share = "nothing").list("") }
        folder("").use { f ->
            assertThrows(StorageException.Denied::class.java) { f.write("read-only/x", byteArrayOf(1)) }
        }
    }

    @Test
    fun aLostConnectionIsMadeAgain() = folder().use { f ->
        f.write("x", byteArrayOf(1))
        // The server closes its side, as a NAS does that went to sleep.
        val sudo = if (System.getProperty("user.name") == "root") emptyList() else listOf("sudo")
        val restart = System.getenv("SMB_RESTART").split(' ')
        assertEquals(0, ProcessBuilder(sudo + restart).inheritIO().start().waitFor())
        val end = System.nanoTime() + 20_000_000_000
        while (true) {
            try {
                assertEquals(listOf("x"), f.list("").map { it.name })
                break
            } catch (e: StorageException.Offline) {
                if (System.nanoTime() > end) throw e
                Thread.sleep(200)
            }
        }
    }
}
