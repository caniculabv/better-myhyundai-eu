package com.custom.hyundai.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.domain.VehicleCommand
import com.custom.hyundai.notifications.NotificationHelper
import com.custom.hyundai.ui.DashboardActivity
import com.custom.hyundai.ui.TileBiometricTrampolineActivity
import kotlinx.coroutines.launch

/**
 * Shared command & cache-only sync dispatcher for both [CarStatusWidgetProvider]
 * and [SlimControlWidgetProvider].
 */
object WidgetCommandRouter {

    fun triggerCacheSync(
        receiver: BroadcastReceiver,
        context: Context,
    ) {
        val appContext = context.applicationContext
        val app = appContext as? BetterHyundaiApp ?: return
        if (!app.credentialStore.hasRefreshToken()) {
            val openApp = Intent(appContext, DashboardActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            appContext.startActivity(openApp)
            return
        }
        val pendingResult = receiver.goAsync()
        app.appScope.launch {
            try {
                // Zero car wake-up: cache-only endpoint (/ccs2/carstatus/latest or /status/latest)
                runCatching { app.telematicsRepository.getCachedStatus() }
            } finally {
                pendingResult.finish()
            }
        }
    }

    fun dispatchCommand(
        context: Context,
        command: VehicleCommand,
        requiresBiometric: Boolean,
    ) {
        val appContext = context.applicationContext
        val app = appContext as? BetterHyundaiApp ?: return

        if (!app.credentialStore.hasRefreshToken() ||
            app.credentialStore.getPin().isNullOrBlank() ||
            requiresBiometric
        ) {
            val trampolineIntent = TileBiometricTrampolineActivity.createIntent(
                context = appContext,
                command = command,
                forceBiometric = requiresBiometric,
            )
            appContext.startActivity(trampolineIntent)
            return
        }

        val accepted = app.submitBackgroundCommand(command)
        if (!accepted) {
            NotificationHelper.showAlert(
                context = appContext,
                notificationId = NotificationHelper.NOTIF_ID_COMMAND,
                title = "Command In Progress",
                message = "Wait for the active Bluelink command to finish.",
            )
        }
    }
}
