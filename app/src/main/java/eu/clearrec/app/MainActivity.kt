package eu.clearrec.app

import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.READ_EXTERNAL_STORAGE
import android.Manifest.permission.RECORD_AUDIO
import android.Manifest.permission.WRITE_EXTERNAL_STORAGE
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat.checkSelfPermission
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import eu.clearrec.app.record.RecorderService
import eu.clearrec.app.record.RecorderState
import eu.clearrec.app.record.RecorderStateHolder
import eu.clearrec.app.ui.theme.ClearRecTheme
import eu.clearrec.app.ui.theme.LocalClearColors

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
