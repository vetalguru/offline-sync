package org.vetalguru.offlinesync.check

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException

/** A folder of this app offered the way the system's file picker offers one. A document's id is its path. */
class FolderProvider : DocumentsProvider() {
    private val top get() = File(context!!.filesDir, "picked")
    private fun file(id: String) = if (id == ROOT) top else File(top, id)
    private fun id(f: File) = if (f == top) ROOT else f.relativeTo(top).path

    override fun onCreate() = true

    override fun queryRoots(projection: Array<String>?): Cursor = MatrixCursor(projection ?: arrayOf(Root.COLUMN_ROOT_ID))

    override fun queryDocument(documentId: String, projection: Array<String>?): Cursor =
        MatrixCursor(projection ?: ALL).also { add(it, file(documentId)) }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<String>?, sortOrder: String?): Cursor =
        MatrixCursor(projection ?: ALL).also { c -> file(parentDocumentId).listFiles().orEmpty().forEach { add(c, it) } }

    private fun add(c: MatrixCursor, f: File) {
        if (!f.exists()) throw FileNotFoundException(f.path)
        c.addRow(
            c.columnNames.map {
                when (it) {
                    Document.COLUMN_DOCUMENT_ID -> id(f)
                    Document.COLUMN_DISPLAY_NAME -> f.name
                    Document.COLUMN_SIZE -> f.length()
                    Document.COLUMN_LAST_MODIFIED -> f.lastModified()
                    Document.COLUMN_MIME_TYPE -> if (f.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
                    else -> null
                }
            },
        )
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(documentId), ParcelFileDescriptor.parseMode(mode))

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val f = File(file(parentDocumentId), displayName)
        if (mimeType == Document.MIME_TYPE_DIR) f.mkdirs() else f.createNewFile()
        return id(f)
    }

    override fun deleteDocument(documentId: String) {
        file(documentId).deleteRecursively()
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String) = file(documentId).startsWith(file(parentDocumentId))

    companion object {
        const val ROOT = "root"
        private val ALL = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_MIME_TYPE,
        )
    }
}
