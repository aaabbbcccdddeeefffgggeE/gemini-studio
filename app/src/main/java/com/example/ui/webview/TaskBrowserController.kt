package com.example.ui.webview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.MotionEvent
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.example.data.TaskAgentProtocol
import com.example.model.BrowserActionResponse
import com.example.model.DomDiff
import com.example.model.DomElementInfo
import com.example.model.DomSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.net.URI
import java.security.MessageDigest
import java.util.Collections
import kotlin.coroutines.resume

data class ActionExecutionOutcome(
    val message: String,
    val succeeded: Boolean,
    val navigated: Boolean = false
)

data class PersistedBrowserSession(
    val accountKey: String = "",
    val currentUrl: String = "about:blank",
    val pageTitle: String = "",
    val hasActiveBrowserSession: Boolean = false,
    val desktopMode: Boolean = false,
    val manualPinnedModeName: String? = null,
    val directHosts: List<String> = emptyList(),
    val visitedOrigins: List<String> = emptyList(),
    val cookiesByOrigin: Map<String, String> = emptyMap()
)

class TaskBrowserController {

    private data class AccountSessionData(
        val accountKey: String,
        var currentUrl: String = "about:blank",
        var pageTitle: String = "",
        var attemptUrl: String = "",
        var manualPinnedMode: TaskRouteMode? = null,
        val directHosts: MutableSet<String> = Collections.synchronizedSet(mutableSetOf()),
        var lastExtractedSnapshot: DomSnapshot? = null,
        var desktopMode: Boolean = false,
        var webViewStateBundle: Bundle? = null,
        val visitedOrigins: MutableSet<String> = Collections.synchronizedSet(mutableSetOf()),
        val cookiesByOrigin: MutableMap<String, String> = Collections.synchronizedMap(mutableMapOf())
    )

    private var appContext: Context? = null
    private var webViewRef: WeakReference<WebView>? = null
    private var defaultMobileUserAgent: String? = null
    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val routeState: StateFlow<TaskBrowserRouteState> = TaskNetworkRouter.state

    @Volatile
    private var isPageLoading: Boolean = false

    @Volatile
    private var isDirectFallbackInProgress: Boolean = false

    @Volatile
    private var suppressNextAbortError: Boolean = false

    @Volatile
    private var lastLiveCaptureMs: Long = 0L

    var onLiveScreenshotCaptured: ((url: String, title: String, base64: String) -> Unit)? = null

    private var currentAttemptId: Long = 0L
    private var currentAttemptHasFallback: Boolean = false
    private var vpnWatchdogJob: Job? = null

    private val sessionsByAccount = Collections.synchronizedMap(mutableMapOf<String, AccountSessionData>())
    private val webViewsByAccount = Collections.synchronizedMap(mutableMapOf<String, WeakReference<WebView>>())

    @Volatile
    var activeAccountKey: String = ""
        private set

    private fun sessionFor(accountKey: String): AccountSessionData {
        val norm = normalizeAccountKey(accountKey)
        return synchronized(sessionsByAccount) {
            sessionsByAccount.getOrPut(norm) { AccountSessionData(accountKey = norm) }
        }
    }

    private fun activeSession(): AccountSessionData = sessionFor(activeAccountKey)

    private var currentAttemptUrl: String
        get() = activeSession().attemptUrl
        set(value) {
            val s = activeSession()
            s.attemptUrl = value
            if (value.startsWith("http") && !isErrorUrl(value)) {
                s.currentUrl = value
            }
        }

    private var manualPinnedMode: TaskRouteMode?
        get() = activeSession().manualPinnedMode
        set(value) {
            activeSession().manualPinnedMode = value
        }

    private val directHosts: MutableSet<String>
        get() = activeSession().directHosts

    private var lastExtractedSnapshot: DomSnapshot?
        get() = activeSession().lastExtractedSnapshot
        set(value) {
            activeSession().lastExtractedSnapshot = value
        }

    fun attach(
        webView: WebView,
        desktopMode: Boolean = false,
        accountKey: String = activeAccountKey
    ) {
        val norm = normalizeAccountKey(accountKey)
        appContext = webView.context.applicationContext
        TaskNetworkRouter.ensureInitialized(webView.context)
        activeAccountKey = norm
        val session = sessionFor(norm)
        session.desktopMode = desktopMode
        webViewsByAccount[norm] = WeakReference(webView)
        webViewRef = WeakReference(webView)
        if (defaultMobileUserAgent == null) {
            defaultMobileUserAgent = WebSettings.getDefaultUserAgent(webView.context)
                .replace("; wv", "")
                .replace("Version/4.0 ", "")
        }
        applyDesktopMode(desktopMode, reload = false)
    }

    fun hasAttachedWebView(): Boolean = webViewRef?.get() != null

    fun setPageLoading(loading: Boolean) {
        isPageLoading = loading
    }

    fun isErrorUrl(url: String?): Boolean {
        val u = url?.trim()?.lowercase().orEmpty()
        return u.startsWith("chrome-error://") || u.startsWith("data:text/html,chromewebdata")
    }

    fun suspendDirectForPlayground() {
        TaskNetworkRouter.suspendDirectBypassForPlayground(appContext)
    }

    fun resumeDirectRouteIfNeeded() {
        val currentUrl = currentAttemptUrl.ifBlank { webViewRef?.get()?.url.orEmpty() }
        val host = extractHost(currentUrl)
        val wantsDirect = manualPinnedMode == TaskRouteMode.DIRECT ||
            (manualPinnedMode == null && host != null && host in directHosts)
        if (wantsDirect) {
            if (routeState.value.mode != TaskRouteMode.DIRECT) {
                TaskNetworkRouter.applyRouteMode(
                    context = appContext,
                    mode = TaskRouteMode.DIRECT,
                    isFallbackAttempt = false,
                    statusLabel = "Без VPN (${host ?: "прямое подключение"})"
                )
            } else {
                TaskNetworkRouter.resumeDirectBypassForBrowser(appContext)
            }
        }
    }

    fun loadUrl(url: String) {
        val target = normalizeUrl(url)
        recordVisitedOrigins(activeAccountKey, target)
        prepareNavigationAttempt(target, forceFreshMode = true) { resolvedAttemptId ->
            val wv = webViewRef?.get() ?: return@prepareNavigationAttempt
            wv.post {
                if (attemptIdValid(resolvedAttemptId)) {
                    isPageLoading = true
                    wv.loadUrl(target)
                }
            }
        }
        // If WebView is attached and route callback handles loadUrl asynchronously, also mark loading
        if (webViewRef?.get() != null) {
            isPageLoading = true
        }
    }

    private fun attemptIdValid(attemptId: Long): Boolean = attemptId == currentAttemptId

    fun onPageStartedForAccount(accountKey: String, url: String) {
        val norm = normalizeAccountKey(accountKey)
        val clean = url.trim()
        if (isErrorUrl(clean) || !clean.startsWith("http")) return
        val session = sessionFor(norm)
        session.currentUrl = clean
        recordVisitedOrigins(norm, clean)
        if (norm == activeAccountKey) {
            onPageStarted(clean)
        } else {
            session.attemptUrl = clean
        }
    }

    fun onPageFinishedForAccount(accountKey: String, url: String?, title: String? = null) {
        val norm = normalizeAccountKey(accountKey)
        val clean = url.orEmpty().trim()
        if (!isErrorUrl(clean) && clean.startsWith("http")) {
            val session = sessionFor(norm)
            session.currentUrl = clean
            if (!title.isNullOrBlank()) {
                session.pageTitle = title.trim()
            }
            recordVisitedOrigins(norm, clean)
        }
        if (norm == activeAccountKey) {
            onPageFinished(url)
        }
    }

    fun onPageStarted(url: String) {
        val clean = url.trim()
        if (isErrorUrl(clean) || !clean.startsWith("http")) return
        recordVisitedOrigins(activeAccountKey, clean)
        isPageLoading = true
        if (isDirectFallbackInProgress) return

        val host = extractHost(clean)
        if (!urlsMatchIgnoringSlash(clean, currentAttemptUrl)) {
            // Link click or redirect inside page
            if (manualPinnedMode == null && host != null && host in directHosts &&
                routeState.value.mode != TaskRouteMode.DIRECT
            ) {
                switchToDirectAndReload(clean, reason = "Для $host уже выбран вход без VPN")
                return
            }
            currentAttemptUrl = clean
            if (routeState.value.mode == TaskRouteMode.VPN) {
                currentAttemptHasFallback = false
                startVpnWatchdog(attemptId = ++currentAttemptId, url = clean)
            }
        } else if (clean != currentAttemptUrl) {
            currentAttemptUrl = clean
        }
    }

