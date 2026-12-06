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

    fun hasAttachedWebView(): Boolean = webViewRef?.get() != null

    fun extractPageConversation(onResult: (title: String?, payload: String?) -> Unit) {
        val webView = webViewRef?.get()
        if (webView == null) {
            onResult(null, null)
            return
        }
        val script = """
            (function() {
                var pageTitle = document.title || '';
                var turns = [];
                var turnEls = document.querySelectorAll('ms-chat-turn, [data-turn-role], .chat-turn-container, [data-message-author-role]');
                if (turnEls && turnEls.length > 0) {
                    for (var i = 0; i < turnEls.length; i++) {
                        var el = turnEls[i];
                        var rawRole = (el.getAttribute('data-turn-role') || el.getAttribute('data-message-author-role') || el.className || '').toLowerCase();
                        var isUser = rawRole.indexOf('user') !== -1 || !!el.querySelector('[data-turn-role="user"], .user-prompt-container');
                        var isModel = rawRole.indexOf('model') !== -1 || rawRole.indexOf('assistant') !== -1 || !!el.querySelector('[data-turn-role="model"], .model-prompt-container');
                        var role = isModel && !isUser ? 'model' : (isUser ? 'user' : (i % 2 === 0 ? 'user' : 'model'));
                        var text = (el.innerText || '').trim();
                        if (text.length > 0) {
                            turns.push({ role: role, text: text });
                        }
                    }
                }
                if (turns.length === 0) {
                    var bodyText = (document.body && document.body.innerText ? document.body.innerText : '').trim();
                    if (bodyText.length > 0) {
                        return JSON.stringify({ title: pageTitle, text: bodyText.slice(0, 40000) });
                    }
                    return JSON.stringify({ title: pageTitle, text: '' });
                }
                return JSON.stringify({ title: pageTitle, messages: turns });
            })();
        """.trimIndent()
        webView.evaluateJavascript(script) { raw ->
            if (raw.isNullOrBlank() || raw == "null") {
                onResult(null, null)
                return@evaluateJavascript
            }
            val parsedResult = runCatching {
                val unquoted = org.json.JSONTokener(raw).nextValue() as? String ?: raw
                val obj = JSONObject(unquoted)
                val title = obj.optString("title").takeIf { it.isNotBlank() }
                if (obj.has("messages")) {
                    title to unquoted
                } else {
                    title to obj.optString("text").takeIf { it.isNotBlank() }
                }
            }.getOrNull()
            onResult(parsedResult?.first, parsedResult?.second)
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
