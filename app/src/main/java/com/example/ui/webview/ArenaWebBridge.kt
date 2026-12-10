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
    val url: String = "",
    val responderModel: String = "",
    val randomBattleDetected: Boolean = false,
    val skipClicked: Boolean = false
)

/**
 * Automates https://arena.ai/?mode=direct in a background WebView slot,
 * selecting claude-haiku-5.5-high (never Max/Router) and skipping Random Battles.
 */
object ArenaWebBridge {

    const val ARENA_DIRECT_URL = "https://arena.ai/?mode=direct"

    fun isArenaHost(url: String?): Boolean {
        val lower = url?.lowercase().orEmpty()
        return lower.contains("://arena.ai") ||
            lower.contains(".arena.ai") ||
            lower.contains("lmarena.ai")
    }

    fun isHaikuModelLabel(label: String?): Boolean {
        val low = label?.trim()?.lowercase().orEmpty()
        if (low.isBlank()) return false
        return low.contains("haiku") &&
            !low.contains("max") &&
            !low.contains("router") &&
            !low.contains("2 model") &&
            !low.contains("+1")
    }

    fun isWrongResponderModel(modelLabel: String?): Boolean {
        val low = modelLabel?.trim()?.lowercase().orEmpty()
        if (low.isBlank()) return false
        if (low.contains("haiku")) return false
        return Regex("""\bmax\b|\brouter\b|deepseek|mimo|qwen|kimi|gpt-|gemini|llama|grok|inkling|hy4|mistral|minimax|muse-ember""")
            .containsMatchIn(low)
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

    suspend fun skipRandomBattleIfPresent(webView: WebView): Boolean {
        val clicked = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var skipped = findAndClickSkipBattleButton();
                    if (skipped) return 'SKIPPED:' + skipped;
                    return '';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }
        if (clicked.startsWith("SKIPPED:")) {
            delay(450L)
            return true
        }
        return false
    }

    suspend fun ensureDirectClaudeHaikuHigh(webView: WebView): String {
        for (attempt in 0 until 2) {
            val selected = ensureDirectClaudeHaikuHighAttempt(webView)
            if (isHaikuModelLabel(selected)) {
                return selected
            }
            if (attempt == 0) {
                delay(350L)
            }
        }
        return inspectReadiness(webView).selectedModel
    }

