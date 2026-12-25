package org.vetalguru.offlinesync

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.vetalguru.offlinesync.MemoryStorage.Fault
import org.vetalguru.offlinesync.jdbc.JdbcDb

/**
 * Random days of several devices with a storage that breaks in every way it
 * can. In the end all devices must show the same, and exactly the newest
 * version of everything that was ever saved. A failure names its seed.
 */
class ConvergenceTest {
    private val limits = FolderSync.Limits(changeFiles = 3, changesInFile = 6)

    @Test
    fun singleRecords() = seeds { Run(it, linked = false, rollback = false) }

    @Test
    fun linkedRecordsInTwoSpaces() = seeds { Run(it, linked = true, rollback = false) }

    @Test
    fun databasesBroughtBackFromAnOldState() = seeds { Run(it, linked = true, rollback = true) }

    private fun seeds(run: (Int) -> Run) {
        val first = System.getenv("SEED")?.toInt()
        val failures = (if (first != null) first..first else 1..SEEDS).toList().parallelStream().map { seed ->
            runCatching { run(seed).use { it.live() } }.exceptionOrNull()?.let { AssertionError("seed $seed: ${it.message}", it) }
        }.filter { it != null }.toList()
        failures.firstOrNull()?.let { throw AssertionError("${failures.size} seeds fail, the first: ${it.message}", it) }
    }

    private inner class Run(seed: Int, private val linked: Boolean, private val rollback: Boolean) : AutoCloseable {
        private val random = Random(seed)
        private val clock = Clock()
        private val storage = MemoryStorage(clock)
        private val secret = SpaceSecret.random()
        private val saved = mutableMapOf<Key, MutableList<Record>>()
        private val both = mapOf("home" to HOME, "mine" to MINE)

        // The last device belongs to somebody else and has only one of the spaces.
        private val roles = listOf(both, both, both, mapOf("home" to HOME))
        private val devices = roles.indices.map { device(it) }.toMutableList()
        private val copies = mutableMapOf<Int, JdbcDb>()

        private fun device(i: Int, db: JdbcDb = JdbcDb.inMemory()) = Device("d$i-${random.nextInt(1_000_000)}", storage, clock, secret, limits, db, skew = SKEWS[i], roles = roles[i])

        override fun close() = devices.forEach { it.db.close() }

        fun live() {
            both.values.forEach { SpaceFolder.create(storage, it, "test", secret) }
            storage.fault = { call, _ -> fault(call) }
            repeat(STEPS) { step() }
            storage.fault = { _, _ -> Fault.NONE }
            // The storage works again, and the waits are over.
            repeat(ROUNDS) {
                clock.now += 2 * 3_600_000
                devices.forEach { it.sync() }
            }
            check()
        }

        private fun step() {
            clock.now += random.nextLong(180_000)
            val i = random.nextInt(devices.size)
            when (random.nextInt(10)) {
                in 0..4 -> edit(devices[i])
                9 -> if (rollback) turnBack(i)
                else -> try {
                    devices[i].sync()
                } catch (_: StorageException) {
                    // The next sync goes on.
                }
            }
        }

        private fun fault(call: String): Fault {
            if (random.nextInt(6) != 0) return Fault.NONE
            return when (call) {
                "write" -> listOf(Fault.OFFLINE, Fault.ANSWER_LOST, Fault.HALF, Fault.HALF_SILENT).random(random)
                "delete" -> listOf(Fault.OFFLINE, Fault.ANSWER_LOST).random(random)
                "list" -> listOf(Fault.OFFLINE, Fault.STALE).random(random)
                else -> Fault.OFFLINE
            }
        }

        private fun edit(d: Device) {
            val spaces = d.store.spaces().map { it.id }
            val kind = if (linked && random.nextBoolean()) "tx" else "note"
            val id = "r${random.nextInt(5)}"
            val into = if (kind == "tx" && random.nextBoolean()) spaces else listOf(spaces.random(random))
            val deleted = random.nextInt(6) == 0
            val records = try {
                d.store.save(into.map { Draft(it, kind, id, body("v${random.nextInt(1000)}"), deleted) })
            } catch (_: UnseenPartException) {
                return
            }
            records.forEach { saved.getOrPut(it.key) { mutableListOf() } += it }
        }

        /** Keeps a copy of the database, or puts an older one in its place, as a restored phone does. */
        private fun turnBack(i: Int) {
            val old = copies.remove(i)
            if (old == null) {
                copies[i] = copy(devices[i].db)
            } else {
                devices[i].db.close()
                devices[i] = device(i, old)
            }
        }

        private fun copy(db: JdbcDb): JdbcDb {
            val to = JdbcDb.inMemory()
            Schema.migrate(to)
            for (t in listOf("os_meta", "os_spaces", "os_records", "os_held", "os_conflicts", "os_state", "os_files", "os_seen", "os_streams", "os_blobs")) {
                to.exec("DELETE FROM $t")
                val cols = db.query("SELECT count(*) FROM pragma_table_info('$t')") { it.long(0).toInt() }.single()
                db.query("SELECT * FROM $t") { r -> List(cols) { c -> r.text(c) } }
                    .forEach { row -> to.exec("INSERT INTO $t VALUES (${row.joinToString { "?" }})", *row.toTypedArray()) }
            }
            return to
        }

        private fun check() {
            for (space in both.values) {
                val views = devices.filter { d -> d.store.spaces().any { it.id == space } }.map { d -> view(d.store, space) }
                for ((i, v) in views.withIndex()) assertEquals("device $i", (views.first() - v.toSet()).joinToString("\n"), (v - views.first().toSet()).joinToString("\n"))
            }
            storage.log().groupBy { it.stream }.values.forEach { assertTrue("too many files", it.size <= limits.changeFiles + 2) }
            // A device that lost its memory between the two spaces leaves half an
            // operation: whoever sees only that space shows it, the others wait
            // until the operation is changed again.
            if (rollback) return
            devices.forEach { assertEquals("waiting parts", 0, it.store.waiting) }
            val seen = devices.first().store
            for ((key, versions) in saved.filterKeys { it.kind == "note" }) assertEquals(shown(versions.max()), shown(seen.get(key)!!))
            for ((id, versions) in saved.values.flatten().filter { it.kind == "tx" }.groupBy { it.id }) {
                val newest = versions.maxOf { it.stamp }
                val expected = versions.filter { it.stamp == newest && !it.deleted }.map { it.key to it.text }.toSet()
                assertEquals(expected, seen.all(kind = "tx").filter { it.id == id }.map { it.key to it.text }.toSet())
            }
        }

        /** All of it, but of linked records only what is there: a device need not know that a part it never saw was deleted. */
        private fun view(s: RecordStore, space: String) = s.all(space, deleted = null)
            .filter { it.kind != "tx" || (!it.deleted && !rollback) }
            .map(::shown)

        private fun shown(r: Record) = "${if (r.space == HOME) "home" else "mine"} ${r.kind} ${r.id} ${r.stamp.at} ${r.stamp.by} ${if (r.deleted) "deleted" else "live"} ${r.text}"
    }

    private companion object {
        val SEEDS = System.getenv("SYNC_SEEDS")?.toInt() ?: 150
        const val STEPS = 60
        const val ROUNDS = 5

        /** Clocks: right, 20 minutes behind, a day ahead, 3 minutes ahead. */
        val SKEWS = listOf(0L, -1_200_000L, 86_400_000L, 180_000L)
    }
}
