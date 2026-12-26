package org.vetalguru.offlinesync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.vetalguru.offlinesync.jdbc.JdbcDb

class RecordStoreTest {
    private val clock = Clock()
    private val db = JdbcDb.inMemory()
    private val table = mutableMapOf<Key, Record>()
    private val projection = object : Projection {
        override fun put(records: List<Record>) = records.forEach { table[it.key] = it }
        override fun remove(keys: List<Key>) = keys.forEach { table -= it }
    }
    private var ids = 0
    private val store = RecordStore(db, setOf("tx"), projection, { clock.now }, { "id-${ids++}" }).apply {
        openSpace("home", HOME)
        openSpace("mine", MINE)
    }

    private fun note(id: String, text: String, deleted: Boolean = false) = Draft(HOME, "note", id, body(text), deleted)
    private fun tx(id: String, text: String, vararg spaces: String) = spaces.map { Draft(it, "tx", id, body(text)) }
    private fun other(space: String, kind: String, id: String, text: String, at: Long, by: String = "other", base: Stamp? = null, parts: List<String> = emptyList(), deleted: Boolean = false) = Record(space, kind, id, body(text), Stamp(at, by), deleted, base, parts)

    @Test
    fun aChangeIsNeverOlderThanWhatItReplaces() {
        val first = store.save(note("a", "one"))
        clock.now -= 3_600_000
        val second = store.save(note("a", "two"))
        assertEquals(first.stamp.at + 1, second.stamp.at)
        assertEquals(first.stamp, second.base)
        clock.now = 0 // the clock lost its date
        assertEquals(RecordStore.MIN_TIME, store.save(note("b", "one")).stamp.at)
    }

    @Test
    fun theProjectionFollowsEveryChange() {
        store.save(note("a", "one"))
        store.save(tx("t", "shop", HOME, MINE))
        store.merge(listOf(other(HOME, "note", "a", "theirs", clock.now + 5)), "folder:x")
        assertEquals("theirs", table[Key(HOME, "note", "a")]!!.text)
        store.moveSpace("mine", "33333333-3333-4333-8333-333333333333")
        assertEquals(store.all(deleted = null).associateBy { it.key }, table)
    }

    @Test
    fun aFailedSaveChangesNothing() {
        assertThrows(IllegalStateException::class.java) { store.save(listOf(note("a", "x"), Draft("nowhere", "note", "b", body("y")))) }
        assertThrows(IllegalStateException::class.java) { store.save(listOf(note("a", "x"), note("a", "y"))) }
        assertTrue(store.all(deleted = null).isEmpty() && table.isEmpty())
    }

    @Test
    fun aHalfGivenUpIsDeleted() {
        store.save(tx("t", "both", HOME, MINE))
        store.save(tx("t", "mine only", MINE))
        assertEquals(listOf(MINE), store.all(kind = "tx").map { it.space })
        assertEquals(1, store.all(kind = "tx", deleted = null).map { it.stamp }.distinct().size)
    }

    @Test
    fun anOperationComesWholeOrNotAtAll() {
        store.save(tx("t", "v1", HOME, MINE))
        val at = clock.now + 10
        val parts = listOf(HOME, MINE)
        store.merge(listOf(other(HOME, "tx", "t", "v2", at, parts = parts)), "folder:h")
        assertEquals(listOf("v1", "v1"), store.all(kind = "tx").map { it.text })
        assertEquals(1, store.waiting)
        store.merge(listOf(other(MINE, "tx", "t", "v2", at, parts = parts)), "folder:m")
        assertEquals(listOf("v2", "v2"), store.all(kind = "tx").map { it.text })
        assertEquals(0, store.waiting)
    }

    @Test
    fun anOperationWithAnUnseenHalfIsReadOnly() {
        store.merge(listOf(other(HOME, "tx", "t", "theirs", clock.now, parts = listOf(HOME, "their own"))), "folder:h")
        assertEquals("theirs", store.all(kind = "tx").single().text)
        assertThrows(UnseenPartException::class.java) { store.save(tx("t", "mine", HOME)) }
    }

    @Test
    fun aChangeThatLostUnseenIsKept() {
        val first = store.save(note("a", "one"))
        clock.now += 1000
        val mine = store.save(note("a", "mine"))
        store.merge(listOf(other(HOME, "note", "a", "theirs", clock.now + 1000, base = first.stamp)), "folder:h")
        assertEquals("theirs", store.get(Key(HOME, "note", "a"))!!.text)
        assertEquals(listOf(mine.stamp), store.conflicts().map { it.lost.stamp })
        // A later version made from the winner is no conflict.
        store.merge(listOf(other(HOME, "note", "a", "again", clock.now + 2000, base = Stamp(clock.now + 1000, "other"))), "folder:h")
        store.conflicts().single().let(store::dismiss)
        assertTrue(store.conflicts().isEmpty())
    }

