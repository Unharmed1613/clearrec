package eu.clearrec.app

import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.READ_EXTERNAL_STORAGE
import android.Manifest.permission.RECORD_AUDIO
import android.Manifest.permission.WRITE_EXTERNAL_STORAGE
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat.checkSelfPermission
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import eu.clearrec.app.record.RecorderService
import eu.clearrec.app.record.RecorderState
import eu.clearrec.app.record.RecorderStateHolder
import eu.clearrec.app.storage.FolderPath
import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.ui.theme.ClearRecTheme
import eu.clearrec.app.ui.theme.LocalClearColors
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            ClearRecTheme { RecorderTestScreen() }
        }
    }
}

/** Temporary, to try the recorder until there is a real screen. */
@Composable
private fun RecorderTestScreen() {
    val context = LocalContext.current
    val app = context.applicationContext as ClearRecApp
    val state by RecorderStateHolder.state.collectAsStateWithLifecycle()
    val rescued by app.recovery.rescued.collectAsStateWithLifecycle()
    // Starts in any case: without the notification it still records, without the microphone it says so.
    val askAndStart = rememberLauncherForActivityResult(RequestMultiplePermissions()) { RecorderService.start(context) }
    val permissions = buildList {
        add(RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) add(POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT <= 29) addAll(listOf(READ_EXTERNAL_STORAGE, WRITE_EXTERNAL_STORAGE))
    }.toTypedArray()

    Column(Modifier.fillMaxSize().background(LocalClearColors.current.page).safeDrawingPadding()) {
        Button({
            // Asking takes a moment even if all is granted.
            val granted = permissions.all { checkSelfPermission(context, it) == PERMISSION_GRANTED }
            if (granted) RecorderService.start(context) else askAndStart.launch(permissions)
        }) { Text(stringResource(R.string.action_record)) }
        if (state is RecorderState.Paused) {
            Button({ RecorderService.send(context, RecorderService.ACTION_RESUME) }) {
                Text(stringResource(R.string.action_resume))
            }
        } else {
            Button({ RecorderService.send(context, RecorderService.ACTION_PAUSE) }) {
                Text(stringResource(R.string.action_pause))
            }
        }
        Button({ RecorderService.send(context, RecorderService.ACTION_STOP) }) {
            Text(stringResource(R.string.action_stop))
        }
        Text(state.summary(), color = LocalClearColors.current.body)
        Text(rescued.joinToString { "Rescued: ${it.name}" }, color = LocalClearColors.current.body)
        PlayerTestControls(app, state)
    }
}

/** Temporary as well. */
@Composable
private fun PlayerTestControls(app: ClearRecApp, recorder: RecorderState) {
    val scope = rememberCoroutineScope()
    val player by app.player.state.collectAsStateWithLifecycle()
    var changes by remember { mutableIntStateOf(0) }
    val finished = recorder is RecorderState.Finished
    val recordings by produceState(emptyList<RecordingEntry>(), changes, finished) {
        value = runCatching { app.stores.current().listRecordings(FolderPath.ROOT) }.getOrDefault(emptyList())
    }
    fun change(action: suspend () -> Unit) {
        scope.launch {
            runCatching { action() }.onFailure { Log.w("TestScreen", it) }
            changes++
        }
    }

    Text(
        "Player ${player.ref?.name}, ${player.positionMs} of ${player.durationMs}, playing ${player.isPlaying}",
        color = LocalClearColors.current.body,
    )
    player.error?.let { Button(app.player::acknowledgeError) { Text("${it.problem}: ${it.ref.name}") } }
    Row {
        Button({ app.player.skip(-10_000) }) { Text("-10") }
        Button(app.player::toggle) { Text("Toggle") }
        Button({ app.player.skip(10_000) }) { Text("+10") }
        Button({ changes++ }) { Text("List") }
    }
    LazyColumn {
        items(recordings) {
            Text("${it.ref.name}, ${it.durationMs}", color = LocalClearColors.current.body)
            Row {
                Button({ app.player.play(it.ref) }) { Text("Play") }
                Button({ change { app.recordings.rename(it.ref, it.ref.name + "x") } }) { Text("Rename") }
                Button({ change { app.recordings.moveToTrash(it.ref) } }) { Text("Trash") }
            }
        }
    }
}

private fun RecorderState.summary(): String = when (this) {
    is RecorderState.Recording ->
        "Recording ${ref.name}, ${elapsedMs / 1000} s, level ${(level * 10).toInt()}, silenced $silenced"
    is RecorderState.Paused -> "Paused ${ref.name}, $elapsedMs ms"
    is RecorderState.Finished -> "Finished ${ref.name}"
    is RecorderState.Failed -> "Failed $reason"
    RecorderState.Idle -> "Idle"
}
