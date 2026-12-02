package com.custom.hyundai.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.notifications.NotificationHelper
import com.custom.hyundai.tiles.TileStateHelper

/**
 * Executes the delayed Bluetooth walk-away AutoLock check: calls non-waking
 * `getCachedStatus()` first, verifies the car is unlocked and still disconnected,
 * aborts stale retries (> ~3 min), and locks doors via EU CCS2 + posts `"Tucson Auto-Locked"`.
 */
class AutoLockWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? BetterHyundaiApp ?: return Result.success()
        NotificationHelper.ensureChannel(app)

        val disconnectedAtMs = inputData.getLong(KEY_DISCONNECTED_AT_MS, 0L)
        val maxAgeMs = inputData.getLong(KEY_MAX_AGE_MS, AutoLockExecutor.DEFAULT_MAX_AGE_MS)
        if (disconnectedAtMs > 0L && (System.currentTimeMillis() - disconnectedAtMs) > maxAgeMs) {
            return Result.success()
        }

        val executor = AutoLockExecutor(
            store = CredentialAutoLockStore(app.credentialStore),
            repository = app.telematicsRepository,
            notifyLocked = { title, message ->
                NotificationHelper.showAlert(
                    context = app,
                    notificationId = NotificationHelper.NOTIF_ID_COMMAND,
                    title = title,
                    message = message,
                )
            },
        )

        return runCatching {
            val outcome = executor.executeIfStillDisconnectedAndUnlocked(
                disconnectedAtEpochMs = disconnectedAtMs.takeIf { it > 0L },
                maxAgeMs = maxAgeMs,
            )
            if (outcome == AutoLockOutcome.LOCKED_AND_NOTIFIED) {
                TileStateHelper.requestAllTilesSync(app)
            }
            Result.success()
        }.getOrElse {
            if (runAttemptCount >= MAX_RETRY_ATTEMPTS) Result.failure() else Result.retry()
        }
    }

    companion object {
        const val KEY_DISCONNECTED_AT_MS = "disconnected_at_ms"
        const val KEY_MAX_AGE_MS = "max_age_ms"
        private const val MAX_RETRY_ATTEMPTS = 2
    }
}
