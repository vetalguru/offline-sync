package org.vetalguru.offlinesync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Against a server that decides as babylog's and moneylog's do. */
class ServerSyncTest {
    private val clock = Clock()
    private val folder = MemoryStorage(clock)
    private val secret = SpaceSecret.random()
    private val server = FakeServer(clock)
    private val both = mapOf("home" to HOME, "mine" to MINE)

    private fun device(name: String, skew: Long = 0) = Device(name, folder, clock, secret, skew = skew, roles = both)
    private fun Device.toServer() = ServerSync(store, server, "s", batch = 3)

    @Test
    fun twoDevicesMeet() {
        val a = device("a")
        val b = device("b")
        repeat(10) { a.note("a$it", "a") }
        b.note("a3", "b")
        clock.now += 10
        a.note("a3", "later")
        val sync = a.toServer()
        assertTrue(sync.unsent > 0)
        sync.sync()
        assertEquals(0, sync.unsent)
        b.toServer().sync()
        assertEquals(a.notes(), b.notes())
        assertEquals("later", b.text("a3"))
        // Nothing goes back and forth.
        assertEquals(ServerSync.Report(1, 0, 0), sync.sync())
    }

    @Test
    fun bothHalvesAreAlwaysInOnePush() {
        val a = device("a")
        a.note("x", "1")
        a.note("y", "2")
        a.store.save(listOf(Draft(HOME, "tx", "t", body("t")), Draft(MINE, "tx", "t", body("t"))))
        a.toServer().sync()
        assertEquals(2, server.records.keys.count { it.kind == "tx" })
    }

    @Test
    fun aRefusedPushStaysPendingAndADroppedRecordGoes() {
        val a = device("a")
        a.note("x", "1")
        server.down = true
        assertThrows(StorageException.Offline::class.java) { a.toServer().sync() }
        assertTrue(a.toServer().unsent > 0)
        server.down = false
        server.drop = "x"
        a.toServer().sync()
        assertEquals(emptyMap<String, String>(), a.notes())
    }

    @Test
    fun aRecordFromTheFutureIsBroughtBackBeforeAPush() {
        val a = device("a", skew = 3 * 86_400_000L)
        a.note("x", "future")
        val fixed = Device("a", folder, clock, secret, db = a.db, roles = both)
        ServerSync(fixed.store, server, "s").sync()
        assertEquals("future", server.records[Key(HOME, "note", "x")]!!.text)
    }

    @Test
    fun fromAFolderToAServerAndBackWithoutDoubles() {
        both.values.forEach { SpaceFolder.create(folder, it, "test", secret) }
        val a = device("a")
        val b = device("b")
        a.note("one", "a")
        b.note("two", "b")
        a.store.save(listOf(Draft(HOME, "tx", "t", body("t")), Draft(MINE, "tx", "t", body("t"))))
        repeat(2) { listOf(a, b).forEach { it.sync() } }

        // Both move to the server.
        a.toServer().sync()
        b.toServer().sync()
        clock.now += 1000
        b.note("one", "edited")
        // The server lets a family half be edited alone.
        server.put(b.store.get(Key(HOME, "tx", "t"))!!.copy(stamp = Stamp(clock.now, "web"), body = body("web")))
        repeat(2) { listOf(a, b).forEach { it.toServer().sync() } }
        assertEquals(a.notes(), b.notes())

        // And back to the folder.
        val files = folder.files.size
        repeat(3) { listOf(a, b).forEach { it.sync() } }
        val c = device("c")
        c.sync()
        assertEquals(mapOf("one" to "edited", "two" to "b"), c.notes())
        assertEquals(listOf("web", "t"), c.store.all(kind = "tx").map { it.text })
        assertTrue(folder.files.size > files)
        assertEquals(0, c.store.waiting)
    }

    private class FakeServer(private val clock: Clock) : SyncServer {
        val records = LinkedHashMap<Key, Record>()
        private val seq = mutableMapOf<Key, Long>()
        private var next = 1L
        var down = false
        var drop: String? = null

        fun put(r: Record) {
            records[r.key] = r.copy(base = null, parts = emptyList())
            seq[r.key] = next++
        }

        override fun exchange(cursor: Long, changes: List<Record>): SyncServer.Answer {
            if (down) throw StorageException.Offline("down")
            check(changes.none { it.stamp.at > clock.now + 86_400_000 }) { "updated_at is in the future" }
            for (t in changes.filter { it.kind == "tx" }) check(changes.count { it.kind == "tx" && it.id == t.id } == 2) { "the other half is missing" }
            val dropped = changes.filter { it.id == drop }.map { it.key }
            changes.filter { it.id != drop && (records[it.key]?.stamp ?: Stamp(0, "")) < it.stamp }.forEach(::put)
            val news = records.values.filter { seq.getValue(it.key) > cursor }.sortedBy { seq.getValue(it.key) }
            val page = news.take(4)
            val lost = changes.mapNotNull { records[it.key] }.filter { it !in page }
            return SyncServer.Answer(page.lastOrNull()?.let { seq.getValue(it.key) } ?: cursor, news.size > page.size, page + lost, dropped)
        }
    }
}
