package eu.clearrec.app.ui

import android.content.Context
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.text.format.DateUtils
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import java.time.Instant
import java.util.Locale

/** "0:05", "12:34" or "1:02:03". */
fun formatDuration(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    val hours = seconds / 3600
    val minutes = seconds / 60 % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(Locale.ROOT, hours, minutes, seconds % 60)
    } else {
        "%d:%02d".format(Locale.ROOT, minutes, seconds % 60)
    }
}

/** For TalkBack, "1 minute, 5 seconds". */
@Composable
fun spokenDuration(ms: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    val seconds = ms.coerceAtLeast(0) / 1000
    return remember(locale, seconds) {
        val parts = listOf(
            Measure(seconds / 3600, MeasureUnit.HOUR),
            Measure(seconds / 60 % 60, MeasureUnit.MINUTE),
            Measure(seconds % 60, MeasureUnit.SECOND),
        ).filter { it.number.toLong() > 0 }.ifEmpty { listOf(Measure(0, MeasureUnit.SECOND)) }
        MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE).formatMeasures(*parts.toTypedArray())
    }
}

/** With the year if it is not the current one. */
fun formatDate(context: Context, time: Instant): String = DateUtils.formatDateTime(
    context, time.toEpochMilli(), DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
)
