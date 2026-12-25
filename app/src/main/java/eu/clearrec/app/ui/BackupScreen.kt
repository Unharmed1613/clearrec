package eu.clearrec.app.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import eu.clearrec.app.AppViewModel
import eu.clearrec.app.Notice
import eu.clearrec.app.R
import eu.clearrec.app.backup.BackupTask
import eu.clearrec.app.backup.RunningBackup
import eu.clearrec.app.backup.label
import eu.clearrec.app.cloud.CloudError
import eu.clearrec.app.cloud.CloudProvider
import eu.clearrec.app.cloud.CloudStatus
import eu.clearrec.app.text
import eu.clearrec.app.ui.theme.LocalClearColors
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Also in the name, so that a second backup on the same day does not get in the way of the first. */
private val FILE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd-HH-mm", Locale.ROOT)

/** Names of the services, the same in every language. */
private val CloudProvider.label: String
    get() = when (this) {
        CloudProvider.KOOFR -> "Koofr"
        CloudProvider.GOOGLE_DRIVE -> "Google Drive"
        CloudProvider.DROPBOX -> "Dropbox"
    }

@Composable
fun BackupScreen(viewModel: AppViewModel) {
    val running by viewModel.backups.running.collectAsStateWithLifecycle()
    val cloud by viewModel.backups.link.status.collectAsStateWithLifecycle()
    val googleBackup by viewModel.googleBackup.collectAsStateWithLifecycle()
    val isIdle = running == null

    val create = rememberLauncherForActivityResult(CreateDocument("application/zip")) {
        if (it != null) viewModel.backUpWith(BackupTask.EXPORT, it)
    }
    val choose = rememberLauncherForActivityResult(OpenDocument()) {
        if (it != null) viewModel.backUpWith(BackupTask.IMPORT, it)
    }
    fun pick(launch: () -> Unit) = try {
        launch()
    } catch (_: ActivityNotFoundException) {
        viewModel.report(Notice.NoFilePicker)
    }
    val connect = rememberConnect(viewModel)

    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.backup), viewModel::back)
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            running?.let { Progress(it, viewModel.backups::cancel) }
            Section(R.string.backup_file, R.string.backup_file_text) {
                MainButton(
                    stringResource(R.string.export), { pick { create.launch("clearrec-backup-${LocalDateTime.now().format(FILE_TIME)}.zip") } }, enabled = isIdle,
                )
                // Some file apps do not know the type of a ZIP file.
                TextAction(R.string.import_backup, isIdle) { pick { choose.launch(arrayOf("application/zip", "application/octet-stream")) } }
            }
            val connected = cloud
            if (connected != null) {
                Section(R.string.cloud, R.string.cloud_text) { Connected(viewModel, connected, isIdle, connect) }
            } else if (viewModel.backups.link.offered.isNotEmpty()) {
                Section(R.string.cloud, R.string.cloud_text) {
                    for (provider in viewModel.backups.link.offered) {
                        MainButton(stringResource(R.string.connect_to, provider.label), { connect(provider) }, enabled = isIdle)
                        if (provider == CloudProvider.KOOFR) {
                            Text(stringResource(R.string.koofr_access), color = LocalClearColors.current.body, fontSize = 14.sp)
                        }
                    }
                }
            }
            Section(R.string.google_backup, null) {
                SwitchRow(stringResource(R.string.google_backup_text), googleBackup, viewModel::setGoogleBackup)
            }
        }
    }
}

/** Opens the browser, or Google's dialog. */
@Composable
private fun rememberConnect(viewModel: AppViewModel): (CloudProvider) -> Unit {
    val context = LocalContext.current
    val google = rememberLauncherForActivityResult(StartIntentSenderForResult()) { viewModel.backups.onGoogleAnswer(it.data) }
    val question by viewModel.askGoogle.collectAsStateWithLifecycle()
    LaunchedEffect(question) {
        val dialog = question ?: return@LaunchedEffect
        viewModel.googleAsked()
        google.launch(IntentSenderRequest.Builder(dialog).build())
    }
    return { provider ->
        viewModel.connect(provider)?.let { page ->
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, page).addCategory(Intent.CATEGORY_BROWSABLE))
            } catch (_: ActivityNotFoundException) {
                viewModel.report(Notice.NoBrowser)
            }
        }
    }
}

