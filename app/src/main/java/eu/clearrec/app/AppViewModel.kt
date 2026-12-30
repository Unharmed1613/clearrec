package eu.clearrec.app

import android.Manifest.permission.RECORD_AUDIO
import android.app.Application
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.ContextCompat.checkSelfPermission
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import eu.clearrec.app.backup.BackupProblem
import eu.clearrec.app.backup.BackupResult
import eu.clearrec.app.backup.BackupTask
import eu.clearrec.app.backup.GoogleBackup
import eu.clearrec.app.cloud.CloudError
import eu.clearrec.app.cloud.CloudException
import eu.clearrec.app.cloud.CloudProvider
import eu.clearrec.app.core.Listed
import eu.clearrec.app.core.SortOrder
import eu.clearrec.app.core.TrimRange
import eu.clearrec.app.core.canTrim
import eu.clearrec.app.core.comparator
import eu.clearrec.app.core.matches
import eu.clearrec.app.core.parseWavHeader
import eu.clearrec.app.core.sanitizeName
import eu.clearrec.app.edit.RunningTrim
import eu.clearrec.app.edit.TrimMode
import eu.clearrec.app.edit.readStart
import eu.clearrec.app.play.PlaybackError
import eu.clearrec.app.play.PlaybackProblem
import eu.clearrec.app.record.RecorderService
import eu.clearrec.app.record.RecorderState
import eu.clearrec.app.record.RecorderStateHolder
import eu.clearrec.app.record.isStorageFull
import eu.clearrec.app.share.M4aEncoder
import eu.clearrec.app.share.ShareSize
import eu.clearrec.app.share.canEncode
import eu.clearrec.app.share.shareIntent
import eu.clearrec.app.storage.FileStore
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.LocationProblem
import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import eu.clearrec.app.storage.TrashEntry
import eu.clearrec.app.storage.listRecordingsBelow
import eu.clearrec.app.waveform.WaveformKey
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.text.Collator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "AppViewModel"

/**
 * [error]: it could not be listed. [location] is where it is, null as long as unknown.
 * [isSearch]: the recordings are also those of the folders below, which are not listed themselves.
 */
data class LibraryContent(
    val folder: FolderPath,
    val folders: List<String> = emptyList(),
    val recordings: List<RecordingEntry> = emptyList(),
    val loaded: Boolean = false,
    val error: StorageError? = null,
    val location: String? = null,
    val isSearch: Boolean = false,
)

data class TrashContent(
    val entries: List<TrashEntry> = emptyList(),
    val loaded: Boolean = false,
    val error: StorageError? = null,
)

sealed interface Dialog {
    /** [location] is where [parent] was seen. */
    data class NewFolder(val parent: FolderPath, val location: String?) : Dialog
    data class RenameFolder(val folder: FolderPath, val location: String?) : Dialog
    data class RenameRecording(val ref: RecordingRef) : Dialog

    /** [folder] is the one looked into; [folders] is null while loading. [location] is where [refs] were seen. */
    data class Move(
        val refs: List<RecordingRef>, val folder: FolderPath, val folders: List<String>? = null,
        val location: String? = null,
    ) : Dialog
    data class DeleteForever(val ref: RecordingRef) : Dialog

    /** A copy or in place of the original? */
    data class SaveTrim(val ref: RecordingRef) : Dialog

    /** The storage location is to become [tree], but a trim in the present one is not finished. */
    data class LeaveTrim(val location: String, val tree: Uri?) : Dialog

    /** [folder] cannot be renamed or deleted now, see [StorageError.TRIM_BLOCKS]. */
    data class BlockedByTrim(val location: String, val folder: FolderPath) : Dialog

    /** Forget the unfinished trims in [folder] of [location]? [leave] is what it is for, if not for a folder. */
    data class GiveUpTrim(val location: String, val folder: FolderPath, val leave: LeaveTrim? = null) : Dialog
    data class EmptyTrash(val refs: List<RecordingRef>) : Dialog

    /** [name] is null if the provider does not tell. [isUnreachable]: the default folder stands in for it. */
    data class Location(val name: String?, val isDefault: Boolean, val isUnreachable: Boolean = false) : Dialog
    data object Sort : Dialog

    /** The originals or small copies? [location] is where [entries] were seen. */
    data class Share(val entries: List<RecordingEntry>, val location: String? = null) : Dialog
}

/**
 * Shown for a moment. [undo] are recordings in the trash of [location] that can be restored. With
 * a [count], [text] is a plural, and [arg] comes after the number.
 */
class Message(
    val text: Int, val arg: String? = null, val undo: List<RecordingRef> = emptyList(), val count: Int? = null,
    val location: String? = null,
)

/** A little longer than what Android takes for a double tap. */
internal const val DOUBLE_TAP_MS = 400L

class AppViewModel(application: Application, private val saved: SavedStateHandle) : AndroidViewModel(application) {
    private val app = application as ClearRecApp

    /** For what must be carried through even if the app is closed at that moment. */
    private val changes = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(AppState.restore(saved.get<ArrayList<String>>(STATE)))
    val state: StateFlow<AppState> = _state.asStateFlow()

    private val _library = MutableStateFlow(LibraryContent(_state.value.folder, isSearch = _state.value.query != null))

    /** As shown. Waits for the setting, so that the list never appears in another order first. */
    val library: StateFlow<LibraryContent> =
        combine(_library, app.settings.sortOrder, _state.map { it.query }.distinctUntilChanged(), ::arranged)
            .stateIn(viewModelScope, SharingStarted.Eagerly, _library.value)

    val sortOrder: StateFlow<SortOrder> =
        app.settings.sortOrder.stateIn(viewModelScope, SharingStarted.Eagerly, SortOrder.DATE)

