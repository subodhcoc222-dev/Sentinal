package com.sentinel.console

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

class SentinelLiveService : Service() {

    companion object {
        const val CHANNEL_ID = "sentinel_live_link_channel"
        const val NOTIF_ID = 1001

        const val ACTION_LINK_RECOVERED = "com.sentinel.console.LINK_RECOVERED"
        const val ACTION_FORCE_SYNC = "com.sentinel.console.SERVICE_FORCE_SYNC"
        const val ACTION_REVIVE_SERVICE = "com.sentinel.console.REVIVE_SERVICE"

        // ESP32-safe adaptive intervals (strictly sequential, never concurrent)
        private const val FAST_RECOVER_MS = 2000L       // 2s fast reconnect if blip occurs
        private const val LIVE_COUNTDOWN_MS = 5000L     // 5s when Break / Bio / Debt / Alarm active
        private const val SCREEN_ON_IDLE_MS = 10_000L   // 10s when home screen is ON
        private const val SCREEN_OFF_ARP_MS = 25_000L   // 25s lightweight ARP warm-up when locked

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        @Volatile
        var isMainAppForeground: Boolean = false
            private set

        fun ensureRunning(context: Context, forceSync: Boolean = false) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, SentinelLiveService::class.java).apply {
                if (forceSync) action = ACTION_FORCE_SYNC
            }
            try {
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (_: Exception) {
            }
        }

