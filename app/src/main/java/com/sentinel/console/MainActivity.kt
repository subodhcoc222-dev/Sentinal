package com.sentinel.console

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    companion object {
        private const val HOST_MAIN = "192.168.1.222"
        private const val HOST_BACKUP = "192.168.4.1"
        private const val URL_MAIN = "http://192.168.1.222/"
        private const val URL_BACKUP = "http://192.168.4.1/"
        private val ALLOWED_HOSTS = setOf(HOST_MAIN, HOST_BACKUP)

        private const val PREFS_NAME = "sentinel_console_prefs"
        private const val KEY_MODE = "active_endpoint_mode"
        private const val MODE_MAIN = "MAIN"
        private const val MODE_BACKUP = "BACKUP"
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
    private lateinit var txtOfflineTarget: TextView
    private lateinit var txtOfflineHint: TextView
    private lateinit var btnRetryNow: TextView
    private lateinit var btnSwitchAlternate: TextView

    private var webView: WebView? = null
    private var activeMode: String = MODE_MAIN
    private var mainFrameErrorActive: Boolean = false
    private var lastBackPressMs: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        setupSystemBarsAndInsets()
        styleDynamicControls()

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        activeMode = prefs.getString(KEY_MODE, MODE_MAIN) ?: MODE_MAIN

        setupListeners()
        setupBackNavigation()
        updateModeUi()

        createAndAttachWebView()
        loadActiveEndpoint(clearHttpCache = false)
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
        txtOfflineTarget = findViewById(R.id.txtOfflineTarget)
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
            if (activeMode != MODE_MAIN) {
                switchMode(MODE_MAIN)
            } else {
                forceReload()
            }
        }

        btnBackupHotspot.setOnClickListener {
            if (activeMode != MODE_BACKUP) {
                switchMode(MODE_BACKUP)
            } else {
                forceReload()
            }
        }

        btnReload.setOnClickListener {
            forceReload()
        }

        btnRetryNow.setOnClickListener {
            forceReload()
        }

        btnSwitchAlternate.setOnClickListener {
            val alternate = if (activeMode == MODE_MAIN) MODE_BACKUP else MODE_MAIN
            switchMode(alternate)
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

    private fun switchMode(newMode: String) {
        activeMode = newMode
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, activeMode)
            .apply()
        updateModeUi()
        loadActiveEndpoint(clearHttpCache = true)
    }

    private fun activeBaseUrl(): String {
        return if (activeMode == MODE_MAIN) URL_MAIN else URL_BACKUP
    }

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
                "Main Mode (Home Wi-Fi) could not reach Sentinel.\nCheck Wi-Fi or connect to SENTINEL-OFFLINE hotspot."
            btnSwitchAlternate.text = "SWITCH TO HOTSPOT (192.168.4.1)"
        } else {
            txtOfflineTarget.text = "http://192.168.4.1"
            txtOfflineHint.text =
                "Backup Mode could not reach Sentinel.\nEnsure phone is connected to SENTINEL-OFFLINE Wi-Fi."
            btnSwitchAlternate.text = "SWITCH TO WI-FI (192.168.1.222)"
        }
    }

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
                domStorageEnabled = true // Required for Admin Vault 10-min sessionStorage
                cacheMode = WebSettings.LOAD_NO_CACHE // Always live, never stale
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
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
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

                    // Allow strictly whitelisted ESP32 endpoints + internal blob/data exports
                    if (isAllowedUri(uri) || scheme == "blob" || scheme == "data") {
                        return null
                    }
                    return blockedResponse()
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    mainFrameErrorActive = false
                    offlineOverlay.visibility = View.GONE
                    loadProgressBar.visibility = View.VISIBLE
                    setStatusIndicator(StatusState.CONNECTING)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    loadProgressBar.visibility = View.GONE
                    if (!mainFrameErrorActive) {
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
                    // Only interrupt UI on main-frame failure; never disturb live background /api polling
                    if (request?.isForMainFrame == true) {
                        mainFrameErrorActive = true
                        loadProgressBar.visibility = View.GONE
                        offlineOverlay.visibility = View.VISIBLE
                        setStatusIndicator(StatusState.OFFLINE)
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    // Self-heal WebView renderer so live dashboard never stays dead
                    runOnUiThread {
                        createAndAttachWebView()
                        loadActiveEndpoint(clearHttpCache = false)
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

                // Strictly deny Location, Camera, Mic, and File Chooser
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

            // Seamless CSV Export for Analytics & SysLog (supports blob: and whitelisted http:)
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

    private fun loadActiveEndpoint(clearHttpCache: Boolean) {
        val wv = webView ?: return
        mainFrameErrorActive = false
        offlineOverlay.visibility = View.GONE
        setStatusIndicator(StatusState.CONNECTING)
        wv.stopLoading()
        if (clearHttpCache) {
            // Clears HTTP cache ONLY; preserves Admin Vault sessionStorage
            wv.clearCache(true)
        }
        wv.loadUrl(activeBaseUrl())
    }

    private fun forceReload() {
        btnReload.animate().cancel()
        btnReload.animate().rotationBy(360f).setDuration(380L).start()

        val wv = webView ?: run {
            createAndAttachWebView()
            loadActiveEndpoint(clearHttpCache = true)
            return
        }

        mainFrameErrorActive = false
        offlineOverlay.visibility = View.GONE
        setStatusIndicator(StatusState.CONNECTING)
        wv.stopLoading()
        wv.clearCache(true)

        val currentUrl = wv.url
        val targetUri = currentUrl?.let { Uri.parse(it) }
        val activeHost = if (activeMode == MODE_MAIN) HOST_MAIN else HOST_BACKUP

        if (targetUri != null && isAllowedUri(targetUri) && targetUri.host == activeHost) {
            wv.loadUrl(currentUrl)
        } else {
            wv.loadUrl(activeBaseUrl())
        }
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
        webView?.let {
            webViewContainer.removeView(it)
            it.destroy()
        }
        webView = null
        super.onDestroy()
    }
}
