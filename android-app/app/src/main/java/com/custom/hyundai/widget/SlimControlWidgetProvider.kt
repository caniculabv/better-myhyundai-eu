package com.custom.hyundai.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.custom.hyundai.BetterHyundaiApp
import com.custom.hyundai.BuildConfig
import com.custom.hyundai.R
import com.custom.hyundai.domain.VehicleCommand

/**
 * Slim 4x1 Home Screen control-strip widget featuring 4 direct icon+label actions:
 * Lock, Unlock (biometric-enforced), Flash (hazard lights), and Sync (cache-only).
 */
class SlimControlWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        updateWidgets(context.applicationContext, appWidgetManager, appWidgetIds)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val appContext = context.applicationContext
        val app = appContext as? BetterHyundaiApp ?: return

        when (intent.action) {
            ACTION_SLIM_LOCK -> WidgetCommandRouter.dispatchCommand(
                appContext,
                VehicleCommand.LOCK,
                app.credentialStore.isBiometricRequiredForLock(),
            )

            ACTION_SLIM_UNLOCK -> WidgetCommandRouter.dispatchCommand(
                appContext,
                VehicleCommand.UNLOCK,
                requiresBiometric = true,
            )

            ACTION_SLIM_FLASH -> WidgetCommandRouter.dispatchCommand(
                appContext,
                VehicleCommand.HAZARD_LIGHTS,
                app.credentialStore.isBiometricRequiredForLock(),
            )

            ACTION_SLIM_SYNC -> WidgetCommandRouter.triggerCacheSync(this, appContext)
        }
    }

    companion object {
        const val ACTION_SLIM_LOCK = "${BuildConfig.APPLICATION_ID}.action.SLIM_WIDGET_LOCK"
        const val ACTION_SLIM_UNLOCK = "${BuildConfig.APPLICATION_ID}.action.SLIM_WIDGET_UNLOCK"
        const val ACTION_SLIM_FLASH = "${BuildConfig.APPLICATION_ID}.action.SLIM_WIDGET_FLASH"
        const val ACTION_SLIM_SYNC = "${BuildConfig.APPLICATION_ID}.action.SLIM_WIDGET_SYNC"

        private const val REQ_SLIM_LOCK = 4001
        private const val REQ_SLIM_UNLOCK = 4002
        private const val REQ_SLIM_FLASH = 4003
        private const val REQ_SLIM_SYNC = 4004

        fun updateAllWidgets(context: Context) {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext) ?: return
            val component = ComponentName(appContext, SlimControlWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isNotEmpty()) {
                updateWidgets(appContext, manager, ids)
            }
        }

        private fun actionPendingIntent(
            context: Context,
            requestCode: Int,
            action: String,
        ): PendingIntent {
            val intent = Intent(context, SlimControlWidgetProvider::class.java).apply {
                this.action = action
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }

        fun updateWidgets(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetIds: IntArray,
        ) {
            val lockPi = actionPendingIntent(context, REQ_SLIM_LOCK, ACTION_SLIM_LOCK)
            val unlockPi = actionPendingIntent(context, REQ_SLIM_UNLOCK, ACTION_SLIM_UNLOCK)
            val flashPi = actionPendingIntent(context, REQ_SLIM_FLASH, ACTION_SLIM_FLASH)
            val syncPi = actionPendingIntent(context, REQ_SLIM_SYNC, ACTION_SLIM_SYNC)

            for (appWidgetId in appWidgetIds) {
                val views = RemoteViews(context.packageName, R.layout.widget_slim_controls).apply {
                    setOnClickPendingIntent(R.id.btn_slim_lock, lockPi)
                    setOnClickPendingIntent(R.id.btn_slim_unlock, unlockPi)
                    setOnClickPendingIntent(R.id.btn_slim_flash, flashPi)
                    setOnClickPendingIntent(R.id.btn_slim_sync, syncPi)
                }
                appWidgetManager.updateAppWidget(appWidgetId, views)
            }
        }
    }
}