    private suspend fun ensureDirectClaudeHaikuHighAttempt(webView: WebView): String {
        val initialCheck = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    // 1. Skip any active Random Battle prompt first
                    findAndClickSkipBattleButton();

                    var href = String((window.location && window.location.href) || '');
                    // 2. Switch to Direct Chat mode if Battle / Side-by-Side is currently active
                    var modeBtn = findArenaModeTrigger();
                    var modeTxt = modeBtn ? ((modeBtn.innerText || modeBtn.textContent || '').trim().toLowerCase()) : '';
                    if (href.indexOf('mode=direct') === -1 || (modeTxt && modeTxt.indexOf('direct') === -1)) {
                        if (modeBtn) {
                            try { modeBtn.click(); } catch (e) {}
                        }
                        var modeItems = queryAllDeep(document, 'button, a, [role="tab"], [role="menuitem"], [role="option"]');
                        for (var m = 0; m < modeItems.length; m++) {
                            var mt = (modeItems[m].innerText || modeItems[m].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                            if (mt === 'direct chat' || mt === 'direct') {
                                var mr = modeItems[m].getBoundingClientRect();
                                if (mr.width > 20 && mr.height > 12) {
                                    try { modeItems[m].click(); } catch (e) {}
                                    break;
                                }
                            }
                        }
                    }

                    // 3. Try enabling standalone High reasoning toggle if one exists
                    enableHighReasoningToggle();

                    // 4. If model sheet is already open, proceed straight to selection
                    if (isModelPickerOpen()) {
                        return 'PICKER_ALREADY_OPEN';
                    }

                    // 5. Inspect currently selected model trigger (handles "Max", "claude-haiku-5.5-high", etc.)
                    var tr = findArenaModelTrigger();
                    if (!tr) return 'NO_TRIGGER';
                    var label = (tr.innerText || tr.textContent || '').replace(/\s+/g, ' ').trim();
                    var low = label.toLowerCase();
                    if (low.indexOf('haiku') !== -1 &&
                        low.indexOf('max') === -1 &&
                        low.indexOf('router') === -1 &&
                        low.indexOf('2 model') === -1 &&
                        low.indexOf('+1') === -1 &&
                        low.indexOf(',') === -1) {
                        return 'ALREADY:' + label;
                    }
                    try {
                        tr.click();
                        return 'OPENED_DROPDOWN';
                    } catch (e) {
                        return 'NO_TRIGGER';
                    }
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }

        if (initialCheck.startsWith("ALREADY:")) {
            return initialCheck.removePrefix("ALREADY:")
        }
        if (initialCheck != "OPENED_DROPDOWN" && initialCheck != "PICKER_ALREADY_OPEN") {
            return ""
        }

        delay(340L)

        // Click "Deselect all" if present (so Max/Router or any 2nd comparison model is cleared!)
        val deselected = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var btns = queryAllDeep(document, 'button, a, [role="button"], span');
                    for (var i = 0; i < btns.length; i++) {
                        var b = btns[i];
                        var r = b.getBoundingClientRect();
                        if (r.width < 24 || r.height < 12) continue;
                        var txt = (b.innerText || b.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                        if (txt === 'deselect all' || txt === 'clear all' || txt === 'clear selection') {
                            try { b.click(); return 'DESELECTED'; } catch (e) {}
                        }
                    }
                    return 'NONE';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }
        if (deselected == "DESELECTED") {
            delay(200L)
        }

        // Type 'haiku' in Search models input
        val filtered = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var inputs = queryAllDeep(document, 'input[placeholder*="Search" i], input[placeholder*="model" i], input[type="search"], [role="listbox"] input, [role="dialog"] input');
                    for (var i = 0; i < inputs.length; i++) {
                        var inp = inputs[i];
                        var r = inp.getBoundingClientRect();
                        if (r.width > 30 && r.height > 12) {
                            inp.focus();
                            var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                            if (setter) setter.call(inp, 'haiku'); else inp.value = 'haiku';
                            inp.dispatchEvent(new Event('input', { bubbles: true }));
                            inp.dispatchEvent(new Event('change', { bubbles: true }));
                            return 'TYPED';
                        }
                    }
                    return 'NO_FILTER';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }
        if (filtered == "TYPED") delay(280L)

