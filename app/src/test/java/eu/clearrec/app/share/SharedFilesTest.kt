package eu.clearrec.app.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Duration
import java.time.Instant

class SharedFilesTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private var now = Instant.parse("2026-12-24T12:00:00Z")
    private val dir by lazy { File(temporary.root, "shared") }
    private val files by lazy { SharedFiles(dir) { now } }

    private fun batchOf(vararg names: String) = files.newBatch(names.toList()).onEach { it.writeText("audio") }

    @Test
    fun equalNamesDoNotClash() {
        val batch = files.newBatch(listOf("a", "a"))
        assertEquals(2, batch.toSet().size)
        assertEquals(listOf("a.m4a", "a.m4a"), batch.map { it.name })
        for (file in batch) {
            assertFalse(file.exists())
            file.writeText("audio")
        }
    }

    @Test
    fun aBatchStaysForADay() {
        val batch = batchOf("a", "b")
        now += Duration.ofHours(23)
        files.purge()
        assertTrue(batch.all { it.exists() })
        now += Duration.ofMinutes(61)
        files.purge()
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test
    fun aNewBatchMakesRoomFirst() {
        val old = batchOf("a")
        now += Duration.ofHours(25)
        val new = batchOf("a")
        assertFalse(old.single().exists())
        assertTrue(new.single().exists())
    }

    /** The clock may have been wrong when it was made. */
    @Test
    fun aBatchFromTheFutureDoesNotStayForever() {
        val batch = batchOf("a")
        now -= Duration.ofHours(1)
        files.purge()
        assertTrue(batch.single().exists())
        now -= Duration.ofDays(1)
        files.purge()
        assertFalse(batch.single().exists())
    }

    @Test
    fun onlyTheWholeBatchIsDiscarded() {
        val batch = batchOf("a", "b")
        val other = batchOf("a")
        files.discard(batch)
        assertEquals(1, dir.list()!!.size)
        assertTrue(other.single().exists())
        files.discard(emptyList())
        assertTrue(other.single().exists())
    }

    @Test
    fun withoutAnyBatchThereIsNothingToPurge() = files.purge()
}
