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
    val turnCount: Int = 0,
    val isDirectMode: Boolean = true,
    val hasMultipleModels: Boolean = false
)

data class ArenaSendResult(
    val sent: Boolean,
    val status: String,
    val beforeTurnCount: Int = 0,
    val selectedModel: String = "",
    val message: String? = null,
    val baselineLastText: String = "",
    val promptPreview: String = "",
    val beforeCandidateCount: Int = 0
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
            !low.contains("multi_model") &&
            !low.contains("+1") &&
            !low.contains(",")
    }

    fun isWrongResponderModel(modelLabel: String?): Boolean {
        val low = modelLabel?.trim()?.lowercase().orEmpty()
        if (low.isBlank()) return false
        if (low.contains("multi_model") || low.contains("2 model") || low.contains("+1")) return true
        if (low.contains("haiku") && !low.contains("max") && !low.contains("router") && !low.contains(",")) return false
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
            if (attempt >= 1) {
                val stuckInBattle = !isDirectModeActive(webView)
                if (stuckInBattle) {
                    openDirectChat(webView)
                    delay(650L)
                    awaitReady(webView, 12_000L)
                }
            }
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
                    if (modeTxt && modeTxt.indexOf('direct') === -1 && modeTxt.indexOf('прям') === -1) return 'NOT_DIRECT:' + modeTxt;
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
                    var directTextOk = !modeTxt || modeTxt.indexOf('direct') !== -1 || modeTxt.indexOf('прям') !== -1;
                    var directAlready = directTextOk &&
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
            delay(280L)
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
                delay(280L)
            }
        }
        return isDirectModeActive(webView)
    }

    private suspend fun ensureDirectClaudeHaikuHighAttempt(webView: WebView): String {
        // 0. If this thread already had Battle responses/UI ("А лучше / В лучше"), reset to clean ?mode=direct
        val lockedBattleThread = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    findAndClickSkipBattleButton();
                    var battle = isBattleUiVisible();
                    var info = collectArenaTurnInfo('');
                    return (battle && info.turnCount > 0) ? 'LOCKED_BATTLE' : 'OK';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }
        if (lockedBattleThread == "LOCKED_BATTLE") {
            openDirectChat(webView)
            delay(650L)
            awaitReady(webView, 12_000L)
        }

        // 1. Ensure Direct Chat mode before inspecting/opening model picker
        if (!ensureDirectModeUi(webView)) {
            val hasTurns = withContext(Dispatchers.Main) {
                evaluateJsSuspend(
                    webView,
                    """
                    (function() {
                        $QUERY_ALL_DEEP_JS
                        return collectArenaTurnInfo('').turnCount > 0 ? 'YES' : 'NO';
                    })();
                    """.trimIndent()
                )?.trim('"') == "YES"
            }
            if (hasTurns) {
                openDirectChat(webView)
                delay(650L)
                awaitReady(webView, 12_000L)
                ensureDirectModeUi(webView)
            }
        }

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
                    var desc = describeModelTrigger(tr);
                    var low = desc.toLowerCase();
                    if (low.indexOf('haiku') !== -1 &&
                        low.indexOf('max') === -1 &&
                        low.indexOf('router') === -1 &&
                        low.indexOf('multi_model') === -1 &&
                        low.indexOf('2 model') === -1 &&
                        low.indexOf('+1') === -1 &&
                        low.indexOf(',') === -1) {
                        return 'ALREADY:' + desc;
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

        delay(360L)

        // 2. Select claude-haiku-5.5-high FIRST (never "Deselect all", which switches Arena to Battle)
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
        if (filteredHaiku == "TYPED") delay(300L)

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
        var haikuVerifiedInPicker = pickedHaiku.contains("haiku", ignoreCase = true)
        delay(260L)

        // 3. Clear filter and unselect MAX / any non-Haiku model by tapping directly on MAX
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
        if (clearResult == "TYPED") delay(260L)

        val unselectRes = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    return unselectNonHaikuByDirectTap(false);
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }
        if (unselectRes.startsWith("TAPPED:")) {
            delay(280L)
        }

        // 3b. If trigger STILL indicates MAX or multiple models (e.g. mobile icon-only [M][A\] or off-screen MAX), filter explicitly to 'max' and tap it off
        val postClearState = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var tr = findArenaModelTrigger();
                    var desc = tr ? describeModelTrigger(tr) : '';
                    var low = desc.toLowerCase();
                    if (low.indexOf('max') !== -1 || low.indexOf('multi_model') !== -1 ||
                        low.indexOf('2 model') !== -1 || low.indexOf('+1') !== -1 || low.indexOf(',') !== -1) {
                        return 'STILL_MULTI:' + desc;
                    }
                    if (!low || low.indexOf('icon_single') === 0 || low.indexOf('haiku') === -1) {
                        return 'CHECK_MAX:' + desc;
                    }
                    return 'CLEAN:' + desc;
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }

        if (postClearState.startsWith("STILL_MULTI:") || (unselectRes == "NONE" && postClearState.startsWith("CHECK_MAX:"))) {
            val filteredMax = withContext(Dispatchers.Main) {
                evaluateJsSuspend(
                    webView,
                    """
                    (function() {
                        $QUERY_ALL_DEEP_JS
                        if (!isModelPickerOpen()) {
                            var tr = findArenaModelTrigger();
                            if (tr) try { tr.click(); } catch (e) {}
                        }
                        return setModelSearchInput('max');
                    })();
                    """.trimIndent()
                )?.trim('"').orEmpty()
            }
            if (filteredMax == "TYPED") delay(300L)

            val forceTapMax = postClearState.startsWith("STILL_MULTI:")
            val tappedMax = withContext(Dispatchers.Main) {
                evaluateJsSuspend(
                    webView,
                    """
                    (function() {
                        $QUERY_ALL_DEEP_JS
                        return unselectNonHaikuByDirectTap(${if (forceTapMax) "true" else "false"});
                    })();
                    """.trimIndent()
                )?.trim('"').orEmpty()
            }
            if (tappedMax.startsWith("TAPPED:")) {
                delay(280L)
            }
        }

        // 3c. Re-verify claude-haiku-5.5-high is selected after unselecting MAX
        val recheckHaiku = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    if (isModelPickerOpen()) {
                        setModelSearchInput('haiku');
                        return 'CHECK_PICKER';
                    }
                    return 'CLOSED';
                })();
                """.trimIndent()
            )?.trim('"').orEmpty()
        }
        if (recheckHaiku == "CHECK_PICKER") {
            delay(260L)
            val rePicked = withContext(Dispatchers.Main) {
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
            if (rePicked.contains("haiku", ignoreCase = true)) {
                haikuVerifiedInPicker = true
            }
            delay(220L)
        }

        // 4. Close the model picker sheet and enable High reasoning
        withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    setModelSearchInput('');
                    closeModelPicker();
                    enableHighReasoningToggle();
                })();
                """.trimIndent()
            )
        }
        delay(220L)

        // 5. Restore Direct Chat mode AFTER MAX is unselected (switching out of Battle / Side-by-Side)
        ensureDirectModeUi(webView)
        delay(180L)

        val confirmedLabel = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    enableHighReasoningToggle();
                    var tr = findArenaModelTrigger();
                    var desc = tr ? describeModelTrigger(tr) : '';
                    var directOk = !isBattleUiVisible();
                    var modeBtn = findArenaModeTrigger();
                    var modeTxt = modeBtn ? ((modeBtn.innerText || modeBtn.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase()) : '';
                    if (modeTxt && modeTxt.indexOf('direct') === -1 && modeTxt.indexOf('прям') === -1) {
                        directOk = false;
                    }
                    return JSON.stringify({ desc: desc, directOk: directOk });
                })();
                """.trimIndent()
            )
        }

        val finalParsed = runCatching {
            val unquoted = JSONTokener(confirmedLabel ?: "{}").nextValue() as? String ?: confirmedLabel.orEmpty()
            JSONObject(unquoted)
        }.getOrNull()
        val finalDesc = finalParsed?.optString("desc").orEmpty()
        val finalDirectOk = finalParsed?.optBoolean("directOk", false) ?: false

        // On narrow mobile viewports, Arena's trigger pill for a single selected Anthropic model can be icon-only ([A\] v).
        // If we positively verified Haiku in the picker, MAX/multi-model icons are gone, and Direct mode is active, report Haiku.
        val singleIconMatchesHaiku = haikuVerifiedInPicker &&
            finalDirectOk &&
            finalDesc.startsWith("ICON_SINGLE", ignoreCase = true) &&
            !finalDesc.contains("max", ignoreCase = true)

        return when {
            isHaikuModelLabel(finalDesc) -> finalDesc
            singleIconMatchesHaiku -> "claude-haiku-5.5-high"
            finalDesc.isNotBlank() -> finalDesc
            else -> pickedHaiku.removePrefix("ALREADY:")
        }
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
        if (!isDirectModeActive(webView)) {
            return ArenaSendResult(
                sent = false,
                status = "BATTLE_MODE_STUCK",
                selectedModel = selectedModel,
                message = "Arena AI переключилась в режим Battle вместо Direct Chat."
            )
        }
        if (isWrongResponderModel(selectedModel) || !isHaikuModelLabel(selectedModel)) {
            return ArenaSendResult(
                sent = false,
                status = "WRONG_MODEL_SELECTED",
                selectedModel = selectedModel,
                message = "Arena AI оставила модель «${selectedModel.ifBlank { "Max / неизвестна" }}» вместо claude-haiku-5.5-high."
            )
        }

        val promptPreview = promptText.trim().replace(Regex("""\s+"""), " ").take(80)
        val quotedPrompt = JSONObject.quote(promptText)
        val quotedPromptPreview = JSONObject.quote(promptPreview)
        val fillRaw = withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    findAndClickSkipBattleButton();
                    var turnInfo = collectArenaTurnInfo($quotedPromptPreview);
                    var inp = findArenaInput();
                    if (!inp) {
                        return JSON.stringify({
                            sent: false,
                            status: 'INPUT_NOT_FOUND',
                            beforeTurnCount: turnInfo.turnCount,
                            beforeCandidateCount: turnInfo.candidates.length,
                            baselineLastText: turnInfo.baselineSig
                        });
                    }
                    inp.focus();
                    try { inp.click(); } catch (e) {}
                    if (inp.tagName === 'TEXTAREA' || inp.tagName === 'INPUT') {
                        var proto = inp.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                        var setter = Object.getOwnPropertyDescriptor(proto, 'value').set;
                        if (inp._valueTracker) {
                            try { inp._valueTracker.setValue(''); } catch (e) {}
                        }
                        if (setter) setter.call(inp, $quotedPrompt); else inp.value = $quotedPrompt;
                        try {
                            inp.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: $quotedPrompt }));
                        } catch (e) {
                            inp.dispatchEvent(new Event('input', { bubbles: true }));
                        }
                        inp.dispatchEvent(new Event('change', { bubbles: true }));
                    } else {
                        try {
                            var sel = window.getSelection();
                            var range = document.createRange();
                            range.selectNodeContents(inp);
                            sel.removeAllRanges();
                            sel.addRange(range);
                            document.execCommand('insertText', false, $quotedPrompt);
                        } catch (e) {}
                        var ceCheck = (inp.innerText || inp.textContent || '').trim();
                        if (!ceCheck) {
                            inp.innerText = $quotedPrompt;
                            try {
                                inp.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: $quotedPrompt }));
                            } catch (e) {
                                inp.dispatchEvent(new Event('input', { bubbles: true }));
                            }
                        }
                    }
                    var actualVal = (inp.tagName === 'TEXTAREA' || inp.tagName === 'INPUT')
                        ? (inp.value || '').trim()
                        : (inp.innerText || inp.textContent || '').trim();
                    if (!actualVal) {
                        return JSON.stringify({
                            sent: false,
                            status: 'INPUT_FILL_FAILED',
                            beforeTurnCount: turnInfo.turnCount,
                            beforeCandidateCount: turnInfo.candidates.length,
                            baselineLastText: turnInfo.baselineSig,
                            message: 'Поле ввода Arena AI не приняло текст промпта.'
                        });
                    }
                    return JSON.stringify({
                        sent: true,
                        status: 'FILLED',
                        beforeTurnCount: turnInfo.turnCount,
                        beforeCandidateCount: turnInfo.candidates.length,
                        baselineLastText: turnInfo.baselineSig
                    });
                })();
                """.trimIndent()
            )
        }

        val fillParsed = parseSendResultJson(fillRaw, selectedModel = selectedModel)
            .copy(promptPreview = promptPreview)
        if (!fillParsed.sent) return fillParsed

        val deadline = System.currentTimeMillis() + 6_500L
        var confirmedStarted = false
        var submitDispatched = false
        var lastDispatchAt = 0L
        while (System.currentTimeMillis() < deadline) {
            val shouldAttemptDispatch = !submitDispatched || (System.currentTimeMillis() - lastDispatchAt >= 1_100L)
            val clickRes = withContext(Dispatchers.Main) {
                evaluateJsSuspend(
                    webView,
                    """
                    (function() {
                        $QUERY_ALL_DEEP_JS
                        var turnInfo = collectArenaTurnInfo($quotedPromptPreview);
                        var inp = findArenaInput();
                        var inputLen = inp
                            ? (((inp.tagName === 'TEXTAREA' || inp.tagName === 'INPUT') ? (inp.value || '') : (inp.innerText || inp.textContent || '')).trim().length)
                            : -1;
                        if (isStopButtonVisible() ||
                            turnInfo.turnCount > ${fillParsed.beforeTurnCount} ||
                            turnInfo.userPromptSeen ||
                            (${if (submitDispatched) "true" else "false"} && inp && inputLen === 0)) {
                            return 'CONFIRMED_STARTED';
                        }

                        if (!${if (shouldAttemptDispatch) "true" else "false"}) {
                            return 'WAITING_CONFIRM';
                        }

                        var sendBtn = findArenaSendButton(inp);
                        if (sendBtn) {
                            try {
                                sendBtn.click();
                                return 'TRIED_CLICK';
                            } catch (e) {}
                        }

                        var form = inp && inp.closest ? inp.closest('form') : null;
                        if (form && typeof form.requestSubmit === 'function') {
                            try {
                                form.requestSubmit();
                                return 'TRIED_SUBMIT';
                            } catch (e) {}
                        }

                        if (inp) {
                            inp.focus();
                            try {
                                inp.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true }));
                                inp.dispatchEvent(new KeyboardEvent('keypress', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true }));
                                inp.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true }));
                                return 'TRIED_ENTER';
                            } catch (e) {}
                        }
                        return 'NO_SUBMIT_CONTROL';
                    })();
                    """.trimIndent()
                )?.trim('"').orEmpty()
            }
            if (clickRes == "CONFIRMED_STARTED") {
                confirmedStarted = true
                break
            }
            if (clickRes == "TRIED_CLICK" || clickRes == "TRIED_SUBMIT" || clickRes == "TRIED_ENTER") {
                submitDispatched = true
                lastDispatchAt = System.currentTimeMillis()
            }
            delay(200L)
        }

        if (!confirmedStarted) {
            return ArenaSendResult(
                sent = false,
                status = "SEND_NOT_STARTED",
                beforeTurnCount = fillParsed.beforeTurnCount,
                selectedModel = selectedModel,
                message = "Не удалось отправить запрос в Arena AI — поле чата не начало генерацию.",
                baselineLastText = fillParsed.baselineLastText,
                promptPreview = promptPreview,
                beforeCandidateCount = fillParsed.beforeCandidateCount
            )
        }

        return ArenaSendResult(
            sent = true,
            status = "SENT",
            beforeTurnCount = fillParsed.beforeTurnCount,
            selectedModel = selectedModel,
            baselineLastText = fillParsed.baselineLastText,
            promptPreview = promptPreview,
            beforeCandidateCount = fillParsed.beforeCandidateCount
        )
    }

    suspend fun pollTurn(
        webView: WebView,
        beforeTurnCount: Int,
        baselineLastText: String = "",
        promptPreview: String = "",
        beforeCandidateCount: Int = 0
    ): ArenaPollSnapshot =
        withContext(Dispatchers.Main) {
            val raw = evaluateJsSuspend(
                webView,
                buildPollScript(
                    beforeTurnCount = beforeTurnCount,
                    baselineLastText = baselineLastText,
                    promptPreview = promptPreview,
                    beforeCandidateCount = beforeCandidateCount
                )
            )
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
                turnCount = obj.optInt("turnCount", 0),
                isDirectMode = obj.optBoolean("isDirectMode", true),
                hasMultipleModels = obj.optBoolean("hasMultipleModels", false)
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
                message = obj.optString("message").takeIf { it.isNotBlank() },
                baselineLastText = obj.optString("baselineLastText"),
                promptPreview = obj.optString("promptPreview"),
                beforeCandidateCount = obj.optInt("beforeCandidateCount", 0)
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

    internal fun buildPollScript(
        beforeTurnCount: Int,
        baselineLastText: String = "",
        promptPreview: String = "",
        beforeCandidateCount: Int = 0
    ): String {
        val quotedBaselineLastText = JSONObject.quote(baselineLastText)
        val quotedPromptPreview = JSONObject.quote(promptPreview)
        return """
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
            var battleVoteVisible = isBattleUiVisible();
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

            var isGenerating = isStopButtonVisible();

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

            // Only extract assistant message & inspect responder model if a CONFIRMED new turn exists after beforeTurnCount
            var info = collectArenaTurnInfo($quotedPromptPreview);
            var baselineSig = $quotedBaselineLastText;
            var lastSig = info.baselineSig || '';
            var hasBaseline = !!baselineSig;
            var baselineChanged = !!lastSig && lastSig !== baselineSig;
            var newCandidateAppeared = $beforeCandidateCount > 0
                ? (info.candidates.length > $beforeCandidateCount || (hasBaseline && baselineChanged))
                : (!hasBaseline || baselineChanged);
            var turnProgressed = (info.turnCount > $beforeTurnCount) || info.userPromptSeen;
            var hasNewTurn = info.candidates.length > 0 && turnProgressed && newCandidateAppeared;

            var answerText = hasNewTurn ? info.lastText : '';
            var latestNode = hasNewTurn ? info.latestNode : null;

            // Detect responder model label strictly inside the new assistant turn bubble (never the global model selector pill)
            var responderModel = '';
            var sideBySideCount = 0;
            if (latestNode) {
                var inpEl = findArenaInput();
                var modelTriggerEl = findArenaModelTrigger();
                var cardRoot = latestNode.closest
                    ? latestNode.closest('[data-testid*="turn" i], [data-testid*="message" i], [data-message-author-role], article')
                    : null;
                if (cardRoot && ((inpEl && cardRoot.contains(inpEl)) || (modelTriggerEl && cardRoot.contains(modelTriggerEl)))) {
                    cardRoot = null;
                }
                if (!cardRoot && latestNode.parentElement) {
                    var pe = latestNode.parentElement;
                    if (!(inpEl && pe.contains(inpEl)) && !(modelTriggerEl && pe.contains(modelTriggerEl))) {
                        cardRoot = pe;
                    }
                }
                if (cardRoot) {
                    var rowWrap = cardRoot.parentElement;
                    if (rowWrap && rowWrap.children && rowWrap.children.length >= 2 &&
                        !(inpEl && rowWrap.contains(inpEl))) {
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
                        var hb = hdrBtns[h];
                        if (modelTriggerEl && (hb === modelTriggerEl || modelTriggerEl.contains(hb) || hb.contains(modelTriggerEl))) continue;
                        if (hb.closest && hb.closest('form, [contenteditable="true"], nav, [role="dialog"], [role="menu"]')) continue;
                        var hr = hb.getBoundingClientRect ? hb.getBoundingClientRect() : null;
                        if (!hr || hr.width < 16 || hr.height < 10) continue;
                        var ht = (hb.innerText || hb.textContent || '').replace(/\s+/g, ' ').trim();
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
                    turnCount: info.turnCount,
                    url: currentUrl,
                    responderModel: responderModel,
                    randomBattleDetected: true,
                    skipClicked: false
                });
            }

            if (hasNewTurn && responderModel && responderModel.toLowerCase().indexOf('haiku') === -1 &&
                /\bmax\b|\brouter\b|deepseek|mimo|qwen|kimi|gpt-|gemini|llama|grok|inkling|hy4|mistral|minimax|muse-ember/i.test(responderModel)) {
                return JSON.stringify({
                    status: 'WRONG_MODEL',
                    answerText: '',
                    isGenerating: false,
                    errorText: '',
                    turnCount: info.turnCount,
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
                turnCount: info.turnCount,
                url: currentUrl,
                responderModel: responderModel,
                randomBattleDetected: false,
                skipClicked: false
            });
        })();
        """.trimIndent()
    }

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
        function collectArenaTurnInfo(promptPreview) {
            var allMsgNodes = queryAllDeep(document, '[data-testid*="message" i], [data-message-author-role], .prose, .markdown-body, article');
            var previewNorm = (promptPreview || '').replace(/\s+/g, ' ').trim().toLowerCase().slice(0, 64);
            var previewKey = previewNorm.length >= 12 ? previewNorm.slice(0, 44) : '';
            var candidates = [];
            var latestNode = null;
            var lastText = '';
            var turnCount = 0;
            var userPromptSeen = false;
            for (var i = 0; i < allMsgNodes.length; i++) {
                var node = allMsgNodes[i];
                if (node.closest && node.closest('nav, header, footer, aside, form, [contenteditable="true"], [role="dialog"], [role="menu"], [role="listbox"]')) continue;
                if (node.parentElement && node.parentElement.closest &&
                    node.parentElement.closest('.prose, .markdown-body, [data-message-author-role]')) continue;
                var nr = node.getBoundingClientRect ? node.getBoundingClientRect() : null;
                if (nr && (nr.width < 12 || nr.height < 8)) continue;
                var roleAttr = (node.getAttribute('data-message-author-role') || '').toLowerCase();
                var testIdAttr = (node.getAttribute('data-testid') || '').toLowerCase();
                var cloned = node.cloneNode(true);
                var noise = cloned.querySelectorAll('button, [role="button"], svg, script, style, textarea');
                for (var n = 0; n < noise.length; n++) {
                    if (noise[n].parentNode) noise[n].parentNode.removeChild(noise[n]);
                }
                var rawT = (cloned.innerText || cloned.textContent || '').trim();
                if (!rawT) continue;
                var normT = rawT.replace(/\s+/g, ' ').trim();
                var lowNorm = normT.toLowerCase();
                var isPromptEcho = (previewKey && lowNorm.indexOf(previewKey) !== -1) ||
                    normT.indexOf('Главная цель пользователя:') === 0 ||
                    normT.indexOf('Ты — браузерный исполнитель') === 0;
                var isUserRole = roleAttr === 'user' || /\buser\b/.test(testIdAttr);
                if (isPromptEcho || isUserRole) {
                    turnCount++;
                    if (isPromptEcho || isUserRole) userPromptSeen = true;
                    continue;
                }
                turnCount++;
                candidates.push(rawT);
                lastText = rawT;
                latestNode = node;
            }
            var baselineSig = lastText ? lastText.replace(/\s+/g, ' ').trim().slice(0, 120) : '';
            return {
                turnCount: turnCount,
                userPromptSeen: userPromptSeen,
                candidates: candidates,
                lastText: lastText,
                latestNode: latestNode,
                baselineSig: baselineSig
            };
        }
        function isStopButtonVisible() {
            var stopBtns = queryAllDeep(document, 'button[aria-label*="Stop" i], button[data-testid*="stop" i]');
            for (var s = 0; s < stopBtns.length; s++) {
                var r = stopBtns[s].getBoundingClientRect();
                if (r.width > 6 && r.height > 6) return true;
            }
            return false;
        }
        function findArenaInput() {
            var selectors = [
                'textarea[placeholder*="Enter your prompt" i]',
                'textarea[placeholder*="Ask" i]',
                'textarea[placeholder*="Message" i]',
                'textarea[placeholder*="Type" i]',
                'textarea[placeholder*="Chat" i]',
                'textarea',
                '.ProseMirror',
                '[contenteditable="true"][role="textbox"]',
                '[contenteditable="true"]:not([aria-hidden="true"])',
                '[role="textbox"]'
            ];
            for (var i = 0; i < selectors.length; i++) {
                var list = queryAllDeep(document, selectors[i]);
                for (var j = 0; j < list.length; j++) {
                    var el = list[j];
                    if (el.closest && el.closest('[role="dialog"], [role="listbox"], [role="menu"]')) continue;
                    var r = el.getBoundingClientRect();
                    if (r.width > 80 && r.height > 20 && !el.disabled && el.getAttribute('aria-disabled') !== 'true') {
                        return el;
                    }
                }
            }
            return null;
        }
        function findArenaSendButton(inp) {
            var explicitBtns = queryAllDeep(document, 'button[type="submit"], button[data-testid*="send" i], button[aria-label*="Send" i], button[aria-label*="Submit" i], [role="button"][aria-label*="Send" i]');
            for (var i = 0; i < explicitBtns.length; i++) {
                var b = explicitBtns[i];
                if (b.disabled || b.getAttribute('aria-disabled') === 'true') continue;
                if (b.closest && b.closest('nav, [role="dialog"], [role="menu"], [role="listbox"]')) continue;
                var r = b.getBoundingClientRect();
                if (r.width < 12 || r.height < 12) continue;
                var aria = ((b.getAttribute('aria-label') || '') + ' ' + (b.innerText || '')).toLowerCase();
                if (/stop|attach|upload|skip|direct|battle|model|haiku|max|mic|voice|record|image|photo/.test(aria)) continue;
                return b;
            }
            if (!inp) return null;
            var ir = inp.getBoundingClientRect();
            var container = inp.parentElement;
            for (var step = 0; step < 5 && container; step++) {
                var tag = (container.tagName || '').toLowerCase();
                if (tag === 'body' || tag === 'main' || tag === 'html') break;
                var cr = container.getBoundingClientRect();
                if (cr.height > window.innerHeight * 0.6) break;
                var btns = queryAllDeep(container, 'button, [role="button"]');
                var bestSend = null;
                var bestScore = -100000;
                for (var f = 0; f < btns.length; f++) {
                    var fb = btns[f];
                    if (fb.disabled || fb.getAttribute('aria-disabled') === 'true') continue;
                    var fr = fb.getBoundingClientRect();
                    if (fr.width < 16 || fr.height < 16 || fr.width > 96 || fr.height > 72) continue;
                    var txt = ((fb.innerText || '') + ' ' + (fb.getAttribute('aria-label') || '') + ' ' + (fb.getAttribute('title') || '')).trim().toLowerCase();
                    if (txt.length > 0 && /direct|battle|haiku|claude|max|router|attach|upload|add|plus|mic|voice|record|stop|skip|search|web|image|photo|high|reasoning|^t$/.test(txt)) continue;
                    var hasSvg = fb.querySelector && !!fb.querySelector('svg');
                    if (!hasSvg && txt.indexOf('send') === -1 && txt.indexOf('submit') === -1) continue;
                    var score = fr.right + (hasSvg ? 80 : 0) + (fr.left >= ir.left + ir.width * 0.35 ? 120 : 0);
                    if (fb.getAttribute('type') === 'submit') score += 200;
                    if (score > bestScore) {
                        bestScore = score;
                        bestSend = fb;
                    }
                }
                if (bestSend) return bestSend;
                container = container.parentElement;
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
                if (b.closest && b.closest('header, nav, .prose, .markdown-body, [role="menu"], [role="listbox"], [role="dialog"]')) continue;
                var r = b.getBoundingClientRect();
                if (r.width < 24 || r.height < 12) continue;
                var txt = (b.innerText || b.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                if (!txt || txt.length > 36) continue;
                if (/^(direct(\s+chat)?|battle|random\s+battle|side[-\s]?by[-\s]?side|прямой(\s+чат)?|баттл|сравнение)(\s|$)/i.test(txt)) {
                    return b;
                }
            }
            return null;
        }
        function clickDirectModeOption() {
            var containers = queryAllDeep(document, '[role="menu"], [role="listbox"], [role="dialog"], [data-radix-popper-content-wrapper], [data-state="open"]');
            var best = null;
            var bestScore = -1;
            function scanItems(root) {
                var items = queryAllDeep(root, '[role="menuitem"], [role="option"], [role="tab"], button, a, div[tabindex], li');
                for (var m = 0; m < items.length; m++) {
                    var el = items[m];
                    var mr = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
                    if (!mr || mr.width < 24 || mr.height < 12) continue;
                    var mt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                    if (!mt || mt.length > 140) continue;
                    var score = -1;
                    if (mt === 'direct chat' || mt === 'direct' || mt === 'прямой чат' || mt === 'прямой') {
                        score = 200;
                    } else if (/^(direct\s*chat|direct|прямой\s*чат)(\b|\s)/i.test(mt) &&
                        mt.indexOf('battle') === -1 && mt.indexOf('side-by-side') === -1) {
                        score = 120 - Math.min(mt.length, 80);
                    }
                    if (score > bestScore) {
                        bestScore = score;
                        best = el;
                    }
                }
            }
            for (var c = 0; c < containers.length; c++) {
                scanItems(containers[c]);
            }
            if (!best) {
                var tabs = queryAllDeep(document, '[role="tab"], [role="menuitem"], [role="option"]');
                for (var t = 0; t < tabs.length; t++) {
                    var tel = tabs[t];
                    var tr = tel.getBoundingClientRect ? tel.getBoundingClientRect() : null;
                    if (!tr || tr.width < 20 || tr.height < 12) continue;
                    var tt = (tel.innerText || tel.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                    if (tt === 'direct chat' || tt === 'direct' || tt === 'прямой чат') {
                        best = tel;
                        break;
                    }
                }
            }
            if (best) {
                var isSelectedTab = best.getAttribute('aria-selected') === 'true' || best.getAttribute('aria-pressed') === 'true';
                if (isSelectedTab && best.getAttribute('role') === 'tab') return true;
                try { best.click(); return true; } catch (e) {}
            }
            return false;
        }
        function isBattleUiVisible() {
            var voteBtns = queryAllDeep(document, 'button, [role="button"]');
            for (var v = 0; v < voteBtns.length; v++) {
                var vr = voteBtns[v].getBoundingClientRect();
                if (vr.width < 16 || vr.height < 12) continue;
                var vt = (voteBtns[v].innerText || voteBtns[v].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                if (/^(left|right|model\s*[ab]|[ab])\s+is\s+better$|^both\s+are\s+bad$|^tie$|^([abав]|модель\s*[abав]|левый|правый|левая|правая)\s+лучше$|^оба\s+(плохие|варианта\s+плохие)$|^ничья$/i.test(vt)) {
                    return true;
                }
            }
            return false;
        }
        function setModelSearchInput(queryText) {
            var inputs = queryAllDeep(document, 'input[placeholder*="Search" i], input[placeholder*="model" i], input[placeholder*="Поиск" i], input[type="search"], [role="listbox"] input, [role="dialog"] input, [data-radix-popper-content-wrapper] input');
            for (var i = 0; i < inputs.length; i++) {
                var inp = inputs[i];
                var r = inp.getBoundingClientRect();
                if (r.width > 30 && r.height > 12) {
                    inp.focus();
                    var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                    if (inp._valueTracker) {
                        try { inp._valueTracker.setValue(''); } catch (e) {}
                    }
                    if (setter) setter.call(inp, queryText); else inp.value = queryText;
                    try {
                        inp.dispatchEvent(new InputEvent('input', { bubbles: true, data: queryText }));
                    } catch (e) {
                        inp.dispatchEvent(new Event('input', { bubbles: true }));
                    }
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
                el.getAttribute('aria-current') === 'true' ||
                el.getAttribute('data-selected') === 'true' ||
                el.getAttribute('data-state') === 'checked' ||
                el.getAttribute('data-state') === 'on') {
                return true;
            }
            if (el.querySelector && el.querySelector('input[type="checkbox"]:checked, input[type="radio"]:checked, [aria-checked="true"], [aria-selected="true"], [data-state="checked"], [data-selected="true"]')) {
                return true;
            }
            var cls = (typeof el.className === 'string' ? el.className : '').toLowerCase();
            if (/\b(selected|active|checked|bg-accent|bg-secondary|border-primary|ring-primary)\b/.test(cls)) {
                return true;
            }
            // Checkmark SVG or removable close 'x' inside option/chip
            if (el.querySelectorAll) {
                var er = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
                var svgs = el.querySelectorAll('svg');
                for (var s = 0; s < svgs.length; s++) {
                    var svg = svgs[s];
                    var scls = ((typeof svg.className === 'string' ? svg.className : (svg.getAttribute('class') || '')) + ' ' +
                        (svg.getAttribute('aria-label') || '') + ' ' +
                        (svg.getAttribute('data-testid') || '')).toLowerCase();
                    if (/check|selected|tick/.test(scls)) return true;
                    var sr = svg.getBoundingClientRect ? svg.getBoundingClientRect() : null;
                    if (er && sr && sr.width >= 10 && sr.width <= 24 && sr.left > er.left + er.width * 0.55) {
                        var poly = svg.querySelector('polyline, path');
                        var pStr = poly ? ((poly.getAttribute('points') || '') + ' ' + (poly.getAttribute('d') || '')) : '';
                        if (poly && !/chevron|arrow|down/i.test(scls) && (poly.tagName === 'polyline' || /m\s*20\s+6|m\s*4\s+12/i.test(pStr))) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
        function selectBestHaikuOption() {
            var opts = queryAllDeep(document, '[role="option"], [role="menuitem"], [role="button"], li, button, div[tabindex], div[class*="cursor-pointer"]');
            var best = null;
            var bestScore = -1;
            for (var i = 0; i < opts.length; i++) {
                var el = opts[i];
                if (el.closest && el.closest('nav, header, aside, .prose, .markdown-body')) continue;
                var rect = el.getBoundingClientRect();
                if (rect.width < 24 || rect.height < 14) continue;
                var txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
                if (!txt || txt.length > 130) continue;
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
        function isExplicitRemoveButton(btn) {
            if (!btn) return false;
            var txt = ((btn.getAttribute('aria-label') || '') + ' ' +
                (btn.getAttribute('title') || '') + ' ' +
                (btn.innerText || btn.textContent || '')).replace(/\s+/g, ' ').trim().toLowerCase();
            return /^(×|x|✕)$|remove|unselect|deselect|clear|close/.test(txt);
        }
        function unselectNonHaikuByDirectTap(forceMaxTap) {
            var tr = findArenaModelTrigger();
            var trDesc = tr ? describeModelTrigger(tr) : '';
            var trLow = trDesc.toLowerCase();
            var triggerCleanHaiku = trLow.indexOf('haiku') !== -1 &&
                trLow.indexOf('max') === -1 &&
                trLow.indexOf('router') === -1 &&
                trLow.indexOf('multi_model') === -1 &&
                trLow.indexOf('2 model') === -1 &&
                trLow.indexOf('+1') === -1 &&
                trLow.indexOf(',') === -1;
            if (triggerCleanHaiku && !forceMaxTap) {
                return 'CLEAN';
            }

            var triggerShowsMultiOrMax = !!forceMaxTap ||
                trLow.indexOf('max') !== -1 ||
                trLow.indexOf('multi_model') !== -1 ||
                trLow.indexOf('2 model') !== -1 ||
                trLow.indexOf('+1') !== -1 ||
                trLow.indexOf(',') !== -1;

            var candidates = queryAllDeep(document, '[role="option"], [role="menuitem"], [role="button"], li, button, div[tabindex], div[class*="cursor-pointer"], span[class*="chip" i], div[class*="chip" i], div[class*="pill" i]');
            var bestMaxEl = null;
            var bestMaxScore = -1;
            for (var i = 0; i < candidates.length; i++) {
                var el = candidates[i];
                if (tr && (el === tr || tr.contains(el) || el.contains(tr))) continue;
                if (el.closest && el.closest('nav, header, aside, .prose, .markdown-body')) continue;
                var rect = el.getBoundingClientRect();
                if (rect.width < 20 || rect.height < 14) continue;

                var rawTxt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
                var attrTxt = ((el.getAttribute('aria-label') || '') + ' ' + (el.getAttribute('title') || '')).trim();
                var imgAlt = '';
                if (el.querySelectorAll) {
                    var imgs = el.querySelectorAll('img[alt], svg[aria-label]');
                    for (var k = 0; k < imgs.length; k++) {
                        imgAlt += ' ' + (imgs[k].getAttribute('alt') || imgs[k].getAttribute('aria-label') || '');
                    }
                }
                var txt = (rawTxt || attrTxt || imgAlt).replace(/\s+/g, ' ').trim();
                var low = txt.toLowerCase();
                if (!low || low.length > 140) continue;
                if (low === 'deselect all' || low === 'clear all' || low === 'clear selection' ||
                    low === 'direct' || low === 'direct chat' || low === 'battle' ||
                    low.indexOf('haiku') !== -1 || low.indexOf('minimax') !== -1) {
                    continue;
                }

                var isMaxExact = (low === 'max' || /^max(\s+[×x✕\-\•·]|\s|$)/i.test(low));
                var hasMaxAlt = /\bmax\b/i.test(imgAlt) && low.indexOf('minimax') === -1 && low.length < 40;
                var isMaxItem = isMaxExact || hasMaxAlt;
                var selected = isOptionSelected(el);
                var isOtherNonHaikuSelected = selected && /\b(max|router|gpt|deepseek|mimo|qwen|kimi|gemini|llama|grok)\b/i.test(low);

                if ((isMaxItem && selected) || isOtherNonHaikuSelected) {
                    var innerBtn = el.querySelector ? el.querySelector('button') : null;
                    var tapTarget = (innerBtn && isExplicitRemoveButton(innerBtn)) ? innerBtn : el;
                    try { tapTarget.scrollIntoView({ block: 'center' }); } catch (e) {}
                    try { tapTarget.click(); return 'TAPPED:' + txt; } catch (e) {}
                }

                if (isMaxItem) {
                    var mScore = (low === 'max' ? 100 : (isMaxExact ? 60 : 30));
                    if (el.getAttribute('role') === 'option' || el.getAttribute('role') === 'menuitem') mScore += 20;
                    if (el.tagName === 'BUTTON') mScore += 10;
                    if (mScore > bestMaxScore) {
                        bestMaxScore = mScore;
                        bestMaxEl = el;
                    }
                }
            }

            if (bestMaxEl && triggerShowsMultiOrMax) {
                var rmBtn = bestMaxEl.querySelector ? bestMaxEl.querySelector('button') : null;
                var tapFallback = (rmBtn && isExplicitRemoveButton(rmBtn)) ? rmBtn : bestMaxEl;
                try { tapFallback.scrollIntoView({ block: 'center' }); } catch (e) {}
                try { tapFallback.click(); return 'TAPPED:max'; } catch (e) {}
            }
            return 'NONE';
        }
        function closeModelPicker() {
            if (!isModelPickerOpen()) return;
            var closeBtns = queryAllDeep(document, 'button[aria-label*="Close" i], button[aria-label*="Done" i], [role="dialog"] button');
            for (var c = 0; c < closeBtns.length; c++) {
                var cb = closeBtns[c];
                var cl = ((cb.getAttribute('aria-label') || '') + ' ' + (cb.innerText || '')).trim().toLowerCase();
                if (cl === 'close' || cl === 'done' || cl === 'apply' || cl === '×' || cl === 'x') {
                    try { cb.click(); return; } catch (e) {}
                }
            }
            try {
                document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, bubbles: true }));
            } catch (e) {}
            var inp = findArenaInput();
            if (inp) {
                try { inp.focus(); } catch (e) {}
            }
            var topTarget = document.elementFromPoint(Math.floor(window.innerWidth * 0.5), 160);
            if (topTarget && topTarget !== document.body && !(topTarget.closest && topTarget.closest('[role="dialog"], [role="listbox"], [role="menu"]'))) {
                try { topTarget.click(); } catch (e) {}
            }
        }
        function isModelPickerOpen() {
            var inputs = queryAllDeep(document, 'input[placeholder*="Search" i], input[placeholder*="model" i], input[placeholder*="Поиск" i], input[type="search"]');
            for (var i = 0; i < inputs.length; i++) {
                var r = inputs[i].getBoundingClientRect();
                if (r.width > 40 && r.height > 14) return true;
            }
            var btns = queryAllDeep(document, 'button, [role="button"]');
            for (var j = 0; j < btns.length; j++) {
                var br = btns[j].getBoundingClientRect();
                if (br.width < 24 || br.height < 12) continue;
                var bt = (btns[j].innerText || btns[j].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                if (bt === 'deselect all' || bt === 'top text models') return true;
            }
            return false;
        }
        function countModelIconsInTrigger(tr) {
            if (!tr || !tr.querySelectorAll) return 0;
            var trRect = tr.getBoundingClientRect ? tr.getBoundingClientRect() : null;
            var els = tr.querySelectorAll('img, svg');
            var count = 0;
            for (var i = 0; i < els.length; i++) {
                var el = els[i];
                var r = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
                if (!r || r.width < 10 || r.height < 10) continue;
                var cls = ((typeof el.className === 'string' ? el.className : (el.getAttribute('class') || '')) + ' ' +
                    (el.getAttribute('aria-label') || '') + ' ' +
                    (el.getAttribute('alt') || '')).toLowerCase();
                var isRightEdgeSmallChevron = trRect && r.width <= 16 && r.left > trRect.left + trRect.width * 0.58;
                if (/chevron|caret|arrow-down|angle-down|expand/.test(cls) || isRightEdgeSmallChevron) continue;
                count++;
            }
            return count;
        }
        function collectTriggerMeta(tr) {
            var bits = [];
            if (!tr) return '';
            var aria = (tr.getAttribute('aria-label') || '').trim();
            var title = (tr.getAttribute('title') || '').trim();
            if (aria) bits.push(aria);
            if (title && title !== aria) bits.push(title);
            if (tr.querySelectorAll) {
                var icons = tr.querySelectorAll('img[alt], svg[aria-label], [data-model], [title]');
                for (var i = 0; i < icons.length; i++) {
                    var ic = icons[i];
                    var v = (ic.getAttribute('alt') || ic.getAttribute('aria-label') || ic.getAttribute('data-model') || ic.getAttribute('title') || '').trim();
                    if (v && bits.indexOf(v) === -1) bits.push(v);
                }
            }
            return bits.join(', ');
        }
        function describeModelTrigger(tr) {
            if (!tr) return '';
            var rawTxt = (tr.innerText || tr.textContent || '').replace(/\s+/g, ' ').trim();
            var meta = collectTriggerMeta(tr);
            var iconCount = countModelIconsInTrigger(tr);
            var lowRaw = rawTxt.toLowerCase();
            var lowMeta = meta.toLowerCase();
            if (rawTxt) {
                if ((lowMeta.indexOf('max') !== -1 || iconCount >= 2) &&
                    lowRaw.indexOf('max') === -1 &&
                    lowRaw.indexOf('2 model') === -1 &&
                    lowRaw.indexOf(',') === -1) {
                    return 'MULTI_MODEL (' + (meta ? meta + ', ' : '') + rawTxt + ')';
                }
                return rawTxt;
            }
            if (lowMeta.indexOf('max') !== -1 || iconCount >= 2) {
                return 'MULTI_MODEL' + (meta ? ' (' + meta + ')' : ' (' + iconCount + ' icons)');
            }
            if (iconCount === 1 || meta) {
                return 'ICON_SINGLE' + (meta ? ' (' + meta + ')' : '');
            }
            return '';
        }
        function isModelTriggerCandidate(tr, inpRect) {
            if (!tr) return false;
            if (tr.closest && tr.closest('nav, header, aside, footer, .prose, .markdown-body, [role="menu"], [role="listbox"], [role="dialog"]')) return false;
            var rect = tr.getBoundingClientRect();
            if (rect.width < 28 || rect.height < 16 || rect.height > 72) return false;
            if (inpRect && rect.top < Math.max(0, inpRect.top - 180) && rect.top < 110) return false;

            var label = (tr.innerText || tr.textContent || '').replace(/\s+/g, ' ').trim();
            var low = label.toLowerCase();
            if (low.length > 80) return false;
            if (/^(direct(\s+chat)?|battle|random\s+battle|side[-\s]?by[-\s]?side|прямой(\s+чат)?|баттл|t|deselect all|skip|send|submit|stop|attach|upload|\+)$/.test(low)) {
                return false;
            }
            var meta = collectTriggerMeta(tr).toLowerCase();
            var combined = (low + ' ' + meta).trim();
            if (/\b(max|router|gpt|claude|haiku|sonnet|gemini|deepseek|mimo|llama|qwen|kimi|mistral|grok|anthropic|openai|o3|o4|select a model|choose a model|model)\b/i.test(combined)) {
                return true;
            }
            var hasPopup = tr.getAttribute('role') === 'combobox' ||
                tr.getAttribute('aria-haspopup') === 'listbox' ||
                tr.getAttribute('aria-haspopup') === 'dialog' ||
                tr.getAttribute('aria-haspopup') === 'menu';
            if (hasPopup && (!low || low.length > 1)) return true;

            // Icon-only mobile model selector pill (e.g., [M] [A\] v) inside/near composer toolbar
            var iconCount = countModelIconsInTrigger(tr);
            var hasSvgChevron = !!(tr.querySelector && tr.querySelector('svg') && rect.width >= 36);
            if (!low && (iconCount >= 2 || (iconCount >= 1 && hasSvgChevron)) && inpRect && rect.top >= inpRect.top - 20) {
                var ariaAll = (tr.getAttribute('aria-label') || '') + ' ' + (tr.getAttribute('title') || '');
                if (!/attach|upload|add|plus|mic|voice|record|send|submit|stop|image|photo|search|web|format|text|mode/i.test(ariaAll)) {
                    return true;
                }
            }
            return false;
        }
        function findArenaModelTrigger() {
            var inp = findArenaInput();
            var inpRect = inp ? inp.getBoundingClientRect() : null;
            // 1. Prefer searching inside composer container around input first
            if (inp) {
                var box = inp.parentElement;
                for (var step = 0; step < 5 && box; step++) {
                    var tag = (box.tagName || '').toLowerCase();
                    if (tag === 'body' || tag === 'main' || tag === 'html') break;
                    var btns = queryAllDeep(box, 'button[role="combobox"], [role="combobox"], [data-testid*="model" i] button, button[aria-haspopup], button');
                    var bestInBox = null;
                    var bestRight = -1;
                    for (var b = 0; b < btns.length; b++) {
                        if (isModelTriggerCandidate(btns[b], inpRect)) {
                            var br = btns[b].getBoundingClientRect();
                            var bMeta = (describeModelTrigger(btns[b]) || '').toLowerCase();
                            var score = br.right + (bMeta.indexOf('haiku') !== -1 || bMeta.indexOf('max') !== -1 || bMeta.indexOf('multi_model') !== -1 ? 500 : 0);
                            if (score > bestRight) {
                                bestRight = score;
                                bestInBox = btns[b];
                            }
                        }
                    }
                    if (bestInBox) return bestInBox;
                    box = box.parentElement;
                }
            }
            // 2. Document-wide fallback (still excluding header/nav/top title bar)
            var triggers = queryAllDeep(
                document,
                'button[role="combobox"], [role="combobox"], [data-testid*="model" i] button, ' +
                'button[aria-haspopup="listbox"], button[aria-haspopup="dialog"], button[aria-label*="model" i], button'
            );
            for (var i = 0; i < triggers.length; i++) {
                if (isModelTriggerCandidate(triggers[i], inpRect)) {
                    return triggers[i];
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
                return JSON.stringify({ status: 'WRONG_PAGE', url: url, selectedModel: '', turnCount: 0, isDirectMode: false, hasMultipleModels: false });
            }
            var bodyTxt = (document.body && document.body.innerText || '').toLowerCase();
            if (/verify you are human|just a moment|checking your browser|enable javascript and cookies/i.test(bodyTxt) ||
                document.querySelector('iframe[src*="challenges.cloudflare.com"]')) {
                return JSON.stringify({ status: 'CHALLENGE_REQUIRED', url: url, selectedModel: '', turnCount: 0, isDirectMode: false, hasMultipleModels: false });
            }
            var inp = findArenaInput();
            if (!inp) {
                if (/sign in|log in to continue|sign up to continue/i.test(bodyTxt)) {
                    return JSON.stringify({ status: 'CHALLENGE_REQUIRED', url: url, selectedModel: '', turnCount: 0, isDirectMode: false, hasMultipleModels: false });
                }
                return JSON.stringify({ status: 'LOADING', url: url, selectedModel: '', turnCount: 0, isDirectMode: false, hasMultipleModels: false });
            }
            var selectedModel = '';
            var tr = findArenaModelTrigger();
            if (tr) {
                selectedModel = describeModelTrigger(tr);
            }
            var modeBtn = findArenaModeTrigger();
            var modeTxt = modeBtn ? ((modeBtn.innerText || modeBtn.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase()) : '';
            var lowUrl = url.toLowerCase();
            var isDirectMode = (!modeTxt || modeTxt.indexOf('direct') !== -1 || modeTxt.indexOf('прям') !== -1) &&
                !isBattleUiVisible() &&
                lowUrl.indexOf('mode=battle') === -1 &&
                lowUrl.indexOf('mode=side') === -1;
            var lowSel = selectedModel.toLowerCase();
            var hasMultipleModels = lowSel.indexOf('multi_model') !== -1 ||
                lowSel.indexOf('max') !== -1 ||
                lowSel.indexOf('2 model') !== -1 ||
                lowSel.indexOf('+1') !== -1 ||
                lowSel.indexOf(',') !== -1;
            var turnInfo = collectArenaTurnInfo('');
            return JSON.stringify({
                status: 'READY',
                url: url,
                selectedModel: selectedModel,
                turnCount: turnInfo.turnCount,
                isDirectMode: isDirectMode,
                hasMultipleModels: hasMultipleModels
            });
        })();
    """.trimIndent()
}
