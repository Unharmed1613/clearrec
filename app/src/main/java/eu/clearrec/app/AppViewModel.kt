package eu.clearrec.app

import android.Manifest.permission.RECORD_AUDIO
import android.app.Application
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.provider.DocumentsContract
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat.checkSelfPermission
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import eu.clearrec.app.core.sanitizeName
import eu.clearrec.app.play.PlaybackProblem
import eu.clearrec.app.record.RecorderService
import eu.clearrec.app.record.RecorderState
import eu.clearrec.app.record.RecorderStateHolder
import eu.clearrec.app.storage.FileStore
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.storage.StorageException
import eu.clearrec.app.storage.TrashEntry
import eu.clearrec.app.waveform.WaveformKey
import java.io.File
import java.io.IOException
import java.text.Collator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

/** Newest recording first. [error]: it could not be listed. */
data class LibraryContent(
    val folder: FolderPath,
    val folders: List<String> = emptyList(),
    val recordings: List<RecordingEntry> = emptyList(),
    val loaded: Boolean = false,
    val error: StorageError? = null,
)

data class TrashContent(
    val entries: List<TrashEntry> = emptyList(),
    val loaded: Boolean = false,
    val error: StorageError? = null,
)

sealed interface Dialog {
    data class NewFolder(val parent: FolderPath) : Dialog
    data class RenameFolder(val folder: FolderPath) : Dialog
    data class RenameRecording(val ref: RecordingRef) : Dialog

    /** [folder] is the one looked into; [folders] is null while loading. */
    data class Move(val ref: RecordingRef, val folder: FolderPath, val folders: List<String>? = null) : Dialog
    data class DeleteForever(val ref: RecordingRef) : Dialog
    data class EmptyTrash(val refs: List<RecordingRef>) : Dialog

    /** [name] is null if the provider does not tell. */
    data class Location(val name: String?, val isDefault: Boolean) : Dialog
}

/** Shown for a moment. [undo] is a recording in the trash that can be restored. */
class Message(@param:StringRes val text: Int, val arg: String? = null, val undo: RecordingRef? = null)

class AppViewModel(application: Application, private val saved: SavedStateHandle) : AndroidViewModel(application) {
    private val app = application as ClearRecApp

    /** For what must be carried through even if the app is closed at that moment. */
    private val changes = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(AppState.restore(saved.get<ArrayList<String>>(STATE)))
    val state: StateFlow<AppState> = _state.asStateFlow()

    private val _library = MutableStateFlow(LibraryContent(_state.value.folder))
    val library: StateFlow<LibraryContent> = _library.asStateFlow()

    /** What the player screen shows. */
    private val _recording = MutableStateFlow<RecordingEntry?>(null)
    val recording: StateFlow<RecordingEntry?> = _recording.asStateFlow()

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

    /** Changes of files at work. */
    private val changing = MutableStateFlow(0)
    val working: StateFlow<Boolean> = changing.map { it > 0 }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** The same, until the user has seen the result. */
    private val held = MutableStateFlow(0)

