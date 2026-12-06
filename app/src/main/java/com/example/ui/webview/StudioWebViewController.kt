package com.example.ui.webview

import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import org.json.JSONObject
import java.lang.ref.WeakReference

class StudioWebViewController {
    private var webViewRef: WeakReference<WebView>? = null
    private var defaultMobileUserAgent: String? = null

    fun attach(webView: WebView, desktopMode: Boolean, textZoomPercent: Int) {
        webViewRef = WeakReference(webView)
        if (defaultMobileUserAgent == null) {
            defaultMobileUserAgent = buildCleanMobileUserAgent(
                WebSettings.getDefaultUserAgent(webView.context)
            )
        }
        applyDesktopMode(desktopMode, reload = false)
        setTextZoom(textZoomPercent)
    }

    fun loadUrl(url: String) {
        webViewRef?.get()?.loadUrl(url)
    }

    fun goBack() {
        webViewRef?.get()?.let {
            if (it.canGoBack()) it.goBack()
        }
    }

    fun goForward() {
        webViewRef?.get()?.let {
            if (it.canGoForward()) it.goForward()
        }
    }

    fun reload() {
        webViewRef?.get()?.reload()
    }

    fun stopLoading() {
        webViewRef?.get()?.stopLoading()
    }

    fun scrollToTop() {
        webViewRef?.get()?.evaluateJavascript("window.scrollTo({top: 0, behavior: 'smooth'});", null)
    }

    fun findAll(query: String) {
        webViewRef?.get()?.findAllAsync(query)
    }

    fun findNext(forward: Boolean) {
        webViewRef?.get()?.findNext(forward)
    }

    fun clearFind() {
        webViewRef?.get()?.clearMatches()
    }

    fun setTextZoom(percent: Int) {
        webViewRef?.get()?.settings?.textZoom = percent.coerceIn(75, 150)
    }

    fun applyDesktopMode(enabled: Boolean, reload: Boolean) {
        val webView = webViewRef?.get() ?: return
        val settings = webView.settings
        settings.userAgentString = if (enabled) {
            DESKTOP_USER_AGENT
        } else {
            defaultMobileUserAgent ?: buildCleanMobileUserAgent(settings.userAgentString)
        }
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = enabled
        if (reload) {
            webView.reload()
        }
    }

    fun clearCache() {
        webViewRef?.get()?.clearCache(true)
    }

    fun clearCookiesAndReload(fallbackUrl: String) {
        val cookieManager = CookieManager.getInstance()
        cookieManager.removeAllCookies {
            cookieManager.flush()
            webViewRef?.get()?.apply {
                clearCache(true)
                clearHistory()
                loadUrl(fallbackUrl)
            }
        }
    }

    fun injectPromptText(text: String, onResult: (Boolean) -> Unit) {
        val webView = webViewRef?.get()
        if (webView == null) {
            onResult(false)
            return
        }
        val quoted = JSONObject.quote(text)
        val script = """
            (function() {
                var value = $quoted;
                var selectors = [
                    'textarea[aria-label*="prompt" i]',
                    'textarea[aria-label*="Type something" i]',
                    'textarea[placeholder]',
                    'textarea',
                    '[contenteditable="true"][role="textbox"]',
                    '[contenteditable="true"]'
                ];
                var target = null;
                for (var i = 0; i < selectors.length; i++) {
                    var list = document.querySelectorAll(selectors[i]);
                    for (var j = 0; j < list.length; j++) {
                        var el = list[j];
                        var rect = el.getBoundingClientRect();
                        if (rect.width > 40 && rect.height > 20 && !el.disabled) {
                            target = el;
                            break;
                        }
                    }
                    if (target) break;
                }
                if (!target) return "NOT_FOUND";
                target.focus();
                if (target.tagName === 'TEXTAREA' || target.tagName === 'INPUT') {
                    var proto = target.tagName === 'TEXTAREA'
                        ? window.HTMLTextAreaElement.prototype
                        : window.HTMLInputElement.prototype;
                    var setter = Object.getOwnPropertyDescriptor(proto, 'value').set;
                    if (setter) {
                        setter.call(target, value);
                    } else {
                        target.value = value;
                    }
                    target.dispatchEvent(new Event('input', { bubbles: true }));
                    target.dispatchEvent(new Event('change', { bubbles: true }));
                    return "OK";
                } else {
                    target.innerText = value;
                    target.dispatchEvent(new InputEvent('input', { bubbles: true, data: value }));
                    return "OK";
                }
            })();
        """.trimIndent()
        webView.evaluateJavascript(script) { result ->
            val ok = result?.contains("OK") == true
            onResult(ok)
        }
    }

    private fun buildCleanMobileUserAgent(rawUa: String): String {
        return rawUa
            .replace("; wv", "")
            .replace("Version/4.0 ", "")
    }

    companion object {
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
