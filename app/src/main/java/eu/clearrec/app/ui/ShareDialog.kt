package eu.clearrec.app.ui

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import eu.clearrec.app.AppViewModel
import eu.clearrec.app.Dialog
import eu.clearrec.app.R
import eu.clearrec.app.share.ShareSize
import eu.clearrec.app.ui.theme.LocalClearColors

/** The original or a small copy? While the copy is made, it shows how far that is. */
@Composable
internal fun ShareDialog(dialog: Dialog.Share, viewModel: AppViewModel, enabled: Boolean) {
    val shrinking by viewModel.shrinking.collectAsStateWithLifecycle()
    val progress = shrinking
    ClearDialog(
        onDismissRequest = viewModel::cancelShrinking,
        title = { Text(stringResource(R.string.share)) },
        text = {
            val colors = LocalClearColors.current
            Scrolling {
                if (progress != null) {
                    // It may take minutes, and in the background Android would hold it up.
                    KeepScreenOn()
                    Text(stringResource(R.string.shrinking_percent, (progress * 100).toInt()), color = colors.heading)
                    LinearProgressIndicator(
                        { progress }, Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        color = colors.mark, trackColor = colors.tint,
                    )
                } else {
                    val size = Formatter.formatShortFileSize(LocalContext.current, dialog.entries.sumOf { it.sizeBytes })
                    Choice(R.string.share_original, size, enabled) {
                        viewModel.share(dialog.entries, ShareSize.ORIGINAL, dialog.location)
                    }
                    Choice(R.string.share_small, stringResource(R.string.share_small_text), enabled) {
                        viewModel.share(dialog.entries, ShareSize.SMALL, dialog.location)
                    }
                }
            }
        },
        confirmButton = { DialogButton(R.string.cancel, viewModel::cancelShrinking) },
        // A tap beside it must not end what may have taken minutes.
        closesOnTapBeside = progress == null,
    )
}

@Composable
private fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}

@Composable
private fun Choice(title: Int, details: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = LocalClearColors.current
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .heightIn(min = 60.dp)
            .padding(vertical = 8.dp),
        Arrangement.Center,
    ) {
        Text(stringResource(title), color = colors.heading, fontSize = 17.sp)
        Text(details, color = colors.body, fontSize = 15.sp)
    }
}
