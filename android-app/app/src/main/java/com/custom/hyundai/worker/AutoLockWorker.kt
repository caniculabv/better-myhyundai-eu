package com.custom.hyundai.worker

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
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

        val store = CredentialAutoLockStore(app.credentialStore)
        val btManager = app.getSystemService(BluetoothManager::class.java)
        val btAdapter = btManager?.adapter
        if (isTargetCarStillConnected(app, btManager, store.getTargetBtAddress())) {
            store.setCarBluetoothConnected(true)
            return Result.success()
        }

        val executor = AutoLockExecutor(
            store = store,
            repository = app.telematicsRepository,
            notifyLocked = { title, message ->
                NotificationHelper.showAlert(
                    context = app,
                    notificationId = NotificationHelper.NOTIF_ID_COMMAND,
                    title = title,
                    message = message,
                )
            },
            isBluetoothEnabled = { btAdapter?.isEnabled != false },
            notifySkippedOpen = { title, message ->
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

    @SuppressLint("MissingPermission")
    private fun isTargetCarStillConnected(
        context: Context,
        btManager: BluetoothManager?,
        targetAddress: String?,
    ): Boolean {
        if (targetAddress.isNullOrBlank() || btManager == null) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return runCatching {
            val gattConnected = btManager.getConnectedDevices(BluetoothProfile.GATT)
                .any { it.address.equals(targetAddress, ignoreCase = true) }
            if (gattConnected) return@runCatching true
            val bonded = btManager.adapter?.bondedDevices.orEmpty()
                .firstOrNull { it.address.equals(targetAddress, ignoreCase = true) }
            bonded != null && (bonded.javaClass.getMethod("isConnected").invoke(bonded) as? Boolean == true)
        }.getOrDefault(false)
    }

    companion object {
        const val KEY_DISCONNECTED_AT_MS = "disconnected_at_ms"
        const val KEY_MAX_AGE_MS = "max_age_ms"
        private const val MAX_RETRY_ATTEMPTS = 2
    }
}
