package eu.clearrec.app.cloud

import eu.clearrec.app.backup.copyChecked
import org.json.JSONObject
import java.io.InputStream
import java.time.Instant
import java.util.UUID

/** The folder [root] in the person's own Koofr storage. Koofr has no folders of apps: the token opens everything, but only this is used. */
internal class Koofr(
    tokens: CloudTokens,
    host: String = "https://app.koofr.net",
    private val root: String = "/clearrec",
    pause: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
) : Cloud {
    private val api = "$host/api/v2.1"
    private val content = "$host/content/api/v2.1"
    private val http = CloudHttp(
        tokens,
        classify = {
            val code = it.json.optJSONObject("error")?.optString("code").orEmpty()
            if (it.status == 507 || it.status == 413 || "quota" in code.lowercase()) CloudError.FULL else null
        },
        pause = pause,
    )
    private var mount: String? = null

    /** Paths of folders that exist. */
    private val folders = mutableSetOf("/")

    override suspend fun account(): String = http.json("GET", "$api/user").optString("email")

    /** The primary place. */
    private suspend fun mount(): String = mount ?: run {
        val places = http.json("GET", "$api/places").getJSONArray("places")
        val primary = (0 until places.length()).map(places::getJSONObject).firstOrNull { it.optBoolean("isPrimary") }
            ?: throw CloudException(CloudError.FAILED, "no primary place")
        encoded(primary.getString("id")).also { mount = it }
    }

    private suspend fun files(operation: String, vararg fields: Pair<String, String>) =
        "$api/mounts/${mount()}/files/$operation?${query(*fields)}"

    private suspend fun content(operation: String, vararg fields: Pair<String, String>) =
        "$content/mounts/${mount()}/files/$operation?${query(*fields)}"

    override suspend fun list(): List<CloudFile> {
        val found = mutableListOf<CloudFile>()
        val open = ArrayDeque(listOf(root))
        while (open.isNotEmpty()) {
            val folder = open.removeFirst()
            val answer = http.call("GET", files("list", "path" to folder), accepts = setOf(404)) {
                if (it.status == 404) null else it.json()
            } ?: continue
            folders += folder
            val entries = answer.getJSONArray("files")
            for (i in 0 until entries.length()) {
                val entry = entries.getJSONObject(i)
                val path = "$folder/${entry.getString("name")}"
                if (entry.optString("type") == "dir") {
                    open += path
                } else {
                    val modified = entry.optLong("modified").takeIf { it > 0 }?.let(Instant::ofEpochMilli)
                    found += CloudFile(path.removePrefix("$root/"), entry.getLong("size"), modified, path)
                }
            }
        }
        return found
    }

    private suspend fun ensureFolder(path: String) {
        if (path in folders) return
        val parent = path.substringBeforeLast('/').ifEmpty { "/" }
        ensureFolder(parent)
        val body = HttpBody.json(JSONObject().put("name", path.substringAfterLast('/')))
        // 409: it exists.
        http.call("POST", files("folder", "path" to parent), body = body, accepts = setOf(409)) {}
        folders += path
    }

    override suspend fun upload(path: String, source: CloudSource, onSent: (Long) -> Unit) {
        val full = "$root/$path"
        val folder = full.substringBeforeLast('/')
        val name = full.substringAfterLast('/')
        ensureFolder(folder)
        val url = content(
            "put", "path" to folder, "filename" to name, "info" to "true", "autorename" to "false",
            "overwrite" to "false", "modified" to "${source.modified.toEpochMilli()}",
        )
        // The name counts in the address; here it could need escaping.
        val boundary = "clearrec-${UUID.randomUUID()}"
        val head = ("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"recording.wav\"\r\n" +
            "Content-Type: audio/wav\r\n\r\n").toByteArray()
        val tail = "\r\n--$boundary--\r\n".toByteArray()
        val body = HttpBody("multipart/form-data; boundary=$boundary", head.size + source.size + tail.size) { output ->
            output.write(head)
            var sent = 0L
            source.stream().use { input ->
                input.copyChecked(output) {
                    sent += it
                    onSent(sent)
                }
            }
            output.write(tail)
        }
        // There is no way to go on in the middle, so another attempt sends all of it again.
        val size = http.call("POST", url, body = body, accepts = setOf(409), repeats = 2) { answer ->
            if (answer.status == 409) null else answer.json().optLong("size", source.size)
        } ?: sizeOf(folder, name) // The answer to an earlier attempt may have been lost although the file arrived.
        if (size != source.size) throw CloudException(CloudError.FAILED, "size")
    }

    /** -1 if there is no such file. */
    private suspend fun sizeOf(folder: String, name: String): Long {
        val entries = http.json("GET", files("list", "path" to folder)).getJSONArray("files")
        return (0 until entries.length()).map(entries::getJSONObject)
            .firstOrNull { it.optString("type") != "dir" && it.getString("name") == name }?.getLong("size") ?: -1
    }

    override suspend fun download(file: CloudFile, read: suspend (InputStream) -> Unit) =
        http.call("GET", content("get/${encoded(file.id.substringAfterLast('/'))}", "path" to file.id), repeats = 0) {
            it.content(file.size, read)
        }
}
