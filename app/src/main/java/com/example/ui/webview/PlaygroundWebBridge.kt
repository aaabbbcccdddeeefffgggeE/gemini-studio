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
    val turnCount: Int = 0,
    val accountEmail: String = ""
)

data class PlaygroundToolsStatus(
    val googleSearchApplied: Boolean = false,
    val urlContextApplied: Boolean = false,
    val codeExecutionApplied: Boolean = false
)

data class PlaygroundUploadProbe(
    val status: String = "EMPTY",
    val chipCount: Int = 0,
    val spinnerCount: Int = 0,
    val runEnabled: Boolean = false,
    val errorText: String? = null
)

data class PlaygroundUploadResult(
    val success: Boolean,
    val errorText: String? = null
) {
    val isSafetyPolicyError: Boolean
        get() = com.example.data.TaskAgentProtocol.isImageSafetyPolicyError(errorText)
}

data class PlaygroundSendConfig(
    val promptText: String,
    val attachments: List<ChatAttachment> = emptyList(),
    val attachmentsAlreadyUploaded: Boolean = false,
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
    val message: String? = null,
    val toolsStatus: PlaygroundToolsStatus = PlaygroundToolsStatus()
)

data class PlaygroundExtractedImage(
    val fileName: String,
    val mimeType: String,
    val dataUrl: String = "",
    val remoteUrl: String = "",
    val alt: String = ""
)

