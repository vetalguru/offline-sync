package org.vetalguru.offlinesync

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FormatTest {
    private val samples = File("../testdata")
    private val secret = SpaceSecret.parse(File(samples, "code.txt").readText())!!
    private val key = SpaceKey(secret, HOME)
    private val name = LogName("0123456789abcdef", 5, 9, "89abcdef")
    private val records = listOf(
        Record(HOME, "event", "e1", body("Їжа, 120 мл"), Stamp(1_766_656_800_000, "phone")),
        Record(HOME, "tx", "t1", body("groceries"), Stamp(1_766_656_800_001, "laptop"), deleted = true, base = Stamp(1_766_656_700_000, "phone"), parts = listOf(HOME, MINE)),
    )

    /** Files written by 0.1.0 must open forever. */
    @Test
    fun theSampleOpens() {
        val sealed = File(samples, "$name").readBytes()
        assertEquals(records, LogFile.decode(name, HOME, sealed, key))
        assertEquals(File(samples, "blob-name.txt").readText().trim(), key.blobName(ByteArray(0).sha256()))
    }

    @Test
    fun aFileOpensOnlyWholeUnderItsNameInItsSpace() {
        val sealed = LogFile.encode(name, HOME, "phone", records, key)
        assertEquals(records, LogFile.decode(name, HOME, sealed, key))
        for (n in 0 until sealed.size) assertNull(LogFile.decode(name, HOME, sealed.copyOf(n), key))
        assertNull(LogFile.decode(name.copy(last = 10), HOME, sealed, key))
        assertNull(LogFile.decode(name, HOME, sealed, SpaceKey(secret, MINE)))
        assertNull(LogFile.decode(name, HOME, sealed, SpaceKey(SpaceSecret.random(), HOME)))
        assertNotEquals(sealed.toList(), LogFile.encode(name, HOME, "phone", records, key).toList())
    }

    @Test
    fun aFileThatIsSealedRightButHoldsNonsenseIsBroken() {
        assertNull(LogFile.decode(name, HOME, key.seal("$name", "not packed".toByteArray()), key))
    }

    @Test
    fun namesReadAsTheyAreWritten() {
        for (n in listOf(name, LogName("0123456789abcdef", null, 9, "89abcdef"))) assertEquals(n, LogName.parse("$n"))
        assertNull(LogName.parse("../$name"))
    }

    @Test
    fun aCodeIsForgivingToReadAndStrictToCheck() {
        repeat(200) {
            val s = SpaceSecret.random()
            assertEquals(7 * 4 + 6, s.code.length)
            assertArrayEquals(s.bytes, SpaceSecret.parse(s.code.lowercase().replace('0', 'o').replace('1', 'l').replace("-", " "))!!.bytes)
        }
        assertNull(SpaceSecret.parse(secret.code.dropLast(1)))
        assertNull(SpaceSecret.parse(""))
        // One wrong character: 12 bits of check miss 1 in 4096.
        val wrong = secret.code.indices.filter { secret.code[it] != '-' }.count { i ->
            SpaceSecret.parse(secret.code.replaceRange(i, i + 1, if (secret.code[i] == '7') "8" else "7")) != null
        }
        assertEquals(0, wrong)
        assertEquals("SpaceSecret", secret.toString())
    }
}
