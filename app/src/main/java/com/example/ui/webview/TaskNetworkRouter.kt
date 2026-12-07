package com.example.ui.webview

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executor
import javax.net.SocketFactory

enum class TaskRouteMode(val shortLabel: String) {
    VPN("VPN"),
    DIRECT("Без VPN")
}

data class TaskBrowserRouteState(
    val mode: TaskRouteMode = TaskRouteMode.VPN,
    val isVpnDetected: Boolean = false,
    val hasDirectNetwork: Boolean = false,
    val isFallbackAttempt: Boolean = false,
    val statusLabel: String? = null
)

/**
 * Manages routing for the dedicated Task Browser WebView:
 * - Default mode uses the device's system route (e.g. Karing VPN).
 * - Direct fallback mode binds the process sockets to the underlying physical
 *   Wi-Fi / Cellular network (bypassing VPN when allowBypass is supported) and
 *   applies ProxyController DIRECT override so WebView ignores local proxies.
 * - Meanwhile, GeminiApiClient uses [openConnectionPreferringVpn] so LLM API calls
 *   continue routing over the VPN network even while WebView loads a direct site.
 */
object TaskNetworkRouter {

    private val _state = MutableStateFlow(TaskBrowserRouteState())
    val state: StateFlow<TaskBrowserRouteState> = _state.asStateFlow()

    @Volatile
    private var isDirectBypassActive: Boolean = false

    @Volatile
    private var cachedVpnNetwork: Network? = null

    @Volatile
    private var cachedPhysicalNetwork: Network? = null

    @Volatile
    private var callbackRegistered: Boolean = false

    @Volatile
    private var proxyOverrideApplied: Boolean = false

    private val directExecutor = Executor { runnable -> runnable.run() }

    fun ensureInitialized(context: Context) {
        val appCtx = context.applicationContext ?: return
        refreshDetectedNetworks(appCtx)
        if (callbackRegistered) return
        synchronized(this) {
            if (callbackRegistered) return
            runCatching {
                val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return@runCatching
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        refreshDetectedNetworks(appCtx)
                    }

                    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                        refreshDetectedNetworks(appCtx)
                    }

                    override fun onLost(network: Network) {
                        refreshDetectedNetworks(appCtx)
                    }
                })
                callbackRegistered = true
            }
        }
    }

    fun refreshDetectedNetworks(context: Context) {
        val appCtx = context.applicationContext ?: return
        val cm = runCatching {
            appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return

        var vpnNet: Network? = null
        var bestPhysicalNet: Network? = null
        var bestPhysicalScore = -1

        fun inspectNetwork(net: Network?) {
            if (net == null) return
            val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: return
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                if (vpnNet == null) vpnNet = net
            } else {
                val score = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                    else -> 0
                }
                if (score > bestPhysicalScore) {
                    bestPhysicalScore = score
                    bestPhysicalNet = net
                }
            }
        }

        runCatching { inspectNetwork(cm.activeNetwork) }
        @Suppress("DEPRECATION")
        runCatching {
            cm.allNetworks.forEach { inspectNetwork(it) }
        }

        cachedVpnNetwork = vpnNet
        cachedPhysicalNetwork = bestPhysicalNet
        _state.value = _state.value.copy(
            isVpnDetected = vpnNet != null,
            hasDirectNetwork = bestPhysicalNet != null
        )
    }

    fun isVpnActive(context: Context? = null): Boolean {
        if (context != null) refreshDetectedNetworks(context)
        return cachedVpnNetwork != null
    }

    fun applyRouteMode(
        context: Context?,
        mode: TaskRouteMode,
        isFallbackAttempt: Boolean = false,
        statusLabel: String? = null
    ) {
        if (context != null) {
            ensureInitialized(context)
            refreshDetectedNetworks(context)
        }
        val cm = context?.applicationContext?.let { ctx ->
            runCatching { ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager }.getOrNull()
        }

        when (mode) {
            TaskRouteMode.VPN -> {
                isDirectBypassActive = false
                if (cm != null) {
                    runCatching { cm.bindProcessToNetwork(null) }
                }
                if (proxyOverrideApplied) {
                    runCatching {
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                            ProxyController.getInstance().clearProxyOverride(directExecutor) {}
                            proxyOverrideApplied = false
                        }
                    }
                }
            }

            TaskRouteMode.DIRECT -> {
                isDirectBypassActive = true
                val physical = cachedPhysicalNetwork
                if (cm != null && physical != null) {
                    runCatching { cm.bindProcessToNetwork(physical) }
                }
                runCatching {
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                        val directProxy = ProxyConfig.Builder().addDirect().build()
                        ProxyController.getInstance().setProxyOverride(directProxy, directExecutor) {}
                        proxyOverrideApplied = true
                    }
                }
            }
        }

        _state.value = _state.value.copy(
            mode = mode,
            isVpnDetected = cachedVpnNetwork != null,
            hasDirectNetwork = cachedPhysicalNetwork != null,
            isFallbackAttempt = isFallbackAttempt,
            statusLabel = statusLabel
        )
    }

    fun restoreDefaultVpn(context: Context? = null) {
        applyRouteMode(
            context = context,
            mode = TaskRouteMode.VPN,
            isFallbackAttempt = false,
            statusLabel = null
        )
    }

    fun updateStatusLabel(label: String?) {
        _state.value = _state.value.copy(statusLabel = label)
    }

    /**
     * Ensures Gemini API HTTP requests still traverse the VPN network when the
     * process network is temporarily bound to a direct physical interface for TaskBrowser.
     */
    fun openConnectionPreferringVpn(url: URL): HttpURLConnection {
        if (isDirectBypassActive) {
            val vpn = cachedVpnNetwork
            if (vpn != null) {
                val bound = runCatching { vpn.openConnection(url) as? HttpURLConnection }.getOrNull()
                if (bound != null) return bound
            }
        }
        return url.openConnection() as HttpURLConnection
    }

    fun createVpnSocketFactoryOrNull(): SocketFactory? {
        if (!isDirectBypassActive) return null
        val vpn = cachedVpnNetwork ?: return null
        return runCatching { vpn.socketFactory }.getOrNull()
    }
}
