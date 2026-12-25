package eu.clearrec.app.cloud

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

private const val TIMEOUT_MS = 60_000
private const val REPEATS = 4
private const val FIRST_PAUSE_MS = 1_000L
private const val LONGEST_PAUSE_MS = 60_000L
private const val MAX_ERROR_CHARS = 16 * 1024
private const val MAX_JSON_CHARS = 32 * 1024 * 1024

internal class HttpBody(val type: String, val length: Long, val write: suspend (OutputStream) -> Unit) {
    companion object {
        fun of(type: String, bytes: ByteArray, length: Int = bytes.size) =
            HttpBody(type, length.toLong()) { it.write(bytes, 0, length) }

        fun json(json: JSONObject) = of("application/json; charset=utf-8", json.toString().toByteArray())
        fun form(vararg fields: Pair<String, String>) =
            of("application/x-www-form-urlencoded", query(*fields).toByteArray())
    }
}

internal fun query(vararg fields: Pair<String, String>): String =
    fields.joinToString("&") { (name, value) -> encoded(name) + "=" + encoded(value) }

internal fun encoded(text: String): String = URLEncoder.encode(text, "UTF-8").replace("+", "%20")

/** [text] is the beginning of the answer if [isOk] is false. */
internal class HttpFailure(val status: Int, val text: String, val retryAfterMs: Long) {
    val json: JSONObject
        get() = try {
            JSONObject(text)
        } catch (_: JSONException) {
            JSONObject()
        }
}

internal class HttpAnswer(private val connection: HttpURLConnection) {
    val status: Int = connection.responseCode
    val isOk get() = status in 200..299
    fun header(name: String): String? = connection.getHeaderField(name)
    fun stream(): InputStream = connection.inputStream ?: throw IOException("No answer")

    fun json(): JSONObject = try {
        JSONObject(stream().use { it.readText(MAX_JSON_CHARS) }.ifEmpty { "{}" })
    } catch (e: JSONException) {
        throw IOException("Not the expected answer", e)
    }

    /** Trouble while reading the answer is the connection's, everything else is not. */
    suspend fun content(size: Long, read: suspend (InputStream) -> Unit) {
        var bytes = 0L
        stream().use { input ->
            val counted = object : FilterInputStream(input) {
                override fun read(): Int = super.read().also { if (it >= 0) bytes++ }
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, len).also { if (it > 0) bytes += it }
            }
            val marked = MarkedStream(counted) { CloudException(CloudError.OFFLINE, cause = it) }
            try {
                read(CompleteStream(marked) { bytes == size })
            } catch (e: CloudException) {
                throw e
            } catch (e: IOException) {
                throw LocalException(e)
            }
        }
    }

    /** Fails at its end unless [isComplete], so that nobody takes half a file for a whole one. */
    private class CompleteStream(input: InputStream, private val isComplete: () -> Boolean) : FilterInputStream(input) {
        override fun read(): Int = super.read().also { if (it < 0) check() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it < 0) check() }
        private fun check() {
            if (!isComplete()) throw CloudException(CloudError.OFFLINE, "incomplete")
        }
    }

    fun failure() = HttpFailure(
        status, connection.errorStream?.use { it.readText(MAX_ERROR_CHARS) }.orEmpty(),
        (header("Retry-After")?.toLongOrNull() ?: 0) * 1000,
    )

    private fun InputStream.readText(most: Int): String {
        val reader = reader()
        val text = StringBuilder()
        val buffer = CharArray(8192)
        while (text.length < most) {
            val count = reader.read(buffer)
            if (count < 0) break
            text.appendRange(buffer, 0, count)
        }
        return text.toString()
    }
}

/** One request, without signing in and without another attempt. Throws [IOException]. */
internal suspend fun <T> send(
    method: String, url: String, headers: Map<String, String> = emptyMap(), body: HttpBody? = null,
    read: suspend (HttpAnswer) -> T,
): T = withContext(Dispatchers.IO) {
    val connection = URL(url).openConnection() as HttpURLConnection
    try {
        connection.requestMethod = method
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        connection.useCaches = false
        // It would take the token along to another host. And 308 means something else to Google Drive.
        connection.instanceFollowRedirects = false
        for ((name, value) in headers) connection.setRequestProperty(name, value)
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", body.type)
            connection.setFixedLengthStreamingMode(body.length)
            connection.outputStream.use { body.write(it) }
        }
        read(HttpAnswer(connection))
    } finally {
        connection.disconnect()
    }
}

/**
 * Requests with a token. A refused one is renewed once. What may pass, like too many requests or a
 * lost connection, is tried again after a growing pause. [classify] knows the service's own errors;
 * null leaves it to the status.
 */
internal class CloudHttp(
    private val tokens: CloudTokens,
    private val classify: (HttpFailure) -> CloudError?,
    private val isPassing: (HttpFailure) -> Boolean = { false },
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    /** [accepts]: also these statuses are an answer and not a failure. [repeats]: the caller tries again itself if 0. */
    suspend fun <T> call(
        method: String, url: String, headers: Map<String, String> = emptyMap(), body: HttpBody? = null,
        accepts: Set<Int> = emptySet(), repeats: Int = REPEATS, read: suspend (HttpAnswer) -> T,
    ): T {
        var token = tokens.access()
        var isRenewed = false
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            var wait = 0L
            val problem: CloudException = try {
                var failure: HttpFailure? = null
                var result: Result<T>? = null
                send(method, url, headers + ("Authorization" to "Bearer $token"), body) {
                    if (it.isOk || it.status in accepts) result = Result.success(read(it)) else failure = it.failure()
                }
                result?.let { return it.getOrThrow() }
                val failed = checkNotNull(failure)
                if (failed.status == 401) {
                    if (isRenewed) throw CloudException(CloudError.SIGNED_OUT, "401")
                    token = tokens.renewed(token)
                    isRenewed = true
                    continue
                }
                val problem = CloudException(classify(failed) ?: CloudError.FAILED, "${failed.status}")
                val mayPass = failed.status == 429 || failed.status >= 500 && failed.status != 507 || isPassing(failed)
                if (!mayPass || failed.retryAfterMs > LONGEST_PAUSE_MS) throw problem
                wait = failed.retryAfterMs
                problem
            } catch (e: CancellationException) {
                throw e
            } catch (e: CloudException) {
                throw e
            } catch (e: IOException) {
                CloudException(CloudError.OFFLINE, cause = e)
            }
            if (attempt >= repeats) throw problem
            pause(maxOf(wait, FIRST_PAUSE_MS shl attempt++))
        }
    }

    suspend fun json(method: String, url: String, body: HttpBody? = null, headers: Map<String, String> = emptyMap()) =
        call(method, url, headers, body) { it.json() }
}

/** Fills [buffer] unless the stream ends before; returns how much there is. */
internal fun InputStream.readPiece(buffer: ByteArray): Int {
    var length = 0
    while (length < buffer.size) {
        val count = read(buffer, length, buffer.size - length)
        if (count < 0) break
        length += count
    }
    return length
}

/** Large enough to be fast, small enough to be kept for another attempt. Google wants a multiple of 256 KB. */
internal const val PIECE_BYTES = 8 * 1024 * 1024
