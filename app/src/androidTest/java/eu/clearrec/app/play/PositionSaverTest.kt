package eu.clearrec.app.play

import android.net.Uri
import androidx.room.Room
import eu.clearrec.app.data.AppDb
import eu.clearrec.app.data.RecordingMeta
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.context
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class PositionSaverTest {
    private val db = Room.inMemoryDatabaseBuilder(context, AppDb::class.java).build()
    private val saver = PositionSaver(db.meta())
    private val ref = ref("a", "content://test/1")

    @After
    fun tearDown() = db.close()

    private fun ref(name: String, uri: String) = RecordingRef(FolderPath.ROOT, name, Uri.parse(uri))

    private suspend fun saved(ref: RecordingRef) = db.meta().get(ref.uri.toString())?.playbackPositionMs

    private suspend fun open(ref: RecordingRef, position: Long): String {
        db.meta().put(RecordingMeta(ref.uri.toString(), position))
        return saver.open(ref)!!.first
    }

    @Test
    fun aRenameThatKeepsTheUriIsFollowed() = runBlocking {
        val id = open(ref, 42)
        val renamed = ref.copy(name = "b")
        saver.moved(ref, renamed)
        assertEquals(mapOf(id to LoadedRecording(renamed, stopped = false)), saver.loaded.value)
        assertEquals(42L, saved(ref))
    }

    @Test
    fun theTrashStopsAlsoWhatKeepsItsUri() = runBlocking {
        val id = open(ref, 42)
        val trashed = ref.copy(folder = FolderPath(".trash"))
        saver.moved(ref, trashed, stop = true)
        assertEquals(mapOf(id to LoadedRecording(trashed, stopped = true)), saver.loaded.value)
        assertEquals(42L, saved(ref))
    }

    @Test
    fun aNewUriTakesThePlaceOfWhatWasThere() = runBlocking {
        val id = open(ref, 42)
        val target = ref("b", "content://test/2")
        open(target, 7)
        saver.moved(ref, target)
        assertEquals(mapOf(id to LoadedRecording(target, stopped = false)), saver.loaded.value)
        assertEquals(42L, saved(target))
        assertEquals(null, saved(ref))
    }
}
