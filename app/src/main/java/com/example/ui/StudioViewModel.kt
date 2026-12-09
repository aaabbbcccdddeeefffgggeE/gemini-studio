package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ChatHistoryImporter
import com.example.data.ChatHistoryRepository
import com.example.data.GeminiApiClient
import com.example.data.GeminiStreamEvent
import com.example.data.SettingsRepository
import com.example.data.StudioPreferences
import com.example.data.TaskAgentRunner
import com.example.model.AppThemeMode
import com.example.model.ChatAttachment
import com.example.model.ChatAttachmentMeta
import com.example.model.ChatMessage
import com.example.model.ChatRole
import com.example.model.ChatSession
import com.example.model.PendingCriticalAction
import com.example.model.StudioCatalog
import com.example.model.StudioTab
import com.example.model.StudioWorkspaceMode
import com.example.model.TaskAgentPhase
import com.example.model.TaskAgentState
import com.example.model.TaskStepLog
import com.example.model.ThinkingLevel
import com.example.model.VideoProcessingMode
import com.example.model.VisitedPage
import com.example.R
import com.example.ui.webview.PlaygroundPollSnapshot
import com.example.ui.webview.PlaygroundSendConfig
import com.example.ui.webview.PlaygroundStatus
import com.example.ui.webview.PlaygroundWebBridge
import com.example.ui.webview.StudioWebViewController
import com.example.ui.webview.TaskBrowserController
import com.example.ui.webview.TaskNetworkRouter
import com.example.ui.webview.TaskPlaygroundPoolController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.UUID
import kotlin.coroutines.resume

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
    val playgroundStatus: PlaygroundStatus = PlaygroundStatus.LOADING,
    val isBuildMode: Boolean = false,
    val taskAgentState: TaskAgentState = TaskAgentState(),
    val isInitialized: Boolean = false
)

class StudioViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepository = SettingsRepository(application.applicationContext)
    private val chatHistoryRepository = ChatHistoryRepository(application.applicationContext)
    val webViewController = StudioWebViewController()
    val taskBrowserController = TaskBrowserController()
    val taskPoolController = TaskPlaygroundPoolController()

    private var activeStreamJob: Job? = null
    private var activeTaskJob: Job? = null
    private var autoSyncJob: Job? = null
    private var warmUpPoolJob: Job? = null
    private var readinessPollJob: Job? = null
    private var lastUserAttachments: List<ChatAttachment> = emptyList()

    private val _uiState = MutableStateFlow(StudioUiState())
    val uiState: StateFlow<StudioUiState> = _uiState.asStateFlow()

    init {
        TaskNetworkRouter.ensureInitialized(application.applicationContext)
        taskBrowserController.onLiveScreenshotCaptured = { url, title, base64 ->
            _uiState.update { state ->
                val cur = state.taskAgentState
                state.copy(
                    taskAgentState = cur.copy(
                        currentUrl = url.ifBlank { cur.currentUrl },
                        pageTitle = title.ifBlank { cur.pageTitle },
                        latestScreenshotBase64 = base64
                    )
                )
            }
        }
        viewModelScope.launch {
            taskPoolController.poolState.collect { pool ->
                _uiState.update { state ->
                    state.copy(taskAgentState = state.taskAgentState.copy(poolState = pool))
                }
            }
        }
        viewModelScope.launch {
            val initialPrefs = settingsRepository.preferencesFlow.first()
            val savedSessions = chatHistoryRepository.loadSessions()
            val startUrl = StudioCatalog.sectionById(initialPrefs.startSectionId).url
            val (initCmdThinking, initExecThinking) = resolveTaskThinkingLevels(
                requested = initialPrefs.thinkingLevel,
                usePlayground = initialPrefs.usePlaygroundBridge
            )

            _uiState.update {
                it.copy(
                    preferences = initialPrefs,
                    activeWorkspaceMode = StudioWorkspaceMode.GEMINI_APP,
                    hasOpenedWebStudio = false,
                    chatSessions = savedSessions,
                    initialUrl = startUrl,
                    currentUrl = startUrl,
                    pageTitle = StudioWorkspaceMode.GEMINI_APP.label,
                    taskAgentState = it.taskAgentState.copy(
                        commanderThinking = initCmdThinking,
                        executorModelId = if (initialPrefs.usePlaygroundBridge) "gemini-4-hydrogen" else "gemini-3.8-flash",
                        executorThinking = initExecThinking,
                        hasActiveBrowserSession = initialPrefs.taskModeEnabled,
                        poolState = taskPoolController.poolState.value
                    ),
                    isInitialized = true
                )
            }
            if (initialPrefs.showTaskModeExperimental && initialPrefs.taskModeEnabled && initialPrefs.usePlaygroundBridge) {
                warmUpTaskPool()
            }
            settingsRepository.preferencesFlow.collect { prefs ->
                val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
                    requested = prefs.thinkingLevel,
                    usePlayground = prefs.usePlaygroundBridge
                )
                _uiState.update {
                    it.copy(
                        preferences = prefs,
                        taskAgentState = it.taskAgentState.copy(
                            commanderThinking = cmdThinking,
                            executorModelId = if (prefs.usePlaygroundBridge) "gemini-4-hydrogen" else "gemini-3.8-flash",
                            executorThinking = execThinking,
                            hasActiveBrowserSession = it.taskAgentState.hasActiveBrowserSession || prefs.taskModeEnabled
                        )
                    )
                }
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
        val wasBrowserOpen = _uiState.value.taskAgentState.isBrowserVisible
        if (wasBrowserOpen) {
            taskBrowserController.flushCookies()
            if (!_uiState.value.taskAgentState.isRunning) {
                taskBrowserController.restoreDefaultVpnRoute()
            }
        }
        _uiState.update { state ->
            state.copy(
                activeTab = tab,
                isTopBarExpanded = tab != StudioTab.STUDIO,
                taskAgentState = if (state.taskAgentState.isBrowserVisible) {
                    state.taskAgentState.copy(isBrowserVisible = false)
                } else {
                    state.taskAgentState
                }
            )
        }
    }

    fun returnToGeminiApp() {
        switchWorkspaceMode(StudioWorkspaceMode.GEMINI_APP)
    }

    fun switchWorkspaceMode(mode: StudioWorkspaceMode, targetUrl: String? = null) {
        val previousMode = _uiState.value.activeWorkspaceMode
        if (previousMode == StudioWorkspaceMode.WEB_STUDIO && mode == StudioWorkspaceMode.GEMINI_APP) {
            syncVisitedWebChatNow()
            if (_uiState.value.preferences.usePlaygroundBridge &&
                (_uiState.value.preferences.taskModeEnabled || taskPoolController.poolState.value.needsLogin)
            ) {
                viewModelScope.launch {
                    taskPoolController.reloadPoolAfterLogin()
                }
            }
        }
        if (_uiState.value.taskAgentState.isBrowserVisible) {
            taskBrowserController.flushCookies()
        }
        if (!_uiState.value.taskAgentState.isRunning) {
            taskBrowserController.restoreDefaultVpnRoute()
        }
        val normalizedTarget = targetUrl?.let(::normalizeUrl)?.let { raw ->
            if (mode == StudioWorkspaceMode.WEB_STUDIO) {
                PlaygroundWebBridge.stripTemporaryChatParam(raw)
            } else {
                raw
            }
        }
        var urlToLoad: String? = null
        var resolvedCurrentUrl = _uiState.value.currentUrl
        _uiState.update { state ->
            val resolvedUrl = when {
                normalizedTarget != null -> normalizedTarget
                mode == StudioWorkspaceMode.ARENA_WEB &&
                    !isArenaHostUrl(state.currentUrl) -> StudioCatalog.ARENA_URL
                mode == StudioWorkspaceMode.WEB_STUDIO &&
                    isArenaHostUrl(state.currentUrl) -> StudioCatalog.sectionById(state.preferences.startSectionId).url
                mode == StudioWorkspaceMode.WEB_STUDIO ->
                    PlaygroundWebBridge.stripTemporaryChatParam(state.currentUrl)
                else -> state.currentUrl
            }
            resolvedCurrentUrl = resolvedUrl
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
                errorDescription = null,
                taskAgentState = if (state.taskAgentState.isBrowserVisible) {
                    state.taskAgentState.copy(isBrowserVisible = false)
                } else {
                    state.taskAgentState
                }
            )
        }
        urlToLoad?.let { webViewController.loadUrl(it) }
        if (mode == StudioWorkspaceMode.GEMINI_APP && _uiState.value.preferences.usePlaygroundBridge) {
            refreshPlaygroundReadiness()
        }
        if (mode == StudioWorkspaceMode.WEB_STUDIO) {
            viewModelScope.launch {
                webViewController.disableTemporaryChat()
                delay(400L)
                if (_uiState.value.activeWorkspaceMode == StudioWorkspaceMode.WEB_STUDIO) {
                    webViewController.disableTemporaryChat()
                }
            }
            if (urlToLoad == null &&
                ChatHistoryImporter.isSyncableAiStudioChatUrl(resolvedCurrentUrl)
            ) {
                scheduleWebChatAutoSync(resolvedCurrentUrl)
            }
        }
    }

    fun openUrl(url: String) {
        val rawNormalized = normalizeUrl(url)
        if (_uiState.value.taskAgentState.isBrowserVisible) {
            taskBrowserController.flushCookies()
        }
        if (!_uiState.value.taskAgentState.isRunning) {
            taskBrowserController.restoreDefaultVpnRoute()
        }
        val targetMode = if (isArenaHostUrl(rawNormalized)) {
            StudioWorkspaceMode.ARENA_WEB
        } else {
            StudioWorkspaceMode.WEB_STUDIO
        }
        val normalized = if (targetMode == StudioWorkspaceMode.WEB_STUDIO) {
            PlaygroundWebBridge.stripTemporaryChatParam(rawNormalized)
        } else {
            rawNormalized
        }
        _uiState.update {
            it.copy(
                activeWorkspaceMode = targetMode,
                activeTab = StudioTab.STUDIO,
                isTopBarExpanded = false,
                hasOpenedWebStudio = true,
                currentUrl = normalized,
                hasError = false,
                errorDescription = null,
                taskAgentState = if (it.taskAgentState.isBrowserVisible) {
                    it.taskAgentState.copy(isBrowserVisible = false)
                } else {
                    it.taskAgentState
                }
            )
        }
        webViewController.loadUrl(normalized)
        if (targetMode == StudioWorkspaceMode.WEB_STUDIO &&
            normalized.contains("aistudio.google.com", ignoreCase = true)
        ) {
            viewModelScope.launch {
                webViewController.disableTemporaryChat()
                delay(400L)
                if (_uiState.value.activeWorkspaceMode == StudioWorkspaceMode.WEB_STUDIO) {
                    webViewController.disableTemporaryChat()
                }
            }
        }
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
        val prefs = _uiState.value.preferences
        if (prefs.usePlaygroundBridge || prefs.geminiApiKey.isNotBlank()) {
            sendGeminiMessage()
        }
    }

    fun startNewChat() {
        activeStreamJob?.cancel()
        activeTaskJob?.cancel()
        activeTaskJob = null
        lastUserAttachments = emptyList()
        if (_uiState.value.preferences.usePlaygroundBridge) {
            viewModelScope.launch {
                webViewController.openNewPlaygroundChat(temporary = false)
                delay(350L)
                refreshPlaygroundReadiness()
            }
        }
        _uiState.update {
            val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
                requested = it.preferences.thinkingLevel,
                usePlayground = it.preferences.usePlaygroundBridge
            )
            it.copy(
                activeChatId = UUID.randomUUID().toString(),
                chatMessages = emptyList(),
                composerText = "",
                pendingAttachments = emptyList(),
                isStreaming = false,
                statusNotice = null,
                isBuildMode = false,
                taskAgentState = TaskAgentState(
                    commanderThinking = cmdThinking,
                    executorModelId = if (it.preferences.usePlaygroundBridge) "gemini-4-hydrogen" else "gemini-3.8-flash",
                    executorThinking = execThinking,
                    hasActiveBrowserSession = it.taskAgentState.hasActiveBrowserSession || it.preferences.taskModeEnabled,
                    currentUrl = it.taskAgentState.currentUrl,
                    pageTitle = it.taskAgentState.pageTitle,
                    poolState = taskPoolController.poolState.value
                )
            )
        }
    }

    fun selectChatSession(sessionId: String) {
        val target = _uiState.value.chatSessions.firstOrNull { it.id == sessionId } ?: return
        activeStreamJob?.cancel()
        activeTaskJob?.cancel()
        activeTaskJob = null
        lastUserAttachments = emptyList()
        _uiState.update {
            val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
                requested = it.preferences.thinkingLevel,
                usePlayground = it.preferences.usePlaygroundBridge
            )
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
                isTopBarExpanded = false,
                taskAgentState = TaskAgentState(
                    commanderThinking = cmdThinking,
                    executorModelId = if (it.preferences.usePlaygroundBridge) "gemini-4-hydrogen" else "gemini-3.8-flash",
                    executorThinking = execThinking,
                    hasActiveBrowserSession = it.taskAgentState.hasActiveBrowserSession || it.preferences.taskModeEnabled,
                    currentUrl = it.taskAgentState.currentUrl,
                    pageTitle = it.taskAgentState.pageTitle,
                    poolState = taskPoolController.poolState.value
                )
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

    fun importStoryOrHistory(
        rawContent: String,
        preferredTitle: String? = null,
        rawMode: Boolean = false
    ): ChatSession? =
        importAllStoriesOrHistory(rawContent, preferredTitle, rawMode = rawMode).firstOrNull()

    fun importAllStoriesOrHistory(
        rawContent: String,
        preferredTitle: String? = null,
        rawMode: Boolean = false
    ): List<ChatSession> {
        val currentModel = _uiState.value.preferences.selectedModelId
        val importedResults = ChatHistoryImporter.parseAll(
            rawContent = rawContent,
            preferredTitle = preferredTitle,
            fallbackModelId = currentModel,
            rawMode = rawMode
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

    fun importFromWebStudio(
        rawMode: Boolean = false,
        onComplete: (imported: ChatSession?) -> Unit
    ) {
        if (!webViewController.hasAttachedWebView()) {
            onComplete(null)
            return
        }
        val fallbackUrl = _uiState.value.currentUrl
        webViewController.extractPageConversation(rawMode = rawMode) { title, payload ->
            val session = if (!payload.isNullOrBlank()) {
                upsertSyncedWebSession(
                    rawContent = payload,
                    preferredTitle = title,
                    sourceUrl = fallbackUrl,
                    switchToSession = true,
                    rawMode = rawMode
                )
            } else null
            onComplete(session)
        }
    }

    fun syncVisitedWebChatNow() {
        val state = _uiState.value
        if (!state.hasOpenedWebStudio || !webViewController.hasAttachedWebView()) return
        val activeWebUrl = state.currentUrl
        if (!ChatHistoryImporter.isSyncableAiStudioChatUrl(activeWebUrl)) return

        viewModelScope.launch {
            val (title, payload) = extractWebConversationSuspend()
            if (!payload.isNullOrBlank()) {
                upsertSyncedWebSession(
                    rawContent = payload,
                    preferredTitle = title,
                    sourceUrl = activeWebUrl,
                    switchToSession = false
                )
            }
        }
    }

    private fun scheduleWebChatAutoSync(targetUrl: String) {
        val targetKey = ChatHistoryImporter.canonicalSourceKey(targetUrl) ?: return
        autoSyncJob?.cancel()
        autoSyncJob = viewModelScope.launch {
            delay(1800L)
            if (_uiState.value.activeWorkspaceMode != StudioWorkspaceMode.WEB_STUDIO) return@launch
            if (ChatHistoryImporter.canonicalSourceKey(_uiState.value.currentUrl) != targetKey) return@launch

            var (title, payload) = extractWebConversationSuspend()
            if (payload.isNullOrBlank()) {
                delay(2600L)
                if (_uiState.value.activeWorkspaceMode != StudioWorkspaceMode.WEB_STUDIO) return@launch
                if (ChatHistoryImporter.canonicalSourceKey(_uiState.value.currentUrl) != targetKey) return@launch
                val retry = extractWebConversationSuspend()
                title = retry.first
                payload = retry.second
            }

            if (!payload.isNullOrBlank()) {
                upsertSyncedWebSession(
                    rawContent = payload,
                    preferredTitle = title,
                    sourceUrl = _uiState.value.currentUrl,
                    switchToSession = false
                )
            }
        }
    }

    private suspend fun extractWebConversationSuspend(): Pair<String?, String?> =
        suspendCancellableCoroutine { cont ->
            if (!webViewController.hasAttachedWebView()) {
                if (cont.isActive) cont.resume(null to null)
                return@suspendCancellableCoroutine
            }
            webViewController.extractPageConversation { title, payload ->
                if (cont.isActive) cont.resume(title to payload)
            }
        }

    internal fun upsertSyncedWebSession(
        rawContent: String,
        preferredTitle: String? = null,
        sourceUrl: String? = null,
        switchToSession: Boolean = false,
        rawMode: Boolean = false
    ): ChatSession? {
        val currentModel = _uiState.value.preferences.selectedModelId
        val importedResults = ChatHistoryImporter.parseAll(
            rawContent = rawContent,
            preferredTitle = preferredTitle,
            fallbackModelId = currentModel,
            sourceUrlOverride = sourceUrl,
            rawMode = rawMode
        )
        if (importedResults.isEmpty()) return null

        val primary = importedResults.first()
        val resolvedUrl = primary.session.sourceUrl
            ?: sourceUrl?.trim()?.takeIf { it.isNotBlank() && it != "null" }
        val canonicalKey = ChatHistoryImporter.canonicalSourceKey(resolvedUrl)
        if (!switchToSession && canonicalKey == null) {
            return null
        }

        val newMessages = primary.session.messages
        if (newMessages.isEmpty()) return null
        if (!switchToSession && ChatHistoryImporter.isInternalTaskProtocolSession(newMessages)) {
            return null
        }
        val newSig = buildMessagesSignature(newMessages) + "|" + primary.session.title + "|" + (canonicalKey ?: "")

        var resultSession: ChatSession? = null
        var shouldPersist = false
        var updatedSessionsToSave: List<ChatSession> = emptyList()

        _uiState.update { state ->
            val existing = findMatchingSession(
                sessions = state.chatSessions,
                canonicalKey = canonicalKey,
                candidate = primary.session
            )
            if (existing != null) {
                val existingSig = buildMessagesSignature(existing.messages) +
                    "|" + existing.title +
                    "|" + (ChatHistoryImporter.canonicalSourceKey(existing.sourceUrl) ?: "")
                val contentChanged = existingSig != newSig || (resolvedUrl != null && existing.sourceUrl == null)
                val mergedTitle = if (
                    primary.session.title.isNotBlank() &&
                    !primary.session.title.equals("Импортированный чат", ignoreCase = true)
                ) {
                    primary.session.title
                } else {
                    existing.title
                }
                val updatedExisting = existing.copy(
                    title = mergedTitle,
                    messages = newMessages,
                    isBuildMode = existing.isBuildMode || primary.session.isBuildMode,
                    sourceUrl = resolvedUrl ?: existing.sourceUrl,
                    updatedAtMillis = if (contentChanged) System.currentTimeMillis() else existing.updatedAtMillis
                )
                resultSession = updatedExisting
                if (contentChanged) {
                    shouldPersist = true
                }
                val replaced = (listOf(updatedExisting) + state.chatSessions.filterNot { it.id == existing.id })
                    .sortedByDescending { it.updatedAtMillis }
                updatedSessionsToSave = replaced

                when {
                    switchToSession -> state.copy(
                        activeChatId = updatedExisting.id,
                        chatMessages = updatedExisting.messages,
                        chatSessions = replaced,
                        isBuildMode = false,
                        isStreaming = false,
                        statusNotice = null,
                        composerText = "",
                        pendingAttachments = emptyList(),
                        activeWorkspaceMode = StudioWorkspaceMode.GEMINI_APP,
                        activeTab = StudioTab.STUDIO,
                        isTopBarExpanded = false
                    )
                    state.activeChatId == updatedExisting.id && !state.isStreaming && contentChanged -> state.copy(
                        chatMessages = updatedExisting.messages,
                        chatSessions = replaced
                    )
                    contentChanged -> state.copy(chatSessions = replaced)
                    else -> state
                }
            } else {
                val created = primary.session.copy(sourceUrl = resolvedUrl)
                resultSession = created
                shouldPersist = true
                val updatedList = (listOf(created) + state.chatSessions)
                    .sortedByDescending { it.updatedAtMillis }
                updatedSessionsToSave = updatedList

                if (switchToSession) {
                    state.copy(
                        activeChatId = created.id,
                        chatMessages = created.messages,
                        chatSessions = updatedList,
                        isBuildMode = false,
                        isStreaming = false,
                        statusNotice = null,
                        composerText = "",
                        pendingAttachments = emptyList(),
                        activeWorkspaceMode = StudioWorkspaceMode.GEMINI_APP,
                        activeTab = StudioTab.STUDIO,
                        isTopBarExpanded = false
                    )
                } else {
                    state.copy(chatSessions = updatedList)
                }
            }
        }

        if (switchToSession) {
            activeStreamJob?.cancel()
            lastUserAttachments = emptyList()
        }

        if (shouldPersist && updatedSessionsToSave.isNotEmpty()) {
            viewModelScope.launch {
                chatHistoryRepository.saveSessions(updatedSessionsToSave)
                if (switchToSession && !primary.systemInstruction.isNullOrBlank()) {
                    settingsRepository.setCustomSystemInstruction(primary.systemInstruction)
                }
            }
        }
        return resultSession
    }

    private fun findMatchingSession(
        sessions: List<ChatSession>,
        canonicalKey: String?,
        candidate: ChatSession
    ): ChatSession? {
        if (canonicalKey != null) {
            val byUrl = sessions.firstOrNull {
                ChatHistoryImporter.canonicalSourceKey(it.sourceUrl) == canonicalKey
            }
            if (byUrl != null) return byUrl
        }
        val firstCandidatePrompt = candidate.messages.firstOrNull { it.role == ChatRole.USER }?.text?.trim()
        if (!firstCandidatePrompt.isNullOrBlank()) {
            val byTitleAndFirstPrompt = sessions.firstOrNull { existing ->
                existing.sourceUrl == null &&
                    existing.title.equals(candidate.title, ignoreCase = true) &&
                    existing.messages.firstOrNull { it.role == ChatRole.USER }?.text?.trim() == firstCandidatePrompt
            }
            if (byTitleAndFirstPrompt != null) return byTitleAndFirstPrompt
        }
        return null
    }

    private fun buildMessagesSignature(messages: List<ChatMessage>): String =
        messages.joinToString("\u0001") { "${it.role.name}:${it.text.trim()}" }

    fun stopStreaming() {
        activeStreamJob?.cancel()
        activeStreamJob = null
        if (_uiState.value.preferences.usePlaygroundBridge) {
            viewModelScope.launch {
                webViewController.stopPlaygroundGeneration()
            }
        }
        if (_uiState.value.taskAgentState.isRunning || _uiState.value.taskAgentState.needsUserAttention || activeTaskJob != null) {
            stopTaskAgent()
            return
        }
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
        if (state.isStreaming || state.taskAgentState.isRunning) return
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

        val runTask = state.preferences.showTaskModeExperimental &&
            state.preferences.taskModeEnabled
        when {
            runTask -> startTaskAgent(
                goal = promptToSend,
                targetMessageId = modelPlaceholderId,
                attachments = attachments
            )
            state.preferences.usePlaygroundBridge -> launchPlaygroundBridgeMessage(
                modelPlaceholderId = modelPlaceholderId,
                userText = promptToSend,
                attachments = attachments
            )
            else -> launchStreamForMessage(
                modelPlaceholderId = modelPlaceholderId,
                history = historySnapshot,
                userText = promptToSend,
                attachments = attachments
            )
        }
    }

    // ---------- Gemini Task Mode (3-Window Playground Pool: Main + Low-1 <-> Low-2) ----------

    fun setTaskModeEnabled(enabled: Boolean) {
        _uiState.update { state ->
            state.copy(
                preferences = state.preferences.copy(taskModeEnabled = enabled),
                taskAgentState = state.taskAgentState.copy(
                    hasActiveBrowserSession = state.taskAgentState.hasActiveBrowserSession || enabled
                )
            )
        }
        viewModelScope.launch {
            settingsRepository.setTaskModeEnabled(enabled)
        }
        if (enabled && _uiState.value.preferences.usePlaygroundBridge) {
            warmUpTaskPool()
        }
    }

    fun warmUpTaskPool() {
        warmUpPoolJob?.cancel()
        warmUpPoolJob = viewModelScope.launch {
            taskPoolController.warmUpPool()
        }
    }

    fun onTaskPoolSlotStarted(slot: com.example.model.TaskPoolSlot, url: String?) {
        taskPoolController.onSlotPageStarted(slot, url)
    }

    fun onTaskPoolSlotFinished(slot: com.example.model.TaskPoolSlot) {
        viewModelScope.launch {
            taskPoolController.refreshSlotReadiness(slot)
        }
    }

    fun toggleTaskCardMinimized() {
        _uiState.update { state ->
            val current = state.taskAgentState
            state.copy(
                taskAgentState = current.copy(isCardMinimized = !current.isCardMinimized)
            )
        }
    }

    fun dismissTaskCard() {
        _uiState.update { state ->
            val current = state.taskAgentState
            if (current.isRunning || current.needsUserAttention) state
            else state.copy(
                taskAgentState = current.copy(
                    phase = TaskAgentPhase.IDLE,
                    isCardMinimized = false,
                    pendingConfirmation = null
                )
            )
        }
    }

    fun openTaskBrowser() {
        taskBrowserController.resumeDirectRouteIfNeeded()
        _uiState.update { state ->
            state.copy(
                taskAgentState = state.taskAgentState.copy(
                    hasActiveBrowserSession = true,
                    isBrowserVisible = true
                )
            )
        }
    }

    fun closeTaskBrowser() {
        taskBrowserController.flushCookies()
        if (!_uiState.value.taskAgentState.isRunning) {
            taskBrowserController.restoreDefaultVpnRoute()
        }
        _uiState.update { state ->
            state.copy(
                taskAgentState = state.taskAgentState.copy(isBrowserVisible = false)
            )
        }
    }

    fun onTaskBrowserUrlOrTitleChanged(url: String, title: String) {
        _uiState.update { state ->
            val current = state.taskAgentState
            state.copy(
                taskAgentState = current.copy(
                    currentUrl = url.ifBlank { current.currentUrl },
                    pageTitle = title.ifBlank { current.pageTitle }
                )
            )
        }
    }

    fun pauseTaskAgent() {
        activeTaskJob?.cancel()
        activeTaskJob = null
        taskBrowserController.stopLoading()
        taskBrowserController.flushCookies()
        viewModelScope.launch {
            taskPoolController.stopAllGeneration()
        }
        _uiState.update { state ->
            val current = state.taskAgentState
            if (!current.isRunning && current.phase != TaskAgentPhase.PAUSED_FOR_HUMAN) {
                return@update state.copy(
                    taskAgentState = current.copy(
                        hasActiveBrowserSession = true,
                        isBrowserVisible = true
                    )
                )
            }
            val nextLogs = current.stepLogs + TaskStepLog(
                stepNumber = current.stepCount,
                actor = "Вы",
                summary = "Пауза — ручное управление браузером",
                url = current.currentUrl,
                isPauseOrError = true
            )
            state.copy(
                isStreaming = false,
                statusNotice = null,
                taskAgentState = current.copy(
                    phase = TaskAgentPhase.PAUSED_BY_USER,
                    isBrowserVisible = true,
                    pauseReason = "Пауза: войдите на сайт или примите куки, затем нажмите «Продолжить».",
                    stepLogs = nextLogs
                )
            )
        }
    }

    fun resumeTaskAgent() {
        val stateSnapshot = _uiState.value
        val currentTask = stateSnapshot.taskAgentState
        if (!currentTask.isPaused || currentTask.goal.isBlank()) return
        val targetMsgId = currentTask.targetMessageId ?: return

        taskBrowserController.flushCookies()
        taskBrowserController.resumeDirectRouteIfNeeded()
        val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
            requested = stateSnapshot.preferences.thinkingLevel,
            usePlayground = stateSnapshot.preferences.usePlaygroundBridge
        )
        val resumedState = currentTask.copy(
            phase = TaskAgentPhase.EXECUTING_STEP,
            commanderThinking = cmdThinking,
            executorThinking = execThinking,
            isBrowserVisible = false,
            pauseReason = null,
            stepLogs = currentTask.stepLogs + TaskStepLog(
                stepNumber = currentTask.stepCount,
                actor = "Вы",
                summary = "Управление возвращено",
                url = currentTask.currentUrl
            )
        )
        _uiState.update {
            it.copy(
                isStreaming = true,
                statusNotice = null,
                taskAgentState = resumedState
            )
        }
        launchTaskRunner(initialState = resumedState, isResuming = true, targetMessageId = targetMsgId)
    }

    fun confirmPendingTaskAction() {
        val stateSnapshot = _uiState.value
        val currentTask = stateSnapshot.taskAgentState
        val pending = currentTask.pendingConfirmation ?: return
        val targetMsgId = currentTask.targetMessageId ?: return

        taskBrowserController.flushCookies()
        taskBrowserController.resumeDirectRouteIfNeeded()
        val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
            requested = stateSnapshot.preferences.thinkingLevel,
            usePlayground = stateSnapshot.preferences.usePlaygroundBridge
        )
        val confirmedState = currentTask.copy(
            phase = TaskAgentPhase.EXECUTING_STEP,
            commanderThinking = cmdThinking,
            executorThinking = execThinking,
            isBrowserVisible = false,
            pauseReason = null,
            pendingConfirmation = null,
            stepLogs = currentTask.stepLogs + TaskStepLog(
                stepNumber = currentTask.stepCount,
                actor = "Вы",
                summary = "Подтверждено: ${pending.title}",
                url = currentTask.currentUrl
            )
        )
        _uiState.update {
            it.copy(
                isStreaming = true,
                statusNotice = null,
                taskAgentState = confirmedState
            )
        }
        launchTaskRunner(
            initialState = confirmedState,
            isResuming = true,
            approvedPendingAction = pending,
            targetMessageId = targetMsgId
        )
    }

    fun cancelPendingTaskAction() {
        val currentTask = _uiState.value.taskAgentState
        if (!currentTask.isAwaitingConfirmation) return
        val cancelledState = currentTask.copy(
            phase = TaskAgentPhase.PAUSED_BY_USER,
            pauseReason = "Действие отменено пользователем. Откройте браузер или нажмите «Продолжить» / Стоп.",
            pendingConfirmation = null,
            stepLogs = currentTask.stepLogs + TaskStepLog(
                stepNumber = currentTask.stepCount,
                actor = "Вы",
                summary = "Оплата / заказ отменён пользователем",
                url = currentTask.currentUrl,
                isPauseOrError = true
            )
        )
        _uiState.update {
            it.copy(
                isStreaming = false,
                statusNotice = null,
                taskAgentState = cancelledState
            )
        }
    }

    fun stopTaskAgent() {
        activeTaskJob?.cancel()
        activeTaskJob = null
        taskBrowserController.stopLoading()
        taskBrowserController.flushCookies()
        taskBrowserController.restoreDefaultVpnRoute()
        viewModelScope.launch {
            taskPoolController.stopAllGeneration()
        }
        _uiState.update { state ->
            val currentTask = state.taskAgentState
            val updatedMsgs = state.chatMessages.map { msg ->
                if (msg.isStreaming || msg.id == currentTask.targetMessageId) {
                    val stoppedText = msg.text.ifBlank {
                        "Выполнение задачи остановлено на шаге ${currentTask.stepCount} (${currentTask.currentUrl})."
                    }
                    msg.copy(text = stoppedText, isStreaming = false)
                } else {
                    msg
                }
            }
            state.copy(
                chatMessages = updatedMsgs,
                isStreaming = false,
                statusNotice = null,
                taskAgentState = currentTask.copy(
                    phase = if (currentTask.stepCount > 0) TaskAgentPhase.COMPLETED else TaskAgentPhase.IDLE,
                    isBrowserVisible = false,
                    pauseReason = null,
                    pendingConfirmation = null
                )
            )
        }
        persistActiveSession()
    }

    private fun startTaskAgent(
        goal: String,
        targetMessageId: String,
        attachments: List<ChatAttachment> = emptyList()
    ) {
        activeTaskJob?.cancel()
        val snapshot = _uiState.value
        val currentBrowser = snapshot.taskAgentState
        val usePlayground = snapshot.preferences.usePlaygroundBridge
        val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
            requested = snapshot.preferences.thinkingLevel,
            usePlayground = usePlayground
        )
        val initialTask = TaskAgentState(
            phase = TaskAgentPhase.PLANNING,
            goal = goal,
            commanderModelId = "gemini-4-hydrogen",
            commanderThinking = cmdThinking,
            executorModelId = if (usePlayground) "gemini-4-hydrogen" else "gemini-3.8-flash",
            executorThinking = execThinking,
            currentUrl = currentBrowser.currentUrl,
            pageTitle = currentBrowser.pageTitle,
            hasActiveBrowserSession = true,
            isBrowserVisible = false,
            targetMessageId = targetMessageId,
            plannerChatUrl = null,
            poolState = taskPoolController.poolState.value,
            latestScreenshotBase64 = currentBrowser.latestScreenshotBase64
        )
        _uiState.update { it.copy(taskAgentState = initialTask) }
        launchTaskRunner(
            initialState = initialTask,
            isResuming = false,
            targetMessageId = targetMessageId,
            attachments = attachments
        )
    }

    internal fun resolveTaskThinkingLevels(
        requested: ThinkingLevel,
        usePlayground: Boolean = false
    ): Pair<ThinkingLevel, ThinkingLevel> {
        val commander = GeminiApiClient.resolveEffectiveThinkingLevel("gemini-4-hydrogen", requested)
        val executor = if (usePlayground) {
            ThinkingLevel.LOW
        } else {
            GeminiApiClient.resolveEffectiveThinkingLevel("gemini-3.8-flash", requested)
        }
        return commander to executor
    }

    private fun launchTaskRunner(
        initialState: TaskAgentState,
        isResuming: Boolean,
        approvedPendingAction: PendingCriticalAction? = null,
        targetMessageId: String,
        attachments: List<ChatAttachment> = emptyList()
    ) {
        val prefs = _uiState.value.preferences
        val apiKey = prefs.geminiApiKey
        val usePlayground = prefs.usePlaygroundBridge

        val onTaskStateChange: (TaskAgentState) -> Unit = { updatedTask ->
            _uiState.update { state ->
                val stopStreamingSpinner = updatedTask.needsUserAttention
                val keepMinimized = (updatedTask.isCardMinimized || state.taskAgentState.isCardMinimized) &&
                    !updatedTask.isAwaitingConfirmation
                state.copy(
                    isStreaming = if (stopStreamingSpinner) false else state.isStreaming,
                    taskAgentState = updatedTask.copy(
                        isBrowserVisible = updatedTask.isBrowserVisible || state.taskAgentState.isBrowserVisible,
                        isCardMinimized = keepMinimized,
                        poolState = taskPoolController.poolState.value
                    )
                )
            }
        }
        val onTaskThoughtDelta: (String) -> Unit = { delta ->
            _uiState.update { state ->
                val updated = state.chatMessages.map { msg ->
                    if (msg.id == targetMessageId) {
                        msg.copy(thinkingText = msg.thinkingText + delta)
                    } else {
                        msg
                    }
                }
                state.copy(chatMessages = updated)
            }
        }
        val onTaskStatusNotice: (String?) -> Unit = { notice ->
            _uiState.update { it.copy(statusNotice = notice) }
        }
        val onTaskCompleted: (String, TaskAgentState) -> Unit = { finalAnswer, finalState ->
            taskBrowserController.restoreDefaultVpnRoute()
            _uiState.update { state ->
                val updated = state.chatMessages.map { msg ->
                    if (msg.id == targetMessageId) {
                        msg.copy(text = finalAnswer, isStreaming = false, isError = false)
                    } else {
                        msg
                    }
                }
                state.copy(
                    chatMessages = updated,
                    isStreaming = false,
                    statusNotice = null,
                    taskAgentState = finalState.copy(
                        isBrowserVisible = false,
                        isCardMinimized = true,
                        pendingConfirmation = null
                    )
                )
            }
            persistActiveSession()
        }
        val onTaskError: (String, TaskAgentState) -> Unit = { errMsg, finalState ->
            taskBrowserController.restoreDefaultVpnRoute()
            _uiState.update { state ->
                val updated = state.chatMessages.map { msg ->
                    if (msg.id == targetMessageId) {
                        msg.copy(
                            text = if (msg.text.isBlank()) errMsg else "${msg.text}\n\n$errMsg",
                            isStreaming = false,
                            isError = true
                        )
                    } else {
                        msg
                    }
                }
                state.copy(
                    chatMessages = updated,
                    isStreaming = false,
                    statusNotice = null,
                    taskAgentState = finalState
                )
            }
            persistActiveSession()
        }

        activeTaskJob = viewModelScope.launch {
            if (usePlayground) {
                TaskAgentRunner.runViaPlayground(
                    initialState = initialState,
                    isResuming = isResuming,
                    approvedPendingAction = approvedPendingAction,
                    attachments = attachments,
                    poolController = taskPoolController,
                    poolResetScope = viewModelScope,
                    browserController = taskBrowserController,
                    onStateChange = onTaskStateChange,
                    onThoughtDelta = onTaskThoughtDelta,
                    onStatusNotice = onTaskStatusNotice,
                    onCompleted = onTaskCompleted,
                    onError = onTaskError
                )
            } else {
                TaskAgentRunner.run(
                    apiKey = apiKey,
                    initialState = initialState,
                    isResuming = isResuming,
                    approvedPendingAction = approvedPendingAction,
                    browserController = taskBrowserController,
                    onStateChange = onTaskStateChange,
                    onThoughtDelta = onTaskThoughtDelta,
                    onStatusNotice = onTaskStatusNotice,
                    onCompleted = onTaskCompleted,
                    onError = onTaskError
                )
            }
        }
    }

    fun regenerateLastResponse() {
        val state = _uiState.value
        if (state.isStreaming || state.taskAgentState.isRunning) return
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

        when {
            state.preferences.showTaskModeExperimental && state.preferences.taskModeEnabled -> {
                startTaskAgent(
                    goal = lastUserMsg.text,
                    targetMessageId = modelPlaceholderId,
                    attachments = lastUserAttachments
                )
            }
            state.preferences.usePlaygroundBridge -> {
                launchPlaygroundBridgeMessage(
                    modelPlaceholderId = modelPlaceholderId,
                    userText = lastUserMsg.text,
                    attachments = lastUserAttachments
                )
            }
            else -> {
                launchStreamForMessage(
                    modelPlaceholderId = modelPlaceholderId,
                    history = priorHistory,
                    userText = lastUserMsg.text,
                    attachments = lastUserAttachments
                )
            }
        }
    }

    fun refreshPlaygroundReadiness() {
        val state = _uiState.value
        if (!state.preferences.usePlaygroundBridge || !webViewController.hasAttachedWebView()) return
        if (state.activeWorkspaceMode == StudioWorkspaceMode.ARENA_WEB) return
        readinessPollJob?.cancel()
        readinessPollJob = viewModelScope.launch {
            // Poll briefly so Angular SPA hydration completing after onPageFinished always flips READY
            for (attempt in 0 until 24) {
                val cur = _uiState.value
                if (!cur.preferences.usePlaygroundBridge || !webViewController.hasAttachedWebView()) return@launch
                if (cur.activeWorkspaceMode == StudioWorkspaceMode.ARENA_WEB) return@launch

                val readiness = webViewController.inspectPlaygroundReadiness()
                val mappedStatus = when {
                    readiness.status == PlaygroundStatus.WRONG_PAGE &&
                        (readiness.url.isBlank() || readiness.url == "about:blank") -> PlaygroundStatus.LOADING
                    else -> readiness.status
                }
                _uiState.update { it.copy(playgroundStatus = mappedStatus) }
                if (mappedStatus == PlaygroundStatus.READY || mappedStatus == PlaygroundStatus.LOGIN_REQUIRED) {
                    return@launch
                }
                if (readiness.status == PlaygroundStatus.WRONG_PAGE &&
                    readiness.url.startsWith("http") &&
                    !readiness.url.contains("aistudio.google.com", ignoreCase = true)
                ) {
                    return@launch
                }
                delay(500L)
            }
        }
    }

    private fun launchPlaygroundBridgeMessage(
        modelPlaceholderId: String,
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
            try {
                // 1. Wait briefly for background Playground WebView to finish loading
                var readiness = webViewController.inspectPlaygroundReadiness()
                if (readiness.status == PlaygroundStatus.WRONG_PAGE) {
                    webViewController.openNewPlaygroundChat(temporary = false)
                    delay(800L)
                    readiness = webViewController.inspectPlaygroundReadiness()
                }
                val waitDeadline = System.currentTimeMillis() + 20_000L
                while (readiness.status == PlaygroundStatus.LOADING && System.currentTimeMillis() < waitDeadline) {
                    _uiState.update {
                        it.copy(
                            playgroundStatus = PlaygroundStatus.LOADING,
                            statusNotice = getApplication<Application>().getString(R.string.playground_waiting_load)
                        )
                    }
                    delay(450L)
                    readiness = webViewController.inspectPlaygroundReadiness()
                }
                _uiState.update { it.copy(playgroundStatus = readiness.status) }

                if (readiness.status == PlaygroundStatus.LOGIN_REQUIRED) {
                    val msg = getApplication<Application>().getString(R.string.playground_login_needed_msg)
                    failPlaygroundMessage(modelPlaceholderId, msg, PlaygroundStatus.LOGIN_REQUIRED)
                    return@launch
                }
                if (readiness.status != PlaygroundStatus.READY) {
                    failPlaygroundMessage(
                        modelPlaceholderId = modelPlaceholderId,
                        errorMessage = getApplication<Application>().getString(R.string.playground_waiting_load),
                        status = readiness.status
                    )
                    return@launch
                }

                // 2. Submit prompt & attachments directly to Playground DOM (with 1 clean retry on internal error)
                val config = PlaygroundSendConfig(
                    promptText = userText,
                    attachments = attachments,
                    modelLabel = StudioCatalog.modelById(prefs.selectedModelId).label,
                    thinkingLevel = prefs.thinkingLevel,
                    systemInstruction = combinedSystemInstruction,
                    googleSearchEnabled = prefs.googleSearchEnabled,
                    urlContextEnabled = prefs.urlContextEnabled,
                    codeExecutionEnabled = prefs.codeExecutionEnabled,
                    structuredOutputEnabled = prefs.structuredOutputEnabled,
                    structuredOutputSchemaJson = prefs.structuredOutputSchemaJson
                )

                var attempt = 0
                while (attempt < 2) {
                    val sendResult = webViewController.sendPromptToPlayground(config)
                    if (!sendResult.sent) {
                        val nextStatus = if (sendResult.status == "LOGIN_REQUIRED") {
                            PlaygroundStatus.LOGIN_REQUIRED
                        } else {
                            PlaygroundStatus.LOADING
                        }
                        val errText = if (nextStatus == PlaygroundStatus.LOGIN_REQUIRED) {
                            getApplication<Application>().getString(R.string.playground_login_needed_msg)
                        } else {
                            sendResult.message ?: "Не удалось отправить запрос в AI Studio Playground (${sendResult.status})."
                        }
                        failPlaygroundMessage(modelPlaceholderId, errText, nextStatus)
                        return@launch
                    }

                    _uiState.update {
                        it.copy(playgroundStatus = PlaygroundStatus.READY, statusNotice = null)
                    }

                    // 3. Stream thoughts + answer live from Playground DOM
                    var lastThought = ""
                    var lastAnswer = ""
                    var idleTicks = 0
                    val streamDeadline = System.currentTimeMillis() + 180_000L
                    var shouldRetryInternalError = false

                    while (System.currentTimeMillis() < streamDeadline) {
                        delay(220L)
                        val snap: PlaygroundPollSnapshot = webViewController.pollPlaygroundTurn(sendResult.beforeTurnCount)
                        if (snap.status == "LOGIN_REQUIRED") {
                            val msg = getApplication<Application>().getString(R.string.playground_login_needed_msg)
                            failPlaygroundMessage(modelPlaceholderId, msg, PlaygroundStatus.LOGIN_REQUIRED)
                            return@launch
                        }

                        val thoughtChanged = snap.thoughtText != lastThought
                        val answerChanged = snap.answerText != lastAnswer
                        if (thoughtChanged || answerChanged || snap.sources.isNotEmpty()) {
                            lastThought = snap.thoughtText
                            lastAnswer = snap.answerText
                            _uiState.update { current ->
                                val updated = current.chatMessages.map { msg ->
                                    if (msg.id == modelPlaceholderId) {
                                        msg.copy(
                                            thinkingText = if (snap.thoughtText.isNotBlank()) snap.thoughtText else msg.thinkingText,
                                            text = if (snap.answerText.isNotBlank()) snap.answerText else msg.text,
                                            groundingSources = if (snap.sources.isNotEmpty()) snap.sources else msg.groundingSources
                                        )
                                    } else {
                                        msg
                                    }
                                }
                                current.copy(chatMessages = updated, statusNotice = null)
                            }
                        }

                        val readyToFinish = !snap.isGenerating && (snap.answerText.isNotBlank() || snap.errorText != null)
                        if (readyToFinish && !thoughtChanged && !answerChanged) {
                            idleTicks++
                        } else {
                            idleTicks = 0
                        }

                        if (readyToFinish && idleTicks >= 5) {
                            val isTransientInternal = snap.answerText.isBlank() &&
                                snap.errorText?.contains("internal", ignoreCase = true) == true
                            if (isTransientInternal && attempt == 0) {
                                shouldRetryInternalError = true
                                break
                            }
                            val finalAnswer = snap.answerText.ifBlank { snap.errorText.orEmpty() }
                            val finalIsError = snap.answerText.isBlank() && !snap.errorText.isNullOrBlank()
                            _uiState.update { current ->
                                val updated = current.chatMessages.map { msg ->
                                    if (msg.id == modelPlaceholderId) {
                                        msg.copy(
                                            thinkingText = if (snap.thoughtText.isNotBlank()) snap.thoughtText else msg.thinkingText,
                                            text = finalAnswer,
                                            groundingSources = if (snap.sources.isNotEmpty()) snap.sources else msg.groundingSources,
                                            isStreaming = false,
                                            isError = finalIsError
                                        )
                                    } else {
                                        msg
                                    }
                                }
                                current.copy(
                                    chatMessages = updated,
                                    isStreaming = false,
                                    statusNotice = null,
                                    playgroundStatus = PlaygroundStatus.READY
                                )
                            }
                            persistActiveSession()
                            return@launch
                        }
                    }

                    if (!shouldRetryInternalError) break
                    attempt++
                    _uiState.update {
                        it.copy(statusNotice = "Временный сбой Playground — повторяю отправку…")
                    }
                    delay(900L)
                }

                // Timeout fallback
                _uiState.update { current ->
                    val updated = current.chatMessages.map { msg ->
                        if (msg.id == modelPlaceholderId) {
                            msg.copy(
                                text = msg.text.ifBlank { "Истекло время ожидания ответа от AI Studio Playground." },
                                isStreaming = false,
                                isError = msg.text.isBlank()
                            )
                        } else {
                            msg
                        }
                    }
                    current.copy(chatMessages = updated, isStreaming = false, statusNotice = null)
                }
                persistActiveSession()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                failPlaygroundMessage(
                    modelPlaceholderId = modelPlaceholderId,
                    errorMessage = t.message ?: "Ошибка связи с AI Studio Playground.",
                    status = PlaygroundStatus.LOADING
                )
            }
        }
    }

    private fun failPlaygroundMessage(
        modelPlaceholderId: String,
        errorMessage: String,
        status: PlaygroundStatus
    ) {
        _uiState.update { current ->
            val updated = current.chatMessages.map { msg ->
                if (msg.id == modelPlaceholderId) {
                    msg.copy(
                        text = if (msg.text.isBlank()) errorMessage else "${msg.text}\n\n$errorMessage",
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
                statusNotice = null,
                playgroundStatus = status
            )
        }
        persistActiveSession()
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
                includeThoughts = prefs.showThinkingInChat,
                structuredOutputEnabled = prefs.structuredOutputEnabled,
                structuredOutputSchemaJson = prefs.structuredOutputSchemaJson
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
                messages = cleanMessages,
                sourceUrl = existing?.sourceUrl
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

    // ---------- Settings & Preferences ----------

    fun setGeminiApiKey(apiKey: String) {
        viewModelScope.launch { settingsRepository.setGeminiApiKey(apiKey) }
    }

    fun setSelectedModelId(modelId: String) {
        viewModelScope.launch { settingsRepository.setSelectedModelId(modelId) }
    }

    fun setThinkingLevel(level: ThinkingLevel) {
        _uiState.update { state ->
            val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
                requested = level,
                usePlayground = state.preferences.usePlaygroundBridge
            )
            state.copy(
                preferences = state.preferences.copy(thinkingLevel = level),
                taskAgentState = state.taskAgentState.copy(
                    commanderThinking = cmdThinking,
                    executorThinking = execThinking
                )
            )
        }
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

    fun setCustomSystemInstruction(instruction: String) {
        _uiState.update { it.copy(preferences = it.preferences.copy(customSystemInstruction = instruction)) }
        viewModelScope.launch { settingsRepository.setCustomSystemInstruction(instruction) }
    }

    fun setUsePlaygroundBridge(enabled: Boolean) {
        _uiState.update { state ->
            val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
                requested = state.preferences.thinkingLevel,
                usePlayground = enabled
            )
            state.copy(
                preferences = state.preferences.copy(usePlaygroundBridge = enabled),
                taskAgentState = state.taskAgentState.copy(
                    commanderThinking = cmdThinking,
                    executorModelId = if (enabled) "gemini-4-hydrogen" else "gemini-3.8-flash",
                    executorThinking = execThinking
                )
            )
        }
        viewModelScope.launch { settingsRepository.setUsePlaygroundBridge(enabled) }
        if (enabled) {
            refreshPlaygroundReadiness()
            if (_uiState.value.preferences.taskModeEnabled && _uiState.value.preferences.showTaskModeExperimental) {
                warmUpTaskPool()
            }
        }
    }

    fun setStructuredOutputEnabled(enabled: Boolean) {
        _uiState.update { it.copy(preferences = it.preferences.copy(structuredOutputEnabled = enabled)) }
        viewModelScope.launch { settingsRepository.setStructuredOutputEnabled(enabled) }
    }

    fun setStructuredOutputSchemaJson(schemaJson: String) {
        val trimmed = schemaJson.trim()
        _uiState.update { it.copy(preferences = it.preferences.copy(structuredOutputSchemaJson = trimmed)) }
        viewModelScope.launch { settingsRepository.setStructuredOutputSchemaJson(trimmed) }
    }

    fun setShowTaskModeExperimental(enabled: Boolean) {
        _uiState.update {
            it.copy(
                preferences = it.preferences.copy(
                    showTaskModeExperimental = enabled,
                    taskModeEnabled = if (enabled) it.preferences.taskModeEnabled else false
                )
            )
        }
        viewModelScope.launch {
            settingsRepository.setShowTaskModeExperimental(enabled)
            if (!enabled) {
                settingsRepository.setTaskModeEnabled(false)
            }
        }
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
            val isLoginUrl = url?.contains("accounts.google.com", ignoreCase = true) == true
            val isAlreadyOnAiStudio = it.playgroundStatus == PlaygroundStatus.READY &&
                url?.contains("aistudio.google.com", ignoreCase = true) == true
            it.copy(
                currentUrl = url ?: it.currentUrl,
                isLoading = true,
                hasError = false,
                errorDescription = null,
                canGoBack = canBack,
                canGoForward = canForward,
                playgroundStatus = when {
                    it.preferences.usePlaygroundBridge && isLoginUrl -> PlaygroundStatus.LOGIN_REQUIRED
                    it.preferences.usePlaygroundBridge &&
                        it.activeWorkspaceMode != StudioWorkspaceMode.ARENA_WEB &&
                        !isAlreadyOnAiStudio -> PlaygroundStatus.LOADING
                    else -> it.playgroundStatus
                }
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
        if (progress >= 95 && _uiState.value.playgroundStatus != PlaygroundStatus.READY) {
            refreshPlaygroundReadiness()
        }
    }

    fun onPageTitle(title: String?) {
        if (!title.isNullOrBlank()) {
            _uiState.update { it.copy(pageTitle = title) }
        }
    }

    fun onHistoryUpdated(url: String?, canBack: Boolean, canForward: Boolean) {
        val prevUrl = _uiState.value.currentUrl
        val nextUrl = url?.takeIf { it.startsWith("http") } ?: prevUrl
        _uiState.update { state ->
            state.copy(
                currentUrl = nextUrl,
                canGoBack = canBack,
                canGoForward = canForward
            )
        }
        if (_uiState.value.preferences.usePlaygroundBridge &&
            nextUrl.contains("aistudio.google.com", ignoreCase = true)
        ) {
            refreshPlaygroundReadiness()
        }
        if (nextUrl != prevUrl &&
            _uiState.value.activeWorkspaceMode == StudioWorkspaceMode.WEB_STUDIO &&
            ChatHistoryImporter.isSyncableAiStudioChatUrl(nextUrl)
        ) {
            scheduleWebChatAutoSync(nextUrl)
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
        refreshPlaygroundReadiness()
        if (_uiState.value.activeWorkspaceMode == StudioWorkspaceMode.WEB_STUDIO) {
            if (safeUrl.contains("aistudio.google.com", ignoreCase = true)) {
                viewModelScope.launch {
                    webViewController.disableTemporaryChat()
                }
            }
            if (ChatHistoryImporter.isSyncableAiStudioChatUrl(safeUrl)) {
                scheduleWebChatAutoSync(safeUrl)
            }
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