    fun onPageFinished(url: String?) {
        if (isDirectFallbackInProgress) return
        val clean = url.orEmpty()
        if (isErrorUrl(clean)) {
            return
        }
        if (clean.startsWith("http")) {
            recordVisitedOrigins(activeAccountKey, clean)
            activeSession().currentUrl = clean
        }
        isPageLoading = false
        vpnWatchdogJob?.cancel()
        vpnWatchdogJob = null
        val currentState = routeState.value
        val preserveDiagnostic = currentState.statusLabel?.let {
            it.contains("запрещает", ignoreCase = true) ||
                it.contains("не найдена", ignoreCase = true) ||
                it.contains("SSL", ignoreCase = true)
        } == true
        if (!preserveDiagnostic) {
            TaskNetworkRouter.updateStatusLabel(
                if (currentState.mode == TaskRouteMode.DIRECT) "Открыто без VPN" else null
            )
        }
        if (clean.startsWith("http")) {
            triggerLivePreviewCapture(force = false)
        }
    }

    fun captureWebViewState(accountKey: String, webView: WebView?) {
        if (webView == null) return
        val norm = normalizeAccountKey(accountKey)
        val session = sessionFor(norm)
        val bundle = Bundle()
        val saved = runCatching { webView.saveState(bundle) != null }.getOrDefault(false)
        if (saved) {
            session.webViewStateBundle = bundle
        }
        val liveUrl = runCatching { webView.url }.getOrNull()?.trim()
        if (!liveUrl.isNullOrBlank() && liveUrl.startsWith("http") && !isErrorUrl(liveUrl)) {
            session.currentUrl = liveUrl
            session.attemptUrl = liveUrl
            recordVisitedOrigins(norm, liveUrl)
        }
        val liveTitle = runCatching { webView.title }.getOrNull()?.trim()
        if (!liveTitle.isNullOrBlank()) {
            session.pageTitle = liveTitle
        }
    }

    fun restoreWebViewStateIfPresent(accountKey: String, webView: WebView): Boolean {
        val norm = normalizeAccountKey(accountKey)
        val bundle = sessionFor(norm).webViewStateBundle ?: return false
        return runCatching { webView.restoreState(bundle) != null }.getOrDefault(false)
    }

    fun switchAccountSession(nextAuthUser: String): PersistedBrowserSession {
        val nextKey = normalizeAccountKey(nextAuthUser)
        val prevKey = activeAccountKey
        val fromSession = sessionFor(prevKey)
        if (prevKey != nextKey) {
            vpnWatchdogJob?.cancel()
            vpnWatchdogJob = null
            isPageLoading = false
            isDirectFallbackInProgress = false
            suppressNextAbortError = false
            ++currentAttemptId

            val outgoingWv = webViewsByAccount[prevKey]?.get() ?: webViewRef?.get()
            if (outgoingWv != null) {
                runCatching { outgoingWv.stopLoading() }
                captureWebViewState(prevKey, outgoingWv)
            }
            snapshotAndClearNonProtectedCookies(fromSession)
        }

        activeAccountKey = nextKey
        val toSession = sessionFor(nextKey)
        restoreNonProtectedCookies(toSession)
        val incomingWv = webViewsByAccount[nextKey]?.get()
        webViewRef = WeakReference(incomingWv)
        if (incomingWv != null) {
            applyDesktopMode(toSession.desktopMode, reload = false)
        }
        return exportPersistedSession(nextKey, hasActiveBrowserSession = toSession.currentUrl.startsWith("http"))
    }

    fun exportPersistedSession(
        accountKey: String = activeAccountKey,
        hasActiveBrowserSession: Boolean = false,
        fallbackUrl: String = "about:blank",
        fallbackTitle: String = ""
    ): PersistedBrowserSession {
        val norm = normalizeAccountKey(accountKey)
        val session = sessionFor(norm)
        snapshotNonProtectedCookies(session, clearAfter = false)
        val resolvedUrl = session.currentUrl
            .takeIf { it.startsWith("http") && !isErrorUrl(it) }
            ?: fallbackUrl.takeIf { it.startsWith("http") && !isErrorUrl(it) }
            ?: "about:blank"
        val resolvedTitle = session.pageTitle.ifBlank { fallbackTitle }
        return PersistedBrowserSession(
            accountKey = norm,
            currentUrl = resolvedUrl,
            pageTitle = resolvedTitle,
            hasActiveBrowserSession = hasActiveBrowserSession || resolvedUrl.startsWith("http"),
            desktopMode = session.desktopMode,
            manualPinnedModeName = session.manualPinnedMode?.name,
            directHosts = synchronized(session.directHosts) { session.directHosts.toList() },
            visitedOrigins = synchronized(session.visitedOrigins) { session.visitedOrigins.toList() },
            cookiesByOrigin = synchronized(session.cookiesByOrigin) { session.cookiesByOrigin.toMap() }
        )
    }

    fun importPersistedSession(
        accountKey: String,
        persisted: PersistedBrowserSession
    ) {
        val norm = normalizeAccountKey(accountKey)
        val session = sessionFor(norm)
        if (persisted.currentUrl.startsWith("http")) {
            session.currentUrl = persisted.currentUrl
            if (session.attemptUrl.isBlank()) {
                session.attemptUrl = persisted.currentUrl
            }
            recordVisitedOrigins(norm, persisted.currentUrl)
        }
        if (persisted.pageTitle.isNotBlank() && session.pageTitle.isBlank()) {
            session.pageTitle = persisted.pageTitle
        }
        session.desktopMode = persisted.desktopMode
        session.manualPinnedMode = persisted.manualPinnedModeName?.let { raw ->
            runCatching { TaskRouteMode.valueOf(raw) }.getOrNull()
        }
        session.directHosts.addAll(persisted.directHosts)
        persisted.visitedOrigins.forEach { origin ->
            extractHost(origin)?.let { host ->
                if (!isProtectedSharedAuthHost(host)) {
                    session.visitedOrigins.add(origin)
                }
            }
        }
        persisted.cookiesByOrigin.forEach { (origin, cookie) ->
            val host = extractHost(origin)
            if (host != null && !isProtectedSharedAuthHost(host) && cookie.isNotBlank()) {
                session.cookiesByOrigin.putIfAbsent(origin, cookie)
            }
        }
        if (norm == activeAccountKey) {
            restoreNonProtectedCookies(session)
        }
    }

    fun clearAccountSession(accountKey: String) {
        val norm = normalizeAccountKey(accountKey)
        val removed = synchronized(sessionsByAccount) {
            sessionsByAccount.remove(norm)
        }
        webViewsByAccount.remove(norm)
        if (removed != null) {
            snapshotAndClearNonProtectedCookies(removed)
        }
        if (norm == activeAccountKey) {
            webViewRef = WeakReference(null)
        }
    }

    fun hasAccountSession(accountKey: String): Boolean {
        val norm = normalizeAccountKey(accountKey)
        val session = synchronized(sessionsByAccount) { sessionsByAccount[norm] } ?: return false
        return session.currentUrl.startsWith("http") ||
            session.cookiesByOrigin.isNotEmpty() ||
            webViewsByAccount[norm]?.get() != null
    }

    fun hasAnyAccountSessions(): Boolean = synchronized(sessionsByAccount) {
        sessionsByAccount.keys.any { hasAccountSession(it) }
    }

    private fun recordVisitedOrigins(accountKey: String, url: String) {
        val origins = extractCookieOrigins(url)
        if (origins.isEmpty()) return
        val session = sessionFor(accountKey)
        origins.forEach { origin ->
            session.visitedOrigins.add(origin)
        }
    }

    private fun snapshotAndClearNonProtectedCookies(session: AccountSessionData) {
        snapshotNonProtectedCookies(session, clearAfter = true)
    }

    private fun snapshotNonProtectedCookies(
        session: AccountSessionData,
        clearAfter: Boolean
    ) {
        val origins = synchronized(session.visitedOrigins) { session.visitedOrigins.toList() }
        if (origins.isEmpty()) return
        runCatching {
            val cm = CookieManager.getInstance()
            origins.forEach { origin ->
                val host = extractHost(origin) ?: return@forEach
                if (isProtectedSharedAuthHost(host)) return@forEach
                val existing = cm.getCookie(origin).orEmpty()
                if (existing.isNotBlank()) {
                    session.cookiesByOrigin[origin] = existing
                    if (clearAfter) {
                        clearCookiePairsOnOrigin(cm, origin, existing)
                    }
                } else if (clearAfter) {
                    session.cookiesByOrigin.remove(origin)
                }
            }
            cm.flush()
        }
    }

    private fun restoreNonProtectedCookies(session: AccountSessionData) {
        val cookieEntries = synchronized(session.cookiesByOrigin) { session.cookiesByOrigin.toMap() }
        if (cookieEntries.isEmpty()) return
        runCatching {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cookieEntries.forEach { (origin, rawCookies) ->
                val host = extractHost(origin) ?: return@forEach
                if (isProtectedSharedAuthHost(host)) return@forEach
                rawCookies.split(';').forEach { pair ->
                    val trimmed = pair.trim()
                    if (trimmed.contains('=')) {
                        cm.setCookie(origin, "$trimmed; Path=/")
                    }
                }
            }
            cm.flush()
        }
    }

    private fun clearCookiePairsOnOrigin(cm: CookieManager, origin: String, rawCookies: String) {
        rawCookies.split(';').forEach { pair ->
            val name = pair.substringBefore('=').trim()
            if (name.isNotBlank()) {
                cm.setCookie(origin, "$name=; Max-Age=0; Path=/")
            }
        }
    }

