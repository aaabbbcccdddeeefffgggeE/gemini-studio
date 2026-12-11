package com.example.ui.webview

import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import org.json.JSONObject
import java.lang.ref.WeakReference

class StudioWebViewController {
    private var webViewRef: WeakReference<WebView>? = null
    private var defaultMobileUserAgent: String? = null

    @Volatile
    var preferredGoogleAuthUser: String = ""

    @Volatile
    var bootedGoogleAuthUser: String = ""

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

    fun resolveOutgoingUrl(url: String): String {
        if (!PlaygroundWebBridge.isAiStudioUrl(url)) return url
        val stripped = PlaygroundWebBridge.stripTemporaryChatParam(url)
        return PlaygroundWebBridge.applyGoogleAuthUser(stripped, preferredGoogleAuthUser)
    }

    fun loadUrl(url: String) {
        val safeUrl = resolveOutgoingUrl(url)
        if (PlaygroundWebBridge.isAiStudioUrl(safeUrl)) {
            bootedGoogleAuthUser = PlaygroundWebBridge.extractGoogleAuthUser(safeUrl)
                ?.let(PlaygroundWebBridge::normalizeAuthUserValue)
                ?: PlaygroundWebBridge.normalizeAuthUserValue(preferredGoogleAuthUser)
        }
        webViewRef?.get()?.loadUrl(safeUrl)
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

    fun internalWebViewOrNull(): WebView? = webViewRef?.get()

    suspend fun inspectPlaygroundReadiness(): PlaygroundReadiness {
        val webView = webViewRef?.get() ?: return PlaygroundReadiness(status = PlaygroundStatus.LOADING)
        return PlaygroundWebBridge.inspectReadiness(webView)
    }

    suspend fun awaitPlaygroundReady(timeoutMs: Long = 16_000L): PlaygroundReadiness {
        val webView = webViewRef?.get() ?: return PlaygroundReadiness(status = PlaygroundStatus.LOADING)
        return PlaygroundWebBridge.awaitReady(webView, timeoutMs)
    }

    suspend fun waitForSavedPlaygroundChatUrl(timeoutMs: Long = 1_600L): String {
        val webView = webViewRef?.get() ?: return ""
        return PlaygroundWebBridge.waitForSavedChatUrl(webView, timeoutMs)
    }

    suspend fun openNewPlaygroundChat(temporary: Boolean = false) {
        val webView = webViewRef?.get() ?: return
        val expected = PlaygroundWebBridge.normalizeAuthUserValue(preferredGoogleAuthUser)
        if (bootedGoogleAuthUser != expected) {
            val targetUrl = PlaygroundWebBridge.buildChatUrl(temporary = temporary, authUser = expected)
            bootedGoogleAuthUser = expected
            PlaygroundWebBridge.openUrl(webView, targetUrl)
            return
        }
        bootedGoogleAuthUser = expected
        PlaygroundWebBridge.openNewChat(webView, temporary = temporary, authUser = expected)
    }

    suspend fun openPlaygroundUrl(url: String) {
        val webView = webViewRef?.get() ?: return
        val resolved = if (PlaygroundWebBridge.isAiStudioUrl(url)) {
            PlaygroundWebBridge.applyGoogleAuthUser(url, preferredGoogleAuthUser).also {
                bootedGoogleAuthUser = PlaygroundWebBridge.extractGoogleAuthUser(it)
                    ?.let(PlaygroundWebBridge::normalizeAuthUserValue)
                    ?: PlaygroundWebBridge.normalizeAuthUserValue(preferredGoogleAuthUser)
            }
        } else {
            url
        }
        PlaygroundWebBridge.openUrl(webView, resolved)
    }

    suspend fun sendPromptToPlayground(
        config: PlaygroundSendConfig,
        onStatusNotice: ((String) -> Unit)? = null
    ): PlaygroundSendResult {
        val webView = webViewRef?.get() ?: return PlaygroundSendResult(
            sent = false,
            status = "NO_WEBVIEW",
            message = "Браузер AI Studio ещё запускается."
        )
        return PlaygroundWebBridge.sendPrompt(webView, config, onStatusNotice = onStatusNotice)
    }

    suspend fun inspectPlaygroundToolsAvailability(config: PlaygroundSendConfig): PlaygroundToolsStatus {
        val webView = webViewRef?.get() ?: return PlaygroundToolsStatus()
        return PlaygroundWebBridge.inspectToolsAvailability(webView, config)
    }

    suspend fun attachPlaygroundFilesAndWait(
        attachments: List<com.example.model.ChatAttachment>,
        timeoutMs: Long = 120_000L,
        onProgress: ((PlaygroundUploadProbe) -> Unit)? = null
    ): Boolean {
        val webView = webViewRef?.get() ?: return false
        return PlaygroundWebBridge.attachFilesAndWait(
            webView = webView,
            attachments = attachments,
            timeoutMs = timeoutMs,
            onProgress = onProgress
        )
    }

    suspend fun attachPlaygroundFilesWithResult(
        attachments: List<com.example.model.ChatAttachment>,
        timeoutMs: Long = 120_000L,
        onProgress: ((PlaygroundUploadProbe) -> Unit)? = null
    ): PlaygroundUploadResult {
        val webView = webViewRef?.get() ?: return PlaygroundUploadResult(success = false)
        return PlaygroundWebBridge.attachFilesAndWaitWithResult(
            webView = webView,
            attachments = attachments,
            timeoutMs = timeoutMs,
            onProgress = onProgress
        )
    }

    suspend fun inspectPlaygroundAttachmentUploadState(): PlaygroundUploadProbe {
        val webView = webViewRef?.get() ?: return PlaygroundUploadProbe()
        return PlaygroundWebBridge.inspectAttachmentUploadState(webView)
    }

    suspend fun clearPlaygroundComposerAttachments(dismissAlerts: Boolean = true) {
        val webView = webViewRef?.get() ?: return
        PlaygroundWebBridge.clearComposerAttachments(webView, dismissAlerts = dismissAlerts)
    }

    suspend fun pollPlaygroundTurn(beforeTurnCount: Int): PlaygroundPollSnapshot {
        val webView = webViewRef?.get() ?: return PlaygroundPollSnapshot(status = "NO_WEBVIEW", isGenerating = false)
        return PlaygroundWebBridge.pollTurn(webView, beforeTurnCount)
    }

    suspend fun stopPlaygroundGeneration() {
        val webView = webViewRef?.get() ?: return
        PlaygroundWebBridge.stopGeneration(webView)
    }

    suspend fun disableTemporaryChat() {
        val webView = webViewRef?.get() ?: return
        PlaygroundWebBridge.ensureTemporaryChatDisabled(webView)
    }

    fun extractPageConversation(
        rawMode: Boolean = false,
        onResult: (title: String?, payload: String?) -> Unit
    ) {
        val webView = webViewRef?.get()
        if (webView == null) {
            onResult(null, null)
            return
        }
        val preserveRaw = rawMode
        val script = """
            (function() {
                var pageTitle = (document.title || '').trim();
                var currentUrl = (window.location && window.location.href) ? String(window.location.href) : '';
                var preserveRaw = $preserveRaw;
                var turns = [];

                function queryAllDeep(root, selector, out) {
                    out = out || [];
                    if (!root || !root.querySelectorAll) return out;
                    var direct = root.querySelectorAll(selector);
                    for (var i = 0; i < direct.length; i++) out.push(direct[i]);
                    var all = root.querySelectorAll('*');
                    for (var j = 0; j < all.length; j++) {
                        if (all[j].shadowRoot) {
                            queryAllDeep(all[j].shadowRoot, selector, out);
                        }
                    }
                    return out;
                }

                ${PlaygroundWebBridge.DOM_EXTRACT_MARKDOWN_JS}

                function isInsideComposerOrChrome(el) {
                    if (!el) return true;
                    if (el.closest(
                        'nav, aside, header, footer, ' +
                        'ms-prompt-input-wrapper, ms-system-instructions, ms-composer, ' +
                        'pre.xterm, .xterm, ' +
                        '[class*="terminal" i], [class*="console" i], [class*="build-log" i], ' +
                        '[class*="file-tree" i], [class*="file-explorer" i], [class*="preview-pane" i], ' +
                        '[class*="artifact" i], [class*="checkpoint" i], iframe'
                    )) return true;
                    var inTurn = !!(el.closest && el.closest('ms-chat-turn, [data-turn-role], [data-message-author-role]'));
                    if (!inTurn && el.closest && el.closest('mat-expansion-panel, [class*="tool-call" i], [class*="tool-result" i], [class*="tool-output" i], form, [contenteditable="true"]')) return true;
                    if (!inTurn && el.querySelector && el.querySelector('textarea[aria-label*="Type something" i], textarea[aria-label*="prompt" i], textarea[placeholder*="prompt" i]')) {
                        return true;
                    }
                    var roleAttr = (el.getAttribute && el.getAttribute('role')) || '';
                    if (roleAttr === 'navigation' || roleAttr === 'banner') return true;
                    return false;
                }

                function isBuildTelemetryLine(line) {
                    if (preserveRaw) return false;
                    var t = (line || '').trim();
                    if (!t) return false;
                    if (/^>?\s*Task\s*:\s*[A-Za-z0-9_:-]+(\s+(UP-TO-DATE|NO-SOURCE|FROM-CACHE|SKIPPED|FAILED))?$/i.test(t)) return true;
                    if (/^BUILD\s+(SUCCESSFUL|FAILED)\s+in\b/i.test(t)) return true;
                    if (/^Build\s+successful\.?$/i.test(t)) return true;
                    if (/^\d+\s+actionable\s+tasks?:/i.test(t)) return true;
                    if (/^Configuration\s+cache\s+entry\b/i.test(t)) return true;
                    if (/^Environment\s+variables\s+updated\./i.test(t)) return true;
                    if (/^Dev\s+server\s+(not\s+)?running\.?$/i.test(t)) return true;
                    if (/^Render\s+(Start|End)$/i.test(t)) return true;
                    if (/^Checkpoint(\s+.*)?$/i.test(t)) return true;
                    if (/AIS_METADATA_SECTION_(START|END)/.test(t)) return true;
                    if (/\/\.aistudio\/artifacts\//.test(t)) return true;
                    if (/step_\d+_media_\d+/i.test(t)) return true;
                    if (/^Starting a Gradle Daemon\b/i.test(t)) return true;
                    return false;
                }

                function stripBuildNoiseLines(text) {
                    if (!text) return '';
                    if (preserveRaw) return text.trim();
                    var lines = text.split(/\r?\n/);
                    var kept = [];
                    var skippedCount = 0;
                    var inFence = false;
                    for (var i = 0; i < lines.length; i++) {
                        var ln = lines[i];
                        if (/^\s*```/.test(ln)) inFence = !inFence;
                        if (!inFence && isBuildTelemetryLine(ln)) {
                            skippedCount++;
                        } else {
                            kept.push(ln);
                        }
                    }
                    var joined = kept.join('\n').trim();
                    if (!joined) return '';
                    if (skippedCount > 0 && kept.length <= 2 && joined.length < 80) {
                        if (/^(File Manager|Studio Dock|Edit|Write|Delete|Compile)/i.test(joined)) return '';
                    }
                    return joined;
                }

                function isUiNoiseText(txt) {
                    if (preserveRaw) return !txt || !txt.trim();
                    var low = txt.trim().toLowerCase();
                    if (!low) return true;
                    var exactNoise = [
                        'chat', 'preview', 'artifacts', 'retry', 'canceled', 'built',
                        'more_vert', 'content_copy', 'thumb_up', 'thumb_down',
                        'edit', 'delete', 'refresh', 'copy', 'share', 'default', 'checkpoint',
                        'render end', 'render start', 'build successful.'
                    ];
                    if (exactNoise.indexOf(low) !== -1) return true;
                    if (/^(gemini\s+[0-9.]+.*ran for|gemini\s+[0-9.]+.*canceled|built\s*\d*)$/i.test(low)) return true;
                    if (isBuildTelemetryLine(txt)) return true;
                    return false;
                }

                function extractRawEditorText(el) {
                    if (!el) return '';
                    var rawParts = [];
                    var tas = queryAllDeep(el, 'textarea');
                    for (var i = 0; i < tas.length; i++) {
                        var ta = tas[i];
                        if (ta.closest && ta.closest('ms-thought-chunk, ms-thinking-chunk, .thought-container, .thinking-panel, ms-prompt-input-wrapper, ms-system-instructions')) {
                            continue;
                        }
                        var val = (typeof ta.value === 'string' && ta.value.length > 0)
                            ? ta.value
                            : (ta.textContent || '');
                        if (val && val.trim().length > 0) {
                            rawParts.push(val.trim());
                        }
                    }
                    if (rawParts.length > 0) return rawParts.join('\n\n');

                    var editors = queryAllDeep(el, '.cm-content, .view-lines, ms-raw-chunk, ms-raw-prompt');
                    for (var j = 0; j < editors.length; j++) {
                        var ed = editors[j];
                        if (ed.closest && ed.closest('ms-thought-chunk, ms-thinking-chunk, .thought-container, .thinking-panel')) continue;
                        var edTxt = (ed.innerText || ed.textContent || '').trim();
                        if (edTxt.length > 0) rawParts.push(edTxt);
                    }
                    return rawParts.join('\n\n');
                }

                function isThoughtPanelHeader(hdr) {
                    if (!hdr) return false;
                    var txt = (hdr.innerText || hdr.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                    if (!txt || txt.length > 90) return false;
                    return /\b(thoughts?|thinking(\s+process)?|размышления)\b/i.test(txt) ||
                        txt.indexOf('expand to view model thoughts') !== -1;
                }

                function isTurnNodeExcluded(node) {
                    if (!node || node.nodeType !== 1) return false;
                    var tag = (node.tagName || '').toUpperCase();
                    if (tag === 'BUTTON' || tag === 'MAT-ICON' || tag === 'TEXTAREA' || tag === 'INPUT' ||
                        tag === 'SELECT' || tag === 'SVG' || tag === 'SCRIPT' || tag === 'STYLE' || tag === 'SUP' ||
                        tag === 'MS-THOUGHT-CHUNK' || tag === 'MS-THINKING-CHUNK' || tag === 'MS-MODEL-THOUGHT' ||
                        tag === 'MS-GROUNDING-SOURCES' || tag === 'MS-SEARCH-ENTRY-POINT' || tag === 'MS-TURN-HEADER') {
                        return true;
                    }
                    if (tag === 'MAT-EXPANSION-PANEL') {
                        var hdr = node.querySelector('mat-expansion-panel-header');
                        if (isThoughtPanelHeader(hdr)) return true;
                    }
                    if (tag === 'MAT-EXPANSION-PANEL-HEADER') {
                        return true;
                    }
                    var role = (node.getAttribute('role') || '').toLowerCase();
                    if (role === 'button') return true;
                    if (tag === 'A') {
                        var href = (node.getAttribute('href') || '').toLowerCase();
                        if (href.indexOf('google.com/search') !== -1 || href.indexOf('/search?') !== -1) return true;
                        if (node.closest && node.closest('ms-grounding-sources, ms-search-entry-point, [class*="grounding" i], [class*="search-entry" i]')) {
                            return true;
                        }
                    }
                    var cls = (node.className || '').toString().toLowerCase();
                    if (cls.indexOf('turn-actions') !== -1 || cls.indexOf('actions-container') !== -1 ||
                        cls.indexOf('turn-footer') !== -1 || cls.indexOf('turn-header') !== -1 ||
                        cls.indexOf('author') !== -1 || cls.indexOf('timestamp') !== -1 ||
                        cls.indexOf('role-label') !== -1 || cls.indexOf('thought') !== -1 ||
                        cls.indexOf('thinking') !== -1 || cls.indexOf('grounding') !== -1 ||
                        cls.indexOf('search-entry') !== -1 || cls.indexOf('search-chip') !== -1 ||
                        cls.indexOf('source-chip') !== -1 || cls.indexOf('citation') !== -1 ||
                        cls.indexOf('terminal') !== -1 || cls.indexOf('console') !== -1 ||
                        cls.indexOf('checkpoint') !== -1 || cls.indexOf('build-log') !== -1 ||
                        cls.indexOf('status-badge') !== -1 || cls.indexOf('material-icons') !== -1 ||
                        cls.indexOf('material-symbols') !== -1) {
                        return true;
                    }
                    return false;
                }

                function cleanTurnContent(el, turnImages) {
                    if (!el) return '';
                    var rawModeTxt = extractRawEditorText(el);
                    if (rawModeTxt && rawModeTxt.length > 0) {
                        return stripBuildNoiseLines(rawModeTxt);
                    }

                    var innerSelector = '.user-prompt-container, .model-prompt-container, ms-prompt-chunk, ms-text-chunk, ms-code-execution-chunk, ms-executable-code, ms-code-execution-result, ms-code-block, ms-image-chunk, [class*="code-execution" i], ms-cmark-node, .markdown-body, .prose, .markdown';
                    var contentBlocks = queryAllDeep(el, innerSelector);
                    if (!contentBlocks || contentBlocks.length === 0) {
                        contentBlocks = queryAllDeep(el, '.turn-content');
                    }
                    if (contentBlocks && contentBlocks.length > 0) {
                        var parts = [];
                        for (var c = 0; c < contentBlocks.length; c++) {
                            var blk = contentBlocks[c];
                            if (blk.closest && blk.closest('ms-thought-chunk, ms-thinking-chunk, ms-model-thought, .thought-container, .thinking-panel')) continue;
                            var parentMatched = blk.parentElement && blk.parentElement.closest(innerSelector);
                            if (parentMatched) continue;
                            var mdBlock = extractMarkdownFromDom(blk, isTurnNodeExcluded, turnImages);
                            var cleanedBlock = stripBuildNoiseLines(mdBlock);
                            if (cleanedBlock.length > 0 && !isUiNoiseText(cleanedBlock)) parts.push(cleanedBlock);
                        }
                        if (parts.length > 0) {
                            return parts.join('\n\n').trim();
                        }
                    }
                    var fallbackMd = extractMarkdownFromDom(el, isTurnNodeExcluded, turnImages);
                    return stripBuildNoiseLines(fallbackMd);
                }

                function extractThoughtContent(el, turnImages) {
                    if (!el) return '';
                    function isThoughtChrome(node) {
                        if (!node || node.nodeType !== 1) return false;
                        var tag = (node.tagName || '').toUpperCase();
                        if (tag === 'MAT-ICON' || tag === 'SVG' || tag === 'SCRIPT' || tag === 'STYLE' ||
                            tag === 'MAT-EXPANSION-PANEL-HEADER' || tag === 'SUMMARY' || tag === 'BUTTON') return true;
                        var role = (node.getAttribute('role') || '').toLowerCase();
                        if (role === 'button') return true;
                        var cls = (node.className || '').toString().toLowerCase();
                        return cls.indexOf('thought-header') !== -1 || cls.indexOf('panel-header') !== -1 ||
                            cls.indexOf('material-icons') !== -1 || cls.indexOf('material-symbols') !== -1;
                    }
                    var explicit = queryAllDeep(el, 'ms-thought-chunk, ms-thinking-chunk, ms-model-thought, .thought-container, .thinking-panel');
                    var parts = [];
                    for (var i = 0; i < explicit.length; i++) {
                        var t = extractMarkdownFromDom(explicit[i], isThoughtChrome, turnImages)
                            .replace(/^(Thoughts?|Thinking(\s+Process)?|Expand to view model thoughts|Размышления)\s*\n*/i, '')
                            .trim();
                        if (t) parts.push(t);
                    }
                    return parts.join('\n\n').trim();
                }

                function detectRole(el, allowIndexFallback, index) {
                    var roleAttr = (
                        (el.getAttribute && (
                            el.getAttribute('data-turn-role') ||
                            el.getAttribute('data-message-author-role') ||
                            el.getAttribute('data-role') ||
                            el.getAttribute('data-author') ||
                            el.getAttribute('aria-label')
                        )) || ''
                    ).toLowerCase();
                    if (roleAttr.indexOf('model') !== -1 || roleAttr.indexOf('assistant') !== -1 || roleAttr.indexOf('gemini') !== -1) return 'model';
                    if (roleAttr.indexOf('user') !== -1 || roleAttr.indexOf('human') !== -1) return 'user';

                    if (el.querySelector && el.querySelector('[data-turn-role="model"], [data-message-author-role="assistant"], .model-prompt-container, .markdown-body, .prose')) return 'model';
                    if (el.querySelector && el.querySelector('[data-turn-role="user"], [data-message-author-role="user"], .user-prompt-container')) return 'user';

                    var cls = (el.className || '').toString().toLowerCase();
                    if (cls.indexOf('model') !== -1 || cls.indexOf('assistant') !== -1 || cls.indexOf('bot') !== -1 || cls.indexOf('response') !== -1) return 'model';
                    if (cls.indexOf('user') !== -1 || cls.indexOf('human') !== -1 || cls.indexOf('prompt') !== -1) return 'user';

                    try {
                        var style = window.getComputedStyle(el);
                        if (style && (style.alignSelf === 'flex-end' || style.justifyContent === 'flex-end')) {
                            return 'user';
                        }
                    } catch (e) {}

                    return allowIndexFallback ? (index % 2 === 0 ? 'user' : 'model') : null;
                }

                var seenTexts = {};
                function pushTurn(el, index, allowIndexFallback) {
                    if (!el || isInsideComposerOrChrome(el)) return;
                    var role = detectRole(el, allowIndexFallback, index);
                    if (!role) return;
                    var turnImages = [];
                    var thoughtText = (role === 'model') ? extractThoughtContent(el, turnImages) : '';
                    var text = cleanTurnContent(el, turnImages);
                    if ((!text || isUiNoiseText(text)) && turnImages.length === 0) return;
                    if (!preserveRaw) {
                        text = text
                            .replace(/^\s*(?:User|Model|Gemini|Assistant|You|Вы|Пользователь)(?:\s*[•·]?\s*\d{1,2}:\d{2}(?:\s*[AP]M)?)?\s*/i, '')
                            .replace(/^\s*[•·]?\s*\d{1,2}:\d{2}(?:\s*[AP]M)?\s*/i, '')
                            .trim();
                    }
                    text = stripBuildNoiseLines(text);
                    if ((!text || isUiNoiseText(text)) && turnImages.length === 0) return;
                    var sig = text.slice(0, 180) + '|' + text.length + '|' + turnImages.length;
                    if (seenTexts[sig]) return;
                    seenTexts[sig] = true;
                    var turnObj = { role: role, text: text };
                    if (thoughtText) turnObj.thoughtText = thoughtText;
                    if (turnImages.length > 0) turnObj.images = turnImages;
                    turns.push(turnObj);
                }

                // 1. Google AI Studio primary turn elements (including inside Shadow DOM)
                var aiTurns = queryAllDeep(document, 'ms-chat-turn');
                for (var i = 0; i < aiTurns.length; i++) {
                    pushTurn(aiTurns[i], i, true);
                }

                // 2. Role-tagged containers (AI Studio / modern chat apps) without nested duplicates
                if (turns.length === 0) {
                    var roleSelector = '[data-turn-role], [data-message-author-role], [data-message-id], .chat-turn-container';
                    var candidates = queryAllDeep(document, roleSelector);
                    for (var j = 0; j < candidates.length; j++) {
                        var el = candidates[j];
                        if (el.parentElement && el.parentElement.closest(roleSelector)) continue;
                        pushTurn(el, turns.length, false);
                    }
                }

                // 3. Fallback chat bubbles only when explicit role signals & at least one user turn exist
                if (turns.length === 0) {
                    var bubbleSelector = '[class*="turn" i], [class*="message" i], [class*="bubble" i], ms-prompt-chunk, .markdown-body, .prose, .markdown';
                    var rootArea = document.querySelector('main') || document.body;
                    var bubbles = queryAllDeep(rootArea, bubbleSelector);
                    for (var b = 0; b < bubbles.length; b++) {
                        var bel = bubbles[b];
                        if (isInsideComposerOrChrome(bel)) continue;
                        var parentBubble = bel.parentElement && bel.parentElement.closest(bubbleSelector);
                        if (parentBubble && !isInsideComposerOrChrome(parentBubble)) continue;
                        pushTurn(bel, turns.length, false);
                    }
                    var hasUser = false;
                    for (var u = 0; u < turns.length; u++) {
                        if (turns[u].role === 'user') { hasUser = true; break; }
                    }
                    if (!hasUser) {
                        turns = [];
                    }
                }

                // System instruction if visible in AI Studio
                var sysText = '';
                var sysEl = document.querySelector('textarea[aria-label*="system" i], textarea[placeholder*="system" i]');
                if (sysEl && sysEl.value) {
                    sysText = sysEl.value.trim();
                }

                if (turns.length === 0) {
                    return JSON.stringify({ url: currentUrl, title: pageTitle, messages: [] });
                }
                var out = { url: currentUrl, title: pageTitle, messages: turns };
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
