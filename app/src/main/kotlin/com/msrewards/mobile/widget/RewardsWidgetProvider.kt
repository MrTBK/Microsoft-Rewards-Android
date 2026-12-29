package com.msrewards.mobile.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.msrewards.mobile.MainActivity
import com.msrewards.mobile.R
import com.msrewards.mobile.data.storage.SecureSessionStore
import com.msrewards.mobile.worker.RewardsRunManager

class RewardsWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (appWidgetId in appWidgetIds) {
            updateWidget(context, appWidgetManager, appWidgetId)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_WIDGET_RUN_NOW) {
            RewardsRunManager.ensureInitialized(context.applicationContext)
            RewardsRunManager.startRun(context.applicationContext)
        }
    }

    companion object {
        const val ACTION_WIDGET_RUN_NOW = "com.msrewards.mobile.ACTION_WIDGET_RUN_NOW"

        fun requestUpdate(context: Context) {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext)
            val ids = manager.getAppWidgetIds(ComponentName(appContext, RewardsWidgetProvider::class.java))
            for (id in ids) {
                updateWidget(appContext, manager, id)
            }
        }

        private fun updateWidget(context: Context, manager: AppWidgetManager, appWidgetId: Int) {
            val vault = SecureSessionStore(context).loadVault()
            val active = vault.accounts.firstOrNull { it.id == vault.activeAccountId } ?: vault.accounts.firstOrNull()
            val views = RemoteViews(context.packageName, R.layout.widget_rewards)

            if (active != null) {
                views.setTextViewText(R.id.widget_account, active.displayName)
                views.setTextViewText(R.id.widget_points, "%,d pts".format(active.summary.points))
                val today = if (active.summary.todayPoints > 0) {
                    active.summary.todayPoints
                } else {
                    active.summary.desktopEarned + active.summary.mobileEarned
                }
                views.setTextViewText(
                    R.id.widget_meta,
                    "Today: $today pts • Streak: ${active.summary.streakCount}d"
                )
            } else {
                views.setTextViewText(R.id.widget_account, "Microsoft Rewards")
                views.setTextViewText(R.id.widget_points, "Tap to Sign In")
                views.setTextViewText(R.id.widget_meta, "Built by tbk")
            }

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPending = PendingIntent.getActivity(
                context,
                10,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, openPending)

            val runIntent = Intent(context, RewardsWidgetProvider::class.java).apply {
                action = ACTION_WIDGET_RUN_NOW
            }
            val runPending = PendingIntent.getBroadcast(
                context,
                11,
                runIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_run_btn, runPending)

            manager.updateAppWidget(appWidgetId, views)
        }
    }
}
