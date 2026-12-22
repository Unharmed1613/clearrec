package eu.clearrec.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import eu.clearrec.app.ui.theme.LocalClearColors

/** Quiet recordings are drawn larger, but noise that nobody hears is not blown up. */
private const val MIN_SCALE = 0.1f

/** The highest of [peaks] for each of [bars] bars, relative to the loudest one. */
fun bars(peaks: FloatArray, bars: Int): FloatArray {
    val scale = maxOf(peaks.maxOrNull() ?: 0f, MIN_SCALE)
    return FloatArray(bars) { bar ->
        val from = bar * peaks.size / bars
        val to = maxOf((bar + 1) * peaks.size / bars, from + 1)
        var highest = 0f
        for (i in from until to) highest = maxOf(highest, peaks[i])
        (highest / scale).coerceIn(0f, 1f)
    }
}

/**
 * Where in the recording it is, and the way to other places in it. Without [peaks] only a line.
 * [progress] is 0..1. [onScrub] reports the finger while it moves, and null if it was cancelled.
 */
@Composable
fun Waveform(
    peaks: FloatArray?,
    progress: Float,
    enabled: Boolean,
    label: String,
    state: String,
    onScrub: (Float?) -> Unit,
    onSeek: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalClearColors.current
    val scrub by rememberUpdatedState(onScrub)
    val seek by rememberUpdatedState(onSeek)
    val gestures = Modifier.pointerInput(Unit) {
        awaitEachGesture {
            fun at(x: Float) = (x / size.width).coerceIn(0f, 1f)

            val down = awaitFirstDown()
            var last = down.position.x
            // Up and down is for scrolling the page.
            val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ ->
                change.consume()
                last = change.position.x
            }
            if (drag == null) {
                val up = currentEvent.changes.firstOrNull { it.id == down.id }
                if (up != null && !up.pressed && !up.isConsumed) seek(at(last))
                return@awaitEachGesture
            }
            scrub(at(last))
            val finished = horizontalDrag(drag.id) {
                it.consume()
                last = it.position.x
                scrub(at(last))
            }
            if (finished) seek(at(last))
            scrub(null)
        }
    }
    Canvas(
        modifier
            .then(if (enabled) gestures else Modifier)
            .semantics {
                contentDescription = label
                stateDescription = state
                progressBarRangeInfo = ProgressBarRangeInfo(progress.coerceIn(0f, 1f), 0f..1f)
                if (enabled) {
                    setProgress { target ->
                        seek(target.coerceIn(0f, 1f))
                        true
                    }
                } else {
                    disabled()
                }
            },
    ) {
        val position = progress.coerceIn(0f, 1f) * size.width
        val rest = lerp(colors.raised, colors.mark, 0.6f)
        if (peaks == null) {
            line(rest, 0f, size.width)
            line(colors.action, 0f, position)
        } else {
            val step = 5.dp.toPx()
            val count = (size.width / step).toInt().coerceAtLeast(1)
            bars(peaks, count).forEachIndexed { index, value ->
                val height = maxOf(value * size.height, 3.dp.toPx())
                val x = index * step
                drawRoundRect(
                    if (x < position) colors.action else rest,
                    Offset(x, (size.height - height) / 2), Size(3.dp.toPx(), height), CornerRadius(1.5.dp.toPx()),
                )
            }
        }
        // Tells the position without relying on the color.
        val width = 3.dp.toPx()
        drawRect(colors.heading, Offset((position - width / 2).coerceIn(0f, size.width - width), 0f), Size(width, size.height))
    }
}

private fun DrawScope.line(color: androidx.compose.ui.graphics.Color, from: Float, to: Float) =
    drawLine(color, Offset(from, size.height / 2), Offset(to, size.height / 2), 3.dp.toPx())
