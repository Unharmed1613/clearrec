package eu.clearrec.app.cloud

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Instant

private val MODIFIED: Instant = Instant.parse("2026-12-24T10:11:12Z")

class CloudsTest {
    private val audio = ByteArray(2500) { it.toByte() }
    private fun source(bytes: ByteArray = audio) = CloudSource(bytes.size.toLong(), MODIFIED) { ByteArrayInputStream(bytes) }
    private suspend fun Cloud.bytes(file: CloudFile) = ByteArrayOutputStream().also { out -> download(file) { it.copyTo(out) } }.toByteArray()

    // Dropbox

    private fun dropbox(server: FakeServer, tokens: CloudTokens = FakeTokens()) =
        Dropbox(tokens, server.url, server.url, pieceBytes = 1000, pause = {})

    @Test
    fun dropboxUploadsInPiecesUnderTheRightName() {
        val received = ByteArrayOutputStream()
        var commit = JSONObject()
        FakeServer {
            val arg = JSONObject(it.header("Dropbox-API-Arg")!!)
            when (it.path) {
                "/files/upload_session/start" -> {
                    received.write(it.body)
                    Answer(200, """{"session_id":"s"}""")
                }
                "/files/upload_session/append_v2" -> {
                    assertEquals(received.size().toLong(), arg.getJSONObject("cursor").getLong("offset"))
                    received.write(it.body)
                    Answer(200, "null")
                }
                else -> {
                    assertEquals(2500L, arg.getJSONObject("cursor").getLong("offset"))
                    commit = arg.getJSONObject("commit")
                    Answer(200, "{}")
                }
            }
        }.use { server ->
            var sent = 0L
            runBlocking { dropbox(server).upload("Über/ä ☺.wav", source()) { sent = it } }
            assertEquals(2500L, sent)
        }
        assertArrayEquals(audio, received.toByteArray())
        assertEquals("/Über/ä ☺.wav", commit.getString("path"))
        assertEquals("nothing is replaced", "add", commit.getString("mode"))
        assertEquals("2026-12-24T10:11:12Z", commit.getString("client_modified"))
    }

    @Test
    fun dropboxPieceWhoseAnswerWasLostIsNotSentTwice() {
        var appended = 0
        FakeServer {
            when (it.path) {
                "/files/upload_session/start" -> Answer(200, """{"session_id":"s"}""")
                "/files/upload_session/append_v2" ->
                    if (appended++ == 0) Answer(503, "")
                    else if (appended == 2) Answer(409, """{"error_summary":"incorrect_offset/","error":{".tag":"incorrect_offset","correct_offset":2000}}""")
                    else Answer(200, "null")
                else -> Answer(200, "{}")
            }
        }.use { server ->
            runBlocking { dropbox(server).upload("a.wav", source()) {} }
            val offsets = server.requests.filter { "append" in it.path }
                .map { JSONObject(it.header("Dropbox-API-Arg")!!).getJSONObject("cursor").getLong("offset") }
            assertEquals(listOf(1000L, 1000L, 2000L), offsets)
        }
    }

    @Test
    fun dropboxListsAllPagesAndOnlyFiles() {
        fun file(path: String) = """{".tag":"file","id":"id:$path","path_display":"/$path","path_lower":"/x","size":5,"client_modified":"2026-12-24T10:11:12Z"}"""
        FakeServer {
            if (it.path.endsWith("continue")) Answer(200, """{"entries":[${file("B/b.wav")}],"has_more":false,"cursor":"c"}""")
            else Answer(200, """{"entries":[${file("a.wav")},{".tag":"folder","path_display":"/B"}],"has_more":true,"cursor":"c"}""")
        }.use { server ->
            val files = runBlocking { dropbox(server).list() }
            assertEquals(listOf("a.wav", "B/b.wav"), files.map { it.path })
            assertEquals(MODIFIED, files[0].modified)
        }
    }

    @Test
    fun aFullDropboxIsNamed() {
        FakeServer { Answer(409, """{"error_summary":"path/insufficient_space/.."}""") }.use { server ->
            val e = assertThrows(CloudException::class.java) { runBlocking { dropbox(server).upload("a.wav", source()) {} } }
            assertEquals(CloudError.FULL, e.error)
        }
    }

    // What all share

    @Test
    fun aRefusedTokenIsRenewedOnce() {
        FakeServer {
            if (it.header("Authorization") == "Bearer new") Answer(200, """{"email":"a@b"}""") else Answer(401, "{}")
        }.use { server ->
            assertEquals("a@b", runBlocking { dropbox(server).account() })
            assertEquals(2, server.requests.size)
        }
        FakeServer { Answer(401, "{}") }.use { server ->
            val e = assertThrows(CloudException::class.java) { runBlocking { dropbox(server).account() } }
            assertEquals(CloudError.SIGNED_OUT, e.error)
            assertEquals(2, server.requests.size)
        }
    }

