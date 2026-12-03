package com.sentinel.console

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object SentinelNetClient {

    private const val HOST_MAIN = "192.168.1.222"
    private const val HOST_BACKUP = "192.168.4.1"
    private const val GET_TIMEOUT_MS = 2000
    private const val POST_TIMEOUT_MS = 2500

    // Strictly single-threaded executor so ESP32 synchronous WebServer is NEVER hit concurrently
    val executor = Executors.newSingleThreadExecutor()
    private val syncInFlight = AtomicBoolean(false)

    data class HttpResult(val code: Int, val body: String)

    @Suppress("DEPRECATION")
    fun findActiveWifiNetwork(context: Context): Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = cm.activeNetwork
        if (active != null) {
            val caps = cm.getNetworkCapabilities(active)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return active
            }
        }
        return cm.allNetworks.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
    }

    fun resolveHostForWifi(context: Context, wifiNet: Network): String {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val lp = cm.getLinkProperties(wifiNet) ?: return HOST_MAIN
            val isOfflineAp = lp.linkAddresses.any { addr ->
                (addr.address?.hostAddress ?: "").startsWith("192.168.4.")
            } || lp.routes.any { route ->
                route.gateway?.hostAddress == HOST_BACKUP
            }
            if (isOfflineAp) HOST_BACKUP else HOST_MAIN
        } catch (_: Exception) {
            HOST_MAIN
        }
    }

    fun syncNowBlocking(
        context: Context,
        forceConfig: Boolean = false,
        allowRetry: Boolean = true
    ): Boolean {
        if (!syncInFlight.compareAndSet(false, true)) return false
        return try {
            val wifiNet = findActiveWifiNetwork(context)
            if (wifiNet == null) {
                SentinelWidgetStore.markOfflineHard(context)
                return false
            }
            val host = resolveHostForWifi(context, wifiNet)

            var statusRes = httpGet(wifiNet, "http://$host/api/status", GET_TIMEOUT_MS)
            if (statusRes.code != 200 && allowRetry) {
                try {
                    Thread.sleep(600L)
                } catch (_: InterruptedException) {
                }
                statusRes = httpGet(wifiNet, "http://$host/api/status", GET_TIMEOUT_MS)
            }

            if (statusRes.code == 200 && statusRes.body.startsWith("{")) {
                SentinelWidgetStore.saveStatus(context, statusRes.body, host)

                if (forceConfig || SentinelWidgetStore.isConfigStale(context)) {
                    val cfgRes = httpGet(wifiNet, "http://$host/api/config", GET_TIMEOUT_MS)
                    if (cfgRes.code == 200 && cfgRes.body.startsWith("{")) {
                        SentinelWidgetStore.saveConfig(context, cfgRes.body)
                    }
                }
                true
            } else {
                // Use 3-Strike Shield so transient ARP/router blips never flash OFFLINE
                SentinelWidgetStore.recordSyncFailure(context)
                false
            }
        } catch (_: Exception) {
            SentinelWidgetStore.recordSyncFailure(context)
            false
        } finally {
            syncInFlight.set(false)
        }
    }

    fun postCommandBlocking(context: Context, path: String, formBody: String = ""): HttpResult {
        val wifiNet = findActiveWifiNetwork(context)
            ?: return HttpResult(-1, "Connect to Home Wi-Fi")
        val host = resolveHostForWifi(context, wifiNet)
        val res = httpPost(wifiNet, "http://$host$path", formBody, POST_TIMEOUT_MS)
        if (res.code == -1) {
            try {
                Thread.sleep(500L)
            } catch (_: InterruptedException) {
            }
            return httpPost(wifiNet, "http://$host$path", formBody, POST_TIMEOUT_MS)
        }
        return res
    }

    private fun httpGet(wifiNet: Network, urlString: String, timeoutMs: Int): HttpResult {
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
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val body = stream?.use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
            } ?: ""
            HttpResult(code, body.trim())
        } catch (_: Exception) {
            HttpResult(-1, "Sentinel Unreachable")
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun httpPost(
        wifiNet: Network,
        urlString: String,
        formBody: String,
        timeoutMs: Int
    ): HttpResult {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlString)
            conn = (wifiNet.openConnection(url) as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                doOutput = true
                instanceFollowRedirects = false
                setRequestProperty("Connection", "close")
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(formBody)
                writer.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val body = stream?.use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
            } ?: ""
            HttpResult(code, body.trim())
        } catch (_: Exception) {
            HttpResult(-1, "Sentinel Unreachable")
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }
}
