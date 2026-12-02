package com.custom.hyundai.tiles

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.custom.hyundai.data.local.SnapshotCache
import com.custom.hyundai.domain.VehicleCommand
import com.custom.hyundai.ui.TileBiometricTrampolineActivity

/**
 * Shared Quick Settings helper keeping [LockTileService], [UnlockTileService], and
 * [HazardLightsTileService] synchronized with [SnapshotCache] and launching
 * [TileBiometricTrampolineActivity] safely on Android 14/15+.
 */
object TileStateHelper {

    fun syncTileFromCache(context: Context, tile: Tile?) {
        tile ?: return
        val snapshot = SnapshotCache.create(context.applicationContext).readSync()
        val locked = snapshot?.doors?.locked
        tile.state = if (locked == true) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when (locked) {
                true -> "Locked"
                false -> "Unlocked"
                null -> "Unknown"
            }
        }
        tile.updateTile()
    }

    fun syncLightsTile(tile: Tile?) {
        tile ?: return
        tile.state = Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = "Hazard Lights"
        }
        tile.updateTile()
    }

    fun requestAllTilesSync(context: Context) {
        val appContext = context.applicationContext
        runCatching {
            TileService.requestListeningState(
                appContext,
                ComponentName(appContext, LockTileService::class.java),
            )
            TileService.requestListeningState(
                appContext,
                ComponentName(appContext, UnlockTileService::class.java),
            )
            TileService.requestListeningState(
                appContext,
                ComponentName(appContext, HazardLightsTileService::class.java),
            )
        }
    }

    fun launchTrampolineFromTile(
        tileService: TileService,
        command: VehicleCommand,
        requestCode: Int,
        forceBiometric: Boolean,
    ) {
        val intent = TileBiometricTrampolineActivity.createIntent(
            context = tileService,
            command = command,
            forceBiometric = forceBiometric,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                tileService,
                requestCode,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            tileService.startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            tileService.startActivityAndCollapse(intent)
        }
    }
}
