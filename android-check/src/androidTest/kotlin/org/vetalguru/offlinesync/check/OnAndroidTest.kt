package org.vetalguru.offlinesync.check

import android.content.Context
import android.provider.DocumentsContract
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.vetalguru.offlinesync.Db
import org.vetalguru.offlinesync.Draft
import org.vetalguru.offlinesync.LocalFolder
import org.vetalguru.offlinesync.RecordStore
import org.vetalguru.offlinesync.StorageContract
import org.vetalguru.offlinesync.android.AndroidDb
import org.vetalguru.offlinesync.android.SafFolder
import org.vetalguru.offlinesync.smb.SmbFolder
import org.vetalguru.offlinesync.webdav.WebDav

/** Everything that differs on a phone: its SQLite, its files, its XML and cryptography, and the network libraries. */
class OnAndroidTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val settings = InstrumentationRegistry.getArguments()

    private fun phoneDb(): Db = AndroidDb.open(context, "${UUID.randomUUID()}.db")

    private fun roomDb(): Db = SupportDb(
        FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name("${UUID.randomUUID()}.db").callback(
                object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                },
            ).build(),
        ).writableDatabase,
    )

    private fun emptyDir(name: String) = File(context.filesDir, name).also {
        it.deleteRecursively()
        it.mkdirs()
    }

    @Test
    fun aFolderOfThePhone() = StorageContract.check(LocalFolder(emptyDir("local").toPath()), ::phoneDb)

    @Test
    fun aPickedFolderAndRoomsDatabase() {
        emptyDir("picked")
        val tree = DocumentsContract.buildTreeDocumentUri("org.vetalguru.offlinesync.check.folder", FolderProvider.ROOT)
        StorageContract.check(SafFolder(context.contentResolver, tree), ::roomDb)
    }

    @Test
    fun webDav() {
        val url = settings.getString("webdav")
        assumeNotNull(url)
        StorageContract.check(WebDav(url!!, "sync", "sync-password", allowHttp = true), ::phoneDb)
    }

    @Test
    fun smb() {
        val port = settings.getString("smb")
        assumeNotNull(port)
        SmbFolder("10.0.2.2", "share", "contract", "syncuser", "sync-password", port = port!!.toInt()).use {
            StorageContract.check(it, ::phoneDb)
        }
    }

    @Test
    fun aChangeIsSavedWithTheAppsOwnOrNotAtAll() {
        for (db in listOf(phoneDb(), roomDb())) {
            db.exec("CREATE TABLE app (x TEXT NOT NULL)")
            val store = RecordStore(db, linked = setOf("tx"))
            val spaces = listOf("home", "mine").map { store.openSpace(it).id }
            val drafts = spaces.map { Draft(it, "tx", "t", JsonObject(mapOf("n" to JsonPrimitive(1)))) }
            assertThrows(IllegalStateException::class.java) {
                db.transaction {
                    db.exec("INSERT INTO app (x) VALUES (?)", "one")
                    store.save(drafts)
                    error("the app changed its mind")
                }
            }
            assertEquals(0, store.all(deleted = null).size + db.query("SELECT x FROM app") { it.text(0) }.size)
            store.save(drafts)
            store.save(drafts.take(1))
            assertEquals(listOf(spaces.first()), store.all().map { it.space })
        }
    }
}
