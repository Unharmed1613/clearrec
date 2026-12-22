package eu.clearrec.app.storage

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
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

    override val location: String = tree.toString()

    private val wavType = MimeTypeMap.getSingleton().getMimeTypeFromExtension("wav") ?: "audio/x-wav"

    override fun findFolder(folder: FolderPath): Doc? =
        folder.segments.fold(find(rootUri)) { parent, name ->
            parent?.let(::children)?.firstOrNull { it.isFolder && it.name == name }
        }

    override fun createRoot(): Doc = throw FileNotFoundException(rootUri.toString())

    override fun findFile(ref: RecordingRef, folder: Doc): Doc =
        // The storage location may have changed since the recording was listed.
        ref.uri.takeIf { it.toString().startsWith("$tree/document/") }?.let(::find)
            ?: throw FileNotFoundException(ref.uri.toString())

    /** Waits for providers that answer with what they have and load the rest. */
    override fun children(folder: Doc): List<Doc> {
        repeat(LOADING_ATTEMPTS) {
            childrenNow(folder)?.let { return it }
            Thread.sleep(LOADING_PAUSE_MS)
        }
        throw IOException("Provider is still loading")
    }

    /** Null if the provider is still loading. */
    private fun childrenNow(folder: Doc): List<Doc>? {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(folder.uri))
        val cursor = resolver.query(uri, COLUMNS, null, null, null) ?: throw FileNotFoundException(uri.toString())
        return cursor.use {
            val extras = extras(it)
            extras.getString(DocumentsContract.EXTRA_ERROR)?.let { error -> throw IOException(error) }
            if (extras.getBoolean(DocumentsContract.EXTRA_LOADING)) null else it.docs()
        }
    }

    internal open fun name(cursor: Cursor): String? = cursor.getString(1)

    internal open fun flags(cursor: Cursor): Int = cursor.getInt(5)

    internal open fun extras(cursor: Cursor): Bundle = cursor.extras ?: Bundle.EMPTY

    override fun create(folder: Doc, fileName: String, isFolder: Boolean): Doc? = synchronized(nameLock) {
        createLocked(folder, fileName, isFolder)
    }

    private fun createLocked(folder: Doc, fileName: String, isFolder: Boolean): Doc? {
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
        } catch (e: Exception) {
            runCatching { remove(created) }
            throw e
        }
        if (renamed == null) remove(created)
        return renamed
    }

    override fun rename(node: Doc, folder: Doc, fileName: String): Doc? = synchronized(nameLock) {
        val renamed = renamed(node, fileName)
        if (renamed.name == fileName) return renamed
        // Something unlisted has the name, or the provider changed it; go back.
        renamed(renamed, node.name)
        null
    }

    private fun renamed(node: Doc, fileName: String): Doc {
        val uri = renameDocument(node.uri, fileName)
        val renamed = find(uri ?: node.uri) ?: throw FileNotFoundException((uri ?: node.uri).toString())
        // Null means that it failed. That is no taken name, for which others would be tried.
        if (uri == null && renamed.name == node.name && node.name != fileName) throw IOException("Not renamed")
        return renamed
    }

    internal open fun renameDocument(document: Uri, name: String): Uri? =
        DocumentsContract.renameDocument(resolver, document, name)

    override fun move(node: Doc, from: Doc, to: Doc, fileName: String): Doc? {
        if (node.flags and Document.FLAG_SUPPORTS_MOVE == 0) return moveByCopy(node, to, fileName)

        // A move keeps the name, so a new one has to be free on both sides.
        val renames = node.name != fileName
        if (renames && children(from).any { it.name.equals(fileName, ignoreCase = true) }) return null
        val named = if (renames) rename(node, from, fileName) ?: return null else node
        var failure: Exception? = null
        val uri = try {
            moveDocument(named.uri, from.uri, to.uri)
        } catch (e: Exception) {
            failure = e
            null
        }
        if (uri != null) return find(uri) ?: throw FileNotFoundException(uri.toString())

        // Whatever comes next, the caller's reference has to stay valid.
        val original = if (renames) runCatching { renamed(named, node.name) }.getOrDefault(named) else node
        if (failure != null && failure !is UnsupportedOperationException) throw failure
        return moveByCopy(original, to, fileName)
    }

    /** The source is only deleted once the copy is known to be complete. */
    private fun moveByCopy(node: Doc, to: Doc, fileName: String): Doc? {
        checkDeletable(node)
        val target = create(to, fileName, isFolder = false) ?: return null
        try {
            copy(node, target)
        } catch (e: Exception) {
            runCatching { remove(target) }
            throw e
        }
        // If this fails, there are two of them, which is better than none.
        runCatching { remove(node) }
        return find(target.uri) ?: target
    }

    private fun copy(source: Doc, target: Doc) {
        val copied = open(source, writable = false).use { from ->
            open(target, writable = true).use { to ->
                val count = copy(FileInputStream(from.fileDescriptor), FileOutputStream(to.fileDescriptor))
                val expected = from.statSize.takeIf { it >= 0 } ?: source.size
                if (count != expected) throw IOException("Copied $count of $expected bytes")
                syncFile(to.fileDescriptor)
                count
            }
        }
        val written = open(target, writable = false).use { it.statSize }.takeIf { it >= 0 } ?: find(target.uri)?.size
        if (written != copied) throw IOException("Copy has $written of $copied bytes")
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
        synchronized(nameLock) {
            // Again, as a recording may have started in it; without waiting.
            val now = childrenNow(folder) ?: throw IOException("Provider is still loading")
            if (now.isNotEmpty()) return false
            remove(folder)
        }
        return true
    }

    override fun open(node: Doc, writable: Boolean): ParcelFileDescriptor =
        resolver.openFileDescriptor(node.uri, if (writable) "rw" else "r")
            ?: throw FileNotFoundException(node.uri.toString())

    override fun checkDeletable(node: Doc) {
        if (node.flags and Document.FLAG_SUPPORTS_DELETE == 0) throw StorageException(StorageError.NO_ACCESS)
    }

    override fun checkRenamable(node: Doc) {
        if (node.flags and Document.FLAG_SUPPORTS_RENAME == 0) throw StorageException(StorageError.CANNOT_RENAME)
    }

    /** Providers have no function for it, and Android refuses it for their files. */
    override fun setModified(node: Doc, time: Long) = Unit

    public override fun isReachable() = try {
        find(rootUri)?.isFolder == true
    } catch (_: Exception) {
        false
    }

    private fun find(uri: Uri): Doc? = try {
        resolver.query(uri, COLUMNS, null, null, null)?.use { it.docs() }?.firstOrNull()
    } catch (_: IllegalArgumentException) {
        // Android cannot tell whether a missing document belongs to the tree.
        null
    }

    private fun Cursor.docs(): List<Doc> = buildList {
        while (moveToNext()) {
            add(
                Doc(
                    DocumentsContract.buildDocumentUriUsingTree(tree, getString(0)),
                    // Unnamed ones still count when a folder is checked for content.
                    name(this@docs).orEmpty(), getString(2), getLong(3), getLong(4), flags(this@docs),
                ),
            )
        }
    }

    override val Doc.fileName: String get() = name
    override val Doc.isFolder: Boolean get() = mimeType == Document.MIME_TYPE_DIR
    override val Doc.size: Long get() = size
    override val Doc.modified: Long get() = modified
    override val Doc.uri: Uri get() = uri

    private companion object {
        const val LOADING_ATTEMPTS = 15
        const val LOADING_PAUSE_MS = 200L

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
