package eu.clearrec.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import eu.clearrec.app.AppViewModel
import eu.clearrec.app.DOUBLE_TAP_MS
import eu.clearrec.app.Dialog
import eu.clearrec.app.Notice
import eu.clearrec.app.NoticeAction
import eu.clearrec.app.R
import eu.clearrec.app.core.SortOrder
import eu.clearrec.app.core.sanitizeName
import eu.clearrec.app.edit.TrimMode
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.text
import eu.clearrec.app.ui.theme.LocalClearColors
import kotlinx.coroutines.delay

@Composable
fun AppDialog(dialog: Dialog, viewModel: AppViewModel, onChooseLocation: () -> Boolean) {
    val close = viewModel::closeDialog
    val mayChange by viewModel.mayChange.collectAsStateWithLifecycle()
    val mayConfirm = isPastDoubleTap(dialog)

    @Composable
    fun NameDialog(
        title: Int, initial: String, confirm: Int, isRecording: Boolean = false, onConfirm: (String) -> Boolean,
    ) = NameDialog(viewModel, title, initial, confirm, isRecording, mayChange, onConfirm)

    when (dialog) {
        is Dialog.NewFolder -> NameDialog(R.string.new_folder, "", R.string.create) {
            viewModel.createFolder(dialog.parent, it, dialog.location)
        }
        is Dialog.RenameFolder -> NameDialog(R.string.rename_folder, dialog.folder.name, R.string.rename) {
            viewModel.renameFolder(dialog.folder, it, dialog.location)
        }
        is Dialog.RenameRecording -> NameDialog(R.string.rename_recording, dialog.ref.name, R.string.rename, isRecording = true) {
            viewModel.rename(dialog.ref, it)
        }
        is Dialog.Move -> MoveDialog(dialog, viewModel, mayChange, close)
        is Dialog.DeleteForever -> ConfirmDialog(
            R.string.delete_forever_title, stringResource(R.string.delete_forever_text, dialog.ref.name),
            R.string.delete_forever, mayChange && mayConfirm, close,
        ) { viewModel.deleteForever(listOf(dialog.ref)) }
        is Dialog.SaveTrim -> SaveTrimDialog(mayChange, mayConfirm, close) { if (viewModel.trim(it)) close() }
        is Dialog.EmptyTrash -> ConfirmDialog(
            R.string.empty_trash_title,
            pluralStringResource(R.plurals.empty_trash_text, dialog.refs.size, dialog.refs.size),
            R.string.empty_trash, mayChange && mayConfirm, close,
        ) { viewModel.deleteForever(dialog.refs) }
        is Dialog.LeaveTrim -> ClearDialog(
            onDismissRequest = close,
            title = { Text(stringResource(R.string.trim_unfinished_title)) },
            text = {
                Scrolling {
                    Text(stringResource(R.string.leave_trim))
                    DialogButton(
                        R.string.give_up_trim,
                        { viewModel.open(Dialog.GiveUpTrim(dialog.location, FolderPath.ROOT, dialog)) },
                    )
                }
            },
            confirmButton = {
                DialogButton(
                    R.string.change_anyway,
                    { close(); viewModel.chooseLocation(dialog.tree, despiteTrim = true) },
                    mayConfirm,
                )
            },
            dismissButton = { DialogButton(R.string.cancel, close) },
        )
        is Dialog.BlockedByTrim -> ClearDialog(
            onDismissRequest = close,
            title = { Text(stringResource(R.string.trim_unfinished_title)) },
            text = { Scrolling { Text(stringResource(R.string.trim_blocks_folder)) } },
            confirmButton = {
                DialogButton(R.string.give_up_trim, { viewModel.open(Dialog.GiveUpTrim(dialog.location, dialog.folder)) })
            },
            dismissButton = { DialogButton(R.string.cancel, close) },
        )
        is Dialog.GiveUpTrim -> ClearDialog(
            onDismissRequest = close,
            title = { Text(stringResource(R.string.give_up_trim_title)) },
            text = { Scrolling { Text(stringResource(R.string.give_up_trim_text)) } },
            confirmButton = {
                DialogButton(R.string.give_up, { if (viewModel.giveUpTrim(dialog)) close() }, mayChange && mayConfirm)
            },
            dismissButton = { DialogButton(R.string.cancel, close) },
        )
        is Dialog.Location -> LocationDialog(dialog, viewModel, onChooseLocation, close)
        Dialog.Sort -> SortDialog(viewModel, close)
        is Dialog.Share -> ShareDialog(dialog, viewModel, mayChange)
    }
}