@Composable
private fun Connected(viewModel: AppViewModel, status: CloudStatus, isIdle: Boolean, onConnect: (CloudProvider) -> Unit) {
    val colors = LocalClearColors.current
    val context = LocalContext.current
    val backups = viewModel.backups
    Column(Modifier.semantics(mergeDescendants = true) {}) {
        Text(stringResource(R.string.connected_to, status.provider.label), color = colors.heading, fontSize = 17.sp)
        if (status.account.isNotEmpty()) Text(status.account, color = colors.body, fontSize = 14.sp)
        val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME
        Text(
            if (status.lastBackup == 0L) stringResource(R.string.never_backed_up)
            else stringResource(R.string.last_backup, DateUtils.formatDateTime(context, status.lastBackup, flags)),
            color = colors.body, fontSize = 14.sp,
        )
    }
    (status.error?.text() ?: status.storageError?.text()?.text)?.let { Text(stringResource(it), color = colors.error, fontSize = 15.sp) }
    if (status.missing > 0) {
        Text(pluralStringResource(R.plurals.backup_incomplete, status.missing, status.missing), color = colors.error, fontSize = 15.sp)
    }
    if (status.error == CloudError.SIGNED_OUT) {
        MainButton(stringResource(R.string.sign_in_again), { onConnect(status.provider) }, enabled = isIdle)
    } else {
        MainButton(stringResource(R.string.back_up_now), { backups.start(BackupTask.UPLOAD) }, enabled = isIdle)
        TextAction(R.string.restore_from_cloud, isIdle) { backups.start(BackupTask.DOWNLOAD) }
    }
    SwitchRow(stringResource(R.string.automatic_backup), status.isAutomatic) { on -> backups.update { it.copy(isAutomatic = on) } }
    if (status.isAutomatic) {
        SwitchRow(stringResource(R.string.wifi_only), status.wifiOnly) { on -> backups.update { it.copy(wifiOnly = on) } }
    }
    TextAction(R.string.disconnect, true, backups::disconnect)
}

@Composable
private fun Progress(running: RunningBackup, onCancel: () -> Unit) {
    val colors = LocalClearColors.current
    Card {
        val progress = running.progress
        Text(stringResource(running.task.label), color = colors.heading, fontSize = 17.sp)
        if (progress == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = colors.mark, trackColor = colors.tint)
        } else {
            LinearProgressIndicator({ progress }, Modifier.fillMaxWidth(), color = colors.mark, trackColor = colors.tint)
            Text(stringResource(R.string.progress_percent, (progress * 100).toInt()), color = colors.body, fontSize = 14.sp)
        }
        TextAction(R.string.cancel, true, onCancel)
    }
}

@Composable
private fun Section(title: Int, text: Int?, content: @Composable ColumnScope.() -> Unit) = Card {
    val colors = LocalClearColors.current
    Text(stringResource(title), Modifier.semantics { heading() }, color = colors.heading, fontSize = 18.sp)
    if (text != null) Text(stringResource(text), color = colors.body, fontSize = 15.sp)
    content()
}

@Composable
private fun Card(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LocalClearColors.current.raised).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
    content = content,
)

@Composable
private fun TextAction(text: Int, enabled: Boolean, onClick: () -> Unit) =
    TextButton(onClick, Modifier.heightIn(min = 48.dp), enabled, contentPadding = PaddingValues(0.dp)) {
        Text(stringResource(text), fontSize = 16.sp)
    }

@Composable
private fun SwitchRow(text: String, isOn: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(isOn, role = Role.Switch, onValueChange = onChange).heightIn(min = 52.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(16.dp),
) {
    val colors = LocalClearColors.current
    Text(text, Modifier.weight(1f), color = colors.body, fontSize = 15.sp)
    Switch(
        isOn, null,
        colors = SwitchDefaults.colors(
            checkedThumbColor = colors.onAction, checkedTrackColor = colors.action,
            uncheckedThumbColor = colors.mark, uncheckedTrackColor = colors.soft, uncheckedBorderColor = colors.mark,
        ),
    )
}
