package eu.clearrec.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import eu.clearrec.app.AppViewModel
import eu.clearrec.app.R
import eu.clearrec.app.record.RecorderState
import eu.clearrec.app.record.RecorderStateHolder
import eu.clearrec.app.record.isPausedByCall
import eu.clearrec.app.record.soundProblem
import eu.clearrec.app.ui.theme.LocalClearColors
import kotlin.math.sqrt

fun RecorderState.elapsedMs(): Long? = when (this) {
    is RecorderState.Recording -> elapsedMs
    is RecorderState.Paused -> elapsedMs
    else -> null
}

/** Before the first audio there is no state of its own, see [RecorderStateHolder.busy]. */
@Composable
fun recorderLabel(state: RecorderState, stopping: Boolean): String = stringResource(
    when {
        stopping -> R.string.saving
        state is RecorderState.Recording -> R.string.recording
        state.isPausedByCall() -> R.string.paused_by_call
        state is RecorderState.Paused -> R.string.paused
        else -> R.string.starting
    },
)

@Composable
fun RecordingScreen(viewModel: AppViewModel) {
    val state by RecorderStateHolder.state.collectAsStateWithLifecycle()
    val stopping by viewModel.stopping.collectAsStateWithLifecycle()
    val name = when (val now = state) {
        is RecorderState.Recording -> now.ref.name
        is RecorderState.Paused -> now.ref.name
        else -> ""
    }
    Column(Modifier.fillMaxSize()) {
        TopBar(name, viewModel::back)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            if (maxWidth > maxHeight) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1.2f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                        Progress(state, stopping, Modifier.verticalScroll(rememberScrollState()), isLow = true)
                    }
                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                        Controls(viewModel, state, stopping, Modifier.verticalScroll(rememberScrollState()))
                    }
                }
            } else {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
                    verticalArrangement = Arrangement.SpaceEvenly,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Progress(state, stopping, Modifier, isLow = false)
                    Controls(viewModel, state, stopping, Modifier)
                }
            }
        }
    }
}

/** [isLow]: with a large font not everything fits, and a warning must not be what is out of sight. */
@Composable
private fun Progress(state: RecorderState, stopping: Boolean, modifier: Modifier, isLow: Boolean) {
    val colors = LocalClearColors.current
    val problem = state.soundProblem()?.takeUnless { stopping }
    val warning = @Composable {
        if (problem != null) {
            Text(
                stringResource(problem.text), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = colors.error, fontSize = 17.sp, textAlign = TextAlign.Center,
            )
        }
    }
    Column(
        modifier.widthIn(max = 480.dp).padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            recorderLabel(state, stopping), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = colors.mark, fontSize = 20.sp, textAlign = TextAlign.Center,
        )
        if (isLow) warning()
        val elapsed = state.elapsedMs() ?: 0
        val spoken = stringResource(R.string.recording_time) + ", " + spokenDuration(elapsed)
        BasicText(
            formatDuration(elapsed),
            Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = spoken },
            // All digits equally wide, so the time does not jitter.
            style = TextStyle(color = colors.heading, textAlign = TextAlign.Center, fontFeatureSettings = "tnum"),
            maxLines = 1, softWrap = false,
            autoSize = TextAutoSize.StepBased(24.sp, 72.sp, 2.sp),
        )
        LevelBar((state as? RecorderState.Recording)?.level ?: 0f)
        if (!isLow) warning()
    }
}

@Composable
private fun LevelBar(level: Float) {
    val colors = LocalClearColors.current
    val label = stringResource(R.string.level)
    // Speech has low peaks most of the time; the root makes them visible.
    val shown = sqrt(level.coerceIn(0f, 1f))
    Box(
        Modifier
            .fillMaxWidth()
            .height(16.dp)
            .clip(CircleShape)
            .background(colors.soft)
            .semantics {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(shown, 0f..1f)
            },
    ) {
        Box(Modifier.fillMaxWidth(shown).fillMaxHeight().background(colors.mark))
    }
}

@Composable
private fun Controls(viewModel: AppViewModel, state: RecorderState, stopping: Boolean, modifier: Modifier) {
    val colors = LocalClearColors.current
    val paused = state is RecorderState.Paused
    Row(
        modifier.padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(24.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Labelled(stringResource(if (paused) R.string.action_resume else R.string.action_pause)) { label ->
            RoundButton(
                label, if (paused) viewModel::resume else viewModel::pause, 88.dp,
                color = colors.quiet, enabled = !stopping && state.elapsedMs() != null,
            ) {
                Icon(
                    painterResource(if (paused) R.drawable.ic_mic else R.drawable.ic_pause), null,
                    Modifier.size(36.dp), colors.heading,
                )
            }
        }
        Labelled(stringResource(R.string.action_stop)) { label ->
            RoundButton(label, viewModel::stop, 88.dp, enabled = !stopping) {
                Icon(painterResource(R.drawable.ic_stop), null, Modifier.size(44.dp), colors.onAction)
            }
        }
    }
}

/** [button] says the same for TalkBack. */
@Composable
private fun Labelled(text: String, button: @Composable (label: String) -> Unit) = Column(
    Modifier.widthIn(min = 112.dp, max = 160.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(8.dp),
) {
    button(text)
    BasicText(
        text, Modifier.clearAndSetSemantics { },
        style = TextStyle(color = LocalClearColors.current.body, textAlign = TextAlign.Center),
        maxLines = 1, autoSize = TextAutoSize.StepBased(10.sp, 16.sp, 0.5.sp),
    )
}