    /** What the player and the trim screen show. */
    private val _recording = MutableStateFlow<RecordingEntry?>(null)
    val recording: StateFlow<RecordingEntry?> = _recording.asStateFlow()

    /** What is chosen on the trim screen; null elsewhere and until the recording is loaded. */
    private val _selection = MutableStateFlow(saved.get<LongArray>(SELECTION)?.let(TrimSelection::restore))
    val selection: StateFlow<TrimSelection?> = _selection.asStateFlow()

    /** Not only this ViewModel's: it goes on if the app is closed and opened again. */
    val runningTrim: StateFlow<RunningTrim?> get() = app.trimmer.running

    private val _trash = MutableStateFlow(TrashContent())
    val trash: StateFlow<TrashContent> = _trash.asStateFlow()

    private val _dialog = MutableStateFlow<Dialog?>(null)
    val dialog: StateFlow<Dialog?> = _dialog.asStateFlow()

    private val _message = MutableStateFlow<Message?>(null)
    val message: StateFlow<Message?> = _message.asStateFlow()

    /** The recording that was just made, already saved. */
    private val _naming = MutableStateFlow(saved.get<ArrayList<String>>(NAMING)?.let(::recordingRef))
    val naming: StateFlow<RecordingRef?> = _naming.asStateFlow()

    /** From the tap on Record until the service is at work. */
    private val starting = MutableStateFlow(false)

    /** From the tap on Stop until the recording is complete. */
    private val _stopping = MutableStateFlow(false)
    val stopping: StateFlow<Boolean> = _stopping.asStateFlow()

    /** While true, nothing can be played and no other recording started. */
    val recorderActive: StateFlow<Boolean> = combine(starting, RecorderStateHolder.busy) { a, b -> a || b }
        .stateIn(viewModelScope, SharingStarted.Eagerly, RecorderStateHolder.busy.value)

    /** Uris of what is being recorded; listed, but not to be touched. */
    private val _running = MutableStateFlow(emptySet<String>())
    val running: StateFlow<Set<String>> = _running.asStateFlow()

    private val _picked = MutableStateFlow(emptySet<String>())

    /** Uris of what is picked in the list; empty: not picking. */
    val picked: StateFlow<Set<String>> = _picked.asStateFlow()

