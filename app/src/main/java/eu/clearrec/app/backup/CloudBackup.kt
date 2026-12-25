package eu.clearrec.app.backup

import eu.clearrec.app.cloud.Cloud
import eu.clearrec.app.cloud.CloudError
import eu.clearrec.app.cloud.CloudException
import eu.clearrec.app.cloud.CloudSource
import eu.clearrec.app.cloud.LocalException
import eu.clearrec.app.core.uniqueName
import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.storage.RecordingStore
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import java.io.FileInputStream
import java.io.FilterInputStream

/** So many failures in a row are not about single recordings. */
private const val MOST_FAILURES = 10

/**
 * The recordings in a cloud, as the files they are, in the same folders. A recording counts as
 * saved if a file of the same path and size is there. Nothing in the cloud is ever deleted or
 * replaced: nobody can tell a trimmed recording from another one that got the name of a deleted one.
 */
internal object CloudBackup {
    suspend fun upload(
        cloud: Cloud, store: RecordingStore, entries: List<RecordingEntry>, onProgress: OnProgress = { _, _ -> },
    ): Tally {
        val there = cloud.list().mapNotNull { file -> BackupPath.parse(file.path)?.let { Item(it, file.size) } }
        val present = presentIn(there, entries.map { Item(BackupPath.of(it.ref), it.sizeBytes) })
        // A large one that takes longer than Android allows must not hold up the others every day.
        val missing = entries.filterIndexed { index, _ -> index !in present }.sortedBy { it.sizeBytes }
        val inCloud = there.groupBy({ folded(it.path.folder.toString()) }) { it.path.name }
            .mapValuesTo(mutableMapOf()) { it.value.toMutableSet() }
        val onPhone = entries.groupBy({ folded(it.ref.folder.toString()) }) { it.ref.name }
        val total = missing.sumOf { it.sizeBytes }
        var done = 0L
        var tally = Tally(present = present.size)
        var failures = 0
        onProgress(0, total)
        for (entry in missing) {
            val folder = folded(entry.ref.folder.toString())
            val taken = inCloud.getOrPut(folder) { mutableSetOf() }
            val name = if (taken.none { folded(it) == folded(entry.ref.name) }) entry.ref.name
            else uniqueName(entry.ref.name, taken + onPhone[folder].orEmpty())
            val source = CloudSource(entry.sizeBytes, entry.modified) {
                val file = store.openListed(entry)
                object : FilterInputStream(FileInputStream(file.fileDescriptor)) {
                    override fun close() = file.close()
                }
            }
            try {
                cloud.upload(BackupPath(entry.ref.folder, name).toString(), source) { onProgress(done + it, total) }
                taken += name
                tally = tally.copy(done = tally.done + 1)
                failures = 0
            } catch (e: Exception) {
                if (!isAboutOne(e) || ++failures >= MOST_FAILURES) throw e
                tally = tally.copy(failed = tally.failed + 1)
            }
            done += entry.sizeBytes
            onProgress(done, total)
        }
        return tally
    }

    /** Whether only this recording is affected, so that it makes sense to go on with the others. */
    private fun isAboutOne(e: Exception) = when (e) {
        is LocalException -> (e.cause as? StorageException)?.error != StorageError.LOCATION_GONE
        is CloudException -> e.error == CloudError.FAILED
        else -> false
    }

    suspend fun download(cloud: Cloud, restorer: Restorer, onProgress: OnProgress = { _, _ -> }): Tally {
        val found = cloud.list().mapNotNull { file -> BackupPath.parse(file.path)?.let { it to file } }
        val present = restorer.present(found.map { (path, file) -> Item(path, file.size) })
        val missing = found.filterIndexed { index, _ -> index !in present }
        val total = missing.sumOf { it.second.size }
        var done = 0L
        onProgress(0, total)
        for ((path, file) in missing) {
            restorer.restore(path, file.modified) { output ->
                cloud.download(file) { input ->
                    input.copyChecked(output) {
                        done += it
                        onProgress(done, total)
                    }
                }
            }
        }
        return Tally(done = missing.size, present = present.size)
    }
}
