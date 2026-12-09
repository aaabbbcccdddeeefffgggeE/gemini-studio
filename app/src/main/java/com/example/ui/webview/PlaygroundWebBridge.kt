package com.example.ui.webview

import android.util.Base64
import android.webkit.WebView
import com.example.model.ChatAttachment
import com.example.model.GroundingSource
import com.example.model.ThinkingLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import kotlin.coroutines.resume

enum class PlaygroundStatus {
    READY,
    LOADING,
    LOGIN_REQUIRED,
    WRONG_PAGE
}

data class PlaygroundReadiness(
    val status: PlaygroundStatus,
    val url: String = "",
    val turnCount: Int = 0
)

data class PlaygroundSendConfig(
    val promptText: String,
    val attachments: List<ChatAttachment> = emptyList(),
    val modelLabel: String = "4 Hydrogen",
    val thinkingLevel: ThinkingLevel = ThinkingLevel.HIGH,
    val systemInstruction: String = "",
    val googleSearchEnabled: Boolean = true,
    val urlContextEnabled: Boolean = true,
    val codeExecutionEnabled: Boolean = true,
    val structuredOutputEnabled: Boolean = false,
    val structuredOutputSchemaJson: String = "",
    val useNativeStructuredOutputUi: Boolean = true,
    val temporaryChat: Boolean = false
)

data class PlaygroundSendResult(
    val sent: Boolean,
    val status: String,
    val beforeTurnCount: Int = 0,
    val message: String? = null
)

data class PlaygroundPollSnapshot(
    val status: String = "WAITING",
    val thoughtText: String = "",
    val answerText: String = "",
    val isGenerating: Boolean = true,
    val errorText: String? = null,
    val turnCount: Int = 0,
    val chatUrl: String = "",
    val sources: List<GroundingSource> = emptyList()
)

object PlaygroundWebBridge {

    const val NEW_CHAT_URL = "https://aistudio.google.com/prompts/new_chat"
    const val TEMP_CHAT_URL = "https://aistudio.google.com/prompts/new_chat?temporary=true"

    suspend fun inspectReadiness(webView: WebView): PlaygroundReadiness = withContext(Dispatchers.Main) {
        val raw = evaluateJsSuspend(webView, INSPECT_READINESS_JS)
        parseReadinessJson(raw)
    }

    suspend fun awaitReady(webView: WebView, timeoutMs: Long = 16_000L): PlaygroundReadiness {
        val deadline = System.currentTimeMillis() + timeoutMs
        var readiness = inspectReadiness(webView)
        while ((readiness.status == PlaygroundStatus.LOADING || readiness.status == PlaygroundStatus.WRONG_PAGE) &&
            System.currentTimeMillis() < deadline
        ) {
            delay(320L)
            readiness = inspectReadiness(webView)
        }
        return readiness
    }

