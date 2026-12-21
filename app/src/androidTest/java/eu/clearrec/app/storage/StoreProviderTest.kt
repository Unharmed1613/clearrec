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
        assertFalse(provider.locationLost.value)
    }

    @Test
    fun fallsBackAndTellsWhenTheGrantIsGone() = runBlocking {
        settings.setStorageTreeUri(tree)
        assertEquals(tree, settings.storageTreeUri.first())
        assertTrue(provider.current() is FileStore)
        assertNull(settings.storageTreeUri.first())
        assertTrue(provider.locationLost.value)
        provider.acknowledgeLocationLost()
        assertFalse(provider.locationLost.value)
    }

    @Test
    fun usesTheChosenFolderUntilItIsGone() = runBlocking {
        clearTestRoot()
        testRoot.mkdirs()
        val granted = grantedTree()
        provider.choose(granted)
        val store = provider.current()
        assertTrue(store is SafStore)
        assertSame(store, provider.current())
        clearTestRoot()
        assertTrue(provider.current() is FileStore)
        assertTrue(provider.locationLost.value)
        assertFalse(context.contentResolver.persistedUriPermissions.any { it.uri == granted })
    }

    @Test
    fun aFolderWithoutLastingAccessIsNotChosen() = runBlocking {
        assertFails(StorageError.NO_ACCESS) { provider.choose(tree) }
        assertNull(settings.storageTreeUri.first())
    }
}
