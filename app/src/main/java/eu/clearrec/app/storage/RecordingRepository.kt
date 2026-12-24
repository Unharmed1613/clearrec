package eu.clearrec.app.storage

import android.util.Log
import eu.clearrec.app.core.isExpired
import eu.clearrec.app.data.AppDb
import eu.clearrec.app.data.TrashMeta
import eu.clearrec.app.edit.TrimAccess
import eu.clearrec.app.play.PositionSaver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant

private const val TAG = "RecordingRepository"

data class TrashEntry(
    val entry: RecordingEntry, val originalFolder: FolderPath, val originalName: String, val trashedAt: Instant,
)

/** Recordings without valid lengths yet: being recorded, or interrupted and not repaired. */
interface UnfinishedRecordings {
    /**
     * Runs [change] once everything in [store] that [affects] it is complete. Interrupted
     * recordings are repaired for that; one without any audio is gone afterwards. No recording
     * starts in this location until [change] is through, so it has to be quick.
     *
     * [below] is the folder that is changed with all its content; null if it is a single file.
     *
     * Throws without calling [change] if one is being recorded ([StorageError.IN_USE]) or
     * cannot be repaired now.
     */
    suspend fun <T> withFinished(
        store: RecordingStore,
        affects: (folder: FolderPath, uri: String) -> Boolean,
        below: FolderPath? = null,
        change: suspend () -> T,
    ): T
}

/**
 * Changes to recordings that also carry along what the database knows about them, because a
 * recording's uri changes with its name and folder. Throws [StorageException].
 *
 * Recordings that are not finished are protected, see [UnfinishedRecordings]. Locks are taken in
 * this order: [changes], the location's lock in [UnfinishedRecordings], those of the store.
 * [PositionSaver] has one, too, and may hold it while a slow provider answers. So it is only used
 * within [changes], never within the location's lock, which a new recording waits for.
 *
 * What is being played follows a rename or move, and stops when its file goes to the trash or
 * is deleted; [PositionSaver] sees to that.
 *
 * The file counts: once it is changed, trouble with the database is only logged.
 */
