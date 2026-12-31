package eu.clearrec.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import eu.clearrec.app.AppViewModel
import eu.clearrec.app.ClearRecApp
import eu.clearrec.app.Dialog
import eu.clearrec.app.R
import eu.clearrec.app.TrimSelection
import eu.clearrec.app.core.TrimRange
import eu.clearrec.app.core.withEnd
import eu.clearrec.app.core.withStart
import eu.clearrec.app.storage.RecordingRef
import eu.clearrec.app.ui.theme.LocalClearColors
import kotlin.math.roundToLong

/** Wide enough for a finger. The handles are outside the selection, so they never cover each other. */
private val HANDLE = 48.dp

/** In a recording of hours a pixel is many seconds, and the smallest step still reaches every tenth. */
private val STEPS = listOf(-10_000L, -1_000L, -100L, 100L, 1_000L, 10_000L)

private val NOTHING = TrimSelection(0, 0, 0, TrimRange(0, 0))

@Composable
fun TrimScreen(viewModel: AppViewModel, ref: RecordingRef) {
    val selection by viewModel.selection.collectAsStateWithLifecycle()
    val mayChange by viewModel.mayChange.collectAsStateWithLifecycle()
    // While it is loaded, everything is in its place already, but does nothing.
    val shown = selection ?: NOTHING
    val enabled = selection != null && mayChange
    val recording by viewModel.recorderActive.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.trim), viewModel::back)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            if (maxWidth > maxHeight) {
                Row {
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                            Selected(viewModel, ref, shown, enabled, 72.dp)
                        }
                        PlayAndSave(viewModel, ref, shown, enabled)
                    }
                    Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                        // Below the waveform it would leave too little height for the handles.
                        if (recording) Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { NoPlayback() }
                        FineAdjustment(viewModel, shown, enabled)
                    }
                }
            } else {
                Column {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        Selected(viewModel, ref, shown, enabled, 128.dp)
                        FineAdjustment(viewModel, shown, enabled)
                    }
                    if (recording) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) { NoPlayback() }
                    }
                    PlayAndSave(viewModel, ref, shown, enabled)
                }
            }
        }
    }
}

@Composable
private fun Selected(
    viewModel: AppViewModel, ref: RecordingRef, selection: TrimSelection, enabled: Boolean, height: Dp,
) {
    val colors = LocalClearColors.current
    val entry by viewModel.recording.collectAsStateWithLifecycle()
    val player = (LocalContext.current.applicationContext as ClearRecApp).player
    val playerState by player.state.collectAsStateWithLifecycle()
    val range = selection.range
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(shownName(ref.name), color = colors.body, fontSize = 15.sp, textAlign = TextAlign.Center)
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.card).padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            LeftToRight {
                TrimWaveform(
                    peaks = waveform(viewModel, entry?.takeIf { it.ref == ref }),
                    selection = selection,
                    playedMs = playerState.takeIf { it.isPreview && it.ref?.uri == ref.uri }
                        // Right after loading, it may still be the position in what was loaded before.
                        ?.let { range.startMs + it.positionMs }?.takeIf { it <= range.endMs },
                    enabled = enabled,
                    onStart = { ms -> viewModel.select { it.range.withStart(ms) } },
                    onEnd = { ms -> viewModel.select { it.range.withEnd(ms, it.durationMs) } },
                    modifier = Modifier.fillMaxWidth().height(height),
                )
            }
            val length = range.endMs - range.startMs
            val spoken = stringResource(R.string.trim_length, spokenPreciseDuration(length))
            Text(
                stringResource(R.string.trim_length, preciseDuration(length)),
                Modifier.padding(horizontal = 16.dp).semantics { contentDescription = spoken },
                color = colors.heading, fontSize = 16.sp, textAlign = TextAlign.Center,
            )
        }
    }
}

