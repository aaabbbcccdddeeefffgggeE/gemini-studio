package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ArenaApiClient
import com.example.data.ArenaStreamEvent
import com.example.data.ChatHistoryImporter
import com.example.data.ChatHistoryRepository
import com.example.data.GeminiApiClient
import com.example.data.GeminiStreamEvent
import com.example.data.SettingsRepository
import com.example.data.StudioPreferences
import com.example.model.AppThemeMode
import com.example.model.ChatAttachment
import com.example.model.ChatAttachmentMeta
import com.example.model.ChatMessage
import com.example.model.ChatRole
import com.example.model.ChatSession
import com.example.model.StudioCatalog
import com.example.model.StudioTab
import com.example.model.StudioWorkspaceMode
import com.example.model.ThinkingLevel
import com.example.model.VideoProcessingMode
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
    val chatSessions: List<ChatSession> = emptyList(),
    val activeChatId: String = UUID.randomUUID().toString(),
    val hasOpenedWebStudio: Boolean = false,
    val composerText: String = "",
    val pendingAttachments: List<ChatAttachment> = emptyList(),
    val isStreaming: Boolean = false,
    val statusNotice: String? = null,
    val isBuildMode: Boolean = false,
    val arenaMessages: List<ChatMessage> = emptyList(),
    val arenaComposerText: String = "",
    val arenaPendingAttachments: List<ChatAttachment> = emptyList(),
    val isArenaStreaming: Boolean = false,
    val arenaStatusNotice: String? = null,
    val isInitialized: Boolean = false
)

class StudioViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepository = SettingsRepository(application.applicationContext)
    private val chatHistoryRepository = ChatHistoryRepository(application.applicationContext)
    val webViewController = StudioWebViewController()

    private var activeStreamJob: Job? = null
    private var lastUserAttachments: List<ChatAttachment> = emptyList()

    private var activeArenaStreamJob: Job? = null
    private var lastArenaUserAttachments: List<ChatAttachment> = emptyList()

    private val _uiState = MutableStateFlow(StudioUiState())
    val uiState: StateFlow<StudioUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            val initialPrefs = settingsRepository.preferencesFlow.first()
            val savedSessions = chatHistoryRepository.loadSessions()
            val savedArenaMessages = chatHistoryRepository.loadArenaMessages()
            val startUrl = StudioCatalog.sectionById(initialPrefs.startSectionId).url

            _uiState.update {
                it.copy(
                    preferences = initialPrefs,
                    activeWorkspaceMode = StudioWorkspaceMode.GEMINI_APP,
                    hasOpenedWebStudio = false,
                    chatSessions = savedSessions,
                    arenaMessages = savedArenaMessages,
                    initialUrl = startUrl,
                    currentUrl = startUrl,
                    pageTitle = StudioWorkspaceMode.GEMINI_APP.label,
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
                isTopBarExpanded = tab != StudioTab.STUDIO && tab != StudioTab.ARENA
            )
        }
    }

    fun returnToGeminiApp() {
        switchWorkspaceMode(StudioWorkspaceMode.GEMINI_APP)
    }

    fun switchWorkspaceMode(mode: StudioWorkspaceMode, targetUrl: String? = null) {
        val normalizedTarget = targetUrl?.let(::normalizeUrl)
        var urlToLoad: String? = null
        _uiState.update { state ->
            val resolvedUrl = when {
                normalizedTarget != null -> normalizedTarget
                mode == StudioWorkspaceMode.ARENA_WEB &&
                    !isArenaHostUrl(state.currentUrl) -> StudioCatalog.ARENA_URL
                mode == StudioWorkspaceMode.WEB_STUDIO &&
                    isArenaHostUrl(state.currentUrl) -> StudioCatalog.sectionById(state.preferences.startSectionId).url
                else -> state.currentUrl
            }
            if (mode.isWebWorkspace && (normalizedTarget != null || resolvedUrl != state.currentUrl)) {
                urlToLoad = resolvedUrl
            }
            state.copy(
                activeWorkspaceMode = mode,
                activeTab = StudioTab.STUDIO,
                isTopBarExpanded = false,
                hasOpenedWebStudio = state.hasOpenedWebStudio || mode.isWebWorkspace,
                currentUrl = resolvedUrl,
                hasError = false,
                errorDescription = null
            )
        }
        urlToLoad?.let { webViewController.loadUrl(it) }
    }

    fun openUrl(url: String) {
        val normalized = normalizeUrl(url)
        val targetMode = if (isArenaHostUrl(normalized)) {
            StudioWorkspaceMode.ARENA_WEB
        } else {
            StudioWorkspaceMode.WEB_STUDIO
        }
        _uiState.update {
            it.copy(
                activeWorkspaceMode = targetMode,
                activeTab = StudioTab.STUDIO,
                isTopBarExpanded = false,
                hasOpenedWebStudio = true,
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

    fun addAttachments(attachments: List<ChatAttachment>) {
        if (attachments.isEmpty()) return
        _uiState.update { state ->
            val merged = (state.pendingAttachments + attachments)
                .take(StudioCatalog.MAX_MEDIA_ATTACHMENTS)
            state.copy(pendingAttachments = merged)
        }
    }

    fun removeAttachment(index: Int) {
        _uiState.update { state ->
            if (index !in state.pendingAttachments.indices) return@update state
            val mutable = state.pendingAttachments.toMutableList()
            mutable.removeAt(index)
            state.copy(pendingAttachments = mutable)
        }
    }

    fun setBuildMode(enabled: Boolean) {
        _uiState.update { it.copy(isBuildMode = false) }
    }

    fun applyStarterPrompt(prompt: String) {
        _uiState.update {
            it.copy(
                composerText = prompt,
                isBuildMode = false
            )
        }
        if (_uiState.value.preferences.geminiApiKey.isNotBlank()) {
            sendGeminiMessage()
        }
    }

    fun startNewChat() {
        activeStreamJob?.cancel()
        lastUserAttachments = emptyList()
        _uiState.update {
            it.copy(
                activeChatId = UUID.randomUUID().toString(),
                chatMessages = emptyList(),
                composerText = "",
                pendingAttachments = emptyList(),
                isStreaming = false,
                statusNotice = null,
                isBuildMode = false
            )
        }
    }

    fun selectChatSession(sessionId: String) {
        val target = _uiState.value.chatSessions.firstOrNull { it.id == sessionId } ?: return
        activeStreamJob?.cancel()
        lastUserAttachments = emptyList()
        _uiState.update {
            it.copy(
                activeChatId = target.id,
                chatMessages = target.messages,
                composerText = "",
                pendingAttachments = emptyList(),
                isStreaming = false,
                statusNotice = null,
                isBuildMode = false,
                activeWorkspaceMode = StudioWorkspaceMode.GEMINI_APP,
                activeTab = StudioTab.STUDIO,
                isTopBarExpanded = false
            )
        }
        viewModelScope.launch {
            settingsRepository.setSelectedModelId(target.modelId)
        }
    }

    fun deleteChatSession(sessionId: String) {
        var nextSessions: List<ChatSession> = emptyList()
        _uiState.update { state ->
            val filtered = state.chatSessions.filterNot { it.id == sessionId }
            nextSessions = filtered
            if (state.activeChatId == sessionId) {
                state.copy(
                    chatSessions = filtered,
                    activeChatId = UUID.randomUUID().toString(),
                    chatMessages = emptyList(),
                    isStreaming = false,
                    statusNotice = null
                )
            } else {
                state.copy(chatSessions = filtered)
            }
        }
        viewModelScope.launch {
            chatHistoryRepository.saveSessions(nextSessions)
        }
    }

    fun importStoryOrHistory(rawContent: String, preferredTitle: String? = null): ChatSession? =
        importAllStoriesOrHistory(rawContent, preferredTitle).firstOrNull()

    fun importAllStoriesOrHistory(rawContent: String, preferredTitle: String? = null): List<ChatSession> {
        val currentModel = _uiState.value.preferences.selectedModelId
        val importedResults = ChatHistoryImporter.parseAll(
            rawContent = rawContent,
            preferredTitle = preferredTitle,
            fallbackModelId = currentModel
        )
        if (importedResults.isEmpty()) return emptyList()

        activeStreamJob?.cancel()
        lastUserAttachments = emptyList()

        val importedSessions = importedResults.map { it.session }
        val primarySession = importedSessions.first()
        val firstSystemInstruction = importedResults.firstNotNullOfOrNull { it.systemInstruction }
        val importedIds = importedSessions.map { it.id }.toSet()

        var updatedSessions: List<ChatSession> = emptyList()
        _uiState.update { state ->
            updatedSessions = (importedSessions + state.chatSessions.filterNot { it.id in importedIds })
                .sortedByDescending { it.updatedAtMillis }
            state.copy(
                activeChatId = primarySession.id,
                chatMessages = primarySession.messages,
                chatSessions = updatedSessions,
                isBuildMode = false,
                isStreaming = false,
                statusNotice = null,
                composerText = "",
                pendingAttachments = emptyList(),
                activeWorkspaceMode = StudioWorkspaceMode.GEMINI_APP,
                activeTab = StudioTab.STUDIO,
                isTopBarExpanded = false
            )
        }
        viewModelScope.launch {
            chatHistoryRepository.saveSessions(updatedSessions)
            if (!firstSystemInstruction.isNullOrBlank()) {
                settingsRepository.setCustomSystemInstruction(firstSystemInstruction)
            }
        }
        return importedSessions
    }

    fun importFromWebStudio(onComplete: (imported: ChatSession?) -> Unit) {
        if (!webViewController.hasAttachedWebView()) {
            onComplete(null)
            return
        }
        webViewController.extractPageConversation { title, payload ->
            val session = if (!payload.isNullOrBlank()) {
                importStoryOrHistory(rawContent = payload, preferredTitle = title)
            } else null
            onComplete(session)
        }
    }

    fun stopStreaming() {
        activeStreamJob?.cancel()
        activeStreamJob = null
        _uiState.update { state ->
            val updated = state.chatMessages.map { msg ->
                if (msg.isStreaming) msg.copy(isStreaming = false) else msg
            }
            state.copy(
                chatMessages = updated,
                isStreaming = false,
                statusNotice = null
            )
        }
        persistActiveSession()
    }

    fun sendGeminiMessage() {
        val state = _uiState.value
        if (state.isStreaming) return
        val rawText = state.composerText.trim()
        val attachments = state.pendingAttachments
        if (rawText.isEmpty() && attachments.isEmpty()) return

        val promptToSend = rawText.ifEmpty { "Проанализируй вложения." }
        lastUserAttachments = attachments
        val historySnapshot = state.chatMessages

        val attachmentMetas = attachments.map { att ->
            ChatAttachmentMeta(
                fileName = att.fileName,
                mimeType = att.mimeType,
                localPath = att.localPath,
                isImage = att.isImage,
                isVideo = att.isVideo,
                isAudio = att.isAudio
            )
        }

        val userMessage = ChatMessage(
            id = UUID.randomUUID().toString(),
            role = ChatRole.USER,
            text = promptToSend,
            attachmentName = attachments.firstOrNull()?.fileName,
            attachments = attachmentMetas,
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
                pendingAttachments = emptyList(),
                isStreaming = true,
                statusNotice = null
            )
        }

        launchStreamForMessage(
            modelPlaceholderId = modelPlaceholderId,
            history = historySnapshot,
            userText = promptToSend,
            attachments = attachments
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
                isStreaming = true,
                statusNotice = null
            )
        }

        launchStreamForMessage(
            modelPlaceholderId = modelPlaceholderId,
            history = priorHistory,
            userText = lastUserMsg.text,
            attachments = lastUserAttachments
        )
    }

    private fun launchStreamForMessage(
        modelPlaceholderId: String,
        history: List<ChatMessage>,
        userText: String,
        attachments: List<ChatAttachment>
    ) {
        val prefs = _uiState.value.preferences
        val combinedSystemInstruction = buildList {
            if (prefs.customSystemInstruction.isNotBlank()) {
                add(prefs.customSystemInstruction.trim())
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
                latestAttachments = attachments,
                systemInstruction = combinedSystemInstruction,
                thinkingLevel = prefs.thinkingLevel,
                videoProcessingMode = prefs.videoProcessingMode,
                enableGoogleSearch = prefs.googleSearchEnabled,
                enableUrlContext = prefs.urlContextEnabled,
                enableCodeExecution = prefs.codeExecutionEnabled,
                includeThoughts = prefs.showThinkingInChat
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
                            current.copy(chatMessages = updated, statusNotice = null)
                        }
                    }
                    is GeminiStreamEvent.ThoughtDelta -> {
                        _uiState.update { current ->
                            val updated = current.chatMessages.map { msg ->
                                if (msg.id == modelPlaceholderId) {
                                    msg.copy(thinkingText = msg.thinkingText + event.text)
                                } else {
                                    msg
                                }
                            }
                            current.copy(chatMessages = updated, statusNotice = null)
                        }
                    }
                    is GeminiStreamEvent.StatusNotice -> {
                        _uiState.update { current ->
                            current.copy(statusNotice = event.message)
                        }
                    }
                    is GeminiStreamEvent.GroundingUpdate -> {
                        _uiState.update { current ->
                            val updated = current.chatMessages.map { msg ->
                                if (msg.id == modelPlaceholderId) {
                                    msg.copy(
                                        searchQueries = event.queries,
                                        groundingSources = event.sources
                                    )
                                } else {
                                    msg
                                }
                            }
                            current.copy(chatMessages = updated, statusNotice = null)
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
                            current.copy(
                                chatMessages = updated,
                                isStreaming = false,
                                statusNotice = null
                            )
                        }
                        persistActiveSession()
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
                            current.copy(
                                chatMessages = updated,
                                isStreaming = false,
                                statusNotice = null
                            )
                        }
                        persistActiveSession()
                    }
                }
            }
        }
    }

    private fun persistActiveSession() {
        var sessionsToSave: List<ChatSession> = emptyList()
        _uiState.update { state ->
            val cleanMessages = state.chatMessages.map { it.copy(isStreaming = false) }
            if (cleanMessages.isEmpty()) return@update state

            val existing = state.chatSessions.firstOrNull { it.id == state.activeChatId }
            val title = existing?.title?.takeIf { it.isNotBlank() }
                ?: ChatHistoryImporter.deriveSessionTitle(cleanMessages)

            val updatedSession = ChatSession(
                id = state.activeChatId,
                title = title,
                modelId = state.preferences.selectedModelId,
                isBuildMode = state.isBuildMode || cleanMessages.any { it.isBuildMode },
                updatedAtMillis = System.currentTimeMillis(),
                messages = cleanMessages
            )
            sessionsToSave = (listOf(updatedSession) + state.chatSessions.filterNot { it.id == state.activeChatId })
                .sortedByDescending { it.updatedAtMillis }
            state.copy(chatSessions = sessionsToSave)
        }
        if (sessionsToSave.isNotEmpty()) {
            viewModelScope.launch {
                chatHistoryRepository.saveSessions(sessionsToSave)
            }
        }
    }

    // ---------- Native Arena (Claude 5.5 High) ----------

    fun updateArenaComposerText(text: String) {
        _uiState.update { it.copy(arenaComposerText = text) }
    }

    fun addArenaAttachments(attachments: List<ChatAttachment>) {
        if (attachments.isEmpty()) return
        _uiState.update { state ->
            val merged = (state.arenaPendingAttachments + attachments)
                .take(StudioCatalog.MAX_MEDIA_ATTACHMENTS)
            state.copy(arenaPendingAttachments = merged)
        }
    }

    fun removeArenaAttachment(index: Int) {
        _uiState.update { state ->
            if (index !in state.arenaPendingAttachments.indices) return@update state
            val mutable = state.arenaPendingAttachments.toMutableList()
            mutable.removeAt(index)
            state.copy(arenaPendingAttachments = mutable)
        }
    }

    fun startNewArenaChat() {
        activeArenaStreamJob?.cancel()
        lastArenaUserAttachments = emptyList()
        _uiState.update {
            it.copy(
                arenaMessages = emptyList(),
                arenaComposerText = "",
                arenaPendingAttachments = emptyList(),
                isArenaStreaming = false,
                arenaStatusNotice = null
            )
        }
        viewModelScope.launch {
            chatHistoryRepository.saveArenaMessages(emptyList())
        }
    }

    fun stopArenaStreaming() {
        activeArenaStreamJob?.cancel()
        activeArenaStreamJob = null
        _uiState.update { state ->
            val updated = state.arenaMessages.map { msg ->
                if (msg.isStreaming) msg.copy(isStreaming = false) else msg
            }
            state.copy(
                arenaMessages = updated,
                isArenaStreaming = false,
                arenaStatusNotice = null
            )
        }
        persistArenaMessages()
    }

    fun sendArenaMessage() {
        val state = _uiState.value
        if (state.isArenaStreaming) return
        val rawText = state.arenaComposerText.trim()
        val attachments = state.arenaPendingAttachments
        if (rawText.isEmpty() && attachments.isEmpty()) return

        val promptToSend = rawText.ifEmpty { "Проанализируй изображение." }
        lastArenaUserAttachments = attachments
        val historySnapshot = state.arenaMessages

        val attachmentMetas = attachments.map { att ->
            ChatAttachmentMeta(
                fileName = att.fileName,
                mimeType = att.mimeType,
                localPath = att.localPath,
                isImage = att.isImage,
                isVideo = att.isVideo,
                isAudio = att.isAudio
            )
        }

        val userMessage = ChatMessage(
            id = UUID.randomUUID().toString(),
            role = ChatRole.USER,
            text = promptToSend,
            attachmentName = attachments.firstOrNull()?.fileName,
            attachments = attachmentMetas
        )
        val modelPlaceholderId = UUID.randomUUID().toString()
        val modelPlaceholder = ChatMessage(
            id = modelPlaceholderId,
            role = ChatRole.MODEL,
            text = "",
            isStreaming = true
        )

        _uiState.update {
            it.copy(
                arenaMessages = it.arenaMessages + userMessage + modelPlaceholder,
                arenaComposerText = "",
                arenaPendingAttachments = emptyList(),
                isArenaStreaming = true,
                arenaStatusNotice = null
            )
        }

        launchArenaStream(
            modelPlaceholderId = modelPlaceholderId,
            history = historySnapshot,
            userText = promptToSend,
            attachments = attachments
        )
    }

    fun regenerateLastArenaResponse() {
        val state = _uiState.value
        if (state.isArenaStreaming) return
        val lastUserIdx = state.arenaMessages.indexOfLast { it.role == ChatRole.USER }
        if (lastUserIdx < 0) return

        val lastUserMsg = state.arenaMessages[lastUserIdx]
        val priorHistory = state.arenaMessages.take(lastUserIdx)
        val modelPlaceholderId = UUID.randomUUID().toString()
        val modelPlaceholder = ChatMessage(
            id = modelPlaceholderId,
            role = ChatRole.MODEL,
            text = "",
            isStreaming = true
        )

        _uiState.update {
            it.copy(
                arenaMessages = priorHistory + lastUserMsg + modelPlaceholder,
                isArenaStreaming = true,
                arenaStatusNotice = null
            )
        }

        launchArenaStream(
            modelPlaceholderId = modelPlaceholderId,
            history = priorHistory,
            userText = lastUserMsg.text,
            attachments = lastArenaUserAttachments
        )
    }

    private fun launchArenaStream(
        modelPlaceholderId: String,
        history: List<ChatMessage>,
        userText: String,
        attachments: List<ChatAttachment>
    ) {
        val prefs = _uiState.value.preferences
        activeArenaStreamJob?.cancel()
        activeArenaStreamJob = viewModelScope.launch {
            ArenaApiClient.streamChatCompletion(
                apiKey = prefs.arenaApiKey,
                modelId = prefs.arenaModelId,
                history = history,
                latestUserText = userText,
                latestAttachments = attachments
            ).collect { event ->
                when (event) {
                    is ArenaStreamEvent.Delta -> {
                        _uiState.update { current ->
                            val updated = current.arenaMessages.map { msg ->
                                if (msg.id == modelPlaceholderId) {
                                    msg.copy(text = msg.text + event.text)
                                } else {
                                    msg
                                }
                            }
                            current.copy(arenaMessages = updated, arenaStatusNotice = null)
                        }
                    }
                    is ArenaStreamEvent.ThoughtDelta -> {
                        _uiState.update { current ->
                            val updated = current.arenaMessages.map { msg ->
                                if (msg.id == modelPlaceholderId) {
                                    msg.copy(thinkingText = msg.thinkingText + event.text)
                                } else {
                                    msg
                                }
                            }
                            current.copy(arenaMessages = updated, arenaStatusNotice = null)
                        }
                    }
                    is ArenaStreamEvent.StatusNotice -> {
                        _uiState.update { current ->
                            current.copy(arenaStatusNotice = event.message)
                        }
                    }
                    is ArenaStreamEvent.Error -> {
                        _uiState.update { current ->
                            val updated = current.arenaMessages.map { msg ->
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
                            current.copy(
                                arenaMessages = updated,
                                isArenaStreaming = false,
                                arenaStatusNotice = null
                            )
                        }
                        persistArenaMessages()
                    }
                    is ArenaStreamEvent.Completed -> {
                        _uiState.update { current ->
                            val updated = current.arenaMessages.map { msg ->
                                if (msg.id == modelPlaceholderId) {
                                    msg.copy(isStreaming = false)
                                } else {
                                    msg
                                }
                            }
                            current.copy(
                                arenaMessages = updated,
                                isArenaStreaming = false,
                                arenaStatusNotice = null
                            )
                        }
                        persistArenaMessages()
                    }
                }
            }
        }
    }

    private fun persistArenaMessages() {
        val clean = _uiState.value.arenaMessages.map { it.copy(isStreaming = false) }
        viewModelScope.launch {
            chatHistoryRepository.saveArenaMessages(clean)
        }
    }

    // ---------- Settings & Preferences ----------

    fun setGeminiApiKey(apiKey: String) {
        viewModelScope.launch { settingsRepository.setGeminiApiKey(apiKey) }
    }

    fun setSelectedModelId(modelId: String) {
        viewModelScope.launch { settingsRepository.setSelectedModelId(modelId) }
    }

    fun setThinkingLevel(level: ThinkingLevel) {
        _uiState.update { it.copy(preferences = it.preferences.copy(thinkingLevel = level)) }
        viewModelScope.launch { settingsRepository.setThinkingLevel(level) }
    }

    fun setVideoProcessingMode(mode: VideoProcessingMode) {
        _uiState.update { it.copy(preferences = it.preferences.copy(videoProcessingMode = mode)) }
        viewModelScope.launch { settingsRepository.setVideoProcessingMode(mode) }
    }

    fun setGoogleSearchEnabled(enabled: Boolean) {
        _uiState.update { it.copy(preferences = it.preferences.copy(googleSearchEnabled = enabled)) }
        viewModelScope.launch { settingsRepository.setGoogleSearchEnabled(enabled) }
    }

    fun setUrlContextEnabled(enabled: Boolean) {
        _uiState.update { it.copy(preferences = it.preferences.copy(urlContextEnabled = enabled)) }
        viewModelScope.launch { settingsRepository.setUrlContextEnabled(enabled) }
    }

    fun setCodeExecutionEnabled(enabled: Boolean) {
        _uiState.update { it.copy(preferences = it.preferences.copy(codeExecutionEnabled = enabled)) }
        viewModelScope.launch { settingsRepository.setCodeExecutionEnabled(enabled) }
    }

    fun setShowThinkingInChat(enabled: Boolean) {
        _uiState.update { it.copy(preferences = it.preferences.copy(showThinkingInChat = enabled)) }
        viewModelScope.launch { settingsRepository.setShowThinkingInChat(enabled) }
    }

    fun setArenaApiKey(apiKey: String) {
        _uiState.update { it.copy(preferences = it.preferences.copy(arenaApiKey = apiKey.trim())) }
        viewModelScope.launch { settingsRepository.setArenaApiKey(apiKey) }
    }

    fun setArenaModelId(modelId: String) {
        val clean = modelId.trim().ifBlank { StudioCatalog.ARENA_CLAUDE_MODEL_ID }
        _uiState.update { it.copy(preferences = it.preferences.copy(arenaModelId = clean)) }
        viewModelScope.launch { settingsRepository.setArenaModelId(clean) }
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
                activeWorkspaceMode = if (it.activeWorkspaceMode.isWebWorkspace) {
                    it.activeWorkspaceMode
                } else {
                    StudioWorkspaceMode.WEB_STUDIO
                },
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

    private fun isArenaHostUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("://arena.ai") ||
            lower.contains(".arena.ai") ||
            lower.contains("lmarena.ai")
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
