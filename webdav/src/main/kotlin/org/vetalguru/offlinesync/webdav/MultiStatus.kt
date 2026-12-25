package org.vetalguru.offlinesync.webdav

import java.io.ByteArrayInputStream
import java.io.StringReader
import java.net.URI
import java.net.URISyntaxException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import javax.xml.parsers.SAXParserFactory
import okhttp3.HttpUrl
import org.vetalguru.offlinesync.Storage
import org.vetalguru.offlinesync.StorageException
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/** The answer to PROPFIND: the folder asked for, and what is in it. */
internal object MultiStatus {
    private const val DAV = "DAV:"

    private class Item(var href: String = "", var size: Long = 0, var modified: Long? = null, var folder: Boolean = false)

    fun parse(xml: ByteArray, asked: HttpUrl): List<Storage.Entry> {
        val handler = Handler()
        try {
            SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().parse(ByteArrayInputStream(xml), handler)
        } catch (e: SAXException) {
            throw StorageException.Broken("the listing of ${asked.encodedPath} cannot be read: ${e.message}", e)
        }
        val self = asked.pathSegments.filter { it.isNotEmpty() }
        val items = handler.items.map { it to segments(it.href) }
        val top = items.minOfOrNull { it.second.size }
        return items
            // Behind a proxy the paths may start differently: then the folder itself is the topmost one of its name.
            .filterNot { (_, path) -> path == self || (path.size == top && path.lastOrNull() == self.lastOrNull()) }
            .filter { it.second.isNotEmpty() }
            .map { (item, path) -> Storage.Entry(path.last(), if (item.folder) 0 else item.size, item.modified, item.folder) }
    }

    /** An address or only its path, percent-encoded. */
    private fun segments(href: String): List<String> {
        val path = try {
            URI(href.trim()).path
        } catch (_: URISyntaxException) {
            href.trim()
        }
        return path.orEmpty().split('/').filter { it.isNotEmpty() }
    }

    private class Handler : DefaultHandler() {
        val items = mutableListOf<Item>()
        private val text = StringBuilder()

        // An answer has no DTD; one from elsewhere must not make us read files.
        override fun resolveEntity(publicId: String?, systemId: String?) = InputSource(StringReader(""))

        override fun startElement(uri: String, name: String, qName: String, attributes: Attributes) {
            text.setLength(0)
            if (uri != DAV) return
            when (name) {
                "response" -> items += Item()
                "collection" -> items.lastOrNull()?.folder = true
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            text.appendRange(ch, start, start + length)
        }

        override fun endElement(uri: String, name: String, qName: String) {
            val item = items.lastOrNull() ?: return
            if (uri != DAV) return
            when (name) {
                "href" -> if (item.href.isEmpty()) item.href = text.toString()
                "getcontentlength" -> text.toString().trim().toLongOrNull()?.let { item.size = it }
                "getlastmodified" -> time(text.toString().trim())?.let { item.modified = it }
            }
        }

        private fun time(s: String): Long? = try {
            ZonedDateTime.parse(s, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            null
        }
    }
}