/** What is kept is highlighted, between two handles. */
@Composable
private fun TrimWaveform(
    peaks: FloatArray?,
    selection: TrimSelection,
    playedMs: Long?,
    enabled: Boolean,
    onStart: (Long) -> Unit,
    onEnd: (Long) -> Unit,
    modifier: Modifier,
) = BoxWithConstraints(modifier) {
    val colors = LocalClearColors.current
    val duration = selection.durationMs
    val track = maxWidth - HANDLE * 2
    fun fraction(ms: Long) = if (duration > 0) (ms.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val start = fraction(selection.range.startMs)
    val end = if (duration > 0) fraction(selection.range.endMs) else 1f

    Canvas(Modifier.fillMaxSize().padding(horizontal = HANDLE)) {
        val from = start * size.width
        val to = end * size.width
        val rest = lerp(colors.card, colors.mark, 0.35f)
        drawRect(colors.soft, Offset(from, 0f), Size(to - from, size.height))
        val step = 5.dp.toPx()
        val count = (size.width / step).toInt().coerceAtLeast(1)
        val values = peaks?.let { bars(it, count) } ?: FloatArray(count)
        values.forEachIndexed { index, value ->
            val height = maxOf(value * size.height, 3.dp.toPx())
            val x = index * step
            drawRoundRect(
                if (x + step / 2 in from..to) colors.action else rest,
                Offset(x, (size.height - height) / 2), Size(3.dp.toPx(), height), CornerRadius(1.5.dp.toPx()),
            )
        }
        if (playedMs != null) {
            val width = 3.dp.toPx()
            drawRect(colors.mark, Offset(fraction(playedMs) * size.width - width / 2, 0f), Size(width, size.height))
        }
    }
    val left = Modifier.absoluteOffset(x = track * start)
    val right = Modifier.absoluteOffset(x = HANDLE + track * end)
    Handle(R.string.trim_start, selection.range.startMs, duration, track, enabled, atStart = true, onStart, left)
    Handle(R.string.trim_end, selection.range.endMs, duration, track, enabled, atStart = false, onEnd, right)
}

/** Its inner edge marks the place. */
@Composable
private fun Handle(
    name: Int, ms: Long, durationMs: Long, track: Dp, enabled: Boolean, atStart: Boolean, onMove: (Long) -> Unit,
    modifier: Modifier,
) {
    val colors = LocalClearColors.current
    val label = stringResource(name)
    val spoken = spokenPreciseDuration(ms)
    val now by rememberUpdatedState(ms)
    val total by rememberUpdatedState(durationMs)
    val width by rememberUpdatedState(track)
    val move by rememberUpdatedState(onMove)
    val drag = Modifier.pointerInput(Unit) {
        // Followed exactly, also beyond where the handle has to stop.
        var position = 0f
        detectHorizontalDragGestures(onDragStart = { position = now.toFloat() / total * width.toPx() }) { change, amount ->
            change.consume()
            position += amount
            move(toTenth(position.toDouble() / width.toPx() * total, total))
        }
    }
    Canvas(
        modifier
            .width(HANDLE)
            .fillMaxHeight()
            .then(if (enabled) drag else Modifier)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .semantics {
                contentDescription = label
                stateDescription = spoken
                progressBarRangeInfo = ProgressBarRangeInfo(ms.toFloat(), 0f..durationMs.toFloat().coerceAtLeast(1f))
                if (enabled) {
                    setProgress { target ->
                        move(toTenth(target.toDouble(), total))
                        true
                    }
                } else {
                    disabled()
                }
            },
    ) {
        val line = 3.dp.toPx()
        val tab = Size(22.dp.toPx(), 44.dp.toPx())
        val inner = if (atStart) size.width else 0f
        val top = (size.height - tab.height) / 2
        drawRect(colors.heading, Offset(if (atStart) inner - line else inner, 0f), Size(line, size.height))
        val tabLeft = if (atStart) inner - tab.width else inner
        drawRoundRect(colors.heading, Offset(tabLeft, top), tab, CornerRadius(6.dp.toPx()))
        for (side in listOf(-1, 1)) {
            val x = tabLeft + tab.width / 2 + side * 3.dp.toPx()
            drawLine(
                colors.raised, Offset(x, top + tab.height * 0.3f), Offset(x, top + tab.height * 0.7f), 2.dp.toPx(),
            )
        }
    }
}

/** What is shown is then exactly what is chosen. The very end stays reachable. */
internal fun toTenth(ms: Double, durationMs: Long): Long =
    if (ms >= durationMs) durationMs else (ms / 100).roundToLong() * 100

@Composable
private fun FineAdjustment(viewModel: AppViewModel, selection: TrimSelection, enabled: Boolean) {
    val range = selection.range
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Steps(R.string.trim_start, range.startMs, enabled, { range.withStart(range.startMs + it) != range }) { step ->
            viewModel.select { it.range.withStart(it.range.startMs + step) }
        }
        Steps(
            R.string.trim_end, range.endMs, enabled,
            { range.withEnd(range.endMs + it, selection.durationMs) != range },
        ) { step ->
            viewModel.select { it.range.withEnd(it.range.endMs + step, it.durationMs) }
        }
    }
}

