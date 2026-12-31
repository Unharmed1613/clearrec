package eu.clearrec.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import eu.clearrec.app.AppViewModel
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.Dialog
import eu.clearrec.app.LibraryContent
import eu.clearrec.app.NoticeAction
import eu.clearrec.app.R
import eu.clearrec.app.record.RecorderState
import eu.clearrec.app.record.RecorderStateHolder
import eu.clearrec.app.record.soundProblem
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.storage.StorageError
import eu.clearrec.app.text
import eu.clearrec.app.ui.theme.LocalClearColors
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map

/** Room at the bottom in portrait, for the record button or what can be done with the picked recordings. */
val RECORD_AREA = 116.dp

/** [query] is null if there is no search in [folder]. */
@Composable
fun LibraryScreen(viewModel: AppViewModel, folder: FolderPath, query: String?, onRecord: () -> Unit, ways: WaysOut) {
    val current by viewModel.library.collectAsStateWithLifecycle()
    val isSearch = query != null
    // For a moment it may still be the folder before, or what was found in it.
    val content = current.takeIf { it.folder == folder && it.isSearch == isSearch }
        ?: LibraryContent(folder, isSearch = isSearch)
    val active by viewModel.recorderActive.collectAsStateWithLifecycle()
    val picked by viewModel.picked.collectAsStateWithLifecycle()

    val list = @Composable { modifier: Modifier ->
        Column(modifier) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (picked.isNotEmpty()) {
                    PickBar(picked.size, viewModel::pickAll, viewModel::clearPicked, Modifier.weight(1f))
                } else {
                    if (query != null) {
                        SearchBar(
                            folder, query, viewModel::search,
                            viewModel.isTypingSearch, viewModel::onSearchFocus, Modifier.weight(1f),
                        )
                    } else {
                        Path(folder, viewModel::open, Modifier.weight(1f))
                        IconAction(R.drawable.ic_search, stringResource(R.string.search), { viewModel.search("") })
                    }
                    Menu(viewModel, folder, content.location, active, isSearch)
                }
            }
            Content(viewModel, content, picked, ways, Modifier.weight(1f).fillMaxWidth())
        }
    }
    val actions = @Composable { modifier: Modifier, isColumn: Boolean ->
        Box(modifier, contentAlignment = Alignment.Center) {
            if (picked.isNotEmpty()) {
                PickActions(viewModel, content.recordings.filter { it.ref.uri.toString() in picked }, isColumn)
            } else if (active) {
                RunningRecording(viewModel)
            } else {
                RoundButton(stringResource(R.string.action_record), onRecord, 84.dp) {
                    Icon(painterResource(R.drawable.ic_mic), null, Modifier.size(40.dp), LocalClearColors.current.onAction)
                }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth > maxHeight) {
            Row {
                list(Modifier.weight(1f).fillMaxHeight())
                actions(Modifier.widthIn(min = 132.dp, max = 320.dp).fillMaxHeight().padding(horizontal = 16.dp), true)
            }
        } else {
            Column {
                list(Modifier.weight(1f).fillMaxWidth())
                actions(
                    Modifier.fillMaxWidth().heightIn(min = RECORD_AREA).padding(horizontal = 16.dp, vertical = 12.dp), false,
                )
            }
        }
    }
}

