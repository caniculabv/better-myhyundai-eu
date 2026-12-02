package com.custom.hyundai.tiles

import android.os.Build
import android.service.quicksettings.TileService
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.domain.VehicleCommand
import com.custom.hyundai.notifications.NotificationHelper

/**
 * Quick Settings Tile for locking doors immediately when `require_biometric_lock` is false,
 * or routing through [com.custom.hyundai.ui.TileBiometricTrampolineActivity] when true.
 */
class LockTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        TileStateHelper.syncTileFromCache(this, qsTile)
    }

    override fun onClick() {
        super.onClick()
        val app = application as BetterHyundaiApp
        if (!app.credentialStore.hasRefreshToken() ||
            app.credentialStore.getPin().isNullOrBlank() ||
            app.credentialStore.isBiometricRequiredForLock()
        ) {
            TileStateHelper.launchTrampolineFromTile(
                tileService = this,
                command = VehicleCommand.LOCK,
                requestCode = REQUEST_CODE_LOCK,
                forceBiometric = app.credentialStore.isBiometricRequiredForLock(),
            )
            return
        }

        val accepted = app.submitBackgroundCommand(VehicleCommand.LOCK)
        if (accepted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            qsTile?.apply {
                subtitle = "Locking…"
                updateTile()
            }
        } else if (!accepted) {
            NotificationHelper.showAlert(
                context = this,
                notificationId = NotificationHelper.NOTIF_ID_COMMAND,
                title = "Command In Progress",
                message = "Wait for the active Bluelink command to finish.",
            )
        }
    }

    companion object {
        private const val REQUEST_CODE_LOCK = 2001
    }
}
