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

/** Why the default location stands in for the chosen folder. */
enum class LocationProblem {
    /** For now, e.g. the SD card is out. The folder stays chosen and is used again once it is back. */
    UNREACHABLE,

    /** Android withdrew the access; the folder has to be chosen again. */
    ACCESS_LOST,
}

class StoreProvider(context: Context, private val settings: Settings) {
    private val resolver = context.contentResolver
    private val default = FileStore.default(context)
    private val lock = Mutex()
    private var chosen: Pair<Uri, SafStore>? = null

    private var unreachable = false

    private val _locationProblem = MutableStateFlow<LocationProblem?>(null)

    /** Raised once per incident, until acknowledged or solved. */
    val locationProblem: StateFlow<LocationProblem?> = _locationProblem.asStateFlow()

    fun acknowledgeLocationProblem() {
        _locationProblem.value = null
    }

    /** The store of the current storage location. Ask again for every action. */
    suspend fun current(): RecordingStore = locked {
        val tree = settings.storageTreeUri.first() ?: return@locked default
        val store = chosen?.takeIf { it.first == tree }?.second
            ?: SafStore(resolver, tree).also { chosen = tree to it }
        when {
            !holdsGrant(tree) -> {
                settings.setStorageTreeUri(null)
                release(tree) // Half a grant may be left.
                unreachable = false
                _locationProblem.value = LocationProblem.ACCESS_LOST
                default
            }
            store.isReachable() -> {
                reachableAgain()
                store
            }
            else -> {
                if (!unreachable) _locationProblem.value = LocationProblem.UNREACHABLE
                unreachable = true
                default
            }
        }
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
        unreachable = false
        _locationProblem.value = null
    }

    private fun reachableAgain() {
        unreachable = false
        _locationProblem.compareAndSet(LocationProblem.UNREACHABLE, null)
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
