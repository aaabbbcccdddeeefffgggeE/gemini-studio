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
        for (attempt in 0 until 3) {
            val selected = ensureDirectClaudeHaikuHighAttempt(webView)
            if (isHaikuModelLabel(selected) && isDirectModeActive(webView)) {
                return selected
            }
            if (attempt < 2) {
                delay(320L)
            }
        }
        return inspectReadiness(webView).selectedModel
    }

    internal suspend fun isDirectModeActive(webView: WebView): Boolean {
        val res = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var modeBtn = findArenaModeTrigger();
                    var modeTxt = modeBtn ? ((modeBtn.innerText || modeBtn.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase()) : '';
                    if (modeTxt && modeTxt.indexOf('direct') === -1) return 'NOT_DIRECT:' + modeTxt;
                    if (isBattleUiVisible()) return 'BATTLE_UI';
                    var href = String((window.location && window.location.href) || '').toLowerCase();
                    if (href.indexOf('mode=battle') !== -1 || href.indexOf('mode=side') !== -1) return 'WRONG_URL';
                    return 'DIRECT';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }
        return res == "DIRECT"
    }

    private suspend fun ensureDirectModeUi(webView: WebView): Boolean {
        val switchStep = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    findAndClickSkipBattleButton();
                    var href = String((window.location && window.location.href) || '').toLowerCase();
                    var modeBtn = findArenaModeTrigger();
                    var modeTxt = modeBtn ? ((modeBtn.innerText || modeBtn.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase()) : '';
                    var directAlready = (!modeTxt || modeTxt.indexOf('direct') !== -1) &&
                        !isBattleUiVisible() &&
                        href.indexOf('mode=battle') === -1 &&
                        href.indexOf('mode=side') === -1;
                    if (directAlready && href.indexOf('mode=direct') !== -1) {
                        return 'ALREADY_DIRECT';
                    }
                    if (clickDirectModeOption()) {
                        return 'CLICKED_DIRECT';
                    }
                    if (modeBtn) {
                        try { modeBtn.click(); return 'OPENED_MODE_MENU'; } catch (e) {}
                    }
                    return directAlready ? 'ALREADY_DIRECT' : 'NO_MODE_TRIGGER';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }
        if (switchStep == "ALREADY_DIRECT") return true
        if (switchStep == "OPENED_MODE_MENU" || switchStep == "CLICKED_DIRECT") {
            delay(260L)
            if (switchStep == "OPENED_MODE_MENU") {
                withContext(Dispatchers.Main) {
                    evaluateJsSuspend(
                        webView,
                        """
                        (function() {
                            $QUERY_ALL_DEEP_JS
                            return clickDirectModeOption() ? 'CLICKED_DIRECT' : 'NOT_FOUND';
                        })();
                        """.trimIndent()
                    )
                }
                delay(240L)
            }
        }
        return isDirectModeActive(webView)
    }

    private suspend fun ensureDirectClaudeHaikuHighAttempt(webView: WebView): String {
        // 1. Always ensure Direct Chat mode first (never Battle / Side-by-Side)
        ensureDirectModeUi(webView)

        val initialCheck = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    findAndClickSkipBattleButton();
                    enableHighReasoningToggle();

                    if (isModelPickerOpen()) {
                        return 'PICKER_ALREADY_OPEN';
                    }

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
            ensureDirectModeUi(webView)
            return initialCheck.removePrefix("ALREADY:")
        }
        if (initialCheck != "OPENED_DROPDOWN" && initialCheck != "PICKER_ALREADY_OPEN") {
            return ""
        }

        delay(340L)

        // 2. Select claude-haiku-5.5-high FIRST (do NOT click "Deselect all", which flips Arena to Battle!)
        val filteredHaiku = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    return setModelSearchInput('haiku');
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }
        if (filteredHaiku == "TYPED") delay(280L)

        val pickedHaiku = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    return selectBestHaikuOption();
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }
        delay(260L)

        // 3. Clear search filter, inspect if MAX (or non-Haiku model) is still selected, and unselect MAX by tapping directly on MAX
        val clearResult = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    return setModelSearchInput('');
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }
        if (clearResult == "TYPED") delay(220L)

        val unselectRes = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    return unselectNonHaikuByDirectTap();
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }
        if (unselectRes.startsWith("TAPPED:")) {
            delay(260L)
            // If unselecting MAX happened while Haiku was not yet selected, pick Haiku again now
            val recheckHaiku = withContext(Dispatchers.Main) {
                evaluateJsSuspend(
                    webView,
                    """
                    (function() {
                        $QUERY_ALL_DEEP_JS
                        var tr = findArenaModelTrigger();
                        var low = tr ? ((tr.innerText || tr.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase()) : '';
                        if (low.indexOf('haiku') !== -1) return 'HAS_HAIKU';
                        if (isModelPickerOpen()) {
                            setModelSearchInput('haiku');
                            return 'NEED_PICK';
                        }
                        return 'NO_PICKER';
                    })();
                    """.trimIndent()
                )?.trim('"').orEmpty()
            }
            if (recheckHaiku == "NEED_PICK") {
                delay(240L)
                withContext(Dispatchers.Main) {
                    evaluateJsSuspend(
                        webView,
                        """
                        (function() {
                            $QUERY_ALL_DEEP_JS
                            return selectBestHaikuOption();
                        })();
                        """.trimIndent()
                    )
                }
                delay(240L)
            }
        }

        // 4. Close the model picker sheet, keep reasoning High, and make sure Arena stayed in Direct mode (never Battle)
        withContext(Dispatchers.Main) {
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
                })();
                """.trimIndent()
            )
        }
        delay(200L)

        // If unselecting MAX shifted chat mode into Battle/Side-by-Side, restore Direct Chat immediately
        ensureDirectModeUi(webView)

        val confirmedLabel = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    enableHighReasoningToggle();
                    var tr = findArenaModelTrigger();
                    return tr ? (tr.innerText || tr.textContent || '').replace(/\s+/g, ' ').trim() : '';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }

        return confirmedLabel.ifBlank { pickedHaiku }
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
            var btns = queryAllDeep(document, 'button, [role="combobox"], [role="tab"], [role="button"]');
            for (var i = 0; i < btns.length; i++) {
                var b = btns[i];
                if (b.closest && b.closest('[role="menu"], [role="listbox"]')) continue;
                var r = b.getBoundingClientRect();
                if (r.width < 28 || r.height < 12) continue;
                var txt = (b.innerText || b.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                if (txt === 'direct' || txt === 'direct chat' || txt === 'battle' || txt === 'random battle' || txt === 'side-by-side') {
                    return b;
                }
            }
            return null;
        }
        function clickDirectModeOption() {
            var modeItems = queryAllDeep(document, '[role="menu"] button, [role="menu"] [role="menuitem"], [role="listbox"] [role="option"], [role="dialog"] button, button, a, [role="tab"], [role="menuitem"], [role="option"]');
            for (var m = 0; m < modeItems.length; m++) {
                var el = modeItems[m];
                var mt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                if (mt === 'direct chat' || mt === 'direct') {
                    var mr = el.getBoundingClientRect();
                    if (mr.width > 20 && mr.height > 12) {
                        var isSelectedTab = el.getAttribute('aria-selected') === 'true' || el.getAttribute('aria-pressed') === 'true';
                        if (isSelectedTab && el.getAttribute('role') === 'tab') return true;
                        try { el.click(); return true; } catch (e) {}
                    }
                }
            }
            return false;
        }
        function isBattleUiVisible() {
            var voteBtns = queryAllDeep(document, 'button, [role="button"]');
            for (var v = 0; v < voteBtns.length; v++) {
                var vr = voteBtns[v].getBoundingClientRect();
                if (vr.width < 16 || vr.height < 12) continue;
                var vt = (voteBtns[v].innerText || voteBtns[v].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                if (/^(left|right|model\s*[ab]|[ab])\s+is\s+better$|^both\s+are\s+bad$|^tie$/.test(vt)) {
                    return true;
                }
            }
            return false;
        }
        function setModelSearchInput(queryText) {
            var inputs = queryAllDeep(document, 'input[placeholder*="Search" i], input[placeholder*="model" i], input[type="search"], [role="listbox"] input, [role="dialog"] input');
            for (var i = 0; i < inputs.length; i++) {
                var inp = inputs[i];
                var r = inp.getBoundingClientRect();
                if (r.width > 30 && r.height > 12) {
                    inp.focus();
                    var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                    if (setter) setter.call(inp, queryText); else inp.value = queryText;
                    inp.dispatchEvent(new Event('input', { bubbles: true }));
                    inp.dispatchEvent(new Event('change', { bubbles: true }));
                    return 'TYPED';
                }
            }
            return 'NO_FILTER';
        }
        function isOptionSelected(el) {
            if (!el) return false;
            if (el.getAttribute('aria-selected') === 'true' ||
                el.getAttribute('aria-checked') === 'true' ||
                el.getAttribute('aria-pressed') === 'true' ||
                el.getAttribute('data-selected') === 'true' ||
                el.getAttribute('data-state') === 'checked' ||
                el.getAttribute('data-state') === 'on') {
                return true;
            }
            if (el.querySelector && el.querySelector('input[type="checkbox"]:checked, input[type="radio"]:checked, [aria-checked="true"], [data-state="checked"]')) {
                return true;
            }
            var cls = (typeof el.className === 'string' ? el.className : '').toLowerCase();
            return /\b(selected|active|checked)\b/.test(cls);
        }
        function selectBestHaikuOption() {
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
                if (isOptionSelected(best.el)) {
                    return 'ALREADY:' + best.label;
                }
                try { best.el.scrollIntoView({ block: 'center' }); } catch (e) {}
                try { best.el.click(); } catch (e) {}
                return best.label;
            }
            return '';
        }
        function unselectNonHaikuByDirectTap() {
            var tr = findArenaModelTrigger();
            var trLow = tr ? ((tr.innerText || tr.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase()) : '';
            var triggerCleanHaiku = trLow.indexOf('haiku') !== -1 &&
                trLow.indexOf('max') === -1 &&
                trLow.indexOf('router') === -1 &&
                trLow.indexOf('2 model') === -1 &&
                trLow.indexOf('+1') === -1 &&
                trLow.indexOf(',') === -1;
            if (triggerCleanHaiku) {
                return 'CLEAN';
            }

            // First check selected pills/chips/options explicitly matching "Max" (never "Deselect all")
            var candidates = queryAllDeep(document, '[role="option"], [role="menuitem"], [role="button"], li, button, div[tabindex], div[class*="cursor-pointer"], span[class*="chip" i], div[class*="chip" i], div[class*="pill" i]');
            var fallbackMaxEl = null;
            for (var i = 0; i < candidates.length; i++) {
                var el = candidates[i];
                if (tr && el === tr) continue;
                if (el.closest && el.closest('nav, header')) continue;
                var rect = el.getBoundingClientRect();
                if (rect.width < 20 || rect.height < 14) continue;
                var txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
                var low = txt.toLowerCase();
                if (!low || low.length > 90) continue;
                if (low === 'deselect all' || low === 'clear all' || low === 'clear selection' ||
                    low === 'direct' || low === 'direct chat' || low === 'battle' || low.indexOf('haiku') !== -1) {
                    continue;
                }
                if (low.indexOf('minimax') !== -1) continue;

                var isMaxItem = (low === 'max' || /^max(\s+[×x✕\-\•·]|\s|$)/i.test(low));
                var isOtherNonHaikuSelected = isOptionSelected(el) && /\b(max|router|gpt|deepseek|mimo|qwen|kimi|gemini|llama|grok)\b/i.test(low);
                if ((isMaxItem && isOptionSelected(el)) || isOtherNonHaikuSelected) {
                    var rmBtn = el.querySelector ? el.querySelector('button[aria-label*="remove" i], button[aria-label*="unselect" i], button[aria-label*="clear" i], button') : null;
                    var tapTarget = rmBtn || el;
                    try { tapTarget.scrollIntoView({ block: 'center' }); } catch (e) {}
                    try { tapTarget.click(); return 'TAPPED:' + txt; } catch (e) {}
                }
                if (isMaxItem && !fallbackMaxEl) {
                    fallbackMaxEl = el;
                }
            }

            // Fallback: if trigger explicitly reports MAX or 2 models active, tap the MAX row directly
            if (fallbackMaxEl && (trLow.indexOf('max') !== -1 || trLow.indexOf('2 model') !== -1 || trLow.indexOf('+1') !== -1 || trLow.indexOf(',') !== -1)) {
                try { fallbackMaxEl.scrollIntoView({ block: 'center' }); } catch (e) {}
                try { fallbackMaxEl.click(); return 'TAPPED:max'; } catch (e) {}
            }
            return 'NONE';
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
                if (tr.closest && tr.closest('[role="menu"], [role="listbox"], [role="dialog"]')) continue;
                var rect = tr.getBoundingClientRect();
                if (rect.width < 32 || rect.height < 16) continue;
                var label = (tr.innerText || tr.textContent || '').replace(/\s+/g, ' ').trim();
                var low = label.toLowerCase();
                if (!low) continue;
                if (low === 'direct' || low === 'direct chat' || low === 'battle' || low === 'random battle' || low === 'side-by-side' ||
                    low === 't' || low === 'deselect all' || low === 'skip' || low === 'send' ||
                    low === 'submit' || low === 'stop' || low === 'attach' || low === 'upload') continue;
                if (low === 'max' ||
                    low.indexOf('haiku') !== -1 ||
                    low.indexOf('select a model') !== -1 ||
                    low.indexOf('choose a model') !== -1 ||
                    /\b(max|router|gpt|claude|haiku|sonnet|gemini|deepseek|mimo|llama|qwen|kimi|mistral|grok|o3|o4)\b/i.test(low)) {
                    if (rect.top >= window.innerHeight * 0.25 ||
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