    @Test
    fun conflictsDoNotPileUp() {
        val old = Stamp(clock.now - 1, "x")
        for (i in 1..520) {
            clock.now += 10
            store.save(note("n$i", "mine"))
            store.merge(listOf(other(HOME, "note", "n$i", "theirs", clock.now + 5, base = old)), "folder:h")
        }
        assertTrue(store.conflicts().size in 500..501)
    }

    @Test
    fun startingRecordsOfTwoDevicesAreTheSame() {
        store.seed(listOf(note("food", "Food")))
        store.save(note("food", "My food"))
        store.seed(listOf(note("food", "Food")))
        assertEquals("My food", store.get(Key(HOME, "note", "food"))!!.text)
        store.merge(listOf(other(HOME, "note", "food", "Food", RecordStore.MIN_TIME, "starter")), "folder:h")
        assertEquals("My food", store.get(Key(HOME, "note", "food"))!!.text)
    }

    @Test
    fun aCopyIsLoadedWithoutLosingAnythingNewer() {
        store.save(note("a", "new"))
        val copy = listOf(
            other(HOME, "note", "a", "old", clock.now - 1000),
            other(HOME, "note", "b", "back", clock.now - 1000),
            // A server had left the halves with different stamps.
            other(HOME, "tx", "t", "family", clock.now - 500),
            other(MINE, "tx", "t", "mine", clock.now - 900),
        )
        assertEquals(3, store.load(copy))
        assertEquals(0, store.load(copy))
        assertEquals("new", store.get(Key(HOME, "note", "a"))!!.text)
        assertEquals(2, store.all(kind = "tx").size)
        assertEquals(1, store.all(kind = "tx").map { it.stamp }.distinct().size)
    }

    @Test
    fun aPartGivenUpBeforeTheLastChangeIsLoadedToo() {
        val records = listOf(
            other(HOME, "tx", "t", "both", 100, deleted = true),
            other(MINE, "tx", "t", "mine", 200),
        )
        assertEquals(2, store.load(records))
        assertEquals(records, store.all(deleted = null))
        assertEquals(0, store.waiting)
        assertEquals(0, store.load(records))
        // A device that missed it learns of it.
        assertEquals(setOf(HOME, MINE), store.pending("r", 0, 9).records.map { it.space }.toSet())
    }

    @Test
    fun movingASpaceTakesItsIdAlongEverywhere() {
        store.save(tx("t", "from $MINE", HOME, MINE))
        store.save(Draft(HOME, "person", MINE, body("me")))
        val to = "33333333-3333-4333-8333-333333333333"
        store.moveSpace("mine", to, editId = { if (it == MINE) to else it }) { body(it.toString().replace(MINE, to).substringAfter(":\"").substringBefore("\"")) }
        assertEquals(to, store.space("mine")!!.id)
        assertEquals(setOf(HOME, to), store.all(kind = "tx").map { it.space }.toSet())
        assertEquals("from $to", store.all(kind = "tx").first().text)
        assertEquals(listOf(HOME, to).sorted(), store.all(kind = "tx").first().parts)
        assertEquals("me", store.get(Key(HOME, "person", to))!!.text)
        assertNull(store.get(Key(HOME, "person", MINE)))
    }

    @Test
    fun aDatabaseOfANewerVersionIsLeftAlone() {
        db.exec("UPDATE os_meta SET value = '99' WHERE key = 'schema'")
        assertThrows(IllegalStateException::class.java) { RecordStore(db) }
    }

    @Test
    fun theLibraryWorksInsideTheAppsTransaction() {
        assertThrows(IllegalArgumentException::class.java) {
            db.transaction {
                store.save(note("a", "one"))
                throw IllegalArgumentException("the app changed its mind")
            }
        }
        assertNull(store.get(Key(HOME, "note", "a")))
    }

    @Test
    fun severalChangesAreToldOfOnceAndOnlyWhenTheyAreThere() {
        val told = mutableListOf<Set<Key>>()
        store.onChange = { told += it }
        store.together {
            store.save(note("a", "one"))
            store.save(note("b", "two"))
            assertEquals(0, told.size)
        }
        assertEquals(listOf(setOf(Key(HOME, "note", "a"), Key(HOME, "note", "b"))), told)
        assertThrows(IllegalStateException::class.java) {
            store.together {
                store.save(note("c", "three"))
                error("stop")
            }
        }
        assertEquals(1, told.size)
        store.save(note("c", "three"))
        assertEquals(setOf(Key(HOME, "note", "c")), told.last())
    }
}
