package com.custom.hyundai

import com.custom.hyundai.domain.RateLimitGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class RateLimitGuardTest {

    private class MutableClock(private var current: Instant) : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId) = this
        override fun instant(): Instant = current
        fun advanceMinutes(minutes: Long) {
            current = current.plusSeconds(minutes * 60)
        }
        fun setInstant(instant: Instant) {
            current = instant
        }
    }

    @Test
    fun `enforces 15-minute cooldown between forced wakeups`() {
        val clock = MutableClock(Instant.parse("2026-12-01T10:00:00Z"))
        val guard = RateLimitGuard(InMemoryKeyValueStore(), clock = clock)

        assertTrue(guard.canWake())
        val q1 = guard.recordWakeup()
        assertEquals(1, q1.wakeupsUsedToday)
        assertEquals("2026-12-01T10:15:00Z", q1.nextWakeupAllowedAt)
        assertFalse(guard.canWake())

        clock.advanceMinutes(14)
        assertFalse(guard.canWake())

        clock.advanceMinutes(1)
        assertTrue(guard.canWake())
        assertNull(guard.currentQuota().nextWakeupAllowedAt)
    }

    @Test
    fun `blocks wakeups once daily limit (15) is reached and resets at UTC midnight`() {
        val clock = MutableClock(Instant.parse("2026-12-01T08:00:00Z"))
        val guard = RateLimitGuard(InMemoryKeyValueStore(), clock = clock, cooldownMinutes = 15, dailyLimit = 15)

        repeat(15) {
            assertTrue(guard.canWake())
            guard.recordWakeup()
            clock.advanceMinutes(15)
        }

        assertFalse(guard.canWake())
        assertEquals(15, guard.currentQuota().wakeupsUsedToday)

        clock.setInstant(Instant.parse("2026-12-02T00:00:01Z"))
        assertTrue(guard.canWake())
        assertEquals(0, guard.currentQuota().wakeupsUsedToday)
    }

    @Test
    fun `5091 lockout exhausts daily quota until 00_00 UTC rollover`() {
        val clock = MutableClock(Instant.parse("2026-12-01T21:30:00Z"))
        val guard = RateLimitGuard(InMemoryKeyValueStore(), clock = clock)

        val lockedQuota = guard.tripUpstream5091Lockout()
        assertEquals(15, lockedQuota.wakeupsUsedToday)
        assertEquals("2026-12-02T00:00:00Z", lockedQuota.nextWakeupAllowedAt)
        assertFalse(guard.canWake())

        clock.setInstant(Instant.parse("2026-12-01T23:59:59Z"))
        assertFalse(guard.canWake())

        clock.setInstant(Instant.parse("2026-12-02T00:00:00Z"))
        assertTrue(guard.canWake())
        assertEquals(0, guard.currentQuota().wakeupsUsedToday)
        assertNull(guard.currentQuota().nextWakeupAllowedAt)
    }
}
