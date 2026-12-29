package com.msrewards.mobile.worker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import com.msrewards.mobile.data.model.LogLevel
import com.msrewards.mobile.data.storage.SecureSessionStore

class DailyAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_DAILY_AUTO_RUN) return
        val appContext = context.applicationContext
        val vault = SecureSessionStore(appContext).loadVault()

        // Always re-schedule the next day's alarm immediately
        if (vault.schedule.enabled) {
            DailyScheduleHelper.applySchedule(appContext, vault.schedule)
        }

        val runnable = vault.accounts.filter { it.session.hasWebSession }
        if (runnable.isEmpty()) return

        RewardsRunManager.ensureInitialized(appContext)
        RewardsRunManager.appendLog(LogLevel.INFO, "SCHEDULE", "Daily auto-start triggered (${runnable.size} account(s))")

        val input = Data.Builder()
            .putBoolean(RewardsRunManager.KEY_RUN_ALL, true)
            .build()
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = OneTimeWorkRequestBuilder<RewardsRunWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(constraints)
            .setInputData(input)
            .build()

        WorkManager.getInstance(appContext)
            .enqueueUniqueWork(RewardsRunManager.UNIQUE_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    companion object {
        const val ACTION_DAILY_AUTO_RUN = "com.msrewards.mobile.ACTION_DAILY_AUTO_RUN"
    }
}