    suspend fun waitForSavedChatUrl(webView: WebView, timeoutMs: Long = 1_600L): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        var latestUrl = withContext(Dispatchers.Main) {
            evaluateJsSuspend(webView, "(function(){ return String((window.location && window.location.href) || ''); })();")
                ?.trim('"').orEmpty()
        }
        while (latestUrl.contains("/new_chat") && System.currentTimeMillis() < deadline) {
            delay(250L)
            latestUrl = withContext(Dispatchers.Main) {
                evaluateJsSuspend(webView, "(function(){ return String((window.location && window.location.href) || ''); })();")
                    ?.trim('"').orEmpty()
            }
        }
        return latestUrl
    }

    suspend fun openNewChat(webView: WebView, temporary: Boolean = false) {
        withContext(Dispatchers.Main) {
            if (temporary) {
                webView.loadUrl(TEMP_CHAT_URL)
            } else {
                val clicked = evaluateJsSuspend(
                    webView,
                    """
                    (function() {
                        var h = (window.location && window.location.hostname) ? window.location.hostname.toLowerCase() : '';
                        if (h.indexOf('aistudio.google.com') === -1) return 'NAV';
                        if (window.location.href && window.location.href.indexOf('temporary=true') !== -1) return 'NAV';
                        var btn = document.querySelector('a[href*="/prompts/new_chat"]:not([href*="temporary"]), button[aria-label*="New prompt" i], button[aria-label*="New chat" i], a[aria-label*="Create new prompt" i]');
                        if (btn) { btn.click(); return 'CLICKED'; }
                        return 'NAV';
                    })();
                    """.trimIndent()
                )?.trim('"')
                if (clicked != "CLICKED") {
                    webView.loadUrl(NEW_CHAT_URL)
                }
            }
        }
    }

    fun stripTemporaryChatParam(url: String): String {
        val trimmed = url.trim()
        if (!trimmed.contains("temporary=", ignoreCase = true)) return trimmed
        val hashPart = trimmed.substringAfter("#", "")
        val beforeHash = trimmed.substringBefore("#")
        val base = beforeHash.substringBefore("?")
        val query = beforeHash.substringAfter("?", "")
        val filteredParams = query.split("&")
            .filter { param ->
                param.isNotBlank() && !param.substringBefore("=").equals("temporary", ignoreCase = true)
            }
        val rebuilt = if (filteredParams.isEmpty()) base else "$base?${filteredParams.joinToString("&")}"
        return if (hashPart.isNotBlank()) "$rebuilt#$hashPart" else rebuilt
    }

    suspend fun ensureTemporaryChatDisabled(webView: WebView) {
        withContext(Dispatchers.Main) {
            val currentHref = evaluateJsSuspend(
                webView,
                "(function(){ return String((window.location && window.location.href) || ''); })();"
            )?.trim('"').orEmpty()
            if (currentHref.contains("temporary=true", ignoreCase = true)) {
                val cleaned = stripTemporaryChatParam(currentHref)
                webView.loadUrl(cleaned.ifBlank { NEW_CHAT_URL })
                return@withContext
            }
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    var h = (window.location && window.location.hostname) ? window.location.hostname.toLowerCase() : '';
                    if (h.indexOf('aistudio.google.com') === -1) return 'SKIP';
                    $QUERY_ALL_DEEP_JS
                    var tempBtns = queryAllDeep(
                        document,
                        'button[aria-label*="Temporary" i], [role="switch"][aria-label*="Temporary" i], button[mattooltip*="Temporary" i], ' +
                        'button[aria-label*="Private" i], button[aria-label*="Временн" i], button[aria-label*="Приват" i], ' +
                        '[class*="temporary-chat" i] button, ms-temporary-chat-toggle button'
                    );
                    for (var i = 0; i < tempBtns.length; i++) {
                        var tb = tempBtns[i];
                        var aria = (tb.getAttribute('aria-label') || tb.getAttribute('mattooltip') || '').toLowerCase();
                        var cls = (tb.className || '').toString().toLowerCase();
                        var hostCls = (tb.parentElement && tb.parentElement.className || '').toString().toLowerCase();
                        var checked = tb.getAttribute('aria-pressed') === 'true' ||
                            tb.getAttribute('aria-checked') === 'true' ||
                            tb.getAttribute('aria-selected') === 'true' ||
                            /\b(active|selected|checked|enabled|toggled|on)\b/.test(cls) ||
                            /\b(active|selected|checked|enabled|toggled|on)\b/.test(hostCls) ||
                            aria.indexOf('disable') !== -1 ||
                            aria.indexOf('turn off') !== -1 ||
                            aria.indexOf('exit') !== -1 ||
                            aria.indexOf('выключ') !== -1;
                        if (checked) {
                            try { tb.click(); return 'DISABLED'; } catch (e) {}
                        }
                    }
                    return 'ALREADY_OFF';
                })();
                """.trimIndent()
            )
        }
    }

    suspend fun openUrl(webView: WebView, url: String) {
        withContext(Dispatchers.Main) {
            webView.loadUrl(url)
        }
    }

    suspend fun stopGeneration(webView: WebView) {
        withContext(Dispatchers.Main) {
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var btns = queryAllDeep(document, 'ms-run-button button, button[aria-label*="Stop" i], button.stop-button');
                    for (var i = 0; i < btns.length; i++) {
                        var b = btns[i];
                        var aria = (b.getAttribute('aria-label') || '').toLowerCase();
                        var txt = (b.innerText || '').toLowerCase();
                        if (aria.indexOf('stop') !== -1 || txt.indexOf('stop') !== -1) {
                            b.click();
                            return 'STOPPED';
                        }
                    }
                    return 'NONE';
                })();
                """.trimIndent()
            )
        }
    }

    private suspend fun applyPlaygroundSettings(webView: WebView, config: PlaygroundSendConfig) {
        val sysJson = JSONObject.quote(config.systemInstruction)
        val modelJson = JSONObject.quote(config.modelLabel)
        val thinkingLabelJson = JSONObject.quote(config.thinkingLevel.label)
        val useStructured = config.structuredOutputEnabled && config.useNativeStructuredOutputUi
        val sanitizedSchema = config.structuredOutputSchemaJson.trim()
            .replace(Regex(",\\s*\"nullable\"\\s*:\\s*(true|false)", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\"nullable\"\\s*:\\s*(true|false)\\s*,?", RegexOption.IGNORE_CASE), "")
        val schemaJson = JSONObject.quote(sanitizedSchema)
        val wantTemp = config.temporaryChat

        // Step A: Ensure temporary toggle matches wantTemp, open Run settings if hidden on mobile
        val panelState = withContext(Dispatchers.Main) {
            val openScript = """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var openedDrawer = false;
                    var tempBtns = queryAllDeep(
                        document,
                        'button[aria-label*="Temporary" i], [role="switch"][aria-label*="Temporary" i], button[mattooltip*="Temporary" i], button[aria-label*="Private" i], button[aria-label*="Временн" i], button[aria-label*="Приват" i]'
                    );
                    if ($wantTemp && window.location && window.location.href && window.location.href.indexOf('temporary=true') === -1) {
                        for (var t = 0; t < tempBtns.length; t++) {
                            var tb = tempBtns[t];
                            var checked = tb.getAttribute('aria-pressed') === 'true' || tb.getAttribute('aria-checked') === 'true';
                            if (!checked) { try { tb.click(); } catch (e) {} break; }
                        }
                    } else if (!$wantTemp) {
                        for (var t2 = 0; t2 < tempBtns.length; t2++) {
                            var tb2 = tempBtns[t2];
                            var checked2 = tb2.getAttribute('aria-pressed') === 'true' || tb2.getAttribute('aria-checked') === 'true';
                            if (checked2) { try { tb2.click(); } catch (e) {} break; }
                        }
                    }
                    var switches = queryAllDeep(document, 'button[role="switch"], [role="switch"]');
                    var hasSettingsVisible = false;
                    for (var k = 0; k < switches.length; k++) {
                        var r = switches[k].getBoundingClientRect();
                        if (r.width > 8 && r.height > 8) { hasSettingsVisible = true; break; }
                    }
                    if (!hasSettingsVisible) {
                        var tuneBtns = queryAllDeep(document, 'button[aria-label*="Run settings" i], button[aria-label*="Settings" i], button[mattooltip*="Run settings" i], ms-toolbar button');
                        for (var i = 0; i < tuneBtns.length; i++) {
                            var b = tuneBtns[i];
                            var aria = (b.getAttribute('aria-label') || b.getAttribute('mattooltip') || '').toLowerCase();
                            var txt = (b.innerText || b.textContent || '').trim().toLowerCase();
                            if (aria.indexOf('run settings') !== -1 || txt === 'tune') {
                                try { b.click(); openedDrawer = true; } catch (e) {}
                                break;
                            }
                        }
                    }
                    return openedDrawer ? 'OPENED' : 'ALREADY';
                })();
            """.trimIndent()
            evaluateJsSuspend(webView, openScript)?.trim('"').orEmpty()
        }

        if (panelState == "OPENED") {
            delay(280L)
        }

        // Step B: Configure System Instructions, Thinking Level, and Structured Output toggle
        val settingsResult = withContext(Dispatchers.Main) {
            val applyScript = """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var sysText = $sysJson;
                    if (sysText && sysText.length > 0) {
                        var sysEls = queryAllDeep(document, 'textarea[aria-label*="system" i], textarea[placeholder*="system" i]');
                        for (var s = 0; s < sysEls.length; s++) {
                            var sel = sysEls[s];
                            if (sel.offsetWidth > 20) {
                                var setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set;
                                if (setter) setter.call(sel, sysText); else sel.value = sysText;
                                sel.dispatchEvent(new Event('input', { bubbles: true }));
                                sel.dispatchEvent(new Event('change', { bubbles: true }));
                                break;
                            }
                        }
                    }

                    // Select thinking level (Low / Medium / High / XHigh with fallback to High)
                    var targetThinking = $thinkingLabelJson.toLowerCase();
                    var thinkingBtns = queryAllDeep(document, 'mat-button-toggle button, [role="radio"], ms-thinking-level button, [class*="thinking" i] button');
                    function trySelectThinking(labelLower) {
                        for (var tb = 0; tb < thinkingBtns.length; tb++) {
                            var btn = thinkingBtns[tb];
                            var txt = (btn.innerText || btn.textContent || '').trim().toLowerCase();
                            var aria = (btn.getAttribute('aria-label') || '').toLowerCase();
                            if (txt === labelLower || aria.indexOf(labelLower) !== -1) {
                                var pressed = btn.getAttribute('aria-pressed') === 'true' || btn.getAttribute('aria-checked') === 'true';
                                if (!pressed) {
                                    try { btn.click(); } catch (e) {}
                                }
                                return true;
                            }
                        }
                        return false;
                    }
                    if (!trySelectThinking(targetThinking) && targetThinking === 'xhigh') {
                        trySelectThinking('high');
                    }

                    // Toggle Structured Output switch (and turn off conflicting tools when Structured Output UI switch is ON)
                    var needEditSchema = false;
                    var switches = queryAllDeep(document, 'button[role="switch"], [role="switch"]');
                    for (var k = 0; k < switches.length; k++) {
                        var sw = switches[k];
                        var containerTxt = (sw.parentElement && sw.parentElement.innerText) || '';
                        var label = (sw.getAttribute('aria-label') || containerTxt).toLowerCase();
                        var checked = sw.getAttribute('aria-checked') === 'true';
                        if (label.indexOf('structured output') !== -1) {
                            if (checked !== $useStructured) {
                                try { sw.click(); } catch (e) {}
                            }
                            if ($useStructured) {
                                needEditSchema = true;
                            }
                        } else if ($useStructured && checked &&
                            (label.indexOf('grounding') !== -1 || label.indexOf('google search') !== -1 ||
                             label.indexOf('code execution') !== -1 || label.indexOf('url context') !== -1 ||
                             label.indexOf('function calling') !== -1)) {
                            // AI Studio throws "An internal error has occurred" if Structured Output toggle is mixed with Tools
                            try { sw.click(); } catch (e) {}
                        }
                    }

                    // Select model option trigger if dropdown is visible and shows a different model
                    var wantModel = $modelJson.toLowerCase();
                    var modelTriggers = queryAllDeep(document, 'ms-model-selector button, button[aria-label*="model" i], [class*="model-selector" i] button');
                    var openedModelPicker = false;
                    for (var m = 0; m < modelTriggers.length; m++) {
                        var mt = modelTriggers[m];
                        var cur = (mt.innerText || mt.textContent || '').toLowerCase();
                        if (cur && cur.indexOf('hydrogen') === -1 && wantModel.indexOf('hydrogen') !== -1) {
                            try { mt.click(); openedModelPicker = true; } catch (e) {}
                            break;
                        }
                    }
                    return JSON.stringify({ needEditSchema: needEditSchema, openedModelPicker: openedModelPicker });
                })();
            """.trimIndent()
            evaluateJsSuspend(webView, applyScript).orEmpty()
        }

        // If model picker opened, click matching Hydrogen option
        if (settingsResult.contains("\"openedModelPicker\":true")) {
            delay(220L)
            withContext(Dispatchers.Main) {
                evaluateJsSuspend(
                    webView,
                    """
                    (function() {
                        $QUERY_ALL_DEEP_JS
                        var opts = queryAllDeep(document, 'mat-option, [role="option"], [role="menuitem"], .model-option');
                        for (var i = 0; i < opts.length; i++) {
                            var txt = (opts[i].innerText || opts[i].textContent || '').toLowerCase();
                            if (txt.indexOf('hydrogen') !== -1) {
                                try { opts[i].click(); } catch (e) {}
                                return 'MODEL_SELECTED';
                            }
                        }
                        return 'MODEL_NOT_FOUND';
                    })();
                    """.trimIndent()
                )
            }
            delay(180L)
        }

        // If Structured Output is enabled and a schema is specified, try opening Playground's schema "Edit" modal
        if (useStructured &&
            sanitizedSchema.isNotBlank() &&
            settingsResult.contains("\"needEditSchema\":true")
        ) {
            val clickedEdit = withContext(Dispatchers.Main) {
                evaluateJsSuspend(
                    webView,
                    """
                    (function() {
                        $QUERY_ALL_DEEP_JS
                        var btns = queryAllDeep(document, 'button, a');
                        for (var i = 0; i < btns.length; i++) {
                            var b = btns[i];
                            var txt = (b.innerText || b.textContent || '').trim().toLowerCase();
                            var near = (b.parentElement && b.parentElement.parentElement && b.parentElement.parentElement.innerText || '').toLowerCase();
                            if ((txt === 'edit' || txt === 'edit schema' || txt.indexOf('edit') !== -1) &&
                                near.indexOf('structured output') !== -1) {
                                try { b.click(); return 'EDIT_OPENED'; } catch (e) {}
                            }
                        }
                        return 'NO_EDIT';
                    })();
                    """.trimIndent()
                )?.trim('"').orEmpty()
            }
            if (clickedEdit == "EDIT_OPENED") {
                delay(280L)
                withContext(Dispatchers.Main) {
                    evaluateJsSuspend(
                        webView,
                        """
                        (function() {
                            $QUERY_ALL_DEEP_JS
                            var schemaStr = $schemaJson;
                            var dlg = document.querySelector('mat-dialog-container, [role="dialog"]');
                            if (!dlg) return 'NO_DIALOG';
                            var tas = queryAllDeep(dlg, 'textarea');
                            var updated = false;
                            for (var i = 0; i < tas.length; i++) {
                                var ta = tas[i];
                                var setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set;
                                if (setter) setter.call(ta, schemaStr); else ta.value = schemaStr;
                                ta.dispatchEvent(new Event('input', { bubbles: true }));
                                ta.dispatchEvent(new Event('change', { bubbles: true }));
                                updated = true;
                                break;
                            }
                            if (!updated) {
                                var cm = dlg.querySelector('[contenteditable="true"].cm-content, [contenteditable="true"]');
                                if (cm) {
                                    cm.focus();
                                    cm.innerText = schemaStr;
                                    cm.dispatchEvent(new InputEvent('input', { bubbles: true, data: schemaStr }));
                                    updated = true;
                                }
                            }
                            if (updated) {
                                var btns = queryAllDeep(dlg, 'button');
                                for (var j = 0; j < btns.length; j++) {
                                    var bt = (btns[j].innerText || btns[j].textContent || '').trim().toLowerCase();
                                    if (bt === 'save' || bt === 'done' || bt === 'apply') {
                                        try { btns[j].click(); return 'SAVED'; } catch (e) {}
                                    }
                                }
                            }
                            var closeBtns = queryAllDeep(dlg, 'button[aria-label*="Close" i], button');
                            for (var c = 0; c < closeBtns.length; c++) {
                                var ct = (closeBtns[c].innerText || closeBtns[c].textContent || '').trim().toLowerCase();
                                if (ct === 'cancel' || ct === 'close') { try { closeBtns[c].click(); } catch (e) {} break; }
                            }
                            return 'CLOSED';
                        })();
                        """.trimIndent()
                    )
                }
                delay(180L)
            }
        }

        // Close Run settings drawer if we opened it so chat composer stays accessible
        if (panelState == "OPENED") {
            withContext(Dispatchers.Main) {
                evaluateJsSuspend(
                    webView,
                    """
                    (function() {
                        $QUERY_ALL_DEEP_JS
                        var closeBtns = queryAllDeep(document, 'ms-right-side-panel button[aria-label*="Close" i], button[aria-label*="Close settings" i], button[aria-label*="Run settings" i]');
                        for (var i = 0; i < closeBtns.length; i++) {
                            var r = closeBtns[i].getBoundingClientRect();
                            if (r.width > 8 && r.height > 8) {
                                try { closeBtns[i].click(); } catch (e) {}
                                break;
                            }
                        }
                        return 'DONE';
                    })();
                    """.trimIndent()
                )
            }
            delay(180L)
        }
    }

    suspend fun sendPrompt(webView: WebView, config: PlaygroundSendConfig): PlaygroundSendResult {
        val beforeReadiness = inspectReadiness(webView)
        if (beforeReadiness.status == PlaygroundStatus.LOGIN_REQUIRED) {
            return PlaygroundSendResult(
                sent = false,
                status = "LOGIN_REQUIRED",
                message = "Требуется вход в аккаунт Google в AI Studio (Web)."
            )
        }
        if (beforeReadiness.status != PlaygroundStatus.READY) {
            return PlaygroundSendResult(
                sent = false,
                status = beforeReadiness.status.name,
                message = "AI Studio Playground ещё загружается."
            )
        }

        // 1. Apply system instruction, model, thinking level & Structured Output safely
        applyPlaygroundSettings(webView, config)

        // 2. Attach images/videos/audio/files into Playground if provided and wait for upload completion
        if (config.attachments.isNotEmpty()) {
            val attachmentPayload = buildAttachmentsJsonArray(config.attachments)
            if (attachmentPayload.length() > 0) {
                val attachStatus = withContext(Dispatchers.Main) {
                    val quotedArr = JSONObject.quote(attachmentPayload.toString())
                    val attachJs = """
                        (function() {
                            try {
                                $QUERY_ALL_DEEP_JS
                                var items = JSON.parse($quotedArr);
                                if (!items || !items.length) return 'EMPTY';
                                var dt = new DataTransfer();
                                for (var i = 0; i < items.length; i++) {
                                    var it = items[i];
                                    var bin = atob(it.base64);
                                    var bytes = new Uint8Array(bin.length);
                                    for (var b = 0; b < bin.length; b++) bytes[b] = bin.charCodeAt(b);
                                    var file = new File([bytes], it.name || ('file_' + i), { type: it.mime || 'image/jpeg' });
                                    dt.items.add(file);
                                }
                                var fileInputs = queryAllDeep(document, 'input[type="file"]');
                                for (var f = 0; f < fileInputs.length; f++) {
                                    try {
                                        fileInputs[f].files = dt.files;
                                        fileInputs[f].dispatchEvent(new Event('change', { bubbles: true }));
                                        fileInputs[f].dispatchEvent(new Event('input', { bubbles: true }));
                                        return 'INPUT_ATTACHED';
                                    } catch (e) {}
                                }
                                var inputs = queryAllDeep(document, '$PROMPT_INPUT_SELECTOR_LIST');
                                for (var j = 0; j < inputs.length; j++) {
                                    var inp = inputs[j];
                                    if (inp.closest && inp.closest('ms-system-instructions, [aria-label*="System instructions" i]')) continue;
                                    var rect = inp.getBoundingClientRect();
                                    if (rect.width > 40 && rect.height > 16) {
                                        inp.focus();
                                        var pasteEvt = new ClipboardEvent('paste', {
                                            bubbles: true,
                                            cancelable: true,
                                            clipboardData: dt
                                        });
                                        inp.dispatchEvent(pasteEvt);
                                        return 'PASTED';
                                    }
                                }
                                return 'NO_TARGET';
                            } catch (e) {
                                return 'ERR:' + e.message;
                            }
                        })();
                    """.trimIndent()
                    evaluateJsSuspend(webView, attachJs)?.trim('"').orEmpty()
                }
                if (attachStatus == "INPUT_ATTACHED" || attachStatus == "PASTED") {
                    for (waitIdx in 0 until 14) {
                        delay(260L)
                        val uploadState = withContext(Dispatchers.Main) {
                            evaluateJsSuspend(
                                webView,
                                """
                                (function() {
                                    $QUERY_ALL_DEEP_JS
                                    var wrappers = queryAllDeep(document, 'ms-prompt-input-wrapper, ms-prompt-chunk, form, footer');
                                    var scopeRoot = wrappers.length > 0 ? wrappers[0] : document;
                                    var spinners = queryAllDeep(scopeRoot, 'mat-spinner, mat-progress-spinner, [role="progressbar"]');
                                    var chips = queryAllDeep(scopeRoot, 'img, ms-media-thumbnail, [class*="attachment" i], [class*="chip" i], button[aria-label*="Remove" i]');
                                    if (spinners.length > 0) return 'UPLOADING';
                                    if (chips.length > 0) return 'ATTACHED';
                                    return 'WAITING';
                                })();
                                """.trimIndent()
                            )?.trim('"').orEmpty()
                        }
                        if (uploadState == "ATTACHED" && waitIdx >= 1) {
                            delay(180L)
                            break
                        }
                    }
                } else {
                    delay(480L)
                }
            }
        }

        // 3. Build effective prompt (append schema contract if structuredOutputEnabled & schema provided)
        val effectivePrompt = if (config.structuredOutputEnabled && config.structuredOutputSchemaJson.isNotBlank()) {
            buildString {
                append(config.promptText.trim())
                append("\n\nВерни ответ СТРОГО в формате валидного JSON по этой JSON-схеме без markdown-обёрток:\n")
                append(config.structuredOutputSchemaJson.trim())
            }
        } else {
            config.promptText
        }

        val quotedPrompt = JSONObject.quote(effectivePrompt)

        // 4. Fill prompt into Playground input & capture current turn count
        val fillRaw = withContext(Dispatchers.Main) {
            evaluateJsSuspend(webView, buildFillPromptScript(quotedPrompt))
        }
        val fillResult = parseSendResultJson(fillRaw, fallbackBeforeTurns = beforeReadiness.turnCount)
        if (fillResult.status == "INPUT_NOT_FOUND") {
            return PlaygroundSendResult(
                sent = false,
                status = "INPUT_NOT_FOUND",
                beforeTurnCount = fillResult.beforeTurnCount,
                message = "Не найдено поле ввода в AI Studio Playground."
            )
        }
        val beforeTurns = fillResult.beforeTurnCount

        // 5. Wait for Angular to enable the Run button (especially after attaching files/text) and click it
        var clickedRun = false
        for (attempt in 0 until 20) {
            delay(120L)
            val clickStatusRaw = withContext(Dispatchers.Main) {
                evaluateJsSuspend(webView, buildTryClickRunScript(beforeTurns, quotedPrompt))
            }
            val clickStatus = clickStatusRaw?.trim('"').orEmpty()
            if (clickStatus == "CLICKED" || clickStatus == "ALREADY_STARTED") {
                clickedRun = true
                break
            }
        }

        // 6. Verify submission started; if needed try one more Run click / Ctrl+Enter
        delay(280L)
        val verifyStatusRaw = withContext(Dispatchers.Main) {
            evaluateJsSuspend(webView, buildVerifyOrFallbackSendScript(beforeTurns))
        }
        val verifyStatus = verifyStatusRaw?.trim('"').orEmpty()

        return when {
            verifyStatus == "STARTED" || clickedRun -> PlaygroundSendResult(
                sent = true,
                status = if (verifyStatus == "STARTED") "SENT" else "SENT_CLICKED",
                beforeTurnCount = beforeTurns
            )
            verifyStatus == "FALLBACK_SENT" -> PlaygroundSendResult(
                sent = true,
                status = "SENT_KEY",
                beforeTurnCount = beforeTurns
            )
            else -> PlaygroundSendResult(
                sent = false,
                status = "RUN_BUTTON_DISABLED",
                beforeTurnCount = beforeTurns,
                message = "Кнопка Run в AI Studio Playground осталась неактивной — проверьте вкладку AI Studio."
            )
        }
    }

    suspend fun pollTurn(webView: WebView, beforeTurnCount: Int): PlaygroundPollSnapshot =
        withContext(Dispatchers.Main) {
            val raw = evaluateJsSuspend(webView, buildPollScript(beforeTurnCount))
            parsePollSnapshotJson(raw)
        }

    private suspend fun buildAttachmentsJsonArray(attachments: List<ChatAttachment>): JSONArray =
        withContext(Dispatchers.IO) {
            val arr = JSONArray()
            attachments.forEach { att ->
                val b64 = if (att.base64Data.isNotBlank()) {
                    att.base64Data
                } else {
                    att.localPath?.let { path ->
                        runCatching {
                            val bytes = File(path).readBytes()
                            Base64.encodeToString(bytes, Base64.NO_WRAP)
                        }.getOrNull()
                    }.orEmpty()
                }
                if (b64.isNotBlank()) {
                    arr.put(
                        JSONObject()
                            .put("name", att.fileName)
                            .put("mime", att.mimeType)
                            .put("base64", b64)
                    )
                }
            }
            arr
        }

    private suspend fun evaluateJsSuspend(webView: WebView, script: String): String? =
        suspendCancellableCoroutine { cont ->
            webView.evaluateJavascript(script) { value ->
                if (cont.isActive) cont.resume(value)
            }
        }

    internal fun parseReadinessJson(raw: String?): PlaygroundReadiness {
        if (raw.isNullOrBlank() || raw == "null") {
            return PlaygroundReadiness(status = PlaygroundStatus.LOADING)
        }
        return runCatching {
            val unquoted = JSONTokener(raw).nextValue() as? String ?: raw
            val obj = JSONObject(unquoted)
            val statusStr = obj.optString("status", "LOADING")
            val status = PlaygroundStatus.entries.firstOrNull { it.name == statusStr }
                ?: PlaygroundStatus.LOADING
            PlaygroundReadiness(
                status = status,
                url = obj.optString("url"),
                turnCount = obj.optInt("turnCount", 0)
            )
        }.getOrDefault(PlaygroundReadiness(status = PlaygroundStatus.LOADING))
    }

    internal fun parseSendResultJson(raw: String?, fallbackBeforeTurns: Int = 0): PlaygroundSendResult {
        if (raw.isNullOrBlank() || raw == "null") {
            return PlaygroundSendResult(sent = false, status = "JS_EMPTY", beforeTurnCount = fallbackBeforeTurns)
        }
        return runCatching {
            val unquoted = JSONTokener(raw).nextValue() as? String ?: raw
            val obj = JSONObject(unquoted)
            PlaygroundSendResult(
                sent = obj.optBoolean("sent", false),
                status = obj.optString("status", "UNKNOWN"),
                beforeTurnCount = obj.optInt("beforeTurnCount", fallbackBeforeTurns),
                message = obj.optString("message").takeIf { it.isNotBlank() }
            )
        }.getOrDefault(PlaygroundSendResult(sent = false, status = "PARSE_ERROR", beforeTurnCount = fallbackBeforeTurns))
    }

    internal fun parsePollSnapshotJson(raw: String?): PlaygroundPollSnapshot {
        if (raw.isNullOrBlank() || raw == "null") {
            return PlaygroundPollSnapshot()
        }
        return runCatching {
            val unquoted = JSONTokener(raw).nextValue() as? String ?: raw
            val obj = JSONObject(unquoted)
            val sourcesArr = obj.optJSONArray("sources")
            val sources = mutableListOf<GroundingSource>()
            val seenUrls = mutableSetOf<String>()
            if (sourcesArr != null) {
                for (i in 0 until sourcesArr.length()) {
                    val s = sourcesArr.optJSONObject(i) ?: continue
                    val url = s.optString("url").trim()
                    if (url.startsWith("http") && seenUrls.add(url)) {
                        sources += GroundingSource(
                            title = s.optString("title").trim().ifBlank { url },
                            url = url
                        )
                    }
                }
            }
            PlaygroundPollSnapshot(
                status = obj.optString("status", "WAITING"),
                thoughtText = obj.optString("thoughtText"),
                answerText = obj.optString("answerText"),
                isGenerating = obj.optBoolean("isGenerating", true),
                errorText = obj.optString("errorText").takeIf { it.isNotBlank() },
                turnCount = obj.optInt("turnCount", 0),
                chatUrl = obj.optString("chatUrl"),
                sources = sources
            )
        }.getOrDefault(PlaygroundPollSnapshot())
    }

    private fun buildFillPromptScript(quotedPrompt: String): String = """
        (function() {
            $QUERY_ALL_DEEP_JS
            $FIND_PROMPT_INPUT_JS
            $SET_INPUT_VALUE_JS
            var turnsBefore = queryAllDeep(document, 'ms-chat-turn').length;
            var target = findPromptInput();
            if (!target) {
                return JSON.stringify({ sent: false, status: 'INPUT_NOT_FOUND', beforeTurnCount: turnsBefore });
            }
            setPromptInputValue(target, $quotedPrompt);
            return JSON.stringify({ sent: true, status: 'FILLED', beforeTurnCount: turnsBefore });
        })();
    """.trimIndent()

    private fun buildTryClickRunScript(beforeTurnCount: Int, quotedPrompt: String): String = """
        (function() {
            $QUERY_ALL_DEEP_JS
            $FIND_PROMPT_INPUT_JS
            $SET_INPUT_VALUE_JS
            $FIND_RUN_BUTTON_JS
            var turnsNow = queryAllDeep(document, 'ms-chat-turn').length;
            if (turnsNow > $beforeTurnCount) {
                return 'ALREADY_STARTED';
            }
            var runBtn = findRunButton();
            if (runBtn) {
                if (isRunButtonEnabled(runBtn)) {
                    try { runBtn.scrollIntoView({ block: 'nearest' }); } catch (e) {}
                    try { runBtn.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true })); } catch (e) {}
                    try { runBtn.dispatchEvent(new MouseEvent('mousedown', { bubbles: true })); } catch (e) {}
                    try { runBtn.dispatchEvent(new PointerEvent('pointerup', { bubbles: true })); } catch (e) {}
                    try { runBtn.dispatchEvent(new MouseEvent('mouseup', { bubbles: true })); } catch (e) {}
                    runBtn.click();
                    return 'CLICKED';
                }
                var target = findPromptInput();
                if (target) {
                    var currentVal = (target.value !== undefined) ? String(target.value) : (target.innerText || '');
                    if (!currentVal || currentVal.trim().length === 0) {
                        setPromptInputValue(target, $quotedPrompt);
                    } else {
                        target.dispatchEvent(new Event('input', { bubbles: true }));
                    }
                }
            }
            return 'WAITING_RUN_ENABLE';
        })();
    """.trimIndent()

    private fun buildVerifyOrFallbackSendScript(beforeTurnCount: Int): String = """
        (function() {
            $QUERY_ALL_DEEP_JS
            $FIND_PROMPT_INPUT_JS
            $FIND_RUN_BUTTON_JS
            var turnsNow = queryAllDeep(document, 'ms-chat-turn').length;
            if (turnsNow > $beforeTurnCount || isStopButtonVisible()) {
                return 'STARTED';
            }
            var runBtn = findRunButton();
            if (runBtn && isRunButtonEnabled(runBtn)) {
                runBtn.click();
                return 'STARTED';
            }
            var target = findPromptInput();
            if (target) {
                var val = (target.value !== undefined) ? String(target.value) : (target.innerText || '');
                if (!val || val.trim().length === 0) {
                    return 'STARTED';
                }
                target.focus();
                target.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', ctrlKey: true, keyCode: 13, which: 13, bubbles: true }));
                target.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', metaKey: true, keyCode: 13, which: 13, bubbles: true }));
                return 'FALLBACK_SENT';
            }
            return 'NOT_STARTED';
        })();
    """.trimIndent()

    private fun buildPollScript(beforeTurnCount: Int): String = """
        (function() {
            var currentUrl = (window.location && window.location.href) ? String(window.location.href) : '';
            var host = (window.location && window.location.hostname) ? window.location.hostname.toLowerCase() : '';
            if (host.indexOf('accounts.google.com') !== -1) {
                return JSON.stringify({ status: 'LOGIN_REQUIRED', isGenerating: false, chatUrl: currentUrl });
            }

            $QUERY_ALL_DEEP_JS

            function isStopBtnActive() {
                var runBtns = queryAllDeep(document, 'ms-run-button button, button[aria-label*="Stop" i], button[aria-label*="Остановить" i], button.stop-button');
                for (var r = 0; r < runBtns.length; r++) {
                    var rb = runBtns[r];
                    var aria = (rb.getAttribute('aria-label') || '').toLowerCase();
                    var txt = (rb.innerText || rb.textContent || '').toLowerCase();
                    var cls = (rb.className || '').toString().toLowerCase();
                    if (aria.indexOf('stop') !== -1 || aria.indexOf('останов') !== -1 || aria.indexOf('прерват') !== -1 ||
                        txt.indexOf('stop') !== -1 || txt.indexOf('stop_circle') !== -1 || txt.indexOf('останов') !== -1 ||
                        cls.indexOf('stop') !== -1) {
                        return true;
                    }
                    if (rb.closest && rb.closest('ms-run-button') && rb.querySelector && rb.querySelector('svg rect')) {
                        return true;
                    }
                }
                return false;
            }

            function isBlockTag(tag) {
                return tag === 'P' || tag === 'DIV' || tag === 'SECTION' || tag === 'ARTICLE' ||
                    tag === 'LI' || tag === 'H1' || tag === 'H2' || tag === 'H3' ||
                    tag === 'H4' || tag === 'H5' || tag === 'H6' || tag === 'BLOCKQUOTE' ||
                    tag === 'TR' || tag === 'PRE';
            }

            function extractReadableText(root, isExcludedFn) {
                if (!root) return '';
                var parts = [];
                function walk(node) {
                    if (!node) return;
                    if (node.nodeType === 3) {
                        var t = (node.nodeValue || '').replace(/[\t\r\n]+/g, ' ');
                        if (t) parts.push(t);
                        return;
                    }
                    if (node.nodeType !== 1) return;
                    if (isExcludedFn && isExcludedFn(node)) return;

                    var tag = (node.tagName || '').toUpperCase();
                    if (tag === 'BR') {
                        parts.push('\n');
                        return;
                    }
                    if (tag === 'PRE') {
                        var preText = (node.textContent || '').trim();
                        if (preText) {
                            parts.push('\n\n```\n' + preText + '\n```\n\n');
                        }
                        return;
                    }
                    var block = isBlockTag(tag);
                    if (block) parts.push('\n');
                    var children = node.childNodes;
                    for (var i = 0; i < children.length; i++) {
                        walk(children[i]);
                    }
                    if (node.shadowRoot) {
                        var sKids = node.shadowRoot.childNodes;
                        for (var j = 0; j < sKids.length; j++) {
                            walk(sKids[j]);
                        }
                    }
                    if (block) parts.push('\n');
                }
                walk(root);
                return parts.join('')
                    .replace(/[ \u00A0]{2,}/g, ' ')
                    .replace(/ *\n */g, '\n')
                    .replace(/\n{3,}/g, '\n\n')
                    .trim();
            }

            function cleanControlText(el) {
                if (!el) return '';
                var parts = [];
                function walkCtrl(n) {
                    if (!n) return;
                    if (n.nodeType === 3) {
                        parts.push(n.nodeValue || '');
                        return;
                    }
                    if (n.nodeType !== 1) return;
                    var tag = (n.tagName || '').toUpperCase();
                    if (tag === 'MAT-ICON' || tag === 'SVG' || tag === 'SCRIPT' || tag === 'STYLE') return;
                    var cls = (n.className || '').toString().toLowerCase();
                    if (cls.indexOf('material-icons') !== -1 || cls.indexOf('material-symbols') !== -1) return;
                    var ch = n.childNodes;
                    for (var i = 0; i < ch.length; i++) walkCtrl(ch[i]);
                    if (n.shadowRoot) {
                        var sc = n.shadowRoot.childNodes;
                        for (var j = 0; j < sc.length; j++) walkCtrl(sc[j]);
                    }
                }
                walkCtrl(el);
                return parts.join(' ').replace(/\s+/g, ' ').trim().toLowerCase();
            }

            function isThoughtHeaderButton(el) {
                if (!el) return false;
                var txt = cleanControlText(el);
                if (!txt || txt.length > 90) return false;
                return /\b(thoughts?|thinking(\s+process)?|размышления)\b/i.test(txt) ||
                    txt.indexOf('expand to view model thoughts') !== -1;
            }

            function hasThoughtBodyText(container) {
                if (!container) return false;
                var bodies = queryAllDeep(container, '.mat-expansion-panel-body, .mat-expansion-panel-content, .thought-body, ms-cmark-node, .markdown-body, .prose');
                for (var i = 0; i < bodies.length; i++) {
                    var txt = (bodies[i].innerText || bodies[i].textContent || '').trim();
                    if (txt.length > 0) return true;
                }
                return false;
            }

            function markAndClickThoughtToggle(el) {
                var container = el.closest ? el.closest('ms-thought-chunk, ms-thinking-chunk, mat-expansion-panel, .thought-container, .thinking-panel') : null;
                if (container) {
                    if (container.getAttribute('data-studio-thought-clicked') === '1') return false;
                    if (hasThoughtBodyText(container)) return false;
                    container.setAttribute('data-studio-thought-clicked', '1');
                }
                if (el.getAttribute('data-studio-thought-clicked') === '1') return false;
                el.setAttribute('data-studio-thought-clicked', '1');
                try { el.click(); return true; } catch (e) { return false; }
            }

            function expandThoughtToggles(turnRoot) {
                // 0. Native HTML <details> if used
                var detailsEls = queryAllDeep(turnRoot, 'details');
                for (var d = 0; d < detailsEls.length; d++) {
                    if (!detailsEls[d].open && (isThoughtHeaderButton(detailsEls[d].querySelector('summary')) ||
                        !!detailsEls[d].closest('ms-thought-chunk, ms-thinking-chunk, .thought-container'))) {
                        detailsEls[d].open = true;
                    }
                }

                // 1. Standard Material expansion panel headers
                var matHeaders = queryAllDeep(turnRoot, 'mat-expansion-panel-header');
                for (var i = 0; i < matHeaders.length; i++) {
                    var hdr = matHeaders[i];
                    var panel = hdr.closest ? hdr.closest('mat-expansion-panel') : null;
                    var inThought = !!(hdr.closest && hdr.closest('ms-thought-chunk, ms-thinking-chunk, .thought-container, .thinking-panel')) || isThoughtHeaderButton(hdr);
                    if (!inThought) continue;
                    var expanded = hdr.getAttribute('aria-expanded') === 'true' ||
                        (panel && panel.classList && panel.classList.contains('mat-expanded'));
                    if (!expanded) {
                        markAndClickThoughtToggle(hdr);
                    }
                }

                // 2. Custom Angular buttons/toggles inside ms-thought-chunk or anywhere in turn labeled "Thought"
                var toggles = queryAllDeep(turnRoot, 'button, [role="button"], summary');
                for (var j = 0; j < toggles.length; j++) {
                    var tg = toggles[j];
                    var inChunk = !!(tg.closest && tg.closest('ms-thought-chunk, ms-thinking-chunk, .thought-container, .thinking-panel'));
                    if (!inChunk && !isThoughtHeaderButton(tg)) continue;
                    var ariaExp = tg.getAttribute('aria-expanded');
                    if (ariaExp !== 'true') {
                        markAndClickThoughtToggle(tg);
                    }
                }

                // 3. Fallback clickable headers inside ms-thought-chunk
                var chunkClickable = queryAllDeep(turnRoot, 'ms-thought-chunk .thought-header, ms-thought-chunk header, ms-thought-chunk [class*="header" i]');
                for (var k = 0; k < chunkClickable.length; k++) {
                    markAndClickThoughtToggle(chunkClickable[k]);
                }
            }

            var isGenerating = isStopBtnActive();
            var turns = queryAllDeep(document, 'ms-chat-turn');
            var targetTurn = null;
            for (var t = turns.length - 1; t >= $beforeTurnCount; t--) {
                var turn = turns[t];
                var roleAttr = (turn.getAttribute('data-turn-role') || '').toLowerCase();
                if (roleAttr.indexOf('user') !== -1) continue;
                var hasModelSignal = roleAttr.indexOf('model') !== -1 ||
                    queryAllDeep(turn, '.model-prompt-container, ms-thought-chunk, ms-thinking-chunk, .markdown-body, .prose, ms-cmark-node').length > 0;
                if (!hasModelSignal) {
                    var headTxt = (turn.innerText || turn.textContent || '').trim();
                    if (/^Model(?:\s*[•·]\s*\d{1,2}:\d{2}|$)/im.test(headTxt) &&
                        queryAllDeep(turn, '.user-prompt-container').length === 0) {
                        hasModelSignal = true;
                    }
                }
                if (hasModelSignal) {
                    targetTurn = turn;
                    break;
                }
            }
            if (!targetTurn && turns.length > $beforeTurnCount + 1) {
                targetTurn = turns[turns.length - 1];
            }

            if (!targetTurn) {
                return JSON.stringify({
                    status: 'WAITING',
                    thoughtText: '',
                    answerText: '',
                    isGenerating: isGenerating,
                    turnCount: turns.length,
                    chatUrl: currentUrl
                });
            }

            if (queryAllDeep(targetTurn, 'mat-spinner, mat-progress-spinner, [role="progressbar"]').length > 0) {
                isGenerating = true;
            }

            // Expand collapsed Thought toggle if needed
            expandThoughtToggles(targetTurn);

            // Extract model thoughts cleanly without UI chrome/header labels
            function isThoughtChrome(node) {
                if (!node || node.nodeType !== 1) return false;
                var tag = (node.tagName || '').toUpperCase();
                if (tag === 'BUTTON' || tag === 'MAT-ICON' || tag === 'SVG' || tag === 'SCRIPT' || tag === 'STYLE' ||
                    tag === 'MAT-EXPANSION-PANEL-HEADER' || tag === 'SUMMARY') return true;
                var role = (node.getAttribute('role') || '').toLowerCase();
                if (role === 'button') return true;
                var cls = (node.className || '').toString().toLowerCase();
                if (cls.indexOf('thought-header') !== -1 || cls.indexOf('panel-header') !== -1 ||
                    cls.indexOf('material-icons') !== -1 || cls.indexOf('material-symbols') !== -1) return true;
                return false;
            }

            var thoughtParts = [];
            var thoughtContainers = queryAllDeep(
                targetTurn,
                'ms-thought-chunk, ms-thinking-chunk, .thought-container, .thinking-panel, [class*="thought-chunk" i], [class*="thought-container" i]'
            );
            if (thoughtContainers.length === 0) {
                var panels = queryAllDeep(targetTurn, 'mat-expansion-panel');
                for (var p = 0; p < panels.length; p++) {
                    var hdrEl = panels[p].querySelector('mat-expansion-panel-header');
                    if (isThoughtHeaderButton(hdrEl)) {
                        thoughtContainers.push(panels[p]);
                    }
                }
            }
            for (var c = 0; c < thoughtContainers.length; c++) {
                var tc = thoughtContainers[c];
                // Skip nested containers already inside an outer ms-thought-chunk
                if (tc.parentElement && tc.parentElement.closest && tc.parentElement.closest('ms-thought-chunk, .thought-container, .thinking-panel')) {
                    continue;
                }
                var bodyNodes = queryAllDeep(tc, '.mat-expansion-panel-body, .mat-expansion-panel-content, .thought-body, ms-cmark-node, .markdown-body, .prose');
                var tcText = '';
                if (bodyNodes.length > 0) {
                    var sub = [];
                    for (var b = 0; b < bodyNodes.length; b++) {
                        var bn = bodyNodes[b];
                        if (bn.parentElement && bn.parentElement.closest &&
                            bn.parentElement.closest('.mat-expansion-panel-body, .mat-expansion-panel-content, .thought-body, ms-cmark-node, .markdown-body, .prose')) {
                            continue;
                        }
                        var txtB = extractReadableText(bn, isThoughtChrome);
                        if (txtB) sub.push(txtB);
                    }
                    tcText = sub.join('\n\n').trim();
                } else {
                    tcText = extractReadableText(tc, isThoughtChrome);
                }
                tcText = tcText
                    .replace(/^(Thoughts?|Thinking(\s+Process)?|Expand to view model thoughts|Размышления)\s*\n*/i, '')
                    .trim();
                if (tcText) thoughtParts.push(tcText);
            }
            var thoughtText = thoughtParts.join('\n\n').trim();

            // Extract main answer from live DOM preserving paragraph breaks and excluding thoughts, citations & search suggestion chips
            function isAnswerExcluded(node) {
                if (!node || node.nodeType !== 1) return false;
                var tag = (node.tagName || '').toUpperCase();
                if (tag === 'MS-THOUGHT-CHUNK' || tag === 'MS-GROUNDING-SOURCES' || tag === 'MS-SEARCH-ENTRY-POINT' ||
                    tag === 'BUTTON' || tag === 'MAT-ICON' || tag === 'SVG' || tag === 'SCRIPT' || tag === 'STYLE' || tag === 'SUP') {
                    return true;
                }
                if (tag === 'A') {
                    var href = (node.getAttribute('href') || '').toLowerCase();
                    if (href.indexOf('google.com/search') !== -1 || href.indexOf('/search?') !== -1) return true;
                    if (node.closest && node.closest('ms-grounding-sources, ms-search-entry-point, [class*="search-entry" i], [class*="grounding" i]')) {
                        return true;
                    }
                }
                if (tag === 'MAT-EXPANSION-PANEL') {
                    var hdr = node.querySelector('mat-expansion-panel-header');
                    if (isThoughtHeaderButton(hdr)) return true;
                }
                var role = (node.getAttribute('role') || '').toLowerCase();
                if (role === 'button') return true;

                var cls = (node.className || '').toString().toLowerCase();
                if (cls.indexOf('thought') !== -1 || cls.indexOf('thinking') !== -1 ||
                    cls.indexOf('grounding') !== -1 || cls.indexOf('search-entry') !== -1 ||
                    cls.indexOf('search-suggestion') !== -1 || cls.indexOf('search-chip') !== -1 ||
                    cls.indexOf('source-chip') !== -1 || cls.indexOf('citation') !== -1 ||
                    cls.indexOf('turn-actions') !== -1 || cls.indexOf('actions-container') !== -1 ||
                    cls.indexOf('turn-footer') !== -1 || cls.indexOf('turn-header') !== -1 ||
                    cls.indexOf('author') !== -1 || cls.indexOf('timestamp') !== -1) {
                    return true;
                }
                return false;
            }

            var contentNodes = queryAllDeep(targetTurn, '.model-prompt-container, ms-text-chunk, ms-cmark-node, .markdown-body, .prose, .turn-content');
            var answerParts = [];
            for (var k = 0; k < contentNodes.length; k++) {
                var cn = contentNodes[k];
                if (cn.closest && cn.closest('ms-thought-chunk, .thought-container, .thinking-panel')) continue;
                if (cn.parentElement && cn.parentElement.closest &&
                    cn.parentElement.closest('.model-prompt-container, ms-text-chunk, ms-cmark-node, .markdown-body, .prose, .turn-content')) {
                    continue;
                }
                var partTxt = extractReadableText(cn, isAnswerExcluded);
                if (partTxt) answerParts.push(partTxt);
            }
            var answerText = (answerParts.length > 0 ? answerParts.join('\n\n') : extractReadableText(targetTurn, isAnswerExcluded))
                .replace(/^\s*Model(?:\s*[•·]\s*\d{1,2}:\d{2}(?:\s*[AP]M)?)?\s*\n*/i, '')
                .replace(/^\s*[•·]\s*\d{1,2}:\d{2}(?:\s*[AP]M)?\s*\n*/i, '')
                .trim();

            // Extract error banner cleanly without material-icon ligature text ("error ")
            var errNodes = queryAllDeep(targetTurn, '.error-container, [class*="error-message" i], [class*="error-banner" i]');
            var errEl = errNodes.length > 0 ? errNodes[0] : document.querySelector('mat-snack-bar-container .mdc-snackbar__label');
            var rawErr = errEl ? extractReadableText(errEl, isAnswerExcluded) : '';
            var errorText = rawErr.replace(/^(?:error|warning|info|close)\s+/i, '').trim();

            // Grounding sources (deduplicated)
            var sources = [];
            var seenHref = {};
            var srcLinks = queryAllDeep(targetTurn, 'ms-grounding-sources a[href^="http"], .grounding-sources a[href^="http"], a[class*="source" i][href^="http"]');
            for (var s = 0; s < srcLinks.length; s++) {
                var a = srcLinks[s];
                var href = a.href || '';
                if (!href || seenHref[href]) continue;
                if (href.toLowerCase().indexOf('google.com/search') !== -1) continue;
                seenHref[href] = true;
                sources.push({
                    title: (a.innerText || a.textContent || href).trim(),
                    url: href
                });
            }

            return JSON.stringify({
                status: errorText && !answerText ? 'ERROR' : (isGenerating ? 'STREAMING' : 'DONE'),
                thoughtText: thoughtText,
                answerText: answerText,
                isGenerating: isGenerating,
                errorText: errorText,
                turnCount: turns.length,
                chatUrl: currentUrl,
                sources: sources
            });
        })();
    """.trimIndent()

    private const val PROMPT_INPUT_SELECTOR_LIST =
        "textarea[aria-label*=\"Type something\" i], textarea[aria-label*=\"prompt\" i], textarea[placeholder*=\"prompt\" i], ms-prompt-input-wrapper textarea, ms-autosize-textarea textarea, textarea[placeholder], [contenteditable=\"true\"][role=\"textbox\"]"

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
    """

    private const val FIND_PROMPT_INPUT_JS = """
        function findPromptInput() {
            var selectors = [
                'textarea[aria-label*="Type something" i]',
                'textarea[aria-label*="prompt" i]',
                'textarea[placeholder*="prompt" i]',
                'ms-prompt-input-wrapper textarea',
                'ms-autosize-textarea textarea',
                'textarea[placeholder]',
                '[contenteditable="true"][role="textbox"]'
            ];
            for (var i = 0; i < selectors.length; i++) {
                var list = queryAllDeep(document, selectors[i]);
                for (var j = 0; j < list.length; j++) {
                    var el = list[j];
                    if (el.closest && el.closest('ms-system-instructions, [aria-label*="System instructions" i]')) continue;
                    var rect = el.getBoundingClientRect();
                    if (rect.width > 40 && rect.height > 16 && !el.disabled) {
                        return el;
                    }
                }
            }
            return null;
        }
    """

    private const val SET_INPUT_VALUE_JS = """
        function setPromptInputValue(target, value) {
            target.focus();
            if (target.tagName === 'TEXTAREA' || target.tagName === 'INPUT') {
                var proto = target.tagName === 'TEXTAREA'
                    ? window.HTMLTextAreaElement.prototype
                    : window.HTMLInputElement.prototype;
                var desc = Object.getOwnPropertyDescriptor(proto, 'value');
                if (desc && desc.set) desc.set.call(target, value); else target.value = value;
                try {
                    target.dispatchEvent(new InputEvent('input', { bubbles: true, cancelable: true, inputType: 'insertText', data: value }));
                } catch (e) {
                    target.dispatchEvent(new Event('input', { bubbles: true }));
                }
                target.dispatchEvent(new Event('change', { bubbles: true }));
                target.dispatchEvent(new KeyboardEvent('keyup', { bubbles: true, key: 'a' }));
            } else {
                target.innerText = value;
                target.dispatchEvent(new InputEvent('input', { bubbles: true, data: value }));
            }
        }
    """

    private const val FIND_RUN_BUTTON_JS = """
        function isStopButtonVisible() {
            var btns = queryAllDeep(document, 'ms-run-button button, button[aria-label*="Stop" i], button[aria-label*="Остановить" i], button.stop-button');
            for (var i = 0; i < btns.length; i++) {
                var b = btns[i];
                var aria = (b.getAttribute('aria-label') || '').toLowerCase();
                var txt = (b.innerText || b.textContent || '').toLowerCase();
                var cls = (b.className || '').toString().toLowerCase();
                if (aria.indexOf('stop') !== -1 || aria.indexOf('останов') !== -1 ||
                    txt.indexOf('stop') !== -1 || txt.indexOf('останов') !== -1 ||
                    cls.indexOf('stop') !== -1) return true;
                if (b.closest && b.closest('ms-run-button') && b.querySelector && b.querySelector('svg rect')) return true;
            }
            return false;
        }
        function isRunButtonEnabled(btn) {
            if (!btn) return false;
            if (btn.disabled) return false;
            if (btn.getAttribute('aria-disabled') === 'true') return false;
            var cls = (btn.className || '').toString().toLowerCase();
            if (cls.indexOf('mdc-button--disabled') !== -1 || cls.indexOf('mat-mdc-button-disabled') !== -1) return false;
            return true;
        }
        function findRunButton() {
            var runSelectors = [
                'ms-run-button button',
                'button[aria-label="Run"]',
                'button[aria-label*="Run" i]',
                'button[aria-label*="Send" i]',
                'button[type="submit"]'
            ];
            for (var r = 0; r < runSelectors.length; r++) {
                var btns = queryAllDeep(document, runSelectors[r]);
                for (var k = 0; k < btns.length; k++) {
                    var b = btns[k];
                    var aria = (b.getAttribute('aria-label') || '').toLowerCase();
                    var txt = (b.innerText || b.textContent || '').trim().toLowerCase();
                    if (aria.indexOf('stop') !== -1 || txt.indexOf('stop') !== -1) continue;
                    var brect = b.getBoundingClientRect();
                    if (brect.width > 12 && brect.height > 12) return b;
                }
            }
            var allBtns = queryAllDeep(document, 'button');
            for (var i = 0; i < allBtns.length; i++) {
                var ab = allBtns[i];
                var abTxt = (ab.innerText || ab.textContent || '').replace(/keyboard_return|command|ctrl|enter/gi, '').trim().toLowerCase();
                if (abTxt === 'run' || abTxt === 'send' || abTxt === 'отправить') {
                    var r2 = ab.getBoundingClientRect();
                    if (r2.width > 12 && r2.height > 12) return ab;
                }
            }
            return null;
        }
    """

    private val INSPECT_READINESS_JS = """
        (function() {
            var currentUrl = (window.location && window.location.href) ? String(window.location.href) : '';
            var host = (window.location && window.location.hostname) ? window.location.hostname.toLowerCase() : '';
            if (host.indexOf('accounts.google.com') !== -1) {
                return JSON.stringify({ status: 'LOGIN_REQUIRED', url: currentUrl, turnCount: 0 });
            }
            if (host.indexOf('aistudio.google.com') === -1) {
                return JSON.stringify({ status: 'WRONG_PAGE', url: currentUrl, turnCount: 0 });
            }
            $QUERY_ALL_DEEP_JS
            $FIND_PROMPT_INPUT_JS
            var turns = queryAllDeep(document, 'ms-chat-turn').length;
            if (findPromptInput()) {
                return JSON.stringify({ status: 'READY', url: currentUrl, turnCount: turns });
            }
            var signInEl = document.querySelector('a[href*="ServiceLogin"], a[href*="accounts.google.com"]');
            if (signInEl) {
                return JSON.stringify({ status: 'LOGIN_REQUIRED', url: currentUrl, turnCount: turns });
            }
            return JSON.stringify({ status: 'LOADING', url: currentUrl, turnCount: turns });
        })();
    """.trimIndent()
}
