package eu.clearrec.app

import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class BatchTest {
    private val tried = mutableListOf<Int>()

    /** Of 1 to 5, 2 fails. */
    private fun run(error: StorageError) = runBlocking {
        tried.clear()
        inTurn((1..5).toList()) {
            tried += it
            if (it == 2) throw StorageException(error)
            it * 10
        }
    }

    @Test
    fun whatConcernsAllEndsTheRunAndTheRestCountsAsFailed() {
        for (error in listOf(StorageError.STORAGE_FULL, StorageError.LOCATION_GONE)) {
            val batch = run(error)
            assertEquals(listOf(1, 2), tried)
            assertEquals(listOf(10), batch.done)
            assertEquals(Notice.SomeFailed(4, 5, error), batch.failure)
        }
    }

    @Test
    fun whatConcernsOneDoesNotKeepTheOthers() {
        val single = listOf(
            StorageError.NOT_FOUND, StorageError.IN_USE, StorageError.NO_ACCESS, StorageError.CANNOT_RENAME,
            StorageError.FAILED,
        )
        for (error in single) {
            val batch = run(error)
            assertEquals(listOf(10, 30, 40, 50), batch.done)
            assertEquals(Notice.SomeFailed(1, 5, error), batch.failure)
        }
    }

    @Test
    fun aSingleOneJustFails() {
        assertThrows(StorageException::class.java) {
            runBlocking { inTurn(listOf(1)) { throw StorageException(StorageError.NOT_FOUND) } }
        }
    }

    @Test
    fun withoutTroubleThereIsNothingToTell() = runBlocking {
        val batch = inTurn(listOf(1, 2)) { it }
        assertEquals(listOf(1, 2), batch.done)
        assertNull(batch.failure)
    }
}