    @Test
    fun whatPassesIsTriedAgainAndTheRestIsNot() {
        var count = 0
        FakeServer { if (count++ < 2) Answer(429, "") else Answer(200, """{"email":"a"}""") }.use { server ->
            assertEquals("a", runBlocking { dropbox(server).account() })
        }
        FakeServer { Answer(400, "") }.use { server ->
            val e = assertThrows(CloudException::class.java) { runBlocking { dropbox(server).account() } }
            assertEquals(CloudError.FAILED, e.error)
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun withoutConnectionItIsOffline() {
        val url = FakeServer { Answer() }.use { it.url }
        val e = assertThrows(CloudException::class.java) { runBlocking { Dropbox(FakeTokens(), url, url, pause = {}).account() } }
        assertEquals(CloudError.OFFLINE, e.error)
    }

    @Test
    fun troubleWithTheRecordingIsNotTakenForTroubleWithTheConnection() {
        FakeServer { Answer(200, """{"places":[{"id":"m","isPrimary":true}],"session_id":"s"}""") }.use { server ->
            val broken = CloudSource(5, MODIFIED) { throw IOException("card is out") }
            for (cloud in listOf(dropbox(server), koofr(server))) {
                val e = assertThrows(LocalException::class.java) { runBlocking { cloud.upload("a.wav", broken) {} } }
                assertEquals("card is out", e.cause.message)
            }
        }
    }

    @Test
    fun aDownloadThatEndsTooEarlyFails() {
        FakeServer { Answer(200, ByteArray(10)) }.use { server ->
            val e = assertThrows(CloudException::class.java) {
                runBlocking { dropbox(server).bytes(CloudFile("a.wav", 11, null, "id:a")) }
            }
            assertEquals(CloudError.OFFLINE, e.error)
            assertEquals(10, runBlocking { dropbox(server).bytes(CloudFile("a.wav", 10, null, "id:a")) }.size)
        }
    }

    @Test
    fun aFullPhoneIsNotTakenForTroubleWithTheConnection() {
        FakeServer { Answer(200, ByteArray(10)) }.use { server ->
            assertThrows(LocalException::class.java) {
                runBlocking { dropbox(server).download(CloudFile("a.wav", 10, null, "id:a")) { throw IOException("full") } }
            }
        }
    }

    // Koofr

    private fun koofr(server: FakeServer) = Koofr(FakeTokens(), server.url, pause = {})

    @Test
    fun koofrCreatesTheFoldersAndSendsTheFile() {
        val folders = mutableListOf<String>()
        FakeServer {
            when {
                it.path == "/api/v2.1/places" -> Answer(200, """{"places":[{"id":"x"},{"id":"m 1","isPrimary":true}]}""")
                it.path.endsWith("/files/folder") -> {
                    folders += it.fields["path"] + " + " + JSONObject(it.text).getString("name")
                    if (folders.size == 1) Answer(409, "{}") else Answer(200, "{}")
                }
                else -> Answer(200, """{"size":2500}""")
            }
        }.use { server ->
            runBlocking { koofr(server).upload("Über/ä & b.wav", source()) {} }
            assertEquals(listOf("/ + clearrec", "/clearrec + Über"), folders)
            val put = server.requests.last()
            assertEquals("/content/api/v2.1/mounts/m 1/files/put", put.path)
            assertEquals("/clearrec/Über", put.fields["path"])
            assertEquals("ä & b.wav", put.fields["filename"])
            assertEquals("false", put.fields["overwrite"])
            assertEquals("${MODIFIED.toEpochMilli()}", put.fields["modified"])
            // Exactly the audio between the head and the tail.
            val text = String(put.body, Charsets.ISO_8859_1)
            val start = text.indexOf("\r\n\r\n") + 4
            assertArrayEquals(audio, put.body.copyOfRange(start, text.lastIndexOf("\r\n--clearrec-")))
        }
    }

    @Test
    fun koofrListsFoldersBelowAndNothingIfThereIsNone() {
        FakeServer {
            when {
                it.path == "/api/v2.1/places" -> Answer(200, """{"places":[{"id":"m","isPrimary":true}]}""")
                it.fields["path"] == "/clearrec" -> Answer(200, """{"files":[{"name":"B","type":"dir"},{"name":"a.wav","type":"file","size":5,"modified":1000}]}""")
                it.fields["path"] == "/clearrec/B" -> Answer(200, """{"files":[{"name":"b.wav","type":"file","size":6,"modified":1000}]}""")
                else -> Answer(404, "{}")
            }
        }.use { server ->
            val files = runBlocking { koofr(server).list() }
            assertEquals(listOf("a.wav" to 5L, "B/b.wav" to 6L), files.map { it.path to it.size })
            assertEquals(emptyList<CloudFile>(), runBlocking { Koofr(FakeTokens(), server.url, "/none", pause = {}).list() })
        }
    }

    @Test
    fun koofrConflictOnlyCountsAsSavedIfTheFileIsReallyThere() {
        for ((files, isThere) in listOf(
            """{"name":"a.wav","type":"file","size":2500}""" to true,
            """{"name":"a.wav","type":"file","size":2499}""" to false,
            """{"name":"a.wav","type":"dir","size":2500}""" to false,
            "" to false,
        )) FakeServer {
            when {
                it.path == "/api/v2.1/places" -> Answer(200, """{"places":[{"id":"m","isPrimary":true}]}""")
                it.path.endsWith("/files/folder") -> Answer(200, "{}")
                it.path.endsWith("/files/list") -> Answer(200, """{"files":[$files]}""")
                else -> Answer(409, "{}")
            }
        }.use { server ->
            val upload = { runBlocking { koofr(server).upload("a.wav", source()) {} } }
            if (isThere) upload() else assertEquals(CloudError.FAILED, assertThrows(CloudException::class.java) { upload() }.error)
        }
    }

    // Google Drive

    /** Enough of Google Drive: folders, resumable uploads, listing. */
    private class FakeDrive(private val atPiece: (Int) -> String? = { null }) : (Request) -> Answer {
        val files = mutableListOf<JSONObject>()
        val contents = mutableMapOf<String, ByteArrayOutputStream>()
        lateinit var url: String
        private var pieces = 0

        override fun invoke(request: Request): Answer = when {
            request.method == "GET" -> Answer(200, JSONObject().put("files", JSONArray(files)).toString())
            request.path == "/drive/v3/files" -> {
                val id = "folder${files.size}"
                files += JSONObject(request.text).put("id", id).put("createdTime", "$id")
                Answer(200, """{"id":"$id"}""")
            }
            request.method == "POST" -> {
                val id = "file${files.size}"
                files += JSONObject(request.text).put("id", id).put("size", "2500")
                contents[id] = ByteArrayOutputStream()
                Answer(200, headers = mapOf("Location" to "$url/session/$id"))
            }
            else -> piece(request)
        }

        private fun piece(request: Request): Answer {
            val content = contents.getValue(request.path.removePrefix("/session/"))
            val range = request.header("Content-Range")!!
            val total = range.substringAfter('/').toInt()
            val special = if (range.startsWith("bytes */")) null else {
                assertEquals(content.size().toString(), range.removePrefix("bytes ").substringBefore('-'))
                atPiece(pieces++)
            }
            // Of an interrupted piece, only a part may have arrived.
            content.write(if (special == "half") request.body.copyOf(request.body.size / 2) else request.body)
            if (special != null) return Answer(dropped = true)
            if (content.size() == total) return Answer(200, "{}")
            return Answer(308, headers = if (content.size() == 0) emptyMap() else mapOf("Range" to "bytes=0-${content.size() - 1}"))
        }
    }

    private fun withDrive(drive: FakeDrive, test: suspend (GoogleDrive) -> Unit) = FakeServer(drive).use { server ->
        drive.url = server.url
        runBlocking { test(GoogleDrive(FakeTokens(), server.url, pieceBytes = 1000, pause = {})) }
    }

    @Test
    fun driveUploadsIntoItsFolderAndFindsItAgain() {
        val drive = FakeDrive()
        withDrive(drive) { cloud ->
            assertEquals(emptyList<CloudFile>(), cloud.list())
            cloud.upload("Über/a.wav", source()) {}
            cloud.upload("Über/b.wav", source()) {}
        }
        assertEquals(listOf("clearrec", "Über", "a.wav", "b.wav"), drive.files.map { it.getString("name") })
        for (content in drive.contents.values) assertArrayEquals(audio, content.toByteArray())
        withDrive(drive) { cloud ->
            val files = cloud.list()
            assertEquals(listOf("Über/a.wav", "Über/b.wav"), files.map { it.path })
            cloud.upload("Über/c.wav", source()) {}
        }
        assertEquals("no second folder", 5, drive.files.size)
    }

    @Test
    fun driveGoesOnWhereAnInterruptedPieceEnded() {
        for (loss in listOf("half", "all")) for (at in 0..2) {
            val drive = FakeDrive { if (it == at) loss else null }
            withDrive(drive) { cloud ->
                cloud.list()
                cloud.upload("a.wav", source()) {}
            }
            assertArrayEquals("$loss of piece $at lost", audio, drive.contents.values.single().toByteArray())
        }
    }

    @Test
    fun aFullDriveIsNamed() {
        FakeServer { Answer(403, """{"error":{"errors":[{"reason":"storageQuotaExceeded"}]}}""") }.use { server ->
            val e = assertThrows(CloudException::class.java) { runBlocking { GoogleDrive(FakeTokens(), server.url, pause = {}).list() } }
            assertEquals(CloudError.FULL, e.error)
            assertTrue(server.requests.size == 1)
        }
    }
}
