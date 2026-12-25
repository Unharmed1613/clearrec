package eu.clearrec.app.storage

import android.provider.DocumentsContract
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.wavHeader
import eu.clearrec.app.data.Settings
import eu.clearrec.app.record.ActiveRecording
import java.io.FileOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StoreProviderTest {
    private val settings = Settings(context)
    private val provider = StoreProvider(context, settings)
    private val tree = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", "primary:Gone")

    @After
    fun tearDown() = runBlocking { settings.setStorageTreeUri(null) }

    @Test
    fun usesTheDefaultLocationUntilOneIsChosen() = runBlocking {
        assertTrue(provider.current() is FileStore)
        assertNull(provider.locationProblem.value)
    }

    @Test
    fun fallsBackAndTellsWhenTheGrantIsGone() = runBlocking {
        settings.setStorageTreeUri(tree)
        assertEquals(tree, settings.storageTreeUri.first())
        assertTrue(provider.current() is FileStore)
        assertNull(settings.storageTreeUri.first())
        assertEquals(LocationProblem.ACCESS_LOST, provider.locationProblem.value)
        provider.acknowledgeLocationProblem()
        assertNull(provider.locationProblem.value)
    }

    /** Otherwise a backup of the wrong, maybe empty location would look complete. */
    @Test
    fun theDefaultLocationIsNotTakenForTheChosenOneUntilTheUserKnows() = runBlocking {
        assertTrue(provider.chosen() is FileStore)
        settings.setStorageTreeUri(tree)
        assertFails(StorageError.NO_ACCESS) { provider.chosen() }
        // As after the app was closed: still told, and still no backup.
        val later = StoreProvider(context, settings)
        assertFails(StorageError.NO_ACCESS) { later.chosen() }
        assertEquals(LocationProblem.ACCESS_LOST, later.locationProblem.value)
        later.acknowledgeLocationProblem()
        later.forgetLostLocation()
        assertTrue(later.chosen() is FileStore)
        assertNull(StoreProvider(context, settings).also { it.current() }.locationProblem.value)
    }

    @Test
    fun returnsToTheChosenFolderWhenItIsReachableAgain() = runBlocking {
        clearTestRoot()
        testRoot.mkdirs()
        val granted = grantedTree()
        provider.choose(granted)
        val store = provider.current()
        assertTrue(store is SafStore)
        assertSame(store, provider.current())
        clearTestRoot()
        assertTrue(provider.current() is FileStore)
        assertFails(StorageError.LOCATION_GONE) { provider.chosen() }
        assertEquals(LocationProblem.UNREACHABLE, provider.locationProblem.value)
        assertEquals(granted, settings.storageTreeUri.first())
        assertTrue(context.contentResolver.persistedUriPermissions.any { it.uri == granted })

        // Told once, not with every action.
        provider.acknowledgeLocationProblem()
        assertTrue(provider.current() is FileStore)
        assertNull(provider.locationProblem.value)

        testRoot.mkdirs()
        assertSame(store, provider.current())
        clearTestRoot()
        assertTrue(provider.current() is FileStore)
        assertEquals(LocationProblem.UNREACHABLE, provider.locationProblem.value)
        testRoot.mkdirs()
        assertSame(store, provider.current())
        assertNull(provider.locationProblem.value)

        provider.choose(null)
        assertFalse(context.contentResolver.persistedUriPermissions.any { it.uri == granted })
        assertTrue(provider.current() is FileStore)
        assertNull(provider.locationProblem.value)
        clearTestRoot()
    }

    @Test
    fun theAccessIsKeptAsLongAsItIsNeeded() = runBlocking {
        clearTestRoot()
        testRoot.mkdirs()
        val granted = grantedTree()
        fun isGranted() = context.contentResolver.persistedUriPermissions.any { it.uri == granted }
        var needed = true
        val provider = StoreProvider(context, settings) { needed && it == granted.toString() }
        provider.choose(granted)
        assertEquals(granted.toString(), provider.chosenLocation())
        provider.choose(null)
        assertEquals(provider.locationOf(null), provider.chosenLocation())
        assertTrue(isGranted())
        assertEquals(emptyList<RecordingEntry>(), provider.at(granted.toString()).listRecordings(FolderPath.ROOT))
        provider.releaseUnneeded(granted.toString())
        assertTrue(isGranted())

        needed = false
        provider.choose(granted)
        provider.releaseUnneeded(granted.toString())
        assertTrue(isGranted())
        needed = true
        provider.choose(null)
        needed = false
        provider.releaseUnneeded(granted.toString())
        assertFalse(isGranted())
        clearTestRoot()
    }

    /** With what the app itself uses. */
    @Test
    fun theAccessIsKeptUntilAnInterruptedRecordingIsRepaired() = runBlocking {
        val app = context.applicationContext as ClearRecApp
        clearTestRoot()
        testRoot.mkdirs()
        val granted = grantedTree()
        fun isGranted() = context.contentResolver.persistedUriPermissions.any { it.uri == granted }
        app.stores.choose(granted)
        val store = app.stores.current()
        val ref = store.record(FolderPath.ROOT, "a")
        store.openWrite(ref).use { FileOutputStream(it.fileDescriptor).write(wavHeader(AudioFormat(), 0)) }
        val note = app.activeRecordings.register(ActiveRecording(store.location, "", ref.name, ref.uri.toString()))
        app.activeRecordings.save(note)
        try {
            app.stores.choose(null)
            assertTrue(isGranted())
            app.activeRecordings.release(note)
            app.recovery.run()
            assertEquals(listOf("a"), app.recovery.rescued.value.map { it.ref.name })
            assertFalse(isGranted())
        } finally {
            app.activeRecordings.remove(note)
            app.recovery.acknowledgeRescued()
            clearTestRoot()
        }
    }

    @Test
    fun aFolderWithoutLastingAccessIsNotChosen() = runBlocking {
        assertFails(StorageError.NO_ACCESS) { provider.choose(tree) }
        assertNull(settings.storageTreeUri.first())
    }
}