    /** Changes of files at work. */
    private val changing = MutableStateFlow(0)
    val working: StateFlow<Boolean> = combine(changing, app.trimmer.running) { count, trim -> count > 0 || trim != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** The same, until the user has seen the result. */
    private val held = MutableStateFlow(0)

    /** While false, nothing that changes files may be offered, see [change]. */
    val mayChange: StateFlow<Boolean> = combine(held, app.trimmer.running) { count, trim -> count == 0 && trim == null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, app.trimmer.running.value == null)

    private val _shrinking = MutableStateFlow<Float?>(null)

    /** How far the small copies for sharing are, 0..1; null while none are made. */
    val shrinking: StateFlow<Float?> = _shrinking.asStateFlow()
    private var shrinkingJob: Job? = null

    /** Another one only in tests. */
    internal var encoder = M4aEncoder()

    /** Android passes on only so much at once. Another number only in tests. */
    internal var mostShared = 200

    private val _readyToShare = MutableStateFlow<Intent?>(null)

    /** To be opened as soon as the app is in front, see [shared] and [notShared]. */
    val readyToShare: StateFlow<Intent?> = _readyToShare.asStateFlow()

    /** The small copies in [readyToShare], if it is about any. */
    private var sharedCopies = emptyList<File>()

    private val _askForOldRecordings = MutableStateFlow(false)
    val askForOldRecordings: StateFlow<Boolean> = _askForOldRecordings.asStateFlow()

    private val notices = MutableStateFlow(emptyList<Notice>())

    /**
     * What to tell next. Only collected while visible, because the player updates its position
     * for as long as anyone looks at its state.
     */
    val notice: StateFlow<Notice?> = combine(
        RecorderStateHolder.state.map { (it as? RecorderState.Failed)?.reason }.distinctUntilChanged(),
        app.player.state.map { it.error }.distinctUntilChanged(),
        notices,
        app.stores.locationProblem,
        combine(app.recovery.rescued, app.unfinishedTrims.undone, ::Pair),
    ) { failed, unplayable, own, location, (rescued, undone) ->
        when {
            failed != null -> Notice.RecordingFailed(failed)
            unplayable != null && !isToldGone(unplayable) -> Notice.NotPlayable(unplayable.ref.name, unplayable.problem)
            own.isNotEmpty() -> own.first()
            location != null -> Notice.Location(location)
            rescued.isNotEmpty() -> Notice.Rescued(rescued.map { it.ref.name }, rescued.any { it.bySystem })
            undone.isNotEmpty() -> Notice.NotTrimmed(undone)
            else -> null
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), null)

    /** Uri of the recording that the user knows is gone. The list and the player both find out. */
    private var toldGone: Uri? = null

    private fun isToldGone(error: PlaybackError) =
        error.problem == PlaybackProblem.MISSING && error.ref.uri == toldGone

    private var loading: Job? = null
    private var turning = false
    private var wasActive = false

    init {
        // Posted, not immediate: the service sets both at once, and only together they make sense.
        viewModelScope.launch(Dispatchers.Main) {
            RecorderStateHolder.busy.collect {
                if (it) starting.value = false
                onRecorder()
            }
        }
        viewModelScope.launch(Dispatchers.Main) {
            RecorderStateHolder.state.distinctUntilChangedBy { it::class }.collect { onRecorder() }
        }
        viewModelScope.launch { app.recovery.rescued.drop(1).collect { if (it.isNotEmpty()) refresh() } }
        viewModelScope.launch { app.unfinishedTrims.settled.drop(1).collect { refresh() } }
        viewModelScope.launch {
            app.trimmer.running.map { it == null }.distinctUntilChanged().drop(1).collect { if (it) refresh() }
        }
        viewModelScope.launch {
            app.player.state.map { it.error }.distinctUntilChanged().collect {
                if (it != null && isToldGone(it)) app.player.acknowledgeError()
            }
        }
        viewModelScope.launch {
            // Not during a change: the record button must not come up too early, see [endingPick].
            combine(library, changing) { content, count -> content.takeIf { it.loaded && count == 0 } }.collect {
                if (it != null) _picked.update { old -> old intersect it.pickable() }
            }
        }
        viewModelScope.launch { checkForOldRecordings() }
        viewModelScope.launch { backups.result.collect { if (it != null) onBackup(it) } }
        viewModelScope.launch { backups.signIn.collect { if (it != null) onSignIn(it) } }
        backups.link.status.value?.let {
            // Otherwise nobody would notice that the daily backup no longer works. Offline passes by itself.
            val problem = it.error?.let(BackupProblem::InCloud) ?: it.storageError?.let(BackupProblem::Storage)
            val isTold = it.isSeen && it.error != CloudError.SIGNED_OUT || it.error == CloudError.OFFLINE
            if (it.isAutomatic && problem != null && !isTold) {
                report(Notice.BackupFailed(BackupTask.UPLOAD, problem))
                backups.link.update { status -> status.copy(isSeen = true) }
            }
        }
    }

    // Where the user is

    /** The app comes to the front, but not when the screen was only turned. */
    fun onStart() {
        if (turning) {
            turning = false
            return
        }
        // Files may have changed meanwhile.
        if (recorderActive.value) show(Screen.Recording) else refresh()
    }

    fun onStop(turning: Boolean) {
        this.turning = turning
    }

    fun back() {
        if (_picked.value.isNotEmpty()) return clearPicked()
        _state.value.back()?.let(::go)
    }

    fun open(folder: FolderPath) = show(Screen.Library(folder))
    fun openTrash() = show(Screen.Trash)
    fun openBackup() = show(Screen.Backup)
    fun openInfo() = show(Screen.Info)
    fun openRunning() = show(Screen.Recording)

    fun openRecording(entry: RecordingEntry) {
        _recording.value = entry
        show(Screen.Player(entry.ref))
        app.player.play(entry.ref)
    }

    /** Whether the search field has the keyboard, to give it back after turning, but not after a find. */
    var isTypingSearch = false
        private set

    fun onSearchFocus(hasFocus: Boolean) {
        // The screen that is given up for turning loses it, too.
        if (!turning) isTypingSearch = hasFocus
    }

    /** Begins a search or changes its text, which loads nothing anew. Null ends it. */
    fun search(query: String?) {
        val old = _state.value
        if (old.screen !is Screen.Library) return
        val new = old.search(query)
        if (old.query != null && query != null) {
            set(new)
        } else {
            go(new)
            isTypingSearch = query != null
        }
    }

    private fun show(screen: Screen) = go(_state.value.at(screen))

    /** From a recording to where it was opened, also if the player lies between. */
    private fun leaveRecording() =
        go(generateSequence(_state.value) { it.back() }.first { it.screen is Screen.Library })

    private fun go(state: AppState) {
        if (_state.value.screen is Screen.Trim && state.screen !is Screen.Trim) leaveTrim()
        isTypingSearch = false
        clearPicked()
        set(state)
        refresh()
    }

    private fun set(state: AppState) {
        _state.value = state
        saved[STATE] = state.save()
    }

    // Picking several recordings

    fun togglePick(ref: RecordingRef) {
        val uri = ref.uri.toString()
        if (uri in _running.value) return
        // The search field makes room and does not get the keyboard back.
        isTypingSearch = false
        _picked.update { if (uri in it) it - uri else it + uri }
    }

    fun pickAll() {
        _picked.value = library.value.pickable()
    }

    fun clearPicked() {
        _picked.value = emptySet()
    }

    private fun LibraryContent.pickable() = recordings.mapTo(mutableSetOf()) { it.ref.uri.toString() } - _running.value

    // What is shown there

    fun refresh() {
        loading?.cancel()
        loading = viewModelScope.launch {
            when (val screen = _state.value.screen) {
                is Screen.Library -> loadFolder(screen.folder, isSearch = _state.value.query != null)
                is Screen.Player -> loadRecording(screen.ref)
                is Screen.Trim -> loadRecording(screen.ref)
                Screen.Trash -> loadTrash()
                Screen.Backup -> Unit
                Screen.Info -> Unit
                Screen.Recording -> Unit
            }
        }
    }

    private suspend fun loadFolder(folder: FolderPath, isSearch: Boolean) {
        val before = _library.value
        val seenIn = before.location.takeIf { before.folder == folder }
        if (before.folder != folder || before.isSearch != isSearch) {
            _library.value = LibraryContent(folder, location = seenIn, isSearch = isSearch)
        }
        var location: String? = null
        try {
            val store = app.stores.current()
            location = store.location
            val folders = if (isSearch) emptyList() else store.listFolders(folder).sortedWith(Collator.getInstance())
            val recordings = if (isSearch) store.listRecordingsBelow(folder) else store.listRecordings(folder)
            _library.value =
                LibraryContent(folder, folders, recordings, loaded = true, location = location, isSearch = isSearch)
        } catch (e: StorageException) {
            if (e.error == StorageError.NOT_FOUND && !folder.isRoot) {
                // Otherwise it may well be there, only its location is not.
                if (seenIn == null || seenIn == location) _message.value = Message(R.string.folder_gone)
                show(Screen.Library(folder.parent))
            } else {
                _library.value = LibraryContent(folder, loaded = true, error = e.error, location = location, isSearch = isSearch)
            }
        }
    }

    private fun arranged(content: LibraryContent, order: SortOrder, query: String?): LibraryContent {
        val collator = Collator.getInstance()
        val comparator = order.comparator { a, b -> collator.compare(a, b) }
        return content.copy(
            recordings = content.recordings
                .filter { !content.isSearch || matches(it.ref.name, query.orEmpty()) }
                .map { Listed(it.ref.name, it.modified, it.durationMs) to it }
                .sortedWith(compareBy(comparator) { it.first })
                .map { it.second },
        )
    }

    fun sortBy(order: SortOrder) {
        changes.launch {
            try {
                app.settings.setSortOrder(order)
            } catch (e: IOException) {
                Log.w(TAG, "Order not saved", e)
                report(e.asNotice())
            }
        }
    }

    private fun Exception.asNotice() =
        Notice.StorageFailed(if (isStorageFull()) StorageError.STORAGE_FULL else StorageError.FAILED)

    private suspend fun loadRecording(ref: RecordingRef) {
        if (_recording.value?.ref != ref) _recording.value = null
        val entry = try {
            app.stores.current().listRecordings(ref.folder).firstOrNull { it.ref.uri == ref.uri }
        } catch (e: StorageException) {
            if (e.error != StorageError.NOT_FOUND) {
                report(Notice.StorageFailed(e.error))
                return
            }
            null
        }
        // Its file is just being exchanged; there is another refresh afterwards.
        if (app.trimmer.running.value.let { it?.mode == TrimMode.REPLACE && it.source.uri == ref.uri }) {
            if (entry != null && _recording.value == null) _recording.value = entry
            return
        }
        if (entry == null) {
            // Unless the player has just said so.
            val error = app.player.state.value.error
            val isTold = toldGone == ref.uri || error?.problem == PlaybackProblem.MISSING && error.ref.uri == ref.uri
            if (!isTold) {
                toldGone = ref.uri
                _message.value = Message(R.string.recording_gone)
            }
            leaveRecording()
        } else {
            toldGone = null
            _recording.value = entry
            if (_state.value.screen is Screen.Trim) checkSelection(entry)
        }
    }

    private suspend fun loadTrash() {
        _trash.value = try {
            TrashContent(app.recordings.listTrash().sortedByDescending { it.trashedAt }, loaded = true)
        } catch (e: StorageException) {
            TrashContent(loaded = true, error = e.error)
        }
    }

    /** Null as long as there is none; stops when cancelled. */
    suspend fun waveform(entry: RecordingEntry): FloatArray? {
        if (entry.durationMs == 0L) return null
        val key = WaveformKey(entry.ref.uri.toString(), entry.sizeBytes, entry.modified.toEpochMilli())
        return app.waveforms.get(key) { AutoCloseInputStream(app.stores.current().openRead(entry.ref)) }
    }

    // Recording

    fun missingToRecord(): List<String> = toAskBeforeRecording(Build.VERSION.SDK_INT, ::isGranted)

    /** After asking; without the notification it still records. */
    fun recordIfAllowed() {
        val missing = requiredToRecord(Build.VERSION.SDK_INT).filterNot(::isGranted)
        when {
            missing.isEmpty() -> record()
            RECORD_AUDIO in missing -> report(Notice.PermissionMissing(Access.MICROPHONE))
            else -> report(Notice.PermissionMissing(Access.STORAGE))
        }
    }

    fun record() {
        if (recorderActive.value) return
        _stopping.value = false
        starting.value = true
        show(Screen.Recording)
        RecorderService.start(app, _state.value.folder)
    }

    fun pause() = RecorderService.send(app, RecorderService.ACTION_PAUSE)
    fun resume() = RecorderService.send(app, RecorderService.ACTION_RESUME)

    fun stop() {
        if (!recorderActive.value) return
        _stopping.value = true
        RecorderService.send(app, RecorderService.ACTION_STOP)
    }

    private fun onRecorder() {
        val busy = RecorderStateHolder.busy.value
        val state = RecorderStateHolder.state.value
        if (state is RecorderState.Failed) starting.value = false
        _running.value = if (busy) app.activeRecordings.live().mapTo(mutableSetOf()) { it.uri } else emptySet()
        if (state is RecorderState.Finished) setNaming(state.ref)
        if (busy || starting.value) {
            wasActive = true
            refresh()
            return
        }
        _stopping.value = false
        // Stopped before there was any audio.
        if (state is RecorderState.Idle && wasActive) _message.value = Message(R.string.nothing_recorded)
        if (_state.value.screen != Screen.Recording) {
            refresh()
        } else {
            show(Screen.Library((state as? RecorderState.Finished)?.ref?.folder ?: _state.value.folder))
        }
        wasActive = false
    }

    private fun setNaming(ref: RecordingRef?) {
        _naming.value = ref
        saved[NAMING] = ref?.save()
    }

    /** [name] is null if it was skipped. Whatever happens here, the recording stays. */
    fun endNaming(name: String?) {
        val ref = _naming.value ?: return
        setNaming(null)
        RecorderStateHolder.state.value.let {
            if (it is RecorderState.Finished && it.ref == ref) RecorderStateHolder.acknowledge(it)
        }
        val wanted = name?.let { sanitizeName(it, isRecording = true) } ?: return
        change(keptName = ref.name, queued = true) { follow(ref, Screen.Player(app.recordings.rename(ref, wanted))) }
    }

    // Trimming

    fun openTrim(entry: RecordingEntry) {
        app.player.pause()
        setSelection(TrimSelection.wholeOf(entry))
        show(Screen.Trim(entry.ref))
    }

    /** [change] gets the selection as it is at that moment. */
    fun select(change: (TrimSelection) -> TrimRange) {
        val old = _selection.value ?: return
        if (app.trimmer.running.value != null) return
        val range = change(old)
        if (range == old.range) return
        app.player.endPreview()
        setSelection(old.copy(range = range))
    }

    private fun setSelection(selection: TrimSelection?) {
        _selection.value = selection
        saved[SELECTION] = selection?.save()
    }

    /** Another app may have changed the file, and the old times mean nothing in the new content. */
    private fun checkSelection(entry: RecordingEntry) {
        val old = _selection.value
        if (old?.fits(entry) == true) return
        if (old != null) {
            app.player.endPreview()
            // The question was about what was chosen before.
            if (_dialog.value is Dialog.SaveTrim) closeDialog()
            _message.value = Message(R.string.recording_changed)
        }
        if (canTrim(entry.durationMs)) setSelection(TrimSelection.wholeOf(entry)) else show(Screen.Player(entry.ref))
    }

    private fun leaveTrim() {
        setSelection(null)
        app.player.endPreview()
        if (_dialog.value is Dialog.SaveTrim) closeDialog()
    }

    /** It goes on wherever the user goes meanwhile. */
    fun trim(mode: TrimMode): Boolean {
        val selection = _selection.value?.takeIf { !it.isWhole } ?: return false
        val entry = _recording.value?.takeIf(selection::fits) ?: return false
        return change {
            app.player.endPreview()
            val trimmed = app.trimmer.trim(entry, selection.range, mode)
            // It may have the same uri as before.
            if (mode == TrimMode.REPLACE && _recording.value == entry) _recording.value = null
            _message.value = when (mode) {
                TrimMode.COPY -> Message(R.string.trimmed_copy_saved, trimmed.name)
                TrimMode.REPLACE -> Message(R.string.trimmed)
            }
            val screen = _state.value.screen
            val showsOld = mode == TrimMode.REPLACE && screen == Screen.Player(entry.ref)
            if (showsOld || screen == Screen.Trim(entry.ref)) show(Screen.Player(trimmed))
        }
    }

    // Changes. Names have been checked with sanitizeName.

    /**
     * One at a time: false if another one is still running, for example after a double tap. Only
     * called on the main thread, so the second call already sees the first.
     *
     * [queued]: must not be refused and waits in the repository instead.
     */
    private fun change(keptName: String? = null, queued: Boolean = false, action: suspend () -> Unit): Boolean {
        if (!queued && (changing.value > 0 || app.trimmer.running.value != null)) return false
        changing.update { it + 1 }
        held.update { it + 1 }
        // Undispatched, so that it reaches the finally blocks in any case.
        changes.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                try {
                    action()
                } catch (e: StorageException) {
                    Log.w(TAG, "Not changed", e)
                    if (e.error == StorageError.NOT_FOUND) toldGone = _state.value.screen.ref?.uri
                    report(Notice.StorageFailed(e.error, keptName))
                } finally {
                    changing.update { it - 1 }
                }
                refresh()
                // Another recording may now be where the finger still is.
                loading?.join()
                delay(DOUBLE_TAP_MS)
            } finally {
                held.update { it - 1 }
            }
        }
        return true
    }

    /** The user may have gone elsewhere while the file was changed. */
    private fun follow(from: RecordingRef, to: Screen) {
        if (isOpen(from)) show(to)
    }

    private fun isOpen(ref: RecordingRef) = (_state.value.screen as? Screen.Player)?.ref == ref

    // For folders, [location] is where the user saw them, see RecordingRepository.

    fun createFolder(parent: FolderPath, name: String, location: String? = null) =
        change { app.recordings.createFolder(parent, name, location) }

    fun renameFolder(folder: FolderPath, name: String, location: String? = null) = change {
        val renamed = unlessTrimBlocks(folder, location) { app.recordings.renameFolder(folder, name, location) }
            ?: return@change
        if (_state.value.screen == Screen.Library(folder)) show(Screen.Library(renamed))
    }

    fun deleteFolder(folder: FolderPath, location: String? = null) = change {
        val deleted = unlessTrimBlocks(folder, location) { app.recordings.deleteFolder(folder, location) }
            ?: return@change
        if (deleted) {
            _message.value = Message(R.string.folder_deleted, folder.name)
            if (_state.value.screen == Screen.Library(folder)) show(Screen.Library(folder.parent))
        } else {
            report(Notice.FolderNotEmpty)
        }
    }

    /** Null if a trim is in the way that cannot be finished; the user is told and can give it up. */
    private suspend fun <T : Any> unlessTrimBlocks(folder: FolderPath, location: String?, action: suspend () -> T): T? {
        suspend fun attempt(): T? = try {
            action()
        } catch (e: StorageException) {
            if (e.error != StorageError.TRIM_BLOCKS) throw e
            Log.w(TAG, "Folder not changed", e)
            null
        }
        attempt()?.let { return it }
        // It can do more than a change of the folder may wait for.
        app.recovery.run()
        attempt()?.let { return it }
        _dialog.value = Dialog.BlockedByTrim(location ?: app.stores.current().location, folder)
        return null
    }

    /** False if something else is still running. */
    fun giveUpTrim(question: Dialog.GiveUpTrim): Boolean {
        val leave = question.leave ?: return change {
            app.unfinishedTrims.giveUp(question.location, question.folder)
            _message.value = Message(R.string.trim_given_up)
        }
        if (!mayChange.value) return false
        chooseLocation(leave.tree, despiteTrim = true, givesUpIn = question.location)
        return true
    }

    fun rename(ref: RecordingRef, name: String) = change {
        follow(ref, Screen.Player(app.recordings.rename(ref, name)))
    }

    // [location] is where the recordings were seen, so that none is looked for in another one. Null if
    // that is not known: then it is the one in use when the change begins.

    /** What is in [target] already is left out. */
    fun move(
        refs: List<RecordingRef>, target: FolderPath, location: String? = library.value.location,
    ): Boolean = change {
        val elsewhere = refs.filter { it.folder != target }
        val batch = endingPick {
            inOneLocation(elsewhere, location) { ref, at ->
                app.recordings.move(ref, target, at).also { follow(ref, Screen.Player(it)) }
            }
        }
        if (batch.done.isNotEmpty()) {
            _message.value =
                if (elsewhere.size == 1) Message(R.string.moved_to, target.label())
                else Message(R.plurals.moved_many, target.label(), count = batch.done.size)
        }
        batch.failure?.let(::report)
    }

    fun moveToTrash(refs: List<RecordingRef>, location: String? = library.value.location): Boolean = change {
        val batch = endingPick {
            inOneLocation(refs, location) { ref, at -> ref to app.recordings.moveToTrash(ref, at) }
        }
        if (batch.done.isNotEmpty()) {
            val undo = batch.done.map { it.second }
            _message.value =
                if (refs.size == 1) Message(R.string.moved_to_trash, undo = undo, location = location)
                else Message(R.plurals.moved_many_to_trash, undo = undo, count = undo.size, location = location)
        }
        if (batch.done.any { isOpen(it.first) }) leaveRecording()
        batch.failure?.let(::report)
    }

    /** [undo]: offered only once, so it is not refused. */
    fun restore(refs: List<RecordingRef>, undo: Boolean = false, location: String? = null): Boolean =
        change(queued = undo) {
            clearPicked()
            val batch = inOneLocation(refs, location, app.recordings::restore)
            if (batch.done.isNotEmpty()) {
                _message.value =
                    if (refs.size == 1) Message(R.string.restored_to, batch.done.single().folder.label())
                    else Message(R.plurals.restored_many, count = batch.done.size)
            }
            batch.failure?.let(::report)
        }

    /** The storage location may change between two of them, also by itself, see StoreProvider. */
    private suspend fun <T> inOneLocation(
        refs: List<RecordingRef>, location: String?, action: suspend (RecordingRef, String) -> T,
    ): Batch<T> {
        val fixed = location ?: app.stores.current().location
        return inTurn(refs) { action(it, fixed) }
    }

    /**
     * The record button comes to where the finger still is; a double tap must not start a recording.
     * A failure is told only after this, too: a second tap beside the notice would close it unread.
     */
    private suspend fun <T> endingPick(action: suspend () -> T): T = coroutineScope {
        val doubleTap = launch { delay(DOUBLE_TAP_MS) }
        try {
            action()
        } finally {
            doubleTap.join()
            clearPicked()
        }
    }

    /** All that can be deleted; what is left is still listed. */
    fun deleteForever(refs: List<RecordingRef>) = change {
        var failure: StorageException? = null
        // There is nothing left to undo.
        _message.update { if (it != null && it.undo.any(refs::contains)) null else it }
        for (ref in refs) {
            try {
                app.recordings.delete(ref)
            } catch (e: StorageException) {
                if (e.error != StorageError.NOT_FOUND) failure = e
            }
        }
        failure?.let { throw it }
    }

    // Sharing

    fun openShare(entries: List<RecordingEntry>) =
        if (entries.size > mostShared) report(Notice.TooManyToShare(mostShared))
        else open(Dialog.Share(entries, library.value.location))

    /** All or none. Small copies are made first, which takes a while; nothing is changed by that. */
    fun share(entries: List<RecordingEntry>, size: ShareSize, location: String? = library.value.location) {
        // After a double tap, or while a cancelled one is still tidied up.
        if (_shrinking.value != null) return
        if (size == ShareSize.ORIGINAL) {
            closeDialog()
            sharedCopies = emptyList()
            _readyToShare.value = shareIntent(entries.map { it.ref.uri }, "audio/wav")
            return
        }
        _shrinking.value = 0f
        shrinkingJob = viewModelScope.launch {
            var batch = emptyList<File>()
            var intent: Intent? = null
            try {
                withContext(Dispatchers.IO) {
                    batch = app.sharedFiles.newBatch(entries.map { it.ref.name })
                    shrink(entries.zip(batch), location)
                }
                val uris = batch.map { FileProvider.getUriForFile(app, "${app.packageName}.files", it) }
                intent = shareIntent(uris, "audio/mp4")
                closeDialog()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Not shared", e)
                closeDialog()
                if (e is StorageException && e.error == StorageError.NOT_FOUND) toldGone = _state.value.screen.ref?.uri
                report(
                    when (e) {
                        is NotShrunkException -> Notice.NotShrunk(e.name)
                        is StorageException -> Notice.StorageFailed(e.error)
                        else -> e.asNotice()
                    },
                )
                refresh()
            } finally {
                withContext(NonCancellable) {
                    // Nested, because coming back from another dispatcher would end it here if cancelled.
                    if (intent == null) withContext(Dispatchers.IO) { app.sharedFiles.discard(batch) }
                }
                _shrinking.value = null
                if (intent != null) {
                    sharedCopies = batch
                    _readyToShare.value = intent
                }
            }
        }
    }

    /** One after the other. Throws [StorageException] or [NotShrunkException]. */
    private suspend fun shrink(copies: List<Pair<RecordingEntry, File>>, location: String?) {
        val fixed = location ?: app.stores.current().location
        val total = copies.sumOf { it.first.durationMs }.coerceAtLeast(1)
        var done = 0L
        for ((entry, file) in copies) {
            try {
                // Not under the lock of the repository: what is open stays readable, whatever happens to its name.
                val store = app.stores.current()
                if (store.location != fixed) throw StorageException(StorageError.LOCATION_GONE)
                store.openRead(entry.ref).use { from ->
                    val input = FileInputStream(from.fileDescriptor)
                    val info = parseWavHeader(input.readStart())
                        ?.within(from.statSize.takeIf { it >= 0 } ?: entry.sizeBytes)
                    if (info == null || !canEncode(info.format)) throw NotShrunkException(entry.ref.name)
                    encoder.encode(input, info, file) {
                        _shrinking.value = (done + it * entry.durationMs) / total
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw when {
                    e.isStorageFull() || e is StorageException && e.error == StorageError.STORAGE_FULL ->
                        StorageException(StorageError.STORAGE_FULL, e)
                    // Then that is the reason, whatever it looks like.
                    app.stores.current().location != fixed -> StorageException(StorageError.LOCATION_GONE, e)
                    e is StorageException || e is NotShrunkException -> e
                    else -> NotShrunkException(entry.ref.name, e)
                }
            }
            done += entry.durationMs
        }
    }

    private class NotShrunkException(val name: String, cause: Throwable? = null) : Exception(cause)

    /** Also closes the dialog if nothing is being shrunk yet. */
    fun cancelShrinking() {
        shrinkingJob?.cancel()
        closeDialog()
    }

    /** The menu of Android was opened. Not earlier: the record button would come up under the finger. */
    fun shared() {
        clearPicked()
        _readyToShare.value = null
    }

    /** The menu of Android could not be opened. What was picked stays, to try again with less. */
    fun notShared() {
        _readyToShare.value = null
        report(Notice.ShareMenuFailed)
        val copies = sharedCopies
        changes.launch(Dispatchers.IO) { app.sharedFiles.discard(copies) }
    }

    fun messageShown(message: Message) {
        _message.compareAndSet(message, null)
    }

    private fun FolderPath.label() = if (isRoot) app.getString(R.string.app_name) else name

    // Dialogs

    /** What was typed in the open dialog, in case something else is shown for a while. */
    var typedName: String? = null

    fun open(dialog: Dialog) {
        typedName = null
        _dialog.value = dialog
    }

    fun closeDialog() {
        typedName = null
        _dialog.value = null
    }

    /** Begins where they are; what was found in several folders, in the one that was searched. */
    fun chooseFolderFor(
        refs: List<RecordingRef>,
        folder: FolderPath = refs.map { it.folder }.distinct().singleOrNull() ?: _state.value.folder,
        location: String? = library.value.location,
    ) {
        val opened = Dialog.Move(refs, folder, location = location)
        _dialog.value = opened
        viewModelScope.launch {
            try {
                val folders = app.stores.current().listFolders(folder).sortedWith(Collator.getInstance())
                _dialog.compareAndSet(opened, opened.copy(folders = folders))
            } catch (e: StorageException) {
                if (_dialog.compareAndSet(opened, null)) report(Notice.StorageFailed(e.error))
            }
        }
    }

    // Storage location

    fun openLocation() {
        viewModelScope.launch {
            val dialog = try {
                val current = app.stores.current().location
                val chosen = app.stores.chosenLocation()
                val name = withContext(Dispatchers.IO) { locationName(chosen) }
                Dialog.Location(name, isDefault = chosen == app.stores.locationOf(null), isUnreachable = chosen != current)
            } catch (e: StorageException) {
                report(Notice.StorageFailed(e.error))
                return@launch
            }
            _dialog.compareAndSet(null, dialog)
        }
    }

    private fun locationName(location: String): String? {
        if (location.startsWith("/")) return File(location).run { "${parentFile?.name}/$name" }
        return try {
            val tree = Uri.parse(location)
            val id = DocumentsContract.getTreeDocumentId(tree)
            // Its ids are "volume:path"; those of others mean nothing.
            if (tree.authority == EXTERNAL_STORAGE) return id.substringAfter(':').ifEmpty { null }
            val columns = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            app.contentResolver
                .query(DocumentsContract.buildDocumentUriUsingTree(tree, id), columns, null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (e: Exception) {
            Log.w(TAG, "No name for the storage location", e)
            null
        }
    }

    /** False if a recording or a trim is in the way, which the user is told. */
    fun mayChooseLocation(): Boolean {
        when {
            recorderActive.value -> report(Notice.LocationLocked)
            app.trimmer.running.value != null -> report(Notice.LocationLockedByTrim)
            else -> return true
        }
        return false
    }

    /**
     * Null is the default folder. Asks first if a trimmed recording may exist only as a temporary
     * file in the present location and cannot be finished now, unless [despiteTrim].
     * The trims in [givesUpIn] are given up, but only once the new location is accepted.
     */
    fun chooseLocation(tree: Uri?, despiteTrim: Boolean = false, givesUpIn: String? = null) {
        if (!mayChooseLocation()) return
        // It may take a while.
        changing.update { it + 1 }
        held.update { it + 1 }
        changes.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (!despiteTrim) {
                    leftTrim(tree)?.let {
                        _dialog.value = Dialog.LeaveTrim(it, tree)
                        return@launch
                    }
                }
                // Something may have started meanwhile.
                if (!mayChooseLocation()) return@launch
                app.stores.choose(tree)
                show(Screen.Library(FolderPath.ROOT))
                if (givesUpIn != null) giveUpAllIn(givesUpIn)
            } catch (e: StorageException) {
                Log.w(TAG, "Location not changed", e)
                val refused = e.error == StorageError.NO_ACCESS
                report(if (refused) Notice.FolderRefused else Notice.StorageFailed(e.error))
            } finally {
                changing.update { it - 1 }
                held.update { it - 1 }
            }
        }
    }

    private suspend fun giveUpAllIn(location: String) = try {
        app.unfinishedTrims.giveUp(location, FolderPath.ROOT)
        app.stores.releaseUnneeded(location)
    } catch (e: StorageException) {
        Log.w(TAG, "Trim not given up, because it is just being finished", e)
    }

    /** The present location if a trim there is not finished and cannot be now. */
    private suspend fun leftTrim(tree: Uri?): String? {
        val present = app.stores.chosenLocation()
        suspend fun isPending() = present != app.stores.locationOf(tree) &&
            withContext(Dispatchers.IO) { app.unfinishedTrims.isPending(present) }
        if (!isPending()) return null
        app.recovery.run()
        return present.takeIf { isPending() }
    }

    // Backup

    val backups get() = app.backups

    private val _googleBackup = MutableStateFlow(GoogleBackup.isOn(application))
    val googleBackup: StateFlow<Boolean> = _googleBackup.asStateFlow()

    private val _askGoogle = MutableStateFlow<IntentSender?>(null)

    /** Google's question about access to Drive, to be shown once. */
    val askGoogle: StateFlow<IntentSender?> = _askGoogle.asStateFlow()

    fun googleAsked() {
        _askGoogle.value = null
    }

    fun setGoogleBackup(on: Boolean) {
        try {
            GoogleBackup.set(app, on)
        } catch (e: IOException) {
            Log.w(TAG, "Google backup not switched", e)
            report(e.asNotice())
        }
        _googleBackup.value = GoogleBackup.isOn(app)
    }

    /** [file] is the picker's answer. */
    fun backUpWith(task: BackupTask, file: Uri) {
        backups.start(task, file)
    }

    /** The page to open in the browser; null if there is none, because Google asks in the app. */
    fun connect(provider: CloudProvider): Uri? {
        if (provider != CloudProvider.GOOGLE_DRIVE) {
            return try {
                backups.link.signInPage(provider)
            } catch (e: Exception) {
                // The key store of some phones fails now and then.
                Log.w(TAG, "Signing in not started", e)
                report(Notice.NotConnected(null))
                null
            }
        }
        viewModelScope.launch {
            try {
                _askGoogle.value = backups.askGoogle()
            } catch (e: CloudException) {
                Log.w(TAG, "Google not asked", e)
                report(Notice.NotConnected(e.error))
            }
        }
        return null
    }

    private fun onSignIn(answer: Result<Boolean>) {
        backups.acknowledgeSignIn()
        answer.onFailure { report(Notice.NotConnected((it as? CloudException)?.error)) }
    }

    private fun onBackup(result: BackupResult) {
        backups.acknowledge(result)
        if (result.done > 0 && result.task in setOf(BackupTask.IMPORT, BackupTask.DOWNLOAD)) refresh()
        val problem = result.problem
        if (problem != null) return report(Notice.BackupFailed(result.task, problem))
        val isBackup = result.task == BackupTask.EXPORT || result.task == BackupTask.UPLOAD
        _message.value = when {
            result.failed > 0 -> Message(R.plurals.backup_incomplete, count = result.failed)
            result.done == 0 -> Message(if (isBackup) R.string.all_backed_up else R.string.nothing_to_restore)
            isBackup -> Message(R.plurals.backed_up_many, count = result.done)
            else -> Message(R.plurals.restored_many, count = result.done)
        }
    }

    // Access to what this installation did not create

    /** Older recordings exist only if their folder did before the first recording. */
    private suspend fun checkForOldRecordings() {
        try {
            if (Build.VERSION.SDK_INT < 30) return
            val installedAt = app.packageManager.getPackageInfo(app.packageName, 0).firstInstallTime
            if (!app.settings.firstCheckForOldRecordings(installedAt)) return
            val store = app.stores.current()
            val exists = withContext(Dispatchers.IO) { store is FileStore && File(store.location).isDirectory }
            _askForOldRecordings.value = exists && !hasStorageAccess()
        } catch (e: IOException) {
            Log.w(TAG, "Not checked for old recordings", e)
        }
    }

    fun oldRecordingsAsked() {
        _askForOldRecordings.value = false
    }

    fun onStorageAccessAnswered() {
        if (hasStorageAccess()) {
            refresh()
        } else {
            report(Notice.PermissionMissing(if (Build.VERSION.SDK_INT <= 29) Access.STORAGE else Access.OLD_RECORDINGS))
        }
    }

    fun hasStorageAccess() = storagePermissions(Build.VERSION.SDK_INT).all(::isGranted)

    private fun isGranted(permission: String) = checkSelfPermission(app, permission) == PERMISSION_GRANTED

    // Notices

    fun report(notice: Notice) {
        // Until Android 10 a missing permission is the reason, not the folder.
        val error = (notice as? Notice.StorageFailed)?.error ?: (notice as? Notice.SomeFailed)?.error
        val noAccess = error == StorageError.NO_ACCESS
        val actual = if (noAccess && Build.VERSION.SDK_INT <= 29 && !hasStorageAccess()) {
            Notice.PermissionMissing(Access.STORAGE)
        } else {
            notice
        }
        notices.update { if (actual in it) it else it + actual }
    }

    fun dismiss(notice: Notice) {
        when (notice) {
            is Notice.RecordingFailed -> RecorderStateHolder.acknowledge(RecorderState.Failed(notice.reason))
            is Notice.NotPlayable -> {
                if (notice.problem == PlaybackProblem.MISSING) toldGone = app.player.state.value.error?.ref?.uri
                app.player.acknowledgeError()
                if (notice.problem == PlaybackProblem.MISSING) refresh()
            }
            is Notice.Location -> {
                app.stores.acknowledgeLocationProblem()
                if (notice.problem == LocationProblem.ACCESS_LOST) viewModelScope.launch {
                    try {
                        app.stores.forgetLostLocation()
                    } catch (e: StorageException) {
                        Log.w(TAG, "It will be told once more", e)
                    }
                }
            }
            is Notice.Rescued -> app.recovery.acknowledgeRescued()
            is Notice.NotTrimmed -> app.unfinishedTrims.acknowledgeUndone()
            else -> notices.update { it - notice }
        }
    }

    private companion object {
        const val STATE = "state"

        const val NAMING = "naming"
        const val SELECTION = "selection"
        const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"
    }
}
