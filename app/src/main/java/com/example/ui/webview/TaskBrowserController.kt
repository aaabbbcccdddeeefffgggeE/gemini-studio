package com.example.ui.webview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.util.Base64
import android.view.MotionEvent
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.example.data.TaskAgentProtocol
import com.example.model.BrowserActionResponse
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
import java.util.Collections
import kotlin.coroutines.resume

class TaskBrowserController {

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

    private var currentAttemptId: Long = 0L
    private var currentAttemptUrl: String = ""
    private var currentAttemptHasFallback: Boolean = false
    private var vpnWatchdogJob: Job? = null
    private var manualPinnedMode: TaskRouteMode? = null
    private val directHosts = Collections.synchronizedSet(mutableSetOf<String>())

    fun attach(webView: WebView, desktopMode: Boolean = false) {
        appContext = webView.context.applicationContext
        TaskNetworkRouter.ensureInitialized(webView.context)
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

    fun loadUrl(url: String) {
        val target = normalizeUrl(url)
        prepareNavigationAttempt(target, forceFreshMode = true)
        webViewRef?.get()?.post {
            isPageLoading = true
            webViewRef?.get()?.loadUrl(target)
        }
    }

    fun onPageStarted(url: String) {
        isPageLoading = true
        val clean = url.trim()
        if (!clean.startsWith("http")) return
        if (isDirectFallbackInProgress) return

        val host = extractHost(clean)
        if (clean != currentAttemptUrl) {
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
        }
    }

    fun onPageFinished(url: String?) {
        if (isDirectFallbackInProgress) return
        val clean = url.orEmpty()
        if (clean.startsWith("data:text/html,chromewebdata")) {
            return
        }
        isPageLoading = false
        vpnWatchdogJob?.cancel()
        vpnWatchdogJob = null
        val currentMode = routeState.value.mode
        TaskNetworkRouter.updateStatusLabel(
            if (currentMode == TaskRouteMode.DIRECT) "Открыто без VPN" else null
        )
    }

    fun onMainFrameNetworkError(url: String?, errorCode: Int, description: String?) {
        if (suppressNextAbortError) {
            suppressNextAbortError = false
            return
        }
        val failingUrl = url?.takeIf { it.startsWith("http") } ?: currentAttemptUrl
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

    fun toggleRouteModeAndReload() {
        val nextMode = if (routeState.value.mode == TaskRouteMode.VPN) {
            TaskRouteMode.DIRECT
        } else {
            TaskRouteMode.VPN
        }
        manualPinnedMode = nextMode
        val url = (webViewRef?.get()?.url?.takeIf { it.startsWith("http") } ?: currentAttemptUrl)
            .ifBlank { "https://www.google.com" }
        val host = extractHost(url)
        if (nextMode == TaskRouteMode.DIRECT && host != null) {
            directHosts += host
        } else if (nextMode == TaskRouteMode.VPN && host != null) {
            directHosts -= host
        }

        vpnWatchdogJob?.cancel()
        currentAttemptId++
        currentAttemptUrl = url
        currentAttemptHasFallback = (nextMode == TaskRouteMode.DIRECT)

        TaskNetworkRouter.applyRouteMode(
            context = appContext,
            mode = nextMode,
            isFallbackAttempt = false,
            statusLabel = if (nextMode == TaskRouteMode.DIRECT) {
                "Переключено: без VPN"
            } else {
                "Переключено: через VPN (Karing)"
            }
        )
        webViewRef?.get()?.post {
            suppressNextAbortError = true
            webViewRef?.get()?.stopLoading()
            isPageLoading = true
            webViewRef?.get()?.loadUrl(url)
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
        val current = webViewRef?.get()?.url?.takeIf { it.startsWith("http") } ?: currentAttemptUrl
        if (current.isNotBlank()) {
            prepareNavigationAttempt(current, forceFreshMode = false)
        }
        webViewRef?.get()?.reload()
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

    internal fun prepareNavigationAttempt(targetUrl: String, forceFreshMode: Boolean) {
        vpnWatchdogJob?.cancel()
        currentAttemptId++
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
            )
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
            )
            startVpnWatchdog(currentAttemptId, targetUrl)
        }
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
        currentAttemptHasFallback = true
        isDirectFallbackInProgress = true

        extractHost(url)?.let { directHosts += it }

        val wv = webViewRef?.get()
        if (wv != null) {
            suppressNextAbortError = true
            wv.post {
                wv.stopLoading()
                TaskNetworkRouter.applyRouteMode(
                    context = appContext,
                    mode = TaskRouteMode.DIRECT,
                    isFallbackAttempt = true,
                    statusLabel = reason
                )
                isPageLoading = true
                isDirectFallbackInProgress = false
                wv.loadUrl(url)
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

    suspend fun captureScreenshotBase64(maxWidthPx: Int = 900, quality: Int = 72): String? {
        val rawBitmap = withContext(Dispatchers.Main) {
            val wv = webViewRef?.get() ?: return@withContext null
            val w = wv.width
            val h = wv.height
            if (w <= 8 || h <= 8) return@withContext null
            runCatching {
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                wv.draw(canvas)
                bmp
            }.getOrNull()
        } ?: return null

        return withContext(Dispatchers.Default) {
            var workingBitmap = rawBitmap
            try {
                if (rawBitmap.width > maxWidthPx) {
                    val ratio = maxWidthPx.toFloat() / rawBitmap.width.toFloat()
                    val scaledHeight = (rawBitmap.height * ratio).toInt().coerceAtLeast(1)
                    val scaled = Bitmap.createScaledBitmap(rawBitmap, maxWidthPx, scaledHeight, true)
                    if (scaled != rawBitmap) {
                        rawBitmap.recycle()
                        workingBitmap = scaled
                    }
                }
                val out = ByteArrayOutputStream()
                workingBitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            } catch (_: Throwable) {
                null
            } finally {
                if (!workingBitmap.isRecycled) {
                    workingBitmap.recycle()
                }
            }
        }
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
                            cy: Math.max(0, Math.min(1000, cy))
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

        val raw = evaluateJsSuspend(wv, script) ?: return@withContext DomSnapshot(
            url = wv.url.orEmpty(),
            title = wv.title.orEmpty()
        )
        parseDomSnapshotJson(raw, fallbackUrl = wv.url.orEmpty(), fallbackTitle = wv.title.orEmpty())
    }

    suspend fun executeAction(action: BrowserActionResponse, snapshot: DomSnapshot): String {
        return when (action.action) {
            "navigate" -> {
                val rawUrl = action.url ?: return "Не указан URL для перехода"
                val normalized = normalizeUrl(rawUrl)
                prepareNavigationAttempt(normalized, forceFreshMode = true)
                withContext(Dispatchers.Main) {
                    val wv = webViewRef?.get() ?: return@withContext
                    isPageLoading = true
                    wv.loadUrl(normalized)
                }
                waitForPageSettle(6500L)
                val usedDirect = routeState.value.mode == TaskRouteMode.DIRECT
                if (usedDirect) {
                    "Перешёл на $normalized (без VPN)"
                } else {
                    "Перешёл на $normalized"
                }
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
                if (jsStatus != "CLICKED") {
                    if (normX != null && normY != null) {
                        performCoordinateTap(normX, normY)
                    } else if (jsStatus == "NOT_FOUND") {
                        return "Элемент [$targetId] не найден на экране"
                    }
                }
                waitForPageSettle(3000L)
                val label = targetEl?.label?.takeIf { it.isNotBlank() }
                val coordSuffix = if (normX != null && normY != null) " (x=$normX, y=$normY)" else ""
                when {
                    label != null && targetId != null -> "Нажал [$targetId] «$label»$coordSuffix"
                    targetId != null -> "Нажал элемент [$targetId]$coordSuffix"
                    else -> "Выполнен клик$coordSuffix"
                }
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
                    delay(500L)
                }
                if (status == "TYPED") {
                    "Ввёл текст (${text.take(28)})${if (shouldSubmit) " + Enter" else ""}"
                } else {
                    "Поле ввода не найдено ($status)"
                }
            }

            "scroll" -> {
                val isUp = action.direction.equals("up", ignoreCase = true)
                withContext(Dispatchers.Main) {
                    val wv = webViewRef?.get() ?: return@withContext
                    val factor = if (isUp) -0.72 else 0.72
                    wv.evaluateJavascript(
                        "window.scrollBy({top: Math.round((window.innerHeight || 640) * $factor), behavior: 'smooth'});",
                        null
                    )
                }
                delay(750L)
                if (isUp) "Прокрутил вверх" else "Прокрутил вниз"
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
                    "Вернулся назад"
                } else {
                    "Нет предыдущей страницы"
                }
            }

            "wait" -> {
                delay(action.seconds * 1000L)
                "Подождал ${action.seconds} сек."
            }

            else -> "Пропустил неизвестное действие (${action.action})"
        }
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

    private fun parseDomSnapshotJson(raw: String, fallbackUrl: String, fallbackTitle: String): DomSnapshot {
        return runCatching {
            val unquoted = JSONTokener(raw).nextValue() as? String ?: raw
            val obj = JSONObject(unquoted)
            val arr = obj.optJSONArray("elements")
            val els = mutableListOf<DomElementInfo>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    els += DomElementInfo(
                        id = item.optInt("id", i),
                        tag = item.optString("tag"),
                        role = item.optString("role"),
                        type = item.optString("type"),
                        label = item.optString("label"),
                        value = item.optString("value"),
                        href = item.optString("href"),
                        cx = item.optInt("cx", 500),
                        cy = item.optInt("cy", 500)
                    )
                }
            }
            DomSnapshot(
                url = obj.optString("url").ifBlank { fallbackUrl },
                title = obj.optString("title").ifBlank { fallbackTitle },
                scrollY = obj.optInt("scrollY", 0),
                scrollHeight = obj.optInt("scrollHeight", 0),
                viewportWidth = obj.optInt("viewportWidth", 0),
                viewportHeight = obj.optInt("viewportHeight", 0),
                visibleText = obj.optString("visibleText"),
                elements = els
            )
        }.getOrDefault(DomSnapshot(url = fallbackUrl, title = fallbackTitle))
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
    }
}
