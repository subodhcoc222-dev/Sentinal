package com.sentinel.console

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.os.Bundle

class CommandWidgetProvider : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action == SentinelWidgetEngine.ACTION_REFRESH ||
            action == SentinelWidgetEngine.ACTION_BIO_TAP ||
            action == SentinelWidgetEngine.ACTION_MIST_TOGGLE ||
            action == SentinelWidgetEngine.ACTION_CANCEL_BIO_CONFIRM ||
            action == SentinelWidgetEngine.ACTION_AUTO_TICK
        ) {
            val pendingResult = goAsync()
            if (pendingResult != null) {
                SentinelWidgetEngine.handleBroadcastAction(context, action, pendingResult)
            } else {
                SentinelWidgetEngine.refreshAllAsync(context, forceConfig = false)
            }
            return
        }
        super.onReceive(context, intent)
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        SentinelWidgetEngine.updateAllWidgetsFromCache(context)
        val pendingResult = goAsync()
        if (pendingResult != null) {
            SentinelWidgetEngine.handleBroadcastAction(
                context,
                SentinelWidgetEngine.ACTION_REFRESH,
                pendingResult
            )
        } else {
            SentinelWidgetEngine.refreshAllAsync(context, forceConfig = true)
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        SentinelWidgetEngine.updateAllWidgetsFromCache(context)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        SentinelWidgetEngine.scheduleSmartTick(
            context,
            SentinelWidgetStore.loadSnapshot(context)
        )
    }
}
