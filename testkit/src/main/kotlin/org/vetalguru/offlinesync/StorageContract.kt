package org.vetalguru.offlinesync

import kotlin.random.Random
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue

/** What docs/storages.md asks of a [Storage], tried on an empty one. */
object StorageContract {
    private const val DIR = "11111111-1111-4111-8111-111111111111"
    private const val BIG = 5_000_000

    /** [openDb] gives a new empty database. */
    fun check(s: Storage, openDb: () -> Db) {
        files(s)
        twoDevices(s, openDb)
    }

    private fun files(s: Storage) {
        assertEquals(emptyList<Storage.Entry>(), s.list(""))
        assertEquals(emptyList<Storage.Entry>(), s.list("$DIR/log"))
        assertThrows(StorageException.NotFound::class.java) { s.read("$DIR/log/none") }
        s.delete("$DIR/log/none")

        val every = ByteArray(1000) { it.toByte() }
        val big = Random(1).nextBytes(BIG)
        s.write("$DIR/log/0123456789abcdef-1-2-89abcdef.chg", every)
        s.write("$DIR/log/big", big)
        s.write("$DIR/empty", ByteArray(0))
        assertArrayEquals(every, s.read("$DIR/log/0123456789abcdef-1-2-89abcdef.chg"))
        assertArrayEquals(big, s.read("$DIR/log/big"))
        assertEquals(0, s.read("$DIR/empty").size)

        assertEquals(
            mapOf("0123456789abcdef-1-2-89abcdef.chg" to 1000L, "big" to BIG.toLong()),
            s.list("$DIR/log").associate {
                it.name to
                    it.size
            },
        )
        assertEquals(mapOf("log" to true, "empty" to false), s.list(DIR).associate { it.name to it.folder })
        assertEquals(listOf(DIR), s.list("").map { it.name })
        s.list("$DIR/log").mapNotNull { it.modified }.forEach { assertTrue("$it", it > RecordStore.MIN_TIME) }

        // A shorter file in place of a longer one leaves nothing of it.
        s.write("$DIR/log/big", every)
        assertArrayEquals(every, s.read("$DIR/log/big"))

        listOf("log/big", "log/0123456789abcdef-1-2-89abcdef.chg", "empty").forEach { s.delete("$DIR/$it") }
        s.delete("$DIR/log/big")
        assertEquals(emptyList<Storage.Entry>(), s.list("$DIR/log"))
    }

    private fun twoDevices(s: Storage, openDb: () -> Db) {
        val space = "22222222-2222-4222-8222-222222222222"
        val secret = SpaceFolder.create(s, space, "contract")
        assertEquals(space, SpaceFolder.find(s, "contract", secret))
        openDb().use { one ->
            openDb().use { two ->
                val stores = listOf(one, two).map { db -> RecordStore(db).also { it.openSpace("home", space) } }
                val syncs = stores.map { FolderSync(s, it, space, secret, limits = FolderSync.Limits(changeFiles = 2)) }
                for (round in 1..4) {
                    stores.forEachIndexed { i, st ->
                        st.save(Draft(space, "note", "$i-$round", JsonObject(mapOf("n" to JsonPrimitive(round)))))
                    }
                    syncs.forEach { it.sync() }
                }
                assertEquals(1, syncs.first().sync().received)
                assertEquals(8, stores.first().all().size)
                assertEquals(stores.first().all(), stores.last().all())
            }
        }
    }
}