@Composable
private fun Steps(name: Int, ms: Long, enabled: Boolean, isPossible: (Long) -> Boolean, onStep: (Long) -> Unit) {
    val colors = LocalClearColors.current
    val label = stringResource(name)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // Said by the handle already.
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 2.dp).clearAndSetSemantics { },
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, color = colors.body, fontSize = 16.sp)
            Text(
                preciseDuration(ms), color = colors.heading,
                style = TextStyle(fontSize = 18.sp, fontFeatureSettings = "tnum"),
            )
        }
        LeftToRight {
            Row(Modifier.fillMaxWidth()) {
                for (step in STEPS) {
                    StepButton(label, step, enabled && isPossible(step), Modifier.weight(1f)) { onStep(step) }
                }
            }
        }
    }
}

@Composable
private fun StepButton(handle: String, step: Long, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = LocalClearColors.current
    val size = if (step < 0) -step else step
    val spoken = stringResource(
        if (step < 0) R.string.trim_earlier else R.string.trim_later, handle, spokenPreciseDuration(size),
    )
    Box(
        modifier
            .height(48.dp)
            .clickable(enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = spoken }
            .padding(horizontal = 2.dp)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.quiet)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            stringResource(if (step < 0) R.string.trim_step_earlier else R.string.trim_step_later, stepSize(size)),
            Modifier.fillMaxWidth().clearAndSetSemantics { },
            style = TextStyle(color = colors.heading, textAlign = TextAlign.Center), maxLines = 1, softWrap = false,
            autoSize = TextAutoSize.StepBased(8.sp, 16.sp, 0.5.sp),
        )
    }
}

@Composable
private fun PlayAndSave(viewModel: AppViewModel, ref: RecordingRef, selection: TrimSelection, enabled: Boolean) {
    val colors = LocalClearColors.current
    val player = (LocalContext.current.applicationContext as ClearRecApp).player
    val playerState by player.state.collectAsStateWithLifecycle()
    val recording by viewModel.recorderActive.collectAsStateWithLifecycle()
    val trim by viewModel.runningTrim.collectAsStateWithLifecycle()
    val loaded = playerState.isPreview && playerState.ref?.uri == ref.uri
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
    ) {
        val plays = loaded && playerState.isPlaying
        RoundButton(
            stringResource(if (plays) R.string.action_pause else R.string.trim_preview),
            { if (loaded) player.toggle() else player.preview(ref, selection.range) },
            64.dp, enabled = enabled && !recording,
        ) {
            Icon(
                painterResource(if (plays) R.drawable.ic_pause else R.drawable.ic_play), null,
                Modifier.size(34.dp), colors.onAction,
            )
        }
        val saving = trim
        if (saving != null) {
            Text(
                stringResource(R.string.saving_percent, (saving.progress * 100).toInt()),
                Modifier.padding(start = 16.dp), color = colors.heading, fontSize = 16.sp, textAlign = TextAlign.End,
            )
        } else {
            MainButton(
                stringResource(R.string.save), { viewModel.open(Dialog.SaveTrim(ref)) },
                enabled = enabled && !selection.isWhole,
            )
        }
    }
}