/** From the storage location down to [folder]; every part but the last leads there. */
@Composable
private fun Path(folder: FolderPath, onOpen: (FolderPath) -> Unit, modifier: Modifier) {
    val colors = LocalClearColors.current
    val scroll = rememberScrollState()
    LaunchedEffect(folder, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(modifier.horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
        for (depth in 0..folder.segments.size) {
            val part = FolderPath(folder.segments.take(depth))
            if (depth > 0) Icon(painterResource(R.drawable.ic_chevron), null, tint = colors.body)
            val last = part == folder
            Box(
                Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .then(
                        if (last) Modifier.semantics { heading() }
                        else Modifier.clickable(role = Role.Button) { onOpen(part) },
                    )
                    .heightIn(min = 48.dp)
                    .widthIn(min = 48.dp)
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(folderLabel(part), color = if (last) colors.heading else colors.mark, fontSize = 20.sp, maxLines = 1)
            }
        }
    }
}

@Composable
private fun Menu(viewModel: AppViewModel, folder: FolderPath, location: String?, recording: Boolean, isSearch: Boolean) {
    var open by remember { mutableStateOf(false) }
    val mayChange by viewModel.mayChange.collectAsStateWithLifecycle()
    // Without the location, the folder of the same name in another one could be changed.
    val mayChangeFolders = mayChange && location != null

    @Composable
    fun Item(text: Int, enabled: Boolean = true, hint: Int? = null, onClick: () -> Unit) = DropdownMenuItem(
        text = {
            Column {
                Text(stringResource(text))
                if (hint != null) Text(stringResource(hint), fontSize = 13.sp)
            }
        },
        enabled = enabled,
        onClick = { open = false; onClick() },
    )
    Box {
        IconAction(R.drawable.ic_more, stringResource(R.string.menu), { open = true })
        DropdownMenu(
            open, onDismissRequest = { open = false },
            // In the dark there is no shadow, and the rows behind it have almost the same color.
            border = BorderStroke(1.dp, LocalClearColors.current.line),
        ) {
            // A search lists no folders.
            if (!isSearch) {
                Item(R.string.new_folder, mayChangeFolders) { viewModel.open(Dialog.NewFolder(folder, location)) }
            }
            if (!isSearch && !folder.isRoot) {
                Item(R.string.rename_folder, mayChangeFolders) { viewModel.open(Dialog.RenameFolder(folder, location)) }
                Item(R.string.delete_folder, mayChangeFolders) { viewModel.deleteFolder(folder, location) }
            }
            Item(R.string.sort_by) { viewModel.open(Dialog.Sort) }
            Item(
                R.string.storage_location, enabled = !recording,
                hint = R.string.not_while_recording.takeIf { recording }, onClick = viewModel::openLocation,
            )
            Item(R.string.backup, onClick = viewModel::openBackup)
            Item(R.string.trash, onClick = viewModel::openTrash)
            Item(R.string.info_page_title, onClick = viewModel::openInfo)
        }
    }
}

@Composable
private fun Content(
    viewModel: AppViewModel, content: LibraryContent, picked: Set<String>, ways: WaysOut, modifier: Modifier,
) {
    val isPicking = picked.isNotEmpty()
    val app = LocalContext.current.applicationContext as ClearRecApp
    val running by viewModel.running.collectAsStateWithLifecycle()
    val playing by remember {
        app.player.state.map { state -> state.ref?.uri?.takeIf { state.isPlaying } }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(null)
    val scroll = rememberLazyListState()
    // A new order is read from the top. The first value is the one already shown.
    LaunchedEffect(scroll) {
        // Not the ViewModel's sortOrder: that begins with a default, and the saved order would count as new.
        app.settings.sortOrder.distinctUntilChanged().drop(1).collect { scroll.requestScrollToItem(0) }
    }
    if (content.isSearch) {
        LaunchedEffect(scroll) {
            viewModel.state.map { it.query }.distinctUntilChanged().drop(1).collect { scroll.requestScrollToItem(0) }
        }
    }
    when {
        !content.loaded && content.isSearch -> Hint(null, stringResource(R.string.searching), modifier)
        !content.loaded -> Box(modifier)
        content.error != null -> ListError(viewModel, content.error, ways, modifier)
        content.isSearch && content.recordings.isEmpty() -> Hint(null, stringResource(R.string.nothing_found), modifier)
        content.folders.isEmpty() && content.recordings.isEmpty() ->
            if (content.folder.isRoot) {
                Hint(stringResource(R.string.empty_title), stringResource(R.string.empty_text), modifier)
            } else {
                Hint(null, stringResource(R.string.empty_folder), modifier)
            }
        // Without keys, so that a list at its top stays there when something new comes.
        else -> LazyColumn(
            modifier,
            scroll,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(content.folders) { name ->
                ListRow(
                    R.drawable.ic_folder, name, null, iconLabel = stringResource(R.string.folder),
                    onClick = { viewModel.open(content.folder + name) }.takeUnless { isPicking },
                )
            }
            items(content.recordings) { entry ->
                val uri = entry.ref.uri
                val place = entry.ref.folder.segments.drop(content.folder.segments.size).joinToString("/").ifEmpty { null }
                if (uri.toString() in running) {
                    ListRow(
                        R.drawable.ic_mic, entry.ref.name, stringResource(R.string.being_recorded), place = place,
                        onClick = null,
                    )
                } else {
                    val isPlaying = uri == playing
                    val isPicked = uri.toString() in picked
                    ListRow(
                        when {
                            isPicked -> R.drawable.ic_check
                            isPlaying -> R.drawable.ic_playing
                            else -> R.drawable.ic_play
                        },
                        entry.ref.name, details(entry), place,
                        note = if (isPlaying) stringResource(R.string.playing) else null,
                        spokenDetails = details(entry, spoken = true),
                        isPicked = if (isPicking) isPicked else null,
                        onPick = { viewModel.togglePick(entry.ref) },
                        onClick = { viewModel.openRecording(entry) },
                    )
                }
            }
        }
    }
}

/** When and how long; without a length if that is not known. */
@Composable
fun details(entry: RecordingEntry, spoken: Boolean = false): String {
    val date = formatDate(LocalContext.current, entry.modified)
    if (entry.durationMs == 0L) return date
    return if (spoken) "$date, ${spokenDuration(entry.durationMs)}" else "$date · ${formatDuration(entry.durationMs)}"
}

/**
 * [place] is the folder it is in, if that is not the open one. A long press picks it with [onPick];
 * then [isPicked] is not null for any row that can be picked, and a tap does the same.
 */
@Composable
private fun ListRow(
    @DrawableRes icon: Int,
    name: String,
    details: String?,
    place: String? = null,
    note: String? = null,
    spokenDetails: String? = null,
    iconLabel: String? = null,
    isPicked: Boolean? = null,
    onPick: (() -> Unit)? = null,
    onClick: (() -> Unit)?,
) {
    val colors = LocalClearColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (isPicked == true) colors.tint else if (onClick != null) colors.card else colors.page)
            .then(
                if (onClick != null) {
                    Modifier.combinedClickable(
                        role = Role.Button,
                        onLongClickLabel = stringResource(R.string.pick),
                        onLongClick = onPick.takeIf { isPicked == null },
                        onClick = if (isPicked != null && onPick != null) onPick else onClick,
                    )
                } else {
                    Modifier.semantics(mergeDescendants = true) {}
                },
            )
            .then(if (isPicked != null) Modifier.semantics { selected = isPicked } else Modifier)
            .heightIn(min = 64.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(painterResource(icon), iconLabel, tint = if (isPicked == true) colors.heading else colors.body)
        Column(Modifier.weight(1f)) {
            Text(shownName(name), color = colors.heading, fontSize = 17.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (details != null) {
                Text(
                    details,
                    if (spokenDetails == null) Modifier else Modifier.semantics { contentDescription = spokenDetails },
                    color = colors.body, fontSize = 14.sp,
                )
            }
            if (place != null) Text(place, color = colors.body, fontSize = 14.sp)
            if (note != null) Text(note, color = colors.mark, fontSize = 14.sp)
        }
    }
}

@Composable
fun Hint(title: String?, text: String, modifier: Modifier, action: @Composable () -> Unit = {}) {
    val colors = LocalClearColors.current
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 32.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (title != null) Text(title, color = colors.heading, fontSize = 22.sp, textAlign = TextAlign.Center)
            Text(text, color = colors.body, fontSize = 17.sp, textAlign = TextAlign.Center)
            action()
        }
    }
}

