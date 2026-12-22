package eu.clearrec.app.ui

import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import eu.clearrec.app.AppState
import eu.clearrec.app.AppViewModel
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.MainActivity
import eu.clearrec.app.R
import eu.clearrec.app.Screen
import eu.clearrec.app.record.RecorderService
import eu.clearrec.app.record.RecorderState
import eu.clearrec.app.record.RecorderStateHolder
import eu.clearrec.app.storage.FileStore
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.context
import eu.clearrec.app.storage.names
import eu.clearrec.app.storage.openMainActivity
import eu.clearrec.app.storage.record
import eu.clearrec.app.storage.shell
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream

/** The app as the user sees it, with the real microphone, in a folder of its own. */
class MainFlowTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = context.applicationContext as ClearRecApp
    private val store = FileStore.default(context)
    private val folder = FolderPath("clearrec-ui-test")
    private lateinit var activity: MainActivity
    private val viewModel get() = ViewModelProvider(activity)[AppViewModel::class.java]

    @Before
    fun setUp() {
        clear()
        shell("pm grant ${context.packageName} android.permission.RECORD_AUDIO")
        runBlocking { store.createFolder(FolderPath.ROOT, folder.name) }
        activity = openMainActivity()
        onMain { viewModel.open(folder) }
    }

    @After
    fun tearDown() = runBlocking {
        onMain { RecorderService.send(context, RecorderService.ACTION_STOP) }
        withTimeout(10_000) { RecorderStateHolder.busy.first { !it } }
        RecorderStateHolder.acknowledge(RecorderStateHolder.state.value)
        onMain { activity.finishAndRemoveTask() }
        for (item in app.recordings.listTrash()) {
            if (item.originalFolder == folder) app.recordings.delete(item.entry.ref)
        }
        clear()
    }

    private fun clear() {
        shell("rm -rf ${store.location}/${folder.name}")
    }

    private fun onMain(action: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(action)

    private fun text(@StringRes id: Int, vararg args: Any) = activity.getString(id, *args)

    /** By what is written on it or what TalkBack says. */
    private fun has(text: String) = hasText(text) or hasContentDescription(text)

    private fun waitFor(what: SemanticsMatcher): SemanticsNodeInteraction {
        compose.waitUntil(what.description, 10_000) {
            compose.onAllNodes(what).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        return compose.onNode(what)
    }

    private fun waitFor(@StringRes id: Int) = waitFor(has(text(id)))
    private fun waitFor(text: String) = waitFor(has(text))
    private fun waitUntil(what: String, condition: () -> Boolean) = compose.waitUntil(what, 10_000, condition)

    private fun waitForAudio(ms: Long) = waitUntil("$ms ms recorded") {
        ((RecorderStateHolder.state.value as? RecorderState.Recording)?.elapsedMs ?: 0) >= ms
    }

    private fun names() = runBlocking { store.names(folder) }

    private fun listed(name: String, ms: Long = 60_000): RecordingRef {
        val ref = runBlocking { store.record(folder, name, ms) }
        onMain(viewModel::refresh)
        waitFor(name)
        return ref
    }

    /** Records at least [ms] and returns the automatic name. */
    private fun recordAndStop(ms: Long = 500): String {
        waitFor(R.string.action_record).performClick()
        waitForAudio(ms)
        waitFor(R.string.action_stop).performClick()
        waitFor(R.string.recording_saved)
        return names().single()
    }

    @Test
    fun recordStopNamePlayTrashUndo() {
        val automatic = recordAndStop(1500)
        val field = compose.onNode(hasSetTextAction())
        field.assert(hasText(automatic))
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(0, automatic.length)))
        field.performTextInput("Interview: 1")
        compose.onNodeWithText(text(R.string.save)).performClick()

        waitFor("Interview_ 1").performClick()
        assertEquals(setOf("Interview_ 1"), names())
        waitFor(R.string.action_pause).performClick()
        waitUntil("paused") { !app.player.state.value.isPlaying }

        compose.onNodeWithText(text(R.string.delete)).performClick()
        waitFor(R.string.moved_to_trash)
        assertEquals(emptySet<String>(), names())
        assertEquals(AppState(Screen.Library(folder)), viewModel.state.value)
        waitFor(R.string.undo).performClick()
        waitFor(hasText("Interview_ 1"))
        assertEquals(setOf("Interview_ 1"), names())
    }

    @Test
    fun skippingOrSwipingAwayKeepsTheAutomaticName() {
        val first = recordAndStop()
        compose.onNodeWithText(text(R.string.skip)).performClick()
        waitFor(first).assertHasClickAction()

        waitFor(R.string.action_record).performClick()
        waitForAudio(500)
        waitFor(R.string.action_stop).performClick()
        waitFor(R.string.recording_saved).performTouchInput { swipeDown(endY = 3000f) }
        waitUntil("sheet gone") { viewModel.naming.value == null }
        assertEquals(2, names().size)
        assertEquals(RecorderState.Idle, RecorderStateHolder.state.value)
    }

    @Test
    fun ifNamingFailsTheUserIsToldThatTheNameStays() {
        val name = recordAndStop()
        assertTrue(File("${store.location}/${folder.name}/$name.wav").delete())
        compose.onNode(hasSetTextAction()).performTextReplacement("New")
        compose.onNode(hasSetTextAction()).performImeAction()
        waitFor(R.string.not_renamed)
        waitFor(R.string.storage_not_found)
        waitFor(R.string.ok).performClick()
        waitUntil("told once") { viewModel.notice.value == null }
    }

    @Test
    fun leavingTheRecordingDoesNotEndIt() {
        waitFor(R.string.action_record).performClick()
        waitForAudio(300)
        waitFor(R.string.action_pause).performClick()
        waitFor(R.string.paused)
        waitFor(R.string.action_resume).performClick()
        waitForAudio(600)

        onMain { activity.onBackPressedDispatcher.onBackPressed() }
        // In the list, but not to be touched.
        waitFor(hasText(text(R.string.being_recorded))).assertHasNoClickAction()
        compose.onNodeWithContentDescription(text(R.string.menu)).performClick()
        waitFor(hasText(text(R.string.storage_location))).assertIsNotEnabled()
        onMain { activity.onBackPressedDispatcher.onBackPressed() }

        // The way back to it, also after the app was closed.
        val open = SemanticsMatcher("leads to the recording") {
            it.config.getOrNull(SemanticsActions.OnClick)?.label == text(R.string.open_recording)
        }
        waitFor(open).performClick()
        waitFor(R.string.action_stop)
        onMain { activity.finish() }
        waitUntil("closed") { !app.uiOpen.value }
        assertTrue(RecorderStateHolder.busy.value)
        activity = openMainActivity()
        waitFor(R.string.action_stop).performClick()
        waitFor(R.string.recording_saved)
        compose.onNodeWithText(text(R.string.skip)).performClick()
        assertEquals(1, names().size)
    }

    @Test
    fun nothingIsLostWhenTheScreenIsTurned() {
        waitFor(R.string.action_record).performClick()
        waitForAudio(300)
        turn(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
        waitFor(R.string.action_stop).performClick()
        waitFor(R.string.recording_saved)
        compose.onNode(hasSetTextAction()).performTextReplacement("Turned")
        turn(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
        waitFor(hasSetTextAction()).assert(hasText("Turned"))
        compose.onNodeWithText(text(R.string.save)).performClick()
        waitFor(hasText("Turned"))
        assertEquals(setOf("Turned"), names())
    }

    /** Turns it by recreating, which works even if the emulator keeps its orientation. */
    private fun turn(orientation: Int) {
        val monitor = InstrumentationRegistry.getInstrumentation().addMonitor(MainActivity::class.java.name, null, false)
        onMain {
            activity.requestedOrientation = orientation
        }
        activity = monitor.waitForActivityWithTimeout(5000) as MainActivity? ?: activity
        InstrumentationRegistry.getInstrumentation().removeMonitor(monitor)
        compose.waitForIdle()
    }

    /** From the notification, for example. */
    @Test
    fun aRecordingStoppedElsewhereIsOfferedForNaming() {
        waitFor(R.string.action_record).performClick()
        waitForAudio(300)
        onMain { RecorderService.send(context, RecorderService.ACTION_STOP) }
        waitFor(R.string.recording_saved)
        compose.onNodeWithText(text(R.string.skip)).performClick()
        waitFor(R.string.action_record).assertIsEnabled()
    }

    @Test
    fun nothingIsPlayedDuringARecording() {
        val ref = listed("a")
        waitFor("a").performClick()
        waitFor(R.string.action_pause).performClick()
        waitFor(R.string.play).assertIsEnabled()
        onMain { RecorderStateHolder.setBusy(true) }
        try {
            waitFor(R.string.no_playback_while_recording)
            compose.onNodeWithContentDescription(text(R.string.play)).assertIsNotEnabled()
            compose.onNodeWithContentDescription(text(R.string.skip_forward)).assertIsNotEnabled()
        } finally {
            onMain { RecorderStateHolder.setBusy(false) }
        }
        waitFor(R.string.play).assertIsEnabled()
        assertEquals(ref, app.player.state.value.ref)
    }

    @Test
    fun theWaveformJumps() {
        listed("a")
        waitFor("a").performClick()
        waitUntil("playing") { app.player.state.value.run { isPlaying && durationMs > 0 } }
        waitFor(R.string.action_pause).performClick()
        val waveform = waitFor(R.string.position)
        waveform.performTouchInput { down(center); up() }
        waitUntil("half") { app.player.state.value.positionMs in 29_000L..31_000L }
        waveform.performTouchInput {
            down(center)
            repeat(10) { moveBy(androidx.compose.ui.geometry.Offset(width / 40f, 0f)) }
            up()
        }
        waitUntil("three quarters") { app.player.state.value.positionMs in 43_000L..47_000L }
        // As TalkBack does it.
        waveform.performSemanticsAction(SemanticsActions.SetProgress) { it(0.1f) }
        waitUntil("a tenth") { app.player.state.value.positionMs in 5_500L..6_500L }
    }

    @Test
    fun aFileThatCannotBeReadShowsNoLength() {
        runBlocking {
            val ref = store.createRecording(folder, "odd")
            store.openWrite(ref).use { FileOutputStream(it.fileDescriptor).write(ByteArray(5000) { 7 }) }
        }
        onMain(viewModel::refresh)
        waitFor("odd")
        assertTrue(compose.onAllNodes(hasText("0:00", substring = true)).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("odd").performClick()
        waitFor(R.string.not_playable)
        waitFor(R.string.ok).performClick()
        waitUntil("acknowledged") { app.player.state.value.error == null }
    }

    @Test
    fun foldersAreCreatedRenamedFilledAndOnlyDeletedWhenEmpty() {
        listed("a")
        menu(R.string.new_folder)
        waitFor(hasSetTextAction()).performTextInput("Work")
        compose.onNodeWithText(text(R.string.create)).performClick()
        waitFor(hasText("Work"))

        compose.onNodeWithText("a").performClick()
        waitFor(R.string.move).performClick()
        waitFor(R.string.move_here).assertIsNotEnabled()
        waitFor(hasText("Work")).performClick()
        waitFor(R.string.move_here).assertIsEnabled().performClick()
        waitFor(text(R.string.moved_to, "Work"))
        waitUntil("followed") { viewModel.state.value.back() == AppState(Screen.Library(folder + "Work")) }
        waitFor(R.string.back).performClick()

        menu(R.string.rename_folder)
        waitFor(hasSetTextAction()).performTextReplacement("Private")
        compose.onNode(hasSetTextAction()).performImeAction()
        waitUntil("renamed") { viewModel.state.value.folder == folder + "Private" }
        waitFor("a")

        menu(R.string.delete_folder)
        waitFor(R.string.folder_not_empty)
        waitFor(R.string.ok).performClick()
        runBlocking { store.delete(store.listRecordings(folder + "Private").single().ref) }
        menu(R.string.delete_folder)
        waitUntil("deleted") { viewModel.state.value == AppState(Screen.Library(folder)) }
        assertEquals(emptyList<String>(), runBlocking { store.listFolders(folder) })
    }

    private fun menu(@StringRes item: Int) {
        waitFor(R.string.menu).performClick()
        waitFor(item).performClick()
    }

    @Test
    fun whatIsInTheTrashCanBeRestoredOrDeletedForever() {
        val kept = listed("kept", 1000)
        val gone = listed("gone", 1000)
        runBlocking { app.recordings.moveToTrash(kept) }
        onMain { viewModel.moveToTrash(gone) }
        waitFor(R.string.undo)
        menu(R.string.trash)
        waitFor(text(R.string.restore_named, "kept")).performClick()
        waitUntil("restored") { names() == setOf("kept") }
        waitFor(text(R.string.delete_forever_named, "gone")).performClick()
        waitFor(R.string.delete_forever_title)
        compose.onNodeWithText(text(R.string.delete_forever)).performClick()
        waitUntil("deleted") { runBlocking { app.recordings.listTrash() }.none { it.entry.ref.name == "gone" } }
        waitUntil("nothing to undo") { viewModel.message.value?.undo == null }
        waitUntil("no longer shown") { viewModel.trash.value.entries.none { it.entry.ref.name == "gone" } }
        assertEquals(setOf("kept"), names())
    }

    @Test
    fun changesFromOutsideShowOnReturn() {
        listed("a", 1000)
        waitFor("a")
        onMain { activity.moveTaskToBack(true) }
        waitUntil("left") { !compose.runOnUiThread { activity.hasWindowFocus() } }
        Thread.sleep(1500)
        runBlocking { store.record(folder, "b", 1000) }
        assertTrue(viewModel.library.value.recordings.none { it.ref.name == "b" })
        shell("am start -n ${context.packageName}/eu.clearrec.app.MainActivity")
        waitFor("b")
    }

    @Test
    fun sharingAllowsTheOtherAppToReadTheFile() {
        val ref = listed("a", 1000)
        val intent = shareIntent(ref)
        assertEquals("audio/wav", intent.type)
        assertEquals(ref.uri, intent.getParcelableExtra(Intent.EXTRA_STREAM) as Uri?)
        assertEquals(ref.uri, intent.clipData!!.getItemAt(0).uri)
        assertEquals("content", ref.uri.scheme)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test
    fun thePlayerIsFoundAgainAfterTheEndOfTheProcess() {
        val ref = listed("a", 1000)
        val state = AppState(Screen.Library(folder)).at(Screen.Player(ref))
        assertEquals(state, AppState.restore(state.save()))
        assertNull(viewModel.recording.value)
    }
}
