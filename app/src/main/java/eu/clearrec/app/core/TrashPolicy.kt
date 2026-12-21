package eu.clearrec.app.core

import java.time.Duration
import java.time.Instant

private val RETENTION = Duration.ofDays(30)
private val DAY_MS = Duration.ofDays(1).toMillis()

fun isExpired(trashedAt: Instant, now: Instant): Boolean = !now.isBefore(trashedAt + RETENTION)

/** Days until deletion, rounded up. Stays within 0..30 even if the clock was changed. */
fun daysLeft(trashedAt: Instant, now: Instant): Int {
    val left = Duration.between(now, trashedAt + RETENTION)
        .coerceIn(Duration.ZERO, RETENTION)
        .toMillis()
    return ((left + DAY_MS - 1) / DAY_MS).toInt()
}
