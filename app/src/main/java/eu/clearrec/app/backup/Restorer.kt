package eu.clearrec.app.backup

import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.RecordingStore
import eu.clearrec.app.storage.StorageException
import eu.clearrec.app.storage.syncFile
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.io.OutputStream
import java.time.Instant
import java.util.UUID

private const val TEMPORARY = ".restore-"

/** Puts recordings from a backup into [store]. Never replaces or changes one that is there. Only one at a time. */
internal class Restorer(private val store: RecordingStore) {
    private class Folder(val path: FolderPath, val recordings: List<Pair<String, Long>>)

    /** By the path in the backup, in lower case. */
    private val folders = mutableMapOf<String, Folder>()

    /** Which of [wanted], by index, are there already. Ask once for all, see [presentIn]. */
    suspend fun present(wanted: List<Item>): Set<Int> {
        val there = wanted.map { it.path.folder }.distinctBy { folded(it.toString()) }.flatMap { path ->
            find(path, create = false)?.recordings.orEmpty().map { (name, size) -> Item(BackupPath(path, name), size) }
        }
        return presentIn(there, wanted)
    }

    /** [write] has to write all of it or fail; then nothing is left behind. */
    suspend fun restore(path: BackupPath, modified: Instant?, write: suspend (OutputStream) -> Unit): RecordingRef {
        val folder = checkNotNull(find(path.folder, create = true))
        val temporary = store.createRecording(folder.path, "$TEMPORARY${UUID.randomUUID()}.tmp")
        try {
            store.openWrite(temporary).use { file ->
                write(FileOutputStream(file.fileDescriptor))
                syncFile(file.fileDescriptor)
            }
            return withContext(NonCancellable) {
                val restored = store.rename(temporary, path.name)
                if (modified != null) store.setModified(restored, modified)
                restored
            }
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                try {
                    store.delete(temporary)
                } catch (_: StorageException) {
                    // It is hidden, and the next restore tries again.
                }
            }
            throw e
        }
    }

    private suspend fun find(wanted: FolderPath, create: Boolean): Folder? {
        val key = folded(wanted.toString())
        folders[key]?.let { return it }
        var path = FolderPath.ROOT
        for (name in wanted.segments) {
            val existing = store.listFolders(path).firstOrNull { it.equals(name, ignoreCase = true) }
            path = when {
                existing != null -> path + existing
                create -> store.createFolder(path, name)
                else -> return null
            }
        }
        val files = store.listFiles(path)
        for (file in files.filter { it.ref.name.startsWith(TEMPORARY) }) {
            // Left behind when the app was ended.
            try {
                store.delete(file.ref)
            } catch (_: StorageException) {
            }
        }
        val recordings = store.listRecordings(path).map { it.ref.name to it.sizeBytes }
        return Folder(path, recordings).also { folders[key] = it }
    }
}
