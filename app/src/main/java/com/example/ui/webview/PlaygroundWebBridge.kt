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

    suspend fun openNewChat(webView: WebView, temporary: Boolean = false) {
        withContext(Dispatchers.Main) {
            if (temporary) {
                webView.loadUrl(TEMP_CHAT_URL)
            } else {
                // Prefer clicking New Chat button inside SPA if already on aistudio.google.com, else loadUrl
                val clicked = evaluateJsSuspend(
                    webView,
                    """
                    (function() {
                        var h = (window.location && window.location.hostname) ? window.location.hostname.toLowerCase() : '';
                        if (h.indexOf('aistudio.google.com') === -1) return 'NAV';
                        var btn = document.querySelector('a[href*="/prompts/new_chat"], button[aria-label*="New prompt" i], button[aria-label*="New chat" i], a[aria-label*="Create new prompt" i]');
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
                    var btns = document.querySelectorAll('ms-run-button button, button[aria-label*="Stop" i], button.stop-button');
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

        // 1. Apply system instruction & optional toggles safely
        withContext(Dispatchers.Main) {
            val sysJson = JSONObject.quote(config.systemInstruction)
            val useStructured = config.structuredOutputEnabled
            val toggleToolsScript = """
                (function() {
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
                    var switches = queryAllDeep(document, 'button[role="switch"], [role="switch"]');
                    for (var k = 0; k < switches.length; k++) {
                        var sw = switches[k];
                        var label = (sw.getAttribute('aria-label') || (sw.parentElement && sw.parentElement.innerText) || '').toLowerCase();
                        var checked = sw.getAttribute('aria-checked') === 'true';
                        if (label.indexOf('structured output') !== -1 && checked !== $useStructured) {
                            sw.click();
                        }
                    }
                    return 'OK';
                })();
            """.trimIndent()
            evaluateJsSuspend(webView, toggleToolsScript)
        }

        // 2. Attach images/files into Playground if provided
        if (config.attachments.isNotEmpty()) {
            val attachmentPayload = buildAttachmentsJsonArray(config.attachments)
            if (attachmentPayload.length() > 0) {
                withContext(Dispatchers.Main) {
                    val quotedArr = JSONObject.quote(attachmentPayload.toString())
                    val attachJs = """
                        (function() {
                            try {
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
                                var fileInputs = document.querySelectorAll('input[type="file"]');
                                for (var f = 0; f < fileInputs.length; f++) {
                                    try {
                                        fileInputs[f].files = dt.files;
                                        fileInputs[f].dispatchEvent(new Event('change', { bubbles: true }));
                                        return 'INPUT_ATTACHED';
                                    } catch (e) {}
                                }
                                var input = document.querySelector('textarea[aria-label*="Type something" i], textarea[aria-label*="prompt" i], ms-autosize-textarea textarea, textarea, [contenteditable="true"][role="textbox"]');
                                if (input) {
                                    input.focus();
                                    var pasteEvt = new ClipboardEvent('paste', {
                                        bubbles: true,
                                        cancelable: true,
                                        clipboardData: dt
                                    });
                                    input.dispatchEvent(pasteEvt);
                                    return 'PASTED';
                                }
                                return 'NO_TARGET';
                            } catch (e) {
                                return 'ERR:' + e.message;
                            }
                        })();
                    """.trimIndent()
                    evaluateJsSuspend(webView, attachJs)
                }
                delay(320L)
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

        // 4. Fill prompt and click Run
        val sendRaw = withContext(Dispatchers.Main) {
            val quotedPrompt = JSONObject.quote(effectivePrompt)
            val sendScript = """
                (function() {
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
                    var turnsBefore = queryAllDeep(document, 'ms-chat-turn').length;
                    var selectors = [
                        'textarea[aria-label*="Type something" i]',
                        'textarea[aria-label*="prompt" i]',
                        'ms-prompt-input-wrapper textarea',
                        'ms-autosize-textarea textarea',
                        'textarea[placeholder]',
                        '[contenteditable="true"][role="textbox"]'
                    ];
                    var target = null;
                    for (var i = 0; i < selectors.length; i++) {
                        var list = queryAllDeep(document, selectors[i]);
                        for (var j = 0; j < list.length; j++) {
                            var el = list[j];
                            if (el.closest && el.closest('ms-system-instructions, [aria-label*="System instructions" i]')) continue;
                            var rect = el.getBoundingClientRect();
                            if (rect.width > 40 && rect.height > 16 && !el.disabled) {
                                target = el;
                                break;
                            }
                        }
                        if (target) break;
                    }
                    if (!target) {
                        return JSON.stringify({ sent: false, status: 'INPUT_NOT_FOUND', beforeTurnCount: turnsBefore });
                    }
                    target.focus();
                    var value = $quotedPrompt;
                    if (target.tagName === 'TEXTAREA' || target.tagName === 'INPUT') {
                        var proto = target.tagName === 'TEXTAREA'
                            ? window.HTMLTextAreaElement.prototype
                            : window.HTMLInputElement.prototype;
                        var desc = Object.getOwnPropertyDescriptor(proto, 'value');
                        if (desc && desc.set) desc.set.call(target, value); else target.value = value;
                        target.dispatchEvent(new Event('input', { bubbles: true }));
                        target.dispatchEvent(new Event('change', { bubbles: true }));
                    } else {
                        target.innerText = value;
                        target.dispatchEvent(new InputEvent('input', { bubbles: true, data: value }));
                    }

                    var runSelectors = [
                        'ms-run-button button:not([disabled])',
                        'button[aria-label="Run"]:not([disabled])',
                        'button[aria-label*="Run" i]:not([disabled])',
                        'button[aria-label*="Send" i]:not([disabled])',
                        'button[type="submit"]:not([disabled])'
                    ];
                    var runBtn = null;
                    for (var r = 0; r < runSelectors.length; r++) {
                        var btns = queryAllDeep(document, runSelectors[r]);
                        for (var k = 0; k < btns.length; k++) {
                            var b = btns[k];
                            var brect = b.getBoundingClientRect();
                            if (brect.width > 12 && brect.height > 12) {
                                runBtn = b;
                                break;
                            }
                        }
                        if (runBtn) break;
                    }
                    if (runBtn) {
                        setTimeout(function() { runBtn.click(); }, 40);
                        return JSON.stringify({ sent: true, status: 'SENT', beforeTurnCount: turnsBefore });
                    }

                    target.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', ctrlKey: true, keyCode: 13, which: 13, bubbles: true }));
                    return JSON.stringify({ sent: true, status: 'SENT_KEY', beforeTurnCount: turnsBefore });
                })();
            """.trimIndent()
            evaluateJsSuspend(webView, sendScript)
        }

        return parseSendResultJson(sendRaw, fallbackBeforeTurns = beforeReadiness.turnCount)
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
            if (sourcesArr != null) {
                for (i in 0 until sourcesArr.length()) {
                    val s = sourcesArr.optJSONObject(i) ?: continue
                    val url = s.optString("url").trim()
                    if (url.startsWith("http")) {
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

    private fun buildPollScript(beforeTurnCount: Int): String = """
        (function() {
            var currentUrl = (window.location && window.location.href) ? String(window.location.href) : '';
            var host = (window.location && window.location.hostname) ? window.location.hostname.toLowerCase() : '';
            if (host.indexOf('accounts.google.com') !== -1) {
                return JSON.stringify({ status: 'LOGIN_REQUIRED', isGenerating: false, chatUrl: currentUrl });
            }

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

            function cleanNodeText(node) {
                if (!node) return '';
                var clone = node.cloneNode(true);
                var strip = clone.querySelectorAll('button, mat-icon, [role="button"], svg, script, style, .turn-actions, .actions-container, .turn-footer');
                for (var i = 0; i < strip.length; i++) {
                    if (strip[i] && strip[i].parentNode) strip[i].parentNode.removeChild(strip[i]);
                }
                return (clone.innerText || clone.textContent || '').trim();
            }

            // Check if generation is still running
            var isGenerating = false;
            var runBtns = queryAllDeep(document, 'ms-run-button button, button[aria-label*="Stop" i], button.stop-button');
            for (var r = 0; r < runBtns.length; r++) {
                var rb = runBtns[r];
                var aria = (rb.getAttribute('aria-label') || '').toLowerCase();
                var txt = (rb.innerText || '').toLowerCase();
                if (aria.indexOf('stop') !== -1 || txt.indexOf('stop') !== -1) {
                    isGenerating = true;
                    break;
                }
            }

            var turns = queryAllDeep(document, 'ms-chat-turn');
            var targetTurn = null;
            for (var t = turns.length - 1; t >= $beforeTurnCount; t--) {
                var turn = turns[t];
                var roleAttr = (turn.getAttribute('data-turn-role') || '').toLowerCase();
                var isModel = roleAttr.indexOf('model') !== -1 ||
                    !!turn.querySelector('.model-prompt-container, ms-thought-chunk, .markdown-body, .prose');
                if (isModel) {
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

            if (targetTurn.querySelector('mat-spinner, mat-progress-spinner, [role="progressbar"]')) {
                isGenerating = true;
            }

            // Expand collapsed thinking panel once so thoughts populate in DOM
            var thoughtPanels = targetTurn.querySelectorAll('ms-thought-chunk mat-expansion-panel, .thought-container mat-expansion-panel, mat-expansion-panel');
            var thoughtParts = [];
            for (var p = 0; p < thoughtPanels.length; p++) {
                var panel = thoughtPanels[p];
                var headerText = (panel.querySelector('mat-expansion-panel-header') && panel.querySelector('mat-expansion-panel-header').innerText || '').toLowerCase();
                var isThoughtPanel = !!panel.closest('ms-thought-chunk, .thought-container') ||
                    headerText.indexOf('thought') !== -1 ||
                    headerText.indexOf('think') !== -1 ||
                    headerText.indexOf('размыш') !== -1;
                if (!isThoughtPanel) continue;

                var body = panel.querySelector('.mat-expansion-panel-body, .mat-expansion-panel-content');
                var bodyTxt = cleanNodeText(body);
                if (!bodyTxt && !panel.getAttribute('data-studio-expanded')) {
                    var hdr = panel.querySelector('mat-expansion-panel-header');
                    if (hdr) {
                        panel.setAttribute('data-studio-expanded', '1');
                        try { hdr.click(); } catch (e) {}
                    }
                    bodyTxt = cleanNodeText(body);
                }
                if (bodyTxt) thoughtParts.push(bodyTxt);
            }

            if (thoughtParts.length === 0) {
                var directThoughts = targetTurn.querySelectorAll('ms-thought-chunk, .thought-container, .thinking-panel');
                for (var d = 0; d < directThoughts.length; d++) {
                    var dtTxt = cleanNodeText(directThoughts[d])
                        .replace(/^(Thoughts?|Thinking Process|Expand to view model thoughts)\s*/i, '')
                        .trim();
                    if (dtTxt) thoughtParts.push(dtTxt);
                }
            }
            var thoughtText = thoughtParts.join('\n\n').trim();

            // Extract main answer excluding thoughts and chrome
            var answerClone = targetTurn.cloneNode(true);
            var excludeNodes = answerClone.querySelectorAll(
                'ms-thought-chunk, .thought-container, .thinking-panel, mat-expansion-panel, ' +
                'button, mat-icon, [role="button"], .turn-actions, .actions-container, .turn-footer, ' +
                'ms-grounding-sources, .grounding-sources, svg, script, style'
            );
            for (var x = 0; x < excludeNodes.length; x++) {
                if (excludeNodes[x] && excludeNodes[x].parentNode) {
                    excludeNodes[x].parentNode.removeChild(excludeNodes[x]);
                }
            }
            var chunks = answerClone.querySelectorAll('.model-prompt-container, ms-text-chunk, ms-cmark-node, .markdown-body, .prose, .turn-content');
            var answerParts = [];
            for (var c = 0; c < chunks.length; c++) {
                var blk = chunks[c];
                if (blk.parentElement && blk.parentElement.closest('.model-prompt-container, ms-text-chunk, ms-cmark-node, .markdown-body, .prose, .turn-content')) continue;
                var txt = (blk.innerText || blk.textContent || '').trim();
                if (txt && txt.toLowerCase() !== 'model') answerParts.push(txt);
            }
            var answerText = answerParts.length > 0
                ? answerParts.join('\n\n').trim()
                : (answerClone.innerText || answerClone.textContent || '').replace(/^Model\s*\n*/i, '').trim();

            // Extract error banner if any
            var errEl = targetTurn.querySelector('.error-container, [class*="error-message" i], [class*="error-banner" i]') ||
                document.querySelector('mat-snack-bar-container .mdc-snackbar__label');
            var errorText = errEl ? (errEl.innerText || errEl.textContent || '').trim() : '';

            // Grounding sources
            var sources = [];
            var srcLinks = targetTurn.querySelectorAll('ms-grounding-sources a[href^="http"], .grounding-sources a[href^="http"]');
            for (var s = 0; s < srcLinks.length; s++) {
                var a = srcLinks[s];
                sources.push({
                    title: (a.innerText || a.textContent || a.href || '').trim(),
                    url: a.href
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
            var turns = queryAllDeep(document, 'ms-chat-turn').length;
            var inputs = queryAllDeep(
                document,
                'textarea[aria-label*="Type something" i], textarea[aria-label*="prompt" i], ms-prompt-input-wrapper textarea, ms-autosize-textarea textarea, textarea[placeholder], [contenteditable="true"][role="textbox"]'
            );
            for (var i = 0; i < inputs.length; i++) {
                var el = inputs[i];
                if (el.closest && el.closest('ms-system-instructions, [aria-label*="System instructions" i]')) continue;
                var r = el.getBoundingClientRect();
                if (r.width > 40 && r.height > 16 && !el.disabled) {
                    return JSON.stringify({ status: 'READY', url: currentUrl, turnCount: turns });
                }
            }
            var signInEl = document.querySelector('a[href*="ServiceLogin"], a[href*="accounts.google.com"]');
            if (signInEl) {
                return JSON.stringify({ status: 'LOGIN_REQUIRED', url: currentUrl, turnCount: turns });
            }
            return JSON.stringify({ status: 'LOADING', url: currentUrl, turnCount: turns });
        })();
    """.trimIndent()
}
