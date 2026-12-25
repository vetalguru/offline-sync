package org.vetalguru.offlinesync.webdav

import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.vetalguru.offlinesync.Storage
import org.vetalguru.offlinesync.StorageException

/**
 * A folder on a WebDAV server: QNAP, Synology, Nextcloud, Apache.
 *
 * @param address the folder's address, such as `https://nas.example:5006/share/sync/`.
 * @param allowHttp must be true for an `http` address: the password goes over
 *   the network readable, which is fine only inside a VPN.
 * @param client for an app that has its own, or a server with its own certificate.
 */
class WebDav(address: String, user: String, password: String, allowHttp: Boolean = false, client: OkHttpClient = OkHttpClient()) :
    Storage {
    private val base = address.trim().trimEnd('/').plus("/").toHttpUrl()
    private val credentials = Credentials.basic(user, password, Charsets.UTF_8)

    // A redirected PUT would turn into a GET and look like a success.
    private val http = client.newBuilder()
        .followRedirects(false)
        .cache(null)
        .connectTimeout(CONNECT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(ANSWER_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(ANSWER_SECONDS, TimeUnit.SECONDS)
        .callTimeout(CALL_MINUTES, TimeUnit.MINUTES)
        .build()

    init {
        require(base.isHttps || allowHttp) { "the address must start with https://" }
    }

    override fun list(dir: String): List<Storage.Entry> {
        val url = url(dir, folder = true)
        return call(url, "PROPFIND", WHAT.toRequestBody(XML), "Depth" to "1") { r ->
            when (r.code) {
                HTTP_MULTI_STATUS -> MultiStatus.parse(r.body.bytes(), url)
                HTTP_NOT_FOUND -> emptyList()
                else -> throw failure(r)
            }
        }
    }

    override fun read(path: String): ByteArray = call(url(path), "GET") { r -> if (r.code == HTTP_OK) r.body.bytes() else throw failure(r) }

    override fun write(path: String, bytes: ByteArray) {
        if (put(path, bytes)) return
        // 409 (404 on some servers): the folder is missing.
        val folders = path.split('/').dropLast(1)
        for (n in 1..folders.size) makeFolder(folders.take(n).joinToString("/"))
        if (!put(path, bytes)) throw StorageException.Broken("$path: the folder cannot be made")
    }

    /** Returns false when the folder of [path] is missing. */
    private fun put(path: String, bytes: ByteArray) = call(url(path), "PUT", bytes.toRequestBody(BYTES)) { r ->
        when {
            r.isSuccessful -> true
            r.code == HTTP_CONFLICT || r.code == HTTP_NOT_FOUND -> false
            else -> throw failure(r)
        }
    }

    private fun makeFolder(path: String) = call(url(path, folder = true), "MKCOL") { r ->
        // 405: it is there already.
        if (!r.isSuccessful && r.code != HTTP_NOT_ALLOWED) throw failure(r)
    }

    override fun delete(path: String) = call(url(path), "DELETE") { r ->
        if (!r.isSuccessful && r.code != HTTP_NOT_FOUND) throw failure(r)
    }

    private fun url(path: String, folder: Boolean = false): HttpUrl {
        val url = base.newBuilder()
        // The base ends with an empty segment, which the first one replaces.
        path.split('/').filter { it.isNotEmpty() }.forEach { url.addPathSegment(it) }
        if (folder && path.isNotEmpty()) url.addPathSegment("")
        return url.build()
    }

    private fun <T> call(
        url: HttpUrl,
        method: String,
        body: RequestBody? = null,
        vararg headers: Pair<String, String>,
        read: (Response) -> T,
    ): T {
        val request = Request.Builder().url(
            url,
        ).method(method, body).header("Authorization", credentials).header("Cache-Control", "no-cache")
        headers.forEach { (name, value) -> request.header(name, value) }
        return try {
            http.newCall(request.build()).execute().use(read)
        } catch (e: StorageException) {
            throw e
        } catch (e: SSLException) {
            throw StorageException.Denied("the certificate of ${url.host} is not trusted: ${e.message}", e)
        } catch (e: IOException) {
            throw StorageException.Offline("${url.host} does not answer: ${e.message}", e)
        }
    }

    private fun failure(r: Response): StorageException {
        val what = "${r.request.method} ${r.request.url.encodedPath}: HTTP ${r.code}"
        return when (r.code) {
            HTTP_UNAUTHORIZED -> {
                val offered = r.headers("WWW-Authenticate").map { it.substringBefore(' ') }
                val basic = offered.isEmpty() || offered.any { it.equals("Basic", ignoreCase = true) }
                StorageException.Denied(
                    if (basic) "$what: wrong name or password" else "$what: the server wants $offered, only Basic is supported",
                )
            }
            HTTP_FORBIDDEN -> StorageException.Denied("$what: no permission")
            HTTP_NOT_FOUND -> StorageException.NotFound(what)
            HTTP_NO_SPACE -> StorageException.Full(what)
            in HTTP_REDIRECTS -> StorageException.Denied("$what: the folder is at ${r.header("Location")}, use that address")
            HTTP_TOO_MANY, in HTTP_BUSY -> StorageException.Offline(what)
            else -> StorageException.Broken(what)
        }
    }

    private companion object {
        const val CONNECT_SECONDS = 15L
        const val ANSWER_SECONDS = 60L
        const val CALL_MINUTES = 10L

        const val HTTP_OK = 200
        const val HTTP_MULTI_STATUS = 207
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404
        const val HTTP_NOT_ALLOWED = 405
        const val HTTP_CONFLICT = 409
        const val HTTP_TOO_MANY = 429
        const val HTTP_NO_SPACE = 507
        val HTTP_REDIRECTS = 300..399
        val HTTP_BUSY = 502..504

        val XML = "application/xml; charset=utf-8".toMediaType()
        val BYTES = "application/octet-stream".toMediaType()
        const val WHAT = """<?xml version="1.0" encoding="utf-8"?>
<propfind xmlns="DAV:"><prop><resourcetype/><getcontentlength/><getlastmodified/></prop></propfind>"""
    }
}
