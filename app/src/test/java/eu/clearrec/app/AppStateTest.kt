package eu.clearrec.app

import android.net.TestUri
import eu.clearrec.app.core.TrimRange
import eu.clearrec.app.storage.RecordingEntry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.time.Instant
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppStateTest {
    private val inner = FolderPath("a", "b")

    /** Without its uri, because Android's Uri does not exist here. */
    private fun recordingIn(folder: FolderPath): RecordingRef {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val ref = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, RecordingRef::class.java) as RecordingRef
        RecordingRef::class.java.getDeclaredField("folder").apply { isAccessible = true }.set(ref, folder)
        return ref
    }

    @Test
    fun theAppStartsInTheStorageLocation() {
        assertEquals(AppState(Screen.Library(FolderPath.ROOT), FolderPath.ROOT), AppState.restore(null))
    }

    @Test
    fun backFromAFolderLeadsToTheOneAbove() {
        assertEquals(AppState(Screen.Library(FolderPath("a"))), AppState(Screen.Library(inner)).back())
        assertEquals(AppState(), AppState(Screen.Library(FolderPath("a"))).back())
    }

    @Test
    fun backFromTheStorageLocationClosesTheApp() {
        assertNull(AppState().back())
    }

    @Test
    fun backFromThePlayerLeadsToTheFolderOfTheRecording() {
        val player = AppState(Screen.Library(inner)).at(Screen.Player(recordingIn(inner)))
        assertEquals(AppState(Screen.Library(inner)), player.back())
        // It was moved meanwhile.
        val moved = player.at(Screen.Player(recordingIn(FolderPath("c"))))
        assertEquals(AppState(Screen.Library(FolderPath("c"))), moved.back())
    }

    @Test
    fun backFromTheRecordingAndTheTrashLeadsToTheFolderSeenBefore() {
        val library = AppState(Screen.Library(inner))
        for (screen in listOf(Screen.Recording, Screen.Trash, Screen.Backup, Screen.Info)) {
            assertEquals(inner, library.at(screen).folder)
            assertEquals(library, library.at(screen).back())
        }
    }

    @Test
    fun theStateSurvivesTheEndOfTheProcess() {
        val library = AppState(Screen.Library(inner))
        val screens = listOf(Screen.Recording, Screen.Trash, Screen.Backup, Screen.Info)
        for (state in listOf(AppState(), library) + screens.map(library::at)) {
            assertEquals(state, AppState.restore(state.save()))
        }
    }

    @Test
    fun backFromTrimmingLeadsToThePlayer() {
        val ref = RecordingRef(inner, "a", TestUri("x"))
        assertEquals(AppState(Screen.Player(ref), inner), AppState(Screen.Trim(ref), inner).back())
        assertEquals(listOf("a/b", "trim", "a/b", "a", "x"), AppState(Screen.Trim(ref), inner).save())
    }

    @Test
    fun backEndsASearchBeforeItLeavesTheFolder() {
        val library = AppState(Screen.Library(inner))
        assertEquals(library, library.search("x").back())
        assertEquals(AppState(Screen.Library(FolderPath("a"))), library.search("x").back()?.back())
        assertEquals(AppState(), AppState().search("").back())
    }

    @Test
    fun backFromAFoundRecordingLeadsToTheSearch() {
        val search = AppState(Screen.Library(FolderPath("a"))).search("x")
        val ref = RecordingRef(inner, "x", TestUri("x"))
        val player = search.at(Screen.Player(ref))
        assertEquals(search, player.back())
        assertEquals(player, player.at(Screen.Trim(ref)).back())
        assertEquals(search, player.at(Screen.Trim(ref)).back()?.back())
        assertEquals(search, search.at(Screen.Trash).back())
    }

    @Test
    fun openingAFolderOrRecordingEndsTheSearch() {
        val search = AppState(Screen.Library(FolderPath("a"))).search("x")
        assertEquals(AppState(Screen.Library(inner)), search.at(Screen.Library(inner)))
        assertEquals(AppState(Screen.Library(FolderPath("a"))), search.at(Screen.Library(FolderPath("a"))))
        assertEquals(AppState(Screen.Recording, FolderPath("a")), search.at(Screen.Recording))
    }

    @Test
    fun theSearchSurvivesTheEndOfTheProcess() {
        val ref = RecordingRef(inner, "a", TestUri("x"))
        for (query in listOf("x", "", "?")) {
            val search = AppState(Screen.Library(inner)).search(query)
            assertEquals(listOf("a/b", "library", "?$query"), search.save())
            assertEquals(search, AppState.restore(search.save()))
            assertEquals(listOf("a/b", "player", "a/b", "a", "x", "?$query"), search.at(Screen.Player(ref)).save())
            assertEquals(query, AppState.restore(search.at(Screen.Trash).save()).query)
        }
    }

    /** What 1.0 saved is still understood, and the other way round. */
    @Test
    fun withoutASearchNothingElseIsSaved() {
        val library = AppState(Screen.Library(inner))
        val ref = RecordingRef(inner, "a", TestUri("x"))
        assertEquals(listOf("a/b", "library"), library.save())
        assertEquals(listOf("a/b", "recording"), library.at(Screen.Recording).save())
        assertEquals(listOf("a/b", "trash"), library.at(Screen.Trash).save())
        assertEquals(listOf("a/b", "player", "a/b", "a", "x"), library.at(Screen.Player(ref)).save())
        assertNull(AppState.restore(library.save()).query)
    }

    @Test
    fun theSelectionSurvivesAndKnowsItsFile() {
        val entry = RecordingEntry(RecordingRef(inner, "a", TestUri("x")), 100, Instant.ofEpochMilli(7), 5000)
        val whole = TrimSelection.wholeOf(entry)
        assertTrue(whole.isWhole)
        val part = whole.copy(range = TrimRange(1000, 5000))
        assertFalse(part.isWhole)
        assertEquals(part, TrimSelection.restore(part.save()))
        assertTrue(part.fits(entry))
        assertFalse(part.fits(entry.copy(sizeBytes = 99)))
        assertFalse(part.fits(entry.copy(modified = Instant.ofEpochMilli(8))))
    }
}
