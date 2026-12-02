package com.custom.hyundai.tiles

import android.service.quicksettings.TileService
import com.custom.hyundai.domain.VehicleCommand

/**
 * Quick Settings Tile for unlocking doors. Always launches
 * [com.custom.hyundai.ui.TileBiometricTrampolineActivity] (`Theme.Translucent.NoTitleBar`)
 * to require [androidx.biometric.BiometricPrompt] before dispatching Unlock.
 */
class UnlockTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        TileStateHelper.syncTileFromCache(this, qsTile)
    }

    override fun onClick() {
        super.onClick()
        TileStateHelper.launchTrampolineFromTile(
            tileService = this,
            command = VehicleCommand.UNLOCK,
            requestCode = REQUEST_CODE_UNLOCK,
            forceBiometric = true,
        )
    }

    companion object {
        private const val REQUEST_CODE_UNLOCK = 2002
    }
}
