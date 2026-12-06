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
                var pageTitle = (document.title || '').trim();
                var turns = [];

                function cleanText(el) {
                    if (!el) return '';
                    var clone = el.cloneNode(true);
                    var noise = clone.querySelectorAll(
                        'button, mat-icon, [role="button"], .turn-actions, .actions-container, ' +
                        '.turn-footer, ms-thought-chunk, .thought-container, .thinking-panel, ' +
                        'mat-expansion-panel-header, .mat-mdc-button-touch-target, svg, script, style'
                    );
                    for (var n = 0; n < noise.length; n++) {
                        if (noise[n] && noise[n].parentNode) {
                            noise[n].parentNode.removeChild(noise[n]);
                        }
                    }
                    var contentBlocks = clone.querySelectorAll(
                        '.turn-content, .user-prompt-container, .model-prompt-container, ' +
                        'ms-text-chunk, ms-cmark-node, .markdown-body, .prose'
                    );
                    if (contentBlocks && contentBlocks.length > 0) {
                        var parts = [];
                        for (var c = 0; c < contentBlocks.length; c++) {
                            var blk = contentBlocks[c];
                            var parentMatched = blk.parentElement && blk.parentElement.closest(
                                '.turn-content, .user-prompt-container, .model-prompt-container, ms-text-chunk, ms-cmark-node, .markdown-body, .prose'
                            );
                            if (parentMatched) continue;
                            var txt = (blk.innerText || blk.textContent || '').trim();
                            if (txt.length > 0) parts.push(txt);
                        }
                        if (parts.length > 0) {
                            return parts.join('\n\n').trim();
                        }
                    }
                    return (clone.innerText || clone.textContent || '').trim();
                }

                function detectRole(el, index) {
                    var roleAttr = (
                        el.getAttribute('data-turn-role') ||
                        el.getAttribute('data-message-author-role') ||
                        el.getAttribute('data-role') ||
                        ''
                    ).toLowerCase();
                    if (roleAttr.indexOf('model') !== -1 || roleAttr.indexOf('assistant') !== -1) return 'model';
                    if (roleAttr.indexOf('user') !== -1 || roleAttr.indexOf('human') !== -1) return 'user';

                    if (el.querySelector('[data-turn-role="model"], [data-message-author-role="assistant"], .model-prompt-container')) return 'model';
                    if (el.querySelector('[data-turn-role="user"], [data-message-author-role="user"], .user-prompt-container')) return 'user';

                    var cls = (el.className || '').toString().toLowerCase();
                    if (cls.indexOf('model') !== -1 || cls.indexOf('assistant') !== -1 || cls.indexOf('bot') !== -1) return 'model';
                    if (cls.indexOf('user') !== -1 || cls.indexOf('human') !== -1) return 'user';
                    return index % 2 === 0 ? 'user' : 'model';
                }

                function pushTurn(el, index) {
                    var text = cleanText(el);
                    if (!text || text.length === 0) return;
                    text = text.replace(/^(User|Model|Gemini|Assistant)\s*\n+/i, '').trim();
                    if (!text) return;
                    turns.push({ role: detectRole(el, index), text: text });
                }

                // 1. Google AI Studio primary turn elements (top-level only)
                var aiTurns = document.querySelectorAll('ms-chat-turn');
                if (aiTurns && aiTurns.length > 0) {
                    for (var i = 0; i < aiTurns.length; i++) {
                        pushTurn(aiTurns[i], i);
                    }
                }

                // 2. Role-tagged containers (AI Studio / Arena / ChatGPT-style) without nested duplicates
                if (turns.length === 0) {
                    var roleSelector = '[data-turn-role], [data-message-author-role], .chat-turn-container, [data-testid*="message"]';
                    var candidates = document.querySelectorAll(roleSelector);
                    for (var j = 0; j < candidates.length; j++) {
                        var el = candidates[j];
                        if (el.parentElement && el.parentElement.closest(roleSelector)) continue;
                        pushTurn(el, turns.length);
                    }
                }

                // 3. System instruction if visible in AI Studio
                var sysText = '';
                var sysEl = document.querySelector('textarea[aria-label*="system" i], textarea[placeholder*="system" i]');
                if (sysEl && sysEl.value) {
                    sysText = sysEl.value.trim();
                }

                if (turns.length === 0) {
                    // Only capture user's active prompt editor if they wrote something; never dump full page UI chrome
                    var promptEl = document.querySelector('textarea[aria-label*="prompt" i], textarea[placeholder*="Type something" i], textarea[placeholder*="Ask" i]');
                    var draftVal = promptEl && promptEl.value ? promptEl.value.trim() : '';
                    if (draftVal.length > 0) {
                        turns.push({ role: 'user', text: draftVal });
                    }
                }

                if (turns.length === 0) {
                    return JSON.stringify({ title: pageTitle, messages: [] });
                }
                var out = { title: pageTitle, messages: turns };
                if (sysText.length > 0) out.systemInstruction = sysText;
                return JSON.stringify(out);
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
                val msgs = obj.optJSONArray("messages")
                if (msgs != null && msgs.length() > 0) {
                    title to unquoted
                } else {
                    title to null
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