data class PlaygroundPollSnapshot(
    val status: String = "WAITING",
    val thoughtText: String = "",
    val answerText: String = "",
    val isGenerating: Boolean = true,
    val errorText: String? = null,
    val turnCount: Int = 0,
    val chatUrl: String = "",
    val sources: List<GroundingSource> = emptyList(),
    val searchQueries: List<String> = emptyList(),
    val outputImages: List<PlaygroundExtractedImage> = emptyList()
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

    fun isAiStudioUrl(url: String?): Boolean {
        val host = extractHost(url) ?: return false
        return host == "aistudio.google.com" ||
            host.endsWith(".aistudio.google.com") ||
            host == "makersuite.google.com"
    }

    private fun isGoogleAccountOrStudioHost(url: String?): Boolean {
        if (isAiStudioUrl(url)) return true
        val host = extractHost(url) ?: return false
        return host == "accounts.google.com" ||
            host.endsWith(".accounts.google.com") ||
            host == "myaccount.google.com" ||
            host == "accounts.youtube.com"
    }

    private fun extractHost(url: String?): String? {
        val trimmed = url?.trim().orEmpty()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        val viaUri = runCatching { java.net.URI(trimmed).host?.lowercase() }.getOrNull()
        if (!viaUri.isNullOrBlank()) return viaUri
        return Regex("^https?://([^/:?#]+)", RegexOption.IGNORE_CASE)
            .find(trimmed)?.groupValues?.getOrNull(1)?.lowercase()
    }

    fun normalizeAuthUserValue(raw: String?): String {
        val clean = raw?.trim().orEmpty()
        return if (clean.isBlank() || clean == "0") "" else clean
    }

    fun extractGoogleAuthUser(url: String?): String? {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isBlank() || !isGoogleAccountOrStudioHost(trimmed)) return null
        return extractGoogleAuthUserInternal(trimmed, depth = 0)
    }

    private fun extractGoogleAuthUserInternal(url: String, depth: Int): String? {
        if (depth > 2) return null
        val host = extractHost(url).orEmpty()
        val beforeHash = url.substringBefore("#")
        val hashPart = url.substringAfter("#", "")
        val query = beforeHash.substringAfter("?", "")
        val path = beforeHash.substringBefore("?")
            .removePrefix("https://")
            .removePrefix("http://")
            .substringAfter("/", "")
            .let { "/$it" }

        val nestedUrls = mutableListOf<String>()
        var accountChooserEmail: String? = null
        if (query.isNotBlank()) {
            for (param in query.split("&")) {
                if (param.isBlank()) continue
                val key = param.substringBefore("=")
                val rawVal = param.substringAfter("=", "")
                val decodedVal = runCatching {
                    java.net.URLDecoder.decode(rawVal, "UTF-8")
                }.getOrDefault(rawVal).trim()
                when {
                    key.equals("authuser", ignoreCase = true) -> {
                        if (decodedVal.isNotBlank()) return decodedVal
                    }
                    key.equals("continue", ignoreCase = true) ||
                        key.equals("followup", ignoreCase = true) -> {
                        if (decodedVal.startsWith("http://", ignoreCase = true) ||
                            decodedVal.startsWith("https://", ignoreCase = true)
                        ) {
                            nestedUrls += decodedVal
                        }
                    }
                    key.equals("Email", ignoreCase = true) &&
                        host.contains("accounts.google.com") &&
                        (path.contains("AccountChooser", ignoreCase = true) ||
                            path.contains("CheckCookie", ignoreCase = true)) &&
                        decodedVal.contains("@") -> {
                        accountChooserEmail = decodedVal
                    }
                }
            }
        }

        val pathSlot = Regex("^/u/(\\d+)(?:/|\$)").find(path)?.groupValues?.getOrNull(1)
        if (!pathSlot.isNullOrBlank()) return pathSlot

        if (hashPart.contains("authuser=", ignoreCase = true)) {
            val hashQuery = hashPart.substringAfter("?", hashPart)
            for (param in hashQuery.split("&")) {
                if (param.substringBefore("=").equals("authuser", ignoreCase = true)) {
                    val v = runCatching {
                        java.net.URLDecoder.decode(param.substringAfter("=", ""), "UTF-8")
                    }.getOrDefault(param.substringAfter("=", "")).trim()
                    if (v.isNotBlank()) return v
                }
            }
        }

        for (nested in nestedUrls) {
            if (isGoogleAccountOrStudioHost(nested)) {
                val found = extractGoogleAuthUserInternal(nested, depth + 1)
                if (!found.isNullOrBlank()) return found
            }
        }
        return accountChooserEmail
    }

    fun applyGoogleAuthUser(url: String, authUser: String?): String {
        val trimmed = url.trim()
        val normalized = normalizeAuthUserValue(authUser)
        if (normalized.isEmpty() || !isAiStudioUrl(trimmed)) return trimmed

        val hashPart = trimmed.substringAfter("#", "")
        val hasHash = trimmed.contains("#")
        val beforeHash = trimmed.substringBefore("#")
        val base = beforeHash.substringBefore("?")
        val query = beforeHash.substringAfter("?", "")
        val encodedAuth = java.net.URLEncoder.encode(normalized, "UTF-8")

        val pathPart = base
            .removePrefix("https://")
            .removePrefix("http://")
            .substringAfter("/", "")
            .let { "/$it" }
        val existingPathSlot = Regex("^/u/(\\d+)(?:/|\$)").find(pathPart)?.groupValues?.getOrNull(1)
        if (!existingPathSlot.isNullOrBlank() && existingPathSlot != "0") {
            return trimmed
        }

        val params = if (query.isBlank()) mutableListOf() else query.split("&").filter { it.isNotBlank() }.toMutableList()
        val existingIdx = params.indexOfFirst { it.substringBefore("=").equals("authuser", ignoreCase = true) }
        if (existingIdx >= 0) {
            val existingVal = params[existingIdx].substringAfter("=", "").trim()
            if (existingVal.isBlank() || existingVal == "0") {
                params[existingIdx] = "authuser=$encodedAuth"
            } else {
                return trimmed
            }
        } else {
            params.add("authuser=$encodedAuth")
        }
        val rebuilt = if (params.isEmpty()) base else "$base?${params.joinToString("&")}"
        return if (hasHash && hashPart.isNotEmpty()) "$rebuilt#$hashPart" else rebuilt
    }

    fun buildChatUrl(temporary: Boolean = false, authUser: String? = null): String {
        val base = if (temporary) TEMP_CHAT_URL else NEW_CHAT_URL
        return applyGoogleAuthUser(base, authUser)
    }

    fun matchesSectionUrl(currentUrl: String?, sectionUrl: String): Boolean {
        val cleanCur = normalizeComparableSectionUrl(currentUrl.orEmpty())
        val cleanSec = normalizeComparableSectionUrl(sectionUrl)
        if (cleanCur.isBlank() || cleanSec.isBlank()) return false
        return cleanCur.startsWith(cleanSec, ignoreCase = true)
    }

    private fun normalizeComparableSectionUrl(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return ""
        val beforeHash = trimmed.substringBefore("#")
        val base = beforeHash.substringBefore("?").trimEnd('/')
        return base.replace(Regex("^(https?://[^/]+)/u/\\d+(/|$)", RegexOption.IGNORE_CASE), "$1$2")
    }

    suspend fun openNewChat(
        webView: WebView,
        temporary: Boolean = false,
        authUser: String? = null
    ) {
        val expectedAuth = normalizeAuthUserValue(authUser)
        val targetUrl = buildChatUrl(temporary = temporary, authUser = expectedAuth)
        withContext(Dispatchers.Main) {
            if (temporary) {
                webView.loadUrl(targetUrl)
            } else {
                val expectedJson = JSONObject.quote(expectedAuth)
                val clicked = evaluateJsSuspend(
                    webView,
                    """
                    (function() {
                        var h = (window.location && window.location.hostname) ? window.location.hostname.toLowerCase() : '';
                        if (h.indexOf('aistudio.google.com') === -1) return 'NAV';
                        var href = window.location.href ? String(window.location.href) : '';
                        if (href.indexOf('temporary=true') !== -1) return 'NAV';
                        var expectedAuth = $expectedJson;
                        if (expectedAuth) {
                            var hasExactAuth = false;
                            try {
                                var u = new URL(href);
                                var qAuth = (u.searchParams.get('authuser') || '').trim();
                                var uMatch = u.pathname.match(/^\/u\/(\d+)(?:\/|$)/);
                                var pAuth = uMatch ? uMatch[1] : '';
                                hasExactAuth = (qAuth === expectedAuth) || (pAuth === expectedAuth);
                            } catch (e) {}
                            if (!hasExactAuth && window.__studioBootedAuthUser !== expectedAuth) return 'NAV';
                        } else if (href.indexOf('authuser=') !== -1 && href.indexOf('authuser=0') === -1) {
                            return 'NAV';
                        }
                        var btn = document.querySelector('a[href*="/prompts/new_chat"]:not([href*="temporary"]), button[aria-label*="New prompt" i], button[aria-label*="New chat" i], a[aria-label*="Create new prompt" i]');
                        if (btn) { btn.click(); return 'CLICKED'; }
                        return 'NAV';
                    })();
                    """.trimIndent()
                )?.trim('"')
                if (clicked != "CLICKED") {
                    webView.loadUrl(targetUrl)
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
                val cleaned = stripTemporaryChatParam(currentHref).ifBlank { NEW_CHAT_URL }
                evaluateJsSuspend(
                    webView,
                    "(function(){ try { window.history && window.history.replaceState && window.history.replaceState(null, '', ${JSONObject.quote(cleaned)}); } catch (e) {} })();"
                )
                webView.loadUrl(cleaned)
                return@withContext
            }
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    var h = (window.location && window.location.hostname) ? window.location.hostname.toLowerCase() : '';
                    if (h.indexOf('aistudio.google.com') === -1) return 'SKIP';
                    if (window.location && window.location.search && window.location.search.toLowerCase().indexOf('temporary=') !== -1) {
                        try {
                            var cleanParsed = new URL(window.location.href);
                            cleanParsed.searchParams.delete('temporary');
                            window.history.replaceState(null, '', cleanParsed.pathname + cleanParsed.search + cleanParsed.hash);
                        } catch (e) {}
                    }
                    $QUERY_ALL_DEEP_JS
                    var tempBtns = queryAllDeep(
                        document,
                        'button[aria-label*="Temporary" i], [role="switch"][aria-label*="Temporary" i], button[mattooltip*="Temporary" i], ' +
                        'button[aria-label*="Private" i], button[aria-label*="Временн" i], button[aria-label*="Приват" i], ' +
                        '[class*="temporary-chat" i] button, ms-temporary-chat-toggle button, [data-test-id*="temporary" i] button'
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

    private suspend fun applyPlaygroundSettings(
        webView: WebView,
        config: PlaygroundSendConfig
    ): PlaygroundToolsStatus {
        val sysJson = JSONObject.quote(config.systemInstruction)
        val modelJson = JSONObject.quote(config.modelLabel)
        val thinkingLabelJson = JSONObject.quote(config.thinkingLevel.label)
        val useStructured = config.structuredOutputEnabled && config.useNativeStructuredOutputUi
        val wantSearch = !useStructured && config.googleSearchEnabled
        val wantUrlContext = !useStructured && config.urlContextEnabled
        val wantCodeExec = !useStructured && config.codeExecutionEnabled
        val sanitizedSchema = config.structuredOutputSchemaJson.trim()
            .replace(Regex(",\\s*\"nullable\"\\s*:\\s*(true|false)", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\"nullable\"\\s*:\\s*(true|false)\\s*,?", RegexOption.IGNORE_CASE), "")
        val schemaJson = JSONObject.quote(sanitizedSchema)
        val wantTemp = config.temporaryChat

        // Step A: Ensure temporary toggle matches wantTemp, open Run settings if hidden on mobile, and expand Tools accordion
        val panelState = withContext(Dispatchers.Main) {
            val openScript = """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    var openedDrawer = false;
                    var tempBtns = queryAllDeep(
                        document,
                        'button[aria-label*="Temporary" i], [role="switch"][aria-label*="Temporary" i], button[mattooltip*="Temporary" i], button[aria-label*="Private" i], button[aria-label*="Временн" i], button[aria-label*="Приват" i], [class*="temporary-chat" i] button, ms-temporary-chat-toggle button'
                    );
                    if ($wantTemp && window.location && window.location.href && window.location.href.indexOf('temporary=true') === -1) {
                        for (var t = 0; t < tempBtns.length; t++) {
                            var tb = tempBtns[t];
                            var checked = tb.getAttribute('aria-pressed') === 'true' || tb.getAttribute('aria-checked') === 'true' || tb.getAttribute('aria-selected') === 'true';
                            if (!checked) { try { tb.click(); } catch (e) {} break; }
                        }
                    } else if (!$wantTemp) {
                        for (var t2 = 0; t2 < tempBtns.length; t2++) {
                            var tb2 = tempBtns[t2];
                            var t2Aria = (tb2.getAttribute('aria-label') || tb2.getAttribute('mattooltip') || '').toLowerCase();
                            var t2Cls = (tb2.className || '').toString().toLowerCase();
                            var checked2 = tb2.getAttribute('aria-pressed') === 'true' ||
                                tb2.getAttribute('aria-checked') === 'true' ||
                                tb2.getAttribute('aria-selected') === 'true' ||
                                /\b(active|selected|checked|enabled|toggled|on)\b/.test(t2Cls) ||
                                t2Aria.indexOf('disable') !== -1 ||
                                t2Aria.indexOf('turn off') !== -1 ||
                                t2Aria.indexOf('exit') !== -1;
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
                    var toolsToggles = queryAllDeep(document, 'mat-expansion-panel-header, button[aria-expanded], [role="button"][aria-expanded]');
                    for (var ti = 0; ti < toolsToggles.length; ti++) {
                        var tt = toolsToggles[ti];
                        var tTxt = (tt.innerText || tt.textContent || tt.getAttribute('aria-label') || '').trim().toLowerCase();
                        if ((tTxt === 'tools' || tTxt.indexOf('tools') === 0 || tTxt.indexOf('инструмент') === 0) &&
                            tt.getAttribute('aria-expanded') === 'false') {
                            try { tt.click(); } catch (e) {}
                        }
                    }
                    return openedDrawer ? 'OPENED' : 'ALREADY';
                })();
            """.trimIndent()
            evaluateJsSuspend(webView, openScript)?.trim('"').orEmpty()
        }

        if (panelState == "OPENED") {
            delay(320L)
        } else {
            delay(100L)
        }

        // Step B: Configure System Instructions, Thinking Level, Tools (Google Search / URL Context / Code Execution) & Structured Output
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

                    // Ensure Tools accordion inside drawer is expanded if it just became visible
                    var toolsToggles = queryAllDeep(document, 'mat-expansion-panel-header, button[aria-expanded], [role="button"][aria-expanded]');
                    for (var ti = 0; ti < toolsToggles.length; ti++) {
                        var tt = toolsToggles[ti];
                        var tTxt = (tt.innerText || tt.textContent || tt.getAttribute('aria-label') || '').trim().toLowerCase();
                        if ((tTxt === 'tools' || tTxt.indexOf('tools') === 0 || tTxt.indexOf('инструмент') === 0) &&
                            tt.getAttribute('aria-expanded') === 'false') {
                            try { tt.click(); } catch (e) {}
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

                    function isSwitchDisabled(sw) {
                        if (!sw) return true;
                        if (sw.disabled || sw.getAttribute('aria-disabled') === 'true') return true;
                        var cls = (sw.className || '').toString().toLowerCase();
                        return cls.indexOf('disabled') !== -1;
                    }

                    // Toggle Structured Output & Tools (Grounding with Google Search / URL Context / Code Execution)
                    var needEditSchema = false;
                    var googleSearchApplied = false;
                    var urlContextApplied = false;
                    var codeExecutionApplied = false;
                    var switches = queryAllDeep(document, 'button[role="switch"], [role="switch"]');
                    for (var k = 0; k < switches.length; k++) {
                        var sw = switches[k];
                        var rowTxt = (sw.closest && sw.closest('div, section, mat-slide-toggle, .tool-item, [class*="setting" i], [class*="toggle" i]'))
                            ? sw.closest('div, section, mat-slide-toggle, .tool-item, [class*="setting" i], [class*="toggle" i]').innerText
                            : ((sw.parentElement && sw.parentElement.innerText) || '');
                        var label = ((sw.getAttribute('aria-label') || '') + ' ' + (rowTxt || '')).toLowerCase();
                        var checked = sw.getAttribute('aria-checked') === 'true' || sw.getAttribute('aria-pressed') === 'true';
                        var disabled = isSwitchDisabled(sw);

                        if (label.indexOf('structured output') !== -1) {
                            if (!disabled && checked !== $useStructured) {
                                try { sw.click(); } catch (e) {}
                            }
                            if ($useStructured && !disabled) {
                                needEditSchema = true;
                            }
                        } else if (label.indexOf('grounding') !== -1 || label.indexOf('google search') !== -1 || label.indexOf('search with google') !== -1) {
                            if (!disabled) {
                                if (checked !== $wantSearch) {
                                    try { sw.click(); checked = !checked; } catch (e) {}
                                }
                                if (checked && $wantSearch) googleSearchApplied = true;
                            }
                        } else if (label.indexOf('url context') !== -1 || label.indexOf('browse the url') !== -1) {
                            if (!disabled) {
                                if (checked !== $wantUrlContext) {
                                    try { sw.click(); checked = !checked; } catch (e) {}
                                }
                                if (checked && $wantUrlContext) urlContextApplied = true;
                            }
                        } else if (label.indexOf('code execution') !== -1) {
                            if (!disabled) {
                                if (checked !== $wantCodeExec) {
                                    try { sw.click(); checked = !checked; } catch (e) {}
                                }
                                if (checked && $wantCodeExec) codeExecutionApplied = true;
                            }
                        } else if ($useStructured && checked && !disabled && label.indexOf('function calling') !== -1) {
                            try { sw.click(); } catch (e) {}
                        }
                    }

                    // Select model option trigger if dropdown is visible and shows a different model
                    var wantModel = $modelJson.toLowerCase().trim();
                    var wantTokens = wantModel.split(/\s+/).filter(function(tok) { return tok.length > 0; });
                    function matchesWantedModel(textLower) {
                        if (!textLower || !wantModel) return false;
                        if (textLower.indexOf(wantModel) !== -1) return true;
                        if (wantModel.indexOf('live') !== -1 && textLower.indexOf('live') !== -1) {
                            if (wantModel.indexOf('3.8') !== -1 && textLower.indexOf('3.8') !== -1) return true;
                            if (wantModel.indexOf('3.8') === -1) return true;
                        }
                        if (wantTokens.length === 0) return false;
                        for (var wt = 0; wt < wantTokens.length; wt++) {
                            if (textLower.indexOf(wantTokens[wt]) === -1) return false;
                        }
                        return true;
                    }
                    var modelTriggers = queryAllDeep(document, 'ms-model-selector button, button[aria-label*="model" i], [class*="model-selector" i] button, ms-model-selector');
                    var openedModelPicker = false;
                    for (var m = 0; m < modelTriggers.length; m++) {
                        var mt = modelTriggers[m];
                        var mr = mt.getBoundingClientRect();
                        if (mr.width < 12 || mr.height < 12) continue;
                        var cur = (mt.innerText || mt.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                        if (cur && !matchesWantedModel(cur)) {
                            try { mt.click(); openedModelPicker = true; } catch (e) {}
                            break;
                        }
                    }
                    return JSON.stringify({
                        needEditSchema: needEditSchema,
                        openedModelPicker: openedModelPicker,
                        googleSearchApplied: googleSearchApplied,
                        urlContextApplied: urlContextApplied,
                        codeExecutionApplied: codeExecutionApplied
                    });
                })();
            """.trimIndent()
            evaluateJsSuspend(webView, applyScript).orEmpty()
        }

        // If model picker opened, click matching option for config.modelLabel
        if (settingsResult.contains("\"openedModelPicker\":true")) {
            delay(260L)
            withContext(Dispatchers.Main) {
                evaluateJsSuspend(
                    webView,
                    """
                    (function() {
                        $QUERY_ALL_DEEP_JS
                        var wantModel = $modelJson.toLowerCase().trim();
                        var wantTokens = wantModel.split(/\s+/).filter(function(tok) { return tok.length > 0; });
                        function matchesOption(txt) {
                            if (!txt || !wantModel) return false;
                            if (txt.indexOf(wantModel) !== -1) return true;
                            if (wantModel.indexOf('live') !== -1 && txt.indexOf('live') !== -1) {
                                if (wantModel.indexOf('3.8') === -1 || txt.indexOf('3.8') !== -1) return true;
                            }
                            if (wantTokens.length === 0) return false;
                            for (var wt = 0; wt < wantTokens.length; wt++) {
                                if (txt.indexOf(wantTokens[wt]) === -1) return false;
                            }
                            return true;
                        }
                        var opts = queryAllDeep(document, 'mat-option, [role="option"], [role="menuitem"], .model-option, ms-model-option, button[class*="model" i]');
                        for (var i = 0; i < opts.length; i++) {
                            var txt = (opts[i].innerText || opts[i].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                            if (matchesOption(txt)) {
                                try { opts[i].click(); } catch (e) {}
                                return 'MODEL_SELECTED';
                            }
                        }
                        // Fallback: match primary key token (e.g. "flash", "hydrogen", or "live") if minor version label differs
                        var keyToken = wantModel.indexOf('live') !== -1
                            ? 'live'
                            : (wantTokens.length > 1 ? wantTokens[wantTokens.length - 1] : wantModel);
                        for (var j = 0; j < opts.length; j++) {
                            var txt2 = (opts[j].innerText || opts[j].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                            if (keyToken && txt2.indexOf(keyToken) !== -1 && (wantModel.indexOf('3.8') === -1 || txt2.indexOf('lite') === -1)) {
                                try { opts[j].click(); } catch (e) {}
                                return 'MODEL_SELECTED_FALLBACK';
                            }
                        }
                        return 'MODEL_NOT_FOUND';
                    })();
                    """.trimIndent()
                )
            }
            delay(200L)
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

        return parseToolsStatusJson(settingsResult)
    }

    suspend fun inspectToolsAvailability(
        webView: WebView,
        config: PlaygroundSendConfig
    ): PlaygroundToolsStatus = applyPlaygroundSettings(webView, config)

    suspend fun inspectAttachmentUploadState(webView: WebView): PlaygroundUploadProbe =
        withContext(Dispatchers.Main) {
            val raw = evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    $FIND_PROMPT_INPUT_JS
                    $FIND_RUN_BUTTON_JS
                    var inp = findPromptInput();
                    var root = (inp && inp.closest)
                        ? (inp.closest('ms-prompt-input-wrapper, ms-composer, ms-chunk-editor, footer, form') || inp.parentElement)
                        : null;
                    if (!root) {
                        var wrappers = queryAllDeep(document, 'ms-prompt-input-wrapper, ms-composer, footer');
                        for (var w = 0; w < wrappers.length; w++) {
                            if (!wrappers[w].closest || !wrappers[w].closest('ms-chat-turn, ms-system-instructions')) {
                                root = wrappers[w];
                                break;
                            }
                        }
                    }
                    if (!root) root = document;

                    var spinnerNodes = queryAllDeep(
                        root,
                        'mat-spinner, mat-progress-spinner, mat-progress-bar, [role="progressbar"], ' +
                        '.mdc-circular-progress, .mdc-linear-progress, [aria-busy="true"], [class*="uploading" i]'
                    );
                    var spinnerCount = 0;
                    for (var s = 0; s < spinnerNodes.length; s++) {
                        var sn = spinnerNodes[s];
                        if (sn.closest && sn.closest('ms-chat-turn, ms-run-button')) continue;
                        var sr = sn.getBoundingClientRect();
                        if (sr.width > 2 && sr.height > 2) spinnerCount++;
                    }

                    var chipNodes = queryAllDeep(
                        root,
                        'img, video, ms-media-thumbnail, ms-image-chunk, ms-video-chunk, ms-audio-chunk, ' +
                        '[class*="attachment" i], [class*="file-chip" i], [class*="media-chip" i], ' +
                        'button[aria-label*="Remove" i], button[aria-label*="Delete" i]'
                    );
                    var chipCount = 0;
                    for (var c = 0; c < chipNodes.length; c++) {
                        var cn = chipNodes[c];
                        if (cn.closest && cn.closest('ms-chat-turn, ms-run-button, ms-system-instructions')) continue;
                        if (cn.closest && cn.closest('button[aria-label*="Run" i]')) continue;
                        var cr = cn.getBoundingClientRect();
                        if (cr.width > 6 && cr.height > 6) chipCount++;
                    }

                    var runEnabled = isRunButtonEnabled(findRunButton());
                    var alertNodes = queryAllDeep(
                        document,
                        'mat-snack-bar-container, .mdc-snackbar__label, .mat-mdc-snack-bar-label, ' +
                        '[role="alert"], .error-container, [class*="error-message" i], [class*="error-banner" i]'
                    );
                    var errText = '';
                    for (var a = 0; a < alertNodes.length; a++) {
                        var an = alertNodes[a];
                        var ar = an.getBoundingClientRect ? an.getBoundingClientRect() : null;
                        if (!ar || ar.width <= 4 || ar.height <= 4) continue;
                        var rawAlert = (an.innerText || an.textContent || '').trim();
                        rawAlert = rawAlert
                            .replace(/^(?:error|warning|info|close|clear)\s+/i, '')
                            .replace(/\s+(?:close|dismiss|x)$/i, '')
                            .trim();
                        if (rawAlert.length > 0 && (
                            /safety|polic|prohibit|violat|harmful|inappropriate|cannot process|different image|unsupported|too large|exceeded\s*rate\s*limit|rate[\s_-]*limit|too many requests|resource exhausted|quota|\b429\b|политик|безопасн|наруш|лимит/i.test(rawAlert) ||
                            (an.closest && an.closest('mat-snack-bar-container')) ||
                            an.getAttribute('role') === 'alert'
                        )) {
                            errText = rawAlert;
                            break;
                        }
                    }

                    var status = errText ? 'ERROR' : (spinnerCount > 0 ? 'UPLOADING' : (chipCount > 0 ? 'READY' : 'EMPTY'));
                    return JSON.stringify({
                        status: status,
                        chipCount: chipCount,
                        spinnerCount: spinnerCount,
                        runEnabled: runEnabled,
                        errorText: errText
                    });
                })();
                """.trimIndent()
            )
            parseUploadProbeJson(raw)
        }

    suspend fun clearComposerAttachments(webView: WebView, dismissAlerts: Boolean = true) {
        withContext(Dispatchers.Main) {
            val shouldDismiss = if (dismissAlerts) "true" else "false"
            evaluateJsSuspend(
                webView,
                """
                (function() {
                    $QUERY_ALL_DEEP_JS
                    $FIND_PROMPT_INPUT_JS
                    var inp = findPromptInput();
                    var root = (inp && inp.closest)
                        ? (inp.closest('ms-prompt-input-wrapper, ms-composer, ms-chunk-editor, footer, form') || document)
                        : document;
                    var btns = queryAllDeep(
                        root,
                        'button[aria-label*="Remove" i], button[aria-label*="Delete" i], button[aria-label*="Удалить" i], ' +
                        'button[aria-label*="Close" i], button[aria-label*="Cancel" i], ' +
                        '[class*="attachment" i] button, [class*="file-chip" i] button, [class*="media-chip" i] button, ms-media-thumbnail button'
                    );
                    var clicked = 0;
                    for (var i = 0; i < btns.length; i++) {
                        var b = btns[i];
                        if (b.closest && b.closest('ms-chat-turn, ms-system-instructions, ms-run-button')) continue;
                        try { b.click(); clicked++; } catch (e) {}
                    }
                    if (clicked === 0) {
                        var allBtns = queryAllDeep(root, 'button');
                        for (var j = 0; j < allBtns.length; j++) {
                            var ab = allBtns[j];
                            if (ab.closest && ab.closest('ms-chat-turn, ms-system-instructions, ms-run-button')) continue;
                            var iconTxt = '';
                            var icons = queryAllDeep(ab, 'mat-icon');
                            for (var ic = 0; ic < icons.length; ic++) {
                                iconTxt += ' ' + ((icons[ic].textContent || '').trim().toLowerCase());
                            }
                            if (/\b(close|cancel|delete|clear)\b/.test(iconTxt)) {
                                try { ab.click(); clicked++; } catch (e) {}
                            }
                        }
                    }
                    if ($shouldDismiss) {
                        var alertBtns = queryAllDeep(document, 'mat-snack-bar-container button, [role="alert"] button, [class*="error-banner" i] button');
                        for (var k = 0; k < alertBtns.length; k++) {
                            try { alertBtns[k].click(); } catch (e) {}
                        }
                    }
                    return 'CLEARED:' + clicked;
                })();
                """.trimIndent()
            )
        }
    }

    suspend fun attachFilesAndWait(
        webView: WebView,
        attachments: List<ChatAttachment>,
        timeoutMs: Long = 120_000L,
        onProgress: ((PlaygroundUploadProbe) -> Unit)? = null
    ): Boolean = attachFilesAndWaitWithResult(
        webView = webView,
        attachments = attachments,
        timeoutMs = timeoutMs,
        onProgress = onProgress
    ).success

    suspend fun attachFilesAndWaitWithResult(
        webView: WebView,
        attachments: List<ChatAttachment>,
        timeoutMs: Long = 120_000L,
        onProgress: ((PlaygroundUploadProbe) -> Unit)? = null
    ): PlaygroundUploadResult {
        if (attachments.isEmpty()) return PlaygroundUploadResult(success = true)
        val encodedFiles = encodeAttachmentsBase64(attachments)
        if (encodedFiles.isEmpty()) return PlaygroundUploadResult(success = false)

        // Reset JS upload staging buffer cleanly
        withContext(Dispatchers.Main) {
            evaluateJsSuspend(webView, "(function(){ window.__studioUploadItems = []; return 'OK'; })();")
        }

        // Stream Base64 chunks safely (avoids Android evaluateJavascript Binder size limits on large videos)
        val chunkSize = 200_000
        for ((idx, item) in encodedFiles.withIndex()) {
            val nameJson = JSONObject.quote(item.first)
            val mimeJson = JSONObject.quote(item.second)
            val b64 = item.third
            withContext(Dispatchers.Main) {
                evaluateJsSuspend(
                    webView,
                    "(function(){ window.__studioUploadItems[$idx] = { name: $nameJson, mime: $mimeJson, parts: [] }; return 'INIT'; })();"
                )
            }
            var offset = 0
            while (offset < b64.length) {
                val end = minOf(offset + chunkSize, b64.length)
                val partJson = JSONObject.quote(b64.substring(offset, end))
                withContext(Dispatchers.Main) {
                    evaluateJsSuspend(
                        webView,
                        "(function(){ if (window.__studioUploadItems[$idx]) window.__studioUploadItems[$idx].parts.push($partJson); return 'CHUNK'; })();"
                    )
                }
                offset = end
            }
        }

        val attachStatus = withContext(Dispatchers.Main) {
            val attachJs = """
                (function() {
                    try {
                        $QUERY_ALL_DEEP_JS
                        $FIND_PROMPT_INPUT_JS
                        var items = window.__studioUploadItems || [];
                        if (!items.length) return 'EMPTY';
                        var dt = new DataTransfer();
                        for (var i = 0; i < items.length; i++) {
                            var it = items[i];
                            var byteArrays = [];
                            for (var p = 0; p < it.parts.length; p++) {
                                var bin = atob(it.parts[p]);
                                var len = bin.length;
                                var bytes = new Uint8Array(len);
                                for (var b = 0; b < len; b++) bytes[b] = bin.charCodeAt(b);
                                byteArrays.push(bytes);
                            }
                            var blob = new Blob(byteArrays, { type: it.mime || 'application/octet-stream' });
                            var file = new File([blob], it.name || ('file_' + i), { type: it.mime || 'application/octet-stream' });
                            dt.items.add(file);
                        }
                        window.__studioUploadItems = [];

                        var inp = findPromptInput();
                        var composerRoot = (inp && inp.closest)
                            ? (inp.closest('ms-prompt-input-wrapper, ms-composer, ms-chunk-editor, footer, form') || inp.parentElement)
                            : null;

                        var scopedFileInputs = composerRoot ? queryAllDeep(composerRoot, 'input[type="file"]') : [];
                        var allFileInputs = scopedFileInputs.length > 0
                            ? scopedFileInputs
                            : queryAllDeep(document, 'input[type="file"]');

                        for (var f = 0; f < allFileInputs.length; f++) {
                            var fi = allFileInputs[f];
                            if (fi.closest && fi.closest('ms-system-instructions, ms-chat-turn')) continue;
                            try {
                                fi.files = dt.files;
                                fi.dispatchEvent(new Event('change', { bubbles: true }));
                                fi.dispatchEvent(new Event('input', { bubbles: true }));
                                return 'INPUT_ATTACHED';
                            } catch (e) {}
                        }

                        if (inp) {
                            inp.focus();
                            try {
                                var pasteEvt = new ClipboardEvent('paste', {
                                    bubbles: true,
                                    cancelable: true,
                                    clipboardData: dt
                                });
                                inp.dispatchEvent(pasteEvt);
                            } catch (e1) {}
                            try {
                                var dropTarget = composerRoot || inp;
                                var dropEvt = new DragEvent('drop', {
                                    bubbles: true,
                                    cancelable: true,
                                    dataTransfer: dt
                                });
                                dropTarget.dispatchEvent(dropEvt);
                            } catch (e2) {}
                            return 'PASTED';
                        }
                        return 'NO_TARGET';
                    } catch (e) {
                        window.__studioUploadItems = [];
                        return 'ERR:' + e.message;
                    }
                })();
            """.trimIndent()
            evaluateJsSuspend(webView, attachJs)?.trim('"').orEmpty()
        }

        if (attachStatus != "INPUT_ATTACHED" && attachStatus != "PASTED") {
            return PlaygroundUploadResult(success = false, errorText = attachStatus)
        }

        return awaitAttachmentsUploadedWithResult(
            webView = webView,
            expectedCount = encodedFiles.size,
            timeoutMs = timeoutMs,
            onProgress = onProgress
        )
    }

    suspend fun awaitAttachmentsUploaded(
        webView: WebView,
        expectedCount: Int = 1,
        timeoutMs: Long = 120_000L,
        onProgress: ((PlaygroundUploadProbe) -> Unit)? = null
    ): Boolean = awaitAttachmentsUploadedWithResult(
        webView = webView,
        expectedCount = expectedCount,
        timeoutMs = timeoutMs,
        onProgress = onProgress
    ).success

    suspend fun awaitAttachmentsUploadedWithResult(
        webView: WebView,
        expectedCount: Int = 1,
        timeoutMs: Long = 120_000L,
        onProgress: ((PlaygroundUploadProbe) -> Unit)? = null
    ): PlaygroundUploadResult {
        val deadline = System.currentTimeMillis() + timeoutMs
        var stableReadyTicks = 0
        var emptyTicks = 0

        while (System.currentTimeMillis() < deadline) {
            delay(320L)
            val probe = inspectAttachmentUploadState(webView)
            onProgress?.invoke(probe)
            if (!probe.errorText.isNullOrBlank()) {
                clearComposerAttachments(webView, dismissAlerts = true)
                return PlaygroundUploadResult(success = false, errorText = probe.errorText)
            }
            when {
                probe.spinnerCount > 0 -> {
                    stableReadyTicks = 0
                    emptyTicks = 0
                }
                probe.chipCount > 0 -> {
                    emptyTicks = 0
                    val enoughChips = probe.chipCount >= expectedCount || expectedCount <= 1
                    if (enoughChips && (probe.runEnabled || stableReadyTicks >= 2)) {
                        stableReadyTicks++
                        if (stableReadyTicks >= 2) {
                            delay(160L)
                            return PlaygroundUploadResult(success = true)
                        }
                    } else {
                        stableReadyTicks++
                    }
                }
                else -> {
                    stableReadyTicks = 0
                    emptyTicks++
                    if (emptyTicks >= 16) {
                        return PlaygroundUploadResult(success = false)
                    }
                }
            }
        }
        val finalProbe = inspectAttachmentUploadState(webView)
        if (!finalProbe.errorText.isNullOrBlank()) {
            clearComposerAttachments(webView, dismissAlerts = true)
            return PlaygroundUploadResult(success = false, errorText = finalProbe.errorText)
        }
        return PlaygroundUploadResult(
            success = finalProbe.spinnerCount == 0 && finalProbe.chipCount > 0,
            errorText = finalProbe.errorText
        )
    }

    suspend fun sendPrompt(
        webView: WebView,
        config: PlaygroundSendConfig,
        onStatusNotice: ((String) -> Unit)? = null
    ): PlaygroundSendResult {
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

        // 1. Apply system instruction, model, thinking level, Tools & Structured Output safely
        val toolsStatus = applyPlaygroundSettings(webView, config)

        // 2. Ensure attachments match config cleanly (clear ghost attachments on text-only turns to prevent safety-policy leaks)
        if (config.attachments.isNotEmpty()) {
            val probe = if (config.attachmentsAlreadyUploaded) {
                inspectAttachmentUploadState(webView)
            } else {
                PlaygroundUploadProbe()
            }
            if (!probe.errorText.isNullOrBlank()) {
                clearComposerAttachments(webView, dismissAlerts = true)
                val status = if (com.example.data.TaskAgentProtocol.isImageSafetyPolicyError(probe.errorText)) {
                    "IMAGE_SAFETY_ERROR"
                } else {
                    "UPLOAD_ERROR"
                }
                return PlaygroundSendResult(
                    sent = false,
                    status = status,
                    beforeTurnCount = beforeReadiness.turnCount,
                    message = probe.errorText,
                    toolsStatus = toolsStatus
                )
            }
            val uploadResult = when {
                config.attachmentsAlreadyUploaded && probe.spinnerCount == 0 && probe.chipCount > 0 ->
                    PlaygroundUploadResult(success = true)
                config.attachmentsAlreadyUploaded && probe.spinnerCount > 0 -> {
                    onStatusNotice?.invoke("Фото и видео ещё загружаются на сайт AI Studio — отправлю автоматически…")
                    awaitAttachmentsUploadedWithResult(webView, config.attachments.size, timeoutMs = 120_000L)
                }
                else -> {
                    clearComposerAttachments(webView, dismissAlerts = true)
                    onStatusNotice?.invoke("Загрузка вложений на сайт AI Studio…")
                    attachFilesAndWaitWithResult(webView, config.attachments, timeoutMs = 120_000L)
                }
            }
            if (!uploadResult.success && !uploadResult.errorText.isNullOrBlank()) {
                clearComposerAttachments(webView, dismissAlerts = true)
                val status = if (uploadResult.isSafetyPolicyError) "IMAGE_SAFETY_ERROR" else "UPLOAD_ERROR"
                return PlaygroundSendResult(
                    sent = false,
                    status = status,
                    beforeTurnCount = beforeReadiness.turnCount,
                    message = uploadResult.errorText,
                    toolsStatus = toolsStatus
                )
            }
        } else {
            val probe = inspectAttachmentUploadState(webView)
            if (probe.chipCount > 0 || probe.spinnerCount > 0 || !probe.errorText.isNullOrBlank()) {
                clearComposerAttachments(webView, dismissAlerts = true)
                delay(150L)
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
                message = "Не найдено поле ввода в AI Studio Playground.",
                toolsStatus = toolsStatus
            )
        }
        val beforeTurns = fillResult.beforeTurnCount

        // 5. Wait for Angular to enable the Run button (allowing extra time if media is still settling) and click it
        var clickedRun = false
        val maxRunAttempts = if (config.attachments.isNotEmpty()) 50 else 24
        for (attempt in 0 until maxRunAttempts) {
            delay(if (attempt < 15) 140L else 240L)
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
                beforeTurnCount = beforeTurns,
                toolsStatus = toolsStatus
            )
            verifyStatus == "FALLBACK_SENT" -> PlaygroundSendResult(
                sent = true,
                status = "SENT_KEY",
                beforeTurnCount = beforeTurns,
                toolsStatus = toolsStatus
            )
            else -> {
                val postProbe = inspectAttachmentUploadState(webView)
                if (!postProbe.errorText.isNullOrBlank()) {
                    clearComposerAttachments(webView, dismissAlerts = true)
                    val errStatus = if (com.example.data.TaskAgentProtocol.isImageSafetyPolicyError(postProbe.errorText)) {
                        "IMAGE_SAFETY_ERROR"
                    } else {
                        "UPLOAD_ERROR"
                    }
                    PlaygroundSendResult(
                        sent = false,
                        status = errStatus,
                        beforeTurnCount = beforeTurns,
                        message = postProbe.errorText,
                        toolsStatus = toolsStatus
                    )
                } else {
                    PlaygroundSendResult(
                        sent = false,
                        status = "RUN_BUTTON_DISABLED",
                        beforeTurnCount = beforeTurns,
                        message = "Кнопка Run в AI Studio Playground осталась неактивной — проверьте вкладку AI Studio.",
                        toolsStatus = toolsStatus
                    )
                }
            }
        }
    }

    suspend fun pollTurn(webView: WebView, beforeTurnCount: Int): PlaygroundPollSnapshot =
        withContext(Dispatchers.Main) {
            val raw = evaluateJsSuspend(webView, buildPollScript(beforeTurnCount))
            parsePollSnapshotJson(raw)
        }

    private suspend fun encodeAttachmentsBase64(
        attachments: List<ChatAttachment>
    ): List<Triple<String, String, String>> = withContext(Dispatchers.IO) {
        attachments.mapNotNull { att ->
            val b64 = if (att.base64Data.isNotBlank()) {
                att.base64Data
            } else {
                att.localPath?.let { path ->
                    runCatching {
                        val file = File(path)
                        if (!file.exists() || file.length() <= 0L) "" else {
                            Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                        }
                    }.getOrNull()
                }.orEmpty()
            }
            if (b64.isNotBlank()) Triple(att.fileName, att.mimeType, b64) else null
        }
    }

    private fun parseToolsStatusJson(raw: String): PlaygroundToolsStatus {
        if (raw.isBlank() || raw == "null") return PlaygroundToolsStatus()
        return runCatching {
            val unquoted = JSONTokener(raw).nextValue() as? String ?: raw
            val obj = JSONObject(unquoted)
            PlaygroundToolsStatus(
                googleSearchApplied = obj.optBoolean("googleSearchApplied", false),
                urlContextApplied = obj.optBoolean("urlContextApplied", false),
                codeExecutionApplied = obj.optBoolean("codeExecutionApplied", false)
            )
        }.getOrDefault(PlaygroundToolsStatus())
    }

    internal fun parseUploadProbeJson(raw: String?): PlaygroundUploadProbe {
        if (raw.isNullOrBlank() || raw == "null") return PlaygroundUploadProbe()
        return runCatching {
            val unquoted = JSONTokener(raw).nextValue() as? String ?: raw
            val obj = JSONObject(unquoted)
            PlaygroundUploadProbe(
                status = obj.optString("status", "EMPTY"),
                chipCount = obj.optInt("chipCount", 0),
                spinnerCount = obj.optInt("spinnerCount", 0),
                runEnabled = obj.optBoolean("runEnabled", false),
                errorText = obj.optString("errorText").takeIf { it.isNotBlank() }
            )
        }.getOrDefault(PlaygroundUploadProbe())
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
                turnCount = obj.optInt("turnCount", 0),
                accountEmail = obj.optString("accountEmail")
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
            val queriesArr = obj.optJSONArray("searchQueries")
            val searchQueries = mutableListOf<String>()
            if (queriesArr != null) {
                for (q in 0 until queriesArr.length()) {
                    val qTxt = queriesArr.optString(q).trim()
                    if (qTxt.isNotBlank()) searchQueries += qTxt
                }
            }
            val imagesArr = obj.optJSONArray("images")
            val outputImages = mutableListOf<PlaygroundExtractedImage>()
            if (imagesArr != null) {
                for (i in 0 until imagesArr.length()) {
                    val imgObj = imagesArr.optJSONObject(i) ?: continue
                    val dataUrl = imgObj.optString("dataUrl").trim()
                    val remoteUrl = imgObj.optString("remoteUrl").trim()
                    if (dataUrl.isBlank() && remoteUrl.isBlank()) continue
                    val mime = imgObj.optString("mimeType").trim().ifBlank { "image/png" }
                    val ext = when {
                        mime.contains("jpeg", ignoreCase = true) || mime.contains("jpg", ignoreCase = true) -> "jpg"
                        mime.contains("webp", ignoreCase = true) -> "webp"
                        else -> "png"
                    }
                    val fileName = imgObj.optString("fileName").trim().ifBlank { "crop_${i + 1}.$ext" }
                    outputImages += PlaygroundExtractedImage(
                        fileName = fileName,
                        mimeType = mime,
                        dataUrl = dataUrl,
                        remoteUrl = remoteUrl,
                        alt = imgObj.optString("alt").trim()
                    )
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
                sources = sources,
                searchQueries = searchQueries,
                outputImages = outputImages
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

            $DOM_EXTRACT_MARKDOWN_JS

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

            function isCodeExecutionHeader(el) {
                if (!el) return false;
                var txt = cleanControlText(el);
                if (!txt || txt.length > 110) return false;
                if (isThoughtHeaderButton(el)) return false;
                return /\b(code\s*execution|executable\s*code|execution\s*result|ran\s*code|python|stdout|code\s*output|tool\s*call|tool\s*result|выполнени[ея]\s*кода|результат\s*кода)\b/i.test(txt);
            }

            function findThoughtWrapper(el) {
                if (!el) return null;
                var closestWrap = el.closest
                    ? el.closest('ms-thought-chunk, ms-thinking-chunk, ms-model-thought, mat-expansion-panel, details, [class*="thought" i], [class*="thinking" i]')
                    : null;
                if (closestWrap) return closestWrap;
                if (el.nextElementSibling && (!el.nextElementSibling.closest || !el.nextElementSibling.closest('.model-prompt-container'))) {
                    var p = el.parentElement;
                    if (p && p.tagName !== 'MS-CHAT-TURN' && !p.classList.contains('model-prompt-container')) {
                        return p;
                    }
                    return el.nextElementSibling;
                }
                return null;
            }

            function hasThoughtBodyText(container) {
                if (!container) return false;
                var bodies = queryAllDeep(
                    container,
                    '.mat-expansion-panel-body, .mat-expansion-panel-content, .thought-body, ' +
                    '[class*="thought-content" i], [class*="thought-text" i], [class*="thinking-content" i], ' +
                    'ms-cmark-node, .markdown-body, .prose, p'
                );
                for (var i = 0; i < bodies.length; i++) {
                    if (bodies[i].closest && bodies[i].closest('button, mat-expansion-panel-header, summary')) continue;
                    var rect = bodies[i].getBoundingClientRect ? bodies[i].getBoundingClientRect() : null;
                    if (rect && (rect.height <= 1 || rect.width <= 1)) continue;
                    var txt = (bodies[i].innerText || bodies[i].textContent || '').trim();
                    if (txt.length > 0 && !/^(thoughts?|thinking(\s+process)?|expand to view model thoughts|размышления)$/i.test(txt)) {
                        return true;
                    }
                }
                return false;
            }

            function isThoughtToggleExpanded(btn, scope) {
                if (!btn) return false;
                var ariaExp = btn.getAttribute('aria-expanded');
                if (ariaExp === 'true') return true;
                var matPanel = btn.closest ? btn.closest('mat-expansion-panel') : null;
                if (matPanel && matPanel.classList && matPanel.classList.contains('mat-expanded')) return true;
                var detailsEl = btn.closest ? btn.closest('details') : null;
                if (detailsEl && detailsEl.open) return true;
                var icons = queryAllDeep(btn, 'mat-icon');
                var hasCollapsedIcon = false;
                for (var i = 0; i < icons.length; i++) {
                    var ic = (icons[i].textContent || '').trim().toLowerCase();
                    if (ic === 'expand_less' || ic === 'keyboard_arrow_up' || ic === 'arrow_drop_up') return true;
                    if (ic === 'expand_more' || ic === 'keyboard_arrow_down' || ic === 'chevron_right' || ic === 'arrow_right') {
                        hasCollapsedIcon = true;
                    }
                }
                var cls = (btn.className || '').toString().toLowerCase();
                if (cls.indexOf('expanded') !== -1) return true;
                if (hasCollapsedIcon) return false;
                if (ariaExp === 'false') return false;
                return hasThoughtBodyText(scope || findThoughtWrapper(btn));
            }

            function markAndClickThoughtToggle(el, scope) {
                if (!el) return false;
                if (isThoughtToggleExpanded(el, scope)) return false;
                var now = Date.now();
                var lastTs = Number(el.getAttribute('data-studio-thought-ts') || '0');
                var clicks = Number(el.getAttribute('data-studio-thought-clicks') || '0');
                if (clicks >= 4 || (lastTs > 0 && (now - lastTs) < 850)) return false;
                el.setAttribute('data-studio-thought-ts', String(now));
                el.setAttribute('data-studio-thought-clicks', String(clicks + 1));
                try { el.click(); return true; } catch (e) { return false; }
            }

            function expandThoughtToggles(turnRoot) {
                var detailsEls = queryAllDeep(turnRoot, 'details');
                for (var d = 0; d < detailsEls.length; d++) {
                    if (!detailsEls[d].open && (isThoughtHeaderButton(detailsEls[d].querySelector('summary')) ||
                        !!detailsEls[d].closest('ms-thought-chunk, ms-thinking-chunk, ms-model-thought, [class*="thought" i]'))) {
                        detailsEls[d].open = true;
                    }
                }

                var matHeaders = queryAllDeep(turnRoot, 'mat-expansion-panel-header');
                for (var i = 0; i < matHeaders.length; i++) {
                    var hdr = matHeaders[i];
                    var panel = hdr.closest ? hdr.closest('mat-expansion-panel') : null;
                    var inThought = !!(hdr.closest && hdr.closest('ms-thought-chunk, ms-thinking-chunk, ms-model-thought, [class*="thought" i], [class*="thinking" i]')) ||
                        isThoughtHeaderButton(hdr);
                    if (!inThought) continue;
                    markAndClickThoughtToggle(hdr, panel);
                }

                var toggles = queryAllDeep(turnRoot, 'button, [role="button"], summary');
                for (var j = 0; j < toggles.length; j++) {
                    var tg = toggles[j];
                    var scope = findThoughtWrapper(tg);
                    var inChunk = !!(tg.closest && tg.closest('ms-thought-chunk, ms-thinking-chunk, ms-model-thought, [class*="thought" i], [class*="thinking" i]'));
                    var hasExpAttr = tg.hasAttribute('aria-expanded');
                    var hasCollapsedIcon = false;
                    var tgIcons = queryAllDeep(tg, 'mat-icon');
                    for (var ti = 0; ti < tgIcons.length; ti++) {
                        var tic = (tgIcons[ti].textContent || '').trim().toLowerCase();
                        if (tic === 'expand_more' || tic === 'keyboard_arrow_down' || tic === 'chevron_right' || tic === 'arrow_right') {
                            hasCollapsedIcon = true;
                        }
                    }
                    if (!isThoughtHeaderButton(tg) && !(inChunk && (hasExpAttr || hasCollapsedIcon))) continue;
                    markAndClickThoughtToggle(tg, scope);
                }
            }

            function expandCodeExecutionToggles(turnRoot) {
                var detailsEls = queryAllDeep(turnRoot, 'details');
                for (var d = 0; d < detailsEls.length; d++) {
                    if (!detailsEls[d].open && (isCodeExecutionHeader(detailsEls[d].querySelector('summary')) ||
                        !!detailsEls[d].closest('ms-code-execution-chunk, ms-executable-code, ms-code-execution-result, [class*="code-execution" i]'))) {
                        detailsEls[d].open = true;
                    }
                }
                var headers = queryAllDeep(turnRoot, 'mat-expansion-panel-header, ms-code-execution-chunk button[aria-expanded], ms-executable-code button[aria-expanded], ms-code-execution-result button[aria-expanded], [class*="code-execution" i] button[aria-expanded]');
                for (var i = 0; i < headers.length; i++) {
                    var hdr = headers[i];
                    var panel = hdr.closest ? hdr.closest('mat-expansion-panel, ms-code-execution-chunk, ms-executable-code, ms-code-execution-result') : null;
                    var inCodeExec = !!(hdr.closest && hdr.closest('ms-code-execution-chunk, ms-executable-code, ms-code-execution-result, [class*="code-execution" i]'));
                    if (!inCodeExec && !isCodeExecutionHeader(hdr)) continue;
                    if (hdr.getAttribute('aria-expanded') === 'true') continue;
                    if (panel && panel.classList && panel.classList.contains('mat-expanded')) continue;
                    var now = Date.now();
                    var lastTs = Number(hdr.getAttribute('data-studio-code-ts') || '0');
                    var clicks = Number(hdr.getAttribute('data-studio-code-clicks') || '0');
                    if (clicks >= 3 || (lastTs > 0 && (now - lastTs) < 850)) continue;
                    hdr.setAttribute('data-studio-code-ts', String(now));
                    hdr.setAttribute('data-studio-code-clicks', String(clicks + 1));
                    try { hdr.click(); } catch (e) {}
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
                    queryAllDeep(turn, '.model-prompt-container, ms-thought-chunk, ms-thinking-chunk, ms-model-thought, ms-code-execution-chunk, ms-executable-code, ms-code-execution-result, ms-image-chunk, .markdown-body, .prose, ms-cmark-node').length > 0;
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
                    chatUrl: currentUrl,
                    images: []
                });
            }

            if (queryAllDeep(targetTurn, 'mat-spinner, mat-progress-spinner, [role="progressbar"]').length > 0) {
                isGenerating = true;
            }

            // Expand collapsed Thought and Code Execution toggles if needed
            expandThoughtToggles(targetTurn);
            expandCodeExecutionToggles(targetTurn);

            var turnImages = [];

            // Extract model thoughts cleanly without UI chrome/header labels
            function isThoughtChrome(node) {
                if (!node || node.nodeType !== 1) return false;
                var tag = (node.tagName || '').toUpperCase();
                if (tag === 'MAT-ICON' || tag === 'SVG' || tag === 'SCRIPT' || tag === 'STYLE' ||
                    tag === 'MAT-EXPANSION-PANEL-HEADER' || tag === 'SUMMARY') return true;
                if (tag === 'BUTTON' || (node.getAttribute('role') || '').toLowerCase() === 'button') {
                    return true;
                }
                var cls = (node.className || '').toString().toLowerCase();
                if (cls.indexOf('thought-header') !== -1 || cls.indexOf('panel-header') !== -1 ||
                    cls.indexOf('material-icons') !== -1 || cls.indexOf('material-symbols') !== -1) return true;
                return false;
            }

            var thoughtParts = [];
            var thoughtContainers = [];
            var seenThoughtNodes = [];
            function pushThoughtContainer(el) {
                if (!el) return;
                if (seenThoughtNodes.indexOf(el) !== -1) return;
                seenThoughtNodes.push(el);
                thoughtContainers.push(el);
            }

            var explicitThoughts = queryAllDeep(
                targetTurn,
                'ms-thought-chunk, ms-thinking-chunk, ms-model-thought, ' +
                '.thought-container, .thinking-panel, [class*="thought-chunk" i], [class*="thought-container" i], ' +
                '[class*="thought-wrapper" i], [class*="thought-section" i], [class*="thoughts" i]'
            );
            for (var e = 0; e < explicitThoughts.length; e++) {
                pushThoughtContainer(explicitThoughts[e]);
            }

            var panels = queryAllDeep(targetTurn, 'mat-expansion-panel');
            for (var p = 0; p < panels.length; p++) {
                var hdrEl = panels[p].querySelector('mat-expansion-panel-header');
                if (isThoughtHeaderButton(hdrEl)) {
                    pushThoughtContainer(panels[p]);
                }
            }

            if (thoughtContainers.length === 0) {
                var hdrBtns = queryAllDeep(targetTurn, 'button, [role="button"], summary');
                for (var hb = 0; hb < hdrBtns.length; hb++) {
                    if (isThoughtHeaderButton(hdrBtns[hb])) {
                        var wrap = findThoughtWrapper(hdrBtns[hb]);
                        if (wrap && wrap !== targetTurn) {
                            pushThoughtContainer(wrap);
                        }
                    }
                }
            }

            for (var c = 0; c < thoughtContainers.length; c++) {
                var tc = thoughtContainers[c];
                var parentWrap = tc.parentElement && tc.parentElement.closest
                    ? tc.parentElement.closest('ms-thought-chunk, ms-thinking-chunk, ms-model-thought, .thought-container, .thinking-panel, [class*="thought-chunk" i], [class*="thought-container" i]')
                    : null;
                if (parentWrap && seenThoughtNodes.indexOf(parentWrap) !== -1) {
                    continue;
                }
                var bodyNodes = queryAllDeep(
                    tc,
                    '.mat-expansion-panel-body, .mat-expansion-panel-content, .thought-body, ' +
                    '[class*="thought-content" i], [class*="thought-text" i], [class*="thinking-content" i], ' +
                    'ms-cmark-node, .markdown-body, .prose'
                );
                var tcText = '';
                if (bodyNodes.length > 0) {
                    var sub = [];
                    for (var b = 0; b < bodyNodes.length; b++) {
                        var bn = bodyNodes[b];
                        if (bn.parentElement && bn.parentElement.closest &&
                            bn.parentElement.closest('.mat-expansion-panel-body, .mat-expansion-panel-content, .thought-body, [class*="thought-content" i], [class*="thought-text" i], ms-cmark-node, .markdown-body, .prose')) {
                            continue;
                        }
                        var txtB = extractMarkdownFromDom(bn, isThoughtChrome, turnImages);
                        if (txtB) sub.push(txtB);
                    }
                    tcText = sub.join('\n\n').trim();
                } else {
                    tcText = extractMarkdownFromDom(tc, isThoughtChrome, turnImages);
                }
                tcText = tcText
                    .replace(/^(Thoughts?|Thinking(\s+Process)?|Expand to view model thoughts|Размышления)\s*\n*/i, '')
                    .replace(/^(?:expand_more|expand_less|keyboard_arrow_down|keyboard_arrow_up|auto_awesome)\s+/gi, '')
                    .trim();
                if (tcText) thoughtParts.push(tcText);
            }
            var thoughtText = thoughtParts.join('\n\n').trim();

            // Extract main answer from live DOM preserving Markdown, KaTeX, blockquotes, all code execution stages, and images
            function isAnswerExcluded(node) {
                if (!node || node.nodeType !== 1) return false;
                var tag = (node.tagName || '').toUpperCase();
                if (tag === 'MS-THOUGHT-CHUNK' || tag === 'MS-THINKING-CHUNK' || tag === 'MS-MODEL-THOUGHT' ||
                    tag === 'MS-GROUNDING-SOURCES' || tag === 'MS-SEARCH-ENTRY-POINT' ||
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
                if (tag === 'MAT-EXPANSION-PANEL-HEADER') {
                    if (isThoughtHeaderButton(node) || isCodeExecutionHeader(node)) return true;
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
                    cls.indexOf('author') !== -1 || cls.indexOf('timestamp') !== -1 ||
                    cls.indexOf('material-icons') !== -1 || cls.indexOf('material-symbols') !== -1) {
                    return true;
                }
                return false;
            }

            var contentSelector = '.model-prompt-container, ms-prompt-chunk, ms-text-chunk, ms-code-execution-chunk, ms-executable-code, ms-code-execution-result, ms-code-block, ms-image-chunk, [class*="code-execution" i], ms-cmark-node, .markdown-body, .prose, .turn-content';
            var contentNodes = queryAllDeep(targetTurn, contentSelector);
            var answerParts = [];
            for (var k = 0; k < contentNodes.length; k++) {
                var cn = contentNodes[k];
                if (cn.closest && cn.closest('ms-thought-chunk, ms-thinking-chunk, ms-model-thought, .thought-container, .thinking-panel')) continue;
                if (cn.parentElement && cn.parentElement.closest && cn.parentElement.closest(contentSelector)) {
                    continue;
                }
                var partTxt = extractMarkdownFromDom(cn, isAnswerExcluded, turnImages);
                if (partTxt) answerParts.push(partTxt);
            }
            var answerText = (answerParts.length > 0 ? answerParts.join('\n\n') : extractMarkdownFromDom(targetTurn, isAnswerExcluded, turnImages))
                .replace(/^\s*Model(?:\s*[•·]\s*\d{1,2}:\d{2}(?:\s*[AP]M)?)?\s*\n*/i, '')
                .replace(/^\s*[•·]\s*\d{1,2}:\d{2}(?:\s*[AP]M)?\s*\n*/i, '')
                .trim();

            // Extract turn or global error/rate-limit banners & snackbars cleanly
            var errNodes = queryAllDeep(targetTurn, '.error-container, [class*="error-message" i], [class*="error-banner" i], [role="alert"]');
            var errorText = '';
            for (var en = 0; en < errNodes.length; en++) {
                var rawTurnErr = extractMarkdownFromDom(errNodes[en], isAnswerExcluded, null)
                    .replace(/^(?:error|warning|info|close|clear)\s+/i, '')
                    .replace(/\s+(?:close|dismiss|x)$/i, '')
                    .trim();
                if (rawTurnErr) { errorText = rawTurnErr; break; }
            }
            if (!errorText) {
                var globalErrs = queryAllDeep(
                    document,
                    'mat-snack-bar-container, .mdc-snackbar__label, .mat-mdc-snack-bar-label, ' +
                    '[role="alert"], .error-container, [class*="error-banner" i], [class*="rate-limit" i]'
                );
                for (var ge = 0; ge < globalErrs.length; ge++) {
                    var gNode = globalErrs[ge];
                    var gRect = gNode.getBoundingClientRect ? gNode.getBoundingClientRect() : null;
                    if (!gRect || gRect.width <= 4 || gRect.height <= 4) continue;
                    var rawGlobalErr = (gNode.innerText || gNode.textContent || '')
                        .replace(/^(?:error|warning|info|close|clear)\s+/i, '')
                        .replace(/\s+(?:close|dismiss|x)$/i, '')
                        .trim();
                    if (rawGlobalErr && (
                        /exceeded\s*rate\s*limit|rate[\s_-]*limit|too many requests|resource exhausted|quota|internal error|safety|polic|\b429\b|лимит/i.test(rawGlobalErr) ||
                        (gNode.closest && gNode.closest('mat-snack-bar-container')) ||
                        gNode.getAttribute('role') === 'alert'
                    )) {
                        errorText = rawGlobalErr;
                        break;
                    }
                }
            }

            // Grounding sources & search queries (deduplicated)
            var sources = [];
            var seenHref = {};
            var srcLinks = queryAllDeep(
                targetTurn,
                'ms-grounding-sources a[href^="http"], .grounding-sources a[href^="http"], ' +
                '[class*="url-context" i] a[href^="http"], [class*="citation" i] a[href^="http"], ' +
                'a[class*="source" i][href^="http"]'
            );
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
            var searchQueries = [];
            var qNodes = queryAllDeep(targetTurn, 'ms-search-entry-point a, [class*="search-chip" i], [class*="search-query" i]');
            for (var q = 0; q < qNodes.length; q++) {
                var qTxt = (qNodes[q].innerText || qNodes[q].textContent || '').trim();
                if (qTxt && qTxt.length >= 2 && qTxt.length <= 120 && searchQueries.indexOf(qTxt) === -1) {
                    searchQueries.push(qTxt);
                }
            }

            return JSON.stringify({
                status: errorText && !answerText ? 'ERROR' : (isGenerating ? 'STREAMING' : 'DONE'),
                thoughtText: thoughtText,
                answerText: answerText,
                isGenerating: isGenerating,
                errorText: errorText,
                turnCount: turns.length,
                chatUrl: currentUrl,
                sources: sources,
                searchQueries: searchQueries,
                images: turnImages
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

    internal const val DOM_EXTRACT_MARKDOWN_JS = """
        function hasClassToken(el, re) {
            if (!el) return false;
            var cls = (el.className || '').toString();
            return re.test(cls);
        }

        function isMathContainer(node) {
            if (!node || node.nodeType !== 1) return false;
            var tag = (node.tagName || '').toUpperCase();
            if (tag === 'MS-KATEX' || tag === 'MS-MATH' || tag === 'MATH' || tag === 'MJX-CONTAINER') return true;
            if (hasClassToken(node, /(?:^|\s)(?:katex|katex-display|math-display|math-inline|ms-katex|mjx-container|mjx-chtml)(?:\s|$)/i)) {
                return true;
            }
            return false;
        }

        function extractMathMarkdown(node) {
            if (!node || node.nodeType !== 1) return '';
            var tag = (node.tagName || '').toUpperCase();
            var cls = (node.className || '').toString().toLowerCase();

            var annList = queryAllDeep(node, 'annotation[encoding*="tex" i], annotation, script[type*="math/tex" i]');
            var tex = '';
            for (var a = 0; a < annList.length; a++) {
                var cand = (annList[a].textContent || '').trim();
                if (cand) { tex = cand; break; }
            }
            if (!tex) {
                tex = (
                    node.getAttribute('data-tex') ||
                    node.getAttribute('data-latex') ||
                    node.getAttribute('tex') ||
                    node.getAttribute('latex') ||
                    ''
                ).trim();
            }
            if (!tex) {
                var htmlEls = queryAllDeep(node, '.katex-html');
                if (htmlEls.length > 0) {
                    tex = (htmlEls[0].innerText || htmlEls[0].textContent || '').replace(/\s+/g, ' ').trim();
                } else {
                    var mathmlEls = queryAllDeep(node, '.katex-mathml mrow, mrow');
                    if (mathmlEls.length > 0) {
                        tex = (mathmlEls[0].textContent || '').replace(/\s+/g, ' ').trim();
                    } else {
                        var cloned = node.cloneNode(true);
                        var badAnn = cloned.querySelectorAll ? cloned.querySelectorAll('annotation, .katex-mathml') : [];
                        for (var b = 0; b < badAnn.length; b++) {
                            if (badAnn[b].parentNode) badAnn[b].parentNode.removeChild(badAnn[b]);
                        }
                        tex = (cloned.innerText || cloned.textContent || '').replace(/\s+/g, ' ').trim();
                    }
                }
                return tex;
            }

            // Strip any accidental outer delimiters from annotation
            if (tex.length >= 4 && tex.slice(0, 2) === '\$\$' && tex.slice(-2) === '\$\$') {
                tex = tex.slice(2, -2).trim();
            } else if (tex.length >= 4 && tex.slice(0, 2) === '\\[' && tex.slice(-2) === '\\]') {
                tex = tex.slice(2, -2).trim();
            } else if (tex.length >= 4 && tex.slice(0, 2) === '\\(' && tex.slice(-2) === '\\)') {
                tex = tex.slice(2, -2).trim();
            } else if (tex.length >= 2 && tex.charAt(0) === '\$' && tex.charAt(tex.length - 1) === '\$' && tex.indexOf('\$', 1) === tex.length - 1) {
                tex = tex.slice(1, -1).trim();
            }
            if (!tex) return '';

            var parentCls = (node.parentElement && node.parentElement.className)
                ? node.parentElement.className.toString().toLowerCase()
                : '';
            var isDisplay = /(?:^|\s)(?:katex-display|math-display)(?:\s|$)/.test(cls) ||
                /(?:^|\s)(?:katex-display|math-display)(?:\s|$)/.test(parentCls) ||
                (node.getAttribute('display') || '').toLowerCase() === 'block' ||
                queryAllDeep(node, '.katex-display, math[display="block"]').length > 0 ||
                (tag === 'DIV' && tex.indexOf('\n') !== -1);

            if (isDisplay) {
                return '\n\n\$\$\n' + tex + '\n\$\$\n\n';
            }
            var inlineTex = tex.replace(/[\r\n]+/g, ' ').replace(/\s{2,}/g, ' ').trim();
            return '\$' + inlineTex + '\$';
        }

        function detectCodeLanguage(container, codeEl) {
            var sources = [];
            if (codeEl && codeEl.className) sources.push(String(codeEl.className));
            if (container && container.className) sources.push(String(container.className));
            if (container && container.getAttribute) {
                var dl = container.getAttribute('data-language') || container.getAttribute('language') || '';
                if (dl) return dl.trim().toLowerCase();
            }
            for (var s = 0; s < sources.length; s++) {
                var m = sources[s].match(/(?:language|lang)-([a-z0-9_+-]+)/i);
                if (m && m[1]) return m[1].toLowerCase();
            }
            if (container) {
                var hdrs = queryAllDeep(container, '.code-block-header, .code-header, .language-label, [class*="lang" i], mat-expansion-panel-header');
                for (var h = 0; h < hdrs.length; h++) {
                    var hTxt = (hdrs[h].innerText || hdrs[h].textContent || '')
                        .replace(/content_copy|copy|play_arrow|run|expand_more|expand_less|code|close/gi, '')
                        .trim()
                        .toLowerCase();
                    if (/^[a-z0-9_+-]{1,18}$/.test(hTxt)) {
                        return hTxt;
                    }
                }
                var tag = (container.tagName || '').toUpperCase();
                if (tag === 'MS-EXECUTABLE-CODE' || hasClassToken(container, /executable-code|code-execution/i)) {
                    return 'python';
                }
            }
            return '';
        }

        function extractCleanPreCodeText(preNode) {
            if (!preNode) return '';
            var codeEl = (preNode.querySelector && (preNode.querySelector('code') || preNode.querySelector('.cm-content'))) || preNode;
            var clone = codeEl.cloneNode(true);
            var junk = clone.querySelectorAll
                ? clone.querySelectorAll('button, mat-icon, [role="button"], .code-block-header, .code-header, .line-number, .hljs-ln-numbers, [class*="copy-button" i], [aria-hidden="true"].gutter')
                : [];
            for (var j = 0; j < junk.length; j++) {
                if (junk[j].parentNode) junk[j].parentNode.removeChild(junk[j]);
            }
            return (clone.textContent || '').replace(/\r\n/g, '\n').replace(/^\n+|\n+$/g, '');
        }

        function captureImageIntoCollector(node, imageCollector) {
            if (!node || !imageCollector) return null;
            if (node.closest && node.closest('button, mat-icon, .turn-header, .turn-actions, ms-grounding-sources, ms-search-entry-point, [class*="avatar" i], [class*="favicon" i]')) {
                return null;
            }
            var tag = (node.tagName || '').toUpperCase();
            var rect = node.getBoundingClientRect ? node.getBoundingClientRect() : null;
            var w = (tag === 'IMG') ? (node.naturalWidth || node.width || (rect ? rect.width : 0)) : (node.width || (rect ? rect.width : 0));
            var h = (tag === 'IMG') ? (node.naturalHeight || node.height || (rect ? rect.height : 0)) : (node.height || (rect ? rect.height : 0));
            if (w > 0 && h > 0 && w <= 36 && h <= 36) return null;

            var src = (tag === 'IMG') ? (node.currentSrc || node.getAttribute('src') || node.src || '').trim() : '';
            if (tag === 'IMG' && !src && w === 0) return null;

            var dataUrl = '';
            var remoteUrl = '';
            var mimeType = 'image/png';
            if (tag === 'CANVAS') {
                try { dataUrl = node.toDataURL('image/png'); } catch (e) {}
            } else if (src.indexOf('data:image/') === 0) {
                dataUrl = src;
                var mMime = src.match(/^data:(image\/[a-zA-Z0-9.+-]+);/i);
                if (mMime && mMime[1]) mimeType = mMime[1].toLowerCase();
            } else {
                if (node.complete && node.naturalWidth > 0 && node.naturalHeight > 0) {
                    try {
                        var maxSide = 1600;
                        var nw = node.naturalWidth;
                        var nh = node.naturalHeight;
                        var scale = (nw > maxSide || nh > maxSide) ? (maxSide / Math.max(nw, nh)) : 1;
                        var c = document.createElement('canvas');
                        c.width = Math.max(1, Math.round(nw * scale));
                        c.height = Math.max(1, Math.round(nh * scale));
                        var ctx = c.getContext('2d');
                        if (ctx) {
                            ctx.drawImage(node, 0, 0, c.width, c.height);
                            dataUrl = c.toDataURL('image/png');
                        }
                    } catch (e) {}
                }
                if (!dataUrl && /^https?:\/\//i.test(src)) {
                    remoteUrl = src;
                }
            }
            if (!dataUrl && !remoteUrl) return null;

            for (var i = 0; i < imageCollector.length; i++) {
                if ((dataUrl && imageCollector[i].dataUrl === dataUrl) ||
                    (remoteUrl && !dataUrl && imageCollector[i].remoteUrl === remoteUrl)) {
                    return i;
                }
            }
            var idx = imageCollector.length;
            var alt = (node.getAttribute && (node.getAttribute('alt') || node.getAttribute('aria-label'))) || '';
            alt = alt.replace(/[\r\n\[\]()]+/g, ' ').trim();
            var ext = (mimeType.indexOf('jpeg') !== -1 || mimeType.indexOf('jpg') !== -1) ? 'jpg' : 'png';
            imageCollector.push({
                fileName: 'crop_' + (idx + 1) + '.' + ext,
                mimeType: mimeType,
                dataUrl: dataUrl,
                remoteUrl: remoteUrl,
                alt: alt
            });
            return idx;
        }

        function extractMarkdownFromDom(root, isExcludedFn, imageCollector) {
            if (!root) return '';

            function serializeNode(node, state) {
                if (!node) return '';
                if (node.nodeType === 3) {
                    return (node.nodeValue || '').replace(/[\t\r\n]+/g, ' ');
                }
                if (node.nodeType !== 1) return '';
                if (isExcludedFn && isExcludedFn(node)) return '';

                var tag = (node.tagName || '').toUpperCase();
                var cls = (node.className || '').toString().toLowerCase();

                // 1. KaTeX / MathML / MathJax — MUST run before PRE / SPAN / DIV checks!
                if (isMathContainer(node)) {
                    return extractMathMarkdown(node);
                }

                // 2. Images & Canvases (including cropped images from Code Execution / Agentic Vision)
                if (tag === 'IMG' || tag === 'CANVAS') {
                    var imgIdx = captureImageIntoCollector(node, imageCollector);
                    if (imgIdx !== null) {
                        var imgAlt = imageCollector[imgIdx].alt || 'crop';
                        return '\n\n![' + imgAlt + '](studio-image://' + imgIdx + ')\n\n';
                    }
                    return '';
                }

                if (tag === 'BR') return '\n';
                if (tag === 'HR') return '\n\n---\n\n';

                // 3. Code execution result blocks (stdout/text + cropped/plotted images)
                var isExecResult = tag === 'MS-CODE-EXECUTION-RESULT' ||
                    cls.indexOf('code-execution-result') !== -1 ||
                    cls.indexOf('execution-result') !== -1 ||
                    cls.indexOf('code-output') !== -1;
                if (isExecResult) {
                    var resParts = [];
                    var imgs = queryAllDeep(node, 'img, canvas');
                    for (var ri = 0; ri < imgs.length; ri++) {
                        var rIdx = captureImageIntoCollector(imgs[ri], imageCollector);
                        if (rIdx !== null) {
                            var rAlt = imageCollector[rIdx].alt || 'crop';
                            resParts.push('![' + rAlt + '](studio-image://' + rIdx + ')');
                        }
                    }
                    var pres = queryAllDeep(node, 'pre');
                    var outText = '';
                    if (pres.length > 0) {
                        var outBuf = [];
                        for (var rp = 0; rp < pres.length; rp++) {
                            var pt = extractCleanPreCodeText(pres[rp]);
                            if (pt) outBuf.push(pt);
                        }
                        outText = outBuf.join('\n').trim();
                    } else {
                        var cloneRes = node.cloneNode(true);
                        var resJunk = cloneRes.querySelectorAll
                            ? cloneRes.querySelectorAll('button, mat-icon, mat-expansion-panel-header, .code-block-header, .code-header, img, canvas')
                            : [];
                        for (var rj = 0; rj < resJunk.length; rj++) {
                            if (resJunk[rj].parentNode) resJunk[rj].parentNode.removeChild(resJunk[rj]);
                        }
                        outText = (cloneRes.innerText || cloneRes.textContent || '')
                            .replace(/^(?:output|execution\s*result|результат(?:\s*выполнения)?)\s*:?\s*/i, '')
                            .trim();
                    }
                    if (outText) {
                        resParts.unshift('> **Результат выполнения:**\n```text\n' + outText + '\n```');
                    }
                    return resParts.length > 0 ? ('\n\n' + resParts.join('\n\n') + '\n\n') : '';
                }

                // 4. Executable code blocks & PRE blocks (guard against PRE wrapping KaTeX!)
                var isCodeWrapper = tag === 'PRE' || tag === 'MS-EXECUTABLE-CODE' || tag === 'MS-CODE-BLOCK' ||
                    cls.indexOf('code-block-container') !== -1 || cls === 'code-block';
                if (isCodeWrapper) {
                    var nestedMath = queryAllDeep(node, '.katex, .katex-display, ms-katex, math, annotation[encoding*="tex" i]');
                    if (nestedMath.length > 0) {
                        var nestedPreChildren = node.childNodes;
                        var mOut = [];
                        for (var mc = 0; mc < nestedPreChildren.length; mc++) {
                            mOut.push(serializeNode(nestedPreChildren[mc], state));
                        }
                        return mOut.join('');
                    }
                    var codeEl = (node.querySelector && (node.querySelector('pre code') || node.querySelector('code') || node.querySelector('pre'))) || node;
                    var preEl = (tag === 'PRE') ? node : ((node.querySelector && node.querySelector('pre')) || codeEl);
                    var codeText = extractCleanPreCodeText(preEl);
                    if (!codeText) return '';
                    var lang = detectCodeLanguage(node, codeEl);
                    return '\n\n```' + lang + '\n' + codeText + '\n```\n\n';
                }

                // 5. Blockquotes -> prefix every line with '> '
                if (tag === 'BLOCKQUOTE') {
                    var qInner = walkChildren(node, state)
                        .replace(/[ \u00A0]{2,}/g, ' ')
                        .replace(/ *\n */g, '\n')
                        .replace(/\n{3,}/g, '\n\n')
                        .trim();
                    if (!qInner) return '';
                    var qLines = qInner.split('\n');
                    var qOut = [];
                    for (var ql = 0; ql < qLines.length; ql++) {
                        qOut.push(qLines[ql].length > 0 ? ('> ' + qLines[ql]) : '>');
                    }
                    return '\n\n' + qOut.join('\n') + '\n\n';
                }

                // 6. Headings H1..H6
                if (/^H[1-6]$/.test(tag)) {
                    var lvl = Math.min(4, Number(tag.charAt(1)) || 2);
                    var hTxt = walkChildren(node, state).replace(/\s+/g, ' ').trim();
                    if (!hTxt) return '';
                    var hashes = '';
                    for (var hi = 0; hi < lvl; hi++) hashes += '#';
                    return '\n\n' + hashes + ' ' + hTxt + '\n\n';
                }

                // 7. Tables -> Markdown pipe tables
                if (tag === 'TABLE') {
                    var rows = queryAllDeep(node, 'tr');
                    var mdRows = [];
                    for (var trI = 0; trI < rows.length; trI++) {
                        var cells = rows[trI].querySelectorAll('th, td');
                        if (!cells || cells.length === 0) continue;
                        var rowVals = [];
                        for (var ci = 0; ci < cells.length; ci++) {
                            var cellTxt = walkChildren(cells[ci], state).replace(/[\r\n]+/g, ' ').replace(/\|/g, '\\|').trim();
                            rowVals.push(cellTxt);
                        }
                        mdRows.push(rowVals);
                    }
                    if (mdRows.length === 0) return '';
                    var colCount = 0;
                    for (var r0 = 0; r0 < mdRows.length; r0++) {
                        if (mdRows[r0].length > colCount) colCount = mdRows[r0].length;
                    }
                    if (colCount === 0) return '';
                    var tableOut = [];
                    for (var r1 = 0; r1 < mdRows.length; r1++) {
                        while (mdRows[r1].length < colCount) mdRows[r1].push('');
                        tableOut.push('| ' + mdRows[r1].join(' | ') + ' |');
                        if (r1 === 0) {
                            var sep = [];
                            for (var sc = 0; sc < colCount; sc++) sep.push('---');
                            tableOut.push('| ' + sep.join(' | ') + ' |');
                        }
                    }
                    return '\n\n' + tableOut.join('\n') + '\n\n';
                }

                // 8. Lists UL / OL / LI
                if (tag === 'UL' || tag === 'OL') {
                    var listDepth = state.listDepth || 0;
                    var olStart = Number(node.getAttribute('start') || '1') || 1;
                    var nextState = { listDepth: listDepth + 1, listType: tag, olIndex: olStart };
                    var itemsOut = [];
                    var kids = node.childNodes;
                    for (var li = 0; li < kids.length; li++) {
                        var itemRes = serializeNode(kids[li], nextState);
                        if (itemRes) itemsOut.push(itemRes);
                    }
                    var joinedList = itemsOut.join('').replace(/\n{3,}/g, '\n\n').trim();
                    if (!joinedList) return '';
                    return (listDepth === 0 ? '\n\n' : '\n') + joinedList + (listDepth === 0 ? '\n\n' : '');
                }

                if (tag === 'LI') {
                    var depth = Math.max(0, (state.listDepth || 1) - 1);
                    var indent = '';
                    for (var di = 0; di < depth; di++) indent += '  ';
                    var marker = (state.listType === 'OL') ? ((state.olIndex++) + '. ') : '- ';
                    var liBody = walkChildren(node, state)
                        .replace(/^\n+/, '')
                        .replace(/\n{3,}/g, '\n\n')
                        .trim();
                    if (!liBody) return '';
                    var liLines = liBody.split('\n');
                    var firstLine = indent + marker + liLines[0].trim();
                    var rest = [];
                    for (var rl = 1; rl < liLines.length; rl++) {
                        rest.push(liLines[rl].trim().length > 0 ? (indent + '  ' + liLines[rl]) : '');
                    }
                    return firstLine + (rest.length > 0 ? ('\n' + rest.join('\n')) : '') + '\n';
                }

                // 9. Inline formatting
                if (tag === 'STRONG' || tag === 'B') {
                    return wrapInlineMarker(walkChildren(node, state), '**');
                }
                if (tag === 'EM' || tag === 'I') {
                    return wrapInlineMarker(walkChildren(node, state), '*');
                }
                if (tag === 'DEL' || tag === 'S' || tag === 'STRIKE') {
                    return wrapInlineMarker(walkChildren(node, state), '~~');
                }
                if (tag === 'CODE') {
                    var cTxt = (node.textContent || '').replace(/[\r\n]+/g, ' ').trim();
                    if (!cTxt) return '';
                    return '`' + cTxt + '`';
                }
                if (tag === 'A') {
                    var aTxt = walkChildren(node, state).replace(/\s+/g, ' ').trim();
                    var href = (node.getAttribute('href') || '').trim();
                    if (!aTxt) return '';
                    if (href && /^https?:\/\//i.test(href) && aTxt !== href) {
                        return '[' + aTxt + '](' + href + ')';
                    }
                    return aTxt;
                }

                var isBlock = tag === 'P' || tag === 'DIV' || tag === 'SECTION' || tag === 'ARTICLE' ||
                    tag === 'MS-CODE-EXECUTION-CHUNK' || tag === 'MS-IMAGE-CHUNK' ||
                    tag === 'MS-TEXT-CHUNK' || tag === 'MS-CMARK-NODE';
                var innerContent = walkChildren(node, state);
                if (!innerContent) return '';
                return isBlock ? ('\n' + innerContent + '\n') : innerContent;
            }

            function wrapInlineMarker(raw, marker) {
                if (!raw) return '';
                var leadMatch = raw.match(/^\s*/);
                var trailMatch = raw.match(/\s*$/);
                var lead = leadMatch ? leadMatch[0] : '';
                var trail = trailMatch ? trailMatch[0] : '';
                var core = raw.trim();
                if (!core) return raw;
                if (core.indexOf('\n') !== -1) return raw;
                return lead + marker + core + marker + trail;
            }

            function walkChildren(el, state) {
                var buf = [];
                var ch = el.childNodes;
                if (ch) {
                    for (var i = 0; i < ch.length; i++) {
                        buf.push(serializeNode(ch[i], state));
                    }
                }
                if (el.shadowRoot && el.shadowRoot.childNodes) {
                    var sc = el.shadowRoot.childNodes;
                    for (var j = 0; j < sc.length; j++) {
                        buf.push(serializeNode(sc[j], state));
                    }
                }
                return buf.join('');
            }

            return serializeNode(root, { listDepth: 0, listType: null, olIndex: 1 })
                .replace(/[ \u00A0]{2,}/g, ' ')
                .replace(/ *\n */g, '\n')
                .replace(/\n{3,}/g, '\n\n')
                .trim();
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
            var pathname = (window.location && window.location.pathname) ? window.location.pathname.toLowerCase() : '';
            if (host.indexOf('accounts.google.com') !== -1) {
                return JSON.stringify({ status: 'LOGIN_REQUIRED', url: currentUrl, turnCount: 0, accountEmail: '' });
            }
            if (host.indexOf('aistudio.google.com') === -1) {
                return JSON.stringify({ status: 'WRONG_PAGE', url: currentUrl, turnCount: 0, accountEmail: '' });
            }
            $QUERY_ALL_DEEP_JS
            $FIND_PROMPT_INPUT_JS
            var accountEmail = '';
            try {
                var accEls = queryAllDeep(
                    document,
                    'a[aria-label*="Google Account" i], button[aria-label*="Google Account" i], ' +
                    'a[aria-label*="Аккаунт Google" i], button[aria-label*="Аккаунт Google" i], ' +
                    'header a[aria-label*="@"], header button[aria-label*="@"], [class*="gb_" i][aria-label*="@"]'
                );
                for (var ae = 0; ae < accEls.length; ae++) {
                    var el = accEls[ae];
                    if (el.closest && el.closest('main, ms-chat-turn, ms-prompt-input-wrapper')) continue;
                    var lbl = (el.getAttribute('aria-label') || '') + ' ' + (el.getAttribute('data-email') || '');
                    var match = lbl.match(/([A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,})/);
                    if (match && match[1]) {
                        accountEmail = match[1].toLowerCase();
                        break;
                    }
                }
            } catch (e) {}
            var turns = queryAllDeep(document, 'ms-chat-turn').length;
            if (findPromptInput()) {
                return JSON.stringify({ status: 'READY', url: currentUrl, turnCount: turns, accountEmail: accountEmail });
            }
            var signInEl = document.querySelector('a[href*="ServiceLogin"], a[href*="accounts.google.com"]');
            if (signInEl) {
                return JSON.stringify({ status: 'LOGIN_REQUIRED', url: currentUrl, turnCount: turns, accountEmail: accountEmail });
            }
            var strippedPath = pathname.replace(/^\/u\/\d+/, '');
            if (document.readyState === 'complete' &&
                /^\/(apikey|library|usage|apps|live|settings)(\/|$)/.test(strippedPath)) {
                return JSON.stringify({ status: 'WRONG_PAGE', url: currentUrl, turnCount: turns, accountEmail: accountEmail });
            }
            return JSON.stringify({ status: 'LOADING', url: currentUrl, turnCount: turns, accountEmail: accountEmail });
        })();
    """.trimIndent()
}
