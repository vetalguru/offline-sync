package org.vetalguru.offlinesync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.vetalguru.offlinesync.MemoryStorage.Fault

class FolderSyncTest {
    private val clock = Clock()
    private val storage = MemoryStorage(clock)
    private val secret = SpaceSecret.random()
    private val limits = FolderSync.Limits(changeFiles = 3, changesInFile = 5)

    private fun device(name: String, blobs: Blobs? = null, skew: Long = 0) = Device(name, storage, clock, secret, limits, skew = skew, blobs = blobs)
    private fun faultOn(call: String, fault: Fault, times: Int = 1) {
        var left = times
        storage.fault = { c, _ -> if (c == call && left-- > 0) fault else Fault.NONE }
    }

    @Before
    fun create() {
        SpaceFolder.create(storage, HOME, "test", secret)
    }

    @Test
    fun aNewDeviceGetsEverythingByTheCode() {
        val a = device("a")
        repeat(20) { a.note("n$it", "v$it") }
        a.sync()
        val typed = SpaceSecret.parse(secret.code.lowercase().replace("-", " "))!!
        assertEquals(HOME, SpaceFolder.find(storage, "test", typed))
        assertEquals(null, SpaceFolder.find(storage, "other app", typed))
        assertEquals(null, SpaceFolder.find(storage, "test", SpaceSecret.random()))
        val b = device("b")
        assertEquals(20, b.sync().received)
        assertEquals(a.notes(), b.notes())
        // What came from the folder is not sent back.
        assertEquals(1, storage.log().size)
    }

    @Test
    fun aSpaceCanBeLookedAtWithoutJoiningIt() {
        val a = device("a")
        a.note("a", "1")
        a.sync()
        a.note("a", "2")
        a.sync()
        val files = storage.files.toMap()
        assertEquals(listOf("2"), SpaceFolder.look(storage, HOME, secret).map { it.text })
        assertThrows(WrongKeyException::class.java) { SpaceFolder.look(storage, HOME, SpaceSecret.random()) }
        assertEquals(files, storage.files)
    }

    @Test
    fun aSyncWithNothingNewWritesNothing() {
        val a = device("a")
        a.note("a", "1")
        assertTrue(a.syncs.single().unsent > 0)
        assertEquals(1, a.sync().sent)
        val files = storage.files.toMap()
        repeat(3) { assertEquals(0, a.sync().sent) }
        assertEquals(files, storage.files)
        assertEquals(0, a.syncs.single().unsent)
    }

    @Test
    fun changeFilesBecomeASnapshot() {
        val a = device("a")
        val b = device("b")
        repeat(10) {
            a.note("n", "v$it")
            a.note("m$it", "v")
            a.sync()
            if (it == 1) b.sync()
        }
        assertTrue(storage.log().size <= limits.changeFiles + 1)
        assertEquals(1, storage.log().count { it.isSnapshot })
        b.sync()
        assertEquals(a.notes(), b.notes())
    }

    @Test
    fun theSpaceSurvivesTheLossOfADevicesFiles() {
        val a = device("a")
        val b = device("b")
        a.note("from a", "1")
        a.sync()
        b.note("from b", "1")
        b.sync()
        storage.files.keys.filter { "/log/" in it }.forEach { storage.files.remove(it) }
        clock.now += 3_600_000
        b.sync()
        assertEquals(b.notes(), device("c").also { it.sync() }.notes())
        assertEquals(2, b.notes().size)
    }

    @Test
    fun halfAFileIsNotReadAndIsMadeGood() {
        val a = device("a")
        val b = device("b")
        a.note("n", "1")
        faultOn("write", Fault.HALF_SILENT)
        a.sync()
        assertEquals(emptyMap<String, String>(), b.notes())
        a.sync()
        b.sync()
        assertEquals("1", b.text("n"))
    }

    @Test
    fun aDamagedFileIsReportedAndNotReadAgainAtOnce() {
        val a = device("a")
        a.note("n", "1")
        a.sync()
        val path = storage.files.keys.single { "/log/" in it }
        val good = storage.files.getValue(path)
        storage.files[path] = MemoryStorage.File(good.bytes.clone().also { it[30] = (it[30] + 1).toByte() }, good.at)
        val b = device("b")
        assertEquals(1, b.sync().broken.size)
        var reads = 0
        storage.fault = { c, p -> Fault.NONE.also { if (c == "read" && "/log/" in p) reads++ } }
        assertEquals(1, b.sync().broken.size)
        assertEquals(0, reads)
        storage.files[path] = good
        clock.now += limits.retryBrokenMs + 1
        assertEquals(0, b.sync().broken.size)
        assertEquals("1", b.text("n"))
    }

    @Test
    fun aLostAnswerDoesNotMakeASecondFile() {
        val a = device("a")
        a.note("n", "1")
        faultOn("write", Fault.ANSWER_LOST)
        assertThrows(StorageException.Offline::class.java) { a.sync() }
        assertEquals(0, a.sync().sent)
        assertEquals(1, storage.log().size)
    }

    @Test
    fun aCopiedDatabaseGetsANameOfItsOwn() {
        val a = device("a")
        a.note("n", "1")
        a.sync()
        val id = a.store.deviceId
        // As a second phone with the same data would do.
        storage.write("$HOME/log/${storage.log().single().copy(random = "00000000", last = 9)}", byteArrayOf(1))
        a.note("n", "2")
        a.sync()
        assertNotEquals(id, a.store.deviceId)
        assertEquals("2", device("b").also { it.sync() }.text("n"))
    }

