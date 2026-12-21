package eu.clearrec.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

class TrashPolicyTest {
    private val t = Instant.parse("2026-12-20T14:32:00Z")
    private val thirtyDays = Duration.ofDays(30)

    @Test
    fun expiresAfterThirtyDays() {
        assertTrue(isExpired(t, t + thirtyDays))
        assertFalse(isExpired(t, t + thirtyDays - Duration.ofSeconds(1)))
    }

    @Test
    fun daysLeftRoundsUp() {
        assertEquals(30, daysLeft(t, t + Duration.ofHours(1)))
        assertEquals(30, daysLeft(t, t))
        assertEquals(1, daysLeft(t, t + thirtyDays - Duration.ofMillis(1)))
        assertEquals(0, daysLeft(t, t + thirtyDays))
        assertEquals(0, daysLeft(t, t + Duration.ofDays(45)))
    }

    @Test
    fun clockSetBackNeverShowsMoreThanThirtyDays() {
        assertEquals(30, daysLeft(t, t - Duration.ofDays(2)))
    }
}
