package com.custom.hyundai.v2

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.custom.hyundai.notifications.NotificationHelper

/**
 * Fires when a user-scheduled Parking Meter expiry timer completes.
 */
class ParkingMeterReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        NotificationHelper.ensureChannel(appContext)
        NotificationHelper.showAlert(
            context = appContext,
            notificationId = NOTIF_ID_PARKING_METER,
            title = "Parking Meter Expiring",
            message = intent.getStringExtra(EXTRA_NOTE) ?: "Your Tucson parking timer has expired.",
        )
    }

    companion object {
        const val EXTRA_NOTE = "extra_meter_note"
        private const val NOTIF_ID_PARKING_METER = 3102
    }
}
