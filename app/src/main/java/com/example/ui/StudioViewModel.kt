package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.GeminiApiClient
import com.example.data.GeminiStreamEvent
import com.example.data.SettingsRepository
import com.example.data.StudioPreferences
import com.example.model.AppThemeMode
import com.example.model.ChatAttachment
import com.example.model.ChatMessage
import com.example.model.ChatRole
import com.example.model.StudioCatalog
import com.example.model.StudioTab
import com.example.model.StudioWorkspaceMode
import com.example.model.VisitedPage
import com.example.ui.webview.StudioWebViewController
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

data class StudioUiState(
    val activeTab: StudioTab = StudioTab.STUDIO,
    val activeWorkspaceMode: StudioWorkspaceMode = StudioWorkspaceMode.GEMINI_APP,
    val isTopBarExpanded: Boolean = false,
    val preferences: StudioPreferences = StudioPreferences(),
    val initialUrl: String = StudioCatalog.sectionById("new_chat").url,
    val currentUrl: String = StudioCatalog.sectionById("new_chat").url,
    val pageTitle: String = "AI Studio",
    val loadProgress: Int = 0,
    val isLoading: Boolean = false,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val hasError: Boolean = false,
    val errorDescription: String? = null,
    val isZenMode: Boolean = false,
    val isFindBarOpen: Boolean = false,
    val findQuery: String = "",
    val findActiveMatch: Int = 0,
    val findTotalMatches: Int = 0,
    val promptDraft: String = "",
    val recentPages: List<VisitedPage> = emptyList(),
    val chatMessages: List<ChatMessage> = emptyList(),
    val composerText: String = "",
    val pendingAttachment: ChatAttachment? = null,
    val isStreaming: Boolean = false,
    val isBuildMode: Boolean = false,
    val isInitialized: Boolean = false
)

class StudioViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepository = SettingsRepository(application.applicationContext)
    val webViewController = StudioWebViewController()

    private var activeStreamJob: Job? = null
    private var lastUserAttachment: ChatAttachment? = null

    private val _uiState = MutableStateFlow(StudioUiState())
    val uiState: StateFlow<StudioUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            val initialPrefs = settingsRepository.preferencesFlow.first()
            val startUrl = StudioCatalog.sectionById(initialPrefs.startSectionId).url

            _uiState.update {
                it.copy(
                    preferences = initialPrefs,
                    activeWorkspaceMode = initialPrefs.defaultWorkspaceMode,
                    initialUrl = startUrl,
                    currentUrl = startUrl,
                    pageTitle = initialPrefs.defaultWorkspaceMode.label,
                    isInitialized = true
                )
            }
            settingsRepository.preferencesFlow.collect { prefs ->
                _uiState.update { it.copy(preferences = prefs) }
            }
        }
    }

    fun setTopBarExpanded(expanded: Boolean) {
        _uiState.update { it.copy(isTopBarExpanded = expanded) }
    }

    fun toggleTopBarExpanded() {
        _uiState.update { it.copy(isTopBarExpanded = !it.isTopBarExpanded) }
    }

    fun selectTab(tab: StudioTab) {
        _uiState.update { state ->
            state.copy(
                activeTab = tab,
                isTopBarExpanded = tab != StudioTab.STUDIO
            )
        }
    }

    fun switchWorkspaceMode(mode: StudioWorkspaceMode, targetUrl: String? = null) {
        val normalizedTarget = targetUrl?.let(::normalizeUrl)
        _uiState.update {
            it.copy(
                activeWorkspaceMode = mode,
                activeTab = StudioTab.STUDIO,
                isTopBarExpanded = false,
                currentUrl = normalizedTarget ?: it.currentUrl,
                hasError = false,
                errorDescription = null
            )
        }
        if (mode == StudioWorkspaceMode.WEB_STUDIO && normalizedTarget != null) {
            webViewController.loadUrl(normalizedTarget)
        }
    }

    fun openUrl(url: String) {
        val normalized = normalizeUrl(url)
        _uiState.update {
            it.copy(
                activeWorkspaceMode = StudioWorkspaceMode.WEB_STUDIO,
                activeTab = StudioTab.STUDIO,
                isTopBarExpanded = false,
                currentUrl = normalized,
                hasError = false,
                errorDescription = null
            )
        }
        webViewController.loadUrl(normalized)
    }

    fun updateComposerText(text: String) {
        _uiState.update { it.copy(composerText = text) }
    }

    fun setPendingAttachment(attachment: ChatAttachment?) {
        _uiState.update { it.copy(pendingAttachment = attachment) }
    }

    fun setBuildMode(enabled: Boolean) {
        _uiState.update { it.copy(isBuildMode = enabled) }
    }

    fun applyStarterPrompt(prompt: String, enableBuild: Boolean) {
        _uiState.update {
            it.copy(
                composerText = prompt,
                isBuildMode = enableBuild
            )
        }
        if (_uiState.value.preferences.geminiApiKey.isNotBlank()) {
            sendGeminiMessage()
        }
    }

    fun startNewChat() {
        activeStreamJob?.cancel()
        lastUserAttachment = null
        _uiState.update {
            it.copy(
                chatMessages = emptyList(),
                composerText = "",
                pendingAttachment = null,
                isStreaming = false
            )
        }
    }

    fun stopStreaming() {
        activeStreamJob?.cancel()
        activeStreamJob = null
        _uiState.update { state ->
            val updated = state.chatMessages.map { msg ->
                if (msg.isStreaming) msg.copy(isStreaming = false) else msg
            }
            state.copy(chatMessages = updated, isStreaming = false)
        }
    }

    fun sendGeminiMessage() {
        val state = _uiState.value
        if (state.isStreaming) return
        val rawText = state.composerText.trim()
        val attachment = state.pendingAttachment
        if (rawText.isEmpty() && attachment == null) return

        val promptToSend = rawText.ifEmpty { "Проанализируй вложение." }
        lastUserAttachment = attachment
        val historySnapshot = state.chatMessages

        val userMessage = ChatMessage(
            id = UUID.randomUUID().toString(),
            role = ChatRole.USER,
            text = promptToSend,
            attachmentName = attachment?.fileName,
            isBuildMode = state.isBuildMode
        )
        val modelPlaceholderId = UUID.randomUUID().toString()
        val modelPlaceholder = ChatMessage(
            id = modelPlaceholderId,
            role = ChatRole.MODEL,
            text = "",
            isStreaming = true,
            isBuildMode = state.isBuildMode
        )

        _uiState.update {
            it.copy(
                chatMessages = it.chatMessages + userMessage + modelPlaceholder,
                composerText = "",
                pendingAttachment = null,
                isStreaming = true
            )
        }

        launchStreamForMessage(
            modelPlaceholderId = modelPlaceholderId,
            history = historySnapshot,
            userText = promptToSend,
            attachment = attachment,
            isBuildMode = state.isBuildMode
        )
    }

    fun regenerateLastResponse() {
        val state = _uiState.value
        if (state.isStreaming) return
        val lastUserIdx = state.chatMessages.indexOfLast { it.role == ChatRole.USER }
        if (lastUserIdx < 0) return

        val lastUserMsg = state.chatMessages[lastUserIdx]
        val priorHistory = state.chatMessages.take(lastUserIdx)
        val modelPlaceholderId = UUID.randomUUID().toString()
        val modelPlaceholder = ChatMessage(
            id = modelPlaceholderId,
            role = ChatRole.MODEL,
            text = "",
            isStreaming = true,
            isBuildMode = lastUserMsg.isBuildMode
        )

        _uiState.update {
            it.copy(
                chatMessages = priorHistory + lastUserMsg + modelPlaceholder,
                isStreaming = true
            )
        }

        launchStreamForMessage(
            modelPlaceholderId = modelPlaceholderId,
            history = priorHistory,
            userText = lastUserMsg.text,
            attachment = lastUserAttachment,
            isBuildMode = lastUserMsg.isBuildMode
        )
    }

    private fun launchStreamForMessage(
        modelPlaceholderId: String,
        history: List<ChatMessage>,
        userText: String,
        attachment: ChatAttachment?,
        isBuildMode: Boolean
    ) {
        val prefs = _uiState.value.preferences
        val combinedSystemInstruction = buildList {
            if (prefs.customSystemInstruction.isNotBlank()) {
                add(prefs.customSystemInstruction.trim())
            }
            if (isBuildMode) {
                add(StudioCatalog.buildModeSystemInstruction.trim())
            }
            if (prefs.agentModulesEnabled) {
                add(StudioCatalog.agentModulesSystemInstruction.trim())
            }
        }.joinToString("\n\n")

        activeStreamJob?.cancel()
        activeStreamJob = viewModelScope.launch {
            GeminiApiClient.streamGenerateContent(
                apiKey = prefs.geminiApiKey,
                modelId = prefs.selectedModelId,
                history = history,
                latestUserText = userText,
                latestAttachment = attachment,
                systemInstruction = combinedSystemInstruction
            ).collect { event ->
                when (event) {
                    is GeminiStreamEvent.Delta -> {
                        _uiState.update { current ->
                            val updated = current.chatMessages.map { msg ->
                                if (msg.id == modelPlaceholderId) {
                                    msg.copy(text = msg.text + event.text)
                                } else {
                                    msg
                                }
                            }
                            current.copy(chatMessages = updated)
                        }
                    }
                    is GeminiStreamEvent.Error -> {
                        _uiState.update { current ->
                            val updated = current.chatMessages.map { msg ->
                                if (msg.id == modelPlaceholderId) {
                                    msg.copy(
                                        text = if (msg.text.isBlank()) event.message else "${msg.text}\n\n${event.message}",
                                        isStreaming = false,
                                        isError = true
                                    )
                                } else {
                                    msg
                                }
                            }
                            current.copy(chatMessages = updated, isStreaming = false)
                        }
                    }
                    is GeminiStreamEvent.Completed -> {
                        _uiState.update { current ->
                            val updated = current.chatMessages.map { msg ->
                                if (msg.id == modelPlaceholderId) {
                                    msg.copy(isStreaming = false)
                                } else {
                                    msg
                                }
                            }
                            current.copy(chatMessages = updated, isStreaming = false)
                        }
                    }
                }
            }
        }
    }

    fun setGeminiApiKey(apiKey: String) {
        viewModelScope.launch { settingsRepository.setGeminiApiKey(apiKey) }
    }

    fun setSelectedModelId(modelId: String) {
        viewModelScope.launch { settingsRepository.setSelectedModelId(modelId) }
    }

    fun setCustomSystemInstruction(instruction: String) {
        viewModelScope.launch { settingsRepository.setCustomSystemInstruction(instruction) }
    }

    fun toggleDesktopMode() {
        val next = !_uiState.value.preferences.desktopMode
        viewModelScope.launch {
            settingsRepository.setDesktopMode(next)
            webViewController.applyDesktopMode(next, reload = true)
        }
    }

    fun setDesktopMode(enabled: Boolean) {
        if (_uiState.value.preferences.desktopMode == enabled) return
        viewModelScope.launch {
            settingsRepository.setDesktopMode(enabled)
            webViewController.applyDesktopMode(enabled, reload = true)
        }
    }

    fun setKeepScreenOn(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setKeepScreenOn(enabled) }
    }

    fun setTextZoom(percent: Int) {
        val clamped = percent.coerceIn(75, 150)
        viewModelScope.launch {
            settingsRepository.setTextZoom(clamped)
            webViewController.setTextZoom(clamped)
        }
    }

    fun setThemeMode(mode: AppThemeMode) {
        viewModelScope.launch { settingsRepository.setThemeMode(mode) }
    }

    fun setDefaultWorkspaceMode(mode: StudioWorkspaceMode) {
        viewModelScope.launch { settingsRepository.setDefaultWorkspaceMode(mode) }
    }

    fun setStartSection(sectionId: String) {
        viewModelScope.launch { settingsRepository.setStartSectionId(sectionId) }
    }

    fun setAgentModulesEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setAgentModulesEnabled(enabled) }
    }

    fun setZenMode(enabled: Boolean) {
        _uiState.update {
            it.copy(
                isZenMode = enabled,
                isTopBarExpanded = false,
                activeTab = if (enabled) StudioTab.STUDIO else it.activeTab
            )
        }
    }

    fun openFindBar() {
        _uiState.update {
            it.copy(
                activeTab = StudioTab.STUDIO,
                activeWorkspaceMode = StudioWorkspaceMode.WEB_STUDIO,
                isTopBarExpanded = true,
                isFindBarOpen = true
            )
        }
    }

    fun closeFindBar() {
        webViewController.clearFind()
        _uiState.update {
            it.copy(
                isFindBarOpen = false,
                findQuery = "",
                findActiveMatch = 0,
                findTotalMatches = 0
            )
        }
    }

    fun updateFindQuery(query: String) {
        _uiState.update { it.copy(findQuery = query) }
        if (query.isBlank()) {
            webViewController.clearFind()
            _uiState.update { it.copy(findActiveMatch = 0, findTotalMatches = 0) }
        } else {
            webViewController.findAll(query)
        }
    }

    fun findNext(forward: Boolean) {
        if (_uiState.value.findQuery.isNotBlank()) {
            webViewController.findNext(forward)
        }
    }

    fun onFindResults(activeMatchOrdinal: Int, numberOfMatches: Int) {
        _uiState.update {
            it.copy(
                findActiveMatch = if (numberOfMatches > 0) activeMatchOrdinal + 1 else 0,
                findTotalMatches = numberOfMatches
            )
        }
    }

    fun updatePromptDraft(text: String) {
        _uiState.update { it.copy(promptDraft = text) }
    }

    fun wrapPromptDraft(prefix: String, suffix: String) {
        _uiState.update { state ->
            val current = state.promptDraft.trim()
            val updated = if (current.isEmpty()) {
                "$prefix$suffix"
            } else if (suffix.isEmpty()) {
                "$prefix\n$current"
            } else {
                "$prefix$current$suffix"
            }
            state.copy(promptDraft = updated)
        }
    }

    fun applyPromptTemplate(content: String) {
        _uiState.update { it.copy(promptDraft = content) }
    }

    fun onPageStarted(url: String?, canBack: Boolean, canForward: Boolean) {
        _uiState.update {
            it.copy(
                currentUrl = url ?: it.currentUrl,
                isLoading = true,
                hasError = false,
                errorDescription = null,
                canGoBack = canBack,
                canGoForward = canForward
            )
        }
    }

    fun onPageProgress(progress: Int) {
        _uiState.update {
            it.copy(
                loadProgress = progress,
                isLoading = progress < 100
            )
        }
    }

    fun onPageTitle(title: String?) {
        if (!title.isNullOrBlank()) {
            _uiState.update { it.copy(pageTitle = title) }
        }
    }

    fun onHistoryUpdated(url: String?, canBack: Boolean, canForward: Boolean) {
        _uiState.update { state ->
            state.copy(
                currentUrl = url?.takeIf { it.startsWith("http") } ?: state.currentUrl,
                canGoBack = canBack,
                canGoForward = canForward
            )
        }
    }

    fun onPageFinished(url: String?, title: String?, canBack: Boolean, canForward: Boolean) {
        val safeUrl = url ?: _uiState.value.currentUrl
        val safeTitle = title?.takeIf { it.isNotBlank() } ?: _uiState.value.pageTitle
        _uiState.update { state ->
            val updatedHistory = if (safeUrl.startsWith("http")) {
                val entry = VisitedPage(
                    url = safeUrl,
                    title = safeTitle,
                    timestampMillis = System.currentTimeMillis()
                )
                (listOf(entry) + state.recentPages.filterNot { it.url == safeUrl }).take(15)
            } else {
                state.recentPages
            }
            state.copy(
                currentUrl = safeUrl,
                pageTitle = safeTitle,
                isLoading = false,
                loadProgress = 100,
                canGoBack = canBack,
                canGoForward = canForward,
                recentPages = updatedHistory
            )
        }
    }

    fun onPageError(description: String?) {
        _uiState.update {
            it.copy(
                isLoading = false,
                hasError = true,
                errorDescription = description
            )
        }
    }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return StudioCatalog.sectionById("new_chat").url
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }
}
