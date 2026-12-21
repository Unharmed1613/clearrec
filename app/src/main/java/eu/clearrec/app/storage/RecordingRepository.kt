package eu.clearrec.app.storage

import eu.clearrec.app.core.isExpired
import eu.clearrec.app.data.AppDb
import eu.clearrec.app.data.TrashMeta
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.time.Instant

data class TrashEntry(val entry: RecordingEntry, val originalFolder: FolderPath, val trashedAt: Instant)

/**
 * Changes to recordings that also carry along what the database knows about them, because a
 * recording's uri changes with its name and folder. Throws [StorageException].
 */
class RecordingRepository(
    db: AppDb,
    private val now: () -> Instant = Instant::now,
    private val currentStore: suspend () -> RecordingStore,
) {
    private val meta = db.meta()
    private val trash = db.trash()

    suspend fun rename(ref: RecordingRef, newName: String) = change { store ->
        store.rename(ref, newName).also { rekey(ref, it) }
    }

    suspend fun move(ref: RecordingRef, target: FolderPath) = change { store ->
        store.move(ref, target).also { rekey(ref, it) }
    }

    /** Permanent; also for recordings in the trash. */
    suspend fun delete(ref: RecordingRef) = change { store ->
        store.delete(ref)
        forget(ref)
    }

    suspend fun moveToTrash(ref: RecordingRef) = change { store ->
        store.moveToTrash(ref).also {
            trash.put(TrashMeta(it.key, ref.folder.toString(), now().toEpochMilli()))
            rekey(ref, it)
        }
    }

    /** Back to the original folder, which is created again if it is gone. */
    suspend fun restore(trashRef: RecordingRef) = change { store ->
        val origin = trash.all().firstOrNull { it.key == trashRef.key }?.originalFolder.orEmpty()
        val target = store.ensureFolder(FolderPath.parse(origin))
        store.restoreFromTrash(trashRef, target).also {
            trash.delete(trashRef.key)
            rekey(trashRef, it)
        }
    }

    suspend fun renameFolder(folder: FolderPath, newName: String) = change { store ->
        val before = store.recordingsBelow(folder)
        val renamed = store.renameFolder(folder, newName)
        for (entry in trash.all()) {
            val origin = FolderPath.parse(entry.originalFolder).rebased(folder, renamed) ?: continue
            trash.put(entry.copy(originalFolder = origin.toString()))
        }
        val after = try {
            store.recordingsBelow(renamed).associateBy { it.folder to it.name }
        } catch (_: StorageException) {
            // The folder is renamed; only the playback positions are lost.
            emptyMap()
        }
        for (ref in before) {
            after[ref.folder.rebased(folder, renamed) to ref.name]?.let { rekey(ref, it) }
        }
        renamed
    }

    /**
     * Without a [TrashMeta], as after a reinstallation, the recording belongs to the root
     * and counts as deleted when it was last changed.
     */
    suspend fun listTrash(): List<TrashEntry> = change { it.trashEntries() }

    private suspend fun RecordingStore.trashEntries(): List<TrashEntry> {
        val known = trash.all().associateBy { it.key }
        return listTrash().map { entry ->
            val key = entry.ref.key
            // Providers may not know the date; the 30 days then start now.
            val stored = known[key]
                ?: if (entry.modified > Instant.EPOCH) null
                else TrashMeta(key, "", now().toEpochMilli()).also { trash.put(it) }
            TrashEntry(
                entry,
                FolderPath.parse(stored?.originalFolder.orEmpty()),
                stored?.let { Instant.ofEpochMilli(it.trashedAt) } ?: entry.modified,
            )
        }
    }

    /** Files that cannot be deleted stay and are tried again next time. */
    suspend fun purgeExpiredTrash() = change { store ->
        for (item in store.trashEntries()) {
            if (!isExpired(item.trashedAt, now())) continue
            try {
                store.delete(item.entry.ref)
                forget(item.entry.ref)
            } catch (_: StorageException) {
            }
        }
    }

    private suspend fun RecordingStore.ensureFolder(folder: FolderPath): FolderPath =
        folder.segments.fold(FolderPath.ROOT) { parent, name ->
            val existing = listFolders(parent).firstOrNull { it.equals(name, ignoreCase = true) }
            if (existing != null) parent + existing else createFolder(parent, name)
        }

    private suspend fun RecordingStore.recordingsBelow(folder: FolderPath): List<RecordingRef> =
        listRecordings(folder).map { it.ref } + listFolders(folder).flatMap { recordingsBelow(folder + it) }

    private suspend fun rekey(from: RecordingRef, to: RecordingRef) = meta.rekey(from.key, to.key)

    private suspend fun forget(ref: RecordingRef) {
        meta.delete(ref.key)
        trash.delete(ref.key)
    }

    private val RecordingRef.key get() = uri.toString()

    /** Leaving the screen must not separate a change from its database entry. */
    private suspend fun <T> change(block: suspend (RecordingStore) -> T): T =
        withContext(NonCancellable) { block(currentStore()) }
}
