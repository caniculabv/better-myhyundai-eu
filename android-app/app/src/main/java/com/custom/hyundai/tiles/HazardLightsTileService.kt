package com.custom.hyundai.tiles

import android.os.Build
import android.service.quicksettings.TileService
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.domain.VehicleCommand
import com.custom.hyundai.notifications.NotificationHelper

/**
 * Quick Settings Tile for flashing Tucson NX4 hazard lights
 * (`POST /api/v2/spa/vehicles/{id}/ccs2/control/light` with `{"command":"on"}`).
 */
class HazardLightsTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        TileStateHelper.syncLightsTile(qsTile)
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
                command = VehicleCommand.HAZARD_LIGHTS,
                requestCode = REQUEST_CODE_LIGHTS,
                forceBiometric = app.credentialStore.isBiometricRequiredForLock(),
            )
            return
        }

        val accepted = app.submitBackgroundCommand(VehicleCommand.HAZARD_LIGHTS)
        if (accepted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            qsTile?.apply {
                subtitle = "Flashing…"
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
        private const val REQUEST_CODE_LIGHTS = 2003
    }
}