        fun setMainAppForeground(context: Context, inForeground: Boolean) {
            isMainAppForeground = inForeground
            if (!inForeground) {
                // User left main app -> immediately sync home widgets and resume background loop
                ensureRunning(context, forceSync = true)
            }
        }
    }

    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var powerManager: PowerManager
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var boundWifiNetwork: Network? = null
    private var lastWifiHandle: Long = -1L
    private var wifiCallbackRegistered: Boolean = false
    private var screenReceiverRegistered: Boolean = false
    private var isScreenInteractive: Boolean = true
    private var wasLinkDown: Boolean = false

    private val syncLoopRunnable = Runnable {
        if (!isServiceRunning) return@Runnable
        triggerBackgroundSyncCycle(forceConfig = false, isRecoveryBurst = wasLinkDown)
    }

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    isScreenInteractive = true
                    bindCurrentWifiProcess()
                    // Instant 0-second refresh on phone unlock so widgets & ARP are warm immediately
                    if (!isMainAppForeground && boundWifiNetwork != null) {
                        scheduleSyncCycle(0L)
                    }
                }
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenInteractive = false
                    if (!isMainAppForeground && boundWifiNetwork != null) {
                        scheduleSyncCycle(SCREEN_OFF_ARP_MS)
                    }
                }
            }
        }
    }

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mainHandler.post {
                handleWifiReady(network)
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            mainHandler.post {
                handleWifiReady(network)
            }
        }

        override fun onLost(network: Network) {
            mainHandler.post {
                if (boundWifiNetwork == network) {
                    boundWifiNetwork = null
                    lastWifiHandle = -1L
                    wasLinkDown = true
                    connectivityManager.bindProcessToNetwork(null)
                    mainHandler.removeCallbacks(syncLoopRunnable)

                    // Only mark offline if no alternate Wi-Fi network is active
                    val fallbackWifi = SentinelNetClient.findActiveWifiNetwork(applicationContext)
                    if (fallbackWifi != null) {
                        handleWifiReady(fallbackWifi)
                    } else {
                        SentinelWidgetStore.markOfflineHard(applicationContext)
                        SentinelWidgetEngine.updateAllWidgetsFromCache(applicationContext)
                        updateNotification("Waiting for Home Wi-Fi / Hotspot")
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true

        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        isScreenInteractive = powerManager.isInteractive

        createNotificationChannel()
        promoteToForeground("Sentinel Live Link Active")

        registerWifiCallback()
        registerScreenReceiver()
        bindCurrentWifiProcess()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isServiceRunning = true
        promoteToForeground(buildCompactNotifText(SentinelWidgetStore.loadSnapshot(applicationContext)))

        bindCurrentWifiProcess()
        val force = intent?.action == ACTION_FORCE_SYNC
        if (!isMainAppForeground) {
            scheduleSyncCycle(if (force) 100L else 350L)
        } else {
            // Main App WebView is actively polling every 750ms; keep loop paused to protect ESP32
            scheduleSyncCycle(SCREEN_OFF_ARP_MS)
        }

        // START_STICKY guarantees Android recreates the service if memory pressure ever kills it
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Survive multitasking "Close All / Clear All" by scheduling an immediate 1.5s revive broadcast
        scheduleSelfReviveAlarm(1500L)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteToForeground(statusLine: String) {
        val notif = buildNotification(statusLine)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(
                    this,
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Exception) {
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Sentinel 24/7 Live Link",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "Keeps Sentinel console and home widgets continuously synced over Wi-Fi"
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_SECRET
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(statusLine: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            901,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_shield_badge)
            .setContentTitle("Sentinel Guard")
            .setContentText(statusLine)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pi)
            .build()
    }

    private fun updateNotification(statusLine: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(statusLine))
        } catch (_: Exception) {
        }
    }

    private fun buildCompactNotifText(snap: SentinelSnapshot): String {
        if (!snap.hasData) return "Connecting to Sentinel..."
        if (!snap.online) return "Reconnecting to Wi-Fi..."
        return when {
            snap.pcPenSec > 0L -> "Study Debt • ${SentinelWidgetStore.formatMMSS(snap.activeCountdownRemSec())}"
            snap.bioActive -> "Bio Pass • ${SentinelWidgetStore.formatMMSS(snap.activeCountdownRemSec())}"
            snap.state == "ALARM_TRIGGERED" -> "ALARM ACTIVE • Return to Desk"
            snap.state == "ON_BREAK" -> "On Break • ${SentinelWidgetStore.formatMMSS(snap.activeCountdownRemSec())}"
            snap.slotIdx >= 0 -> "Slot ${snap.slotIdx + 1} Active • Connected"
            else -> "Standby • Connected (${snap.host})"
        }
    }

    private fun registerWifiCallback() {
        if (wifiCallbackRegistered) return
        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                // Critical: remove NET_CAPABILITY_INTERNET so offline SENTINEL-OFFLINE AP binds too
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            connectivityManager.registerNetworkCallback(req, wifiCallback)
            wifiCallbackRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(
                this,
                screenStateReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            screenReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun bindCurrentWifiProcess() {
        val wifiNet = SentinelNetClient.findActiveWifiNetwork(applicationContext)
        if (wifiNet != null) {
            boundWifiNetwork = wifiNet
            lastWifiHandle = wifiNet.networkHandle
            try {
                connectivityManager.bindProcessToNetwork(wifiNet)
            } catch (_: Exception) {
            }
        }
    }

    private fun handleWifiReady(network: Network) {
        val isNewWifi = network.networkHandle != lastWifiHandle
        lastWifiHandle = network.networkHandle
        boundWifiNetwork = network

        try {
            connectivityManager.bindProcessToNetwork(network)
        } catch (_: Exception) {
        }

        if (isNewWifi || wasLinkDown) {
            // Returning home or recovering from blip: immediately sync & wake MainApp + Widgets
            broadcastLinkRecovered()
            if (!isMainAppForeground) {
                scheduleSyncCycle(150L)
            }
        }
    }

    private fun broadcastLinkRecovered() {
        try {
            val i = Intent(ACTION_LINK_RECOVERED).apply {
                setPackage(packageName)
            }
            sendBroadcast(i)
        } catch (_: Exception) {
        }
    }

    private fun scheduleSyncCycle(delayMs: Long) {
        mainHandler.removeCallbacks(syncLoopRunnable)
        if (isServiceRunning) {
            mainHandler.postDelayed(syncLoopRunnable, delayMs)
        }
    }

    private fun triggerBackgroundSyncCycle(forceConfig: Boolean, isRecoveryBurst: Boolean) {
        // When MainApp WebView is open in foreground, do NOT compete with WebView's 750ms polling
        if (isMainAppForeground) {
            scheduleSyncCycle(SCREEN_OFF_ARP_MS)
            return
        }

        val wifiNet = boundWifiNetwork ?: SentinelNetClient.findActiveWifiNetwork(applicationContext)
        if (wifiNet == null) {
            wasLinkDown = true
            return
        }
        boundWifiNetwork = wifiNet
        try {
            connectivityManager.bindProcessToNetwork(wifiNet)
        } catch (_: Exception) {
        }

        SentinelNetClient.executor.execute {
            val ok = SentinelNetClient.syncNowBlocking(
                context = applicationContext,
                forceConfig = forceConfig,
                allowRetry = true
            )
            val snap = SentinelWidgetStore.loadSnapshot(applicationContext)

            mainHandler.post {
                if (!isServiceRunning) return@post

                SentinelWidgetEngine.updateAllWidgetsFromCache(applicationContext)
                updateNotification(buildCompactNotifText(snap))

                if (ok) {
                    if (wasLinkDown) {
                        wasLinkDown = false
                        broadcastLinkRecovered()
                    }
                    val nextDelay = when {
                        !isScreenInteractive -> SCREEN_OFF_ARP_MS
                        snap.isLiveCountdownMode() || snap.state == "ALARM_TRIGGERED" -> LIVE_COUNTDOWN_MS
                        else -> SCREEN_ON_IDLE_MS
                    }
                    scheduleSyncCycle(nextDelay)
                } else {
                    wasLinkDown = true
                    // Wi-Fi is still connected: auto-recover fast (2s when screen ON, 10s when locked)
                    val retryDelay = if (isScreenInteractive || isRecoveryBurst) {
                        FAST_RECOVER_MS
                    } else {
                        10_000L
                    }
                    scheduleSyncCycle(retryDelay)
                }
            }
        }
    }

    private fun scheduleSelfReviveAlarm(delayMs: Long) {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(applicationContext, SentinelBootReceiver::class.java).apply {
                action = ACTION_REVIVE_SERVICE
            }
            val pi = PendingIntent.getBroadcast(
                applicationContext,
                909,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + delayMs, pi)
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        isServiceRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        if (wifiCallbackRegistered) {
            try {
                connectivityManager.unregisterNetworkCallback(wifiCallback)
            } catch (_: Exception) {
            }
            wifiCallbackRegistered = false
        }
        if (screenReceiverRegistered) {
            try {
                unregisterReceiver(screenStateReceiver)
            } catch (_: Exception) {
            }
            screenReceiverRegistered = false
        }
        // Auto-revive if killed unexpectedly while widgets exist
        if (SentinelWidgetEngine.hasAnyActiveWidgets(applicationContext)) {
            scheduleSelfReviveAlarm(2000L)
        }
        super.onDestroy()
    }
}