class RecordingRepository(
    db: AppDb,
    private val unfinished: UnfinishedRecordings,
    private val now: () -> Instant = Instant::now,
    private val positions: PositionSaver = PositionSaver(db.meta()),
    private val currentStore: suspend () -> RecordingStore,
) : TrimAccess {
    private val trash = db.trash()

    /** One at a time, so that nothing is purged that is just being restored. */
    private val changes = Mutex()

    /** Set while the database may not know which location was used last. */
    private var locationUncertain = false

    // With a [location], move, moveToTrash and restore change nothing if another one is in use by now.

    suspend fun rename(ref: RecordingRef, newName: String) = change { store ->
        store.withFinished(ref) { store.rename(ref, newName) }.also { remember { rekey(ref, it) } }
    }

    suspend fun move(ref: RecordingRef, target: FolderPath, location: String? = null) = change(location) { store ->
        // Not within: it may take long. The file is finished and no other gets its name meanwhile.
        store.withFinished(ref) {}
        store.move(ref, target).also { remember { rekey(ref, it) } }
    }

    /** Permanent; also for recordings in the trash. */
    suspend fun delete(ref: RecordingRef) = change { store ->
        forgetAfter(ref) { store.withFinished(ref) { store.delete(ref) } }
    }

    override suspend fun forgetPosition(ref: RecordingRef) = change { remember { positions.forget(ref) } }

    override suspend fun <T> exclusively(ref: RecordingRef, change: suspend (RecordingStore) -> T): T =
        change { store -> store.withFinished(ref) { change(store) } }

    override suspend fun <T> withoutPlayback(ref: RecordingRef, block: suspend () -> T): T {
        positions.block(ref)
        try {
            return block()
        } finally {
            withContext(NonCancellable) { positions.unblock(ref) }
        }
    }

    suspend fun moveToTrash(ref: RecordingRef, location: String? = null) = change(location) { store ->
        store.withFinished(ref) {} // See move.
        // Drops what is left of an earlier file that had the same name in the trash.
        remember { store.trashEntries() }
        store.moveToTrash(ref).also { trashed ->
            remember { positions.moved(ref, trashed, stop = true) }
            remember {
                val listed = try {
                    store.listTrash().firstOrNull { it.ref.uri == trashed.uri }
                } catch (_: StorageException) {
                    null
                }
                trash.put(
                    store.trashMeta(
                        trashed, ref.folder, ref.name,
                        listed?.sizeBytes ?: TrashMeta.UNKNOWN,
                        listed?.modified?.toEpochMilli() ?: TrashMeta.UNKNOWN,
                    ),
                )
            }
        }
    }

    /** Back to the original folder, which is created again if it is gone, and to the original name if that is free. */
    suspend fun restore(trashRef: RecordingRef, location: String? = null) = change(location) { store ->
        var origin: TrashEntry? = null
        remember { origin = store.trashEntries().firstOrNull { it.entry.ref.uri == trashRef.uri } }
        val folder = store.ensureFolder(origin?.originalFolder ?: FolderPath.ROOT)
        store.restoreFromTrash(trashRef, folder, origin?.originalName ?: trashRef.name).also {
            remember { trash.delete(trashRef.key) }
            remember { rekey(trashRef, it) }
        }
    }

    // A folder is only a path, and another location may have one of the same name. [location] is where
    // the user saw it; if that is not the current one, nothing is changed. Null: wherever it is.

    suspend fun createFolder(parent: FolderPath, name: String, location: String? = null): FolderPath =
        change(location) { it.createFolder(parent, name) }

    suspend fun renameFolder(folder: FolderPath, newName: String, location: String? = null) = change(location) { store ->
        val before = store.recordingsBelow(folder)
        store.withFinished(folder) { store.renameFolder(folder, newName) }.also { renamed ->
            remember {
                for (entry in trash.inLocation(store.location)) {
                    val origin = FolderPath.parse(entry.originalFolder).rebased(folder, renamed) ?: continue
                    trash.put(entry.copy(originalFolder = origin.toString()))
                }
            }
            remember {
                val after = store.recordingsBelow(renamed).associateBy { it.folder to it.name }
                for (ref in before) {
                    after[ref.folder.rebased(folder, renamed) to ref.name]?.let { rekey(ref, it) }
                }
            }
        }
    }

    /** False if the folder is not empty, see [RecordingStore.deleteFolder]. */
    suspend fun deleteFolder(folder: FolderPath, location: String? = null): Boolean = change(location) { store ->
        store.withFinished(folder) { store.deleteFolder(folder) }
    }

    suspend fun listTrash(): List<TrashEntry> = change { it.trashEntries() }

    /** Files that cannot be deleted stay and are tried again next time. */
    suspend fun purgeExpiredTrash() = change { store ->
        for (item in store.trashEntries()) {
            val ref = item.entry.ref
            val trashedAt = trash.get(ref.key)?.trashedAt ?: continue
            if (!isExpired(Instant.ofEpochMilli(trashedAt), now())) continue
            try {
                forgetAfter(ref) { store.delete(ref) }
            } catch (e: StorageException) {
                Log.w(TAG, "Expired recording stays in the trash", e)
            }
        }
    }

    /**
     * The trash of this location, with the database brought in line. An entry only counts for
     * the very file it was made for: a later file of the same name must not inherit its age.
     * A recording without a valid entry, as after a reinstallation, belongs to the root, and
     * its 30 days start now, because nobody knows when it was deleted.
     */
    private suspend fun RecordingStore.trashEntries(): List<TrashEntry> {
        enter(this)
        val listed = listTrash()
        val known = trash.inLocation(location).associateBy { it.key }
        for (key in known.keys - listed.map { it.ref.key }.toSet()) trash.delete(key)
        return listed.map { entry ->
            val size = entry.sizeBytes
            val modified = entry.modified.toEpochMilli()
            val old = known[entry.ref.key]
            val row = old?.takeIf { it.sizeBytes == size && it.modified == modified } ?: run {
                val unchecked = old?.takeIf { it.sizeBytes == TrashMeta.UNKNOWN }
                val origin = unchecked?.originalFolder?.let(FolderPath::parse) ?: FolderPath.ROOT
                val name = unchecked?.originalName ?: entry.ref.name
                trashMeta(entry.ref, origin, name, size, modified).also { trash.put(it) }
            }
            TrashEntry(
                entry, FolderPath.parse(row.originalFolder), row.originalName, Instant.ofEpochMilli(row.trashedAt),
            )
        }
    }

    private suspend fun <T> RecordingStore.withFinished(ref: RecordingRef, change: suspend () -> T): T =
        unfinished.withFinished(this, { _, uri -> uri == ref.key }, change = change)

    /** Everything in [folder] and below. */
    private suspend fun <T> RecordingStore.withFinished(folder: FolderPath, change: suspend () -> T): T =
        unfinished.withFinished(this, { inside, _ -> inside.isIn(folder) }, below = folder, change)

    /** In the trash since now. */
    private fun RecordingStore.trashMeta(
        ref: RecordingRef, origin: FolderPath, name: String, size: Long, modified: Long,
    ) = TrashMeta(ref.key, location, origin.toString(), name, now().toEpochMilli(), size, modified)

    /** Failing is safe: the trash is not trusted then, and its ages start anew next time. */
    private suspend fun enter(store: RecordingStore) {
        val changed = locationUncertain
        locationUncertain = true
        trash.enter(store.location, now().toEpochMilli(), changed)
        locationUncertain = false
    }

    private suspend fun forgetAfter(ref: RecordingRef, deletion: suspend () -> Unit) {
        try {
            deletion()
        } catch (e: StorageException) {
            if (e.error == StorageError.NOT_FOUND) forget(ref)
            throw e
        }
        forget(ref)
    }

    private suspend fun RecordingStore.ensureFolder(folder: FolderPath): FolderPath =
        folder.segments.fold(FolderPath.ROOT) { parent, name ->
            val existing = listFolders(parent).firstOrNull { it.equals(name, ignoreCase = true) }
            if (existing != null) parent + existing else createFolder(parent, name)
        }

    private suspend fun RecordingStore.recordingsBelow(folder: FolderPath): List<RecordingRef> =
        listRecordings(folder).map { it.ref } + listFolders(folder).flatMap { recordingsBelow(folder + it) }

    private suspend fun rekey(from: RecordingRef, to: RecordingRef) = positions.moved(from, to)

    private suspend fun forget(ref: RecordingRef) {
        remember { positions.forget(ref) }
        remember { trash.delete(ref.key) }
    }

    private val RecordingRef.key get() = uri.toString()

    /** For what must not hide the result of a file change. */
    private suspend fun remember(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "Database entry not updated", e)
        }
    }

    /** Leaving the screen must not separate a change from its database entry. */
    private suspend fun <T> change(
        location: String? = null, block: suspend (RecordingStore) -> T,
    ): T = changes.withLock {
        withContext(NonCancellable) {
            try {
                val store = currentStore()
                if (location != null && location != store.location) throw StorageException(StorageError.LOCATION_GONE)
                // Every use counts, not only those that look at the trash.
                remember { enter(store) }
                block(store)
            } catch (e: StorageException) {
                throw e
            } catch (e: Exception) {
                throw StorageException(StorageError.FAILED, e)
            }
        }
    }
}

/** Whatever goes wrong here must not keep the app from starting. */
suspend fun purgeAtStart(recordings: () -> RecordingRepository) {
    try {
        recordings().purgeExpiredTrash()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Trash not purged, tried again at the next start", e)
    }
}