@Composable
fun MainButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) = Button(
    onClick, modifier.heightIn(min = 48.dp), enabled,
    colors = ButtonDefaults.buttonColors(LocalClearColors.current.action, LocalClearColors.current.onAction),
) { Text(text, fontSize = 16.sp, textAlign = TextAlign.Center) }

/** In place of a list that could not be read, with what helps. */
@Composable
fun ListError(viewModel: AppViewModel, error: StorageError, ways: WaysOut, modifier: Modifier) {
    if (error == StorageError.NO_ACCESS && !viewModel.hasStorageAccess()) {
        Hint(null, stringResource(R.string.list_no_storage), modifier) {
            MainButton(stringResource(R.string.allow_access), ways.allowAccess)
        }
        return
    }
    val recording by viewModel.recorderActive.collectAsStateWithLifecycle()
    val message = error.text()
    Hint(null, stringResource(message.text), modifier) {
        if (message.action == NoticeAction.CHOOSE_FOLDER) {
            MainButton(stringResource(R.string.choose_folder), { ways.chooseFolder() }, enabled = !recording)
            TextButton(viewModel::refresh, Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.try_again), fontSize = 16.sp)
            }
        } else {
            MainButton(stringResource(R.string.try_again), viewModel::refresh)
        }
    }
}

/** Questions to the system. [chooseFolder] is false if that is not possible now. */
class WaysOut(val allowAccess: () -> Unit, val chooseFolder: () -> Boolean)

/** Takes the place of the record button and leads back to the recording. */
@Composable
private fun RunningRecording(viewModel: AppViewModel) {
    val colors = LocalClearColors.current
    val state by RecorderStateHolder.state.collectAsStateWithLifecycle()
    val stopping by viewModel.stopping.collectAsStateWithLifecycle()
    val open = stringResource(R.string.open_recording)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(32.dp))
            .background(colors.action)
            .clickable(onClickLabel = open, role = Role.Button, onClick = viewModel::openRunning)
            .heightIn(min = 64.dp)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val icon = if (state is RecorderState.Paused) R.drawable.ic_pause else R.drawable.ic_mic
        Icon(painterResource(icon), null, tint = colors.onAction)
        Column(Modifier.weight(1f)) {
            val problem = state.soundProblem()?.takeUnless { stopping }
            Text(problem?.let { stringResource(it.short) } ?: recorderLabel(state, stopping), color = colors.onAction, fontSize = 17.sp)
            state.elapsedMs()?.let { Text(formatDuration(it), color = colors.onAction, fontSize = 15.sp) }
        }
        Icon(painterResource(R.drawable.ic_chevron), null, tint = colors.onAction)
    }
}
