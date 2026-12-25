package org.vetalguru.offlinesync

import java.time.ZoneOffset
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.vetalguru.offlinesync.jdbc.JdbcDb

class LocalFolderTest {
    @get:Rule
    val dir = TemporaryFolder()
    private val folder by lazy { LocalFolder(dir.root.toPath()) }

    @Test
    fun itKeepsWhatStoragesPromise() = StorageContract.check(folder, JdbcDb::inMemory)

    @Test
    fun aFolderThatCannotBeUsedSaysSo() {
        folder.write("file", byteArrayOf(1))
        assertThrows(StorageException::class.java) { folder.write("file/inside", byteArrayOf(1)) }
    }

    @Test
    fun copiesAreWrittenWhenSomethingChangedAndTheNewestStay() {
        val copy = AutoCopy(folder, "app", "12345678-rest", keep = 3, zone = ZoneOffset.UTC)
        val first = copy.run(1_766_656_800_000, null) { "at $it: one" }
        assertEquals("app-auto-12345678-2025-12-25-100000.json", first.written)
        assertNull(copy.run(1_766_656_900_000, first.hash) { "at $it: one" }.written)
        folder.write("app-auto-other-2020-01-01-000000.json", "at 1: theirs".toByteArray())
        for (i in 1..5L) copy.run(1_766_656_800_000 + i * 1000, first.hash) { "at $it: $i" }
        assertEquals(4, folder.list("").size)
        folder.write("app-by-hand.json", "broken".toByteArray())
        assertEquals("5", copy.newest { t -> t.substringAfter(": ").takeIf { it != t && it != "theirs" } }!!.copy)
        assertArrayEquals("at 1766656805000: 5".toByteArray(), folder.read("app-auto-12345678-2025-12-25-100005.json"))
    }
}
