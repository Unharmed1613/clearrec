package eu.clearrec.app.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class ListingTest {
    private val names = String.CASE_INSENSITIVE_ORDER
    private val a = listed("a", date = 1, seconds = 5)
    private val b = listed("B", date = 3, seconds = 0)
    private val c = listed("c", date = 2, seconds = 9)

    private fun listed(name: String, date: Long, seconds: Long) =
        Listed(name, Instant.ofEpochSecond(date), seconds * 1000)

    private fun SortOrder.sort(vararg recordings: Listed) = recordings.sortedWith(comparator(names))

    @Test
    fun dateIsNewestFirst() {
        assertEquals(listOf(b, c, a), SortOrder.DATE.sort(a, b, c))
    }

    /** As in 1.0. */
    @Test
    fun sameDateIsByNameDescending() {
        val other = listed("b", date = 1, seconds = 5)
        assertEquals(listOf(other, a), SortOrder.DATE.sort(a, other))
    }

    @Test
    fun nameIsAlphabetical() {
        assertEquals(listOf(a, b, c), SortOrder.NAME.sort(c, b, a))
    }

    /** Possible in a search, which spans folders. */
    @Test
    fun sameNameIsNewestFirst() {
        val newer = listed("a", date = 4, seconds = 1)
        assertEquals(listOf(newer, a), SortOrder.NAME.sort(a, newer))
    }

    @Test
    fun lengthIsLongestFirstAndUnknownLast() {
        assertEquals(listOf(c, a, b), SortOrder.LENGTH.sort(a, b, c))
    }

    @Test
    fun sameLengthIsByDate() {
        val newer = listed("0", date = 4, seconds = 5)
        assertEquals(listOf(newer, a), SortOrder.LENGTH.sort(a, newer))
    }
}
