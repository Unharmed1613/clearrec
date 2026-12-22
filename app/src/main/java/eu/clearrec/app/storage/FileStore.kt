package eu.clearrec.app.storage

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.core.content.FileProvider
import java.io.File

/**
 * The shared folder that holds the default location. `Recordings` exists since Android 12. Whoever
 * comes from an older version has everything in `Music`; [exists] tells whether clearrec has a folder there.
 */
internal fun defaultParent(sdk: Int, exists: (parent: String) -> Boolean): String {
    val music = "Music"
    val recordings = "Recordings"
    return if (sdk < 31 || exists(music) && !exists(recordings)) music else recordings
}

/** Direct file access, for the default location. [uriOf] must keep the file name as last segment. */
class FileStore(private val root: File, private val uriOf: (File) -> Uri) : TreeStore<File>() {

    override val location: String = root.path

    override fun findFolder(folder: FolderPath): File? {
        val file = folder.segments.fold(root) { parent, name -> File(parent, name) }
        val mode = try {
            Os.stat(file.path).st_mode
        } catch (e: ErrnoException) {
            // Anything else, like a missing permission, does not mean that it is missing.
            if (e.errno == OsConstants.ENOENT || e.errno == OsConstants.ENOTDIR) return null
            throw e
        }
        return file.takeIf { OsConstants.S_ISDIR(mode) }
    }

    override fun createRoot(): File {
        fun create(folder: File) {
            if (folder.isDirectory) return
            folder.parentFile?.let(::create)
            try {
                Os.mkdir(folder.path, FOLDER_MODE)
            } catch (e: ErrnoException) {
                // Someone else may have been faster.
                if (!folder.isDirectory) throw e
            }
        }
        create(root)
        return root
    }

    override fun findFile(ref: RecordingRef, folder: File): File =
        ref.uri.lastPathSegment?.let { File(folder, it) }
            // The storage location may have changed since the recording was listed.
            ?.takeIf { it.parentFile == folder && uriOf(it) == ref.uri }
            ?: throw ErrnoException("find", OsConstants.ENOENT)

    override fun children(folder: File): List<File> =
        folder.listFiles()?.toList() ?: throw ErrnoException("list", OsConstants.EACCES)

    override fun create(folder: File, fileName: String, isFolder: Boolean): File? {
        val file = File(folder, fileName)
        try {
            if (isFolder) {
                Os.mkdir(file.path, FOLDER_MODE)
            } else {
                val flags = OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_RDWR
                synchronized(nameLock) { Os.close(Os.open(file.path, flags, FILE_MODE)) }
            }
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EEXIST) return null
            throw e
        }
        return file
    }

    override fun rename(node: File, folder: File, fileName: String): File? = move(node, folder, folder, fileName)

    override fun move(node: File, from: File, to: File, fileName: String): File? {
        val target = File(to, fileName)
        synchronized(nameLock) {
            // rename() would silently replace it.
            if (target.exists()) return null
            Os.rename(node.path, target.path)
        }
        return target
    }

    override fun remove(node: File) = try {
        Os.remove(node.path)
    } catch (e: ErrnoException) {
        // Android reports a file of another owner as missing.
        val hidden = e.errno == OsConstants.ENOENT && node.exists()
        throw if (hidden) ErrnoException("remove", OsConstants.EACCES, e) else e
    }

    override fun removeFolder(folder: File): Boolean {
        if (children(folder).isNotEmpty()) return false
        return try {
            Os.remove(folder.path)
            true
        } catch (e: ErrnoException) {
            // It holds files the app cannot see.
            if (e.errno != OsConstants.ENOTEMPTY && e.errno != OsConstants.EEXIST) throw e
            false
        }
    }

    override fun open(node: File, writable: Boolean): ParcelFileDescriptor {
        val descriptor = Os.open(node.path, if (writable) OsConstants.O_RDWR else OsConstants.O_RDONLY, 0)
        try {
            return ParcelFileDescriptor.dup(descriptor)
        } finally {
            Os.close(descriptor)
        }
    }

    /** Files of another owner cannot be written either. */
    override fun checkDeletable(node: File) = open(node, writable = true).close()

    override fun checkRenamable(node: File) = Unit

    override fun setModified(node: File, time: Long) {
        node.setLastModified(time)
    }

    override fun isReachable() = Environment.getExternalStorageState(root) == Environment.MEDIA_MOUNTED

    override val File.fileName: String get() = name
    override val File.isFolder: Boolean get() = isDirectory
    override val File.size: Long get() = length()
    override val File.modified: Long get() = lastModified()
    override val File.uri: Uri get() = uriOf(this)

    companion object {
        private const val FOLDER_MODE = 0x1FD // 0775
        private const val FILE_MODE = 0x1B4 // 0664

        fun default(context: Context): FileStore {
            @Suppress("DEPRECATION") // The replacement, MediaStore, cannot hold hidden or empty folders.
            fun root(parent: String) = File(Environment.getExternalStoragePublicDirectory(parent), "clearrec")
            return at(context, root(defaultParent(Build.VERSION.SDK_INT) { root(it).isDirectory }))
        }

        fun at(context: Context, root: File) =
            FileStore(root) { FileProvider.getUriForFile(context, "${context.packageName}.files", it) }
    }
}
