package eu.clearrec.app.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import eu.clearrec.app.data.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

private const val TAG = "StoreProvider"
private const val READ_WRITE = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

/** Why the default location stands in for the chosen folder. */
enum class LocationProblem {
    /** For now, e.g. the SD card is out. The folder stays chosen and is used again once it is back. */
    UNREACHABLE,

    /** Android withdrew the access; the folder has to be chosen again. */
    ACCESS_LOST,
}

/** [isNeeded]: access to a location has to be kept, even if another one is chosen. */
class StoreProvider(
    private val context: Context,
    private val settings: Settings,
    private val isNeeded: (location: String) -> Boolean = { false },
) {
    private val resolver = context.contentResolver
    private val default = FileStore.default(context)
    private val lock = Mutex()
    private var chosen: Pair<Uri, SafStore>? = null

    /** What was reported last, so that it is reported only once. */
    private var known: LocationProblem? = null

    private val _locationProblem = MutableStateFlow<LocationProblem?>(null)

    /** Raised once per incident, until acknowledged or solved. */
    val locationProblem: StateFlow<LocationProblem?> = _locationProblem.asStateFlow()

    fun acknowledgeLocationProblem() {
        _locationProblem.value = null
    }

    /** The store of the current storage location. Ask again for every action. */
    suspend fun current(): RecordingStore = locked {
        val tree = settings.storageTreeUri.first() ?: return@locked default.also {
            // Noticed while the app was closed, for example by the daily backup.
            if (settings.isStorageLost.first()) report(LocationProblem.ACCESS_LOST)
        }
        val store = chosen?.takeIf { it.first == tree }?.second
            ?: SafStore(resolver, tree).also { chosen = tree to it }
        when {
            !holdsGrant(tree) -> {
                release(tree) // Half a grant may be left.
                report(LocationProblem.ACCESS_LOST)
                try {
                    settings.setStorageTreeUri(null, isLost = true)
                } catch (e: IOException) {
                    Log.w(TAG, "Lost folder is still in the settings", e)
                }
                default
            }
            store.isReachable() -> {
                reachableAgain()
                store
            }
            else -> {
                report(LocationProblem.UNREACHABLE)
                default
            }
        }
    }

    /** Like [current], but fails if the default location only stands in for the chosen one. */
    suspend fun chosen(): RecordingStore {
        val wanted = chosenLocation()
        val store = current()
        if (locked { settings.isStorageLost.first() }) throw StorageException(StorageError.NO_ACCESS)
        if (store.location != wanted) throw StorageException(StorageError.LOCATION_GONE)
        return store
    }

    /** The user was told that the access was lost; the default location is now the chosen one. */
    suspend fun forgetLostLocation() = locked { settings.forgetLostStorage() }

    /** What [tree] is as a [RecordingStore.location]; null is the default. */
    fun locationOf(tree: Uri?): String = tree?.toString() ?: default.location

    /** The one [choose]n, even if the default location stands in for it now. */
    suspend fun chosenLocation(): String = locked { locationOf(settings.storageTreeUri.first()) }

    /** Gives back the access to [location] unless it is still in use. */
    suspend fun releaseUnneeded(location: String) = locked {
        if (location != locationOf(settings.storageTreeUri.first()) && !location.startsWith("/")) {
            releaseUnneeded(Uri.parse(location))
        }
    }

    private fun releaseUnneeded(tree: Uri) {
        if (!isNeeded(locationOf(tree))) release(tree)
    }

    /** The store of a [RecordingStore.location] used earlier, whether it can be reached or not. */
    fun at(location: String): RecordingStore =
        if (location.startsWith("/")) FileStore.at(context, File(location)) else SafStore(resolver, Uri.parse(location))

    /**
     * [tree] is the picker's answer, null means back to the default. Throws [StorageException]
     * if the provider of the folder grants no lasting access or the choice cannot be saved; the
     * location then stays as it was.
     */
    suspend fun choose(tree: Uri?) = locked {
        val previous = settings.storageTreeUri.first()
        try {
            if (tree != null) resolver.takePersistableUriPermission(tree, READ_WRITE)
        } catch (e: SecurityException) {
            throw StorageException(StorageError.NO_ACCESS, e)
        }
        try {
            settings.setStorageTreeUri(tree)
        } catch (e: IOException) {
            if (tree != null && tree != previous) release(tree)
            throw e
        }
        if (previous != null && previous != tree) releaseUnneeded(previous)
        known = null
        _locationProblem.value = null
    }

    private fun report(problem: LocationProblem) {
        if (known != problem) _locationProblem.value = problem
        known = problem
    }

    private fun reachableAgain() {
        known = null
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
        withContext(Dispatchers.IO) {
            try {
                lock.withLock { block() }
            } catch (e: StorageException) {
                throw e
            } catch (e: IOException) {
                throw StorageException(StorageError.FAILED, e)
            }
        }
}
