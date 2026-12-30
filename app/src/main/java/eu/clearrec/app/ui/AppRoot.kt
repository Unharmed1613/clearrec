package eu.clearrec.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed
import eu.clearrec.app.AppViewModel
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.Notice
import eu.clearrec.app.NoticeAction
import eu.clearrec.app.R
import eu.clearrec.app.Screen
import eu.clearrec.app.info.InfoScreen
import eu.clearrec.app.info.ThisApp
import eu.clearrec.app.storagePermissions
import eu.clearrec.app.ui.theme.LocalClearColors
import kotlinx.coroutines.delay
import java.io.File

private const val TAG = "AppRoot"

/** What takes longer than this gets a sign that something is happening. */
private const val PATIENCE_MS = 500L

/** All screens, with what may appear on top of any of them, and the questions to the system. */
@Composable
fun AppRoot(viewModel: AppViewModel) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsStateWithLifecycle()

    val askToRecord = rememberLauncherForActivityResult(RequestMultiplePermissions()) {
        // Empty if the question was not even shown, for example after a double tap.
        if (it.isNotEmpty()) viewModel.recordIfAllowed()
    }
    val askForStorage = rememberLauncherForActivityResult(RequestMultiplePermissions()) {
        if (it.isNotEmpty()) viewModel.onStorageAccessAnswered()
    }
    val pickFolder = rememberLauncherForActivityResult(OpenDocumentTree()) {
        if (it != null) viewModel.chooseLocation(it)
    }
    val chooseLocation = {
        viewModel.mayChooseLocation().also { possible ->
            if (possible) {
                try {
                    pickFolder.launch(defaultFolder(context))
                } catch (_: ActivityNotFoundException) {
                    viewModel.report(Notice.NoFolderPicker)
                }
            }
        }
    }
    val allowStorage = { askForStorage.launch(storagePermissions(Build.VERSION.SDK_INT).toTypedArray()) }
    val ways = WaysOut(allowStorage, chooseLocation)

    val askForOldRecordings by viewModel.askForOldRecordings.collectAsStateWithLifecycle()
    LaunchedEffect(askForOldRecordings) {
        if (askForOldRecordings) {
            viewModel.oldRecordingsAsked()
            allowStorage()
        }
    }

    val readyToShare by viewModel.readyToShare.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(readyToShare, lifecycle) {
        val intent = readyToShare ?: return@LaunchedEffect
        // Shrinking may have ended in the background, where nothing can be opened.
        lifecycle.withResumed {
            try {
                context.startActivity(Intent.createChooser(intent, null))
                viewModel.shared()
            } catch (e: RuntimeException) {
                // For example if there is more in it than Android can pass on.
                Log.w(TAG, "Menu for sharing not opened", e)
                viewModel.notShared()
            }
        }
    }

    val picked by viewModel.picked.collectAsStateWithLifecycle()
    BackHandler(enabled = picked.isNotEmpty() || state.back() != null, onBack = viewModel::back)

    Box(Modifier.fillMaxSize().background(LocalClearColors.current.page).safeDrawingPadding()) {
        val screen = state.screen
        // Keeps how far a list was scrolled while something else is shown.
        val screens = rememberSaveableStateHolder()
        val searching = state.query != null
        // The next search begins at the top.
        LaunchedEffect(searching) { if (!searching) screens.removeState(SEARCH_KEY) }
        screens.SaveableStateProvider(if (screen is Screen.Library && searching) SEARCH_KEY else screen.key()) {
            when (screen) {
                is Screen.Library -> LibraryScreen(
                    viewModel, screen.folder, state.query,
                    onRecord = {
                        // Asking takes a moment even if all is granted, and a quick Stop would be lost.
                        val missing = viewModel.missingToRecord()
                        if (missing.isEmpty()) viewModel.record() else askToRecord.launch(missing.toTypedArray())
                    },
                    ways = ways,
                )
                Screen.Recording -> RecordingScreen(viewModel)
                is Screen.Player -> PlayerScreen(viewModel, screen.ref)
                is Screen.Trim -> TrimScreen(viewModel, screen.ref)
                Screen.Trash -> TrashScreen(viewModel, ways)
                Screen.Backup -> BackupScreen(viewModel)
                Screen.Info -> InfoScreen(ThisApp, viewModel::back)
            }
        }
        Working(viewModel, Modifier.align(Alignment.TopCenter))
        val configuration = LocalConfiguration.current
        val isPortrait = configuration.screenHeightDp >= configuration.screenWidthDp
        val hasButton = screen is Screen.Library || screen is Screen.Trim
        Messages(
            viewModel,
            if (screen is Screen.Player) {
                // Over the waveform, because everything else there is a button.
                Modifier.align(Alignment.TopStart).padding(top = 56.dp).fillMaxWidth(if (isPortrait) 1f else 0.55f)
            } else {
                Modifier.align(Alignment.BottomCenter).padding(bottom = if (hasButton && isPortrait) RECORD_AREA else 0.dp)
            },
        )
    }

    OnTop(viewModel, chooseLocation)
}

