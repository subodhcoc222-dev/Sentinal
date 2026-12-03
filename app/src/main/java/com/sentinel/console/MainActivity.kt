package com.sentinel.console

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    companion object {
        // Strictly whitelisted local ESP32 endpoints only
        private const val HOST_MAIN = "192.168.1.222"
        private const val HOST_BACKUP = "192.168.4.1"
        private const val URL_MAIN = "http://192.168.1.222/"
        private const val URL_BACKUP = "http://192.168.4.1/"
        private val ALLOWED_HOSTS = setOf(HOST_MAIN, HOST_BACKUP)

        private const val PREFS_NAME = "sentinel_console_prefs"
        private const val KEY_MODE = "active_endpoint_mode"
        private const val MODE_MAIN = "MAIN"
        private const val MODE_BACKUP = "BACKUP"

        // ESP32-safe timing constants (strictly sequential, never concurrent)
        private const val RETRY_INTERVAL_MS = 2000L
        private const val PROBE_TIMEOUT_MS = 2000
        private const val RESUME_PROBE_TIMEOUT_MS = 1500
        private const val BG_KEEPALIVE_INTERVAL_MS = 25_000L
        private const val BG_KEEPALIVE_TIMEOUT_MS = 1500
        private const val PAGE_LOAD_WATCHDOG_MS = 12_000L
    }

    private lateinit var rootLayout: LinearLayout
    private lateinit var topBarContainer: LinearLayout
    private lateinit var webViewContainer: FrameLayout
    private lateinit var offlineOverlay: LinearLayout
    private lateinit var statusDot: View
    private lateinit var modeSwitcherContainer: LinearLayout
    private lateinit var btnMainWifi: TextView
    private lateinit var btnBackupHotspot: TextView
    private lateinit var btnReload: ImageButton
    private lateinit var loadProgressBar: ProgressBar
    private lateinit var txtOfflineTitle: TextView
    private lateinit var txtOfflineTarget: TextView
    private lateinit var txtRetryCounter: TextView
    private lateinit var txtOfflineHint: TextView
    private lateinit var btnRetryNow: TextView
    private lateinit var btnSwitchAlternate: TextView

    private lateinit var connectivityManager: ConnectivityManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val probeExecutor = Executors.newSingleThreadExecutor()

    private var webView: WebView? = null
    private var activeMode: String = MODE_MAIN
    private var manualModeOverride: Boolean = false
    private var mainFrameErrorActive: Boolean = false
    private var isDashboardReady: Boolean = false
    private var isInForeground: Boolean = false
    private var clearHttpCacheOnNextLoad: Boolean = false
    private var lastBackPressMs: Long = 0L

    @Volatile
    private var boundWifiNetwork: Network? = null
    private var lastObservedNetworkHandle: Long = -1L
    private var wifiCallbackRegistered: Boolean = false

    // Strict single-flight guard so ESP32 synchronous WebServer is NEVER hit concurrently
    private val probeInFlight = AtomicBoolean(false)
    private val retryLoopActive = AtomicBoolean(false)
    private val retryAttemptCount = AtomicInteger(0)
    private val bgKeepAliveActive = AtomicBoolean(false)

    private val retryLoopRunnable = Runnable {
        if (!retryLoopActive.get() || isFinishing || isDestroyed) return@Runnable
        runSequentialRetryProbe()
    }

    private val bgKeepAliveRunnable = Runnable {
        if (!bgKeepAliveActive.get() || isInForeground || isFinishing || isDestroyed) return@Runnable
        runBackgroundArpKeepAliveProbe()
    }

    private val pageLoadWatchdogRunnable = Runnable {
        if (!isInForeground || isFinishing || isDestroyed) return@Runnable
        if (!isDashboardReady && offlineOverlay.visibility != View.VISIBLE) {
            mainFrameErrorActive = true
            webView?.stopLoading()
            loadProgressBar.visibility = View.GONE
            showConnectingOverlay("Sentinel Timed Out — Reconnecting...")
            startRetryLoop(immediate = false, resetCounter = true)
        }
    }

    private val wifiNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mainHandler.post {
                handleWifiConnectedOrUpdated(network, null)
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            mainHandler.post {
                handleWifiConnectedOrUpdated(network, linkProperties)
            }
        }

        override fun onLost(network: Network) {
            mainHandler.post {
                if (boundWifiNetwork == network) {
                    boundWifiNetwork = null
                    lastObservedNetworkHandle = -1L
                    connectivityManager.bindProcessToNetwork(null)
                    stopBackgroundArpKeepAlive()
                    setStatusIndicator(StatusState.OFFLINE)

                    // Update home screen widgets to Offline state immediately without firing network calls
                    SentinelWidgetStore.markOffline(applicationContext)
                    SentinelWidgetEngine.updateAllWidgetsFromCache(applicationContext)

                    if (isInForeground && !isDashboardReady) {
                        txtRetryCounter.text = "Waiting for Wi-Fi / SENTINEL-OFFLINE..."
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        bindViews()
        setupSystemBarsAndInsets()
        styleDynamicControls()

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        activeMode = prefs.getString(KEY_MODE, MODE_MAIN) ?: MODE_MAIN

        setupListeners()
        setupBackNavigation()

        // 1. Register TRANSPORT_WIFI (with NET_CAPABILITY_INTERNET removed for offline AP support)
        registerWifiBindingCallback()
        bindCurrentWifiImmediately(autoDetectEndpoint = true)
        updateModeUi()

        // 2. Build hardened WebView
        createAndAttachWebView()

        // 3. Begin with clean dark overlay + sequential /api/status pre-flight probe
        showConnectingOverlay("Connecting to Sentinel...")
        startRetryLoop(immediate = true, resetCounter = true)
    }

    override fun onResume() {
        super.onResume()
        isInForeground = true
        webView?.onResume()

        // Stop background 25s ARP keep-alive immediately (foreground page polls every 750ms itself)
        stopBackgroundArpKeepAlive()

        // Re-lock process strictly to Wi-Fi after screen unlock / app switch
        bindCurrentWifiImmediately(autoDetectEndpoint = !manualModeOverride)

        val wv = webView
        val currentUri = wv?.url?.let { Uri.parse(it) }
        val onExpectedDashboard = wv != null &&
            isDashboardReady &&
            !mainFrameErrorActive &&
            offlineOverlay.visibility != View.VISIBLE &&
            currentUri != null &&
            isAllowedUri(currentUri) &&
            currentUri.host == activeHost()

        if (onExpectedDashboard) {
            // Quick 1.5s health verification: if healthy, resume live JS WITHOUT reloading or wiping sessionStorage
            verifyDashboardHealthOnResume()
        } else if (!retryLoopActive.get()) {
            showConnectingOverlay("Connecting to Sentinel...")
            startRetryLoop(immediate = true, resetCounter = true)
        } else {
            // Retry loop already running: nudge immediately on unlock
            mainHandler.removeCallbacks(retryLoopRunnable)
            mainHandler.post(retryLoopRunnable)
        }
    }

    override fun onPause() {
        super.onPause()
        isInForeground = false
        webView?.onPause()
        cancelPageLoadWatchdog()

        // Pause aggressive 2s foreground retry loop while app is not visible
        if (retryLoopActive.get()) {
            mainHandler.removeCallbacks(retryLoopRunnable)
        }

        // Sync home screen widgets immediately as user returns to launcher + start 25s ARP keep-alive
        if (boundWifiNetwork != null) {
            SentinelWidgetEngine.refreshAllAsync(applicationContext, forceConfig = false)
            startBackgroundArpKeepAlive()
        }
    }

    private fun bindViews() {
        rootLayout = findViewById(R.id.rootLayout)
        topBarContainer = findViewById(R.id.topBarContainer)
        webViewContainer = findViewById(R.id.webViewContainer)
        offlineOverlay = findViewById(R.id.offlineOverlay)
        statusDot = findViewById(R.id.statusDot)
        modeSwitcherContainer = findViewById(R.id.modeSwitcherContainer)
        btnMainWifi = findViewById(R.id.btnMainWifi)
        btnBackupHotspot = findViewById(R.id.btnBackupHotspot)
        btnReload = findViewById(R.id.btnReload)
        loadProgressBar = findViewById(R.id.loadProgressBar)
        txtOfflineTitle = findViewById(R.id.txtOfflineTitle)
        txtOfflineTarget = findViewById(R.id.txtOfflineTarget)
        txtRetryCounter = findViewById(R.id.txtRetryCounter)
        txtOfflineHint = findViewById(R.id.txtOfflineHint)
        btnRetryNow = findViewById(R.id.btnRetryNow)
        btnSwitchAlternate = findViewById(R.id.btnSwitchAlternate)
    }

    private fun setupSystemBarsAndInsets() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { _, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            topBarContainer.setPadding(0, sysBars.top, 0, 0)
            rootLayout.setPadding(sysBars.left, 0, sysBars.right, max(sysBars.bottom, ime.bottom))
            insets
        }
    }

    private fun styleDynamicControls() {
        modeSwitcherContainer.background = roundedRect("#111C31", "#1E293B", 18f, 1)
        btnRetryNow.background = roundedRect("#38BDF8", "#38BDF8", 10f, 0)
        btnSwitchAlternate.background = roundedRect("#111C31", "#334155", 10f, 1)
        setStatusIndicator(StatusState.CONNECTING)
    }

    private fun setupListeners() {
        btnMainWifi.setOnClickListener {
            manualModeOverride = true
            if (activeMode != MODE_MAIN) {
                switchMode(MODE_MAIN, savePreference = true, triggerReconnect = true)
            } else {
                forceReload()
            }
        }

        btnBackupHotspot.setOnClickListener {
            manualModeOverride = true
            if (activeMode != MODE_BACKUP) {
                switchMode(MODE_BACKUP, savePreference = true, triggerReconnect = true)
            } else {
                forceReload()
            }
        }

        btnReload.setOnClickListener {
            forceReload()
        }

        btnRetryNow.setOnClickListener {
            bindCurrentWifiImmediately(autoDetectEndpoint = false)
            mainHandler.removeCallbacks(retryLoopRunnable)
            retryLoopActive.set(true)
            runSequentialRetryProbe()
        }

        btnSwitchAlternate.setOnClickListener {
            manualModeOverride = true
            val alternate = if (activeMode == MODE_MAIN) MODE_BACKUP else MODE_MAIN
            switchMode(alternate, savePreference = true, triggerReconnect = true)
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                if (wv != null && wv.canGoBack() && offlineOverlay.visibility != View.VISIBLE) {
                    wv.goBack()
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 2000L) {
                    finish()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(
                        this@MainActivity,
                        "Press back again to close Sentinel",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })
    }

    // --- 1. STRICT TRANSPORT_WIFI BINDING (INCLUDING OFFLINE ESP32 HOTSPOT) ---

    private fun registerWifiBindingCallback() {
        if (wifiCallbackRegistered) return
        try {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                // Critical: remove NET_CAPABILITY_INTERNET so offline AP (192.168.4.1) also binds
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            connectivityManager.registerNetworkCallback(request, wifiNetworkCallback)
            wifiCallbackRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun bindCurrentWifiImmediately(autoDetectEndpoint: Boolean) {
        val wifiNet = findActiveWifiNetwork()
        if (wifiNet != null) {
            boundWifiNetwork = wifiNet
            lastObservedNetworkHandle = wifiNet.networkHandle
            connectivityManager.bindProcessToNetwork(wifiNet)
            if (autoDetectEndpoint) {
                val lp = connectivityManager.getLinkProperties(wifiNet)
                autoDetectEndpointFromLink(lp, triggerReconnectIfChanged = false)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun findActiveWifiNetwork(): Network? {
        val active = connectivityManager.activeNetwork
        if (active != null) {
            val caps = connectivityManager.getNetworkCapabilities(active)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return active
            }
        }
        return connectivityManager.allNetworks.firstOrNull { net ->
            val caps = connectivityManager.getNetworkCapabilities(net)
            caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
    }

    private fun handleWifiConnectedOrUpdated(network: Network, suppliedLp: LinkProperties?) {
        val handle = network.networkHandle
        val isNewWifiSession = handle != lastObservedNetworkHandle
        lastObservedNetworkHandle = handle

        boundWifiNetwork = network
        connectivityManager.bindProcessToNetwork(network)

        if (isNewWifiSession) {
            manualModeOverride = false
        }

        val lp = suppliedLp ?: connectivityManager.getLinkProperties(network)
        val endpointSwitched = if (!manualModeOverride) {
            autoDetectEndpointFromLink(lp, triggerReconnectIfChanged = isInForeground)
        } else {
            false
        }

        if (isInForeground) {
            if (endpointSwitched) return

            if (isNewWifiSession) {
                // Returning home or switching routers: automatically probe & load/resume
                if (!isDashboardReady || offlineOverlay.visibility == View.VISIBLE) {
                    showConnectingOverlay("Wi-Fi Connected — Syncing Sentinel...")
                    startRetryLoop(immediate = true, resetCounter = true)
                } else {
                    verifyDashboardHealthOnResume()
                }
            } else if (retryLoopActive.get()) {
                // Already waiting for Sentinel: nudge probe right away
                mainHandler.removeCallbacks(retryLoopRunnable)
                mainHandler.post(retryLoopRunnable)
            }
        } else {
            // App running in background: wake up home screen widgets & resume 25s ARP warm-up
            if (isNewWifiSession) {
                SentinelWidgetEngine.refreshAllAsync(applicationContext, forceConfig = false)
            }
            startBackgroundArpKeepAlive()
        }
    }

    private fun autoDetectEndpointFromLink(
        lp: LinkProperties?,
        triggerReconnectIfChanged: Boolean
    ): Boolean {
        if (lp == null) return false

        val isOfflineApSubnet = lp.linkAddresses.any { addr ->
            val ip = addr.address?.hostAddress ?: ""
            ip.startsWith("192.168.4.")
        } || lp.routes.any { route ->
            route.gateway?.hostAddress == HOST_BACKUP
        }

        val targetMode = if (isOfflineApSubnet) MODE_BACKUP else MODE_MAIN
        if (targetMode != activeMode) {
            switchMode(targetMode, savePreference = true, triggerReconnect = triggerReconnectIfChanged)
            return true
        }
        return false
    }

    private fun switchMode(newMode: String, savePreference: Boolean, triggerReconnect: Boolean) {
        activeMode = newMode
        if (savePreference) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_MODE, activeMode)
                .apply()
        }
        updateModeUi()
        if (triggerReconnect) {
            isDashboardReady = false
            mainFrameErrorActive = false
            cancelPageLoadWatchdog()
            showConnectingOverlay("Connecting to Sentinel...")
            startRetryLoop(immediate = true, resetCounter = true)
        }
    }

    private fun activeHost(): String = if (activeMode == MODE_MAIN) HOST_MAIN else HOST_BACKUP
    private fun activeBaseUrl(): String = if (activeMode == MODE_MAIN) URL_MAIN else URL_BACKUP

    private fun updateModeUi() {
        val mainSelected = activeMode == MODE_MAIN

        btnMainWifi.background = if (mainSelected) {
            roundedRect("#1D4ED8", "#38BDF8", 14f, 1)
        } else {
            null
        }
        btnMainWifi.setTextColor(Color.parseColor(if (mainSelected) "#FFFFFF" else "#94A3B8"))

        btnBackupHotspot.background = if (!mainSelected) {
            roundedRect("#0F766E", "#10B981", 14f, 1)
        } else {
            null
        }
        btnBackupHotspot.setTextColor(Color.parseColor(if (!mainSelected) "#FFFFFF" else "#94A3B8"))

        if (mainSelected) {
            txtOfflineTarget.text = "http://192.168.1.222"
            txtOfflineHint.text =
                "Locked to Wi-Fi (4G/5G bypassed). Dashboard opens automatically as soon as Sentinel responds."
            btnSwitchAlternate.text = "SWITCH TO HOTSPOT (192.168.4.1)"
        } else {
            txtOfflineTarget.text = "http://192.168.4.1"
            txtOfflineHint.text =
                "Locked to SENTINEL-OFFLINE Hotspot. Dashboard opens automatically as soon as Sentinel responds."
            btnSwitchAlternate.text = "SWITCH TO WI-FI (192.168.1.222)"
        }
    }

    // --- 2. ZERO-ERROR-PAGE SEQUENTIAL AUTO-RETRY ENGINE (MAX 1 PROBE, 2s GAP) ---

    private fun showConnectingOverlay(title: String) {
        txtOfflineTitle.text = title
        updateModeUi()
        updateRetryCounterText()
        offlineOverlay.visibility = View.VISIBLE
        setStatusIndicator(StatusState.CONNECTING)
    }

    private fun updateRetryCounterText() {
        val count = retryAttemptCount.get()
        txtRetryCounter.text = when {
            boundWifiNetwork == null && findActiveWifiNetwork() == null ->
                "Waiting for Wi-Fi / SENTINEL-OFFLINE..."
            count <= 0 -> "Probing /api/status..."
            else -> "Attempt #$count • Auto-retrying every 2s"
        }
    }

    private fun startRetryLoop(immediate: Boolean, resetCounter: Boolean) {
        mainHandler.removeCallbacks(retryLoopRunnable)
        if (resetCounter) {
            retryAttemptCount.set(0)
        }
        retryLoopActive.set(true)
        updateRetryCounterText()
        if (immediate) {
            mainHandler.post(retryLoopRunnable)
        } else {
            mainHandler.postDelayed(retryLoopRunnable, RETRY_INTERVAL_MS)
        }
    }

    private fun stopRetryLoop() {
        retryLoopActive.set(false)
        mainHandler.removeCallbacks(retryLoopRunnable)
    }

    private fun runSequentialRetryProbe() {
        if (!retryLoopActive.get() || !isInForeground || isFinishing || isDestroyed) return

        // Enforce strictly max 1 probe in flight at any time
        if (!probeInFlight.compareAndSet(false, true)) {
            mainHandler.removeCallbacks(retryLoopRunnable)
            mainHandler.postDelayed(retryLoopRunnable, RETRY_INTERVAL_MS)
            return
        }

        val targetHost = activeHost()
        val wifiNet = boundWifiNetwork ?: findActiveWifiNetwork()

        if (wifiNet == null) {
            probeInFlight.set(false)
            setStatusIndicator(StatusState.OFFLINE)
            txtRetryCounter.text = "Waiting for Wi-Fi / SENTINEL-OFFLINE..."
            if (retryLoopActive.get() && isInForeground) {
                mainHandler.removeCallbacks(retryLoopRunnable)
                mainHandler.postDelayed(retryLoopRunnable, RETRY_INTERVAL_MS)
            }
            return
        }

        val attempt = retryAttemptCount.incrementAndGet()
        txtRetryCounter.text = "Attempt #$attempt • Probing /api/status..."
        setStatusIndicator(StatusState.CONNECTING)

        probeExecutor.execute {
            val reachable = try {
                probeHttpStatus200(wifiNet, "http://$targetHost/api/status", PROBE_TIMEOUT_MS)
            } catch (_: Exception) {
                false
            } finally {
                probeInFlight.set(false)
            }

            if (isFinishing || isDestroyed) return@execute

            mainHandler.post {
                if (reachable && activeHost() == targetHost) {
                    stopRetryLoop()
                    val shouldClearCache = clearHttpCacheOnNextLoad
                    clearHttpCacheOnNextLoad = false
                    loadActiveEndpointIntoWebView(clearHttpCache = shouldClearCache)
                } else if (retryLoopActive.get() && isInForeground) {
                    updateRetryCounterText()
                    // Minimum full 2-second gap AFTER current probe completes
                    mainHandler.removeCallbacks(retryLoopRunnable)
                    mainHandler.postDelayed(retryLoopRunnable, RETRY_INTERVAL_MS)
                }
            }
        }
    }

    // --- 3. INSTANT ON-RESUME HEALTH CHECK (NO RELOAD IF HEALTHY) ---

    private fun verifyDashboardHealthOnResume() {
        val targetHost = activeHost()
        val wifiNet = boundWifiNetwork ?: findActiveWifiNetwork()

        if (wifiNet == null) {
            isDashboardReady = false
            showConnectingOverlay("Wi-Fi Lost — Reconnecting...")
            startRetryLoop(immediate = false, resetCounter = true)
            return
        }

        if (!probeInFlight.compareAndSet(false, true)) return

        setStatusIndicator(StatusState.CONNECTING)

        probeExecutor.execute {
            val healthy = try {
                probeHttpStatus200(wifiNet, "http://$targetHost/api/status", RESUME_PROBE_TIMEOUT_MS)
            } catch (_: Exception) {
                false
            } finally {
                probeInFlight.set(false)
            }

            if (isFinishing || isDestroyed) return@execute

            mainHandler.post {
                if (!isInForeground || activeHost() != targetHost) return@post

                if (healthy && isDashboardReady && !mainFrameErrorActive) {
                    // Instant live radar resume without wiping Admin Vault sessionStorage
                    setStatusIndicator(StatusState.ONLINE)
                    webView?.evaluateJavascript(
                        "(function(){ if(typeof fetchStatus==='function'){ try{ isFetching=false; }catch(e){} fetchStatus(); } })();",
                        null
                    )
                } else {
                    // Stale/broken connection -> kick off clean auto-retry loop
                    isDashboardReady = false
                    showConnectingOverlay("Connecting to Sentinel...")
                    startRetryLoop(immediate = false, resetCounter = true)
                }
            }
        }
    }

    // --- 4. LIGHTWEIGHT 25-SECOND BACKGROUND ARP KEEP-ALIVE ---

    private fun startBackgroundArpKeepAlive() {
        if (isInForeground || boundWifiNetwork == null) return
        bgKeepAliveActive.set(true)
        mainHandler.removeCallbacks(bgKeepAliveRunnable)
        mainHandler.postDelayed(bgKeepAliveRunnable, BG_KEEPALIVE_INTERVAL_MS)
    }

    private fun stopBackgroundArpKeepAlive() {
        bgKeepAliveActive.set(false)
        mainHandler.removeCallbacks(bgKeepAliveRunnable)
    }

    private fun runBackgroundArpKeepAliveProbe() {
        val wifiNet = boundWifiNetwork
        if (!bgKeepAliveActive.get() || isInForeground || wifiNet == null) {
            stopBackgroundArpKeepAlive()
            return
        }

        if (!probeInFlight.compareAndSet(false, true)) {
            if (bgKeepAliveActive.get() && !isInForeground) {
                mainHandler.postDelayed(bgKeepAliveRunnable, BG_KEEPALIVE_INTERVAL_MS)
            }
            return
        }

        val targetHost = activeHost()

        probeExecutor.execute {
            try {
                // Single tiny GET /api/status to keep phone <-> router ARP table warm
                probeHttpStatus200(wifiNet, "http://$targetHost/api/status", BG_KEEPALIVE_TIMEOUT_MS)
            } catch (_: Exception) {
            } finally {
                probeInFlight.set(false)
            }

            if (!isFinishing && !isDestroyed) {
                mainHandler.post {
                    if (bgKeepAliveActive.get() && !isInForeground && boundWifiNetwork != null) {
                        mainHandler.removeCallbacks(bgKeepAliveRunnable)
                        mainHandler.postDelayed(bgKeepAliveRunnable, BG_KEEPALIVE_INTERVAL_MS)
                    }
                }
            }
        }
    }

    private fun probeHttpStatus200(wifiNet: Network, urlString: String, timeoutMs: Int): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlString)
            conn = (wifiNet.openConnection(url) as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("Connection", "close")
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            // Drain & close response body cleanly so ESP32 synchronous WebServer frees the socket immediately
            try {
                val stream = if (code in 200..399) conn.inputStream else conn.errorStream
                stream?.use { input ->
                    val buffer = ByteArray(256)
                    while (input.read(buffer) != -1) {
                        // Drain body
                    }
                }
            } catch (_: Exception) {
            }
            code == 200
        } catch (_: Exception) {
            false
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    // --- 5. HARDENED WEBVIEW (ETAG CACHE + SESSIONSTORAGE + STRICT 2-IP WHITELIST) ---

    @SuppressLint("SetJavaScriptEnabled")
    private fun createAndAttachWebView() {
        webView?.let { existing ->
            webViewContainer.removeView(existing)
            existing.destroy()
        }

        val wv = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#0B1120"))
            overScrollMode = View.OVER_SCROLL_NEVER

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true // Preserves 10-min Admin Vault sessionStorage token
                cacheMode = WebSettings.LOAD_DEFAULT // Respects ESP32 ETag caching to keep ESP32 light
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = false
                displayZoomControls = false
                setSupportZoom(false)

                // Hard Lockdown: Zero File, Content, Location, or Popup Access
                allowFileAccess = false
                allowContentAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                setGeolocationEnabled(false)
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }

            addJavascriptInterface(SentinelExportBridge(), "SentinelExport")

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url
                    if (isAllowedUri(uri)) {
                        return false
                    }
                    if (request?.isForMainFrame == true) {
                        runOnUiThread {
                            Toast.makeText(
                                this@MainActivity,
                                "Blocked: Only Sentinel endpoints allowed",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    return true
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val uri = request?.url ?: return blockedResponse()
                    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: ""

                    // Strict 2-host whitelist + internal blob/data for CSV export
                    if (isAllowedUri(uri) || scheme == "blob" || scheme == "data") {
                        return null
                    }
                    return blockedResponse()
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    mainFrameErrorActive = false
                    loadProgressBar.visibility = View.VISIBLE
                    setStatusIndicator(StatusState.CONNECTING)
                    armPageLoadWatchdog()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    cancelPageLoadWatchdog()
                    loadProgressBar.visibility = View.GONE
                    if (!mainFrameErrorActive && isAllowedUri(url?.let { Uri.parse(it) })) {
                        isDashboardReady = true
                        stopRetryLoop()
                        offlineOverlay.visibility = View.GONE
                        setStatusIndicator(StatusState.ONLINE)
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    // Only intercept main-frame failures; never disturb live background /api polling
                    if (request?.isForMainFrame == true) {
                        cancelPageLoadWatchdog()
                        mainFrameErrorActive = true
                        isDashboardReady = false
                        loadProgressBar.visibility = View.GONE
                        showConnectingOverlay("Connecting to Sentinel...")
                        startRetryLoop(immediate = false, resetCounter = true)
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    runOnUiThread {
                        cancelPageLoadWatchdog()
                        isDashboardReady = false
                        createAndAttachWebView()
                        showConnectingOverlay("Recovering Sentinel Console...")
                        startRetryLoop(immediate = true, resetCounter = true)
                    }
                    return true
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    loadProgressBar.progress = newProgress
                    if (newProgress >= 100) {
                        loadProgressBar.visibility = View.GONE
                    }
                }

                // Deny Location, Camera, Microphone, and File Chooser strictly
                override fun onGeolocationPermissionsShowPrompt(
                    origin: String?,
                    callback: GeolocationPermissions.Callback?
                ) {
                    callback?.invoke(origin, false, false)
                }

                override fun onPermissionRequest(request: PermissionRequest?) {
                    request?.deny()
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    return false
                }
            }

            // CSV Export support for Analytics & SysLog (blob: and whitelisted http:)
            setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                if (url == null) return@setDownloadListener
                val uri = Uri.parse(url)
                val isBlob = url.startsWith("blob:", ignoreCase = true)
                if (!isBlob && !isAllowedUri(uri)) {
                    Toast.makeText(
                        this@MainActivity,
                        "Download blocked by Sentinel",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setDownloadListener
                }

                val guessed = URLUtil.guessFileName(url, contentDisposition, mimeType)
                val safeName = if (guessed.isBlank() || guessed.endsWith(".bin")) {
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    "sentinel_export_$stamp.csv"
                } else {
                    guessed
                }

                val js = """
                    (function() {
                        fetch(${JSONObject.quote(url)})
                            .then(function(r) { return r.text(); })
                            .then(function(txt) {
                                SentinelExport.saveFile(${JSONObject.quote(safeName)}, txt);
                            })
                            .catch(function(err) {
                                SentinelExport.onExportError(String(err));
                            });
                    })();
                """.trimIndent()
                evaluateJavascript(js, null)
            }
        }

        webView = wv
        webViewContainer.addView(wv)
    }

    private fun armPageLoadWatchdog() {
        mainHandler.removeCallbacks(pageLoadWatchdogRunnable)
        mainHandler.postDelayed(pageLoadWatchdogRunnable, PAGE_LOAD_WATCHDOG_MS)
    }

    private fun cancelPageLoadWatchdog() {
        mainHandler.removeCallbacks(pageLoadWatchdogRunnable)
    }

    private fun loadActiveEndpointIntoWebView(clearHttpCache: Boolean) {
        val wv = webView ?: return
        bindCurrentWifiImmediately(autoDetectEndpoint = false)
        mainFrameErrorActive = false
        setStatusIndicator(StatusState.CONNECTING)
        wv.stopLoading()
        if (clearHttpCache) {
            // Clears HTTP cache only; keeps Admin Vault sessionStorage intact
            wv.clearCache(true)
        }
        wv.loadUrl(activeBaseUrl())
    }

    private fun forceReload() {
        btnReload.animate().cancel()
        btnReload.animate().rotationBy(360f).setDuration(380L).start()

        bindCurrentWifiImmediately(autoDetectEndpoint = false)
        cancelPageLoadWatchdog()

        if (webView == null) {
            createAndAttachWebView()
        }

        // Route manual reload through instant pre-flight check + HTTP cache clear so error page never flashes
        clearHttpCacheOnNextLoad = true
        isDashboardReady = false
        mainFrameErrorActive = false
        showConnectingOverlay("Refreshing Sentinel...")
        startRetryLoop(immediate = true, resetCounter = true)
    }

    private fun isAllowedUri(uri: Uri?): Boolean {
        if (uri == null) return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return scheme == "http" && host in ALLOWED_HOSTS
    }

    private fun blockedResponse(): WebResourceResponse {
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            403,
            "Blocked by Sentinel",
            mapOf("Cache-Control" to "no-store"),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    private enum class StatusState { ONLINE, CONNECTING, OFFLINE }

    private fun setStatusIndicator(state: StatusState) {
        val hex = when (state) {
            StatusState.ONLINE -> "#10B981"
            StatusState.CONNECTING -> "#F59E0B"
            StatusState.OFFLINE -> "#EF4444"
        }
        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(hex))
        }
    }

    private fun roundedRect(
        fillHex: String,
        strokeHex: String,
        radiusDp: Float,
        strokeDp: Int
    ): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(Color.parseColor(fillHex))
            if (strokeDp > 0) {
                setStroke((strokeDp * density).toInt().coerceAtLeast(1), Color.parseColor(strokeHex))
            }
        }
    }

    private inner class SentinelExportBridge {
        @JavascriptInterface
        fun saveFile(rawFilename: String, content: String) {
            val cleaned = rawFilename.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val finalName = if (cleaned.contains('.')) cleaned else "$cleaned.csv"

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, finalName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                        put(
                            MediaStore.MediaColumns.RELATIVE_PATH,
                            "${Environment.DIRECTORY_DOWNLOADS}/Sentinel"
                        )
                    }
                    val uri = contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        values
                    ) ?: throw IllegalStateException("MediaStore insert failed")

                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(content.toByteArray(Charsets.UTF_8))
                    }
                } else {
                    val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Sentinel")
                    if (!dir.exists()) dir.mkdirs()
                    File(dir, finalName).writeText(content, Charsets.UTF_8)
                }

                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        "Exported: Downloads/Sentinel/$finalName",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                onExportError(e.message ?: "Write failed")
            }
        }

        @JavascriptInterface
        fun onExportError(reason: String) {
            runOnUiThread {
                Toast.makeText(
                    this@MainActivity,
                    "Export failed: $reason",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    override fun onDestroy() {
        stopRetryLoop()
        stopBackgroundArpKeepAlive()
        cancelPageLoadWatchdog()
        if (wifiCallbackRegistered) {
            try {
                connectivityManager.unregisterNetworkCallback(wifiNetworkCallback)
            } catch (_: Exception) {
            }
            wifiCallbackRegistered = false
        }
        connectivityManager.bindProcessToNetwork(null)
        probeExecutor.shutdownNow()
        webView?.let {
            webViewContainer.removeView(it)
            it.destroy()
        }
        webView = null
        super.onDestroy()
    }
}
