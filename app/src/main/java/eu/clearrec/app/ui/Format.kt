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
import java.text.DecimalFormatSymbols
import java.text.NumberFormat
import java.util.Locale

/** "00:05", "12:34" or "1:02:03", like the time that Android itself counts in the notification. */
fun formatDuration(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    val hours = seconds / 3600
    val minutes = seconds / 60 % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(Locale.ROOT, hours, minutes, seconds % 60)
    } else {
        "%02d:%02d".format(Locale.ROOT, minutes, seconds % 60)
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

/** "1:02:03.4", with the decimal sign of the language. Cut off, not rounded. */
fun formatPreciseDuration(ms: Long, locale: Locale): String {
    val tenth = ms.coerceAtLeast(0) / 100 % 10
    return formatDuration(ms) + DecimalFormatSymbols.getInstance(locale).decimalSeparator + tenth
}

@Composable
fun preciseDuration(ms: Long): String = formatPreciseDuration(ms, LocalConfiguration.current.locales[0])

/** For TalkBack, "1 minute, 5.3 seconds". */
@Composable
fun spokenPreciseDuration(ms: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    val tenths = ms.coerceAtLeast(0) / 100
    return remember(locale, tenths) {
        val seconds = tenths % 600
        val parts = listOf(
            Measure(tenths / 36_000, MeasureUnit.HOUR),
            Measure(tenths / 600 % 60, MeasureUnit.MINUTE),
            if (seconds % 10 == 0L) Measure(seconds / 10, MeasureUnit.SECOND) else Measure(seconds / 10.0, MeasureUnit.SECOND),
        ).filter { it.number.toDouble() > 0 }.ifEmpty { listOf(Measure(0, MeasureUnit.SECOND)) }
        MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE).formatMeasures(*parts.toTypedArray())
    }
}

/** "0.1" or "10" seconds. */
@Composable
fun stepSize(ms: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    return remember(locale, ms) { NumberFormat.getInstance(locale).format(ms / 1000.0) }
}

/** With the year if it is not the current one. */
fun formatDate(context: Context, time: Instant): String = DateUtils.formatDateTime(
    context, time.toEpochMilli(), DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
)