    fun onMainFrameNetworkError(url: String?, errorCode: Int, description: String?) {
        if (suppressNextAbortError) {
            suppressNextAbortError = false
            return
        }
        val failingUrl = url?.takeIf { it.startsWith("http") && !isErrorUrl(it) } ?: currentAttemptUrl
        if (failingUrl.isBlank() || !failingUrl.startsWith("http")) return

        if (routeState.value.mode == TaskRouteMode.VPN &&
            !currentAttemptHasFallback &&
            isVpnRelevantError(errorCode, description)
        ) {
            val shortReason = description?.takeIf { it.isNotBlank() } ?: "код $errorCode"
            switchToDirectAndReload(
                url = failingUrl,
                reason = "Сбой VPN ($shortReason) — пробуем без VPN…"
            )
        } else {
            isPageLoading = false
            vpnWatchdogJob?.cancel()
        }
    }

    fun onMainFrameSslError(url: String?, primaryError: Int) {
        val cleanUrl = url?.takeIf { it.startsWith("http") } ?: currentAttemptUrl
        isPageLoading = false
        vpnWatchdogJob?.cancel()
        TaskNetworkRouter.updateStatusLabel("Ошибка SSL (код $primaryError) на ${extractHost(cleanUrl) ?: "сайте"}")
    }

    fun toggleRouteModeAndReload(preferredUrl: String? = null) {
        val nextMode = if (routeState.value.mode == TaskRouteMode.VPN) {
            TaskRouteMode.DIRECT
        } else {
            TaskRouteMode.VPN
        }
        switchRouteTo(nextMode, preferredUrl)
    }

    fun switchRouteTo(nextMode: TaskRouteMode, preferredUrl: String? = null) {
        manualPinnedMode = nextMode
        val candidateFromUi = preferredUrl?.trim()
            ?.takeIf { it.isNotBlank() && !isErrorUrl(it) && it != "about:blank" }
            ?.let(::normalizeUrl)
        val candidateFromAttempt = currentAttemptUrl.takeIf { it.startsWith("http") && !isErrorUrl(it) }
        val candidateFromWebView = webViewRef?.get()?.url?.takeIf { it.startsWith("http") && !isErrorUrl(it) }
        val url = candidateFromAttempt
            ?: candidateFromUi
            ?: candidateFromWebView
            ?: "https://www.google.com"

        val host = extractHost(url)
        if (nextMode == TaskRouteMode.DIRECT && host != null) {
            directHosts += host
        } else if (nextMode == TaskRouteMode.VPN && host != null) {
            directHosts -= host
        }

        vpnWatchdogJob?.cancel()
        val attemptId = ++currentAttemptId
        currentAttemptUrl = url
        currentAttemptHasFallback = (nextMode == TaskRouteMode.DIRECT)
        isDirectFallbackInProgress = true

        val wv = webViewRef?.get()
        if (wv != null) {
            suppressNextAbortError = true
            wv.post {
                wv.stopLoading()
                wv.clearCache(false)
            }
        }

        TaskNetworkRouter.applyRouteMode(
            context = appContext,
            mode = nextMode,
            isFallbackAttempt = false,
            statusLabel = if (nextMode == TaskRouteMode.DIRECT) {
                "Переключено: без VPN"
            } else {
                "Переключено: через VPN (Karing)"
            }
        ) { _ ->
            isDirectFallbackInProgress = false
            val targetWv = webViewRef?.get() ?: return@applyRouteMode
            targetWv.post {
                if (attemptId == currentAttemptId) {
                    isPageLoading = true
                    targetWv.loadUrl(url)
                }
            }
        }
    }

    fun restoreDefaultVpnRoute() {
        vpnWatchdogJob?.cancel()
        vpnWatchdogJob = null
        isDirectFallbackInProgress = false
        manualPinnedMode = null
        TaskNetworkRouter.restoreDefaultVpn(appContext)
    }

    fun goBack() {
        webViewRef?.get()?.let { wv ->
            if (wv.canGoBack()) wv.goBack()
        }
    }

    fun goForward() {
        webViewRef?.get()?.let { wv ->
            if (wv.canGoForward()) wv.goForward()
        }
    }

    fun reload() {
        val current = currentAttemptUrl.takeIf { it.startsWith("http") && !isErrorUrl(it) }
            ?: webViewRef?.get()?.url?.takeIf { it.startsWith("http") && !isErrorUrl(it) }
            ?: ""
        if (current.isNotBlank()) {
            prepareNavigationAttempt(current, forceFreshMode = false) { resolvedAttemptId ->
                val wv = webViewRef?.get() ?: return@prepareNavigationAttempt
                wv.post {
                    if (attemptIdValid(resolvedAttemptId)) {
                        isPageLoading = true
                        wv.loadUrl(current)
                    }
                }
            }
        } else {
            webViewRef?.get()?.reload()
        }
    }

    fun stopLoading() {
        vpnWatchdogJob?.cancel()
        vpnWatchdogJob = null
        isDirectFallbackInProgress = false
        suppressNextAbortError = true
        webViewRef?.get()?.stopLoading()
        isPageLoading = false
    }

    fun applyDesktopMode(enabled: Boolean, reload: Boolean = true) {
        activeSession().desktopMode = enabled
        val wv = webViewRef?.get() ?: return
        wv.settings.userAgentString = if (enabled) {
            DESKTOP_USER_AGENT
        } else {
            defaultMobileUserAgent ?: wv.settings.userAgentString
        }
        wv.settings.loadWithOverviewMode = enabled
        if (reload) wv.reload()
    }

    suspend fun waitForPageSettle(timeoutMs: Long = 5500L) {
        val start = System.currentTimeMillis()
        // Wait briefly in case navigation just started
        delay(250L)
        while (true) {
            val elapsed = System.currentTimeMillis() - start
            val allowExtendedForFallback = routeState.value.isFallbackAttempt ||
                isDirectFallbackInProgress ||
                (routeState.value.mode == TaskRouteMode.VPN && !currentAttemptHasFallback)
            val effectiveTimeout = if (allowExtendedForFallback) {
                maxOf(timeoutMs, VPN_TIMEOUT_MS + 6_500L)
            } else {
                timeoutMs
            }
            if ((!isPageLoading && !isDirectFallbackInProgress) || elapsed >= effectiveTimeout) {
                break
            }
            delay(200L)
        }
        delay(550L)
    }

    internal fun prepareNavigationAttempt(
        targetUrl: String,
        forceFreshMode: Boolean,
        onReadyToLoad: ((Long) -> Unit)? = null
    ): Long {
        vpnWatchdogJob?.cancel()
        val attemptId = ++currentAttemptId
        currentAttemptUrl = targetUrl
        val host = extractHost(targetUrl)
        val shouldStartDirect = when {
            manualPinnedMode == TaskRouteMode.DIRECT -> true
            manualPinnedMode == TaskRouteMode.VPN -> false
            host != null && host in directHosts -> true
            !forceFreshMode && routeState.value.mode == TaskRouteMode.DIRECT -> true
            else -> false
        }

        if (shouldStartDirect) {
            currentAttemptHasFallback = true
            TaskNetworkRouter.applyRouteMode(
                context = appContext,
                mode = TaskRouteMode.DIRECT,
                isFallbackAttempt = false,
                statusLabel = "Без VPN (${host ?: "прямое подключение"})"
            ) { _ ->
                if (attemptId == currentAttemptId) {
                    onReadyToLoad?.invoke(attemptId)
                }
            }
        } else {
            currentAttemptHasFallback = false
            TaskNetworkRouter.applyRouteMode(
                context = appContext,
                mode = TaskRouteMode.VPN,
                isFallbackAttempt = false,
                statusLabel = if (TaskNetworkRouter.isVpnActive(appContext)) {
                    "VPN (таймаут 5с)…"
                } else {
                    null
                }
            ) { _ ->
                if (attemptId == currentAttemptId) {
                    onReadyToLoad?.invoke(attemptId)
                }
            }
            startVpnWatchdog(attemptId, targetUrl)
        }
        return attemptId
    }

    private fun startVpnWatchdog(attemptId: Long, url: String) {
        vpnWatchdogJob?.cancel()
        if (!url.startsWith("http")) return
        vpnWatchdogJob = controllerScope.launch {
            delay(VPN_TIMEOUT_MS)
            if (attemptId == currentAttemptId &&
                isPageLoading &&
                routeState.value.mode == TaskRouteMode.VPN &&
                !currentAttemptHasFallback
            ) {
                switchToDirectAndReload(
                    url = url,
                    reason = "Таймаут VPN (5 сек) — пробуем без VPN…"
                )
            }
        }
    }