        // Pick claude-haiku-5.5-high (strictly avoiding Max / Router / non-Haiku models)
        val picked = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var opts = queryAllDeep(document, '[role="option"], [role="menuitem"], [role="button"], li, button, div[tabindex], div[class*="cursor-pointer"]');
                    var best = null;
                    var bestScore = -1;
                    for (var i = 0; i < opts.length; i++) {
                        var el = opts[i];
                        var rect = el.getBoundingClientRect();
                        if (rect.width < 24 || rect.height < 14) continue;
                        var txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
                        if (!txt || txt.length > 110) continue;
                        var low = txt.toLowerCase();
                        if (low === 'deselect all' || low === 'search models' || low === 'top text models' ||
                            low === 'direct' || low === 'direct chat' || low === 'battle') continue;
                        if (/\bmax\b|\brouter\b|minimax|muse-ember/i.test(low)) continue;

                        var score = 0;
                        if (low.indexOf('claude-haiku-5.5-high') !== -1) {
                            score = 500;
                        } else if (low.indexOf('haiku') !== -1) {
                            score = 200;
                            if (low.indexOf('claude') !== -1) score += 40;
                            if (low.indexOf('5.5') !== -1) score += 90;
                            else if (low.indexOf('4.5') !== -1) score += 50;
                            if (low.indexOf('high') !== -1) score += 110;
                            if (low.indexOf('thinking') !== -1 || low.indexOf('reasoning') !== -1) score += 30;
                            if (low.indexOf('low') !== -1 || low.indexOf('fast') !== -1) score -= 25;
                        } else if (low.indexOf('claude') !== -1 && low.indexOf('sonnet') !== -1 && low.indexOf('5.5') !== -1) {
                            score = 65;
                            if (low.indexOf('high') !== -1) score += 15;
                        }
                        if (score > bestScore) {
                            bestScore = score;
                            best = { el: el, label: txt };
                        }
                    }
                    if (best && bestScore >= 60) {
                        try { best.el.scrollIntoView({ block: 'center' }); } catch (e) {}
                        try { best.el.click(); } catch (e) {}
                        return best.label;
                    }
                    return '';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }
        delay(240L)

        // Close the model picker sheet if Arena kept it open (e.g., for 2-model comparison),
        // and ensure High reasoning toggle if exposed.
        val confirmedLabel = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    if (isModelPickerOpen()) {
                        var closeBtns = queryAllDeep(document, 'button[aria-label*="Close" i], button[aria-label*="Done" i], [role="dialog"] button');
                        var closed = false;
                        for (var c = 0; c < closeBtns.length; c++) {
                            var cb = closeBtns[c];
                            var cl = ((cb.getAttribute('aria-label') || '') + ' ' + (cb.innerText || '')).trim().toLowerCase();
                            if (cl === 'close' || cl === 'done' || cl === 'apply' || cl === '×' || cl === 'x') {
                                try { cb.click(); closed = true; break; } catch (e) {}
                            }
                        }
                        if (!closed) {
                            try {
                                document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, bubbles: true }));
                            } catch (e) {}
                            var topTarget = document.elementFromPoint(Math.floor(window.innerWidth / 2), 24);
                            if (topTarget && topTarget !== document.body) {
                                try { topTarget.click(); } catch (e) {}
                            }
                        }
                    }
                    enableHighReasoningToggle();
                    var tr = findArenaModelTrigger();
                    return tr ? (tr.innerText || tr.textContent || '').replace(/\s+/g, ' ').trim() : '';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }

        return confirmedLabel.ifBlank { picked }
    }

    suspend fun ensureDirectClaudeSonnet55High(webView: WebView): String =
        ensureDirectClaudeHaikuHigh(webView)

    suspend fun sendPrompt(
        webView: WebView,
        promptText: String
    ): ArenaSendResult {
        skipRandomBattleIfPresent(webView)

        val readiness = inspectReadiness(webView)
        if (readiness.status == ArenaStatus.CHALLENGE_REQUIRED) {
            return ArenaSendResult(sent = false, status = "CHALLENGE_REQUIRED")
        }
        if (readiness.status != ArenaStatus.READY) {
            return ArenaSendResult(sent = false, status = readiness.status.name)
        }

        val selectedModel = ensureDirectClaudeHaikuHigh(webView)
            .ifBlank { inspectReadiness(webView).selectedModel }
        if (isWrongResponderModel(selectedModel)) {
            return ArenaSendResult(
                sent = false,
                status = "WRONG_MODEL_SELECTED",
                selectedModel = selectedModel,
                message = "Arena AI оставила модель «$selectedModel» вместо claude-haiku-5.5-high."
            )
        }

        val quotedPrompt = JSONObject.quote(promptText)
        val fillRaw = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    findAndClickSkipBattleButton();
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

        val deadline = System.currentTimeMillis() + 5_500L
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

                        // Pass 1: Explicit submit / send buttons ONLY (never click +, Direct, T, or model picker buttons!)
                        var explicitBtns = queryAllDeep(document, 'button[type="submit"], button[aria-label*="Send" i], button[aria-label*="Submit" i]');
                        for (var i = 0; i < explicitBtns.length; i++) {
                            var b = explicitBtns[i];
                            if (b.disabled || b.getAttribute('aria-disabled') === 'true') continue;
                            var r = b.getBoundingClientRect();
                            if (r.width < 12 || r.height < 12) continue;
                            var aria = ((b.getAttribute('aria-label') || '') + ' ' + (b.innerText || '')).toLowerCase();
                            if (/stop|attach|upload|skip|direct|battle|model|haiku|max|mic|voice/.test(aria)) continue;
                            try { b.click(); return 'CLICKED'; } catch (e) {}
                        }

                        // Pass 2: Rightmost icon-only send button inside the composer form
                        var inp = findArenaInput();
                        var form = inp && inp.closest ? inp.closest('form') : null;
                        if (form) {
                            var formBtns = queryAllDeep(form, 'button');
                            var bestSend = null;
                            var bestRight = -1;
                            for (var f = 0; f < formBtns.length; f++) {
                                var fb = formBtns[f];
                                if (fb.disabled || fb.getAttribute('aria-disabled') === 'true') continue;
                                var fr = fb.getBoundingClientRect();
                                if (fr.width < 16 || fr.height < 16 || fr.width > 72) continue;
                                var txt = ((fb.innerText || '') + ' ' + (fb.getAttribute('aria-label') || '')).trim().toLowerCase();
                                if (txt.length > 0 && /direct|battle|haiku|claude|max|attach|upload|add|plus|mic|voice|stop|skip|^t$/.test(txt)) continue;
                                if (fr.right > bestRight && fr.left > window.innerWidth * 0.55) {
                                    bestRight = fr.right;
                                    bestSend = fb;
                                }
                            }
                            if (bestSend) {
                                try { bestSend.click(); return 'CLICKED_ICON'; } catch (e) {}
                            }
                        }

                        // Pass 3: Enter key on input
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
            if (clickRes == "ALREADY_STARTED" || clickRes == "CLICKED" || clickRes == "CLICKED_ICON" || clickRes == "ENTER_SENT") {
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
                url = obj.optString("url"),
                responderModel = obj.optString("responderModel"),
                randomBattleDetected = obj.optBoolean("randomBattleDetected", false),
                skipClicked = obj.optBoolean("skipClicked", false)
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

            // 1. Detect Random Battles & auto-click Skip button whenever present
            var skippedLabel = findAndClickSkipBattleButton();
            var battleVoteVisible = false;
            var voteBtns = queryAllDeep(document, 'button, [role="button"]');
            for (var v = 0; v < voteBtns.length; v++) {
                var vr = voteBtns[v].getBoundingClientRect();
                if (vr.width < 16 || vr.height < 12) continue;
                var vt = (voteBtns[v].innerText || voteBtns[v].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                if (/^(left|right|model\s*[ab]|[ab])\s+is\s+better$|^both\s+are\s+bad$|^tie$/.test(vt)) {
                    battleVoteVisible = true;
                    break;
                }
            }
            var randomBattleBanner = false;
            var bannerNodes = queryAllDeep(document, '[role="dialog"], [role="alert"], .toast, h1, h2, h3, [class*="banner" i], [class*="battle" i], span, p');
            for (var bn = 0; bn < bannerNodes.length; bn++) {
                var br = bannerNodes[bn].getBoundingClientRect ? bannerNodes[bn].getBoundingClientRect() : null;
                if (!br || br.width < 20 || br.height < 10) continue;
                var bt = (bannerNodes[bn].innerText || bannerNodes[bn].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                if (bt.length > 0 && bt.length < 140 && bt.indexOf('random battle') !== -1) {
                    randomBattleBanner = true;
                    break;
                }
            }

            if (skippedLabel) {
                return JSON.stringify({
                    status: 'BATTLE_SKIPPED',
                    isGenerating: false,
                    url: currentUrl,
                    randomBattleDetected: true,
                    skipClicked: true
                });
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

            // Extract latest assistant message after user's prompt and inspect its responder model badge
            var allMsgNodes = queryAllDeep(document, '[data-testid*="message" i], [data-message-author-role], .prose, .markdown-body, article');
            var candidates = [];
            var latestNode = null;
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
                if (!t || t.indexOf('Главная цель пользователя:') === 0 || t.indexOf('Ты — браузерный исполнитель') === 0) continue;
                candidates.push(t);
                latestNode = node;
            }
            var answerText = '';
            if (allMsgNodes.length > $beforeTurnCount && candidates.length > 0) {
                answerText = candidates[candidates.length - 1];
            } else if (candidates.length > 0 && $beforeTurnCount === 0) {
                answerText = candidates[candidates.length - 1];
            }

            // Detect responder model label near latest assistant bubble (e.g. "max", "deepseek-v4.1-flash-high", "claude-haiku-5.5-high")
            var responderModel = '';
            var sideBySideCount = 0;
            if (latestNode) {
                var cardRoot = latestNode.closest ? (latestNode.closest('[data-testid*="turn" i], [class*="turn" i], [class*="message" i], [class*="card" i], article') || latestNode.parentElement) : latestNode.parentElement;
                if (cardRoot) {
                    var rowWrap = cardRoot.parentElement;
                    if (rowWrap && rowWrap.children && rowWrap.children.length >= 2) {
                        var modelCardCount = 0;
                        for (var ch = 0; ch < rowWrap.children.length; ch++) {
                            var cRect = rowWrap.children[ch].getBoundingClientRect ? rowWrap.children[ch].getBoundingClientRect() : null;
                            if (cRect && cRect.width > 120 && cRect.height > 40) modelCardCount++;
                        }
                        if (modelCardCount >= 2 && rowWrap.scrollWidth > rowWrap.clientWidth + 40) {
                            sideBySideCount = modelCardCount;
                        }
                    }
                    var hdrBtns = queryAllDeep(cardRoot, 'button, [role="button"], span');
                    for (var h = 0; h < hdrBtns.length; h++) {
                        var hr = hdrBtns[h].getBoundingClientRect ? hdrBtns[h].getBoundingClientRect() : null;
                        if (!hr || hr.width < 16 || hr.height < 10) continue;
                        var ht = (hdrBtns[h].innerText || hdrBtns[h].textContent || '').replace(/\s+/g, ' ').trim();
                        if (!ht || ht.length > 48) continue;
                        if (/^(max|claude|haiku|sonnet|deepseek|mimo|qwen|kimi|gpt-|gemini|llama|grok|inkling|hy4|mistral|minimax|muse-ember)/i.test(ht)) {
                            responderModel = ht;
                            break;
                        }
                    }
                }
            }

            if (battleVoteVisible || randomBattleBanner || sideBySideCount >= 2) {
                return JSON.stringify({
                    status: 'RANDOM_BATTLE',
                    answerText: '',
                    isGenerating: false,
                    errorText: '',
                    turnCount: allMsgNodes.length,
                    url: currentUrl,
                    responderModel: responderModel,
                    randomBattleDetected: true,
                    skipClicked: false
                });
            }

            if (responderModel && responderModel.toLowerCase().indexOf('haiku') === -1 &&
                /\bmax\b|\brouter\b|deepseek|mimo|qwen|kimi|gpt-|gemini|llama|grok|inkling|hy4|mistral|minimax|muse-ember/i.test(responderModel)) {
                return JSON.stringify({
                    status: 'WRONG_MODEL',
                    answerText: '',
                    isGenerating: false,
                    errorText: '',
                    turnCount: allMsgNodes.length,
                    url: currentUrl,
                    responderModel: responderModel,
                    randomBattleDetected: false,
                    skipClicked: false
                });
            }

            return JSON.stringify({
                status: errText && !answerText ? 'ERROR' : (isGenerating ? 'STREAMING' : (answerText ? 'DONE' : 'WAITING')),
                answerText: answerText,
                isGenerating: isGenerating,
                errorText: errText,
                turnCount: allMsgNodes.length,
                url: currentUrl,
                responderModel: responderModel,
                randomBattleDetected: false,
                skipClicked: false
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
        function findAndClickSkipBattleButton() {
            var btns = queryAllDeep(document, 'button, a, [role="button"]');
            for (var i = 0; i < btns.length; i++) {
                var b = btns[i];
                if (b.disabled || b.getAttribute('aria-disabled') === 'true') continue;
                var r = b.getBoundingClientRect();
                if (r.width < 16 || r.height < 12) continue;
                var txt = ((b.innerText || b.textContent || '') + ' ' +
                    (b.getAttribute('aria-label') || '') + ' ' +
                    (b.getAttribute('title') || '')).replace(/\s+/g, ' ').trim().toLowerCase();
                if (!txt || /forward|backward|10s|5s|15s|30s|ad\b/.test(txt)) continue;
                if (txt === 'skip' ||
                    txt === 'skip battle' ||
                    txt === 'skip random battle' ||
                    txt === 'skip & reveal' ||
                    txt === 'skip and reveal' ||
                    txt === 'skip evaluation' ||
                    txt === 'skip to chat' ||
                    txt === 'skip to direct' ||
                    txt === 'пропустить' ||
                    /^skip\s+(this\s+)?(battle|turn|comparison|vote|round)\b/i.test(txt)) {
                    try { b.click(); return txt; } catch (e) {}
                }
            }
            return '';
        }
        function findArenaModeTrigger() {
            var btns = queryAllDeep(document, 'button, [role="combobox"], [role="button"]');
            for (var i = 0; i < btns.length; i++) {
                var b = btns[i];
                var r = b.getBoundingClientRect();
                if (r.width < 32 || r.height < 14 || r.top < window.innerHeight * 0.4) continue;
                var txt = (b.innerText || b.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                if (txt === 'direct' || txt === 'direct chat' || txt === 'battle' || txt === 'side-by-side') {
                    return b;
                }
            }
            return null;
        }
        function isModelPickerOpen() {
            var inputs = queryAllDeep(document, 'input[placeholder*="Search" i], input[placeholder*="model" i], input[type="search"]');
            for (var i = 0; i < inputs.length; i++) {
                var r = inputs[i].getBoundingClientRect();
                if (r.width > 40 && r.height > 14) return true;
            }
            var btns = queryAllDeep(document, 'button, [role="button"]');
            for (var j = 0; j < btns.length; j++) {
                var br = btns[j].getBoundingClientRect();
                if (br.width < 24 || br.height < 12) continue;
                var bt = (btns[j].innerText || btns[j].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                if (bt === 'deselect all') return true;
            }
            return false;
        }
        function findArenaModelTrigger() {
            var triggers = queryAllDeep(
                document,
                'button[role="combobox"], [role="combobox"], [data-testid*="model" i] button, ' +
                'button[aria-haspopup="listbox"], button[aria-haspopup="dialog"], button[aria-label*="model" i], button'
            );
            for (var i = 0; i < triggers.length; i++) {
                var tr = triggers[i];
                var rect = tr.getBoundingClientRect();
                if (rect.width < 32 || rect.height < 16) continue;
                var label = (tr.innerText || tr.textContent || '').replace(/\s+/g, ' ').trim();
                var low = label.toLowerCase();
                if (!low) continue;
                if (low === 'direct' || low === 'direct chat' || low === 'battle' || low === 'side-by-side' ||
                    low === 't' || low === 'deselect all' || low === 'skip' || low === 'send' ||
                    low === 'submit' || low === 'stop' || low === 'attach' || low === 'upload') continue;
                if (low === 'max' ||
                    low.indexOf('haiku') !== -1 ||
                    low.indexOf('select a model') !== -1 ||
                    low.indexOf('choose a model') !== -1 ||
                    /\b(max|router|gpt|claude|haiku|sonnet|gemini|deepseek|mimo|llama|qwen|kimi|mistral|grok|o3|o4)\b/i.test(low)) {
                    // Prefer bottom composer trigger or combobox/listbox trigger
                    if (rect.top >= window.innerHeight * 0.4 ||
                        tr.getAttribute('role') === 'combobox' ||
                        tr.getAttribute('aria-haspopup') === 'listbox' ||
                        tr.getAttribute('aria-haspopup') === 'dialog') {
                        return tr;
                    }
                }
            }
            return null;
        }
        function enableHighReasoningToggle() {
            var btns = queryAllDeep(document, 'button, [role="radio"], [role="switch"]');
            for (var i = 0; i < btns.length; i++) {
                var b = btns[i];
                var r = b.getBoundingClientRect();
                if (r.width < 12 || r.height < 12) continue;
                var txt = ((b.innerText || b.textContent || '') + ' ' + (b.getAttribute('aria-label') || '')).replace(/\s+/g, ' ').trim().toLowerCase();
                if (txt === 'high' || txt.indexOf('reasoning: high') !== -1 || txt.indexOf('effort: high') !== -1 || txt.indexOf('thinking: high') !== -1) {
                    if (b.getAttribute('aria-pressed') !== 'true' && b.getAttribute('aria-checked') !== 'true') {
                        try { b.click(); } catch (e) {}
                    }
                    return 'HIGH';
                }
            }
            return 'NONE';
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
            var tr = findArenaModelTrigger();
            if (tr) {
                selectedModel = (tr.innerText || tr.textContent || '').replace(/\s+/g, ' ').trim();
            }
            var turns = queryAllDeep(document, '[data-testid*="message" i], [data-message-author-role], .prose, .markdown-body, article').length;
            return JSON.stringify({ status: 'READY', url: url, selectedModel: selectedModel, turnCount: turns });
        })();
    """.trimIndent()
}
