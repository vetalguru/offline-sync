package org.vetalguru.offlinesync.android

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.FileNotFoundException
import java.io.IOException
import org.vetalguru.offlinesync.Storage
import org.vetalguru.offlinesync.StorageException

/**
 * A folder the person picked in the system's file picker (a document tree),
 * reached through the app's lasting permission for it. It stays after the app
 * is removed. Apps of clouds and network drives can offer folders here, too.
 */
class SafFolder(private val resolver: ContentResolver, private val tree: Uri) : Storage {
    private data class Child(val id: String, val name: String, val size: Long, val modified: Long, val folder: Boolean)

    /** Where the folders on the way are. A folder that was deleted and made again is looked up anew. */
    private val folders = mutableMapOf("" to DocumentsContract.getTreeDocumentId(tree))

    override fun list(dir: String): List<Storage.Entry> = io(dir) {
        val id = folder(dir, make = false) ?: return@io emptyList()
        children(id).map { Storage.Entry(it.name, if (it.folder) 0 else it.size, it.modified.takeIf { t -> t > 0 }, it.folder) }
    }

    override fun read(path: String): ByteArray = io(path) {
        val file = find(path) ?: throw StorageException.NotFound(path)
        resolver.openInputStream(uri(file.id))?.use { it.readBytes() } ?: throw StorageException.Broken("$path cannot be read")
    }

    override fun write(path: String, bytes: ByteArray) = io(path) {
        val old = find(path)
        val target = if (old != null) uri(old.id) else make(path)
        try {
            resolver.openOutputStream(target, "wt")?.use { it.write(bytes) } ?: throw StorageException.Broken("$path cannot be written")
        } catch (e: IOException) {
            // Leave no half-written new file behind.
            if (old == null) runCatching { DocumentsContract.deleteDocument(resolver, target) }
            throw e
        }
    }

    override fun delete(path: String) = io(path) {
        find(path)?.let { DocumentsContract.deleteDocument(resolver, uri(it.id)) }
        Unit
    }

    private fun make(path: String): Uri {
        val dir = checkNotNull(folder(path.substringBeforeLast('/', ""), make = true))
        val name = path.substringAfterLast('/')
        val type = if (name.endsWith(".json")) "application/json" else "application/octet-stream"
        return DocumentsContract.createDocument(resolver, uri(dir), type, name) ?: throw StorageException.Broken("$path cannot be made")
    }

    private fun find(path: String): Child? {
        val dir = folder(path.substringBeforeLast('/', ""), make = false) ?: return null
        return children(dir).find { it.name == path.substringAfterLast('/') && !it.folder }
    }

    /** The document id of a folder, or null when it is not there and not to be made. */
    private fun folder(path: String, make: Boolean): String? {
        folders[path]?.let { known -> if (path.isEmpty() || exists(known)) return known }
        val name = path.substringAfterLast('/')
        val parent = folder(path.substringBeforeLast('/', ""), make) ?: return null
        val id = children(parent).find { it.name == name && it.folder }?.id
            ?: if (make) {
                DocumentsContract.createDocument(
                    resolver,
                    uri(parent),
                    Document.MIME_TYPE_DIR,
                    name,
                )?.let(DocumentsContract::getDocumentId)
            } else {
                null
            }
        return id?.also { folders[path] = it }
    }

    private fun exists(id: String): Boolean = try {
        resolver.query(uri(id), arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() } == true
    } catch (_: IllegalArgumentException) {
        false
    }

    private fun children(id: String): List<Child> {
        val c = resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), COLUMNS, null, null, null)
            ?: throw StorageException.Offline("the folder cannot be read")
        return c.use {
            buildList(c.count) {
                while (it.moveToNext()) {
                    add(
                        Child(
                            it.getString(0),
                            it.getString(1),
                            it.getLong(2),
                            it.getLong(MODIFIED),
                            it.getString(TYPE) == Document.MIME_TYPE_DIR,
                        ),
                    )
                }
            }
        }
    }

    private fun uri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    /** The provider's own failures by who can help. */
    private inline fun <T> io(path: String, block: () -> T): T = try {
        block()
    } catch (e: StorageException) {
        throw e
    } catch (e: SecurityException) {
        throw StorageException.Denied("$path: no permission for the folder any more", e)
    } catch (e: IllegalArgumentException) {
        throw StorageException.Denied("$path: the folder is gone", e)
    } catch (e: FileNotFoundException) {
        throw StorageException.NotFound(path, e)
    } catch (e: IOException) {
        throw StorageException.Broken("$path: ${e.message}", e)
    }

    private companion object {
        val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_MIME_TYPE,
        )
        const val MODIFIED = 3
        const val TYPE = 4
    }
}
