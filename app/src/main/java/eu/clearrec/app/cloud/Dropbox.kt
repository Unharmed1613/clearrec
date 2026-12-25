package eu.clearrec.app.cloud

import org.json.JSONObject
import java.io.InputStream
import java.time.Instant
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

/** The app's own folder in Dropbox; nothing else can be reached. */
internal class Dropbox(
    tokens: CloudTokens,
    private val api: String = "https://api.dropboxapi.com/2",
    private val content: String = "https://content.dropboxapi.com/2",
    private val pieceBytes: Int = PIECE_BYTES,
    pause: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
) : Cloud {
    private val http = CloudHttp(
        tokens,
        classify = { if ("insufficient_space" in it.summary) CloudError.FULL else null },
        isPassing = { "too_many_write_operations" in it.summary },
        pause = pause,
    )

    // It wants a body of "null" where there is nothing to say.
    override suspend fun account(): String =
        http.json("POST", "$api/users/get_current_account", HttpBody.of("application/json", "null".toByteArray()))
            .optString("email")

    override suspend fun list(): List<CloudFile> {
        val files = mutableListOf<CloudFile>()
        var page = http.json(
            "POST", "$api/files/list_folder", HttpBody.json(JSONObject().put("path", "").put("recursive", true).put("limit", 2000)),
        )
        while (true) {
            val entries = page.getJSONArray("entries")
            for (i in 0 until entries.length()) {
                val entry = entries.getJSONObject(i)
                if (entry.optString(".tag") != "file") continue
                val path = entry.optString("path_display").ifEmpty { entry.getString("path_lower") }
                files += CloudFile(path.removePrefix("/"), entry.getLong("size"), instant(entry.optString("client_modified")), entry.getString("id"))
            }
            if (!page.optBoolean("has_more")) return files
            val cursor = JSONObject().put("cursor", page.getString("cursor"))
            page = http.json("POST", "$api/files/list_folder/continue", HttpBody.json(cursor))
        }
    }

    override suspend fun upload(path: String, source: CloudSource, onSent: (Long) -> Unit) {
        source.stream().use { input ->
            val buffer = ByteArray(pieceBytes)
            var length = input.readPiece(buffer)
            val session = send("upload_session/start", JSONObject(), buffer, length) { it.json().getString("session_id") }
            var sent = length.toLong()
            onSent(sent)
            while (length == buffer.size) {
                length = input.readPiece(buffer)
                if (length == 0) break
                append(session, sent, buffer, length)
                sent += length
                onSent(sent)
            }
            finish(session, sent, path, source.modified)
        }
    }

    private fun cursor(session: String, offset: Long) = JSONObject().put("session_id", session).put("offset", offset)

    private suspend fun append(session: String, offset: Long, buffer: ByteArray, length: Int) =
        send("upload_session/append_v2", JSONObject().put("cursor", cursor(session, offset)), buffer, length, setOf(409)) {
            // The answer to an earlier attempt was lost, but the piece had arrived.
            if (it.isOk || correctOffset(it.failure()) == offset + length) return@send
            throw CloudException(CloudError.FAILED, "append")
        }

    private fun correctOffset(failure: HttpFailure): Long =
        failure.json.optJSONObject("error")?.optLong("correct_offset", -1) ?: -1

    private suspend fun finish(session: String, size: Long, path: String, modified: Instant) {
        val commit = JSONObject().put("path", "/$path").put("mode", "add").put("autorename", false).put("mute", true)
            .put("client_modified", modified.truncatedTo(ChronoUnit.SECONDS).toString())
        val arg = JSONObject().put("cursor", cursor(session, size)).put("commit", commit)
        send("upload_session/finish", arg, ByteArray(0), 0) {}
    }

    override suspend fun download(file: CloudFile, read: suspend (InputStream) -> Unit) =
        http.call(
            "POST", "$content/files/download", mapOf("Dropbox-API-Arg" to ascii(JSONObject().put("path", file.id))), repeats = 0,
        ) { it.content(file.size, read) }

    private suspend fun <T> send(
        route: String, arg: JSONObject, buffer: ByteArray, length: Int, accepts: Set<Int> = emptySet(), read: suspend (HttpAnswer) -> T,
    ): T = http.call(
        "POST", "$content/files/$route", mapOf("Dropbox-API-Arg" to ascii(arg)),
        HttpBody.of("application/octet-stream", buffer, length), accepts, read = read,
    )

    private val HttpFailure.summary get() = json.optString("error_summary")

    private fun instant(text: String): Instant? = try {
        Instant.parse(text)
    } catch (_: DateTimeParseException) {
        null
    }

    companion object {
        /** Headers hold only ASCII. */
        fun ascii(json: JSONObject): String =
            json.toString().map { if (it.code < 0x7f) it.toString() else "\\u%04x".format(it.code) }.joinToString("")
    }
}
