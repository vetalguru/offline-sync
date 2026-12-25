package org.vetalguru.offlinesync.smb

import java.net.ServerSocket
import org.junit.Assert.assertThrows
import org.junit.Test
import org.vetalguru.offlinesync.StorageException

class SmbOfflineTest {
    @Test
    fun nobodyAnswers() {
        val port = ServerSocket(0).use { it.localPort }
        assertThrows(StorageException.Offline::class.java) { SmbFolder("127.0.0.1", "share", "", "me", "x", port = port).list("") }
    }
}
