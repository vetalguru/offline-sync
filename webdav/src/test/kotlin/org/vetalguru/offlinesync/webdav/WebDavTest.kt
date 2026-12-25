package org.vetalguru.offlinesync.webdav

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.vetalguru.offlinesync.Storage
import org.vetalguru.offlinesync.StorageException

/** Answers that servers give in rare cases or only behind a proxy. */
class WebDavTest {
    private var answer: (HttpExchange) -> Pair<Int, String> = { 200 to "" }
    private val calls = mutableListOf<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { x ->
            calls += "${x.requestMethod} ${x.requestURI}"
            x.requestBody.readBytes()
            val (code, body) = answer(x)
            x.sendResponseHeaders(code, if (body.isEmpty()) -1 else body.toByteArray().size.toLong())
            if (body.isNotEmpty()) x.responseBody.write(body.toByteArray())
            x.close()
        }
        start()
    }
    private val address = "http://127.0.0.1:${server.address.port}/dav"
    private val dav = WebDav(address, "me", "pässword", allowHttp = true)

    @After
    fun stop() = server.stop(0)

    private fun item(href: String, folder: Boolean = false, size: Int? = 5) = "<d:response><d:href>$href</d:href><d:propstat><d:prop>" +
        (if (folder) "<d:resourcetype><d:collection/></d:resourcetype>" else "<d:resourcetype/>") +
        size?.let { "<d:getcontentlength>$it</d:getcontentlength>" }.orEmpty() +
        "<d:getlastmodified>Thu, 25 Dec 2025 10:00:00 GMT</d:getlastmodified></d:prop></d:propstat></d:response>"

    private fun listing(vararg items: String) = "<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\">${items.joinToString("")}</d:multistatus>"

    @Test
    fun pathsAndWholeAddressesInAListing() {
        answer = { 207 to listing(item("$address/s/", folder = true, size = null), item("/dav/s/a%20b.chg"), item("$address/s/log/", folder = true, size = null)) }
        assertEquals(
            listOf(Storage.Entry("a b.chg", 5, 1_766_656_800_000), Storage.Entry("log", 0, 1_766_656_800_000, folder = true)),
            dav.list("s"),
        )
    }

    @Test
    fun aProxyThatMovesTheFolder() {
        answer = { 207 to listing(item("/inner/x/s/", folder = true), item("/inner/x/s/f")) }
        assertEquals(listOf("f"), dav.list("s").map { it.name })
    }

    @Test
    fun aDoctypeCannotReadFiles() {
        answer = {
            207 to "<!DOCTYPE d [<!ENTITY e SYSTEM \"file:///etc/passwd\">]>" +
                listing(item("/dav/s/", folder = true), item("/dav/s/x&e;"))
        }
        val names = try {
            dav.list("s").map { it.name }
        } catch (_: StorageException.Broken) {
            listOf("x")
        }
        assertEquals(listOf("x"), names)
    }

    @Test
    fun nonsenseIsBroken() {
        answer = { 207 to "<html><body>Sign in" }
        assertThrows(StorageException.Broken::class.java) { dav.list("s") }
    }

    @Test
    fun missingFoldersAreMadeOnTheWay() {
        val there = mutableSetOf("/dav/")
        answer = { x ->
            val path = x.requestURI.path
            when (x.requestMethod) {
                "MKCOL" -> if (there.add(path)) 201 to "" else 405 to ""
                else -> if (path.substringBeforeLast('/') + "/" in there) 201 to "" else 409 to ""
            }
        }
        dav.write("a/b/f", byteArrayOf(1))
        assertEquals(listOf("PUT /dav/a/b/f", "MKCOL /dav/a/", "MKCOL /dav/a/b/", "PUT /dav/a/b/f"), calls)
    }

    @Test
    fun errorsSayWhoCanHelp() {
        for ((code, type) in mapOf(
            403 to StorageException.Denied::class.java,
            507 to StorageException.Full::class.java,
            503 to StorageException.Offline::class.java,
            500 to StorageException.Broken::class.java,
        )) {
            answer = { code to "" }
            assertThrows(type) { dav.write("f", byteArrayOf(1)) }
            assertThrows(type) { dav.list("") }
        }
        answer = { x -> (401 to "").also { x.responseHeaders.add("WWW-Authenticate", "Digest realm=\"x\"") } }
        assertTrue(assertThrows(StorageException.Denied::class.java) { dav.read("f") }.message!!.contains("Digest"))
        // A redirect must not pass for a finished upload.
        answer = { x -> (301 to "").also { x.responseHeaders.add("Location", "https://elsewhere/") } }
        assertTrue(assertThrows(StorageException.Denied::class.java) { dav.write("f", byteArrayOf(1)) }.message!!.contains("elsewhere"))
        server.stop(0)
        assertThrows(StorageException.Offline::class.java) { dav.read("f") }
    }

    @Test
    fun plainHttpOnlyWhenAllowed() {
        assertThrows(IllegalArgumentException::class.java) { WebDav(address, "me", "x") }
    }
}
