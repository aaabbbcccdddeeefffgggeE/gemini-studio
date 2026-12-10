package com.example.ui.webview

import android.webkit.WebView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

enum class ArenaStatus {
    READY,
    LOADING,
    CHALLENGE_REQUIRED,
    WRONG_PAGE
}

data class ArenaReadiness(
    val status: ArenaStatus,
    val url: String = "",
    val selectedModel: String = "",
    val turnCount: Int = 0
)

data class ArenaSendResult(
    val sent: Boolean,
    val status: String,
    val beforeTurnCount: Int = 0,
    val selectedModel: String = "",
    val message: String? = null
)

data class ArenaPollSnapshot(
    val status: String = "WAITING",
    val answerText: String = "",
    val isGenerating: Boolean = true,
    val errorText: String? = null,
    val turnCount: Int = 0,
    val url: String = ""
)

/**
 * Automates https://arena.ai/?mode=direct in a background WebView slot,
 * selecting Claude Haiku (Sonnet 5.5 Haiku / Haiku High and High reasoning effort
 * when available) as the browser executor for Mode 1.
 */
object ArenaWebBridge {

    const val ARENA_DIRECT_URL = "https://arena.ai/?mode=direct"

    fun isArenaHost(url: String?): Boolean {
        val lower = url?.lowercase().orEmpty()
        return lower.contains("://arena.ai") ||
            lower.contains(".arena.ai") ||
            lower.contains("lmarena.ai")
    }

    suspend fun inspectReadiness(webView: WebView): ArenaReadiness = withContext(Dispatchers.Main) {
        val raw = evaluateJsSuspend(webView, INSPECT_ARENA_READINESS_JS)
        parseReadinessJson(raw)
    }

    suspend fun awaitReady(webView: WebView, timeoutMs: Long = 20_000L): ArenaReadiness {
        val deadline = System.currentTimeMillis() + timeoutMs
        var readiness = inspectReadiness(webView)
        while ((readiness.status == ArenaStatus.LOADING || readiness.status == ArenaStatus.WRONG_PAGE) &&
            System.currentTimeMillis() < deadline
        ) {
            delay(360L)
            readiness = inspectReadiness(webView)
        }
        return readiness
    }

    suspend fun openDirectChat(webView: WebView) {
        withContext(Dispatchers.Main) {
            webView.loadUrl(ARENA_DIRECT_URL)
        }
    }

    suspend fun ensureDirectClaudeHaikuHigh(webView: WebView): String {
        val initialCheck = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var href = String((window.location && window.location.href) || '');
                    // Switch to Direct Chat tab if Side-by-Side / Battle is currently active
                    if (href.indexOf('mode=direct') === -1) {
                        var modeBtns = queryAllDeep(document, 'button, a, [role="tab"], [role="menuitem"]');
                        for (var m = 0; m < modeBtns.length; m++) {
                            var mt = (modeBtns[m].innerText || modeBtns[m].textContent || '').trim().toLowerCase();
                            if (mt === 'direct chat' || mt === 'direct') {
                                var r = modeBtns[m].getBoundingClientRect();
                                if (r.width > 20 && r.height > 12) {
                                    try { modeBtns[m].click(); } catch (e) {}
                                    break;
                                }
                            }
                        }
                    }

                    // Try enabling High reasoning / thinking effort if toggle exists
                    var thinkBtns = queryAllDeep(document, 'button, [role="radio"], [role="option"], [role="switch"]');
                    for (var t = 0; t < thinkBtns.length; t++) {
                        var tb = thinkBtns[t];
                        var tt = ((tb.innerText || tb.textContent || '') + ' ' + (tb.getAttribute('aria-label') || '')).trim().toLowerCase();
                        if ((tt === 'high' || tt.indexOf('thinking: high') !== -1 || tt.indexOf('reasoning: high') !== -1 || tt.indexOf('effort: high') !== -1) &&
                            tb.getAttribute('aria-pressed') !== 'true' && tb.getAttribute('aria-checked') !== 'true') {
                            try { tb.click(); } catch (e) {}
                        }
                    }

                    // Locate model combobox/trigger
                    var triggers = queryAllDeep(
                        document,
                        'button[role="combobox"], [role="combobox"], [data-testid*="model" i] button, ' +
                        'button[aria-haspopup="listbox"], button[aria-label*="model" i], button'
                    );
                    for (var i = 0; i < triggers.length; i++) {
                        var tr = triggers[i];
                        var rect = tr.getBoundingClientRect();
                        if (rect.width < 40 || rect.height < 16) continue;
                        var label = (tr.innerText || tr.textContent || '').replace(/\s+/g, ' ').trim();
                        var low = label.toLowerCase();
                        if (low.indexOf('haiku') !== -1) {
                            return 'ALREADY:' + label;
                        }
                        if (tr.getAttribute('role') === 'combobox' ||
                            tr.getAttribute('aria-haspopup') === 'listbox' ||
                            low.indexOf('select a model') !== -1 ||
                            low.indexOf('choose a model') !== -1 ||
                            /\b(gpt|claude|gemini|deepseek|llama|qwen|mistral|grok|o3|o4)\b/i.test(low)) {
                            try { tr.click(); return 'OPENED_DROPDOWN'; } catch (e) {}
                        }
                    }
                    return 'NO_TRIGGER';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }

        if (initialCheck.startsWith("ALREADY:")) {
            return initialCheck.removePrefix("ALREADY:")
        }
        if (initialCheck != "OPENED_DROPDOWN") {
            return ""
        }

        delay(320L)

        // Type filter query if dropdown has search input, then click Claude Haiku (preferring 5.5/4.5 + High/thinking)
        val filtered = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var inputs = queryAllDeep(document, '[role="listbox"] input, [role="dialog"] input, input[placeholder*="Search" i], input[placeholder*="model" i]');
                    for (var i = 0; i < inputs.length; i++) {
                        var inp = inputs[i];
                        var r = inp.getBoundingClientRect();
                        if (r.width > 30 && r.height > 12) {
                            var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                            if (setter) setter.call(inp, 'haiku'); else inp.value = 'haiku';
                            inp.dispatchEvent(new Event('input', { bubbles: true }));
                            return 'TYPED';
                        }
                    }
                    return 'NO_FILTER';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }
        if (filtered == "TYPED") delay(240L)

        val picked = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var opts = queryAllDeep(document, '[role="option"], [role="menuitem"], li[data-value], button');
                    var best = null;
                    var bestScore = -1;
                    for (var i = 0; i < opts.length; i++) {
                        var el = opts[i];
                        var rect = el.getBoundingClientRect();
                        if (rect.width < 24 || rect.height < 14) continue;
                        var txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
                        if (!txt || txt.length > 120) continue;
                        var low = txt.toLowerCase();
                        var score = 0;
                        if (low.indexOf('haiku') !== -1) {
                            score = 100;
                            if (low.indexOf('claude') !== -1) score += 20;
                            if (low.indexOf('5.5') !== -1) score += 30;
                            else if (low.indexOf('4.5') !== -1) score += 22;
                            if (low.indexOf('high') !== -1) score += 25;
                            if (low.indexOf('thinking') !== -1 || low.indexOf('reasoning') !== -1) score += 15;
                        } else if (low.indexOf('claude') !== -1 && low.indexOf('sonnet') !== -1 && low.indexOf('5.5') !== -1) {
                            score = 65;
                            if (low.indexOf('high') !== -1) score += 15;
                        } else if (low.indexOf('claude') !== -1 && low.indexOf('5.5') !== -1) {
                            score = 50;
                        }
                        if (score > bestScore) {
                            bestScore = score;
                            best = { el: el, label: txt };
                        }
                    }
                    if (best && bestScore >= 50) {
                        try { best.el.click(); } catch (e) {}
                        return best.label;
                    }
                    return '';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }
        delay(220L)

        // Check once more for High reasoning toggle if selecting model exposed it
        withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var btns = queryAllDeep(document, 'button, [role="radio"], [role="switch"]');
                    for (var i = 0; i < btns.length; i++) {
                        var b = btns[i];
                        var r = b.getBoundingClientRect();
                        if (r.width < 12 || r.height < 12) continue;
                        var txt = ((b.innerText || b.textContent || '') + ' ' + (b.getAttribute('aria-label') || '')).trim().toLowerCase();
                        if (txt === 'high' || txt.indexOf('reasoning: high') !== -1 || txt.indexOf('effort: high') !== -1 || txt.indexOf('thinking: high') !== -1) {
                            if (b.getAttribute('aria-pressed') !== 'true' && b.getAttribute('aria-checked') !== 'true') {
                                try { b.click(); } catch (e) {}
                            }
                            return 'HIGH';
                        }
                    }
                    return 'NONE';
                })();
                """.trimIndent()
            )
        }

        return picked
    }

    suspend fun ensureDirectClaudeSonnet55High(webView: WebView): String =
        ensureDirectClaudeHaikuHigh(webView)

    suspend fun sendPrompt(
        webView: WebView,
        promptText: String
    ): ArenaSendResult {
        val readiness = inspectReadiness(webView)
        if (readiness.status == ArenaStatus.CHALLENGE_REQUIRED) {
            return ArenaSendResult(sent = false, status = "CHALLENGE_REQUIRED")
        }
        if (readiness.status != ArenaStatus.READY) {
            return ArenaSendResult(sent = false, status = readiness.status.name)
        }

        val selectedModel = ensureDirectClaudeHaikuHigh(webView)
            .ifBlank { readiness.selectedModel }

        val quotedPrompt = JSONObject.quote(promptText)
        val fillRaw = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var turns = queryAllDeep(document, '[data-testid*="message" i], [data-message-author-role], .prose, .markdown-body, article');
                    var inp = findArenaInput();
                    if (!inp) {
                        return JSON.stringify({ sent: false, status: 'INPUT_NOT_FOUND', beforeTurnCount: turns.length });
                    }
                    inp.focus();
                    if (inp.tagName === 'TEXTAREA' || inp.tagName === 'INPUT') {
                        var proto = inp.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                        var setter = Object.getOwnPropertyDescriptor(proto, 'value').set;
                        if (setter) setter.call(inp, $quotedPrompt); else inp.value = $quotedPrompt;
                        inp.dispatchEvent(new Event('input', { bubbles: true }));
                        inp.dispatchEvent(new Event('change', { bubbles: true }));
                    } else {
                        inp.innerText = $quotedPrompt;
                        inp.dispatchEvent(new InputEvent('input', { bubbles: true, data: $quotedPrompt }));
                    }
                    return JSON.stringify({ sent: true, status: 'FILLED', beforeTurnCount: turns.length });
                })();
                """.trimIndent()
            )
        }

        val fillParsed = parseSendResultJson(fillRaw, selectedModel = selectedModel)
        if (!fillParsed.sent) return fillParsed

        val deadline = System.currentTimeMillis() + 5_000L
        var clicked = false
        while (System.currentTimeMillis() < deadline) {
            delay(180L)
            val clickRes = withContext(Dispatchers.Main) {
                evaluateJsSuspend(
                    webView,
                    """
                    (function() {
                        $QUERY_ALL_DEEP_JS
                        var turnsNow = queryAllDeep(document, '[data-testid*="message" i], [data-message-author-role], .prose, .markdown-body, article').length;
                        if (turnsNow > ${fillParsed.beforeTurnCount}) return 'ALREADY_STARTED';
                        var sendBtns = queryAllDeep(document, 'button[type="submit"], button[aria-label*="Send" i], button[aria-label*="Submit" i], form button');
                        for (var i = 0; i < sendBtns.length; i++) {
                            var b = sendBtns[i];
                            if (b.disabled || b.getAttribute('aria-disabled') === 'true') continue;
                            var r = b.getBoundingClientRect();
                            if (r.width < 12 || r.height < 12) continue;
                            var aria = (b.getAttribute('aria-label') || b.innerText || '').toLowerCase();
                            if (aria.indexOf('stop') !== -1 || aria.indexOf('attach') !== -1 || aria.indexOf('upload') !== -1) continue;
                            try { b.click(); return 'CLICKED'; } catch (e) {}
                        }
                        var inp = findArenaInput();
                        if (inp) {
                            inp.focus();
                            inp.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                            return 'ENTER_SENT';
                        }
                        return 'WAITING';
                    })();
                    """.trimIndent()
                )?.trim('"').orEmpty()
            }
            if (clickRes == "ALREADY_STARTED" || clickRes == "CLICKED" || clickRes == "ENTER_SENT") {
                clicked = true
                break
            }
        }

        if (!clicked) {
            return ArenaSendResult(
                sent = false,
                status = "SEND_NOT_STARTED",
                beforeTurnCount = fillParsed.beforeTurnCount,
                selectedModel = selectedModel,
                message = "Не удалось нажать кнопку отправки в Arena AI."
            )
        }

        return ArenaSendResult(
            sent = true,
            status = "SENT",
            beforeTurnCount = fillParsed.beforeTurnCount,
            selectedModel = selectedModel
        )
    }

    suspend fun pollTurn(webView: WebView, beforeTurnCount: Int): ArenaPollSnapshot =
        withContext(Dispatchers.Main) {
            val raw = evaluateJsSuspend(webView, buildPollScript(beforeTurnCount))
            parsePollSnapshotJson(raw)
        }

    suspend fun stopGeneration(webView: WebView) {
        withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var btns = queryAllDeep(document, 'button[aria-label*="Stop" i], button[data-testid*="stop" i], button');
                    for (var i = 0; i < btns.length; i++) {
                        var b = btns[i];
                        var txt = ((b.getAttribute('aria-label') || '') + ' ' + (b.innerText || '')).toLowerCase();
                        if (txt.indexOf('stop') !== -1) {
                            try { b.click(); return 'STOPPED'; } catch (e) {}
                        }
                    }
                    return 'NONE';
                })();
                """.trimIndent()
            )
        }
    }

    internal fun parseReadinessJson(raw: String?): ArenaReadiness {
        if (raw.isNullOrBlank() || raw == "null") {
            return ArenaReadiness(status = ArenaStatus.LOADING)
        }
        return runCatching {
            val unquoted = JSONTokener(raw).nextValue() as? String ?: raw
            val obj = JSONObject(unquoted)
            val status = runCatching {
                ArenaStatus.valueOf(obj.optString("status", "LOADING"))
            }.getOrDefault(ArenaStatus.LOADING)
            ArenaReadiness(
                status = status,
                url = obj.optString("url"),
                selectedModel = obj.optString("selectedModel"),
                turnCount = obj.optInt("turnCount", 0)
            )
        }.getOrDefault(ArenaReadiness(status = ArenaStatus.LOADING))
    }

    private fun parseSendResultJson(raw: String?, selectedModel: String): ArenaSendResult {
        if (raw.isNullOrBlank() || raw == "null") {
            return ArenaSendResult(sent = false, status = "JS_EMPTY", selectedModel = selectedModel)
        }
        return runCatching {
            val unquoted = JSONTokener(raw).nextValue() as? String ?: raw
            val obj = JSONObject(unquoted)
            ArenaSendResult(
                sent = obj.optBoolean("sent", false),
                status = obj.optString("status", "UNKNOWN"),
                beforeTurnCount = obj.optInt("beforeTurnCount", 0),
                selectedModel = selectedModel,
                message = obj.optString("message").takeIf { it.isNotBlank() }
            )
        }.getOrDefault(ArenaSendResult(sent = false, status = "PARSE_ERROR", selectedModel = selectedModel))
    }

    internal fun parsePollSnapshotJson(raw: String?): ArenaPollSnapshot {
        if (raw.isNullOrBlank() || raw == "null") {
            return ArenaPollSnapshot()
        }
        return runCatching {
            val unquoted = JSONTokener(raw).nextValue() as? String ?: raw
            val obj = JSONObject(unquoted)
            ArenaPollSnapshot(
                status = obj.optString("status", "WAITING"),
                answerText = obj.optString("answerText"),
                isGenerating = obj.optBoolean("isGenerating", true),
                errorText = obj.optString("errorText").takeIf { it.isNotBlank() },
                turnCount = obj.optInt("turnCount", 0),
                url = obj.optString("url")
            )
        }.getOrDefault(ArenaPollSnapshot())
    }

    private fun buildPollScript(beforeTurnCount: Int): String = """
        (function() {
            $QUERY_ALL_DEEP_JS
            var currentUrl = String((window.location && window.location.href) || '');
            var bodyTxt = (document.body && document.body.innerText || '').toLowerCase();
            if (/verify you are human|just a moment|checking your browser|cloudflare/i.test(bodyTxt) ||
                document.querySelector('iframe[src*="challenges.cloudflare.com"]')) {
                return JSON.stringify({ status: 'CHALLENGE_REQUIRED', isGenerating: false, url: currentUrl });
            }

            var stopBtns = queryAllDeep(document, 'button[aria-label*="Stop" i], button[data-testid*="stop" i]');
            var isGenerating = false;
            for (var s = 0; s < stopBtns.length; s++) {
                var r = stopBtns[s].getBoundingClientRect();
                if (r.width > 6 && r.height > 6) { isGenerating = true; break; }
            }

            // Look for rate limit / error banners
            var errNodes = queryAllDeep(document, '[role="alert"], .toast, [class*="error" i], [class*="alert" i]');
            var errText = '';
            for (var e = 0; e < errNodes.length; e++) {
                var en = errNodes[e];
                var er = en.getBoundingClientRect ? en.getBoundingClientRect() : null;
                if (!er || er.width <= 4 || er.height <= 4) continue;
                var txt = (en.innerText || en.textContent || '').trim();
                if (txt && /rate[\s_-]*limit|exceeded|too many|quota|error|429|sign in|log in/i.test(txt)) {
                    errText = txt;
                    break;
                }
            }

            // Extract latest assistant message after user's prompt
            var allMsgNodes = queryAllDeep(document, '[data-testid*="message" i], [data-message-author-role], .prose, .markdown-body, article');
            var candidates = [];
            for (var i = 0; i < allMsgNodes.length; i++) {
                var node = allMsgNodes[i];
                if (node.closest && node.closest('nav, header, aside, form, [contenteditable="true"]')) continue;
                if (node.parentElement && node.parentElement.closest &&
                    node.parentElement.closest('.prose, .markdown-body')) continue;
                var roleAttr = (node.getAttribute('data-message-author-role') || '').toLowerCase();
                var testIdAttr = (node.getAttribute('data-testid') || '').toLowerCase();
                if (roleAttr === 'user' || /\buser\b/.test(testIdAttr)) continue;
                var cloned = node.cloneNode(true);
                var noise = cloned.querySelectorAll('button, [role="button"], svg, script, style, textarea');
                for (var n = 0; n < noise.length; n++) {
                    if (noise[n].parentNode) noise[n].parentNode.removeChild(noise[n]);
                }
                var t = (cloned.innerText || cloned.textContent || '').trim();
                if (!t || t.indexOf('Главная цель пользователя:') === 0) continue;
                candidates.push(t);
            }
            var answerText = '';
            if (allMsgNodes.length > $beforeTurnCount && candidates.length > 0) {
                answerText = candidates[candidates.length - 1];
            } else if (candidates.length > 0 && $beforeTurnCount === 0) {
                answerText = candidates[candidates.length - 1];
            }

            return JSON.stringify({
                status: errText && !answerText ? 'ERROR' : (isGenerating ? 'STREAMING' : (answerText ? 'DONE' : 'WAITING')),
                answerText: answerText,
                isGenerating: isGenerating,
                errorText: errText,
                turnCount: allMsgNodes.length,
                url: currentUrl
            });
        })();
    """.trimIndent()

    private suspend fun evaluateJsSuspend(webView: WebView, script: String): String? =
        suspendCancellableCoroutine { cont ->
            webView.evaluateJavascript(script) { value ->
                if (cont.isActive) cont.resume(value)
            }
        }

    private const val QUERY_ALL_DEEP_JS = """
        function queryAllDeep(root, selector, out) {
            out = out || [];
            if (!root || !root.querySelectorAll) return out;
            var direct = root.querySelectorAll(selector);
            for (var i = 0; i < direct.length; i++) out.push(direct[i]);
            var all = root.querySelectorAll('*');
            for (var j = 0; j < all.length; j++) {
                if (all[j].shadowRoot) queryAllDeep(all[j].shadowRoot, selector, out);
            }
            return out;
        }
        function findArenaInput() {
            var selectors = [
                'textarea[placeholder*="Enter your prompt" i]',
                'textarea[placeholder*="Ask" i]',
                'textarea[placeholder*="Message" i]',
                'textarea',
                '[contenteditable="true"][role="textbox"]'
            ];
            for (var i = 0; i < selectors.length; i++) {
                var list = queryAllDeep(document, selectors[i]);
                for (var j = 0; j < list.length; j++) {
                    var r = list[j].getBoundingClientRect();
                    if (r.width > 80 && r.height > 20 && !list[j].disabled) return list[j];
                }
            }
            return null;
        }
    """

    private val INSPECT_ARENA_READINESS_JS = """
        (function() {
            $QUERY_ALL_DEEP_JS
            var url = String((window.location && window.location.href) || '');
            var host = String((window.location && window.location.hostname) || '').toLowerCase();
            if (host.indexOf('arena.ai') === -1 && host.indexOf('lmarena.ai') === -1) {
                return JSON.stringify({ status: 'WRONG_PAGE', url: url, selectedModel: '', turnCount: 0 });
            }
            var bodyTxt = (document.body && document.body.innerText || '').toLowerCase();
            if (/verify you are human|just a moment|checking your browser|enable javascript and cookies/i.test(bodyTxt) ||
                document.querySelector('iframe[src*="challenges.cloudflare.com"]')) {
                return JSON.stringify({ status: 'CHALLENGE_REQUIRED', url: url, selectedModel: '', turnCount: 0 });
            }
            var inp = findArenaInput();
            if (!inp) {
                if (/sign in|log in to continue|sign up to continue/i.test(bodyTxt)) {
                    return JSON.stringify({ status: 'CHALLENGE_REQUIRED', url: url, selectedModel: '', turnCount: 0 });
                }
                return JSON.stringify({ status: 'LOADING', url: url, selectedModel: '', turnCount: 0 });
            }
            var selectedModel = '';
            var triggers = queryAllDeep(document, 'button[role="combobox"], [role="combobox"], button[aria-haspopup="listbox"]');
            for (var i = 0; i < triggers.length; i++) {
                var t = (triggers[i].innerText || triggers[i].textContent || '').replace(/\s+/g, ' ').trim();
                if (t) { selectedModel = t; break; }
            }
            var turns = queryAllDeep(document, '[data-testid*="message" i], [data-message-author-role], .prose, .markdown-body, article').length;
            return JSON.stringify({ status: 'READY', url: url, selectedModel: selectedModel, turnCount: turns });
        })();
    """.trimIndent()
}
