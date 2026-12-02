package com.custom.hyundai.receiver

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.worker.AutoLockExecutor
import com.custom.hyundai.worker.AutoLockMatcher
import com.custom.hyundai.worker.AutoLockWorker
import com.custom.hyundai.worker.CredentialAutoLockStore
import java.util.concurrent.TimeUnit

/**
 * Listens for Bluetooth ACL connect/disconnect transitions of the paired Hyundai Tucson
 * and schedules a delayed [AutoLockWorker] check on walk-away disconnect.
 */
class AutoLockReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val app = context.applicationContext as? BetterHyundaiApp ?: return
        val store = CredentialAutoLockStore(app.credentialStore)
        val workManager = WorkManager.getInstance(app)

        if (action == BluetoothAdapter.ACTION_STATE_CHANGED) {
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                store.setCarBluetoothConnected(false)
                workManager.cancelUniqueWork(WORK_NAME_BT_AUTOLOCK)
            }
            return
        }

        if (action != BluetoothDevice.ACTION_ACL_CONNECTED &&
            action != BluetoothDevice.ACTION_ACL_DISCONNECTED
        ) {
            return
        }

        if (!store.isAutoLockEnabled() || !store.hasCredentialsAndPin()) {
            return
        }
        if (store.getTargetBtAddress().isNullOrBlank() && store.getTargetBtName().isNullOrBlank()) {
            return
        }

        val device = extractBluetoothDevice(intent) ?: return
        val safeName = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { device.name }.getOrNull()
        } else {
            null
        }

        if (!AutoLockMatcher.matchesPairedCar(store, device.address, safeName)) {
            return
        }

        when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                store.setCarBluetoothConnected(true)
                workManager.cancelUniqueWork(WORK_NAME_BT_AUTOLOCK)
            }

            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                store.setCarBluetoothConnected(false)
                val btAdapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                if (btAdapter != null && !btAdapter.isEnabled) {
                    workManager.cancelUniqueWork(WORK_NAME_BT_AUTOLOCK)
                    return
                }
                val delaySeconds = store.getAutoLockDelaySeconds().toLong()
                val maxAgeMs = maxOf(
                    AutoLockExecutor.DEFAULT_MAX_AGE_MS,
                    (delaySeconds + 150L) * 1000L,
                )
                val request = OneTimeWorkRequestBuilder<AutoLockWorker>()
                    .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                    .setInputData(
                        workDataOf(
                            AutoLockWorker.KEY_DISCONNECTED_AT_MS to System.currentTimeMillis(),
                            AutoLockWorker.KEY_MAX_AGE_MS to maxAgeMs,
                        )
                    )
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .build(),
                    )
                    .build()
                workManager.enqueueUniqueWork(
                    WORK_NAME_BT_AUTOLOCK,
                    ExistingWorkPolicy.REPLACE,
                    request,
                )
            }
        }
    }

    private fun extractBluetoothDevice(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    companion object {
        const val WORK_NAME_BT_AUTOLOCK = "tucson_bt_autolock"
    }
}
