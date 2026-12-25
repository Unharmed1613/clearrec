package eu.clearrec.app.cloud

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant

enum class CloudProvider { KOOFR, GOOGLE_DRIVE, DROPBOX }

enum class CloudError {
    /** The access was withdrawn or has expired; the user has to sign in again. */
    SIGNED_OUT,
    OFFLINE,

    /** No room left in the cloud. */
    FULL,
    FAILED,
}

/** The message never holds tokens, names or addresses. */
class CloudException(val error: CloudError, message: String = "", cause: Throwable? = null) :
    IOException("Cloud: $error $message", cause)

/** [path] is relative to the folder of the app. [id] is whatever the service calls the file. */
data class CloudFile(val path: String, val size: Long, val modified: Instant?, val id: String)

/** What is to be uploaded. [open] may be called again for another attempt; the stream is closed. */
class CloudSource(val size: Long, val modified: Instant, private val open: suspend () -> InputStream) {
    /** Fails with a [LocalException], not to be taken for trouble with the connection. */
    internal suspend fun stream(): InputStream = MarkedStream(
        try {
            open()
        } catch (e: IOException) {
            throw LocalException(e)
        },
        ::LocalException,
    )
}

/** Reading or writing the recording on the phone failed, not the way to the cloud. */
class LocalException(override val cause: IOException) : Exception(cause)

/** Reading fails with what [mark] makes of the reason. */
internal class MarkedStream(input: InputStream, private val mark: (IOException) -> Exception) : FilterInputStream(input) {
    override fun read(): Int = marked { super.read() }
    override fun read(b: ByteArray, off: Int, len: Int): Int = marked { super.read(b, off, len) }

    private inline fun marked(read: () -> Int): Int = try {
        read()
    } catch (e: IOException) {
        throw mark(e)
    }
}

/** The folder of the app at a cloud service. Every function throws [CloudException], or [LocalException] if it is about the phone. */
interface Cloud {
    /** To show whose cloud it is; may be empty. */
    suspend fun account(): String

    /** All files, also in the folders below. */
    suspend fun list(): List<CloudFile>

    /**
     * After [list]. A file only appears once it is complete. One that is there already is not replaced.
     * [onSent] gets the bytes sent so far, which may go back after a failed attempt.
     */
    suspend fun upload(path: String, source: CloudSource, onSent: (Long) -> Unit)

    /** Complete, or it fails. */
    suspend fun download(file: CloudFile, read: suspend (InputStream) -> Unit)
}

interface CloudTokens {
    suspend fun access(): String

    /** Another one, because the service refused [old]. */
    suspend fun renewed(old: String): String
}