/**
 * False when [dialog] has just opened: the second tap of a double tap may land on a button of it
 * and must not confirm what cannot be undone.
 */
@Composable
private fun isPastDoubleTap(dialog: Dialog): Boolean {
    var isPast by remember(dialog) { mutableStateOf(false) }
    LaunchedEffect(dialog) {
        delay(DOUBLE_TAP_MS)
        isPast = true
    }
    return isPast
}

@Composable
private fun NameDialog(
    viewModel: AppViewModel, title: Int, initial: String, confirm: Int, isRecording: Boolean, enabled: Boolean,
    onConfirm: (String) -> Boolean,
) {
    val onDismiss = viewModel::closeDialog
    var name by remember {
        val typed = viewModel.typedName
        mutableStateOf(TextFieldValue(typed ?: initial, if (typed == null) TextRange(0, initial.length) else TextRange(typed.length)))
    }
    fun done() {
        val wanted = sanitizeName(name.text, isRecording) ?: return
        if (onConfirm(wanted)) onDismiss()
    }
    ClearDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { NameField(name, isRecording, { name = it; viewModel.typedName = it.text }, ::done) } },
        confirmButton = { DialogButton(confirm, ::done, enabled = enabled && isName(name.text, isRecording)) },
        dismissButton = { DialogButton(R.string.cancel, onDismiss) },
    )
}

/**
 * As wide as Material allows. The width Android gives a dialog by default is so narrow in landscape
 * that hardly a line of the text is left with a large font.
 */
@Composable
internal fun ClearDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    closesOnTapBeside: Boolean = true,
) = AlertDialog(
    onDismissRequest, confirmButton, Modifier.padding(horizontal = 32.dp), dismissButton,
    title = title, text = text,
    properties = DialogProperties(dismissOnClickOutside = closesOnTapBeside, usePlatformDefaultWidth = false),
)

/** If not everything fits, an arrow below shows that there is more. */
@Composable
internal fun Scrolling(content: @Composable ColumnScope.() -> Unit) = Column {
    val scroll = rememberScrollState()
    Column(
        Modifier.weight(1f, fill = false).verticalScroll(scroll),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
    if (scroll.canScrollForward || scroll.canScrollBackward) {
        // Keeps its place at the end, so that nothing jumps.
        Icon(
            painterResource(R.drawable.ic_more_below), null,
            Modifier.align(Alignment.CenterHorizontally).size(32.dp).alpha(if (scroll.canScrollForward) 1f else 0f),
            tint = LocalClearColors.current.mark,
        )
    }
}

@Composable
internal fun DialogButton(text: Int, onClick: () -> Unit, enabled: Boolean = true) =
    TextButton(onClick, Modifier.heightIn(min = 48.dp), enabled) { Text(stringResource(text)) }

@Composable
private fun ConfirmDialog(
    title: Int, text: String, confirm: Int, enabled: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit,
) = ClearDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(title)) },
    text = { Text(text, Modifier.verticalScroll(rememberScrollState())) },
    confirmButton = { DialogButton(confirm, { onDismiss(); onConfirm() }, enabled) },
    dismissButton = { DialogButton(R.string.cancel, onDismiss) },
)

/** Saving a copy comes first and stands out, because replacing cannot be undone. */
@Composable
private fun SaveTrimDialog(enabled: Boolean, mayReplace: Boolean, onDismiss: () -> Unit, onSave: (TrimMode) -> Unit) = ClearDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.trim_save_title)) },
    text = {
        val colors = LocalClearColors.current
        Scrolling {
            Text(stringResource(R.string.trim_copy_text), color = colors.body)
            MainButton(stringResource(R.string.trim_copy), { onSave(TrimMode.COPY) }, enabled = enabled)
            Text(stringResource(R.string.trim_replace_text), Modifier.padding(top = 16.dp), color = colors.body)
            DialogButton(R.string.trim_replace, { onSave(TrimMode.REPLACE) }, enabled && mayReplace)
        }
    },
    confirmButton = { DialogButton(R.string.cancel, onDismiss) },
)

