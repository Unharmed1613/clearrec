package eu.clearrec.app.cloud

import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.time.Instant
import java.time.format.DateTimeParseException

private const val FOLDER = "application/vnd.google-apps.folder"
private const val ROOT_NAME = "clearrec"

/** 308: the piece has arrived, and more is expected. */
private const val INCOMPLETE = 308

/**
 * A visible folder in Google Drive. The scope drive.file shows the app only what it made itself. A
 * mark on the folder finds it again, also after it was renamed or moved.
 */
internal class GoogleDrive(
    tokens: CloudTokens,
    host: String = "https://www.googleapis.com",
    private val pieceBytes: Int = PIECE_BYTES,
    pause: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
) : Cloud {
    private val api = "$host/drive/v3"
    private val uploads = "$host/upload/drive/v3/files"
    private val http = CloudHttp(
        tokens,
        classify = { if (it.reason == "storageQuotaExceeded") CloudError.FULL else null },
        isPassing = { it.status == 403 && it.reason in setOf("rateLimitExceeded", "userRateLimitExceeded") },
        pause = pause,
    )

    /** Ids of folders by path in lower case; "" is the folder of the app. */
    private val folders = mutableMapOf<String, String>()

    override suspend fun account(): String =
        http.json("GET", "$api/about?fields=user(emailAddress)").optJSONObject("user")?.optString("emailAddress").orEmpty()

    override suspend fun list(): List<CloudFile> {
        val all = mutableMapOf<String, JSONObject>()
        var page = ""
        do {
            val fields = arrayOf(
                "q" to "trashed=false", "spaces" to "drive", "pageSize" to "1000",
                "fields" to "nextPageToken,files(id,name,mimeType,parents,size,modifiedTime,createdTime,appProperties)",
            )
            val next = if (page.isEmpty()) emptyArray() else arrayOf("pageToken" to page)
            val answer = http.json("GET", "$api/files?${query(*fields, *next)}")
            val files = answer.getJSONArray("files")
            for (i in 0 until files.length()) files.getJSONObject(i).let { all[it.getString("id")] = it }
            page = answer.optString("nextPageToken")
        } while (page.isNotEmpty())

        val root = all.values.filter { it.isFolder && it.optJSONObject("appProperties")?.optString("role") == "root" }
            .minByOrNull { it.optString("createdTime") }?.getString("id") ?: return emptyList()
        folders.clear()
        folders[""] = root

        /** Null if it is not below the folder of the app. */
        fun pathOf(file: JSONObject, depth: Int = 0): String? {
            if (file.getString("id") == root) return ""
            val parent = file.optJSONArray("parents")?.optString(0)?.let(all::get)
            if (parent == null || depth > 100) return null
            return pathOf(parent, depth + 1)?.let { if (it.isEmpty()) file.getString("name") else "$it/${file.getString("name")}" }
        }
        return all.values.mapNotNull { file ->
            val path = pathOf(file) ?: return@mapNotNull null
            if (file.isFolder) {
                folders.putIfAbsent(path.lowercase(), file.getString("id"))
                return@mapNotNull null
            }
            CloudFile(path, file.optLong("size"), instant(file.optString("modifiedTime")), file.getString("id"))
        }
    }

    private suspend fun folder(path: String): String = folders[path.lowercase()] ?: run {
        val metadata = JSONObject().put("mimeType", FOLDER)
        if (path.isEmpty()) {
            metadata.put("name", ROOT_NAME).put("appProperties", JSONObject().put("role", "root"))
        } else {
            metadata.put("name", path.substringAfterLast('/')).put("parents", JSONArray().put(folder(path.substringBeforeLast('/', ""))))
        }
        http.json("POST", "$api/files?fields=id", HttpBody.json(metadata)).getString("id").also { folders[path.lowercase()] = it }
    }

    override suspend fun upload(path: String, source: CloudSource, onSent: (Long) -> Unit) {
        val metadata = JSONObject().put("modifiedTime", source.modified.toString())
            .put("name", path.substringAfterLast('/')).put("parents", JSONArray().put(folder(path.substringBeforeLast('/', ""))))
        val headers = mapOf("X-Upload-Content-Type" to "audio/wav", "X-Upload-Content-Length" to "${source.size}")
        val url = "$uploads?uploadType=resumable&fields=id,size"
        val session = http.call("POST", url, headers, HttpBody.json(metadata)) { it.header("Location") }
            ?: throw CloudException(CloudError.FAILED, "no session")
        source.stream().use { input ->
            val buffer = ByteArray(pieceBytes)
            var sent = 0L
            while (sent < source.size) {
                val length = input.readPiece(buffer)
                if (length == 0) throw LocalException(java.io.EOFException())
                sendPiece(session, buffer, length, sent, source.size)
                sent += length
                onSent(sent)
            }
        }
    }

    private suspend fun sendPiece(session: String, buffer: ByteArray, length: Int, offset: Long, size: Long) {
        // What has arrived of the piece, as after a lost connection only a part may have.
        var arrived = 0
        var attempts = 0
        while (arrived < length) {
            val from = offset + arrived
            val rest = HttpBody("audio/wav", (length - arrived).toLong()) { it.write(buffer, arrived, length - arrived) }
            val range = mapOf("Content-Range" to "bytes $from-${offset + length - 1}/$size")
            val end = try {
                http.call("PUT", session, range, rest, setOf(INCOMPLETE), repeats = 0) { arrivedUntil(it, size) }
            } catch (e: CloudException) {
                if (e.error != CloudError.OFFLINE && e.error != CloudError.FAILED || ++attempts > 4) throw e
                val nothing = HttpBody("audio/wav", 0) {}
                http.call("PUT", session, mapOf("Content-Range" to "bytes */$size"), nothing, setOf(INCOMPLETE)) { arrivedUntil(it, size) }
            }
            val now = end - offset
            if (now < arrived || now > length) throw CloudException(CloudError.FAILED, "range")
            if (now.toInt() == arrived && ++attempts > 4) throw CloudException(CloudError.FAILED, "stuck")
            arrived = now.toInt()
        }
    }

    private fun arrivedUntil(answer: HttpAnswer, size: Long): Long =
        if (answer.status == INCOMPLETE) answer.header("Range")?.substringAfterLast('-')?.toLongOrNull()?.plus(1) ?: 0 else size

    override suspend fun download(file: CloudFile, read: suspend (InputStream) -> Unit) =
        http.call("GET", "$api/files/${encoded(file.id)}?alt=media", repeats = 0) { it.content(file.size, read) }

    private val JSONObject.isFolder get() = optString("mimeType") == FOLDER

    private val HttpFailure.reason: String
        get() = json.optJSONObject("error")?.optJSONArray("errors")?.optJSONObject(0)?.optString("reason").orEmpty()

    private fun instant(text: String): Instant? = try {
        Instant.parse(text)
    } catch (_: DateTimeParseException) {
        null
    }
}
