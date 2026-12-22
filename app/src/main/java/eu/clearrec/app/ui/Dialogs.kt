package eu.clearrec.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import eu.clearrec.app.AppViewModel
import eu.clearrec.app.Dialog
import eu.clearrec.app.Notice
import eu.clearrec.app.NoticeAction
import eu.clearrec.app.R
import eu.clearrec.app.core.sanitizeName
import eu.clearrec.app.text
import eu.clearrec.app.ui.theme.LocalClearColors

@Composable
fun AppDialog(dialog: Dialog, viewModel: AppViewModel, onChooseLocation: () -> Unit) {
    val close = viewModel::closeDialog
    when (dialog) {
        is Dialog.NewFolder -> NameDialog(R.string.new_folder, "", R.string.create, close) {
            viewModel.createFolder(dialog.parent, it)
        }
        is Dialog.RenameFolder -> NameDialog(R.string.rename_folder, dialog.folder.name, R.string.rename, close) {
            viewModel.renameFolder(dialog.folder, it)
        }
        is Dialog.RenameRecording -> NameDialog(R.string.rename_recording, dialog.ref.name, R.string.rename, close) {
            viewModel.rename(dialog.ref, it)
        }
        is Dialog.Move -> MoveDialog(dialog, viewModel, close)
        is Dialog.DeleteForever -> ConfirmDialog(
            R.string.delete_forever_title, stringResource(R.string.delete_forever_text, dialog.ref.name),
            R.string.delete_forever, close,
        ) { viewModel.deleteForever(listOf(dialog.ref)) }
        is Dialog.EmptyTrash -> ConfirmDialog(
            R.string.empty_trash_title,
            pluralStringResource(R.plurals.empty_trash_text, dialog.refs.size, dialog.refs.size),
            R.string.empty_trash, close,
        ) { viewModel.deleteForever(dialog.refs) }
        is Dialog.Location -> LocationDialog(dialog, viewModel, onChooseLocation, close)
    }
}

@Composable
private fun NameDialog(title: Int, initial: String, confirm: Int, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by rememberName(initial)
    fun done() {
        sanitizeName(name.text)?.let(onConfirm)
        onDismiss()
    }
    ClearDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { NameField(name, { name = it }, ::done) } },
        confirmButton = { DialogButton(confirm, ::done, enabled = isName(name.text)) },
        dismissButton = { DialogButton(R.string.cancel, onDismiss) },
    )
}

/**
 * As wide as Material allows. The width Android gives a dialog by default is so narrow in landscape
 * that hardly a line of the text is left with a large font.
 */
@Composable
private fun ClearDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
) = AlertDialog(
    onDismissRequest, confirmButton, Modifier.padding(horizontal = 32.dp), dismissButton,
    title = title, text = text, properties = DialogProperties(usePlatformDefaultWidth = false),
)

@Composable
private fun DialogButton(text: Int, onClick: () -> Unit, enabled: Boolean = true) =
    TextButton(onClick, Modifier.heightIn(min = 48.dp), enabled) { Text(stringResource(text)) }

@Composable
private fun ConfirmDialog(title: Int, text: String, confirm: Int, onDismiss: () -> Unit, onConfirm: () -> Unit) = ClearDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(title)) },
    text = { Text(text, Modifier.verticalScroll(rememberScrollState())) },
    confirmButton = { DialogButton(confirm, { onDismiss(); onConfirm() }) },
    dismissButton = { DialogButton(R.string.cancel, onDismiss) },
)

@Composable
private fun MoveDialog(dialog: Dialog.Move, viewModel: AppViewModel, onDismiss: () -> Unit) {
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
                        viewModel.chooseFolderFor(dialog.ref, folder.parent)
                    }
                }
                dialog.folders?.forEach { name ->
                    FolderRow(R.drawable.ic_folder, name) { viewModel.chooseFolderFor(dialog.ref, folder + name) }
                }
                if (dialog.folders?.isEmpty() == true) {
                    Text(stringResource(R.string.no_subfolders), Modifier.padding(vertical = 14.dp))
                }
            }
        },
        confirmButton = {
            DialogButton(
                R.string.move_here, { onDismiss(); viewModel.move(dialog.ref, folder) },
                enabled = folder != dialog.ref.folder,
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
    onChooseLocation: () -> Unit,
    onDismiss: () -> Unit,
) = ClearDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.storage_location)) },
    text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(stringResource(R.string.storage_location_text, dialog.name ?: stringResource(R.string.chosen_folder)))
            if (!dialog.isDefault) {
                DialogButton(R.string.use_default_folder, { onDismiss(); viewModel.chooseLocation(null) })
            }
        }
    },
    confirmButton = { DialogButton(R.string.choose_folder, { onDismiss(); onChooseLocation() }) },
    dismissButton = { DialogButton(R.string.cancel, onDismiss) },
)

@Composable
fun NoticeDialog(notice: Notice, onAction: (NoticeAction) -> Unit, onDismiss: () -> Unit) {
    val message = notice.text()
    val action = message.action
    ClearDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(message.title)) },
        text = {
            val text = message.arg?.let { stringResource(message.text, it) } ?: stringResource(message.text)
            Text(text, Modifier.verticalScroll(rememberScrollState()))
        },
        confirmButton = {
            if (action == null) {
                DialogButton(R.string.ok, onDismiss)
            } else {
                val label = when (action) {
                    NoticeAction.CHOOSE_FOLDER -> R.string.choose_folder
                    NoticeAction.APP_SETTINGS -> R.string.app_settings
                }
                DialogButton(label, { onDismiss(); onAction(action) })
            }
        },
        dismissButton = if (action == null) null else ({ DialogButton(R.string.ok, onDismiss) }),
    )
}
