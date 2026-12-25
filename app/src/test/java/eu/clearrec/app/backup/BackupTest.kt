package eu.clearrec.app.backup

import eu.clearrec.app.cloud.Cloud
import eu.clearrec.app.cloud.CloudError
import eu.clearrec.app.cloud.CloudException
import eu.clearrec.app.cloud.CloudFile
import eu.clearrec.app.cloud.CloudSource
import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.wavHeader
import eu.clearrec.app.edit.TestStore
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.StorageError
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class BackupTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private lateinit var from: File
    private lateinit var to: File

    @Before
    fun setUp() {
        from = temporary.newFolder("from")
        to = temporary.newFolder("to")
        wav(from, "a", 1000)
        wav(from, "ä ☺", 200_000)
    }

    private fun wav(dir: File, name: String, bytes: Int, fill: Int = 7) = File(dir, "$name.wav").apply {
        writeBytes(wavHeader(AudioFormat(), bytes.toLong()) + kotlin.random.Random(fill).nextBytes(bytes))
        setLastModified(1_700_000_000_000)
    }

    private fun content(dir: File) = dir.listFiles()!!.associate { it.name to it.readBytes().toList() }

    private fun backup(): ByteArray = ByteArrayOutputStream().also { out ->
        runBlocking {
            val store = TestStore(from)
            BackupFile.write(out, store, store.listRecordings(FolderPath.ROOT), "NAME", mapOf("file:a.wav" to 1234L))
        }
    }.toByteArray()

    private fun restore(bytes: ByteArray): Tally = runBlocking {
        BackupFile.read(ByteArrayInputStream(bytes), Restorer(TestStore(to)))
    }

    @Test
    fun whatWasSavedComesBackAsItWas() {
        val positions = mutableMapOf<String, Long>()
        var order: String? = null
        val tally = runBlocking {
            BackupFile.read(
                ByteArrayInputStream(backup()), Restorer(TestStore(to)),
                onExtras = { order = it }, onRestored = { ref, position -> positions[ref.name] = position },
            )
        }
        assertEquals(Tally(done = 2), tally)
        assertEquals(content(from), content(to))
        assertEquals(1_700_000_000_000, File(to, "a.wav").lastModified())
        assertEquals(mapOf("a" to 1234L, "ä ☺" to 0L), positions)
        assertEquals("NAME", order)
    }

    @Test
    fun restoringAgainAddsNothing() {
        val bytes = backup()
        restore(bytes)
        assertEquals(Tally(present = 2), restore(bytes))
        assertEquals(2, to.list()!!.size)
    }

    @Test
    fun anotherRecordingOfTheSameNameStaysAndIsNotAddedTwice() {
        wav(to, "a", 500, fill = 3)
        val before = File(to, "a.wav").readBytes().toList()
        restore(backup())
        assertEquals(before, content(to)["a.wav"])
        assertEquals(content(from)["a.wav"], content(to)["a (2).wav"])
        assertEquals(Tally(present = 2), restore(backup()))
        assertEquals(3, to.list()!!.size)
    }

    @Test
    fun aFileThatWasCutOffLeavesNoHalfRecording() {
        val bytes = backup()
        // Somewhere in the second recording.
        assertThrows(BadBackupException::class.java) { restore(bytes.copyOf(bytes.size * 2 / 3)) }
        for ((name, content) in content(to)) assertEquals(content(from)[name], content)
    }

    @Test
    fun recordingsMissingInTheFileAreCounted() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { copy ->
            ZipInputStream(ByteArrayInputStream(backup())).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name.endsWith("/a.wav")) continue
                    copy.putNextEntry(ZipEntry(entry.name))
                    zip.copyTo(copy)
                }
            }
        }
        assertEquals(Tally(done = 1, failed = 1), restore(out.toByteArray()))
    }

    private fun zip(vararg entries: Pair<String, String>) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { for ((name, text) in entries) { it.putNextEntry(ZipEntry(name)); it.write(text.toByteArray()) } }
    }.toByteArray()

    @Test
    fun otherFilesAreRefused() {
        for (bytes in listOf(ByteArray(0), ByteArray(100), zip("x" to "y"), zip("backup.json" to "no"), zip("backup.json" to """{"app":"clearhabits","format":1}"""))) {
            assertThrows(BadBackupException::class.java) { restore(bytes) }
        }
        assertThrows(NewerBackupException::class.java) { restore(zip("backup.json" to """{"app":"clearrec","format":2}""")) }
    }

    @Test
    fun nothingLeadsOutOfTheStorageLocation() {
        assertEquals("A/b.wav", BackupPath.parse("A/b.wav").toString())
        assertNull(BackupPath.parse("../b.wav"))
        assertNull(BackupPath.parse("A//b.wav"))
        assertNull(BackupPath.parse("/b.wav"))
        assertNull(BackupPath.parse("b.txt"))
        assertNull(BackupPath.parse(".wav"))
        assertEquals("trash/b.wav", BackupPath.parse(".trash/b.wav").toString())
        assertEquals("_b.wav", BackupPath.parse("..\\b.wav").toString())
    }

    // In the cloud

    private class FakeCloud : Cloud {
        val files = linkedMapOf<String, Pair<ByteArray, Instant>>()
        var failsAt: String? = null
        val refuses = mutableMapOf<String, Exception>()
        override suspend fun account() = ""
        override suspend fun list() = files.map { (path, file) -> CloudFile(path, file.first.size.toLong(), file.second, path) }
        override suspend fun upload(path: String, source: CloudSource, onSent: (Long) -> Unit) {
            check(path !in files) { "Nothing is replaced" }
            refuses[path]?.let { throw it }
            files[path] = source.stream().use { it.readBytes() } to source.modified
        }

        override suspend fun download(file: CloudFile, read: suspend (InputStream) -> Unit) {
            read(files.getValue(file.id).first.inputStream())
            if (file.path == failsAt) throw CloudException(CloudError.OFFLINE)
        }
    }

    private val cloud = FakeCloud()
    private fun upload() = runBlocking {
        val store = TestStore(from)
        CloudBackup.upload(cloud, store, store.listRecordings(FolderPath.ROOT))
    }

    @Test
    fun onlyWhatIsMissingInTheCloudIsUploaded() {
        assertEquals(Tally(done = 2), upload())
        assertEquals(Tally(present = 2), upload())
        wav(from, "new", 300)
        wav(from, "a", 600)
        assertEquals(Tally(done = 2, present = 1), upload())
        assertEquals("what has the name of another one gets a number", content(from)["a.wav"], cloud.files.getValue("a (2).wav").first.toList())
        assertEquals("the other one stays", 1044, cloud.files.getValue("a.wav").first.size)
        assertEquals(Tally(present = 3), upload())
    }

    @Test
    fun aRecordingTheCloudRefusesDoesNotKeepTheOthersFromBeingSaved() {
        cloud.refuses["a.wav"] = CloudException(CloudError.FAILED)
        assertEquals(Tally(done = 1, failed = 1), upload())
        assertEquals(setOf("ä ☺.wav"), cloud.files.keys)
        cloud.refuses["a.wav"] = CloudException(CloudError.FULL)
        assertEquals(CloudError.FULL, assertThrows(CloudException::class.java) { upload() }.error)
    }

    @Test
    fun manyFailuresInARowEndIt() {
        for (i in 1..30) wav(from, "r$i", 100 + i).also { cloud.refuses[it.name] = CloudException(CloudError.FAILED) }
        assertThrows(CloudException::class.java) { upload() }
    }

    @Test
    fun aRecordingThatGrewSinceItWasListedIsLeftOut() {
        val store = TestStore(from)
        val listed = runBlocking { store.listRecordings(FolderPath.ROOT) }
        wav(from, "a", 5000)
        assertEquals(Tally(done = 1, failed = 1), runBlocking { CloudBackup.upload(cloud, store, listed) })
        val out = ByteArrayOutputStream()
        assertEquals(Tally(done = 1, failed = 1), runBlocking { BackupFile.write(out, store, listed, null, emptyMap()) })
        assertEquals(Tally(done = 1, failed = 1), restore(out.toByteArray()))
    }

    @Test
    fun oneFileStandsForOnlyOneRecording() {
        wav(from, "a (2)", 1000, fill = 9)
        val bytes = backup()
        wav(to, "a (2)", 1000, fill = 9)
        assertEquals(Tally(done = 2, present = 1), restore(bytes))
        assertEquals(content(from), content(to))
    }

    @Test
    fun problemsSurviveBeingWrittenDown() {
        val problems = listOf(
            BackupProblem.Storage(StorageError.STORAGE_FULL), BackupProblem.InCloud(CloudError.FULL), BackupProblem.File,
            BackupProblem.NotEmpty, BackupProblem.Unreadable, BackupProblem.Newer, BackupProblem.Nothing,
        )
        assertEquals(problems, problems.map { BackupNotes.problemOf(BackupNotes.textOf(it)) })
        assertEquals(BackupProblem.Storage(StorageError.FAILED), BackupNotes.problemOf("cloud:LATER"))
    }

    @Test
    fun moreThanWasListedIsNotUnpacked() {
        val index = """{"app":"clearrec","format":1,"recordings":[{"path":"x.wav","size":10,"modified":0}]}"""
        for (size in listOf(9, 11)) {
            assertThrows(BadBackupException::class.java) { restore(zip("backup.json" to index, "recordings/x.wav" to "0".repeat(size))) }
        }
        assertEquals(0, to.list()!!.size)
    }

    @Test
    fun whatWasDeletedInTheAppStaysInTheCloudAndComesBack() {
        upload()
        File(from, "a.wav").delete()
        assertEquals(Tally(present = 1), upload())
        assertEquals(Tally(done = 2), runBlocking { CloudBackup.download(cloud, Restorer(TestStore(to))) })
        assertEquals(cloud.files.mapValues { it.value.first.toList() }, content(to))
    }

    @Test
    fun aBrokenDownloadLeavesNoHalfRecording() {
        upload()
        cloud.failsAt = "ä ☺.wav"
        assertThrows(CloudException::class.java) { runBlocking { CloudBackup.download(cloud, Restorer(TestStore(to))) } }
        assertEquals(setOf("a.wav"), content(to).keys - "ä ☺.wav")
        assertEquals(1, to.list()!!.size)
    }
}
