package com.example.ui.webview

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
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
 * - Direct fallback mode requests/binds the process sockets to the underlying physical
 *   Wi-Fi / Cellular network (bypassing VPN when allowBypass is supported) and awaits
 *   ProxyController DIRECT override so WebView ignores local VPN proxies.
 * - Meanwhile, GeminiApiClient uses [openConnectionPreferringVpn] and Playground LLM turns
 *   temporarily suspend direct bypass via [suspendDirectBypassForPlayground] so AI Studio
 *   remains reachable through VPN while TaskBrowser keeps its Direct mode state.
 */
object TaskNetworkRouter {

    private val _state = MutableStateFlow(TaskBrowserRouteState())
    val state: StateFlow<TaskBrowserRouteState> = _state.asStateFlow()

    @Volatile
    private var isDirectBypassActive: Boolean = false

    @Volatile
    private var isDirectSuspendedForPlayground: Boolean = false

    @Volatile
    private var cachedVpnNetwork: Network? = null

    @Volatile
    private var cachedPhysicalNetwork: Network? = null

    @Volatile
    private var requestedPhysicalNetwork: Network? = null

    @Volatile
    private var callbackRegistered: Boolean = false

    @Volatile
    private var proxyOverrideApplied: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { runnable ->
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runnable.run()
        } else {
            mainHandler.post(runnable)
        }
    }

    fun ensureInitialized(context: Context) {
        val appCtx = context.applicationContext ?: return
        refreshDetectedNetworks(appCtx)
        if (callbackRegistered) return
        synchronized(this) {
            if (callbackRegistered) return
            val cm = runCatching {
                appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            }.getOrNull() ?: return

            // 1. Observe ALL networks (including TRANSPORT_VPN by removing NET_CAPABILITY_NOT_VPN)
            runCatching {
                val allRequest = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                cm.registerNetworkCallback(allRequest, object : ConnectivityManager.NetworkCallback() {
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
            }

            // 2. Actively request an underlying non-VPN physical network (Wi-Fi / Cellular)
            // so a valid Network handle remains available even when VPN is the active default.
            runCatching {
                val physicalRequest = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                cm.requestNetwork(physicalRequest, object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        requestedPhysicalNetwork = network
                        refreshDetectedNetworks(appCtx)
                    }

                    override fun onLost(network: Network) {
                        if (requestedPhysicalNetwork == network) {
                            requestedPhysicalNetwork = null
                        }
                        refreshDetectedNetworks(appCtx)
                    }
                })
            }

            callbackRegistered = true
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
        runCatching { inspectNetwork(requestedPhysicalNetwork) }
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
        statusLabel: String? = null,
        onApplied: ((directBoundOk: Boolean) -> Unit)? = null
    ) {
        if (context != null) {
            ensureInitialized(context)
            refreshDetectedNetworks(context)
        }
        val cm = context?.applicationContext?.let { ctx ->
            runCatching { ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager }.getOrNull()
        }

        var directBoundOk = true
        var effectiveLabel = statusLabel

        when (mode) {
            TaskRouteMode.VPN -> {
                isDirectBypassActive = false
                isDirectSuspendedForPlayground = false
                if (cm != null) {
                    runCatching { cm.bindProcessToNetwork(null) }
                }
                _state.value = _state.value.copy(
                    mode = mode,
                    isVpnDetected = cachedVpnNetwork != null,
                    hasDirectNetwork = cachedPhysicalNetwork != null,
                    isFallbackAttempt = isFallbackAttempt,
                    statusLabel = effectiveLabel
                )
                applyProxyOverrideAsync(direct = false, onComplete = { onApplied?.invoke(true) })
            }

            TaskRouteMode.DIRECT -> {
                isDirectBypassActive = true
                isDirectSuspendedForPlayground = false
                val physical = cachedPhysicalNetwork ?: requestedPhysicalNetwork
                if (cm != null && physical != null) {
                    directBoundOk = runCatching { cm.bindProcessToNetwork(physical) }.getOrDefault(false)
                    if (!directBoundOk) {
                        effectiveLabel = "VPN блокирует обход — в Karing выберите Rule (не Global) + Allow Bypass"
                    }
                } else if (cm != null && cachedVpnNetwork != null) {
                    directBoundOk = false
                    effectiveLabel = "Прямая сеть (Wi-Fi/LTE) не найдена для обхода VPN"
                }

                _state.value = _state.value.copy(
                    mode = mode,
                    isVpnDetected = cachedVpnNetwork != null,
                    hasDirectNetwork = physical != null,
                    isFallbackAttempt = isFallbackAttempt,
                    statusLabel = effectiveLabel
                )
                applyProxyOverrideAsync(direct = true, onComplete = { onApplied?.invoke(directBoundOk) })
            }
        }
    }

    private fun applyProxyOverrideAsync(direct: Boolean, onComplete: (() -> Unit)?) {
        if (onComplete == null && !proxyOverrideApplied && !direct) return
        val invoked = AtomicBoolean(false)
        fun finishOnce() {
            if (invoked.compareAndSet(false, true)) {
                mainHandler.post { onComplete?.invoke() }
            }
        }

        val supported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        }.getOrDefault(false)

        if (!supported) {
            finishOnce()
            return
        }

        if (onComplete != null) {
            // Safety cap so navigation never hangs if Chromium IPC callback delays
            mainHandler.postDelayed({ finishOnce() }, 280L)
        }

        runCatching {
            if (direct) {
                val directProxy = ProxyConfig.Builder().addDirect().build()
                ProxyController.getInstance().setProxyOverride(directProxy, mainExecutor) {
                    proxyOverrideApplied = true
                    finishOnce()
                }
            } else if (proxyOverrideApplied) {
                ProxyController.getInstance().clearProxyOverride(mainExecutor) {
                    proxyOverrideApplied = false
                    finishOnce()
                }
            } else {
                finishOnce()
            }
        }.onFailure {
            finishOnce()
        }
    }

    /**
     * Temporarily routes process sockets back through VPN while Playground AI Studio tabs
     * communicate with Google, without changing TaskBrowser's visible DIRECT mode state.
     */
    fun suspendDirectBypassForPlayground(context: Context?) {
        if (!isDirectBypassActive || isDirectSuspendedForPlayground) return
        isDirectSuspendedForPlayground = true
        val cm = context?.applicationContext?.let { ctx ->
            runCatching { ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager }.getOrNull()
        }
        if (cm != null) {
            runCatching { cm.bindProcessToNetwork(null) }
        }
        applyProxyOverrideAsync(direct = false, onComplete = null)
    }

    /**
     * Restores DIRECT physical binding before TaskBrowser executes an action or is viewed.
     */
    fun resumeDirectBypassForBrowser(context: Context?, onApplied: (() -> Unit)? = null) {
        if (!isDirectBypassActive) {
            onApplied?.invoke()
            return
        }
        isDirectSuspendedForPlayground = false
        if (context != null) {
            refreshDetectedNetworks(context)
        }
        val cm = context?.applicationContext?.let { ctx ->
            runCatching { ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager }.getOrNull()
        }
        val physical = cachedPhysicalNetwork ?: requestedPhysicalNetwork
        if (cm != null && physical != null) {
            runCatching { cm.bindProcessToNetwork(physical) }
        }
        applyProxyOverrideAsync(direct = true, onComplete = onApplied)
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
        if (isDirectBypassActive && !isDirectSuspendedForPlayground) {
            val vpn = cachedVpnNetwork
            if (vpn != null) {
                val bound = runCatching { vpn.openConnection(url) as? HttpURLConnection }.getOrNull()
                if (bound != null) return bound
            }
        }
        return url.openConnection() as HttpURLConnection
    }

    fun openConnectionDirect(url: URL): HttpURLConnection {
        val physical = cachedPhysicalNetwork ?: requestedPhysicalNetwork
        if (physical != null) {
            val bound = runCatching { physical.openConnection(url) as? HttpURLConnection }.getOrNull()
            if (bound != null) return bound
        }
        return url.openConnection() as HttpURLConnection
    }

    fun createVpnSocketFactoryOrNull(): SocketFactory? {
        if (!isDirectBypassActive || isDirectSuspendedForPlayground) return null
        val vpn = cachedVpnNetwork ?: return null
        return runCatching { vpn.socketFactory }.getOrNull()
    }
}
