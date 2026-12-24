package eu.clearrec.app.ui

import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.content.res.Resources
import android.media.MediaCodec
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.text.format.Formatter
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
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
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.platform.app.InstrumentationRegistry
import eu.clearrec.app.AppState
import eu.clearrec.app.AppViewModel
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.DOUBLE_TAP_MS
import eu.clearrec.app.Dialog
import eu.clearrec.app.LibraryContent
import eu.clearrec.app.MainActivity
import eu.clearrec.app.Notice
import eu.clearrec.app.R
import eu.clearrec.app.Screen
import eu.clearrec.app.TrashContent
import eu.clearrec.app.core.AudioFormat
import eu.clearrec.app.core.SortOrder
import eu.clearrec.app.core.TrimRange
import eu.clearrec.app.core.wavHeader
import eu.clearrec.app.data.RecordingMeta
import eu.clearrec.app.edit.TrimMode
import eu.clearrec.app.edit.TrimNote
import eu.clearrec.app.record.RecorderService
import eu.clearrec.app.record.RecorderState
import eu.clearrec.app.record.RecorderStateHolder
import eu.clearrec.app.share.M4aEncoder
import eu.clearrec.app.share.ShareSize
import eu.clearrec.app.share.losePackets
import eu.clearrec.app.storage.FileStore
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StoredFile
import eu.clearrec.app.storage.automation
import eu.clearrec.app.storage.bytes
import eu.clearrec.app.storage.clearTestRoot
import eu.clearrec.app.storage.context
import eu.clearrec.app.storage.grantedTree
import eu.clearrec.app.storage.names
import eu.clearrec.app.storage.openMainActivity
import eu.clearrec.app.storage.record
import eu.clearrec.app.storage.shell
import eu.clearrec.app.storage.testRoot
import eu.clearrec.app.ui.theme.ClearRecTheme
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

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
        app.settings.setSortOrder(SortOrder.DATE)
        for (item in app.recordings.listTrash()) {
            if (item.originalFolder.isIn(folder)) app.recordings.delete(item.entry.ref)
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
    /** As soon as that is possible, see DOUBLE_TAP_MS. */
    private fun confirm(@StringRes button: Int) {
        waitFor(hasText(text(button)) and hasClickAction() and isEnabled()).performClick()
    }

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

        waitUntilPossible()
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
    fun ifNamingFailsTheUserIsTold() {
        val name = recordAndStop()
        assertTrue(File("${store.location}/${folder.name}/$name.wav").delete())
        compose.onNode(hasSetTextAction()).performTextReplacement("New")
        compose.onNode(hasSetTextAction()).performImeAction()
        waitFor(R.string.failed)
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
            repeat(10) { moveBy(Offset(width / 40f, 0f)) }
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
        assertTrue(compose.onAllNodes(hasText("00:00", substring = true)).fetchSemanticsNodes().isEmpty())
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
        waitUntilPossible()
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

    /** After a change the next one is only offered when its result has been seen. */
    private fun waitUntilPossible() = waitUntil("may change") { viewModel.mayChange.value }

    private fun menu(@StringRes item: Int) {
        waitUntilPossible()
        waitFor(R.string.menu).performClick()
        waitFor(item).performClick()
    }

    @Test
    fun whatIsInTheTrashCanBeRestoredOrDeletedForever() {
        val kept = listed("kept", 1000)
        val gone = listed("gone", 1000)
        runBlocking { app.recordings.moveToTrash(kept) }
        onMain { viewModel.moveToTrash(listOf(gone)) }
        waitFor(R.string.undo)
        menu(R.string.trash)
        waitFor(text(R.string.restore_named, "kept")).performClick()
        waitUntil("restored") { names() == setOf("kept") }
        waitUntilPossible()
        waitFor(text(R.string.delete_forever_named, "gone")).performClick()
        waitFor(R.string.delete_forever_title)
        confirm(R.string.delete_forever)
        waitUntil("deleted") { runBlocking { app.recordings.listTrash() }.none { it.entry.ref.name == "gone" } }
        waitUntil("nothing to undo") { viewModel.message.value?.undo.isNullOrEmpty() }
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
    fun theOrderIsKeptAfterARestart() {
        listed("a", 1000)
        listed("b", 1000)
        // "b" is the newer one, however close the two were made.
        assertTrue(File("${store.location}/${folder.name}/a.wav").setLastModified(1_700_000_000_000))
        onMain(viewModel::refresh)
        waitUntil("newest first") { isAbove("b", "a") }

        menu(R.string.sort_by)
        waitFor(R.string.sort_date).assertIsSelected()
        waitFor(R.string.sort_name).performClick()
        waitUntil("by name") { viewModel.dialog.value == null && isAbove("a", "b") }

        onMain { activity.finishAndRemoveTask() }
        waitUntil("closed") { activity.isDestroyed }
        activity = openMainActivity()
        onMain { viewModel.open(folder) }
        waitFor("a")
        waitUntil("still by name") { isAbove("a", "b") }
        menu(R.string.sort_by)
        waitFor(R.string.sort_name).assertIsSelected()
    }

    private fun isAbove(upper: String, lower: String): Boolean {
        val first = nodes(hasText(upper)).singleOrNull() ?: return false
        val second = nodes(hasText(lower)).singleOrNull() ?: return false
        return first.boundsInRoot.top < second.boundsInRoot.top
    }

    @Test
    fun theListIsAtTheTopAfterSorting() {
        // More than fit on the screen; the newest one is the last by name.
        val wanted = ('a'..'o').map { it.toString() }
        runBlocking { wanted.forEach { store.record(folder, it, 1000) } }
        wanted.forEachIndexed { i, name ->
            assertTrue(File("${store.location}/${folder.name}/$name.wav").setLastModified(1_700_000_000_000 + i * 60_000))
        }
        onMain(viewModel::refresh)
        waitFor("o")
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(wanted.lastIndex)
        waitFor("a").assertIsDisplayed()

        menu(R.string.sort_by)
        waitFor(R.string.sort_name).performClick()
        waitUntil("at the top") { nodes(hasText("a")).size == 1 && isAbove("a", "b") && nodes(hasText("o")).isEmpty() }
        waitFor("a").assertIsDisplayed()

        // The other way round, from the middle.
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(7)
        menu(R.string.sort_by)
        waitFor(R.string.sort_date).performClick()
        waitUntil("at the top again") { isAbove("o", "n") && nodes(hasText("a")).isEmpty() }
        waitFor("o").assertIsDisplayed()
    }

    @Test
    fun anOrderThatCannotBeSavedIsToldAndNotUsed() {
        listed("a", 1000)
        // The settings are first written to a file of that name.
        val inTheWay = File(context.filesDir, "datastore/settings.preferences_pb.tmp")
        assertTrue(File(inTheWay, "a").mkdirs())
        try {
            menu(R.string.sort_by)
            waitFor(R.string.sort_name).performClick()
            waitFor(R.string.storage_failed)
            waitFor(R.string.ok).performClick()
            assertEquals(SortOrder.DATE, viewModel.sortOrder.value)
        } finally {
            inTheWay.deleteRecursively()
        }
        menu(R.string.sort_by)
        waitFor(R.string.sort_name).performClick()
        waitUntil("saved") { viewModel.sortOrder.value == SortOrder.NAME }
    }

    /**
     * The app with the largest font on [width] and [height] in dp, without the bars of the system, in
     * German, where words are long. Gives its texts.
     */
    private fun showLarge(width: Int, height: Int): Resources {
        val german = Configuration(activity.resources.configuration).apply { setLocale(Locale.GERMAN) }
        val resources = activity.createConfigurationContext(german).resources
        onMain {
            val window = activity.window.decorView
            val density = Density(minOf(window.width / width.toFloat(), window.height / height.toFloat()), 2f)
            activity.setContent {
                CompositionLocalProvider(LocalDensity provides density, LocalResources provides resources) {
                    ClearRecTheme {
                        Box(Modifier.size(width.dp, height.dp).consumeWindowInsets(WindowInsets.safeDrawing)) { AppRoot(viewModel) }
                    }
                }
            }
        }
        return resources
    }

    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    private fun SemanticsNodeInteraction.heightInDp() =
        fetchSemanticsNode().run { boundsInRoot.height / layoutInfo.density.density }

    @Test
    fun theSelectionBarStaysLowWithTheLargestFont() {
        listed("a", 1000)
        pick("a")
        val german = showLarge(320, 640)
        val count = waitFor(german.getString(R.string.picked, 1))
        assertTrue("${count.heightInDp()} dp", count.heightInDp() <= 56)
        assertEquals(1, count.textLayout().lineCount)
        waitFor(german.getString(R.string.pick_all)).assertHasClickAction()
    }

    @Test
    fun whatCanBeDoneWithTheSelectionIsReadableWithTheLargestFont() {
        listed("a", 1000)
        pick("a")
        val german = showLarge(320, 640)
        for (label in listOf(R.string.move, R.string.share, R.string.delete).map(german::getString)) {
            waitFor(label).assertHasClickAction()
            val layout = compose.onNode(hasText(label), useUnmergedTree = true).textLayout()
            assertFalse(label, layout.hasVisualOverflow || layout.isLineEllipsized(0))
        }
    }

    @Test
    fun theSilenceWarningIsVisibleInLandscapeWithTheLargestFont() {
        val ref = RecordingRef(folder, "a", Uri.EMPTY)
        onMain {
            RecorderStateHolder.setBusy(true)
            RecorderStateHolder.set(RecorderState.Recording(ref, 76_000, 0f, quiet = true))
            viewModel.openRunning()
        }
        try {
            val german = showLarge(660, 270)
            // What the screen cuts off does not count here.
            val visible = waitFor(german.getString(R.string.quiet))
            val twoLines = visible.textLayout().getLineBottom(1)
            val height = visible.fetchSemanticsNode().boundsInRoot.height
            assertTrue("$height of $twoLines px", height >= twoLines)
        } finally {
            onMain {
                RecorderStateHolder.set(RecorderState.Idle)
                RecorderStateHolder.setBusy(false)
            }
        }
    }

    /** [name] in the folder "inner" of the open one, and "Chor" beside that. */
    private fun recordedBelow(name: String): RecordingRef {
        val ref = runBlocking { store.record(store.createFolder(folder, "inner"), name, 1000) }
        listed("Chor", 1000)
        return ref
    }

    private fun search(query: String) {
        waitFor(R.string.search).performClick()
        waitFor(hasSetTextAction()).performTextInput(query)
    }

    private fun waitUntilGone(name: String) = waitUntil("$name gone") { nodes(hasText(name)).isEmpty() }

    @Test
    fun searchFindsRecordingsInFoldersBelow() {
        runBlocking {
            val inner = store.createFolder(folder, "inner")
            store.record(store.createFolder(inner, "deep"), "Müller Interview", 1000)
        }
        listed("Chor", 1000)
        waitFor(R.string.search).performClick()
        waitFor(text(R.string.search_in, folder.name))
        // Everything, but no folders.
        waitFor("Müller Interview")
        waitFor("Chor")
        assertTrue(nodes(hasText("inner")).isEmpty())
        // Where it is, if that is not the open folder.
        waitFor("inner/deep")
        assertTrue(nodes(hasText(folder.name)).isEmpty())

        waitUntilLoaded()
        runBlocking { store.record(folder, "Muller later", 1000) }
        waitFor(hasSetTextAction()).performTextInput("muller")
        waitUntilGone("Chor")
        waitFor("Müller Interview")
        // Typing does not load anew.
        assertTrue(nodes(hasText("Muller later")).isEmpty())
        onMain(viewModel::refresh)
        waitFor("Muller later")
        waitFor(hasSetTextAction()).performTextReplacement("muller chor")
        waitFor(R.string.nothing_found)

        waitFor(R.string.end_search).performClick()
        waitFor(hasText("inner"))
        waitFor("Chor")
        assertTrue(nodes(hasText("Müller Interview")).isEmpty())
        assertEquals(AppState(Screen.Library(folder)), viewModel.state.value)
    }

    @Test
    fun backFromAFoundRecordingLeadsToTheSearch() {
        val ref = recordedBelow("Müller Interview")
        search("muller")
        val search = AppState(Screen.Library(folder), folder, "muller")
        waitFor("Müller Interview").performClick()
        waitUntil("opened") { viewModel.state.value.screen == Screen.Player(ref) }
        waitFor(R.string.back).performClick()
        assertEquals(search, viewModel.state.value)
        waitFor(hasSetTextAction()).assert(hasText("muller"))
        waitFor("Müller Interview")
        assertTrue(nodes(hasText("Chor")).isEmpty())

        onMain { activity.onBackPressedDispatcher.onBackPressed() }
        waitFor("Chor")
        assertEquals(AppState(Screen.Library(folder)), viewModel.state.value)
    }

    @Test
    fun aDeletedFindComesBackWithUndo() {
        recordedBelow("Müller Interview")
        search("muller")
        waitFor("Müller Interview").performClick()
        waitUntilPossible()
        waitFor(R.string.delete).performClick()
        waitFor(R.string.moved_to_trash)
        assertEquals(AppState(Screen.Library(folder), folder, "muller"), viewModel.state.value)
        waitFor(R.string.nothing_found)
        assertTrue(nodes(hasText("Müller Interview")).isEmpty())
        waitFor(R.string.undo).performClick()
        waitFor("Müller Interview")
        waitFor("inner")
        assertEquals("muller", viewModel.state.value.query)
    }

    @Test
    fun aFindThatIsGoneLeadsBackToTheSearch() {
        recordedBelow("Müller Interview")
        search("muller")
        waitFor("Müller Interview").performClick()
        waitUntilPossible()
        waitFor(R.string.trim)
        waitUntilLoaded()
        onMain { viewModel.openTrim(viewModel.recording.value!!) }
        waitUntilLoaded()
        assertTrue(File("${store.location}/${folder.name}/inner/Müller Interview.wav").delete())
        onMain(viewModel::refresh)
        waitFor(R.string.recording_gone)
        assertEquals(AppState(Screen.Library(folder), folder, "muller"), viewModel.state.value)
    }

    @Test
    fun theSearchSurvivesTurning() {
        recordedBelow("Müller Interview")
        search("muller")
        waitFor("Müller Interview")
        waitUntilGone("Chor")
        turn(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
        waitFor(hasSetTextAction()).assert(hasText("muller"))
        turn(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
        waitFor(hasSetTextAction()).assert(hasText("muller"))
        waitFor("Müller Interview")
        assertTrue(nodes(hasText("Chor")).isEmpty())
    }

    @Test
    fun typingGoesOnAfterTurningButNotAfterAFind() {
        recordedBelow("Müller Interview")
        search("muller")
        waitFor(hasSetTextAction()).assertIsFocused()
        turn(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
        waitFor(hasSetTextAction() and isFocused()).assert(hasText("muller"))
        turn(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
        waitFor(hasSetTextAction() and isFocused())

        for (query in listOf("muller", "")) {
            waitFor(hasSetTextAction()).performTextReplacement(query)
            waitFor("Müller Interview").performClick()
            waitFor(R.string.back).performClick()
            waitFor("Müller Interview")
            compose.waitForIdle()
            waitFor(hasSetTextAction()).assertIsNotFocused()
        }
        turn(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
        waitFor("Müller Interview")
        compose.waitForIdle()
        waitFor(hasSetTextAction()).assertIsNotFocused()
    }

    @Test
    fun theSearchSaysWhatItIsAndOffersNoFolders() {
        recordedBelow("Müller Interview")
        search("muller")
        waitFor(hasSetTextAction()).assert(hasContentDescription(text(R.string.search_in, folder.name)))
        waitFor(R.string.menu).performClick()
        waitFor(R.string.sort_by)
        for (item in listOf(R.string.new_folder, R.string.rename_folder, R.string.delete_folder)) {
            assertTrue(nodes(has(text(item))).isEmpty())
        }
    }

    @Test
    fun recordingEndsTheSearchAndGoesToTheOpenFolder() {
        recordedBelow("Müller Interview")
        search("muller")
        waitFor("Müller Interview")
        waitFor(R.string.action_record).performClick()
        waitForAudio(500)
        assertEquals(AppState(Screen.Recording, folder), viewModel.state.value)
        waitFor(R.string.action_stop).performClick()
        waitFor(R.string.skip).performClick()
        waitFor("inner")
        assertEquals(AppState(Screen.Library(folder)), viewModel.state.value)
        assertEquals(1, (names() - "Chor").size)
    }

    @Test
    fun aSearchBeginsAtTheTopAndLeavesTheFolderAsItWas() {
        val wanted = ('a'..'o').map { "take $it" }
        runBlocking { wanted.forEach { store.record(folder, it, 1000) } }
        wanted.forEachIndexed { i, name ->
            assertTrue(File("${store.location}/${folder.name}/$name.wav").setLastModified(1_700_000_000_000 + i * 60_000))
        }
        onMain(viewModel::refresh)
        waitFor("take o")
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(wanted.lastIndex)
        waitFor("take a").assertIsDisplayed()
        repeat(2) {
            waitFor(R.string.search).performClick()
            waitFor("take o").assertIsDisplayed()
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(wanted.lastIndex)
            waitUntilGone("take o")
            // Another text, read from the top.
            waitFor(hasSetTextAction()).performTextInput("take")
            waitFor("take o").assertIsDisplayed()
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(wanted.lastIndex)
            waitFor(R.string.end_search).performClick()
            waitFor(R.string.search)
            waitFor("take a").assertIsDisplayed()
            assertTrue(nodes(hasText("take o")).isEmpty())
        }
    }

    /** Begins picking with the first one. */
    private fun pick(vararg names: String) {
        waitFor(names.first()).performTouchInput { longClick() }
        waitFor(text(R.string.picked, 1))
        names.drop(1).forEach { waitFor(it).performClick() }
        waitFor(text(R.string.picked, names.size))
    }

    private fun counted(@PluralsRes id: Int, count: Int, vararg args: Any) =
        activity.resources.getQuantityString(id, count, count, *args)

    private fun namesIn(inside: FolderPath) = runBlocking { store.names(inside) }

    @Test
    fun severalRecordingsAreMovedAtOnce() {
        val inner = runBlocking { store.createFolder(folder, "inner") }
        for (name in listOf("a", "b", "c")) listed(name, 1000)
        waitFor("inner").assertHasClickAction()
        pick("a", "c", "b")
        waitFor("b").assertIsSelected().performClick()
        waitFor("b").assertIsNotSelected()
        waitFor("c").assertIsSelected()
        waitFor("inner").assertHasNoClickAction()
        assertTrue(nodes(has(text(R.string.action_record))).isEmpty())
        assertEquals(AppState(Screen.Library(folder)), viewModel.state.value)

        waitFor(R.string.move).performClick()
        waitFor(R.string.move_here).assertIsNotEnabled()
        waitFor(hasText("inner") and hasClickAction()).performClick()
        waitFor(hasText(text(R.string.move_here)) and isEnabled()).performClick()
        waitFor(counted(R.plurals.moved_many, 2, "inner"))
        assertEquals(setOf("a", "c"), namesIn(inner))
        assertEquals(setOf("b"), names())
        waitFor(R.string.action_record)
        assertNull(viewModel.notice.value)
    }

    @Test
    fun whatIsAlreadyInTheFolderIsNotMoved() {
        recordedBelow("Müller Interview")
        waitFor(R.string.search).performClick()
        pick("Müller Interview", "Chor")
        waitFor(R.string.move).performClick()
        waitFor(hasText(text(R.string.move_here)) and isEnabled()).performClick()
        // As if only the other one had been chosen.
        waitFor(text(R.string.moved_to, folder.name))
        assertEquals(setOf("Müller Interview", "Chor"), names())
        assertEquals("", viewModel.state.value.query)
    }

    @Test
    fun severalRecordingsGoToTheTrashAndComeBack() {
        for (name in listOf("a", "b", "c")) listed(name, 1000)
        pick("a")
        waitFor(R.string.pick_all).performClick()
        waitFor(text(R.string.picked, 3))
        waitFor("b").performClick()
        waitFor(R.string.delete).performClick()
        waitFor(counted(R.plurals.moved_many_to_trash, 2))
        assertEquals(setOf("b"), names())
        assertEquals(setOf("a", "c"), trashed().toSet())
        waitFor(R.string.undo).performClick()
        waitFor(counted(R.plurals.restored_many, 2))
        assertEquals(setOf("a", "b", "c"), names())
        waitFor(hasText("a"))
    }

    @Test
    fun whatIsGoneDoesNotKeepTheOthersFromMoving() {
        val inner = runBlocking { store.createFolder(folder, "inner") }
        for (name in listOf("a", "b", "c", "d", "e")) listed(name, 1000)
        pick("a", "b", "c", "d", "e")
        shell("rm ${store.location}/${folder.name}/c.wav")
        waitFor(R.string.move).performClick()
        waitFor(hasText("inner") and hasClickAction()).performClick()
        waitFor(hasText(text(R.string.move_here)) and isEnabled()).performClick()
        waitFor(text(R.string.some_failed, 1, 5))
        waitFor(R.string.storage_not_found)
        waitFor(R.string.ok).performClick()
        assertEquals(setOf("a", "b", "d", "e"), namesIn(inner))
        assertEquals(emptySet<String>(), names())
        waitUntil("ended") { viewModel.picked.value.isEmpty() }
    }

    @Test
    fun backEndsPickingBeforeTheSearch() {
        recordedBelow("Müller Interview")
        search("muller")
        waitUntilGone("Chor")
        pick("Müller Interview")
        onMain { activity.onBackPressedDispatcher.onBackPressed() }
        waitFor(hasSetTextAction()).assert(hasText("muller"))
        compose.waitForIdle()
        waitFor(hasSetTextAction()).assertIsNotFocused()
        assertEquals(emptySet<String>(), viewModel.picked.value)
        assertEquals("muller", viewModel.state.value.query)
        onMain { activity.onBackPressedDispatcher.onBackPressed() }
        waitFor("Chor")
        assertEquals(AppState(Screen.Library(folder)), viewModel.state.value)
    }

    @Test
    fun theRunningRecordingCannotBePicked() {
        listed("a", 1000)
        waitFor(R.string.action_record).performClick()
        waitForAudio(300)
        onMain { activity.onBackPressedDispatcher.onBackPressed() }
        waitFor(hasText(text(R.string.being_recorded))).performTouchInput { longClick() }
        compose.waitForIdle()
        assertEquals(emptySet<String>(), viewModel.picked.value)
        pick("a")
        waitFor(R.string.pick_all).performClick()
        onMain {
            viewModel.library.value.recordings.single { it.ref.name != "a" }.let { viewModel.togglePick(it.ref) }
        }
        compose.waitForIdle()
        waitFor(text(R.string.picked, 1))
        waitFor(R.string.end_picking).performClick()
        waitFor(hasText(text(R.string.recording))).performClick()
        // Otherwise the question for its name could come up in the next test.
        waitFor(R.string.action_stop).performClick()
        waitFor(R.string.skip).performClick()
        waitUntil("named") { viewModel.naming.value == null }
    }

    @Test
    fun onlyWhatIsListedIsPicked() {
        for (name in listOf("a", "b")) listed(name, 1000)
        pick("a", "b")
        turn(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
        waitFor(text(R.string.picked, 2))
        waitFor(R.string.delete).assertIsDisplayed()
        turn(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
        shell("rm ${store.location}/${folder.name}/a.wav")
        onMain(viewModel::refresh)
        waitFor(text(R.string.picked, 1))
        waitFor("b").assertIsSelected()
        onMain(viewModel::openTrash)
        assertEquals(emptySet<String>(), viewModel.picked.value)
    }

    /** However quickly it is done, or fails. */
    @Test
    fun theRecordButtonComesBackOnlyAfterADoubleTap() {
        val ref = listed("a", 1000)
        pick("a")
        shell("rm ${store.location}/${folder.name}/a.wav")
        val start = SystemClock.uptimeMillis()
        onMain { assertTrue(viewModel.moveToTrash(listOf(ref))) }
        waitUntil("ended") { viewModel.picked.value.isEmpty() }
        val took = SystemClock.uptimeMillis() - start
        assertTrue("$took", took >= DOUBLE_TAP_MS)
        waitFor(R.string.storage_not_found)
        waitFor(R.string.ok).performClick()
        waitFor(R.string.action_record)
    }

    /** A tap beside the notice closes it, and Delete is beside it. */
    @Test
    fun whatFailedOfSeveralIsToldOnlyAfterADoubleTap() {
        val refs = listOf(listed("a", 1000), listed("b", 1000))
        pick("a", "b")
        shell("rm ${store.location}/${folder.name}/a.wav ${store.location}/${folder.name}/b.wav")
        val start = SystemClock.uptimeMillis()
        onMain { assertTrue(viewModel.moveToTrash(refs)) }
        waitUntil("told") { viewModel.notice.value != null }
        val took = SystemClock.uptimeMillis() - start
        assertTrue("$took", took >= DOUBLE_TAP_MS)
        waitFor(text(R.string.some_failed, 2, 2))
        waitFor(R.string.ok).performClick()
    }

    /** With lasting access to the test folder. The activity is another one afterwards. */
    private fun withGrantedFolder(test: (Uri) -> Unit) {
        clearTestRoot()
        testRoot.mkdirs()
        onMain { activity.finishAndRemoveTask() }
        waitUntil("closed") { activity.isDestroyed }
        val granted = grantedTree()
        activity = openMainActivity()
        try {
            test(granted)
        } finally {
            runBlocking { app.stores.choose(null) }
            clearTestRoot()
        }
    }

    @Test
    fun anotherLocationEndsTheRunAndIsTheReason() = withGrantedFolder { granted ->
        onMain { viewModel.open(folder) }
        val refs = listOf("a", "b", "c").map { listed(it, 1000) }
        pick("a", "b", "c")
        runBlocking {
            // The first one waits for this and is still changed where it was seen.
            app.activeRecordings.locked(store.location) {
                onMain { assertTrue(viewModel.moveToTrash(refs)) }
                SystemClock.sleep(1000)
                app.stores.choose(granted)
            }
        }
        waitFor(text(R.string.some_failed, 2, 3))
        waitFor(R.string.storage_location_gone)
        waitFor(R.string.choose_folder)
        assertFalse(File(testRoot, ".trash").exists())
        assertEquals(setOf("b", "c"), names())

        // Undo looks where the recording went, and says so if that is not the location now.
        waitFor(R.string.ok).performClick()
        waitFor(R.string.undo).performClick()
        waitFor(R.string.storage_location_gone)
        waitFor(R.string.ok).performClick()
        runBlocking { app.stores.choose(null) }
        assertEquals(listOf("a"), trashed())
    }

    @Test
    fun aFolderOutOfReachIsNotTakenForLostRecordings() = withGrantedFolder { granted ->
        val away = "${testRoot.path}-away"
        val trash = File(store.location, ".trash")
        try {
            onMain { viewModel.chooseLocation(granted) }
            waitUntil("chosen") { runBlocking { app.stores.chosenLocation() } == granted.toString() }
            waitUntilPossible()
            runBlocking { for (name in listOf("a", "b")) app.stores.current().record(FolderPath.ROOT, name, 1000) }
            onMain(viewModel::refresh)
            pick("a", "b")
            // Only if it is empty.
            shell("rmdir ${trash.path}")
            val hadTrash = trash.exists()
            shell("mv ${testRoot.path} $away")
            waitFor(R.string.delete).performClick()
            waitFor(text(R.string.some_failed, 2, 2))
            waitFor(R.string.storage_location_gone)
            waitFor(R.string.choose_folder)
            assertEquals(hadTrash, trash.exists())
            waitFor(R.string.ok).performClick()
            waitFor(R.string.location_unreachable)
            waitFor(R.string.ok).performClick()
        } finally {
            shell("rm -rf $away")
        }
    }

    /** The record button comes to where Share was, beside Delete. The second tap may miss a little. */
    @Test
    fun aDoubleTapOnDeleteDoesNotRecord() {
        listed("a", 1000)
        // There they are certainly in the same place.
        turn(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
        val record = waitFor(R.string.action_record).fetchSemanticsNode().run { Rect(positionOnScreen, size.toSize()) }
        pick("a")
        val common = placeOf(R.string.share).intersect(record)
        assertTrue("$common", common.width > 10 && common.height > 10)
        val delete = placeOf(R.string.delete).center
        tap(delete.x, delete.y)
        waitForSecondTap()
        tap(common.center.x, common.center.y)
        assertNull(viewModel.dialog.value)
        waitFor(R.string.moved_to_trash)
        waitFor(R.string.action_record)
        assertEquals(AppState(Screen.Library(folder)), viewModel.state.value)
        assertFalse(RecorderStateHolder.busy.value)
        assertEquals(listOf("a"), trashed())
    }

    /** What would go to the menu of Android, which is not opened, so that no other app comes to the front. */
    private fun shareReady(entries: List<RecordingEntry>, size: ShareSize): Intent {
        lateinit var intent: Intent
        val picked = viewModel.picked.value
        withoutMenu {
            onMain { viewModel.share(entries, size) }
            compose.waitUntil("ready", 30_000) { viewModel.readyToShare.value != null }
            compose.waitForIdle()
            SystemClock.sleep(200)
            intent = viewModel.readyToShare.value!!
            // Not yet: the record button would come up under the finger.
            assertEquals(picked, viewModel.picked.value)
            onMain(viewModel::shared)
        }
        assertNull(viewModel.shrinking.value)
        return intent
    }

    /** It is only opened while the app is in front. */
    private fun withoutMenu(block: () -> Unit) {
        onMain { InstrumentationRegistry.getInstrumentation().callActivityOnPause(activity) }
        try {
            block()
        } finally {
            onMain { InstrumentationRegistry.getInstrumentation().callActivityOnResume(activity) }
        }
    }

    private fun entries(vararg names: String) = names.map { name -> viewModel.library.value.recordings.single { it.ref.name == name } }

    private fun assertReadable(intent: Intent, uris: List<Uri>) {
        val clip = intent.clipData!!
        assertEquals(uris, List(clip.itemCount) { clip.getItemAt(it).uri })
        assertTrue(uris.all { it.scheme == "content" })
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    private val shared = File(context.cacheDir, "shared")

    /** Long enough to do something in the meantime. */
    private fun listedLong(name: String, ms: Long): RecordingEntry {
        listed(name, 1000)
        val bytes = AudioFormat().msToBytes(ms)
        RandomAccessFile("${store.location}/${folder.name}/$name.wav", "rw").use {
            it.write(wavHeader(AudioFormat(), bytes))
            it.setLength(44 + bytes)
        }
        onMain(viewModel::refresh)
        waitUntil("long") { entries(name).single().durationMs == ms }
        return entries(name).single()
    }

    @Test
    fun sharingAllowsTheOtherAppToReadTheFile() {
        val ref = listed("a", 1000)
        val intent = shareReady(entries("a"), ShareSize.ORIGINAL)
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("audio/wav", intent.type)
        assertEquals(ref.uri, intent.getParcelableExtra(Intent.EXTRA_STREAM) as Uri?)
        assertReadable(intent, listOf(ref.uri))
    }

    @Test
    fun severalRecordingsAreSharedTogether() {
        val refs = listOf(listed("a", 1000), listed("b", 1000))
        pick("a", "b")
        waitFor(R.string.share).performClick()
        val size = Formatter.formatShortFileSize(activity, entries("a", "b").sumOf { it.sizeBytes })
        waitFor(hasText(text(R.string.share_original)) and hasText(size)).assertHasClickAction()
        waitFor(hasText(text(R.string.share_small)) and hasText(text(R.string.share_small_text))).assertHasClickAction()
        val (original, small) = ShareSize.entries.map {
            onMain(viewModel::pickAll)
            assertEquals(2, viewModel.picked.value.size)
            // What was picked is done with, as after moving.
            shareReady(entries("a", "b"), it).also { assertEquals(emptySet<String>(), viewModel.picked.value) }
        }
        assertEquals(Intent.ACTION_SEND_MULTIPLE, original.action)
        assertEquals("audio/wav", original.type)
        assertEquals(refs.map { it.uri }, original.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))
        assertReadable(original, refs.map { it.uri })
        assertEquals(Intent.ACTION_SEND_MULTIPLE, small.action)
        assertEquals("audio/mp4", small.type)
        val copies = small.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)!!
        assertEquals(listOf("a.m4a", "b.m4a"), copies.map { it.lastPathSegment!!.substringAfterLast('/') })
        assertReadable(small, copies)
        assertNull(viewModel.dialog.value)
    }

    @Test
    fun aSmallCopyLeavesTheRecordingUntouched() {
        val ref = listed("a", 5000)
        val before = runBlocking { store.bytes(ref) }
        waitFor("a").performClick()
        waitUntilPossible()
        waitFor(R.string.share).performClick()
        waitFor(R.string.share_small)
        val uri = shareReady(entries("a"), ShareSize.SMALL).getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
        val copy = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        assertTrue("${copy.size}", copy.size in 1000..before.size / 5)
        assertTrue(before.contentEquals(runBlocking { store.bytes(ref) }))
        assertEquals(setOf("a"), names())
    }

    private fun keepsScreenOn(): Boolean {
        fun View.keeps(): Boolean =
            keepScreenOn || this is ViewGroup && (0 until childCount).any { getChildAt(it).keeps() }
        return compose.runOnUiThread { WindowInspector.getGlobalWindowViews().any { it.keeps() } }
    }

    @Test
    fun aCancelledShareLeavesNothing() {
        shared.deleteRecursively()
        val entry = listedLong("a", 3_600_000)
        pick("a")
        waitFor(R.string.share).performClick()
        waitFor(R.string.share_small)
        assertFalse(keepsScreenOn())
        waitFor(R.string.share_small).performClick()
        waitUntil("progress") { (viewModel.shrinking.value ?: 0f) > 0 }
        waitUntil("screen kept on", ::keepsScreenOn)
        // Turning does not end it, and a second one does not begin.
        turn(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
        onMain { viewModel.share(listOf(entry), ShareSize.SMALL) }
        assertEquals(1, shared.list()!!.size)
        waitFor(R.string.cancel).performClick()
        waitUntil("ended") { viewModel.shrinking.value == null }
        assertNull(viewModel.readyToShare.value)
        assertNull(viewModel.dialog.value)
        waitUntil("screen may go off") { !keepsScreenOn() }
        assertNull(viewModel.notice.value)
        assertEquals(setOf(entry.ref.uri.toString()), viewModel.picked.value)
        assertEquals(emptyList<String>(), shared.list()!!.toList())
    }

    @Test
    fun tooManyAreNotSharedAndStayPicked() {
        for (name in listOf("a", "b", "c")) listed(name, 1000)
        onMain { viewModel.mostShared = 2 }
        pick("a", "b", "c")
        waitFor(R.string.share).performClick()
        waitFor(text(R.string.too_many_to_share, 2))
        assertNull(viewModel.dialog.value)
        waitFor(R.string.ok).performClick()
        assertEquals(3, viewModel.picked.value.size)
        waitFor("c").performClick()
        waitFor(R.string.share).performClick()
        waitFor(R.string.share_original)
    }

    @Test
    fun ifTheMenuCannotBeOpenedThatIsTold() {
        shared.deleteRecursively()
        listed("a", 1000)
        pick("a")
        // As if there were more than Android can pass on.
        val refusing = object : ContextWrapper(activity) {
            override fun startActivity(intent: Intent) = throw RuntimeException("test")
        }
        onMain {
            activity.setContent {
                CompositionLocalProvider(LocalContext provides refusing) { ClearRecTheme { AppRoot(viewModel) } }
            }
        }
        waitFor(R.string.share).performClick()
        waitFor(R.string.share_small).performClick()
        waitFor(R.string.share_menu_failed)
        waitFor(R.string.ok).performClick()
        assertNull(viewModel.readyToShare.value)
        assertEquals(1, viewModel.picked.value.size)
        waitUntil("tidied up") { shared.list()!!.isEmpty() }
    }

    /** The encoder loses a part, and there is no other one to make it again. */
    @Test
    fun aCopyWithAGapIsNotShared() {
        shared.deleteRecursively()
        val entry = listedLong("a", 60_000)
        val codecs = mutableListOf<MediaCodec>()
        var lost = 0
        onMain {
            viewModel.encoder = M4aEncoder {
                MediaCodec.createEncoderByType("audio/mp4a-latm").also {
                    codecs += it
                    if (codecs.size > 1) it.release()
                }
            }
        }
        val scope = CoroutineScope(Dispatchers.Unconfined)
        // Unconfined, so that it happens between two steps of the encoder.
        scope.launch {
            viewModel.shrinking.collect { if (it != null && it > 0.3f && lost == 0) lost = losePackets(codecs.last(), 5) }
        }
        try {
            onMain { viewModel.share(listOf(entry), ShareSize.SMALL) }
            waitFor(text(R.string.not_shrunk, "a"))
            waitFor(R.string.ok).performClick()
            waitUntil("ended") { viewModel.shrinking.value == null }
        } finally {
            scope.cancel()
        }
        assertTrue(lost > 0)
        assertNull(viewModel.readyToShare.value)
        assertEquals(emptyList<String>(), shared.list()!!.toList())
    }

    /** One that cannot be made smaller keeps the others from being shared, too. */
    @Test
    fun whatCannotBeMadeSmallerIsNamed() {
        shared.deleteRecursively()
        listed("a", 1000)
        listed("b", 1000)
        RandomAccessFile("${store.location}/${folder.name}/b.wav", "rw").use { it.write(wavHeader(AudioFormat(96_000), 88_200)) }
        onMain(viewModel::refresh)
        waitUntilLoaded()
        pick("a", "b")
        waitFor(R.string.share).performClick()
        waitFor(R.string.share_small).performClick()
        waitFor(text(R.string.not_shrunk, "b"))
        waitFor(R.string.ok).performClick()
        waitUntil("ended") { viewModel.shrinking.value == null }
        assertNull(viewModel.readyToShare.value)
        assertNull(viewModel.dialog.value)
        assertEquals(2, viewModel.picked.value.size)
        assertEquals(emptyList<String>(), shared.list()!!.toList())
    }

    @Test
    fun whatIsGoneBeforeItIsReadIsTold() {
        listed("a", 1000)
        val entries = entries("a")
        assertTrue(File("${store.location}/${folder.name}/a.wav").delete())
        onMain { viewModel.share(entries, ShareSize.SMALL) }
        waitFor(R.string.storage_not_found)
        waitFor(R.string.ok).performClick()
        waitUntil("no longer listed") { viewModel.library.value.recordings.isEmpty() }
        assertNull(viewModel.readyToShare.value)
    }

    @Test
    fun anotherLocationIsTheReasonForNotSharing() = withGrantedFolder { granted ->
        onMain { viewModel.open(folder) }
        listed("a", 1000)
        val entries = entries("a")
        val location = viewModel.library.value.location
        runBlocking { app.stores.choose(granted) }
        onMain { viewModel.share(entries, ShareSize.SMALL, location) }
        waitFor(R.string.storage_location_gone)
        waitFor(R.string.ok).performClick()
        assertNull(viewModel.readyToShare.value)
        runBlocking { app.stores.choose(null) }
    }

    @Test
    fun thePlayerIsFoundAgainAfterTheEndOfTheProcess() {
        val ref = listed("a", 1000)
        val state = AppState(Screen.Library(folder)).at(Screen.Player(ref))
        val store = ViewModelStore()
        val factory = viewModelFactory { initializer { AppViewModel(app, SavedStateHandle(mapOf("state" to state.save()))) } }
        try {
            lateinit var restored: AppViewModel
            onMain { restored = ViewModelProvider(store, factory)[AppViewModel::class.java].apply { onStart() } }
            assertEquals(state, restored.state.value)
            waitUntil("loaded") { restored.recording.value?.ref == ref }
        } finally {
            onMain(store::clear)
        }
    }

    @Test
    fun aSecondTapOnDeleteIsNoSecondDeletion() {
        val ref = listed("a", 1000)
        waitFor("a").performClick()
        waitFor(R.string.delete)
        onMain {
            viewModel.moveToTrash(listOf(ref))
            viewModel.moveToTrash(listOf(ref))
        }
        waitFor(R.string.undo)
        waitUntil("done") { !viewModel.working.value }
        compose.waitForIdle()
        assertNull(viewModel.notice.value)
        assertEquals(listOf("a"), trashed())
    }

    @Test
    fun aSecondTapOnRestoreDoesNotReachTheNextRecording() {
        val a = inTrash("a")
        val b = inTrash("b")
        onMain {
            viewModel.restore(listOf(a))
            viewModel.restore(listOf(b))
        }
        waitUntil("restored") { "a" in names() }
        waitUntil("done") { !viewModel.working.value }
        assertEquals(setOf("a"), names())
        assertEquals(listOf("b"), trashed())
    }

    @Test
    fun whenTheListMovesUpTheNextRestoreCannotBeTappedYet() {
        inTrash("a")
        inTrash("b")
        onMain(viewModel::openTrash)
        waitFor(text(R.string.restore_named, "b")).performClick()
        var enabled = true
        waitUntil("moved up") {
            val gone = nodes(has(text(R.string.restore_named, "b"))).isEmpty()
            val next = nodes(has(text(R.string.restore_named, "a"))).singleOrNull()
            if (gone && next != null) enabled = SemanticsProperties.Disabled !in next.config
            gone && next != null
        }
        assertFalse(enabled)
        waitUntil("can be tapped again") {
            nodes(has(text(R.string.restore_named, "a"))).any { SemanticsProperties.Disabled !in it.config }
        }
        waitFor(text(R.string.restore_named, "a")).performClick()
        waitUntil("both restored") { names() == setOf("a", "b") }
    }

    @Test
    fun afterAFailedChangeTheNextOneIsPossible() {
        val ref = listed("a", 1000)
        assertTrue(File("${store.location}/${folder.name}/a.wav").delete())
        onMain { viewModel.moveToTrash(listOf(ref)) }
        waitFor(R.string.storage_not_found)
        waitFor(R.string.ok).performClick()
        waitUntil("possible") {
            onMain { viewModel.createFolder(folder, "later") }
            runBlocking { store.listFolders(folder) } == listOf("later")
        }
    }

    @Test
    fun afterNamingTheOpenPlayerShowsTheNewName() {
        val name = recordAndStop()
        val entry = runBlocking { store.listRecordings(folder) }.single { it.ref.name == name }
        onMain { viewModel.openRecording(entry) }
        compose.onNode(hasSetTextAction()).performTextReplacement("New")
        compose.onNodeWithText(text(R.string.save)).performClick()
        waitUntil("renamed") { names() == setOf("New") }
        waitUntil("done") { !viewModel.working.value }
        compose.waitForIdle()
        assertEquals("New", (viewModel.state.value.screen as? Screen.Player)?.ref?.name)
    }

    @Test
    fun anEmptyRecordingIsAlsoReportedOnAnotherScreen() {
        onMain { RecorderStateHolder.setBusy(true) }
        waitUntil("seen") { viewModel.recorderActive.value }
        compose.waitForIdle()
        onMain { RecorderStateHolder.setBusy(false) }
        waitFor(R.string.nothing_recorded)
    }

    @Test
    fun typedTextOutlivesWhatAppearsOnTop() {
        val ref = listed("a", 1000)
        menu(R.string.new_folder)
        waitFor(hasSetTextAction()).performTextInput("Wor")
        onMain { viewModel.report(Notice.FolderNotEmpty) }
        waitFor(R.string.folder_not_empty)
        waitFor(R.string.ok).performClick()
        waitFor(hasSetTextAction()).assert(hasText("Wor"))

        onMain { RecorderStateHolder.set(RecorderState.Finished(ref)) }
        waitFor(R.string.skip).performClick()
        waitFor(R.string.create)
        waitFor(hasSetTextAction()).assert(hasText("Wor"))

        waitFor(R.string.cancel).performClick()
        waitUntil("closed") { viewModel.dialog.value == null }
        menu(R.string.new_folder)
        waitFor(hasSetTextAction()).assert(hasText("Wor").not())
    }

    @Test
    fun noOtherFolderIsOfferedDuringARecording() {
        onMain { viewModel.report(Notice.FolderRefused) }
        waitFor(R.string.choose_folder)
        onMain { RecorderStateHolder.setBusy(true) }
        try {
            waitUntil("not offered") { nodes(has(text(R.string.choose_folder))).isEmpty() }
            waitFor(R.string.folder_refused)
        } finally {
            onMain { RecorderStateHolder.setBusy(false) }
        }
        waitFor(R.string.choose_folder)
    }

    @Test
    fun whatCannotBeListedComesWithTheWayOut() {
        for (trash in listOf(false, true)) {
            onMain { if (trash) viewModel.openTrash() }
            waitUntil("loaded") { if (trash) viewModel.trash.value.loaded else viewModel.library.value.loaded }
            compose.waitForIdle()
            fail(trash, StorageError.LOCATION_GONE)
            waitFor(R.string.storage_location_gone)
            waitFor(R.string.choose_folder)
            waitFor(R.string.try_again)
            fail(trash, StorageError.NO_ACCESS)
            if (viewModel.hasStorageAccess()) {
                waitFor(R.string.storage_no_access)
                waitFor(R.string.choose_folder)
            } else {
                waitFor(R.string.list_no_storage)
                waitFor(R.string.allow_access)
            }
        }
    }

    /** As if the storage had answered with [error], which cannot be brought about here. */
    private fun fail(trash: Boolean, error: StorageError) = onMain {
        val content: Any =
            if (trash) TrashContent(loaded = true, error = error) else LibraryContent(folder, loaded = true, error = error)
        val field = AppViewModel::class.java.getDeclaredField(if (trash) "_trash" else "_library")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(viewModel) as MutableStateFlow<Any>).value = content
    }

    private fun nodes(what: SemanticsMatcher) =
        compose.onAllNodes(what).fetchSemanticsNodes(atLeastOneRootRequired = false)

    private fun inTrash(name: String) = listed(name, 1000).let { runBlocking { app.recordings.moveToTrash(it) } }

    private fun trashed() = runBlocking { app.recordings.listTrash() }
        .filter { it.originalFolder == folder }.map { it.entry.ref.name }

    private fun openTrim(name: String) {
        waitFor(name).performClick()
        waitUntilPossible()
        waitFor(R.string.trim).performClick()
        waitUntil("ready to trim") { viewModel.selection.value != null }
        waitFor(R.string.trim_end)
    }

    private fun range() = viewModel.selection.value!!.range
    private fun save(@StringRes choice: Int) {
        waitFor(R.string.save).assertIsEnabled().performClick()
        confirm(choice)
    }

    private fun goesLater() = SemanticsMatcher("goes later") {
        val word = text(R.string.trim_later, "", "").trim(' ', ':')
        it.config.getOrNull(SemanticsProperties.ContentDescription)?.single()?.endsWith(word) == true
    }

    private fun duration(name: String) =
        runBlocking { store.listRecordings(folder).single { it.ref.name == name }.durationMs }

    @Test
    fun trimmingToACopyOpensItWithoutPlaying() {
        listed("a")
        openTrim("a")
        waitFor(R.string.save).assertIsNotEnabled()
        // The start goes to the middle; the finger may go beyond the end.
        waitFor(R.string.trim_start).performTouchInput {
            down(center)
            repeat(20) { moveBy(Offset(width / 10f, 0f)) }
            up()
        }
        val dragged = range().startMs
        assertTrue("$dragged", dragged in 1_000..59_000)
        assertEquals(0L, dragged % 100)
        // Exactly.
        waitFor(R.string.trim_start).performSemanticsAction(SemanticsActions.SetProgress) { it(20_000f) }
        val second = text(R.string.trim_later, text(R.string.trim_start), "1 ").substringBefore("1 ") + "1 "
        waitFor(hasContentDescription(second, substring = true) and goesLater()).performClick()
        waitFor(R.string.trim_end).performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
        assertEquals(TrimRange(21_000, 21_500), range())
        waitFor(R.string.trim_end).performSemanticsAction(SemanticsActions.SetProgress) { it(30_000f) }

        save(R.string.trim_copy)
        val copy = text(R.string.trimmed_mark).let { "a ($it)" }
        waitUntil("opened") { (viewModel.state.value.screen as? Screen.Player)?.ref?.name == copy }
        waitFor(R.string.play).assertIsDisplayed()
        assertFalse(app.player.state.value.isPlaying)
        assertEquals(setOf("a", copy), names())
        assertEquals(9_000L, duration(copy))
        assertEquals(60_000L, duration("a"))
        assertEquals(copy, viewModel.recording.value?.ref?.name)
    }

    @Test
    fun trimmingInPlaceShowsTheNewContent() {
        val ref = listed("a")
        openTrim("a")
        onMain { viewModel.select { TrimRange(10_000, 15_000) } }
        waitFor(R.string.save).performClick()
        waitFor(R.string.trim_replace_text).assertIsDisplayed()
        confirm(R.string.trim_replace)
        waitFor(R.string.trimmed)
        waitUntil("opened") { viewModel.state.value.screen == Screen.Player(ref) }
        waitUntil("shown") { viewModel.recording.value?.durationMs == 5_000L }
        assertNull(app.player.state.value.ref)
        assertEquals(setOf("a"), names())
        assertEquals(5_000L, duration("a"))
        assertNull(viewModel.selection.value)
    }

    @Test
    fun handlesThatAreCloseTogetherCanBothBeGrabbed() {
        listed("a")
        openTrim("a")
        for (at in listOf(0L, 30_000L, 59_500L)) {
            onMain { viewModel.select { TrimRange(at, at + 500) } }
            compose.waitForIdle()
            val start = waitFor(R.string.trim_start).fetchSemanticsNode().boundsInRoot
            val end = waitFor(R.string.trim_end).fetchSemanticsNode().boundsInRoot
            val minimum = 48 * activity.resources.displayMetrics.density - 1
            for (handle in listOf(start, end)) {
                assertTrue("$handle", handle.width >= minimum && handle.height >= minimum)
                assertTrue("$handle", handle.left >= 0 && handle.right <= activity.window.decorView.width)
            }
            assertTrue("$start $end", start.right <= end.left + 1)
        }
        onMain { viewModel.select { TrimRange(30_000, 30_500) } }
        waitFor(R.string.trim_end).performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(width / 10f, 0f)) }
            up()
        }
        assertEquals(30_000L, range().startMs)
        assertTrue("${range()}", range().endMs > 31_000)
        waitFor(R.string.trim_start).performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(-width / 10f, 0f)) }
            up()
        }
        assertTrue("${range()}", range().startMs < 29_000)
    }

    @Test
    fun theSelectionSurvivesTurningAndTheEndOfTheProcessButNotBack() {
        val ref = listed("a")
        openTrim("a")
        val chosen = TrimRange(10_000, 15_000)
        onMain { viewModel.select { chosen } }
        turn(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
        waitFor(R.string.save).assertIsEnabled()
        assertEquals(chosen, range())
        turn(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)

        val state = viewModel.state.value
        val store = ViewModelStore()
        val saved = mapOf("state" to state.save(), "selection" to viewModel.selection.value!!.save())
        val factory = viewModelFactory { initializer { AppViewModel(app, SavedStateHandle(saved)) } }
        try {
            lateinit var restored: AppViewModel
            onMain { restored = ViewModelProvider(store, factory)[AppViewModel::class.java].apply { onStart() } }
            waitUntil("loaded") { restored.recording.value?.ref == ref }
            assertEquals(state, restored.state.value)
            assertEquals(chosen, restored.selection.value?.range)
            assertNull(restored.message.value)
        } finally {
            onMain(store::clear)
        }

        onMain { activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(Screen.Player(ref), viewModel.state.value.screen)
        waitFor(R.string.trim).performClick()
        assertEquals(TrimRange(0, 60_000), range())
    }

    @Test
    fun aFileThatChangesOrDisappearsMeanwhileIsReported() {
        listed("a")
        openTrim("a")
        waitUntilLoaded()
        onMain { viewModel.select { TrimRange(10_000, 15_000) } }
        val file = File("${store.location}/${folder.name}/a.wav")
        assertTrue(file.setLastModified(1_700_000_000_000))
        save(R.string.trim_replace)
        waitFor(R.string.storage_changed)
        waitFor(R.string.ok).performClick()
        waitUntil("chosen anew") { range() == TrimRange(0, 60_000) }
        assertEquals(60_000L, duration("a"))

        assertTrue(file.delete())
        onMain(viewModel::refresh)
        waitFor(R.string.recording_gone)
        assertEquals(AppState(Screen.Library(folder)), viewModel.state.value)
    }

    private fun assertNoNotice() {
        // The player tries more than once before it gives up.
        val end = SystemClock.uptimeMillis() + 5000
        while (SystemClock.uptimeMillis() < end) {
            compose.waitForIdle()
            assertNull(viewModel.notice.value)
            SystemClock.sleep(50)
        }
    }

    @Test
    fun aRecordingThatIsGoneIsToldOnce() {
        listed("a")
        val entry = runBlocking { store.listRecordings(folder).single() }
        val file = File("${store.location}/${folder.name}/a.wav")
        assertTrue(file.delete())
        onMain { viewModel.openRecording(entry) }
        waitFor(R.string.recording_gone)
        assertNoNotice()
        assertNull(app.player.state.value.error)
        assertEquals(AppState(Screen.Library(folder)), viewModel.state.value)

        onMain { viewModel.message.value?.let(viewModel::messageShown) }
        listed("b")
        val other = runBlocking { store.listRecordings(folder).single() }
        onMain { viewModel.openRecording(other) }
        waitUntil("loaded") { viewModel.recording.value == other && app.player.state.value.durationMs > 0 }
        assertTrue(File("${store.location}/${folder.name}/b.wav").delete())
        onMain { viewModel.rename(other.ref, "c") }
        waitFor(R.string.storage_not_found)
        waitFor(R.string.ok).performClick()
        waitUntil("back in the list") { viewModel.state.value == AppState(Screen.Library(folder)) }
        waitUntil("done") { viewModel.mayChange.value }
        assertNull(viewModel.message.value)
    }

    @Test
    fun aTrimThatWasInterruptedIsTold() {
        val original = runBlocking { listed("a", 1000).let { store.listRecordings(folder).single() } }
        val note = app.unfinishedTrims.begin(store, original)
        runBlocking { store.record(folder, ".a ${note.id}.tmp", 500) }
        app.unfinishedTrims.release(note)
        runBlocking { app.recovery.run() }
        waitFor(text(R.string.not_trimmed_one, "a"))
        waitFor(R.string.ok).performClick()
        waitUntil("told once") { viewModel.notice.value == null }
        assertEquals(listOf(original), runBlocking { store.listRecordings(folder) })
        assertEquals(1, runBlocking { store.listFiles(folder) }.size)
    }

    @Test
    fun namesThatCannotBeUsedSayWhy() {
        onMain { viewModel.open(Dialog.NewFolder(folder, store.location)) }
        val field = waitFor(hasSetTextAction())
        val create = hasText(text(R.string.create)) and hasClickAction()
        assertTrue(nodes(has(text(R.string.name_invalid))).isEmpty())
        field.performTextReplacement("   ")
        waitFor(R.string.name_invalid)
        waitFor(create).assertIsNotEnabled()
        field.performTextReplacement("x".repeat(101))
        waitFor(R.string.name_too_long)
        waitFor(create).assertIsNotEnabled()
        field.performTextReplacement("x".repeat(100))
        waitFor(create and isEnabled())
    }

    @Test
    fun aTypedEndingIsNotDoubled() {
        recordAndStop()
        compose.onNode(hasSetTextAction()).performTextReplacement("Notiz.WAV")
        compose.onNodeWithText(text(R.string.save)).performClick()
        waitUntil("named") { names() == setOf("Notiz") }
    }

    /** Without it, a change would happen wherever the storage location is by then. */
    @Test
    fun foldersCanOnlyBeChangedOnceTheirLocationIsKnown() {
        waitUntil("loaded") { viewModel.library.value.location != null }
        compose.waitForIdle()
        fail(trash = false, StorageError.FAILED)
        waitFor(R.string.menu).performClick()
        val items = listOf(R.string.new_folder, R.string.rename_folder, R.string.delete_folder)
        for (item in items) waitFor(hasText(text(item))).assertIsNotEnabled()
        waitFor(hasText(text(R.string.trash))).assertIsEnabled()
        onMain(viewModel::refresh)
        for (item in items) waitFor(hasText(text(item)) and isEnabled())
    }

    @Test
    fun aFolderSeenInAnotherLocationIsNotChanged() {
        runBlocking { store.createFolder(folder, "inner") }
        onMain { viewModel.deleteFolder(folder + "inner", "/elsewhere") }
        waitFor(R.string.storage_location_gone)
        assertEquals(listOf("inner"), runBlocking { store.listFolders(folder) })
    }

    @Test
    fun aChosenFolderThatDisappearsWhileRecordingIsTold() {
        val away = "${testRoot.path}-away"
        clearTestRoot()
        testRoot.mkdirs()
        onMain { activity.finishAndRemoveTask() }
        waitUntil("closed") { activity.isDestroyed }
        val granted = grantedTree()
        activity = openMainActivity()
        try {
            onMain { viewModel.chooseLocation(granted) }
            waitUntil("chosen") { runBlocking { app.stores.chosenLocation() } == granted.toString() }
            waitUntil("ready") { viewModel.mayChange.value }
            waitFor(R.string.action_record).performClick()
            waitForAudio(500)
            shell("mv ${testRoot.path} $away")
            waitFor(R.string.action_stop).performClick()
            waitFor(R.string.recording_unreachable)
            assertNull(viewModel.naming.value)
            waitFor(R.string.ok).performClick()
            waitFor(R.string.location_unreachable)
            waitFor(R.string.ok).performClick()

            onMain(viewModel::openLocation)
            waitFor(text(R.string.storage_location_unreachable, "Recordings/${testRoot.name}"))
            waitFor(R.string.use_default_folder)
            onMain(viewModel::closeDialog)

            shell("mv $away ${testRoot.path}")
            onMain { viewModel.open(FolderPath.ROOT) }
            waitUntil("back") { viewModel.library.value.run { location == granted.toString() && recordings.size == 1 } }
            assertTrue(viewModel.library.value.recordings.single().durationMs >= 500)
        } finally {
            runBlocking { app.stores.choose(null) }
            shell("rm -rf $away")
            clearTestRoot()
        }
    }

    private fun interruptedTrim(name: String, inside: FolderPath = folder, hidden: (TrimNote) -> StoredFile): TrimNote =
        runBlocking {
            val original = store.listRecordings(inside).single { it.ref.name == name }
            val note = app.unfinishedTrims.begin(store, original)
            app.unfinishedTrims.replaces(note, hidden(note)).also {
                store.delete(original.ref)
                app.unfinishedTrims.release(it)
            }
        }

    @Test
    fun aFolderWithALostTrimStaysUntilThatIsGivenUp() {
        val inner = runBlocking { store.createFolder(folder, "inner") }
        val gone = StoredFile(runBlocking { store.record(inner, "gone") }, 1000, Instant.EPOCH)
        val lost = interruptedTrim("gone", inner) { gone }
        fun folders() = runBlocking { store.listFolders(folder) }
        try {
            onMain { viewModel.deleteFolder(inner) }
            waitFor(R.string.trim_blocks_folder)
            waitFor(R.string.cancel).performClick()
            waitUntil("ready") { viewModel.mayChange.value }
            onMain { viewModel.renameFolder(inner, "other") }
            waitFor(R.string.trim_blocks_folder)
            waitFor(R.string.give_up_trim).performClick()
            waitFor(R.string.give_up_trim_text)
            assertEquals(listOf("inner"), folders())
            assertTrue(app.unfinishedTrims.isPending(store.location))
            confirm(R.string.give_up)
            waitFor(R.string.trim_given_up)
            assertFalse(app.unfinishedTrims.isPending(store.location))
            waitUntil("ready") { viewModel.mayChange.value }
            onMain { viewModel.deleteFolder(inner) }
            waitUntil("deleted") { folders().isEmpty() }
        } finally {
            app.unfinishedTrims.remove(lost)
        }
    }

    /** A finger, not a click on a certain button: it hits whatever is there by then. */
    private fun tap(x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            automation.injectInputEvent(event, true)
            event.recycle()
        }
    }

    private fun placeOf(@StringRes button: Int): Rect {
        val node = waitFor(hasText(text(button)) and hasClickAction()).fetchSemanticsNode()
        return Rect(node.positionOnScreen, node.size.toSize())
    }

    /** Compose only goes on with the clock of the test; the new window also needs some real time. */
    private fun waitForSecondTap() {
        compose.mainClock.advanceTimeBy(250)
        SystemClock.sleep(250)
    }

    @Test
    fun aDoubleTapDoesNotGiveUpATrim() {
        val inner = runBlocking { store.createFolder(folder, "inner") }
        val gone = StoredFile(runBlocking { store.record(inner, "gone") }, 1000, Instant.EPOCH)
        val lost = interruptedTrim("gone", inner) { gone }
        try {
            // A long text fills the height, and then the buttons are in the same place.
            turn(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
            onMain { viewModel.open(Dialog.GiveUpTrim(store.location, inner)) }
            val second = placeOf(R.string.give_up)
            onMain(viewModel::closeDialog)
            onMain { viewModel.deleteFolder(inner) }
            waitFor(R.string.trim_blocks_folder)
            waitUntil("ready") { viewModel.mayChange.value }
            val common = placeOf(R.string.give_up_trim).intersect(second)
            assertTrue("$common", common.width > 10 && common.height > 10)
            val place = common.center
            tap(place.x, place.y)
            waitForSecondTap()
            tap(place.x, place.y)
            compose.waitForIdle()
            assertTrue(app.unfinishedTrims.isPending(store.location))
            waitFor(R.string.give_up_trim_text)
            // Later it counts, at the same place.
            waitFor(hasText(text(R.string.give_up)) and isEnabled())
            tap(place.x, place.y)
            waitFor(R.string.trim_given_up)
            assertFalse(app.unfinishedTrims.isPending(store.location))
        } finally {
            app.unfinishedTrims.remove(lost)
        }
    }

    /** The second tap of a double tap comes when the question has just opened. */
    @Test
    fun aDoubleTapConfirmsNothingThatCannotBeUndone() {
        val trashed = runBlocking { app.recordings.moveToTrash(store.record(folder, "gone")) }
        listed("a")
        openTrim("a")
        onMain { viewModel.select { TrimRange(10_000, 15_000) } }
        val questions = listOf(
            Dialog.DeleteForever(trashed) to R.string.delete_forever,
            Dialog.EmptyTrash(listOf(trashed)) to R.string.empty_trash,
            Dialog.SaveTrim(viewModel.recording.value!!.ref) to R.string.trim_replace,
            Dialog.LeaveTrim(store.location, null) to R.string.change_anyway,
        )
        val confirmed = mutableListOf<String>()
        for ((question, button) in questions) {
            onMain { viewModel.open(question) }
            val place = placeOf(button).center
            SystemClock.sleep(500)
            onMain(viewModel::closeDialog)
            compose.waitForIdle()
            SystemClock.sleep(500)
            onMain { viewModel.open(question) }
            waitForSecondTap()
            tap(place.x, place.y)
            compose.waitForIdle()
            if (viewModel.dialog.value != question) confirmed += question::class.simpleName!!
            onMain(viewModel::closeDialog)
            compose.waitForIdle()
        }
        assertEquals(emptyList<String>(), confirmed)
    }

    /** Only the recovery deals with an incomplete copy. */
    @Test
    fun aFolderIsChangedAtOnceIfTheRecoveryCanFinishTheTrim() {
        val inner = runBlocking { store.createFolder(folder, "inner") }
        runBlocking { store.record(inner, "a") }
        val note = interruptedTrim("a", inner) { note ->
            runBlocking {
                store.record(inner, ".a ${note.id}.tmp", 500)
                store.listFiles(inner).single { note.id in it.ref.name }
            }
        }
        app.unfinishedTrims.save(note.copy(copyUri = "${note.uri}.gone"))
        onMain { viewModel.renameFolder(inner, "other") }
        waitUntil("renamed") { runBlocking { store.listFolders(folder) } == listOf("other") }
        assertNull(viewModel.dialog.value)
        assertEquals(500L, runBlocking { store.listRecordings(folder + "other").single().durationMs })
    }

    @Test
    fun givingUpGoesWithTheNewLocation() {
        clearTestRoot()
        testRoot.mkdirs()
        onMain { activity.finishAndRemoveTask() }
        waitUntil("closed") { activity.isDestroyed }
        val granted = grantedTree()
        activity = openMainActivity()
        onMain { viewModel.open(folder) }
        val gone = StoredFile(listed("gone", 1000), 1000, Instant.EPOCH)
        val lost = interruptedTrim("gone") { gone }
        try {
            onMain { viewModel.chooseLocation(granted) }
            waitFor(R.string.give_up_trim).performClick()
            confirm(R.string.give_up)
            waitUntil("chosen") { runBlocking { app.stores.chosenLocation() } == granted.toString() }
            waitUntil("given up") { !app.unfinishedTrims.isPending(store.location) }
        } finally {
            app.unfinishedTrims.remove(lost)
            runBlocking { app.stores.choose(null) }
            clearTestRoot()
        }
    }

    /** Only the folder is changed, and the recovery does not run. */
    @Test
    fun aTrimEndedByAFolderChangeForgetsThePosition(): Unit = runBlocking {
        val inner = store.createFolder(folder, "inner")
        val original = store.record(inner, "a")
        val key = original.uri.toString()
        app.db.meta().put(RecordingMeta(key, 900))
        interruptedTrim("a", inner) { note ->
            runBlocking {
                store.record(inner, ".a ${note.id}.tmp", 500)
                store.listFiles(inner).single { note.id in it.ref.name }
            }
        }
        val renamed = app.recordings.renameFolder(inner, "other")
        assertEquals(500L, store.listRecordings(renamed).single().durationMs)
        assertNull(app.db.meta().get(key))
        assertNull(app.db.meta().get(store.listRecordings(renamed).single().ref.uri.toString()))
    }

    /** Without a grant for [elsewhere], going on is refused, but it was tried. */
    @Test
    fun aLocationWithAnUnfinishedTrimIsNotLeftUnasked() {
        val elsewhere = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", "primary:Gone")
        val gone = StoredFile(listed("gone", 1000), 1000, Instant.EPOCH)
        val lost = interruptedTrim("gone") { gone }
        try {
            onMain { viewModel.chooseLocation(elsewhere) }
            waitFor(R.string.leave_trim)
            waitFor(R.string.cancel).performClick()
            compose.waitForIdle()
            assertNull(viewModel.notice.value)
            // As long as that takes, there is a sign of it.
            runBlocking {
                app.activeRecordings.locked(store.location) {
                    onMain { viewModel.chooseLocation(elsewhere) }
                    waitFor(hasContentDescription(text(R.string.working)))
                    assertFalse(viewModel.mayChange.value)
                }
            }
            confirm(R.string.change_anyway)
            waitFor(R.string.folder_refused)
            waitFor(R.string.ok).performClick()
            assertTrue(app.unfinishedTrims.isPending(store.location))
            onMain { viewModel.chooseLocation(elsewhere) }
            waitFor(R.string.give_up_trim).performClick()
            waitFor(R.string.give_up_trim_text)
            confirm(R.string.give_up)
            waitFor(R.string.folder_refused)
            waitFor(R.string.ok).performClick()
            // The old folder stays, and so does what is unfinished in it.
            assertTrue(app.unfinishedTrims.isPending(store.location))
        } finally {
            app.unfinishedTrims.remove(lost)
        }

        // What can be finished is no reason to ask.
        listed("a", 1000)
        interruptedTrim("a") { note ->
            runBlocking {
                store.record(folder, ".a ${note.id}.tmp", 500)
                store.listFiles(folder).single { note.id in it.ref.name }
            }
        }
        onMain { viewModel.chooseLocation(elsewhere) }
        waitFor(R.string.folder_refused)
        assertNull(viewModel.dialog.value)
        waitFor(R.string.ok).performClick()
        assertEquals(500L, duration("a"))
        assertFalse(app.unfinishedTrims.isPending(store.location))
    }

    @Test
    fun aFileThatChangesDuringTheQuestionIsNotSaved() {
        val ref = listed("a")
        openTrim("a")
        waitUntilLoaded()
        onMain { viewModel.select { TrimRange(10_000, 15_000) } }
        waitFor(R.string.save).performClick()
        waitFor(R.string.trim_replace)
        assertTrue(File("${store.location}/${folder.name}/a.wav").setLastModified(1_700_000_000_000))
        onMain(viewModel::refresh)
        waitUntil("chosen anew") { range() == TrimRange(0, 60_000) }
        assertNull(viewModel.dialog.value)
        waitFor(R.string.recording_changed)
        // Nor by a tap that was on its way.
        waitUntilLoaded()
        onMain { assertFalse(viewModel.trim(TrimMode.REPLACE)) }
        assertEquals(Screen.Trim(ref), viewModel.state.value.screen)
    }

    /** What is still being loaded would already see the changes a test makes. */
    private fun waitUntilLoaded() {
        val field = AppViewModel::class.java.getDeclaredField("loading").apply { isAccessible = true }
        waitUntil("loaded") { (field.get(viewModel) as Job?)?.isActive != true }
    }

    @Test
    fun whatIsTooShortOrCannotBeReadIsNotTrimmed() {
        listed("short", 500)
        listed("empty", 0)
        listed("damaged", 1000)
        File("${store.location}/${folder.name}/damaged.wav").writeText("Not a recording")
        onMain(viewModel::refresh)
        for (name in listOf("short", "empty", "damaged")) {
            waitFor(name).performClick()
            waitUntil(name) { viewModel.recording.value?.ref?.name == name }
            if (name == "damaged") {
                // Otherwise it would come up in the next test.
                waitFor(R.string.not_playable)
                waitFor(R.string.ok).performClick()
                waitUntil("acknowledged") { app.player.state.value.error == null }
            }
            waitFor(R.string.move)
            compose.waitForIdle()
            assertTrue(name, nodes(has(text(R.string.trim))).isEmpty())
            onMain { activity.onBackPressedDispatcher.onBackPressed() }
        }
    }

    @Test
    fun thePreviewEndsWithTheSelectionAndNeedsAFreeMicrophone() {
        listed("a")
        openTrim("a")
        onMain { viewModel.select { TrimRange(10_000, 11_000) } }
        waitFor(R.string.trim_preview).performClick()
        waitUntil("plays") { app.player.state.value.run { isPreview && isPlaying } }
        waitUntil("ends") { app.player.state.value.run { isPreview && !isPlaying && positionMs == 1000L } }
        // What is chosen anew is not what is loaded.
        onMain { viewModel.select { TrimRange(10_000, 20_000) } }
        waitUntil("unloaded") { app.player.state.value.ref == null }
        waitFor(R.string.trim_preview).performClick()
        waitUntil("plays again") { app.player.state.value.run { isPlaying && durationMs == 10_000L } }
        onMain { RecorderStateHolder.setBusy(true) }
        try {
            waitFor(R.string.no_playback_while_recording)
            onMain { app.player.pause() }
            waitFor(R.string.trim_preview).assertIsNotEnabled()
        } finally {
            onMain { RecorderStateHolder.setBusy(false) }
        }
        onMain { activity.onBackPressedDispatcher.onBackPressed() }
        waitUntil("ended by leaving") { app.player.state.value.ref == null }
    }

    /** Large enough to do something in the meantime. */
    @Test
    fun savingGoesOnWhereverTheUserGoes() {
        val ref = listed("a", 1000)
        val bytes = 88_200L * 6000
        RandomAccessFile("${store.location}/${folder.name}/a.wav", "rw").use {
            it.write(wavHeader(AudioFormat(), bytes))
            it.setLength(44 + bytes)
        }
        onMain(viewModel::refresh)
        waitUntil("long") { viewModel.library.value.recordings.single().durationMs == 6_000_000L }
        openTrim("a")
        onMain { viewModel.select { TrimRange(1000, 5_999_000) } }
        waitUntil("loaded") { viewModel.recording.value != null }
        onMain {
            assertTrue(viewModel.trim(TrimMode.REPLACE))
            // A double tap, and a change of the same file.
            assertFalse(viewModel.trim(TrimMode.REPLACE))
            assertFalse(viewModel.moveToTrash(listOf(ref)))
            app.player.play(ref)
        }
        turn(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
        waitUntil("progress") { (viewModel.runningTrim.value?.progress ?: 0f) > 0 }
        assertFalse(viewModel.mayChange.value)
        waitFor(R.string.trim_preview).assertIsNotEnabled()
        onMain { activity.onBackPressedDispatcher.onBackPressed() }
        waitFor(R.string.play).assertIsNotEnabled()
        assertNull(app.player.state.value.ref)
        assertNotNull(viewModel.runningTrim.value)
        turn(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
        compose.waitUntil("replaced", 60_000) { viewModel.runningTrim.value == null }
        waitUntil("shown") { viewModel.recording.value?.durationMs == 5_998_000L }
        assertNull(viewModel.notice.value)
        assertEquals(listOf("a.wav"), File("${store.location}/${folder.name}").list()!!.toList())
        waitUntilPossible()
        waitFor(R.string.play).assertIsEnabled()
    }
}
