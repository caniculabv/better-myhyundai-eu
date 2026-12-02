package com.custom.hyundai.v2

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.BuildConfig
import com.custom.hyundai.domain.VehicleCommand
import com.custom.hyundai.notifications.NotificationHelper
import kotlinx.coroutines.launch

/**
 * Exposes local automation actions (`ACTION_SYNC_CACHE`, `ACTION_LOCK_CAR`) for
 * Samsung Modes & Routines (One UI) without triggering unnecessary vehicle wake-ups.
 */
class RoutineActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        val app = appContext as? BetterHyundaiApp ?: return
        if (!app.credentialStore.hasRefreshToken()) return

        val action = intent.action ?: return
        val pending = goAsync()
        app.appScope.launch {
            try {
                NotificationHelper.ensureChannel(appContext)
                when (action) {
                    ACTION_SYNC_CACHE -> {
                        val snap = runCatching { app.telematicsRepository.getCachedStatus() }.getOrNull()
                        if (snap != null && snap.doors.locked == false) {
                            NotificationHelper.showAlert(
                                context = appContext,
                                notificationId = NotificationHelper.NOTIF_ID_NIGHT_UNLOCKED,
                                title = "Tucson Is Unlocked",
                                message = "Routine cache sync reports ${snap.nickname} doors unlocked.",
                            )
                        }
                    }

                    ACTION_LOCK_CAR -> {
                        val snap = runCatching { app.telematicsRepository.getCachedStatus() }.getOrNull()
                        if (snap?.doors?.locked == true) {
                            NotificationHelper.showAlert(
                                context = appContext,
                                notificationId = NotificationHelper.NOTIF_ID_COMMAND,
                                title = "Tucson Already Locked",
                                message = "Routine skipped lock (cached status already locked).",
                            )
                        } else if (!app.credentialStore.getPin().isNullOrBlank()) {
                            app.submitBackgroundCommand(VehicleCommand.LOCK)
                        }
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_SYNC_CACHE = "${BuildConfig.APPLICATION_ID}.action.ACTION_SYNC_CACHE"
        const val ACTION_LOCK_CAR = "${BuildConfig.APPLICATION_ID}.action.ACTION_LOCK_CAR"
    }
}
