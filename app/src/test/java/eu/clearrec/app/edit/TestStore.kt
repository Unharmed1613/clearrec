package eu.clearrec.app.edit

import android.net.TestUri
import android.os.ParcelFileDescriptor
import eu.clearrec.app.core.uniqueName
import eu.clearrec.app.core.wavDurationMs
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.RecordingStore
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import eu.clearrec.app.storage.StoredFile
import eu.clearrec.app.storage.takenNames
import java.io.File
import java.io.RandomAccessFile
import java.time.Instant

/**
 * One folder of real files. [stableUris]: like providers whose documents keep their uri whatever
 * their name; else the uri comes from the name. [onCreate] is what the provider makes of a name.
 */
class TestStore(
    private val dir: File,
    private val stableUris: Boolean = false,
    private val onCreate: (String) -> String = { it },
) : RecordingStore {
    override val location = "test"

    /** Called before each step that something could happen to, and after those that change something with "done". */
    var onStep: (String) -> Unit = {}

    /** Real failures of a file instead of exceptions of the store. */
    var opensReadOnly = false
    var claimedSize: Long? = null

    /** Deleted recordings are still listed. */
    var staleListing = false

    /** They can even still be opened. */
    var staleLookUp = false
    private val deleted = mutableListOf<RecordingEntry>()

    /** Temporary files are not listed. */
    var hidesTemporary = false
    var cannotLookUpTemporary = false
    var cannotRename = false

    /** Like a plain rename of files: whatever has the name is replaced. */
    var renameOverwrites = false

    /** Name of a file that exists but is not listed yet. */
    var unlisted: String? = null

    /** Beside the root, which holds all files. */
    var folders = emptyList<String>()
    var unlistableFolder: String? = null

    private val ids = mutableMapOf<String, Int>()
    private var nextId = 0

    private inline fun <T> step(name: String, block: () -> T): T {
        onStep(name)
        return block().also { onStep("$name done") }
    }

    private fun uriOf(file: File) =
        TestUri(if (stableUris) "id:${ids.getOrPut(file.name) { nextId++ }}" else "file:${file.name}")

    private fun files() = dir.listFiles()!!.filter { it.isFile }
    private fun refOf(file: File) = RecordingRef(FolderPath.ROOT, file.name.removeSuffix(".wav"), uriOf(file))
    private fun entryOf(file: File) = RecordingEntry(
        refOf(file), file.length(), Instant.ofEpochMilli(file.lastModified()),
        file.inputStream().use { wavDurationMs(it.readNBytes(8192), file.length()) },
    )

    fun fileOf(ref: RecordingRef): File =
        files().firstOrNull { uriOf(it) == ref.uri } ?: throw StorageException(StorageError.NOT_FOUND)

    override suspend fun listRecordings(folder: FolderPath) =
        files().filter { !it.name.startsWith(".") && it.name.endsWith(".wav") }.map(::entryOf)
            .let { now -> now + deleted.filter { old -> staleListing && now.none { it.ref.uri == old.ref.uri } } }

    override suspend fun listFiles(folder: FolderPath): List<StoredFile> {
        onStep("list")
        if (folder.toString() == unlistableFolder) throw StorageException(StorageError.FAILED)
        if (!folder.isRoot) return emptyList()
        return files().filter { !(hidesTemporary && ".tmp" in it.name) && it.name != unlisted }.map(::storedOf) +
            deleted.filter { staleListing }.map { StoredFile(it.ref, it.sizeBytes, it.modified) }
    }

    override suspend fun lookUp(folder: FolderPath, uri: String): StoredFile? {
        onStep("look")
        return files().firstOrNull { uriOf(it).toString() == uri }
            ?.takeIf { !(cannotLookUpTemporary && ".tmp" in it.name) }?.let(::storedOf)
            ?: deleted.lastOrNull { staleLookUp && it.ref.uri.toString() == uri }?.let { StoredFile(it.ref, it.sizeBytes, it.modified) }
    }

    private fun storedOf(file: File) =
        StoredFile(refOf(file), file.length(), Instant.ofEpochMilli(file.lastModified()))

    override suspend fun createRecording(folder: FolderPath, name: String): RecordingRef = step("create") {
        refOf(File(dir, uniqueName(onCreate(name), names()) + ".wav").also { check(it.createNewFile()) })
    }

    override suspend fun openRead(ref: RecordingRef): ParcelFileDescriptor {
        val file = fileOf(ref)
        onStep(if (file.name.contains(".tmp")) "verify" else "read")
        return Descriptor(file, "r", claimedSize)
    }

    override suspend fun openWrite(ref: RecordingRef): ParcelFileDescriptor {
        onStep("write")
        return Descriptor(fileOf(ref), if (opensReadOnly) "r" else "rw", null)
    }

    override suspend fun rename(ref: RecordingRef, newName: String): RecordingRef = step("rename") {
        relabel(ref, newName, names())
    }

    private fun names() = files().map { it.name.removeSuffix(".wav") }.toSet()

    private fun relabel(ref: RecordingRef, newName: String, taken: Set<String>): RecordingRef {
        val file = fileOf(ref)
        val used = if (renameOverwrites) taken else taken + names()
        val target = File(dir, uniqueName(newName, used) + ".wav")
        if (renameOverwrites) target.delete()
        check(file.renameTo(target))
        ids.remove(file.name)?.let { ids[target.name] = it }
        return refOf(target)
    }

    override suspend fun takePlace(ref: RecordingRef, newName: String, deletedUri: String): RecordingRef {
        val taken = takenNames(listFiles(ref.folder).map { it.ref }, deletedUri) { lookUp(ref.folder, deletedUri) }
        return step("rename") { relabel(ref, newName, taken) }
    }

    override suspend fun checkRenamable(ref: RecordingRef) {
        if (cannotRename) throw StorageException(StorageError.CANNOT_RENAME)
    }

    override suspend fun delete(ref: RecordingRef) = step("delete") {
        val file = fileOf(ref)
        if (!file.name.startsWith(".")) deleted += entryOf(file)
        check(file.delete())
        ids -= file.name
    }

    override suspend fun checkDeletable(ref: RecordingRef) = onStep("check")

    override suspend fun setModified(ref: RecordingRef, time: Instant) = step("date") {
        check(fileOf(ref).setLastModified(time.toEpochMilli()))
    }

    private class Descriptor(file: File, mode: String, private val claimedSize: Long?) : ParcelFileDescriptor(null) {
        private val open = RandomAccessFile(file, mode)
        override fun getFileDescriptor() = open.fd
        override fun getStatSize() = claimedSize ?: open.length()
        override fun close() = open.close()
    }

    override suspend fun listFolders(folder: FolderPath): List<String> {
        if (folder.toString() == unlistableFolder) throw StorageException(StorageError.FAILED)
        return if (folder.isRoot) folders else emptyList()
    }

    override suspend fun createFolder(parent: FolderPath, name: String) = throw UnsupportedOperationException()
    override suspend fun renameFolder(folder: FolderPath, newName: String) = throw UnsupportedOperationException()
    override suspend fun deleteFolder(folder: FolderPath) = throw UnsupportedOperationException()
    override suspend fun move(ref: RecordingRef, target: FolderPath) = throw UnsupportedOperationException()
    override suspend fun moveToTrash(ref: RecordingRef) = throw UnsupportedOperationException()
    override suspend fun restoreFromTrash(trashRef: RecordingRef, target: FolderPath, name: String) =
        throw UnsupportedOperationException()
    override suspend fun listTrash() = throw UnsupportedOperationException()
}
