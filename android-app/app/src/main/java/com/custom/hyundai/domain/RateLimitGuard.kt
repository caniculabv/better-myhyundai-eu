package com.custom.hyundai.domain

import com.custom.hyundai.data.auth.KeyValueStore
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * Enforces Hyundai EU 12V-battery and daily API quota protections:
 * - Minimum 15-minute cooldown between forced live wake-ups
 * - Daily wake-up budget (default 15/day, reset at UTC day rollover)
 * - Immediate lockout until next UTC day rollover on HTTP 509 / resCode "5091"
 */
class RateLimitGuard(
    private val store: KeyValueStore,
    private val clock: Clock = Clock.systemUTC(),
    private val cooldownMinutes: Long = DEFAULT_COOLDOWN_MINUTES,
    private val dailyLimit: Int = DEFAULT_DAILY_LIMIT,
) {
    private val lock = Any()

    fun canWake(): Boolean = synchronized(lock) {
        val now = clock.instant()
        rolloverIfNeeded(now)
        if (isLockedOutInternal()) return false
        if (getWakeupsUsedInternal() >= dailyLimit) return false
        val nextAllowedMs = store.getLong(KEY_NEXT_ALLOWED_EPOCH_MS, 0L)
        return now.toEpochMilli() >= nextAllowedMs
    }

    fun recordWakeup(): QuotaStatus = synchronized(lock) {
        val now = clock.instant()
        rolloverIfNeeded(now)
        val used = (getWakeupsUsedInternal() + 1).coerceAtMost(dailyLimit)
        val cooldownEnd = now.plus(cooldownMinutes, ChronoUnit.MINUTES).toEpochMilli()
        val nextAllowed = if (used >= dailyLimit) {
            maxOf(cooldownEnd, nextUtcMidnightEpochMs(now))
        } else {
            cooldownEnd
        }
        store.putInt(KEY_WAKEUPS_USED, used)
        store.putLong(KEY_NEXT_ALLOWED_EPOCH_MS, nextAllowed)
        currentQuotaLocked(now)
    }

    fun tripUpstream5091Lockout(): QuotaStatus = synchronized(lock) {
        val now = clock.instant()
        rolloverIfNeeded(now)
        store.putInt(KEY_WAKEUPS_USED, dailyLimit)
        store.putBoolean(KEY_LOCKED_OUT, true)
        store.putLong(KEY_NEXT_ALLOWED_EPOCH_MS, nextUtcMidnightEpochMs(now))
        currentQuotaLocked(now)
    }

    fun currentQuota(): QuotaStatus = synchronized(lock) {
        val now = clock.instant()
        rolloverIfNeeded(now)
        currentQuotaLocked(now)
    }

    private fun currentQuotaLocked(now: Instant): QuotaStatus {
        val used = getWakeupsUsedInternal()
        val locked = isLockedOutInternal()
        val nextAllowedMs = store.getLong(KEY_NEXT_ALLOWED_EPOCH_MS, 0L)
        val effectiveNextMs = if (
            nextAllowedMs > 0L &&
            (locked || used >= dailyLimit || nextAllowedMs > now.toEpochMilli())
        ) {
            nextAllowedMs
        } else {
            if (nextAllowedMs != 0L && !locked && used < dailyLimit) {
                store.putLong(KEY_NEXT_ALLOWED_EPOCH_MS, 0L)
            }
            0L
        }
        return QuotaStatus(
            wakeupsUsedToday = used,
            wakeupsDailyLimit = dailyLimit,
            nextWakeupAllowedAt = if (effectiveNextMs > 0L) {
                Instant.ofEpochMilli(effectiveNextMs).toString()
            } else {
                null
            },
        )
    }

    private fun rolloverIfNeeded(now: Instant) {
        val today = now.atZone(ZoneOffset.UTC).toLocalDate().toString()
        val storedDate = store.getString(KEY_UTC_DATE)
        if (storedDate != today) {
            store.putString(KEY_UTC_DATE, today)
            store.putInt(KEY_WAKEUPS_USED, 0)
            if (isLockedOutInternal()) {
                store.putBoolean(KEY_LOCKED_OUT, false)
                store.putLong(KEY_NEXT_ALLOWED_EPOCH_MS, 0L)
            } else {
                val nextAllowed = store.getLong(KEY_NEXT_ALLOWED_EPOCH_MS, 0L)
                if (nextAllowed > 0L && now.toEpochMilli() >= nextAllowed) {
                    store.putLong(KEY_NEXT_ALLOWED_EPOCH_MS, 0L)
                }
            }
        }
    }

    private fun getWakeupsUsedInternal(): Int = store.getInt(KEY_WAKEUPS_USED, 0)

    private fun isLockedOutInternal(): Boolean = store.getBoolean(KEY_LOCKED_OUT, false)

    private fun nextUtcMidnightEpochMs(now: Instant): Long {
        val tomorrow: LocalDate = now.atZone(ZoneOffset.UTC).toLocalDate().plusDays(1)
        return tomorrow.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }

    companion object {
        const val DEFAULT_COOLDOWN_MINUTES = 15L
        const val DEFAULT_DAILY_LIMIT = 15

        private const val KEY_UTC_DATE = "rate_limit_utc_date"
        private const val KEY_WAKEUPS_USED = "rate_limit_wakeups_used"
        private const val KEY_NEXT_ALLOWED_EPOCH_MS = "rate_limit_next_allowed_ms"
        private const val KEY_LOCKED_OUT = "rate_limit_locked_out_5091"
    }
}
