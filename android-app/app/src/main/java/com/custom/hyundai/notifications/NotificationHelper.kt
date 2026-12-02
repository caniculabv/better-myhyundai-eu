package com.custom.hyundai.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.custom.hyundai.R
import com.custom.hyundai.ui.DashboardActivity

/**
 * Shared high-importance notification channel (`tucson_alerts`) and safe posting helper
 * for remote command confirmations, night lock warnings, and 12V battery alerts.
 */
object NotificationHelper {

    const val CHANNEL_ID_ALERTS = "tucson_alerts"
    private const val CHANNEL_NAME = "Tucson Alerts"
    private const val CHANNEL_DESCRIPTION = "Door lock confirmations, night unlocked warnings, and 12V battery alerts"

    const val NOTIF_ID_COMMAND = 1001
    const val NOTIF_ID_NIGHT_UNLOCKED = 1002
    const val NOTIF_ID_LOW_12V = 1003
    const val NOTIF_ID_OTA_UPDATE = 1004
    const val NOTIF_ID_VALET_ALERT = 1005

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID_ALERTS)
        if (existing != null && existing.importance == NotificationManager.IMPORTANCE_HIGH) {
            return
        }
        val channel = NotificationChannel(
            CHANNEL_ID_ALERTS,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = CHANNEL_DESCRIPTION
            enableVibration(true)
        }
        manager.createNotificationChannel(channel)
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun showAlert(
        context: Context,
        notificationId: Int,
        title: String,
        message: String,
    ) {
        val appContext = context.applicationContext
        ensureChannel(appContext)
        if (!hasNotificationPermission(appContext)) return

        val launchIntent = Intent(appContext, DashboardActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            appContext,
            notificationId,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID_ALERTS)
            .setSmallIcon(R.drawable.ic_notification_car)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(appContext).notify(notificationId, notification)
        }
    }
}
