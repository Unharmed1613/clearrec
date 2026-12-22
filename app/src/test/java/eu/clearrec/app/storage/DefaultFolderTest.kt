package eu.clearrec.app.storage

import org.junit.Assert.assertEquals
import org.junit.Test

class DefaultFolderTest {
    private fun parent(sdk: Int, vararg existing: String) = defaultParent(sdk) { it in existing }

    @Test
    fun untilAndroid11ItIsMusic() {
        assertEquals("Music", parent(26))
        assertEquals("Music", parent(30, "Recordings"))
    }

    @Test
    fun sinceAndroid12ItIsRecordings() {
        assertEquals("Recordings", parent(31))
        assertEquals("Recordings", parent(36, "Recordings"))
        assertEquals("Recordings", parent(36, "Recordings", "Music"))
    }

    /** Android was updated, and the recordings are where they always were. */
    @Test
    fun anExistingFolderInMusicStaysTheDefault() = assertEquals("Music", parent(31, "Music"))
}