@Composable
private fun MoveDialog(dialog: Dialog.Move, viewModel: AppViewModel, enabled: Boolean, onDismiss: () -> Unit) {
    val folder = dialog.folder
    ClearDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.move_to)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    (listOf(stringResource(R.string.app_name)) + folder.segments).joinToString(" › "),
                    color = LocalClearColors.current.heading,
                )
                if (!folder.isRoot) {
                    FolderRow(R.drawable.ic_back, stringResource(R.string.folder_up, folderLabel(folder.parent))) {
                        viewModel.chooseFolderFor(dialog.refs, folder.parent, dialog.location)
                    }
                }
                dialog.folders?.forEach { name ->
                    FolderRow(R.drawable.ic_folder, name) {
                        viewModel.chooseFolderFor(dialog.refs, folder + name, dialog.location)
                    }
                }
                if (dialog.folders?.isEmpty() == true) {
                    Text(stringResource(R.string.no_subfolders), Modifier.padding(vertical = 14.dp))
                }
            }
        },
        confirmButton = {
            DialogButton(
                R.string.move_here, { onDismiss(); viewModel.move(dialog.refs, folder, dialog.location) },
                enabled = enabled && dialog.refs.any { it.folder != folder },
            )
        },
        dismissButton = { DialogButton(R.string.cancel, onDismiss) },
    )
}

@Composable
private fun FolderRow(icon: Int, name: String, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 52.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
) {
    Icon(painterResource(icon), null, tint = LocalClearColors.current.mark)
    Text(name, color = LocalClearColors.current.heading)
}

@Composable
private fun LocationDialog(
    dialog: Dialog.Location,
    viewModel: AppViewModel,
    onChooseLocation: () -> Boolean,
    onDismiss: () -> Unit,
) = ClearDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.storage_location)) },
    text = {
        Scrolling {
            Text(
                when {
                    !dialog.isUnreachable ->
                        stringResource(R.string.storage_location_text, dialog.name ?: stringResource(R.string.chosen_folder))
                    dialog.name == null -> stringResource(R.string.location_unreachable)
                    else -> stringResource(R.string.storage_location_unreachable, dialog.name)
                },
            )
            if (!dialog.isDefault) {
                DialogButton(R.string.use_default_folder, { onDismiss(); viewModel.chooseLocation(null) })
            }
        }
    },
    confirmButton = { DialogButton(R.string.choose_folder, { if (onChooseLocation()) onDismiss() }) },
    dismissButton = { DialogButton(R.string.cancel, onDismiss) },
)

@Composable
private fun SortDialog(viewModel: AppViewModel, onDismiss: () -> Unit) {
    val chosen by viewModel.sortOrder.collectAsStateWithLifecycle()
    ClearDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sort_by)) },
        text = {
            val colors = LocalClearColors.current
            Scrolling {
                for (order in SortOrder.entries) {
                    val label = when (order) {
                        SortOrder.DATE -> R.string.sort_date
                        SortOrder.NAME -> R.string.sort_name
                        SortOrder.LENGTH -> R.string.sort_length
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .selectable(order == chosen, role = Role.RadioButton) { onDismiss(); viewModel.sortBy(order) }
                            .heightIn(min = 52.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(order == chosen, null, colors = RadioButtonDefaults.colors(colors.mark, colors.mark))
                        Text(stringResource(label), color = colors.heading)
                    }
                }
            }
        },
        confirmButton = { DialogButton(R.string.cancel, onDismiss) },
    )
}

/** It stays open if [onAction] is refused. */
@Composable
fun NoticeDialog(notice: Notice, recording: Boolean, onAction: (NoticeAction) -> Boolean, onDismiss: () -> Unit) {
    val message = notice.text()
    // The storage location stays as it is during a recording.
    val action = message.action.takeUnless { recording && it == NoticeAction.CHOOSE_FOLDER }
    ClearDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(message.title)) },
        text = {
            Scrolling {
                Text(
                    if (message.args.isEmpty()) stringResource(message.text)
                    else stringResource(message.text, *message.args.toTypedArray()),
                )
                message.reason?.let { Text(stringResource(it)) }
            }
        },
        confirmButton = {
            if (action == null) {
                DialogButton(R.string.ok, onDismiss)
            } else {
                val label = when (action) {
                    NoticeAction.CHOOSE_FOLDER -> R.string.choose_folder
                    NoticeAction.APP_SETTINGS -> R.string.app_settings
                }
                DialogButton(label, { if (onAction(action)) onDismiss() })
            }
        },
        dismissButton = if (action == null) null else ({ DialogButton(R.string.ok, onDismiss) }),
    )
}