/** One at a time. */
@Composable
private fun OnTop(viewModel: AppViewModel, onChooseLocation: () -> Boolean) {
    val context = LocalContext.current
    val naming by viewModel.naming.collectAsStateWithLifecycle()
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    val dialog by viewModel.dialog.collectAsStateWithLifecycle()
    val active by viewModel.recorderActive.collectAsStateWithLifecycle()
    val recording = naming
    val told = notice
    if (recording != null) {
        NameSheet(recording, viewModel::endNaming)
    } else if (told != null) {
        NoticeDialog(
            told, active,
            onAction = {
                when (it) {
                    NoticeAction.CHOOSE_FOLDER -> onChooseLocation()
                    NoticeAction.APP_SETTINGS -> openAppSettings(context)
                }
            },
            onDismiss = { viewModel.dismiss(told) },
        )
    } else {
        dialog?.let { AppDialog(it, viewModel, onChooseLocation) }
    }
}

/** Of its own, so that the folder is still scrolled as before when the search ends. */
private const val SEARCH_KEY = "search"

private fun Screen.key(): String = when (this) {
    is Screen.Library -> "library/$folder"
    Screen.Recording -> "recording"
    is Screen.Player -> "player"
    is Screen.Trim -> "trim"
    Screen.Trash -> "trash"
    Screen.Backup -> "backup"
    Screen.Info -> "info"
}

/** Where recordings of an earlier installation are. Other pickers ignore it. */
private fun defaultFolder(context: Context): Uri {
    val folder = File((context.applicationContext as ClearRecApp).stores.locationOf(null))
    return DocumentsContract.buildDocumentUri(
        "com.android.externalstorage.documents", "primary:${folder.parentFile?.name}/${folder.name}",
    )
}

/** False if the device has no such screen. */
private fun openAppSettings(context: Context): Boolean = try {
    context.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
    )
    true
} catch (e: ActivityNotFoundException) {
    Log.w(TAG, "No settings for the app", e)
    false
}

@Composable
private fun Working(viewModel: AppViewModel, modifier: Modifier) {
    val working by viewModel.working.collectAsStateWithLifecycle()
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(working) {
        if (working) delay(PATIENCE_MS)
        shown = working
    }
    if (shown) {
        val label = stringResource(R.string.working)
        val colors = LocalClearColors.current
        val trim by viewModel.runningTrim.collectAsStateWithLifecycle()
        val bar = modifier.fillMaxWidth().semantics { contentDescription = label }
        val saving = trim
        if (saving == null) {
            LinearProgressIndicator(bar, color = colors.mark, trackColor = colors.soft)
        } else {
            LinearProgressIndicator({ saving.progress }, bar, color = colors.mark, trackColor = colors.soft)
        }
    }
}

@Composable
private fun Messages(viewModel: AppViewModel, modifier: Modifier) {
    val colors = LocalClearColors.current
    val resources = LocalResources.current
    val message by viewModel.message.collectAsStateWithLifecycle()
    val host = remember { SnackbarHostState() }
    LaunchedEffect(message) {
        val now = message ?: return@LaunchedEffect
        val count = now.count
        val text = when {
            count != null -> resources.getQuantityString(now.text, count, count, now.arg)
            now.arg != null -> resources.getString(now.text, now.arg)
            else -> resources.getString(now.text)
        }
        val undo = now.undo
        val result = host.showSnackbar(
            text, if (undo.isEmpty()) null else resources.getString(R.string.undo),
            duration = if (undo.isEmpty()) SnackbarDuration.Short else SnackbarDuration.Long,
        )
        viewModel.messageShown(now)
        if (undo.isNotEmpty() && result == SnackbarResult.ActionPerformed) {
            viewModel.restore(undo, undo = true, now.location)
        }
    }
    SnackbarHost(host, modifier) {
        Snackbar(it, containerColor = colors.action, contentColor = colors.onAction, actionColor = colors.onAction)
    }
}
