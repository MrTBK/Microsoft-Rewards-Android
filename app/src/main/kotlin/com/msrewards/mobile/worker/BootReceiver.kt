package com.msrewards.mobile.worker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.msrewards.mobile.data.storage.SecureSessionStore

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val vault = SecureSessionStore(context.applicationContext).loadVault()
            if (vault.schedule.enabled) {
                DailyScheduleHelper.applySchedule(context.applicationContext, vault.schedule)
            }
        }
    }
}
