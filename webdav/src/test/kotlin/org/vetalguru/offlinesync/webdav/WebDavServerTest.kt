package org.vetalguru.offlinesync.webdav

import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.vetalguru.offlinesync.StorageContract
import org.vetalguru.offlinesync.StorageException
import org.vetalguru.offlinesync.jdbc.JdbcDb

/** Against a real server: `.github/scripts/webdav.sh` starts one and sets the address of an empty folder. */
class WebDavServerTest {
    private val url: String? = System.getenv("WEBDAV_URL")
    private val user = System.getenv("WEBDAV_USER") ?: "sync"
    private val password = System.getenv("WEBDAV_PASSWORD") ?: "sync-password"

    @Test
    fun itKeepsWhatStoragesPromise() {
        assumeNotNull(url)
        StorageContract.check(WebDav(url!!, user, password, allowHttp = true), JdbcDb::inMemory)
    }

    @Test
    fun aWrongPasswordSaysSo() {
        assumeNotNull(url)
        assertThrows(StorageException.Denied::class.java) { WebDav(url!!, user, "wrong", allowHttp = true).list("") }
    }
}
