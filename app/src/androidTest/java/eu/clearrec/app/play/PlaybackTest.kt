package eu.clearrec.app.play

import android.app.NotificationManager
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.os.Process
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession.ControllerInfo
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.MainActivity
import eu.clearrec.app.core.TrimRange
import eu.clearrec.app.data.RecordingMeta
import eu.clearrec.app.record.RecorderService
import eu.clearrec.app.record.RecorderState
import eu.clearrec.app.record.RecorderStateHolder
import eu.clearrec.app.storage.FileStore
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.RecordingRepository
import eu.clearrec.app.storage.RecordingStore
import eu.clearrec.app.storage.SafStore
import eu.clearrec.app.storage.clearTestRoot
import eu.clearrec.app.storage.context
import eu.clearrec.app.storage.grantedTree
import eu.clearrec.app.storage.openMainActivity
import eu.clearrec.app.storage.shell
import eu.clearrec.app.storage.testRoot
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The real player and service of the app, with files of its own. */
class PlaybackTest {
    private val app = context.applicationContext as ClearRecApp
    private val player get() = app.player
    private val root = FolderPath.ROOT
    private var store: RecordingStore = FileStore(testRoot, Uri::fromFile)
    private val repository = RecordingRepository(app.db, app.recovery, positions = app.positions) { store }
    private lateinit var activity: MainActivity

    @Before
    fun setUp() {
        clearTestRoot()
        openApp()
    }

    private fun openApp() {
        activity = openMainActivity()
    }

    /** The end of every test: with the app closed, nothing may be left but what plays. */
    @After
    fun tearDown() = runBlocking {
        main {
            RecorderStateHolder.setBusy(false)
            player.acknowledgeError()
            if (player.state.value.isPlaying) player.toggle()
            activity.finish()
        }
        until("service gone") { !serviceExists() }
        until("notification gone") { notifications() == 0 }
        until("state empty") { player.state.value == PlayerUiState() }
        app.db.openHelper.writableDatabase.execSQL("DELETE FROM RecordingMeta WHERE `key` LIKE '%clearrec-test%'")
        app.db.openHelper.writableDatabase.execSQL("DELETE FROM TrashMeta WHERE location = ?", arrayOf(testRoot.path))
        clearTestRoot()
    }

    private suspend fun <T> main(block: suspend () -> T): T = withContext(Dispatchers.Main) { block() }

