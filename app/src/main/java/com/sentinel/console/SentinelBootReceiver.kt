package com.sentinel.console

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class SentinelBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == SentinelLiveService.ACTION_REVIVE_SERVICE
        ) {
            SentinelLiveService.ensureRunning(context.applicationContext)
        }
    }
}