    internal fun switchToDirectAndReload(url: String, reason: String) {
        vpnWatchdogJob?.cancel()
        vpnWatchdogJob = null
        val attemptId = ++currentAttemptId
        currentAttemptUrl = url
        currentAttemptHasFallback = true
        isDirectFallbackInProgress = true

        extractHost(url)?.let { directHosts += it }

        val wv = webViewRef?.get()
        if (wv != null) {
            suppressNextAbortError = true
            wv.post {
                wv.stopLoading()
                wv.clearCache(false)
                TaskNetworkRouter.applyRouteMode(
                    context = appContext,
                    mode = TaskRouteMode.DIRECT,
                    isFallbackAttempt = true,
                    statusLabel = reason
                ) { _ ->
                    isDirectFallbackInProgress = false
                    if (attemptId == currentAttemptId) {
                        isPageLoading = true
                        wv.loadUrl(url)
                    }
                }
            }
        } else {
            TaskNetworkRouter.applyRouteMode(
                context = appContext,
                mode = TaskRouteMode.DIRECT,
                isFallbackAttempt = true,
                statusLabel = reason
            )
            isDirectFallbackInProgress = false
        }
    }

    fun triggerLivePreviewCapture(force: Boolean = false) {
        if (onLiveScreenshotCaptured == null) return
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastLiveCaptureMs < 900L) return
        lastLiveCaptureMs = now
        controllerScope.launch {
            if (force) delay(120L) else delay(220L)
            val wv = webViewRef?.get() ?: return@launch
            val currentUrl = wv.url?.takeIf { it.startsWith("http") && !isErrorUrl(it) }
                ?: currentAttemptUrl.takeIf { it.startsWith("http") && !isErrorUrl(it) }
                ?: return@launch
            val currentTitle = wv.title.orEmpty()
            val shot = captureScreenshotBase64() ?: return@launch
            onLiveScreenshotCaptured?.invoke(currentUrl, currentTitle, shot)
        }
    }

    suspend fun captureScreenshotBase64(maxWidthPx: Int = 720, quality: Int = 76): String? {
        val scaledBitmap = captureScaledWebViewBitmap(
            maxWidthPx = maxWidthPx,
            config = Bitmap.Config.RGB_565
        ) ?: return null

        return withContext(Dispatchers.Default) {
            try {
                val out = ByteArrayOutputStream()
                scaledBitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            } catch (_: Throwable) {
                null
            } finally {
                if (!scaledBitmap.isRecycled) {
                    scaledBitmap.recycle()
                }
            }
        }
    }

    /**
     * Renders Set-of-Mark (SoM) numbered bounding boxes matching each DomElementInfo.id
     * directly onto the captured WebView bitmap. Used on-demand (planning, review,
     * escalation, or after a failed click) to keep regular executor steps text-only.
     */
    suspend fun captureSomAnnotatedScreenshotBase64(
        elements: List<DomElementInfo>,
        maxWidthPx: Int = 720,
        quality: Int = 78
    ): String? {
        val bitmap = captureScaledWebViewBitmap(
            maxWidthPx = maxWidthPx,
            config = Bitmap.Config.ARGB_8888
        ) ?: return null

        return withContext(Dispatchers.Default) {
            try {
                if (elements.isNotEmpty()) {
                    drawSomOverlaysOnBitmap(bitmap, elements)
                }
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            } catch (_: Throwable) {
                null
            } finally {
                if (!bitmap.isRecycled) {
                    bitmap.recycle()
                }
            }
        }
    }

    private suspend fun captureScaledWebViewBitmap(
        maxWidthPx: Int,
        config: Bitmap.Config
    ): Bitmap? = withContext(Dispatchers.Main) {
        val wv = webViewRef?.get() ?: return@withContext null
        val w = wv.width
        val h = wv.height
        if (w <= 8 || h <= 8) return@withContext null
        runCatching {
            val scale = (maxWidthPx.toFloat() / w.toFloat()).coerceAtMost(1f)
            val targetW = (w * scale).toInt().coerceAtLeast(1)
            val targetH = (h * scale).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(targetW, targetH, config)
            val canvas = Canvas(bmp)
            if (scale < 0.999f) {
                canvas.scale(scale, scale)
            }
            wv.draw(canvas)
            bmp
        }.getOrNull()
    }

    suspend fun extractDomDiffSnapshot(
        previous: DomSnapshot? = lastExtractedSnapshot
    ): Pair<DomSnapshot, DomDiff> {
        val current = extractDomSnapshot()
        val diff = computeDomDiff(previous, current)
        lastExtractedSnapshot = current
        return current to diff
    }

    fun resetDomDiffBaseline() {
        lastExtractedSnapshot = null
    }

    suspend fun extractDomSnapshot(): DomSnapshot = withContext(Dispatchers.Main) {
        val wv = webViewRef?.get() ?: return@withContext DomSnapshot()
        val script = """
            (function() {
                try {
                    var vw = Math.max(window.innerWidth || 1, 1);
                    var vh = Math.max(window.innerHeight || 1, 1);
                    var selectors = 'a[href], button, input, textarea, select, [role="button"], [role="link"], [role="textbox"], [role="tab"], [role="menuitem"], [contenteditable="true"]';
                    var rawEls = document.querySelectorAll(selectors);
                    var prevTagged = document.querySelectorAll('[data-task-el-id]');
                    for (var p = 0; p < prevTagged.length; p++) {
                        prevTagged[p].removeAttribute('data-task-el-id');
                    }

                    var elements = [];
                    var idx = 0;
                    for (var i = 0; i < rawEls.length && elements.length < 45; i++) {
                        var el = rawEls[i];
                        var rect = el.getBoundingClientRect();
                        if (rect.width < 8 || rect.height < 8) continue;
                        if (rect.bottom < 0 || rect.top > vh || rect.right < 0 || rect.left > vw) continue;
                        var style = window.getComputedStyle(el);
                        if (!style || style.visibility === 'hidden' || style.display === 'none' || parseFloat(style.opacity || '1') < 0.05) continue;

                        el.setAttribute('data-task-el-id', String(idx));
                        var cx = Math.round(((rect.left + rect.right) / 2 / vw) * 1000);
                        var cy = Math.round(((rect.top + rect.bottom) / 2 / vh) * 1000);
                        var left = Math.max(0, Math.min(1000, Math.round((rect.left / vw) * 1000)));
                        var top = Math.max(0, Math.min(1000, Math.round((rect.top / vh) * 1000)));
                        var right = Math.max(left, Math.min(1000, Math.round((rect.right / vw) * 1000)));
                        var bottom = Math.max(top, Math.min(1000, Math.round((rect.bottom / vh) * 1000)));
                        var label = (
                            el.getAttribute('aria-label') ||
                            el.getAttribute('placeholder') ||
                            el.innerText ||
                            el.textContent ||
                            el.getAttribute('title') ||
                            ''
                        ).replace(/\s+/g, ' ').trim().slice(0, 70);
                        var val = (el.value !== undefined && el.value !== null) ? String(el.value).slice(0, 50) : '';
                        var href = (el.getAttribute('href') || '').slice(0, 90);
                        elements.push({
                            id: idx,
                            tag: (el.tagName || '').toLowerCase(),
                            role: (el.getAttribute('role') || '').toLowerCase(),
                            type: (el.getAttribute('type') || '').toLowerCase(),
                            label: label,
                            value: val,
                            href: href,
                            cx: Math.max(0, Math.min(1000, cx)),
                            cy: Math.max(0, Math.min(1000, cy)),
                            left: left,
                            top: top,
                            right: right,
                            bottom: bottom
                        });
                        idx++;
                    }

                    var visibleText = ((document.body && (document.body.innerText || document.body.textContent)) || '')
                        .replace(/\n{3,}/g, '\n\n')
                        .trim()
                        .slice(0, 2600);

                    return JSON.stringify({
                        url: String(window.location.href || ''),
                        title: String(document.title || ''),
                        scrollY: Math.round(window.scrollY || 0),
                        scrollHeight: Math.round((document.documentElement && document.documentElement.scrollHeight) || 0),
                        viewportWidth: Math.round(vw),
                        viewportHeight: Math.round(vh),
                        visibleText: visibleText,
                        elements: elements
                    });
                } catch (e) {
                    return JSON.stringify({ url: String(window.location.href || ''), title: String(document.title || ''), visibleText: '', elements: [] });
                }
            })();
        """.trimIndent()

        val rawWebViewUrl = wv.url.orEmpty()
        val isChromeError = isErrorUrl(rawWebViewUrl)
        val fallbackUrl = rawWebViewUrl.takeIf { !isChromeError }
            ?: currentAttemptUrl.takeIf { it.startsWith("http") }
            ?: ""
        val raw = evaluateJsSuspend(wv, script) ?: return@withContext DomSnapshot(
            url = fallbackUrl,
            title = wv.title.orEmpty(),
            isBlockedOrError = isChromeError,
            diagnosticHint = if (isChromeError) "Страница не загрузилась (chrome-error)" else null,
            stateHash = computeStateHash(fallbackUrl, emptyList())
        )
        parseDomSnapshotJson(
            raw = raw,
            fallbackUrl = fallbackUrl,
            fallbackTitle = wv.title.orEmpty(),
            isChromeError = isChromeError
        )
    }

    suspend fun executeAction(action: BrowserActionResponse, snapshot: DomSnapshot): String =
        executeActionWithOutcome(action, snapshot).message

    suspend fun executeActionWithOutcome(
        action: BrowserActionResponse,
        snapshot: DomSnapshot
    ): ActionExecutionOutcome {
        resumeDirectRouteIfNeeded()
        val beforeUrl = currentWebViewUrl().ifBlank { snapshot.url }
        val outcome = when (action.action) {
            "navigate" -> {
                val rawUrl = action.url ?: return ActionExecutionOutcome("Не указан URL для перехода", succeeded = false)
                if (!TaskAgentProtocol.isValidNavigationUrl(rawUrl)) {
                    return ActionExecutionOutcome("Небезопасный или некорректный URL: ${rawUrl.take(60)}", succeeded = false)
                }
                val normalized = normalizeUrl(rawUrl)
                prepareNavigationAttempt(normalized, forceFreshMode = true) { resolvedAttemptId ->
                    val wv = webViewRef?.get() ?: return@prepareNavigationAttempt
                    wv.post {
                        if (attemptIdValid(resolvedAttemptId)) {
                            isPageLoading = true
                            wv.loadUrl(normalized)
                        }
                    }
                }
                if (webViewRef?.get() != null) {
                    isPageLoading = true
                }
                waitForPageSettle(6500L)
                val usedDirect = routeState.value.mode == TaskRouteMode.DIRECT
                val msg = if (usedDirect) {
                    "Перешёл на $normalized (без VPN)"
                } else {
                    "Перешёл на $normalized"
                }
                ActionExecutionOutcome(msg, succeeded = true, navigated = true)
            }

            "click" -> {
                val targetId = action.elementId
                val jsStatus = if (targetId != null) {
                    withContext(Dispatchers.Main) {
                        val wv = webViewRef?.get() ?: return@withContext "NO_WEBVIEW"
                        val script = """
                            (function() {
                                var el = document.querySelector('[data-task-el-id="$targetId"]');
                                if (!el) return 'NOT_FOUND';
                                try { el.scrollIntoView({ block: 'center', inline: 'center' }); } catch(e) {}
                                try { el.focus(); } catch(e) {}
                                try {
                                    el.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
                                    el.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
                                    el.click();
                                    return 'CLICKED';
                                } catch(e) {
                                    return 'ERROR';
                                }
                            })();
                        """.trimIndent()
                        evaluateJsSuspend(wv, script)?.trim('"') ?: "ERROR"
                    }
                } else {
                    "NO_ID"
                }

                val targetEl = targetId?.let { id -> snapshot.elements.firstOrNull { it.id == id } }
                val normX = action.x ?: targetEl?.cx
                val normY = action.y ?: targetEl?.cy
                var tapPerformed = false
                if (jsStatus != "CLICKED") {
                    if (normX != null && normY != null && webViewRef?.get() != null) {
                        performCoordinateTap(normX, normY)
                        tapPerformed = true
                    } else if (jsStatus == "NOT_FOUND" || jsStatus == "NO_WEBVIEW" || jsStatus == "ERROR") {
                        return ActionExecutionOutcome("Элемент [$targetId] не найден на экране", succeeded = false)
                    } else {
                        return ActionExecutionOutcome("Не указан целевой элемент или координаты для клика", succeeded = false)
                    }
                }
                waitForPageSettle(3000L)
                val afterUrl = currentWebViewUrl().ifBlank { snapshot.url }
                val navigated = afterUrl.isNotBlank() && !urlsMatchIgnoringSlash(beforeUrl, afterUrl)
                val label = targetEl?.label?.takeIf { it.isNotBlank() }
                val coordSuffix = if (normX != null && normY != null) " (x=$normX, y=$normY)" else ""
                val msg = when {
                    label != null && targetId != null -> "Нажал [$targetId] «$label»$coordSuffix"
                    targetId != null -> "Нажал элемент [$targetId]$coordSuffix"
                    else -> "Выполнен клик$coordSuffix"
                }
                ActionExecutionOutcome(
                    message = msg,
                    succeeded = jsStatus == "CLICKED" || tapPerformed,
                    navigated = navigated
                )
            }

            "type" -> {
                val text = action.text ?: ""
                val targetId = action.elementId
                val quotedText = JSONObject.quote(text)
                val shouldSubmit = action.submit
                val status = withContext(Dispatchers.Main) {
                    val wv = webViewRef?.get() ?: return@withContext "NO_WEBVIEW"
                    val selector = if (targetId != null) {
                        "[data-task-el-id=\"$targetId\"]"
                    } else {
                        "input:not([type=\"hidden\"]), textarea, [contenteditable=\"true\"]"
                    }
                    val script = """
                        (function() {
                            var el = document.querySelector(${JSONObject.quote(selector)});
                            if (!el) return 'NOT_FOUND';
                            try { el.scrollIntoView({ block: 'center' }); } catch(e) {}
                            try { el.focus(); } catch(e) {}
                            var val = $quotedText;
                            if (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA') {
                                var proto = el.tagName === 'TEXTAREA'
                                    ? window.HTMLTextAreaElement.prototype
                                    : window.HTMLInputElement.prototype;
                                var setter = Object.getOwnPropertyDescriptor(proto, 'value');
                                if (setter && setter.set) {
                                    setter.set.call(el, val);
                                } else {
                                    el.value = val;
                                }
                                el.dispatchEvent(new Event('input', { bubbles: true }));
                                el.dispatchEvent(new Event('change', { bubbles: true }));
                            } else {
                                el.innerText = val;
                                el.dispatchEvent(new InputEvent('input', { bubbles: true, data: val }));
                            }
                            if ($shouldSubmit) {
                                el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                                el.dispatchEvent(new KeyboardEvent('keypress', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                                el.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                                var form = el.closest && el.closest('form');
                                if (form) {
                                    var btn = form.querySelector('button[type="submit"], input[type="submit"]');
                                    if (btn) {
                                        btn.click();
                                    } else if (typeof form.requestSubmit === 'function') {
                                        form.requestSubmit();
                                    } else {
                                        form.submit();
                                    }
                                }
                            }
                            return 'TYPED';
                        })();
                    """.trimIndent()
                    evaluateJsSuspend(wv, script)?.trim('"') ?: "ERROR"
                }
                if (shouldSubmit) {
                    waitForPageSettle(4500L)
                } else {
                    delay(450L)
                }
                val afterUrl = currentWebViewUrl().ifBlank { snapshot.url }
                val navigated = afterUrl.isNotBlank() && !urlsMatchIgnoringSlash(beforeUrl, afterUrl)
                if (status == "TYPED") {
                    ActionExecutionOutcome(
                        message = "Ввёл текст (${text.take(28)})${if (shouldSubmit) " + Enter" else ""}",
                        succeeded = true,
                        navigated = navigated
                    )
                } else {
                    ActionExecutionOutcome(
                        message = "Поле ввода не найдено ($status)",
                        succeeded = false,
                        navigated = navigated
                    )
                }
            }

            "wait_for" -> executeSemanticWaitFor(action, beforeUrl)

            "scroll" -> {
                val dir = action.direction.lowercase()
                when (dir) {
                    "top" -> {
                        withContext(Dispatchers.Main) {
                            webViewRef?.get()?.evaluateJavascript("window.scrollTo({top: 0, behavior: 'smooth'});", null)
                        }
                        delay(650L)
                        ActionExecutionOutcome("Прокрутил в начало страницы", succeeded = true)
                    }
                    "bottom" -> {
                        withContext(Dispatchers.Main) {
                            webViewRef?.get()?.evaluateJavascript(
                                "window.scrollTo({top: Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0), behavior: 'smooth'});",
                                null
                            )
                        }
                        delay(650L)
                        ActionExecutionOutcome("Прокрутил в конец страницы", succeeded = true)
                    }
                    else -> {
                        val isUp = dir == "up"
                        withContext(Dispatchers.Main) {
                            val wv = webViewRef?.get() ?: return@withContext
                            val factor = if (isUp) -0.72 else 0.72
                            wv.evaluateJavascript(
                                "window.scrollBy({top: Math.round((window.innerHeight || 640) * $factor), behavior: 'smooth'});",
                                null
                            )
                        }
                        delay(700L)
                        ActionExecutionOutcome(if (isUp) "Прокрутил вверх" else "Прокрутил вниз", succeeded = true)
                    }
                }
            }

            "scroll_top" -> {
                withContext(Dispatchers.Main) {
                    webViewRef?.get()?.evaluateJavascript("window.scrollTo({top: 0, behavior: 'smooth'});", null)
                }
                delay(650L)
                ActionExecutionOutcome("Прокрутил в начало страницы", succeeded = true)
            }

            "scroll_bottom" -> {
                withContext(Dispatchers.Main) {
                    webViewRef?.get()?.evaluateJavascript(
                        "window.scrollTo({top: Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0), behavior: 'smooth'});",
                        null
                    )
                }
                delay(650L)
                ActionExecutionOutcome("Прокрутил в конец страницы", succeeded = true)
            }

            "press_key" -> {
                val rawKey = action.text?.trim()?.ifBlank { "Enter" } ?: "Enter"
                val normalizedKey = when (rawKey.lowercase()) {
                    "enter", "return", "submit" -> "Enter"
                    "esc", "escape" -> "Escape"
                    "tab" -> "Tab"
                    "arrowdown", "down" -> "ArrowDown"
                    "arrowup", "up" -> "ArrowUp"
                    "backspace" -> "Backspace"
                    else -> rawKey.take(24)
                }
                val keyCode = when (normalizedKey) {
                    "Enter" -> 13
                    "Escape" -> 27
                    "Tab" -> 9
                    "ArrowDown" -> 40
                    "ArrowUp" -> 38
                    "Backspace" -> 8
                    else -> 0
                }
                val targetId = action.elementId
                val keyQuoted = JSONObject.quote(normalizedKey)
                val status = withContext(Dispatchers.Main) {
                    val wv = webViewRef?.get() ?: return@withContext "NO_WEBVIEW"
                    val targetLookup = if (targetId != null) {
                        "document.querySelector('[data-task-el-id=\"$targetId\"]') || document.activeElement || document.body"
                    } else {
                        "document.activeElement || document.body"
                    }
                    val script = """
                        (function() {
                            var el = $targetLookup;
                            if (!el) return 'NOT_FOUND';
                            try { el.focus(); } catch(e) {}
                            var opts = { key: $keyQuoted, code: $keyQuoted, keyCode: $keyCode, which: $keyCode, bubbles: true, cancelable: true };
                            el.dispatchEvent(new KeyboardEvent('keydown', opts));
                            el.dispatchEvent(new KeyboardEvent('keypress', opts));
                            el.dispatchEvent(new KeyboardEvent('keyup', opts));
                            if ($keyQuoted === 'Enter') {
                                var form = el.closest && el.closest('form');
                                if (form) {
                                    var btn = form.querySelector('button[type="submit"], input[type="submit"]');
                                    if (btn) btn.click();
                                    else if (typeof form.requestSubmit === 'function') form.requestSubmit();
                                    else form.submit();
                                }
                            }
                            return 'PRESSED';
                        })();
                    """.trimIndent()
                    evaluateJsSuspend(wv, script)?.trim('"') ?: "ERROR"
                }
                if (normalizedKey == "Enter") {
                    waitForPageSettle(3500L)
                } else {
                    delay(450L)
                }
                val afterUrl = currentWebViewUrl().ifBlank { snapshot.url }
                val navigated = afterUrl.isNotBlank() && !urlsMatchIgnoringSlash(beforeUrl, afterUrl)
                if (status == "PRESSED") {
                    ActionExecutionOutcome("Нажал клавишу $normalizedKey", succeeded = true, navigated = navigated)
                } else {
                    ActionExecutionOutcome("Не удалось нажать $normalizedKey", succeeded = false, navigated = navigated)
                }
            }

            "refresh" -> {
                reload()
                waitForPageSettle(5500L)
                ActionExecutionOutcome("Обновил текущую страницу", succeeded = true)
            }

            "switch_route" -> {
                val requested = action.direction.ifBlank { action.text.orEmpty() }.lowercase()
                val targetMode = when {
                    requested.contains("vpn") && !requested.contains("direct") && !requested.contains("без") -> TaskRouteMode.VPN
                    requested.contains("direct") || requested.contains("без") -> TaskRouteMode.DIRECT
                    routeState.value.mode == TaskRouteMode.VPN -> TaskRouteMode.DIRECT
                    else -> TaskRouteMode.VPN
                }
                switchRouteTo(targetMode, snapshot.url)
                waitForPageSettle(6500L)
                val msg = if (targetMode == TaskRouteMode.DIRECT) {
                    "Переключил браузер на прямое подключение (без VPN) и обновил"
                } else {
                    "Переключил браузер на маршрут через VPN и обновил"
                }
                ActionExecutionOutcome(msg, succeeded = true)
            }

            "back" -> {
                val wentBack = withContext(Dispatchers.Main) {
                    val wv = webViewRef?.get() ?: return@withContext false
                    if (wv.canGoBack()) {
                        isPageLoading = true
                        wv.goBack()
                        true
                    } else {
                        false
                    }
                }
                if (wentBack) {
                    waitForPageSettle(4000L)
                    ActionExecutionOutcome("Вернулся назад", succeeded = true, navigated = true)
                } else {
                    ActionExecutionOutcome("Нет предыдущей страницы", succeeded = false)
                }
            }

            "wait", "timer" -> {
                val limit = if (action.action == "timer") 120 else 10
                val secs = action.seconds.coerceIn(1, limit)
                delay(secs * 1000L)
                ActionExecutionOutcome("Подождал $secs сек.", succeeded = true)
            }

            else -> ActionExecutionOutcome("Пропустил неизвестное действие (${action.action})", succeeded = false)
        }
        triggerLivePreviewCapture(force = true)
        return outcome
    }

    private suspend fun executeSemanticWaitFor(
        action: BrowserActionResponse,
        beforeUrl: String
    ): ActionExecutionOutcome {
        val textTarget = action.text?.trim()?.takeIf { it.isNotBlank() }
        val selectorTarget = action.selector?.trim()?.takeIf { it.isNotBlank() }
        val urlContainsTarget = action.urlContains?.trim()?.takeIf { it.isNotBlank() }
        val effectiveIdleMs = when {
            action.domIdleMs != null && action.domIdleMs > 0 -> action.domIdleMs.coerceIn(150, 8_000)
            textTarget == null && selectorTarget == null && urlContainsTarget == null -> 500
            else -> null
        }
        val hardTimeoutMs = (action.timeoutMs ?: (action.seconds * 1000).takeIf { it > 0 } ?: 10_000)
            .coerceIn(800, 15_000)
            .toLong()

        val textJson = JSONObject.quote(textTarget ?: "")
        val selectorJson = JSONObject.quote(selectorTarget ?: "")
        val urlJson = JSONObject.quote(urlContainsTarget ?: "")
        val idleMsVal = effectiveIdleMs ?: -1

        // Install a lightweight MutationObserver if waiting for DOM idle or dynamic page changes
        withContext(Dispatchers.Main) {
            val wv = webViewRef?.get() ?: return@withContext
            val initObserverJs = """
                (function() {
                    try {
                        if (window.__taskDomWait && window.__taskDomWait.observer) {
                            try { window.__taskDomWait.observer.disconnect(); } catch(e) {}
                        }
                        var root = document.documentElement || document.body;
                        var st = { lastMut: Date.now(), observer: null };
                        if (root && typeof MutationObserver !== 'undefined') {
                            var obs = new MutationObserver(function() { st.lastMut = Date.now(); });
                            obs.observe(root, { childList: true, subtree: true, characterData: true, attributes: true });
                            st.observer = obs;
                        }
                        window.__taskDomWait = st;
                    } catch(e) {}
                })();
            """.trimIndent()
            wv.evaluateJavascript(initObserverJs, null)
        }

        val deadline = System.currentTimeMillis() + hardTimeoutMs
        var matched = false
        try {
            while (System.currentTimeMillis() < deadline) {
                val status = withContext(Dispatchers.Main) {
                    val wv = webViewRef?.get() ?: return@withContext "NO_WEBVIEW"
                    val checkJs = """
                        (function() {
                            try {
                                var urlTarget = $urlJson;
                                var selTarget = $selectorJson;
                                var txtTarget = $textJson;
                                var idleTarget = $idleMsVal;

                                if (urlTarget) {
                                    var href = String((window.location && window.location.href) || '').toLowerCase();
                                    if (href.indexOf(urlTarget.toLowerCase()) === -1) return 'WAITING';
                                }
                                if (selTarget) {
                                    var el = null;
                                    try { el = document.querySelector(selTarget); } catch(e) { return 'BAD_SELECTOR'; }
                                    if (!el) return 'WAITING';
                                    var st = window.getComputedStyle(el);
                                    if (st && (st.display === 'none' || st.visibility === 'hidden')) return 'WAITING';
                                    var r = el.getBoundingClientRect();
                                    if (r.width <= 0 && r.height <= 0) return 'WAITING';
                                }
                                if (txtTarget) {
                                    var bodyTxt = ((document.body && (document.body.innerText || document.body.textContent)) || '').toLowerCase();
                                    if (bodyTxt.indexOf(txtTarget.toLowerCase()) === -1) return 'WAITING';
                                }
                                if (idleTarget > 0) {
                                    var lastMut = (window.__taskDomWait && window.__taskDomWait.lastMut) || 0;
                                    if (!lastMut) {
                                        var root = document.documentElement || document.body;
                                        var stObj = { lastMut: Date.now(), observer: null };
                                        if (root && typeof MutationObserver !== 'undefined') {
                                            var obs = new MutationObserver(function() { stObj.lastMut = Date.now(); });
                                            obs.observe(root, { childList: true, subtree: true, characterData: true, attributes: true });
                                            stObj.observer = obs;
                                        }
                                        window.__taskDomWait = stObj;
                                        return 'WAITING';
                                    }
                                    if ((Date.now() - lastMut) < idleTarget) return 'WAITING';
                                }
                                return 'MATCHED';
                            } catch(e) {
                                return 'WAITING';
                            }
                        })();
                    """.trimIndent()
                    evaluateJsSuspend(wv, checkJs)?.trim('"') ?: "WAITING"
                }
                if (status == "MATCHED") {
                    matched = true
                    break
                }
                if (status == "BAD_SELECTOR" || status == "NO_WEBVIEW") {
                    break
                }
                delay(160L)
            }
        } finally {
            withContext(Dispatchers.Main) {
                webViewRef?.get()?.evaluateJavascript(
                    "try { if (window.__taskDomWait && window.__taskDomWait.observer) window.__taskDomWait.observer.disconnect(); delete window.__taskDomWait; } catch(e) {}",
                    null
                )
            }
        }

        val afterUrl = currentWebViewUrl().ifBlank { beforeUrl }
        val navigated = afterUrl.isNotBlank() && !urlsMatchIgnoringSlash(beforeUrl, afterUrl)
        val descParts = buildList {
            if (textTarget != null) add("текст «${textTarget.take(24)}»")
            if (selectorTarget != null) add("селектор «${selectorTarget.take(24)}»")
            if (urlContainsTarget != null) add("URL «${urlContainsTarget.take(24)}»")
            if (effectiveIdleMs != null) add("тишина DOM ${effectiveIdleMs}мс")
        }.joinToString(", ")

        return if (matched) {
            ActionExecutionOutcome(
                message = "Дождался ($descParts)",
                succeeded = true,
                navigated = navigated
            )
        } else {
            ActionExecutionOutcome(
                message = "Таймаут wait_for (${hardTimeoutMs}мс): $descParts",
                succeeded = false,
                navigated = navigated
            )
        }
    }

    private suspend fun currentWebViewUrl(): String = withContext(Dispatchers.Main) {
        val raw = webViewRef?.get()?.url.orEmpty()
        if (isErrorUrl(raw)) "" else raw
    }

    private suspend fun performCoordinateTap(normX: Int, normY: Int) {
        withContext(Dispatchers.Main) {
            val wv = webViewRef?.get() ?: return@withContext
            val px = (normX.coerceIn(0, 1000) / 1000f) * wv.width.coerceAtLeast(1)
            val py = (normY.coerceIn(0, 1000) / 1000f) * wv.height.coerceAtLeast(1)
            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0)
            val up = MotionEvent.obtain(downTime, downTime + 45L, MotionEvent.ACTION_UP, px, py, 0)
            wv.dispatchTouchEvent(down)
            wv.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
        }
    }

    fun flushCookies() {
        runCatching { CookieManager.getInstance().flush() }
    }

    fun getCookiesForUrl(url: String): String {
        val cleanUrl = url.trim().takeIf { it.startsWith("http") } ?: return ""
        return runCatching { CookieManager.getInstance().getCookie(cleanUrl).orEmpty() }.getOrDefault("")
    }

    fun applyCookiesToUrl(url: String, rawCookieInput: String): Int {
        val originUrl = extractOriginUrl(url) ?: return 0
        recordVisitedOrigins(activeAccountKey, url)
        val assignments = TaskAgentProtocol.parseCookieAssignments(rawCookieInput)
        if (assignments.isEmpty()) return 0
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        assignments.forEach { cookieStr ->
            cm.setCookie(originUrl, cookieStr)
        }
        cm.flush()
        reload()
        return assignments.size
    }

    fun clearCookiesForUrl(url: String): Int {
        val originUrl = extractOriginUrl(url) ?: return 0
        val cm = CookieManager.getInstance()
        val existing = cm.getCookie(originUrl).orEmpty()
        if (existing.isBlank()) return 0
        var cleared = 0
        existing.split(';').forEach { pair ->
            val name = pair.substringBefore('=').trim()
            if (name.isNotBlank()) {
                cm.setCookie(originUrl, "$name=; Max-Age=0; Path=/")
                cleared++
            }
        }
        cm.flush()
        reload()
        return cleared
    }

    private suspend fun evaluateJsSuspend(webView: WebView, script: String): String? =
        suspendCancellableCoroutine { cont ->
            webView.evaluateJavascript(script) { value ->
                if (cont.isActive) cont.resume(value)
            }
        }

    private fun parseDomSnapshotJson(
        raw: String,
        fallbackUrl: String,
        fallbackTitle: String,
        isChromeError: Boolean = false
    ): DomSnapshot {
        return runCatching {
            val unquoted = JSONTokener(raw).nextValue() as? String ?: raw
            val obj = JSONObject(unquoted)
            val arr = obj.optJSONArray("elements")
            val els = mutableListOf<DomElementInfo>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val cx = item.optInt("cx", 500)
                    val cy = item.optInt("cy", 500)
                    els += DomElementInfo(
                        id = item.optInt("id", i),
                        tag = item.optString("tag"),
                        role = item.optString("role"),
                        type = item.optString("type"),
                        label = item.optString("label"),
                        value = item.optString("value"),
                        href = item.optString("href"),
                        cx = cx,
                        cy = cy,
                        left = item.optInt("left", (cx - 25).coerceIn(0, 1000)),
                        top = item.optInt("top", (cy - 18).coerceIn(0, 1000)),
                        right = item.optInt("right", (cx + 25).coerceIn(0, 1000)),
                        bottom = item.optInt("bottom", (cy + 18).coerceIn(0, 1000))
                    )
                }
            }
            val rawUrl = obj.optString("url")
            val resolvedUrl = if (rawUrl.isNotBlank() && !isErrorUrl(rawUrl)) rawUrl else fallbackUrl
            val resolvedTitle = obj.optString("title").ifBlank { fallbackTitle }
            val visibleText = obj.optString("visibleText")
            val scrollHeight = obj.optInt("scrollHeight", 0)
            val diagnostic = detectBlockOrErrorHint(
                url = resolvedUrl,
                title = resolvedTitle,
                visibleText = visibleText,
                scrollHeight = scrollHeight,
                elementsCount = els.size,
                isChromeError = isChromeError || isErrorUrl(rawUrl)
            )
            DomSnapshot(
                url = resolvedUrl,
                title = resolvedTitle,
                scrollY = obj.optInt("scrollY", 0),
                scrollHeight = scrollHeight,
                viewportWidth = obj.optInt("viewportWidth", 0),
                viewportHeight = obj.optInt("viewportHeight", 0),
                visibleText = visibleText,
                elements = els,
                isBlockedOrError = diagnostic != null,
                diagnosticHint = diagnostic,
                stateHash = computeStateHash(resolvedUrl, els)
            )
        }.getOrDefault(
            DomSnapshot(
                url = fallbackUrl,
                title = fallbackTitle,
                isBlockedOrError = isChromeError,
                diagnosticHint = if (isChromeError) "Страница не загрузилась (chrome-error)" else null,
                stateHash = computeStateHash(fallbackUrl, emptyList())
            )
        )
    }

    private fun detectBlockOrErrorHint(
        url: String,
        title: String,
        visibleText: String,
        scrollHeight: Int,
        elementsCount: Int,
        isChromeError: Boolean
    ): String? {
        if (isChromeError) return "Ошибка загрузки страницы в WebView (возможно, нужен режим Без VPN)"
        val combined = "${title.lowercase()}\n${visibleText.take(800).lowercase()}"
        return when {
            combined.contains("err_timed_out") ||
                combined.contains("err_connection") ||
                combined.contains("err_name_not_resolved") ||
                combined.contains("веб-страница недоступна") ||
                combined.contains("не удается получить доступ") ||
                combined.contains("не удаётся получить доступ") ->
                "Сетевая ошибка или таймаут подключения — попробуй switch_route (direct) или refresh"
            combined.contains("checking your browser") ||
                combined.contains("just a moment") ||
                combined.contains("verify you are human") ||
                combined.contains("attention required") ||
                combined.contains("cloudflare") && elementsCount <= 4 ->
                "Проверка защиты от ботов / капча — может потребоваться need_human или короткий таймер"
            combined.contains("403 forbidden") ||
                combined.contains("access denied") ||
                combined.contains("доступ запрещен") ||
                combined.contains("доступ запрещён") ->
                "Доступ к сайту ограничен (403/Access Denied) — попробуй switch_route или need_human"
            url.startsWith("http") && visibleText.isBlank() && elementsCount == 0 && scrollHeight <= 10 ->
                "Пустая страница без DOM-контента — можно обновить (refresh) или подождать (timer)"
            else -> null
        }
    }

    companion object {
        const val VPN_TIMEOUT_MS = 5_000L

        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        fun normalizeUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return "https://www.google.com"
            if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
            return if (trimmed.contains('.') && !trimmed.contains(' ')) {
                "https://$trimmed"
            } else {
                "https://www.google.com/search?q=${java.net.URLEncoder.encode(trimmed, "UTF-8")}"
            }
        }

        fun normalizeAccountKey(authUser: String?): String =
            PlaygroundWebBridge.normalizeAuthUserValue(authUser)

        internal fun isProtectedSharedAuthHost(host: String): Boolean {
            val low = host.trim().lowercase()
            if (low.isBlank()) return true
            return low == "google.com" || low.endsWith(".google.com") ||
                low == "youtube.com" || low.endsWith(".youtube.com") ||
                low == "youtu.be" ||
                low == "gstatic.com" || low.endsWith(".gstatic.com") ||
                low == "googleapis.com" || low.endsWith(".googleapis.com") ||
                low == "googleusercontent.com" || low.endsWith(".googleusercontent.com") ||
                low == "arena.ai" || low.endsWith(".arena.ai") ||
                low == "lmarena.ai" || low.endsWith(".lmarena.ai")
        }

        internal fun extractCookieOrigins(url: String): List<String> {
            val clean = url.trim().takeIf { it.startsWith("http") } ?: return emptyList()
            val uri = runCatching { URI(clean) }.getOrNull() ?: return emptyList()
            val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return emptyList()
            val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return emptyList()
            if (isProtectedSharedAuthHost(host)) return emptyList()
            val result = linkedSetOf("$scheme://$host/")
            val parts = host.split('.').filter { it.isNotBlank() }
            if (parts.size >= 3) {
                val parentHost = parts.takeLast(2).joinToString(".")
                if (!isProtectedSharedAuthHost(parentHost)) {
                    result.add("$scheme://$parentHost/")
                }
            }
            return result.toList()
        }

        internal fun urlsMatchIgnoringSlash(a: String?, b: String?): Boolean {
            if (a.isNullOrBlank() || b.isNullOrBlank()) return false
            return a.trim().trimEnd('/') == b.trim().trimEnd('/')
        }

        internal fun extractHost(url: String): String? {
            val clean = url.trim().takeIf { it.startsWith("http") } ?: return null
            return runCatching { URI(clean).host?.lowercase()?.takeIf { it.isNotBlank() } }.getOrNull()
        }

        internal fun isVpnRelevantError(errorCode: Int, description: String?): Boolean {
            if (errorCode in setOf(
                    WebViewClient.ERROR_TIMEOUT,
                    WebViewClient.ERROR_CONNECT,
                    WebViewClient.ERROR_HOST_LOOKUP,
                    WebViewClient.ERROR_IO,
                    WebViewClient.ERROR_PROXY_AUTHENTICATION,
                    WebViewClient.ERROR_FAILED_SSL_HANDSHAKE,
                    WebViewClient.ERROR_TOO_MANY_REQUESTS
                )
            ) {
                return true
            }
            val desc = description?.uppercase().orEmpty()
            return desc.contains("TIMED_OUT") ||
                desc.contains("CONNECTION_RESET") ||
                desc.contains("CONNECTION_CLOSED") ||
                desc.contains("CONNECTION_REFUSED") ||
                desc.contains("NAME_NOT_RESOLVED") ||
                desc.contains("EMPTY_RESPONSE") ||
                desc.contains("HTTP2_PROTOCOL_ERROR") ||
                desc.contains("QUIC_PROTOCOL_ERROR") ||
                desc.contains("SOCKET_NOT_CONNECTED") ||
                desc.contains("TUNNEL_CONNECTION_FAILED") ||
                desc.contains("PROXY") ||
                desc.contains("ADDRESS_UNREACHABLE") ||
                desc.contains("NETWORK_CHANGED") ||
                desc.contains("SSL")
        }

        private fun extractOriginUrl(url: String): String? {
            val clean = url.trim().takeIf { it.startsWith("http") } ?: return null
            return runCatching {
                val uri = URI(clean)
                val host = uri.host ?: return null
                "${uri.scheme}://$host/"
            }.getOrNull()
        }

        fun computeStateHash(url: String, elements: List<DomElementInfo>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val normalizedUrl = url.trim().trimEnd('/')
            digest.update(normalizedUrl.toByteArray(Charsets.UTF_8))
            digest.update('\n'.code.toByte())
            elements.forEach { el ->
                val line = "${el.id}|${el.tag}|${el.role}|${el.type}|${el.label}|${el.value}|${el.href}|${el.cx / 4}|${el.cy / 4}\n"
                digest.update(line.toByteArray(Charsets.UTF_8))
            }
            return digest.digest().take(8).joinToString("") { "%02x".format(it) }
        }

        fun computeDomDiff(previous: DomSnapshot?, current: DomSnapshot): DomDiff {
            val resolvedHash = current.stateHash.ifBlank { computeStateHash(current.url, current.elements) }
            val sameUrl = previous != null &&
                current.url.isNotBlank() &&
                urlsMatchIgnoringSlash(previous.url, current.url)
            if (!sameUrl || previous == null) {
                return DomDiff(
                    url = current.url,
                    title = current.title,
                    stateHash = resolvedHash,
                    isFullSnapshot = true,
                    scrollY = current.scrollY,
                    scrollHeight = current.scrollHeight,
                    scrollPercent = current.scrollPercent,
                    viewportWidth = current.viewportWidth,
                    viewportHeight = current.viewportHeight,
                    addedOrChangedElements = current.elements,
                    removedElementIds = emptyList(),
                    visibleText = current.visibleText,
                    textChanged = true,
                    isBlockedOrError = current.isBlockedOrError,
                    diagnosticHint = current.diagnosticHint
                )
            }

            val prevById = previous.elements.associateBy { it.id }
            val curIds = current.elements.map { it.id }.toSet()
            val addedOrChanged = current.elements.filter { el ->
                val prev = prevById[el.id]
                prev == null ||
                    prev.tag != el.tag ||
                    prev.label != el.label ||
                    prev.value != el.value ||
                    prev.href != el.href ||
                    kotlin.math.abs(prev.cx - el.cx) > 12 ||
                    kotlin.math.abs(prev.cy - el.cy) > 12
            }
            val removedIds = previous.elements
                .map { it.id }
                .filter { it !in curIds }
            val textChanged = previous.visibleText.trim() != current.visibleText.trim()

            return DomDiff(
                url = current.url,
                title = current.title,
                stateHash = resolvedHash,
                isFullSnapshot = false,
                scrollY = current.scrollY,
                scrollHeight = current.scrollHeight,
                scrollPercent = current.scrollPercent,
                viewportWidth = current.viewportWidth,
                viewportHeight = current.viewportHeight,
                addedOrChangedElements = addedOrChanged,
                removedElementIds = removedIds,
                visibleText = if (textChanged) current.visibleText else "",
                textChanged = textChanged,
                isBlockedOrError = current.isBlockedOrError,
                diagnosticHint = current.diagnosticHint
            )
        }

        internal fun drawSomOverlaysOnBitmap(
            bitmap: Bitmap,
            elements: List<DomElementInfo>
        ) {
            val canvas = Canvas(bitmap)
            val w = bitmap.width.toFloat().coerceAtLeast(1f)
            val h = bitmap.height.toFloat().coerceAtLeast(1f)
            val strokeW = (w / 260f).coerceIn(2f, 4f)
            val textSizePx = (w / 42f).coerceIn(14f, 24f)

            val palette = intArrayOf(
                Color.rgb(0, 210, 255),   // Cyan
                Color.rgb(255, 179, 0),   // Amber
                Color.rgb(255, 64, 129),  // Pink
                Color.rgb(105, 240, 174), // Mint
                Color.rgb(179, 136, 255)  // Violet
            )

            val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokeW
            }
            val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }
            val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = textSizePx
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            }
            val metrics = badgeTextPaint.fontMetrics
            val badgeH = (metrics.descent - metrics.ascent) + 6f

            elements.take(45).forEachIndexed { idx, el ->
                val color = palette[idx % palette.size]
                boxPaint.color = color
                badgeBgPaint.color = Color.argb(230, 18, 22, 30)

                val hasBounds = el.right > el.left && el.bottom > el.top
                val leftPx: Float
                val topPx: Float
                val rightPx: Float
                val bottomPx: Float
                if (hasBounds) {
                    leftPx = (el.left.coerceIn(0, 1000) / 1000f) * w
                    topPx = (el.top.coerceIn(0, 1000) / 1000f) * h
                    rightPx = (el.right.coerceIn(0, 1000) / 1000f) * w
                    bottomPx = (el.bottom.coerceIn(0, 1000) / 1000f) * h
                } else {
                    val cxPx = (el.cx.coerceIn(0, 1000) / 1000f) * w
                    val cyPx = (el.cy.coerceIn(0, 1000) / 1000f) * h
                    val half = (w / 34f).coerceIn(14f, 28f)
                    leftPx = (cxPx - half).coerceAtLeast(1f)
                    topPx = (cyPx - half).coerceAtLeast(1f)
                    rightPx = (cxPx + half).coerceAtMost(w - 1f)
                    bottomPx = (cyPx + half).coerceAtMost(h - 1f)
                }

                canvas.drawRect(leftPx, topPx, rightPx, bottomPx, boxPaint)

                val label = "${el.id}"
                val textW = badgeTextPaint.measureText(label)
                val badgeW = textW + 10f
                val badgeLeft = leftPx.coerceIn(0f, (w - badgeW).coerceAtLeast(0f))
                val badgeTop = if (topPx >= badgeH) topPx - badgeH else topPx.coerceAtMost((h - badgeH).coerceAtLeast(0f))
                val badgeRect = RectF(badgeLeft, badgeTop, badgeLeft + badgeW, badgeTop + badgeH)
                canvas.drawRoundRect(badgeRect, 4f, 4f, badgeBgPaint)
                canvas.drawRoundRect(badgeRect, 4f, 4f, boxPaint)
                canvas.drawText(
                    label,
                    badgeLeft + 5f,
                    badgeTop - metrics.ascent + 2f,
                    badgeTextPaint
                )
            }
        }
    }
}