    @Test
    fun anEmptyFolderIsNotTakenForAnEmptySpace() {
        val a = device("a")
        a.note("n", "1")
        a.sync()
        val before = storage.files.toMap()
        storage.files.clear()
        assertThrows(SpaceMissingException::class.java) { a.sync() }
        assertTrue(storage.files.isEmpty())
        // The share is back.
        storage.files.putAll(before)
        a.sync()
        assertEquals(before, storage.files)
        // Or the person says: start again here.
        storage.files.clear()
        SpaceFolder.create(storage, HOME, "test", secret)
        clock.now += 3_600_000
        a.sync()
        assertEquals("1", device("b").also { it.sync() }.text("n"))
    }

    @Test
    fun anotherCodeOpensNothingAndChangesNothing() {
        val wrong = Device("w", storage, clock, SpaceSecret.random())
        wrong.note("n", "1")
        assertThrows(WrongKeyException::class.java) { wrong.sync() }
        assertThrows(WrongKeyException::class.java) { SpaceFolder.create(storage, HOME, "test", SpaceSecret.random()) }
        assertEquals(1, storage.files.size)
    }

    @Test
    fun aNewerFormatStopsBeforeWriting() {
        val a = device("a")
        a.note("n", "1")
        storage.write("$HOME/log/0123456789abcdef-1-1-01234567.chg", "OSYN".toByteArray() + 2 + ByteArray(50))
        assertThrows(NewerFormatException::class.java) { a.sync() }
        assertEquals(2, storage.files.size)
        storage.files.keys.removeIf { "/log/" in it }
        storage.files["$HOME/space.json"] = storage.files.getValue("$HOME/space.json").let {
            MemoryStorage.File(it.bytes.decodeToString().replace("\"version\":1", "\"version\":2").toByteArray(), it.at)
        }
        assertThrows(NewerFormatException::class.java) { a.sync() }
    }

    @Test
    fun filesOfOthersAreIgnored() {
        listOf("0123456789abcdef-1-1-01234567 (conflicted copy).chg", ".sync.tmp", "Thumbs.db", "0123456789ABCDEF-1-1-01234567.chg")
            .forEach { storage.write("$HOME/log/$it", byteArrayOf(1)) }
        assertEquals(emptyList<String>(), device("a").sync().broken)
    }

    @Test
    fun aWrongClockShowsInTheReport() {
        val a = device("a", skew = -7_200_000)
        a.note("n", "1")
        assertEquals(7_200_000, a.sync().clockSkewMs)
    }

    @Test
    fun theStorageSeesNoContent() {
        val a = device("a")
        a.note("secret-id", "secret-text")
        a.sync()
        for ((path, file) in storage.files) assertFalse(path, "secret" in path || "secret" in String(file.bytes, Charsets.ISO_8859_1))
    }

    @Test
    fun forgettingAFolderKeepsTheRecords() {
        val a = device("a")
        a.note("n", "1")
        a.sync()
        a.syncs.single().forget()
        assertEquals("1", a.text("n"))
        a.sync()
        assertEquals("1", device("b").also { it.sync() }.text("n"))
    }

    // --- Photos -----------------------------------------------------------

    private class Photos : Blobs {
        val files = mutableMapOf<String, ByteArray>()
        override val kinds = setOf("note")
        override fun refs(record: Record) = record.text.takeIf { it.startsWith("photo ") }?.split(' ')?.let { listOf(BlobRef(it[1], it[2].toLong())) }.orEmpty()
        override fun has(sha256: String) = sha256 in files
        override fun read(sha256: String) = files.getValue(sha256)
        override fun write(sha256: String, bytes: ByteArray) {
            files[sha256] = bytes
        }

        fun add(text: String): String = text.toByteArray().let { "photo ${it.sha256()} ${it.size}".also { _ -> files[it.sha256()] = it } }
    }

    private fun blobs() = storage.files.keys.filter { "/blobs/" in it }

    @Test
    fun photosTravelWithTheirRecords() {
        val (pa, pb) = Photos() to Photos()
        val (a, b) = device("a", pa) to device("b", pb)
        a.note("n", pa.add("picture"))
        a.note("same", pa.add("picture"))
        assertEquals(1, a.sync().blobsSent)
        assertEquals(1, b.sync().blobsReceived)
        assertEquals(pa.files.keys, pb.files.keys)
        assertEquals(0, b.sync().blobsSent)
        assertEquals(1, blobs().size)
    }

    @Test
    fun aHalfWrittenPhotoIsRepairedByWhoeverHasIt() {
        val (pa, pb, pc) = Triple(Photos(), Photos(), Photos())
        val (a, b, c) = Triple(device("a", pa), device("b", pb), device("c", pc))
        a.note("n", pa.add("picture"))
        storage.fault = { call, path -> if (call == "write" && "/blobs/" in path) Fault.HALF_SILENT else Fault.NONE }
        a.sync()
        assertEquals(1, b.sync().blobsMissing)
        storage.fault = { _, _ -> Fault.NONE }
        pc.add("picture")
        c.sync()
        assertEquals(1, b.sync().blobsReceived)
        assertEquals(1, pb.files.size)
    }

    @Test
    fun aPhotoGoesAMonthAfterItsRecord() {
        val photos = Photos()
        val a = device("a", photos)
        a.note("n", photos.add("picture"))
        a.sync()
        val draft = a.store.all().single().let { Draft(it.space, it.kind, it.id, it.body, deleted = true) }
        a.store.save(draft)
        a.sync()
        assertEquals(1, blobs().size)
        clock.now += limits.keepDeletedBlobsMs + 1000
        a.sync()
        assertEquals(0, blobs().size)
        // Brought back: it is sent again.
        a.store.save(draft.copy(deleted = false))
        a.sync()
        assertEquals(1, blobs().size)
    }
}
