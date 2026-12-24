package eu.clearrec.app.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import eu.clearrec.app.AppViewModel
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.Dialog
import eu.clearrec.app.R
import eu.clearrec.app.core.canTrim
import eu.clearrec.app.edit.TrimMode
import eu.clearrec.app.storage.RecordingEntry
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.ui.theme.LocalClearColors

private const val SKIP_MS = 10_000L

@Composable
fun PlayerScreen(viewModel: AppViewModel, ref: RecordingRef) {
    val current by viewModel.recording.collectAsStateWithLifecycle()
    val entry = current?.takeIf { it.ref == ref }
    Column(Modifier.fillMaxSize()) {
        TopBar(ref.name, viewModel::back)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            if (maxWidth > maxHeight) {
                Row {
                    Playback(viewModel, ref, entry, Modifier.weight(1.3f).fillMaxHeight(), low = true)
                    Actions(viewModel, ref, entry, Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()))
                }
            } else {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Playback(viewModel, ref, entry, Modifier.fillMaxWidth(), low = false)
                    Actions(viewModel, ref, entry, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

/** If the screen is [low], the waveform gets what the times and buttons leave, so that nothing is cut off. */
@Composable
private fun Playback(
    viewModel: AppViewModel, ref: RecordingRef, entry: RecordingEntry?, modifier: Modifier, low: Boolean,
) {
    val colors = LocalClearColors.current
    val player = (LocalContext.current.applicationContext as ClearRecApp).player
    val playerState by player.state.collectAsStateWithLifecycle()
    val recording by viewModel.recorderActive.collectAsStateWithLifecycle()
    val trim by viewModel.runningTrim.collectAsStateWithLifecycle()
    val replaced = trim?.let { it.mode == TrimMode.REPLACE && it.source.uri == ref.uri } == true
    val mayPlay = !recording && !replaced
    val loaded = playerState.takeIf { it.ref?.uri == ref.uri && !it.isPreview }
    // The player knows it even for files that clearrec cannot read itself.
    val duration = loaded?.durationMs?.takeIf { it > 0 } ?: entry?.durationMs ?: 0
    val known = loaded != null || duration > 0
    var scrubbed by remember(ref) { mutableStateOf<Float?>(null) }
    val position = scrubbed?.let { (it * duration).toLong() } ?: loaded?.positionMs ?: 0

    Column(
        modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            if (low) Modifier.weight(1f) else Modifier,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (low && recording) {
                NoPlayback()
            } else if (entry != null) {
                Text(formatDate(LocalContext.current, entry.modified), color = colors.body, fontSize = 15.sp)
            }
            Column(
                Modifier
                    .then(if (low) Modifier.weight(1f, fill = false) else Modifier)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.raised)
                    .padding(horizontal = 16.dp, vertical = if (low) 8.dp else 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val spokenPosition = if (known) spokenDuration(position) else ""
                Waveform(
                    peaks = waveform(viewModel, entry),
                    progress = if (duration > 0) position.toFloat() / duration else 0f,
                    enabled = duration > 0 && mayPlay,
                    label = stringResource(R.string.position),
                    state = if (duration > 0) {
                        stringResource(R.string.position_of, spokenPosition, spokenDuration(duration))
                    } else {
                        spokenPosition
                    },
                    onScrub = { scrubbed = it },
                    onSeek = {
                        val target = (it * duration).toLong()
                        if (loaded != null) player.seekTo(target) else player.play(ref, target)
                    },
                    modifier = Modifier.then(if (low) Modifier.weight(1f, fill = false) else Modifier).fillMaxWidth().height(112.dp),
                )
                // Said by the waveform already.
                Row(Modifier.fillMaxWidth().clearAndSetSemantics { }, horizontalArrangement = Arrangement.SpaceBetween) {
                    // Without a length and not loaded, a time would mean nothing.
                    Text(if (known) formatDuration(position) else "", color = colors.heading, fontSize = 16.sp)
                    if (duration > 0) Text(formatDuration(duration), color = colors.body, fontSize = 16.sp)
                }
            }
        }
        Row(
            Modifier.padding(vertical = if (low) 0.dp else 8.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val canSkip = loaded != null && mayPlay
            SkipButton(R.string.skip_back_short, R.string.skip_back, canSkip) { player.skip(-SKIP_MS) }
            val plays = loaded?.isPlaying == true
            RoundButton(
                stringResource(if (plays) R.string.action_pause else R.string.play),
                { if (loaded != null) player.toggle() else player.play(ref) },
                84.dp, enabled = mayPlay,
            ) {
                val icon = if (plays) R.drawable.ic_pause else R.drawable.ic_play
                Icon(painterResource(icon), null, Modifier.size(44.dp), colors.onAction)
            }
            SkipButton(R.string.skip_forward_short, R.string.skip_forward, canSkip) { player.skip(SKIP_MS) }
        }
        if (!low && recording) NoPlayback()
    }
}

@Composable
internal fun NoPlayback() = Text(
    stringResource(R.string.no_playback_while_recording),
    color = LocalClearColors.current.body, fontSize = 15.sp, textAlign = TextAlign.Center,
)

/** Computed only while this is on the screen. */
@Composable
internal fun waveform(viewModel: AppViewModel, entry: RecordingEntry?): FloatArray? {
    var peaks by remember(entry) { mutableStateOf<FloatArray?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(entry, lifecycle) {
        if (entry == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (peaks == null) peaks = viewModel.waveform(entry)
        }
    }
    return peaks
}

@Composable
private fun SkipButton(text: Int, label: Int, enabled: Boolean, onClick: () -> Unit) {
    val colors = LocalClearColors.current
    RoundButton(stringResource(label), onClick, 68.dp, color = colors.tint, enabled = enabled) {
        BasicText(
            stringResource(text), Modifier.padding(6.dp).clearAndSetSemantics { },
            style = TextStyle(color = colors.heading), maxLines = 1, softWrap = false,
            autoSize = TextAutoSize.StepBased(8.sp, 18.sp, 0.5.sp),
        )
    }
}

@Composable
private fun Actions(viewModel: AppViewModel, ref: RecordingRef, entry: RecordingEntry?, modifier: Modifier) {
    val context = LocalContext.current
    val title = stringResource(R.string.share)
    val enabled by viewModel.mayChange.collectAsStateWithLifecycle()
    Column(modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Action(R.drawable.ic_edit, R.string.rename, enabled) { viewModel.open(Dialog.RenameRecording(ref)) }
        // Not for what is too short or cannot be read. Until that is known, it keeps its place.
        if (entry == null || canTrim(entry.durationMs)) {
            Action(R.drawable.ic_trim, R.string.trim, enabled && entry != null) { entry?.let(viewModel::openTrim) }
        }
        Action(R.drawable.ic_folder, R.string.move, enabled) { viewModel.chooseFolderFor(listOf(ref)) }
        Action(R.drawable.ic_share, R.string.share, enabled) { share(context, ref, title) }
        Action(R.drawable.ic_delete, R.string.delete, enabled) { viewModel.moveToTrash(listOf(ref)) }
    }
}

@Composable
private fun Action(@DrawableRes icon: Int, text: Int, enabled: Boolean, onClick: () -> Unit) {
    val colors = LocalClearColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .heightIn(min = 52.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(painterResource(icon), null, tint = colors.mark)
        Text(stringResource(text), color = colors.heading, fontSize = 17.sp)
    }
}

internal fun shareIntent(ref: RecordingRef): Intent = Intent(Intent.ACTION_SEND)
    .setType("audio/wav")
    .putExtra(Intent.EXTRA_STREAM, ref.uri)
    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    // Without it, the chooser does not pass the permission on.
    .apply { clipData = ClipData.newRawUri(ref.name, ref.uri) }

private fun share(context: Context, ref: RecordingRef, title: String) =
    context.startActivity(Intent.createChooser(shareIntent(ref), title))
