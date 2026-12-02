package com.custom.hyundai.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.BuildConfig
import com.custom.hyundai.R
import com.custom.hyundai.data.local.SnapshotCache
import com.custom.hyundai.domain.VehicleCommand
import com.custom.hyundai.domain.VehicleSnapshot
import com.custom.hyundai.ui.DashboardActivity

/**
 * 4x2 Home Screen widget displaying cached Tucson telemetry (nickname, lock status pill,
 * fuel/range, 12V auxiliary battery severity, and relative timestamp) plus explicit
 * Sync (cache-only `/ccs2/carstatus/latest`), Lock, and Lights quick-action buttons.
 */
class CarStatusWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val snapshot = SnapshotCache.create(context.applicationContext).readSync()
        updateWidgets(context.applicationContext, appWidgetManager, appWidgetIds, snapshot)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val appContext = context.applicationContext
        val app = appContext as? BetterHyundaiApp ?: return

        when (intent.action) {
            ACTION_WIDGET_SYNC -> WidgetCommandRouter.triggerCacheSync(this, appContext)
            ACTION_WIDGET_LOCK -> WidgetCommandRouter.dispatchCommand(
                appContext,
                VehicleCommand.LOCK,
                app.credentialStore.isBiometricRequiredForLock(),
            )

            ACTION_WIDGET_LIGHTS -> WidgetCommandRouter.dispatchCommand(
                appContext,
                VehicleCommand.HAZARD_LIGHTS,
                app.credentialStore.isBiometricRequiredForLock(),
            )
        }
    }

    companion object {
        const val ACTION_WIDGET_SYNC = "${BuildConfig.APPLICATION_ID}.action.WIDGET_SYNC"
        const val ACTION_WIDGET_LOCK = "${BuildConfig.APPLICATION_ID}.action.WIDGET_LOCK"
        const val ACTION_WIDGET_LIGHTS = "${BuildConfig.APPLICATION_ID}.action.WIDGET_LIGHTS"

        private const val REQUEST_CODE_OPEN_APP = 3000
        private const val REQUEST_CODE_SYNC = 3001
        private const val REQUEST_CODE_LOCK = 3002
        private const val REQUEST_CODE_LIGHTS = 3003

        fun updateAllWidgets(context: Context) {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext) ?: return
            val component = ComponentName(appContext, CarStatusWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isEmpty()) return
            val snapshot = SnapshotCache.create(appContext).readSync()
            updateWidgets(appContext, manager, ids, snapshot)
        }

        fun updateWidgets(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetIds: IntArray,
            snapshot: VehicleSnapshot?,
        ) {
            val formatted = WidgetSnapshotFormatter.format(snapshot)
            val lockBgRes = when (formatted.lockState) {
                WidgetLockState.LOCKED -> R.drawable.bg_widget_pill_locked
                WidgetLockState.UNLOCKED -> R.drawable.bg_widget_pill_unlocked
                WidgetLockState.UNKNOWN -> R.drawable.bg_widget_pill_unknown
            }
            val lockColorRes = when (formatted.lockState) {
                WidgetLockState.LOCKED -> R.color.status_locked
                WidgetLockState.UNLOCKED -> R.color.status_unlocked
                WidgetLockState.UNKNOWN -> R.color.text_secondary
            }
            val batteryColorRes = when (formatted.batterySeverity) {
                BatterySeverity.RED -> R.color.status_danger
                BatterySeverity.AMBER -> R.color.status_unlocked
                BatterySeverity.NORMAL -> R.color.status_locked
                BatterySeverity.UNKNOWN -> R.color.text_secondary
            }

            val openAppIntent = Intent(context, DashboardActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openAppPending = PendingIntent.getActivity(
                context,
                REQUEST_CODE_OPEN_APP,
                openAppIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

            val syncPending = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE_SYNC,
                Intent(context, CarStatusWidgetProvider::class.java).apply { action = ACTION_WIDGET_SYNC },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val lockPending = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE_LOCK,
                Intent(context, CarStatusWidgetProvider::class.java).apply { action = ACTION_WIDGET_LOCK },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val lightsPending = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE_LIGHTS,
                Intent(context, CarStatusWidgetProvider::class.java).apply { action = ACTION_WIDGET_LIGHTS },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

            for (appWidgetId in appWidgetIds) {
                val views = RemoteViews(context.packageName, R.layout.widget_car_status).apply {
                    setTextViewText(R.id.tv_widget_nickname, formatted.nickname)
                    setTextViewText(R.id.tv_widget_lock_pill, formatted.lockLabel)
                    setInt(R.id.tv_widget_lock_pill, "setBackgroundResource", lockBgRes)
                    setTextColor(
                        R.id.tv_widget_lock_pill,
                        ContextCompat.getColor(context, lockColorRes),
                    )
                    setTextViewText(R.id.tv_widget_fuel, formatted.fuelText)
                    setTextViewText(R.id.tv_widget_battery, formatted.batteryText)
                    setTextColor(
                        R.id.tv_widget_battery,
                        ContextCompat.getColor(context, batteryColorRes),
                    )
                    setTextViewText(R.id.tv_widget_updated, formatted.relativeUpdatedText)
                    setTextViewText(R.id.btn_widget_lights, formatted.lightsButtonLabel)

                    setOnClickPendingIntent(R.id.widget_root, openAppPending)
                    setOnClickPendingIntent(R.id.btn_widget_sync, syncPending)
                    setOnClickPendingIntent(R.id.btn_widget_lock, lockPending)
                    setOnClickPendingIntent(R.id.btn_widget_lights, lightsPending)
                }
                appWidgetManager.updateAppWidget(appWidgetId, views)
            }
        }
    }
}
