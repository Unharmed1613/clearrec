package eu.clearrec.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FolderPathTest {
    @Test
    fun textRoundTrip() {
        for (path in listOf(FolderPath.ROOT, FolderPath("a"), FolderPath("a b", "Größe 🎤"))) {
            assertEquals(path, FolderPath.parse(path.toString()))
        }
    }

    @Test
    fun followsARenamedFolder() {
        val from = FolderPath("a", "b")
        val to = FolderPath("a", "c")
        assertEquals(to, from.rebased(from, to))
        assertEquals(FolderPath("a", "c", "d"), FolderPath("a", "b", "d").rebased(from, to))
        assertNull(FolderPath("a").rebased(from, to))
        assertNull(FolderPath("a", "bb").rebased(from, to))
        assertNull(FolderPath.ROOT.rebased(from, to))
    }
}
