package eu.clearrec.app.storage

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A file or folder of a documents provider. */
data class Doc(
    val uri: Uri,
    val name: String,
    val mimeType: String?,
    val size: Long,
    val modified: Long,
    val flags: Int,
)

/** The folder [tree] the user chose in the system's picker. */
open class SafStore(private val resolver: ContentResolver, private val tree: Uri) : TreeStore<Doc>() {
    private val rootUri: Uri =
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    private val wavType = MimeTypeMap.getSingleton().getMimeTypeFromExtension("wav") ?: "audio/x-wav"

    override fun findFolder(folder: FolderPath): Doc? =
        folder.segments.fold(find(rootUri)) { parent, name ->
            parent?.let(::children)?.firstOrNull { it.isFolder && it.name == name }
        }

    override fun createRoot(): Doc = throw FileNotFoundException(rootUri.toString())

    override fun findFile(ref: RecordingRef, folder: Doc): Doc =
        find(ref.uri) ?: throw FileNotFoundException(ref.uri.toString())

    override fun children(folder: Doc): List<Doc> {
        val id = DocumentsContract.getDocumentId(folder.uri)
        return query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id))
            ?: throw FileNotFoundException(folder.uri.toString())
    }

    override fun create(folder: Doc, fileName: String, isFolder: Boolean): Doc? {
        val type = when {
            isFolder -> Document.MIME_TYPE_DIR
            fileName.endsWith(".wav") -> wavType
            else -> "application/octet-stream"
        }
        val uri = DocumentsContract.createDocument(resolver, folder.uri, type, fileName)
            ?: throw IOException("Provider created nothing")
        val created = find(uri) ?: throw FileNotFoundException(uri.toString())
        if (created.name == fileName) return created
        // Providers number a taken name in their own way or append another extension.
        val renamed = try {
            rename(created, folder, fileName)
        } catch (_: Exception) {
            null
        }
        if (renamed == null) remove(created)
        return renamed
    }

    override fun rename(node: Doc, folder: Doc, fileName: String): Doc? {
        val renamed = renamed(node, fileName)
        if (renamed.name == fileName) return renamed
        // Something unlisted has the name, or the provider changed it; go back.
        renamed(renamed, node.name)
        return null
    }

    private fun renamed(node: Doc, fileName: String): Doc {
        // Null means that the document kept its uri.
        val uri = DocumentsContract.renameDocument(resolver, node.uri, fileName) ?: node.uri
        return find(uri) ?: throw FileNotFoundException(uri.toString())
    }

    override fun move(node: Doc, from: Doc, to: Doc, fileName: String): Doc? {
        if (node.flags and Document.FLAG_SUPPORTS_MOVE == 0) return moveByCopy(node, to, fileName)

        // A move keeps the name, so a new one has to be free on both sides.
        val renames = node.name != fileName
        if (renames && children(from).any { it.name.equals(fileName, ignoreCase = true) }) return null
        val named = if (renames) rename(node, from, fileName) ?: return null else node
        val uri = try {
            moveDocument(named.uri, from.uri, to.uri)
        } catch (e: Exception) {
            if (e is UnsupportedOperationException) return moveByCopy(named, to, fileName)
            if (renames) runCatching { renamed(named, node.name) }
            throw e
        } ?: return moveByCopy(named, to, fileName)
        return find(uri) ?: throw FileNotFoundException(uri.toString())
    }

    /** The source is only deleted once the copy is known to be complete. */
    private fun moveByCopy(node: Doc, to: Doc, fileName: String): Doc? {
        val target = create(to, fileName, isFolder = false) ?: return null
        try {
            copy(node, target)
        } catch (e: Exception) {
            runCatching { remove(target) }
            throw e
        }
        try {
            remove(node)
        } catch (e: Exception) {
            // Without the source, the copy is all there is.
            if (exists(node)) {
                runCatching { remove(target) }
                throw e
            }
        }
        return find(target.uri) ?: target
    }

    private fun copy(source: Doc, target: Doc) {
        val copied = open(source, writable = false).use { from ->
            open(target, writable = true).use { to ->
                val count = copy(FileInputStream(from.fileDescriptor), FileOutputStream(to.fileDescriptor))
                val expected = from.statSize.takeIf { it >= 0 } ?: source.size
                if (count != expected) throw IOException("Copied $count of $expected bytes")
                try {
                    Os.fsync(to.fileDescriptor)
                } catch (e: ErrnoException) {
                    // EINVAL: the provider hands out a pipe instead of a file.
                    if (e.errno != OsConstants.EINVAL) throw e
                }
                count
            }
        }
        val written = open(target, writable = false).use { it.statSize }.takeIf { it >= 0 } ?: find(target.uri)?.size
        if (written != copied) throw IOException("Copy has $written of $copied bytes")
    }

    /** True if unknown, so that nothing is given up by mistake. */
    private fun exists(node: Doc) = try {
        find(node.uri) != null
    } catch (_: Exception) {
        true
    }

    internal open fun moveDocument(source: Uri, from: Uri, to: Uri): Uri? =
        DocumentsContract.moveDocument(resolver, source, from, to)

    internal open fun copy(input: InputStream, output: OutputStream): Long = input.copyTo(output, 256 * 1024)

    override fun remove(node: Doc) {
        if (!DocumentsContract.deleteDocument(resolver, node.uri)) throw IOException("Provider deleted nothing")
    }

    override fun removeFolder(folder: Doc): Boolean {
        // Deleting a folder takes its content along.
        if (children(folder).isNotEmpty()) return false
        remove(folder)
        return true
    }

    override fun open(node: Doc, writable: Boolean): ParcelFileDescriptor =
        resolver.openFileDescriptor(node.uri, if (writable) "rw" else "r")
            ?: throw FileNotFoundException(node.uri.toString())

    public override fun isReachable() = try {
        find(rootUri)?.isFolder == true
    } catch (_: Exception) {
        false
    }

    private fun find(uri: Uri): Doc? = try {
        query(uri)?.firstOrNull()
    } catch (_: IllegalArgumentException) {
        // Android cannot tell whether a missing document belongs to the tree.
        null
    }

    private fun query(uri: Uri): List<Doc>? = resolver.query(uri, COLUMNS, null, null, null)?.use { row ->
        val result = mutableListOf<Doc>()
        while (row.moveToNext()) {
            val id = row.getString(0)
            val name = row.getString(1) ?: continue
            result += Doc(
                DocumentsContract.buildDocumentUriUsingTree(tree, id),
                name, row.getString(2), row.getLong(3), row.getLong(4), row.getInt(5),
            )
        }
        result
    }

    override val Doc.fileName: String get() = name
    override val Doc.isFolder: Boolean get() = mimeType == Document.MIME_TYPE_DIR
    override val Doc.size: Long get() = size
    override val Doc.modified: Long get() = modified
    override val Doc.uri: Uri get() = uri

    private companion object {
        val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
        )
    }
}
