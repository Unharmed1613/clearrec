package eu.clearrec.app.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import eu.clearrec.app.data.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val READ_WRITE = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

class StoreProvider(context: Context, private val settings: Settings) {
    private val resolver = context.contentResolver
    private val default = FileStore.default(context)
    private val lock = Mutex()
    private var chosen: Pair<Uri, SafStore>? = null

    private val _locationLost = MutableStateFlow(false)

    /** True once the chosen folder turned out to be gone and the default took over. */
    val locationLost: StateFlow<Boolean> = _locationLost.asStateFlow()

    fun acknowledgeLocationLost() {
        _locationLost.value = false
    }

    /** The store of the current storage location. Ask again for every action. */
    suspend fun current(): RecordingStore = locked {
        val tree = settings.storageTreeUri.first() ?: return@locked default
        val store = chosen?.takeIf { it.first == tree }?.second
            ?: SafStore(resolver, tree).also { chosen = tree to it }
        if (holdsGrant(tree) && store.isReachable()) return@locked store

        settings.setStorageTreeUri(null)
        release(tree)
        _locationLost.value = true
        default
    }

    /**
     * [tree] is the picker's answer, null means back to the default. Throws [StorageException]
     * if the provider of the folder grants no lasting access; the location then stays as it was.
     */
    suspend fun choose(tree: Uri?) = locked {
        val previous = settings.storageTreeUri.first()
        try {
            if (tree != null) resolver.takePersistableUriPermission(tree, READ_WRITE)
        } catch (e: SecurityException) {
            throw StorageException(StorageError.NO_ACCESS, e)
        }
        settings.setStorageTreeUri(tree)
        if (previous != null && previous != tree) release(previous)
        _locationLost.value = false
    }

    private fun holdsGrant(tree: Uri) =
        resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission }

    private fun release(tree: Uri) {
        try {
            resolver.releasePersistableUriPermission(tree, READ_WRITE)
        } catch (_: SecurityException) {
            // Already gone.
        }
    }

    private suspend fun <T> locked(block: suspend () -> T): T =
        withContext(Dispatchers.IO) { lock.withLock { block() } }
}
