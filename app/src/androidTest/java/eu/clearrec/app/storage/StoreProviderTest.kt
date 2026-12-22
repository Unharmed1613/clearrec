package eu.clearrec.app.storage

import android.provider.DocumentsContract
import eu.clearrec.app.data.Settings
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

    @Test
    fun aFolderWithoutLastingAccessIsNotChosen() = runBlocking {
        assertFails(StorageError.NO_ACCESS) { provider.choose(tree) }
        assertNull(settings.storageTreeUri.first())
    }
}