    private suspend fun until(what: String, condition: suspend () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!condition()) {
            if (System.currentTimeMillis() > end) throw AssertionError("Not reached: $what, ${player.state.value}")
            delay(50)
        }
    }

    private fun serviceExists() =
        "PlaybackService" in shell("dumpsys activity services ${context.packageName}/eu.clearrec.app.play.PlaybackService")

    private fun notifications() =
        context.getSystemService(NotificationManager::class.java).activeNotifications.size

    private suspend fun saved(ref: RecordingRef) = app.db.meta().get(ref.uri.toString())?.playbackPositionMs

    /** Moves on if anyone listens. */
    private suspend fun state(condition: (PlayerUiState) -> Boolean): PlayerUiState =
        withTimeoutOrNull(15_000) { player.state.first(condition) }
            ?: throw AssertionError("Not reached: ${player.state.value}")

    /** The player reports now and then; what is shown in between is estimated. */
    private fun assertAbout(expected: Long, actual: Long?) =
        assertTrue("$actual instead of $expected", actual != null && abs(expected - actual) <= 300)

    private suspend fun untilSaved(ref: RecordingRef, position: Long) =
        until("saved ${saved(ref)}, not $position") { saved(ref)?.let { abs(it - position) <= 300 } == true }

    private suspend fun playUntil(ref: RecordingRef, ms: Long) {
        main { player.play(ref) }
        state { it.ref?.uri == ref.uri && it.isPlaying && it.positionMs >= ms }
    }

    private suspend fun pause() {
        main { if (player.state.value.isPlaying) player.toggle() }
        state { !it.isPlaying }
    }

    private suspend fun tone(
        name: String,
        seconds: Int = 60,
        bits: Int = 16,
        extensible: Boolean = false,
        folder: FolderPath = root,
    ): RecordingRef = store.createRecording(folder, name).also { write(it, wav(seconds, bits, extensible)) }

    private suspend fun write(ref: RecordingRef, bytes: ByteArray) =
        store.openWrite(ref).use { FileOutputStream(it.fileDescriptor).write(bytes) }

    private fun wav(seconds: Int, bits: Int, extensible: Boolean): ByteArray {
        val rate = 44_100
        val frame = bits / 8
        val data = rate * seconds * frame
        val format = if (extensible) 40 else 16
        val out = ByteBuffer.allocate(28 + format + data).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray()).putInt(out.capacity() - 8).put("WAVEfmt ".toByteArray()).putInt(format)
        out.putShort(if (extensible) 0xFFFE.toShort() else 1).putShort(1).putInt(rate).putInt(rate * frame)
        out.putShort(frame.toShort()).putShort(bits.toShort())
        if (extensible) {
            out.putShort(22).putShort(bits.toShort()).putInt(4).putShort(1)
            out.put(byteArrayOf(0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xAA.toByte(), 0, 0x38, 0x9B.toByte(), 0x71))
        }
        out.put("data".toByteArray()).putInt(data)
        repeat(rate * seconds) {
            val sample = (sin(2 * PI * 440 * it / rate) * 0.1 * Int.MAX_VALUE).toInt()
            for (byte in 4 - frame until 4) out.put((sample shr (8 * byte)).toByte())
        }
        return out.array()
    }

    @Test
    fun everyRecordingGoesOnWhereItWasLeft() = runBlocking {
        val first = tone("first")
        val second = tone("second")
        playUntil(first, 1500)
        assertEquals(60_000L, player.state.value.durationMs)
        pause()
        val left = player.state.value.positionMs
        untilSaved(first, left)

        // Leaving it for another one saves it, too.
        main { player.toggle() }
        state { it.positionMs >= left + 1000 }
        playUntil(second, 300)
        untilSaved(first, left + 1000)
        val kept = saved(first)!!
        main { player.play(first) }
        assertTrue(state { it.ref == first && it.durationMs > 0 }.positionMs in kept..kept + 1000)
    }

    @Test
    fun thePositionIsSavedWhilePlaying() = runBlocking {
        val ref = tone("a")
        playUntil(ref, 200)
        until("saved after 5 s") { (saved(ref) ?: 0) >= 4000 }
        assertTrue(player.state.value.isPlaying)
    }

    @Test
    fun seekingIsLimitedAndSaved() = runBlocking {
        val ref = tone("a")
        playUntil(ref, 100)
        pause()
        main { player.skip(10_000) }
        until("saved") { (saved(ref) ?: 0) in 10_000L..12_000L }
        main { player.skip(-60_000) }
        state { it.positionMs == 0L }
        main { player.seekTo(500_000) }
        state { it.positionMs == 60_000L }
        until("the end counts as heard") { saved(ref) == 0L }
        main { player.toggle() }
        state { it.isPlaying && it.positionMs in 100L..5_000L }
        Unit
    }

    @Test
    fun atTheEndItStopsAndStartsAnew() = runBlocking {
        val ref = tone("a", seconds = 2)
        playUntil(ref, 500)
        val end = state { !it.isPlaying }
        assertEquals(PlayerUiState(ref, 2000, 2000), end)
        until("saved") { saved(ref) == 0L }
        delay(500)
        assertFalse(player.state.value.isPlaying)
        main { player.play(ref) }
        assertTrue(state { it.isPlaying && it.positionMs > 0 }.positionMs < 1500)
    }

    /** Another app may have replaced the file. */
    @Test
    fun aPositionBehindTheEndStartsAnew() = runBlocking {
        val ref = tone("a", seconds = 3)
        app.db.meta().put(RecordingMeta(ref.uri.toString(), 50_000))
        main { player.play(ref) }
        val state = state { it.isPlaying && it.durationMs > 0 && it.positionMs in 1L..2000L }
        assertEquals(3000L, state.durationMs)
    }

    @Test
    fun nothingPlaysDuringARecording() = runBlocking {
        val ref = tone("a")
        val other = tone("b")
        playUntil(ref, 1000)
        main {
            RecorderStateHolder.setBusy(true)
            PlaybackService.pauseForRecording()
        }
        val paused = state { !it.isPlaying }.positionMs
        untilSaved(ref, paused)

        main { player.toggle() }
        main { player.play(ref) }
        main { player.play(other) }
        shell("cmd media_session dispatch play")
        shell("cmd media_session dispatch play-pause")
        delay(1000)
        assertFalse(player.state.value.isPlaying)
        assertEquals(ref, player.state.value.ref)
        assertAbout(paused, player.state.value.positionMs)

        main { RecorderStateHolder.setBusy(false) }
        delay(500)
        assertFalse("does not go on by itself", player.state.value.isPlaying)
        shell("cmd media_session dispatch play")
        state { it.isPlaying }
        Unit
    }

    /** What the media card of the system offers, see PlaybackState.getActions. */
    private fun offersPlay(): Boolean {
        val session = shell("dumpsys media_session").substringAfter("package=${context.packageName}\n").substringBefore("package=")
        val actions = Regex("actions=(\\d+)").find(session)!!.groupValues[1].toLong()
        return actions and (PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE) != 0L
    }

    /** The system shows Pause as soon as Play is tapped, even if nothing plays then. */
    @Test
    fun theSystemOffersNoPlayDuringARecording() = runBlocking {
        val ref = tone("a")
        playUntil(ref, 500)
        pause()
        until("offered") { offersPlay() }
        main { RecorderStateHolder.setBusy(true) }
        until("not offered") { !offersPlay() }
        main { RecorderStateHolder.setBusy(false) }
        until("offered again") { offersPlay() }
        shell("cmd media_session dispatch play")
        state { it.isPlaying }
        Unit
    }

    @Test
    fun playbackFollowsARenamedFile() = runBlocking {
        val ref = tone("a", seconds = 200)
        playUntil(ref, 500)
        var interrupted = false
        val watching = CoroutineScope(Dispatchers.Main).launch {
            player.state.collect { if (!it.isPlaying || it.ref == null) interrupted = true }
        }
        val renamed = repository.rename(ref, "b")
        state { it.ref == renamed }
        val moved = repository.move(renamed, store.createFolder(root, "f"))
        state { it.ref == moved }
        val inFolder = repository.renameFolder(moved.folder, "g")
        val last = store.listRecordings(inFolder).single().ref
        val position = state { it.ref == last }.positionMs
        state { it.positionMs > position + 500 }
        watching.cancel()
        assertFalse(interrupted)

        // Far behind what was loaded before, so the file is opened again.
        main { player.seekTo(150_000) }
        state { it.isPlaying && it.positionMs > 150_300 }
        pause()
        untilSaved(last, player.state.value.positionMs)
        for (old in listOf(ref, renamed, moved)) assertNull(saved(old))
    }

    @Test
    fun aChosenFolderWorksTheSameWay() = runBlocking {
        tone("creates the folder", seconds = 1)
        // Opens the app itself, which does nothing while it is open.
        main { activity.finish() }
        until("closed") { !app.uiOpen.value }
        store = SafStore(context.contentResolver, grantedTree())
        until("closed again") { !app.uiOpen.value }
        openApp()
        val ref = tone("a")
        playUntil(ref, 500)
        val renamed = repository.rename(ref, "b")
        assertNotEquals(ref.uri, renamed.uri)
        state { it.ref == renamed }
        pause()
        untilSaved(renamed, player.state.value.positionMs)
        assertNull(saved(ref))

        shell("rm ${testRoot.path}/b.wav")
        app.db.meta().delete(renamed.uri.toString())
        main { player.skip(5000) }
        delay(500)
        assertNull(saved(renamed))
    }

    /** As with providers whose document ids do not depend on name and folder. */
    @Test
    fun aFileThatKeepsItsUriIsFollowedAndStopped() = runBlocking {
        val files = store
        store = object : RecordingStore by files {
            override suspend fun rename(ref: RecordingRef, newName: String) = ref.copy(name = newName)
            override suspend fun moveToTrash(ref: RecordingRef) = ref.copy(folder = FolderPath(".trash"))
        }
        val ref = tone("a")
        playUntil(ref, 500)
        val renamed = repository.rename(ref, "b")
        state { it.ref == renamed && it.isPlaying }
        until("new name in the notification") {
            context.getSystemService(NotificationManager::class.java).activeNotifications
                .any { it.notification.extras.getCharSequence("android.title")?.toString() == "b" }
        }
        repository.moveToTrash(renamed)
        state { it.ref == null }
        until("service gone") { !serviceExists() }
        assertTrue(saved(ref)!! > 0)
    }

    /** The service is about to end then. */
    @Test
    fun playingRightAfterAnErrorOrTheTrashWorks() = runBlocking {
        val broken = store.createRecording(root, "broken").also { write(it, ByteArray(5000) { 7 }) }
        val good = tone("good")
        for (wait in listOf(0L, 0L, 1L, 3L, 10L, 30L, 100L)) {
            main {
                player.play(broken)
                state { it.error != null }
                if (wait > 0) delay(wait)
                player.acknowledgeError()
                player.play(good)
            }
            state { it.ref == good && it.isPlaying && it.durationMs > 0 }
            val trashed = tone("trashed $wait")
            playUntil(trashed, 100)
            repository.moveToTrash(trashed)
            main {
                if (wait > 0) delay(wait)
                player.play(good)
            }
            state { it.ref == good && it.isPlaying && it.durationMs > 0 }
        }
    }

    /** Through the real service, in the real storage location. */
    private suspend fun recordForReal(check: suspend () -> Unit) {
        shell("pm grant ${context.packageName} android.permission.RECORD_AUDIO")
        main { RecorderService.start(context) }
        try {
            val recording = withTimeoutOrNull(10_000) {
                RecorderStateHolder.state.first { it is RecorderState.Recording } as RecorderState.Recording
            }
            assertNotNull("${RecorderStateHolder.state.value}", recording)
            check()
        } finally {
            main { RecorderService.send(context, RecorderService.ACTION_STOP) }
            val end = withTimeoutOrNull(10_000) {
                RecorderStateHolder.state.first { it is RecorderState.Finished || it is RecorderState.Failed }
            }
            (end as? RecorderState.Finished)?.let { app.recordings.delete(it.ref) }
            end?.let(RecorderStateHolder::acknowledge)
        }
        assertFalse(RecorderStateHolder.busy.value)
    }

    @Test
    fun aStartingRecordingPausesPlaybackBeforeTheMicrophoneOpens() = runBlocking {
        playUntil(tone("a"), 300)
        val pause = PlaybackService.pauseRunning!!
        var before: Pair<Boolean, RecorderState>? = null
        PlaybackService.pauseRunning = {
            before = RecorderStateHolder.busy.value to RecorderStateHolder.state.value
            pause()
        }
        recordForReal {
            assertEquals(true to RecorderState.Idle, before)
            assertTrue(RecorderStateHolder.busy.value)
            assertFalse(player.state.value.isPlaying)
            main { player.toggle() }
            shell("cmd media_session dispatch play")
            delay(500)
            assertFalse(player.state.value.isPlaying)
        }
        assertFalse(player.state.value.isPlaying)
    }

    @Test
    fun aRecordingStartsEvenIfPlaybackCannotBePaused() = runBlocking {
        playUntil(tone("a"), 300)
        PlaybackService.pauseRunning = { error("Test") }
        recordForReal {}
    }

    @Test
    fun theTrashStopsPlaybackAndKeepsThePosition() = runBlocking {
        val ref = tone("a")
        playUntil(ref, 1500)
        val trashed = repository.moveToTrash(ref)
        state { it.ref == null }
        until("notification gone") { notifications() == 0 }
        until("saved ${saved(trashed)}") { (saved(trashed) ?: 0) >= 1200 }
        assertNull(saved(ref))
    }

    @Test
    fun deletingAndReplacingStopPlaybackAndForgetThePosition() = runBlocking {
        val deleted = tone("a")
        playUntil(deleted, 500)
        repository.delete(deleted)
        state { it.ref == null }
        val replaced = tone("b")
        playUntil(replaced, 500)
        repository.withoutPlayback(replaced) {
            state { it.ref == null }
            repository.forgetPosition(replaced)
        }
        state { it.ref == null }
        delay(500)
        assertNull(saved(deleted))
        assertNull(saved(replaced))
        assertNull(player.state.value.error)
    }

    @Test
    fun aFileDeletedByAnotherAppGetsNoPosition() = runBlocking {
        val ref = tone("a")
        playUntil(ref, 500)
        shell("rm ${testRoot.path}/a.wav")
        app.db.meta().delete(ref.uri.toString())
        pause()
        delay(500)
        assertNull(saved(ref))
    }

    @Test
    fun formatsThatOnlyThePlayerKnowsArePlayed() = runBlocking {
        for (ref in listOf(tone("24", 5, bits = 24), tone("extensible", 5, bits = 24, extensible = true))) {
            playUntil(ref, 300)
            assertEquals(5000L, player.state.value.durationMs)
        }
        assertEquals(setOf(0L), store.listRecordings(root).filter { it.ref.name == "extensible" }
            .map { it.durationMs }.toSet())
    }

    @Test
    fun filesThatCannotBePlayedAreReported() = runBlocking {
        val missing = tone("missing")
        shell("rm ${testRoot.path}/missing.wav")
        val broken = store.createRecording(root, "broken").also { write(it, ByteArray(5000) { 7 }) }
        val empty = store.createRecording(root, "empty")
        val good = tone("good")
        val problems = mapOf(
            missing to PlaybackProblem.MISSING,
            broken to PlaybackProblem.UNPLAYABLE,
            empty to PlaybackProblem.UNPLAYABLE,
        )
        for ((ref, problem) in problems) {
            main { player.play(ref) }
            assertEquals(PlayerUiState(error = PlaybackError(ref, problem)), state { it.error != null && it.ref == null })
            main { player.acknowledgeError() }
            assertEquals(PlayerUiState(), player.state.value)
            until("service gone") { !serviceExists() }
            until("notification gone") { notifications() == 0 }
            assertNull(saved(ref))
        }
        playUntil(good, 300)
    }

    @Test
    fun anotherAppThatPlaysPausesPlayback() = runBlocking {
        playUntil(tone("a"), 300)
        val audio = context.getSystemService(AudioManager::class.java)
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setOnAudioFocusChangeListener {}.build()
        audio.requestAudioFocus(request)
        try {
            state { !it.isPlaying }
        } finally {
            audio.abandonAudioFocusRequest(request)
        }
        delay(500)
        assertFalse(player.state.value.isPlaying)
    }

    @Test
    fun withTheAppClosedTheServiceLastsAsLongAsItPlays() = runBlocking {
        val ref = tone("a")
        playUntil(ref, 300)
        main { activity.finish() }
        until("closed") { !app.uiOpen.value }
        delay(1500)
        assertTrue(player.state.value.isPlaying)
        assertTrue(serviceExists())
        assertEquals(1, notifications())
        shell("cmd media_session dispatch pause")
        until("service gone") { !serviceExists() }
        assertNotNull(saved(ref))
        assertEquals(PlayerUiState(), player.state.value)
    }

    @Test
    fun withTheAppClosedAPausedServiceEnds() = runBlocking {
        val ref = tone("a")
        playUntil(ref, 1000)
        pause()
        val left = player.state.value.positionMs
        assertTrue(serviceExists())
        main { activity.finish() }
        until("service gone") { !serviceExists() }
        assertAbout(left, saved(ref))
    }

    /** Whoever starts the service must not be able to crash the app or leave the service behind. */
    @Test
    fun startsByOtherAppsHaveNoEffect() = runBlocking {
        val service = "${context.packageName}/eu.clearrec.app.play.PlaybackService"
        shell("am start-foreground-service -n $service")
        shell("am start-foreground-service -a android.intent.action.MEDIA_BUTTON -n $service")
        until("service gone") { !serviceExists() }
        val ref = tone("a")
        playUntil(ref, 300)
        shell("am start-foreground-service -a android.intent.action.MEDIA_BUTTON -n $service")
        shell("am start-foreground-service -a eu.clearrec.unknown -n $service")
        delay(1000)
        assertTrue(player.state.value.isPlaying)
        assertEquals(1, notifications())
    }

    @OptIn(UnstableApi::class)
    @Test
    fun onlyTheAppAndTrustedOnesMayControl() {
        fun info(name: String, uid: Int, trusted: Boolean) =
            ControllerInfo.createTestOnlyControllerInfo(name, 1, uid, 1, 1, trusted, Bundle.EMPTY, true)

        val legacy = ControllerInfo.LEGACY_CONTROLLER_PACKAGE_NAME
        assertTrue(info(context.packageName, Process.myUid(), false).mayControl())
        assertTrue(info("com.android.systemui", 10_001, true).mayControl())
        assertFalse(info("com.example", 10_002, false).mayControl())
        assertFalse(info(context.packageName, 10_002, false).mayControl())
        assertFalse(info(legacy, -1, false).mayControl(sdk = 28))
        assertTrue(info(legacy, -1, false).mayControl(sdk = 27))
    }

    @Test
    fun aPreviewPlaysOnlyThePartAndKeepsThePosition() = runBlocking {
        val ref = tone("a")
        playUntil(ref, 300)
        main { player.seekTo(30_000) }
        pause()
        untilSaved(ref, 30_000)
        val position = saved(ref)

        main { player.preview(ref, TrimRange(10_000, 11_500)) }
        val playing = state { it.isPreview && it.isPlaying && it.positionMs in 1..1500 }
        assertEquals(ref, playing.ref)
        state { !it.isPlaying }
        assertEquals(PlayerUiState(ref, 1500, 1500, isPreview = true), player.state.value)
        delay(500)
        assertEquals(position, saved(ref))

        // Not the part any longer, but the whole recording from where it was left.
        main { player.play(ref) }
        val whole = state { !it.isPreview && it.isPlaying && it.durationMs > 0 }
        assertEquals(60_000L, whole.durationMs)
        assertAbout(position!!, whole.positionMs)
    }

    @Test
    fun endingAPreviewUnloadsOnlyAPreview() = runBlocking {
        val ref = tone("a")
        playUntil(ref, 100)
        main { player.endPreview() }
        delay(300)
        assertTrue(player.state.value.isPlaying)
        main { player.preview(ref, TrimRange(1000, 9000)) }
        state { it.isPreview && it.isPlaying }
        main { player.endPreview() }
        state { it == PlayerUiState() }
        // Also one that is just being opened.
        main {
            player.preview(ref, TrimRange(1000, 9000))
            player.endPreview()
        }
        delay(1000)
        assertEquals(PlayerUiState(), player.state.value)
    }

    @Test
    fun noPreviewDuringARecording() = runBlocking {
        val ref = tone("a")
        main {
            RecorderStateHolder.setBusy(true)
            player.preview(ref, TrimRange(1000, 9000))
        }
        delay(700)
        assertEquals(PlayerUiState(), player.state.value)
    }

    @Test
    fun whatIsBeingReplacedCannotBePlayed() = runBlocking {
        val ref = tone("a")
        val other = tone("b")
        playUntil(ref, 300)
        repository.withoutPlayback(ref) {
            state { it.ref == null }
            main { player.play(ref) }
            main { player.preview(ref, TrimRange(1000, 9000)) }
            delay(700)
            assertNull(player.state.value.ref)
            playUntil(other, 100)
        }
        playUntil(ref, 100)
    }
}