    /** While false, nothing that changes files may be offered, see [change]. */
    val mayChange: StateFlow<Boolean> = held.map { it == 0 }.stateIn(viewModelScope, SharingStarted.Eagerly, true)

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
        app.recovery.rescued,
    ) { failed, unplayable, own, location, rescued ->
        when {
            failed != null -> Notice.RecordingFailed(failed)
            unplayable != null -> Notice.NotPlayable(unplayable.ref.name, unplayable.problem)
            own.isNotEmpty() -> own.first()
            location != null -> Notice.Location(location)
            rescued.isNotEmpty() -> Notice.Rescued(rescued.map { it.name })
            else -> null
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), null)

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
        viewModelScope.launch { checkForOldRecordings() }
    }

    // Where the user is

    /** The app comes to the front, but not when the screen was only turned. */
    fun onStart() {
        if (turning) return
        // Files may have changed meanwhile.
        if (recorderActive.value) show(Screen.Recording) else refresh()
    }

    fun onStop(turning: Boolean) {
        this.turning = turning
    }

    fun back() {
        _state.value.back()?.let(::go)
    }

    fun open(folder: FolderPath) = show(Screen.Library(folder))
    fun openTrash() = show(Screen.Trash)
    fun openRunning() = show(Screen.Recording)

    fun openRecording(entry: RecordingEntry) {
        _recording.value = entry
        show(Screen.Player(entry.ref))
        app.player.play(entry.ref)
    }

    private fun show(screen: Screen) = go(_state.value.at(screen))

    private fun go(state: AppState) {
        _state.value = state
        saved[STATE] = state.save()
        refresh()
    }

    // What is shown there

    fun refresh() {
        loading?.cancel()
        loading = viewModelScope.launch {
            when (val screen = _state.value.screen) {
                is Screen.Library -> loadFolder(screen.folder)
                is Screen.Player -> loadRecording(screen.ref)
                Screen.Trash -> loadTrash()
                Screen.Recording -> Unit
            }
        }
    }

    private suspend fun loadFolder(folder: FolderPath) {
        if (_library.value.folder != folder) _library.value = LibraryContent(folder)
        try {
            val store = app.stores.current()
            val folders = store.listFolders(folder).sortedWith(Collator.getInstance())
            val recordings = store.listRecordings(folder)
                .sortedWith(compareByDescending<RecordingEntry> { it.modified }.thenByDescending { it.ref.name })
            _library.value = LibraryContent(folder, folders, recordings, loaded = true)
        } catch (e: StorageException) {
            if (e.error == StorageError.NOT_FOUND && !folder.isRoot) {
                _message.value = Message(R.string.folder_gone)
                show(Screen.Library(folder.parent))
            } else {
                _library.value = LibraryContent(folder, loaded = true, error = e.error)
            }
        }
    }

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
        if (entry == null) {
            _message.value = Message(R.string.recording_gone)
            show(Screen.Library(ref.folder))
        } else {
            _recording.value = entry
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
        val wanted = name?.let(::sanitizeName) ?: return
        change(keptName = ref.name, queued = true) { follow(ref, Screen.Player(app.recordings.rename(ref, wanted))) }
    }

    // Changes. Names have been checked with sanitizeName.

    /**
     * One at a time: false if another one is still running, for example after a double tap. Only
     * called on the main thread, so the second call already sees the first.
     *
     * [queued]: must not be refused and waits in the repository instead.
     */
    private fun change(keptName: String? = null, queued: Boolean = false, action: suspend () -> Unit): Boolean {
        if (!queued && changing.value > 0) return false
        changing.update { it + 1 }
        held.update { it + 1 }
        // Undispatched, so that it reaches the finally blocks in any case.
        changes.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                try {
                    action()
                } catch (e: StorageException) {
                    Log.w(TAG, "Not changed", e)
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
        if ((_state.value.screen as? Screen.Player)?.ref == from) show(to)
    }

    fun createFolder(parent: FolderPath, name: String) = change { app.recordings.createFolder(parent, name) }

    fun renameFolder(folder: FolderPath, name: String) = change {
        val renamed = app.recordings.renameFolder(folder, name)
        if (_state.value.screen == Screen.Library(folder)) show(Screen.Library(renamed))
    }

    fun deleteFolder(folder: FolderPath) = change {
        if (app.recordings.deleteFolder(folder)) {
            _message.value = Message(R.string.folder_deleted, folder.name)
            if (_state.value.screen == Screen.Library(folder)) show(Screen.Library(folder.parent))
        } else {
            report(Notice.FolderNotEmpty)
        }
    }

    fun rename(ref: RecordingRef, name: String) = change {
        follow(ref, Screen.Player(app.recordings.rename(ref, name)))
    }

    fun move(ref: RecordingRef, target: FolderPath) = change {
        val moved = app.recordings.move(ref, target)
        _message.value = Message(R.string.moved_to, target.label())
        follow(ref, Screen.Player(moved))
    }

    fun moveToTrash(ref: RecordingRef) = change {
        val trashed = coroutineScope {
            // The record button comes to where Delete was; a double tap must not start a recording.
            launch { delay(DOUBLE_TAP_MS) }
            app.recordings.moveToTrash(ref)
        }
        _message.value = Message(R.string.moved_to_trash, undo = trashed)
        follow(ref, Screen.Library(ref.folder))
    }

    /** [undo]: offered only once, so it is not refused. */
    fun restore(ref: RecordingRef, undo: Boolean = false) = change(queued = undo) {
        val restored = app.recordings.restore(ref)
        _message.value = Message(R.string.restored_to, restored.folder.label())
    }

    /** All that can be deleted; what is left is still listed. */
    fun deleteForever(refs: List<RecordingRef>) = change {
        var failure: StorageException? = null
        // There is nothing left to undo.
        _message.update { if (it?.undo in refs) null else it }
        for (ref in refs) {
            try {
                app.recordings.delete(ref)
            } catch (e: StorageException) {
                if (e.error != StorageError.NOT_FOUND) failure = e
            }
        }
        failure?.let { throw it }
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

    fun chooseFolderFor(ref: RecordingRef, folder: FolderPath = ref.folder) {
        val opened = Dialog.Move(ref, folder)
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
            val store = try {
                app.stores.current()
            } catch (e: StorageException) {
                report(Notice.StorageFailed(e.error))
                return@launch
            }
            val location = Dialog.Location(withContext(Dispatchers.IO) { locationName(store.location) }, store is FileStore)
            _dialog.compareAndSet(null, location)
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

    /** False if a recording is in the way, which the user is told. */
    fun mayChooseLocation(): Boolean {
        if (!recorderActive.value) return true
        report(Notice.LocationLocked)
        return false
    }

    /** Null is the default folder. */
    fun chooseLocation(tree: Uri?) {
        if (!mayChooseLocation()) return
        changes.launch {
            try {
                app.stores.choose(tree)
                show(Screen.Library(FolderPath.ROOT))
            } catch (e: StorageException) {
                Log.w(TAG, "Location not changed", e)
                val refused = e.error == StorageError.NO_ACCESS
                report(if (refused) Notice.FolderRefused else Notice.StorageFailed(e.error))
            }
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
        val noAccess = notice is Notice.StorageFailed && notice.error == StorageError.NO_ACCESS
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
                app.player.acknowledgeError()
                if (notice.problem == PlaybackProblem.MISSING) refresh()
            }
            is Notice.Location -> app.stores.acknowledgeLocationProblem()
            is Notice.Rescued -> app.recovery.acknowledgeRescued()
            else -> notices.update { it - notice }
        }
    }

    private companion object {
        const val STATE = "state"

        /** A little longer than what Android takes for a double tap. */
        const val DOUBLE_TAP_MS = 400L
        const val NAMING = "naming"
        const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"
    }
}
