package com.example.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ChatHistoryImporter
import com.example.data.ChatHistoryRepository
import com.example.data.GeminiApiClient
import com.example.data.GeminiStreamEvent
import com.example.data.SettingsRepository
import com.example.data.StudioPreferences
import com.example.data.TaskAgentProtocol
import com.example.data.TaskAgentRunner
import com.example.data.TaskCheckpointStore
import com.example.data.WebGroundingEngine
import com.example.model.AppThemeMode
import com.example.model.AttachmentUploadStatus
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
import com.example.model.TaskEngineProfile
import com.example.model.TaskStepLog
import com.example.model.ThinkingLevel
import com.example.model.VideoProcessingMode
import com.example.model.VisitedPage
import com.example.R
import com.example.service.TaskBackgroundKeepAliveService
import com.example.ui.components.MediaAttachmentHelper
import com.example.ui.webview.PlaygroundExtractedImage
import com.example.ui.webview.PlaygroundPollSnapshot
import com.example.ui.webview.PlaygroundSendConfig
import com.example.ui.webview.PlaygroundStatus
import com.example.ui.webview.PlaygroundUploadProbe
import com.example.ui.webview.PlaygroundWebBridge
import com.example.ui.webview.StudioWebViewController
import com.example.ui.webview.TaskBrowserController
import com.example.ui.webview.TaskNetworkRouter
import com.example.ui.webview.TaskPlaygroundPoolController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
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
    val attachmentError: String? = null,
    val isStreaming: Boolean = false,
    val statusNotice: String? = null,
    val playgroundStatus: PlaygroundStatus = PlaygroundStatus.LOADING,
    val isBuildMode: Boolean = false,
    val taskAgentState: TaskAgentState = TaskAgentState(),
    val hasSavedAccountBrowserSession: Boolean = false,
    val isInitialized: Boolean = false
)

class StudioViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepository = SettingsRepository(application.applicationContext)
    private val chatHistoryRepository = ChatHistoryRepository(application.applicationContext)
    private val taskCheckpointStore = TaskCheckpointStore(application.applicationContext)
    val webViewController = StudioWebViewController()
    val taskBrowserController = TaskBrowserController()
    val taskPoolController = TaskPlaygroundPoolController()

    private var activeStreamJob: Job? = null
    private var activeTaskJob: Job? = null
    private var autoSyncJob: Job? = null
    private var warmUpPoolJob: Job? = null
    private var readinessPollJob: Job? = null
    private var activeAttachmentPrepareJob: Job? = null
    private var activeAttachmentUploadJob: Job? = null
    private var preparedAttachmentsById = mutableMapOf<String, ChatAttachment>()
    private val rejectedSafetyErrorsById = mutableMapOf<String, String>()
    private var preUploadedBatchSignature: String? = null
    private var lastUserAttachments: List<ChatAttachment> = emptyList()
    private var lastKeepAliveKey: String? = null
    private val savedAccountTaskStates = mutableMapOf<String, TaskAgentState>()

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
            TaskBackgroundKeepAliveService.stopRequests.collect {
                if (_uiState.value.preferences.keepTabsAliveScreenOff) {
                    settingsRepository.setKeepTabsAliveScreenOff(false)
                    _uiState.update { it.copy(preferences = it.preferences.copy(keepTabsAliveScreenOff = false)) }
                }
                if (_uiState.value.taskAgentState.isRunning || _uiState.value.taskAgentState.needsUserAttention) {
                    stopTaskAgent()
                } else {
                    syncBackgroundKeepAliveService()
                }
            }
        }
        viewModelScope.launch {
            val rawPrefs = settingsRepository.preferencesFlow.first()
            if (rawPrefs.taskModeEnabled) {
                settingsRepository.setTaskModeEnabled(false)
            }
            val initialPrefs = resolveColdLaunchPreferences(rawPrefs)
            val savedSessions = chatHistoryRepository.loadSessions()
            val initialAuthUser = PlaygroundWebBridge.normalizeAuthUserValue(initialPrefs.preferredGoogleAuthUser)
            val savedCheckpoint = taskCheckpointStore.load(initialAuthUser)
            val savedBrowser = taskCheckpointStore.loadBrowserSession(initialAuthUser)
            webViewController.preferredGoogleAuthUser = initialAuthUser
            taskPoolController.setPreferredGoogleAuthUser(initialAuthUser)
            taskBrowserController.switchAccountSession(initialAuthUser)
            if (savedBrowser != null) {
                taskBrowserController.importPersistedSession(initialAuthUser, savedBrowser)
            }
            val startUrl = PlaygroundWebBridge.applyGoogleAuthUser(
                PlaygroundWebBridge.stripTemporaryChatParam(
                    StudioCatalog.sectionById(initialPrefs.startSectionId).url
                ),
                initialAuthUser
            )
            val profile = initialPrefs.taskEngineProfile
            val (initCmdThinking, initExecThinking) = resolveTaskThinkingLevels(
                requested = initialPrefs.thinkingLevel,
                usePlayground = initialPrefs.usePlaygroundBridge,
                profile = profile
            )

            _uiState.update {
                val restoredTaskState = when {
                    savedCheckpoint != null && savedCheckpoint.goal.isNotBlank() && savedCheckpoint.isPaused -> {
                        val resolvedUrl = if (savedCheckpoint.currentUrl.startsWith("http")) {
                            savedCheckpoint.currentUrl
                        } else {
                            savedBrowser?.currentUrl?.takeIf { it.startsWith("http") }
                                ?: savedCheckpoint.currentUrl
                        }
                        savedCheckpoint.copy(
                            engineProfile = profile,
                            commanderModelId = resolveCommanderModelId(profile),
                            commanderThinking = initCmdThinking,
                            executorModelId = resolveExecutorModelId(profile),
                            executorThinking = initExecThinking,
                            currentUrl = resolvedUrl,
                            pageTitle = savedCheckpoint.pageTitle.ifBlank { savedBrowser?.pageTitle.orEmpty() },
                            hasResumableCheckpoint = true,
                            poolState = taskPoolController.poolState.value
                        )
                    }
                    savedBrowser != null && (savedBrowser.hasActiveBrowserSession || savedBrowser.currentUrl.startsWith("http")) -> {
                        it.taskAgentState.copy(
                            engineProfile = profile,
                            commanderModelId = resolveCommanderModelId(profile),
                            commanderThinking = initCmdThinking,
                            executorModelId = resolveExecutorModelId(profile),
                            executorThinking = initExecThinking,
                            currentUrl = savedBrowser.currentUrl,
                            pageTitle = savedBrowser.pageTitle,
                            hasActiveBrowserSession = savedBrowser.hasActiveBrowserSession || savedBrowser.currentUrl.startsWith("http"),
                            poolState = taskPoolController.poolState.value
                        )
                    }
                    else -> {
                        it.taskAgentState.copy(
                            engineProfile = profile,
                            commanderModelId = resolveCommanderModelId(profile),
                            commanderThinking = initCmdThinking,
                            executorModelId = resolveExecutorModelId(profile),
                            executorThinking = initExecThinking,
                            hasActiveBrowserSession = false,
                            poolState = taskPoolController.poolState.value
                        )
                    }
                }
                if (restoredTaskState.hasActiveBrowserSession || restoredTaskState.goal.isNotBlank() || restoredTaskState.currentUrl.startsWith("http")) {
                    savedAccountTaskStates[initialAuthUser] = restoredTaskState.copy(isBrowserVisible = false)
                }
                it.copy(
                    preferences = initialPrefs,
                    activeWorkspaceMode = StudioWorkspaceMode.GEMINI_APP,
                    hasOpenedWebStudio = false,
                    chatSessions = savedSessions,
                    initialUrl = startUrl,
                    currentUrl = startUrl,
                    pageTitle = StudioWorkspaceMode.GEMINI_APP.label,
                    taskAgentState = restoredTaskState,
                    hasSavedAccountBrowserSession = hasSavedBrowserSessions(),
                    isInitialized = true
                )
            }
            syncBackgroundKeepAliveService()
            settingsRepository.preferencesFlow.collect { prefs ->
                val curProfile = prefs.taskEngineProfile
                val normalizedAuth = PlaygroundWebBridge.normalizeAuthUserValue(prefs.preferredGoogleAuthUser)
                webViewController.preferredGoogleAuthUser = normalizedAuth
                taskPoolController.setPreferredGoogleAuthUser(normalizedAuth)
                val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
                    requested = prefs.thinkingLevel,
                    usePlayground = prefs.usePlaygroundBridge,
                    profile = curProfile
                )
                _uiState.update {
                    it.copy(
                        preferences = prefs,
                        taskAgentState = it.taskAgentState.copy(
                            engineProfile = curProfile,
                            commanderModelId = resolveCommanderModelId(curProfile),
                            commanderThinking = cmdThinking,
                            executorModelId = resolveExecutorModelId(curProfile),
                            executorThinking = execThinking,
                            hasActiveBrowserSession = it.taskAgentState.hasActiveBrowserSession || prefs.taskModeEnabled
                        )
                    )
                }
                syncBackgroundKeepAliveService()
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
                (_uiState.value.preferences.taskModeEnabled ||
                    taskPoolController.poolState.value.needsLoginFor(_uiState.value.preferences.taskEngineProfile))
            ) {
                viewModelScope.launch {
                    taskPoolController.reloadPoolAfterLogin(_uiState.value.preferences.taskEngineProfile)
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
                observeGoogleAccountFromUrl(raw)
                val auth = _uiState.value.preferences.preferredGoogleAuthUser
                PlaygroundWebBridge.applyGoogleAuthUser(
                    PlaygroundWebBridge.stripTemporaryChatParam(raw),
                    auth
                )
            } else {
                raw
            }
        }
        val currentPreferredAuth = PlaygroundWebBridge.normalizeAuthUserValue(
            _uiState.value.preferences.preferredGoogleAuthUser
        )
        var urlToLoad: String? = null
        var resolvedCurrentUrl = _uiState.value.currentUrl
        _uiState.update { state ->
            val resolvedUrl = when {
                normalizedTarget != null -> normalizedTarget
                mode == StudioWorkspaceMode.ARENA_WEB &&
                    !isArenaHostUrl(state.currentUrl) -> StudioCatalog.ARENA_URL
                mode == StudioWorkspaceMode.WEB_STUDIO &&
                    isArenaHostUrl(state.currentUrl) -> PlaygroundWebBridge.applyGoogleAuthUser(
                        PlaygroundWebBridge.stripTemporaryChatParam(
                            StudioCatalog.sectionById(state.preferences.startSectionId).url
                        ),
                        currentPreferredAuth
                    )
                mode == StudioWorkspaceMode.WEB_STUDIO ->
                    PlaygroundWebBridge.applyGoogleAuthUser(
                        PlaygroundWebBridge.stripTemporaryChatParam(state.currentUrl),
                        currentPreferredAuth
                    )
                mode == StudioWorkspaceMode.ARENA_WEB -> state.currentUrl
                else -> PlaygroundWebBridge.applyGoogleAuthUser(
                    PlaygroundWebBridge.stripTemporaryChatParam(state.currentUrl),
                    currentPreferredAuth
                )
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
            val needReloadForAccount = webViewController.hasAttachedWebView() &&
                webViewController.bootedGoogleAuthUser != currentPreferredAuth
            if (needReloadForAccount) {
                viewModelScope.launch {
                    webViewController.openNewPlaygroundChat(temporary = false)
                    delay(450L)
                    refreshPlaygroundReadiness()
                }
            } else {
                refreshPlaygroundReadiness()
            }
            if (_uiState.value.preferences.taskModeEnabled || _uiState.value.taskAgentState.hasActiveBrowserSession) {
                viewModelScope.launch {
                    taskPoolController.syncAiStudioSlotsForAccount(
                        profile = _uiState.value.preferences.taskEngineProfile,
                        authUser = currentPreferredAuth
                    )
                }
            }
        }
        if (mode == StudioWorkspaceMode.GEMINI_APP || mode == StudioWorkspaceMode.WEB_STUDIO) {
            scheduleTemporaryChatDisableSweep()
        }
        if (mode == StudioWorkspaceMode.WEB_STUDIO &&
            urlToLoad == null &&
            ChatHistoryImporter.isSyncableAiStudioChatUrl(resolvedCurrentUrl)
        ) {
            scheduleWebChatAutoSync(resolvedCurrentUrl)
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
        if (targetMode == StudioWorkspaceMode.WEB_STUDIO) {
            observeGoogleAccountFromUrl(rawNormalized)
        }
        val currentPreferredAuth = _uiState.value.preferences.preferredGoogleAuthUser
        val normalized = if (targetMode == StudioWorkspaceMode.WEB_STUDIO) {
            PlaygroundWebBridge.applyGoogleAuthUser(
                PlaygroundWebBridge.stripTemporaryChatParam(rawNormalized),
                currentPreferredAuth
            )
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
            scheduleTemporaryChatDisableSweep()
        }
    }

    fun updateComposerText(text: String) {
        _uiState.update { it.copy(composerText = text) }
    }

    fun dismissAttachmentError() {
        _uiState.update { it.copy(attachmentError = null) }
    }

    fun attachMediaUris(
        uris: List<Uri>,
        forceImage: Boolean = false,
        onMessage: ((String) -> Unit)? = null
    ) {
        if (uris.isEmpty()) return
        val app = getApplication<Application>()
        val existingCount = _uiState.value.pendingAttachments.size
        val remaining = StudioCatalog.MAX_MEDIA_ATTACHMENTS - existingCount
        if (remaining <= 0) {
            onMessage?.invoke(app.getString(R.string.msg_media_limit_reached))
            return
        }
        if (uris.size > remaining) {
            onMessage?.invoke(app.getString(R.string.msg_media_limit_reached))
        }
        val selectedUris = uris.take(remaining)
        val placeholders = selectedUris.mapIndexed { idx, uri ->
            buildAttachmentPlaceholder(uri, forceImage, existingCount + idx + 1)
        }
        activeAttachmentUploadJob?.cancel()
        activeAttachmentUploadJob = null
        preUploadedBatchSignature = null

        _uiState.update { state ->
            val merged = (state.pendingAttachments + placeholders)
                .take(StudioCatalog.MAX_MEDIA_ATTACHMENTS)
            state.copy(pendingAttachments = merged, attachmentError = null)
        }

        val previousPrepareJob = activeAttachmentPrepareJob
        activeAttachmentPrepareJob = viewModelScope.launch {
            previousPrepareJob?.join()
            val prefs = _uiState.value.preferences
            val isTaskMode = prefs.showTaskModeExperimental && prefs.taskModeEnabled
            val shouldPreUpload = prefs.usePlaygroundBridge && !isTaskMode
            var anyFailed = false

            for ((placeholder, uri) in placeholders.zip(selectedUris)) {
                val loaded = withContext(Dispatchers.IO) {
                    MediaAttachmentHelper.readAttachmentFromUri(app, uri, forceImage)
                }
                if (loaded != null) {
                    val prepared = loaded.copy(
                        id = placeholder.id,
                        uploadStatus = if (shouldPreUpload) {
                            AttachmentUploadStatus.UPLOADING
                        } else {
                            AttachmentUploadStatus.READY
                        },
                        uploadError = null
                    )
                    preparedAttachmentsById[placeholder.id] = prepared
                    _uiState.update { state ->
                        state.copy(
                            pendingAttachments = state.pendingAttachments.map { item ->
                                if (item.id == placeholder.id) prepared else item
                            }
                        )
                    }
                } else {
                    anyFailed = true
                    val failed = placeholder.copy(
                        uploadStatus = AttachmentUploadStatus.ERROR,
                        uploadError = app.getString(R.string.attachment_status_error)
                    )
                    preparedAttachmentsById[placeholder.id] = failed
                    _uiState.update { state ->
                        state.copy(
                            pendingAttachments = state.pendingAttachments.map { item ->
                                if (item.id == placeholder.id) failed else item
                            }
                        )
                    }
                }
            }
            if (anyFailed) {
                onMessage?.invoke(app.getString(R.string.msg_attachment_error))
            }
            val currentPending = _uiState.value.pendingAttachments
            if (currentPending.isNotEmpty() &&
                currentPending.none { it.uploadStatus == AttachmentUploadStatus.PREPARING }
            ) {
                startPlaygroundAttachmentPreUpload()
            }
        }
    }

    private fun buildAttachmentPlaceholder(
        uri: Uri,
        forceImage: Boolean,
        fallbackIndex: Int
    ): ChatAttachment {
        val resolver = getApplication<Application>().contentResolver
        val rawMime = resolver.getType(uri)
            ?: if (forceImage) "image/jpeg" else "application/octet-stream"
        val isVideo = rawMime.startsWith("video/", ignoreCase = true)
        val isAudio = rawMime.startsWith("audio/", ignoreCase = true)
        val isImg = (forceImage && !isVideo) || rawMime.startsWith("image/", ignoreCase = true)
        val rawName = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: when {
            isVideo -> "Видео #$fallbackIndex"
            isImg -> "Фото #$fallbackIndex"
            isAudio -> "Аудио #$fallbackIndex"
            else -> "Файл #$fallbackIndex"
        }
        return ChatAttachment(
            fileName = rawName,
            mimeType = rawMime,
            isImage = isImg,
            isVideo = isVideo,
            isAudio = isAudio,
            uploadStatus = AttachmentUploadStatus.PREPARING
        )
    }

    fun addAttachments(attachments: List<ChatAttachment>) {
        if (attachments.isEmpty()) return
        val prefs = _uiState.value.preferences
        val isTaskMode = prefs.showTaskModeExperimental && prefs.taskModeEnabled
        val shouldPreUpload = prefs.usePlaygroundBridge && !isTaskMode

        activeAttachmentUploadJob?.cancel()
        activeAttachmentUploadJob = null
        preUploadedBatchSignature = null

        val normalized = attachments.map { att ->
            val nextStatus = when {
                att.uploadStatus == AttachmentUploadStatus.ERROR -> AttachmentUploadStatus.ERROR
                shouldPreUpload -> AttachmentUploadStatus.UPLOADING
                else -> AttachmentUploadStatus.READY
            }
            att.copy(uploadStatus = nextStatus).also { copy ->
                preparedAttachmentsById[copy.id] = copy
            }
        }

        _uiState.update { state ->
            val merged = (state.pendingAttachments + normalized)
                .take(StudioCatalog.MAX_MEDIA_ATTACHMENTS)
            state.copy(pendingAttachments = merged, attachmentError = null)
        }

        val currentPending = _uiState.value.pendingAttachments
        if (shouldPreUpload &&
            currentPending.isNotEmpty() &&
            currentPending.none { it.uploadStatus == AttachmentUploadStatus.PREPARING }
        ) {
            startPlaygroundAttachmentPreUpload()
        }
    }

    fun removeAttachment(index: Int) {
        var removedId: String? = null
        _uiState.update { state ->
            if (index !in state.pendingAttachments.indices) return@update state
            val mutable = state.pendingAttachments.toMutableList()
            removedId = mutable.removeAt(index).id
            state.copy(pendingAttachments = mutable, attachmentError = null)
        }
        removedId?.let {
            preparedAttachmentsById.remove(it)
            rejectedSafetyErrorsById.remove(it)
        }
        activeAttachmentUploadJob?.cancel()
        activeAttachmentUploadJob = null
        preUploadedBatchSignature = null

        val stateAfter = _uiState.value
        if (stateAfter.preferences.usePlaygroundBridge && webViewController.hasAttachedWebView()) {
            viewModelScope.launch {
                webViewController.clearPlaygroundComposerAttachments()
                val remaining = _uiState.value.pendingAttachments
                if (remaining.isNotEmpty() &&
                    remaining.none { it.uploadStatus == AttachmentUploadStatus.PREPARING }
                ) {
                    startPlaygroundAttachmentPreUpload()
                }
            }
        }
    }

    fun buildSafetyPolicyRemovedMessage(detail: String? = null): String {
        val app = getApplication<Application>()
        val base = app.getString(R.string.chat_safety_image_removed_error)
        val cleanDetail = detail?.trim().orEmpty()
        return if (cleanDetail.isNotEmpty() && !cleanDetail.equals(base, ignoreCase = true)) {
            "$base\n($cleanDetail)"
        } else {
            base
        }
    }

    fun rejectUnsafeImageAttachments(
        rejectedIds: Set<String>,
        errorText: String?
    ): String {
        val finalError = buildSafetyPolicyRemovedMessage(errorText)
        preUploadedBatchSignature = null
        rejectedIds.forEach { id ->
            val existing = preparedAttachmentsById[id]
            val matchesPending = _uiState.value.pendingAttachments.firstOrNull { it.id == id }
            if (existing?.isImage == true || matchesPending?.isImage == true) {
                rejectedSafetyErrorsById[id] = finalError
                preparedAttachmentsById.remove(id)
            }
        }
        _uiState.update { state ->
            val remainingPending = state.pendingAttachments.filterNot { att ->
                att.id in rejectedIds && att.isImage
            }
            state.copy(
                pendingAttachments = remainingPending,
                attachmentError = finalError
            )
        }
        return finalError
    }

    private fun stripImageAttachmentsFromUserMessage(userMessageId: String) {
        lastUserAttachments = lastUserAttachments.filterNot { it.isImage }
        _uiState.update { state ->
            val updatedMessages = state.chatMessages.map { msg ->
                if (msg.id == userMessageId) {
                    val keptMetas = msg.attachments.filterNot { it.isImage }
                    msg.copy(
                        attachments = keptMetas,
                        attachmentName = keptMetas.firstOrNull()?.fileName
                    )
                } else msg
            }
            state.copy(chatMessages = updatedMessages, attachmentError = null)
        }
    }

    private fun buildBatchSignature(attachments: List<ChatAttachment>): String =
        attachments.joinToString("|") { "${it.id}:${it.fileName}:${it.sizeBytes}" }

    private fun startPlaygroundAttachmentPreUpload() {
        val snapshot = _uiState.value
        val isTaskMode = snapshot.preferences.showTaskModeExperimental && snapshot.preferences.taskModeEnabled
        val validPending = snapshot.pendingAttachments.filter {
            it.uploadStatus != AttachmentUploadStatus.PREPARING &&
                it.uploadStatus != AttachmentUploadStatus.ERROR &&
                (it.localPath != null || it.base64Data.isNotBlank())
        }
        if (validPending.isEmpty()) return

        if (!snapshot.preferences.usePlaygroundBridge || isTaskMode) {
            val validIds = validPending.map { it.id }.toSet()
            _uiState.update { state ->
                state.copy(
                    pendingAttachments = state.pendingAttachments.map { item ->
                        if (item.id in validIds) {
                            item.copy(uploadStatus = AttachmentUploadStatus.READY, uploadError = null)
                                .also { preparedAttachmentsById[it.id] = it }
                        } else item
                    }
                )
            }
            return
        }

        val signature = buildBatchSignature(validPending)
        val validIds = validPending.map { it.id }.toSet()
        if (signature == preUploadedBatchSignature) {
            _uiState.update { state ->
                state.copy(
                    pendingAttachments = state.pendingAttachments.map { item ->
                        if (item.id in validIds) item.copy(uploadStatus = AttachmentUploadStatus.READY)
                        else item
                    }
                )
            }
            return
        }

        activeAttachmentUploadJob?.cancel()
        _uiState.update { state ->
            state.copy(
                pendingAttachments = state.pendingAttachments.map { item ->
                    if (item.id in validIds) {
                        item.copy(uploadStatus = AttachmentUploadStatus.UPLOADING, uploadError = null)
                            .also { preparedAttachmentsById[it.id] = it }
                    } else item
                }
            )
        }

        activeAttachmentUploadJob = viewModelScope.launch {
            try {
                // Allow a brief grace window if WebView is still attaching (or unit tests)
                val attachDeadline = System.currentTimeMillis() + 3_500L
                while (!webViewController.hasAttachedWebView() && System.currentTimeMillis() < attachDeadline) {
                    delay(200L)
                }
                if (!webViewController.hasAttachedWebView()) {
                    _uiState.update { state ->
                        state.copy(
                            pendingAttachments = state.pendingAttachments.map { item ->
                                if (item.id in validIds) {
                                    item.copy(uploadStatus = AttachmentUploadStatus.READY)
                                        .also { preparedAttachmentsById[it.id] = it }
                                } else item
                            }
                        )
                    }
                    return@launch
                }

                val expectedAuth = PlaygroundWebBridge.normalizeAuthUserValue(
                    _uiState.value.preferences.preferredGoogleAuthUser
                )
                if (webViewController.bootedGoogleAuthUser != expectedAuth) {
                    webViewController.openNewPlaygroundChat(temporary = false)
                    delay(700L)
                }
                var readiness = webViewController.inspectPlaygroundReadiness()
                observeGoogleAccountFromReadiness(readiness)
                if (readiness.status == PlaygroundStatus.WRONG_PAGE) {
                    webViewController.openNewPlaygroundChat(temporary = false)
                    delay(700L)
                    readiness = webViewController.inspectPlaygroundReadiness()
                }
                val deadline = System.currentTimeMillis() + 20_000L
                while (readiness.status == PlaygroundStatus.LOADING && System.currentTimeMillis() < deadline) {
                    delay(450L)
                    readiness = webViewController.inspectPlaygroundReadiness()
                }
                _uiState.update { it.copy(playgroundStatus = readiness.status) }

                if (readiness.status != PlaygroundStatus.READY) {
                    val statusToSet = if (readiness.status == PlaygroundStatus.LOGIN_REQUIRED) {
                        AttachmentUploadStatus.ERROR
                    } else {
                        AttachmentUploadStatus.READY
                    }
                    val errText = if (statusToSet == AttachmentUploadStatus.ERROR) {
                        getApplication<Application>().getString(R.string.playground_badge_login)
                    } else null
                    _uiState.update { state ->
                        state.copy(
                            pendingAttachments = state.pendingAttachments.map { item ->
                                if (item.id in validIds) {
                                    item.copy(uploadStatus = statusToSet, uploadError = errText)
                                        .also { preparedAttachmentsById[it.id] = it }
                                } else item
                            }
                        )
                    }
                    return@launch
                }

                webViewController.clearPlaygroundComposerAttachments()
                val uploadResult = webViewController.attachPlaygroundFilesWithResult(
                    attachments = validPending,
                    timeoutMs = 120_000L
                )
                if (uploadResult.success) {
                    preUploadedBatchSignature = signature
                    _uiState.update { state ->
                        state.copy(
                            pendingAttachments = state.pendingAttachments.map { item ->
                                if (item.id in validIds) {
                                    item.copy(uploadStatus = AttachmentUploadStatus.READY, uploadError = null)
                                        .also { preparedAttachmentsById[it.id] = it }
                                } else item
                            }
                        )
                    }
                } else if (uploadResult.isSafetyPolicyError) {
                    webViewController.clearPlaygroundComposerAttachments(dismissAlerts = true)
                    rejectUnsafeImageAttachments(
                        rejectedIds = validIds,
                        errorText = uploadResult.errorText
                    )
                    val remaining = _uiState.value.pendingAttachments.filter {
                        it.uploadStatus != AttachmentUploadStatus.PREPARING &&
                            it.uploadStatus != AttachmentUploadStatus.ERROR &&
                            (it.localPath != null || it.base64Data.isNotBlank())
                    }
                    if (remaining.isNotEmpty()) {
                        startPlaygroundAttachmentPreUpload()
                    }
                } else {
                    preUploadedBatchSignature = null
                    val errMsg = uploadResult.errorText?.takeIf { it.isNotBlank() }
                        ?: getApplication<Application>().getString(R.string.attachment_status_error)
                    _uiState.update { state ->
                        state.copy(
                            pendingAttachments = state.pendingAttachments.map { item ->
                                if (item.id in validIds) {
                                    item.copy(uploadStatus = AttachmentUploadStatus.ERROR, uploadError = errMsg)
                                        .also { preparedAttachmentsById[it.id] = it }
                                } else item
                            },
                            attachmentError = uploadResult.errorText?.takeIf { it.isNotBlank() } ?: state.attachmentError
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                preUploadedBatchSignature = null
                _uiState.update { state ->
                    state.copy(
                        pendingAttachments = state.pendingAttachments.map { item ->
                            if (item.id in validIds) {
                                item.copy(uploadStatus = AttachmentUploadStatus.READY)
                                    .also { preparedAttachmentsById[it.id] = it }
                            } else item
                        }
                    )
                }
            }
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
        activeAttachmentPrepareJob?.cancel()
        activeAttachmentPrepareJob = null
        activeAttachmentUploadJob?.cancel()
        activeAttachmentUploadJob = null
        preparedAttachmentsById.clear()
        rejectedSafetyErrorsById.clear()
        preUploadedBatchSignature = null
        lastUserAttachments = emptyList()
        if (_uiState.value.preferences.usePlaygroundBridge) {
            viewModelScope.launch {
                webViewController.openNewPlaygroundChat(temporary = false)
                delay(350L)
                refreshPlaygroundReadiness()
            }
        }
        _uiState.update {
            val profile = it.preferences.taskEngineProfile
            val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
                requested = it.preferences.thinkingLevel,
                usePlayground = it.preferences.usePlaygroundBridge,
                profile = profile
            )
            it.copy(
                activeChatId = UUID.randomUUID().toString(),
                chatMessages = emptyList(),
                composerText = "",
                pendingAttachments = emptyList(),
                attachmentError = null,
                isStreaming = false,
                statusNotice = null,
                isBuildMode = false,
                taskAgentState = TaskAgentState(
                    engineProfile = profile,
                    commanderModelId = resolveCommanderModelId(profile),
                    commanderThinking = cmdThinking,
                    executorModelId = resolveExecutorModelId(profile),
                    executorThinking = execThinking,
                    hasActiveBrowserSession = it.taskAgentState.hasActiveBrowserSession || it.preferences.taskModeEnabled,
                    currentUrl = it.taskAgentState.currentUrl,
                    pageTitle = it.taskAgentState.pageTitle,
                    poolState = taskPoolController.poolState.value
                )
            )
        }
        clearTaskCheckpoint()
        syncBackgroundKeepAliveService()
    }

    fun selectChatSession(sessionId: String) {
        val target = _uiState.value.chatSessions.firstOrNull { it.id == sessionId } ?: return
        activeStreamJob?.cancel()
        activeTaskJob?.cancel()
        activeTaskJob = null
        activeAttachmentPrepareJob?.cancel()
        activeAttachmentPrepareJob = null
        activeAttachmentUploadJob?.cancel()
        activeAttachmentUploadJob = null
        preparedAttachmentsById.clear()
        preUploadedBatchSignature = null
        lastUserAttachments = emptyList()
        _uiState.update {
            val profile = it.preferences.taskEngineProfile
            val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
                requested = it.preferences.thinkingLevel,
                usePlayground = it.preferences.usePlaygroundBridge,
                profile = profile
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
                    engineProfile = profile,
                    commanderModelId = resolveCommanderModelId(profile),
                    commanderThinking = cmdThinking,
                    executorModelId = resolveExecutorModelId(profile),
                    executorThinking = execThinking,
                    hasActiveBrowserSession = it.taskAgentState.hasActiveBrowserSession || it.preferences.taskModeEnabled,
                    currentUrl = it.taskAgentState.currentUrl,
                    pageTitle = it.taskAgentState.pageTitle,
                    poolState = taskPoolController.poolState.value
                )
            )
        }
        clearTaskCheckpoint()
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
        val pendingImagesTotal = primary.pendingImagesByMessageId.values.sumOf { it.size }

        var resultSession: ChatSession? = null
        var shouldPersist = false
        var updatedSessionsToSave: List<ChatSession> = emptyList()
        var needsImageHydration = false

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
                val existingImagesTotal = existing.messages.sumOf { m -> m.attachments.count { it.isImage } }
                val imagesMissing = pendingImagesTotal > 0 && existingImagesTotal < pendingImagesTotal
                val contentChanged = existingSig != newSig ||
                    (resolvedUrl != null && existing.sourceUrl == null) ||
                    imagesMissing
                needsImageHydration = pendingImagesTotal > 0 && (contentChanged || existingImagesTotal == 0)

                val mergedTitle = if (
                    primary.session.title.isNotBlank() &&
                    !primary.session.title.equals("Импортированный чат", ignoreCase = true)
                ) {
                    primary.session.title
                } else {
                    existing.title
                }
                val mergedMessages = if (pendingImagesTotal == 0) {
                    newMessages.mapIndexed { idx, nm ->
                        val prev = existing.messages.getOrNull(idx)
                        if (prev != null && prev.role == nm.role && prev.text == nm.text && prev.attachments.isNotEmpty()) {
                            nm.copy(attachments = prev.attachments)
                        } else nm
                    }
                } else {
                    newMessages
                }
                val updatedExisting = existing.copy(
                    title = mergedTitle,
                    messages = mergedMessages,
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
                needsImageHydration = pendingImagesTotal > 0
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
        val targetSessionId = resultSession?.id
        if (needsImageHydration && targetSessionId != null && primary.pendingImagesByMessageId.isNotEmpty()) {
            hydrateImportedImages(targetSessionId, primary.pendingImagesByMessageId)
        }
        return resultSession
    }

    private fun hydrateImportedImages(
        sessionId: String,
        imagesByMessageId: Map<String, List<PlaygroundExtractedImage>>
    ) {
        if (imagesByMessageId.isEmpty()) return
        viewModelScope.launch {
            val app = getApplication<Application>()
            val materializedByMsg = withContext(Dispatchers.IO) {
                imagesByMessageId.mapValues { (_, list) ->
                    list.mapIndexedNotNull { idx, img ->
                        MediaAttachmentHelper.saveExtractedImageToDisk(
                            context = app,
                            fileNameHint = img.fileName.ifBlank { "crop_${idx + 1}.png" },
                            mimeType = img.mimeType,
                            dataUrlOrBase64 = img.dataUrl,
                            remoteUrl = img.remoteUrl
                        )
                    }
                }.filterValues { it.isNotEmpty() }
            }
            if (materializedByMsg.isEmpty()) return@launch

            var sessionsToSave: List<ChatSession> = emptyList()
            _uiState.update { state ->
                var anySessionChanged = false
                val updatedSessions = state.chatSessions.map { session ->
                    if (session.id != sessionId) return@map session
                    var msgChanged = false
                    val updatedMsgs = session.messages.map { msg ->
                        val metas = materializedByMsg[msg.id]
                        if (metas != null && metas != msg.attachments) {
                            msgChanged = true
                            msg.copy(attachments = metas)
                        } else msg
                    }
                    if (msgChanged) {
                        anySessionChanged = true
                        session.copy(messages = updatedMsgs)
                    } else session
                }
                if (!anySessionChanged) return@update state
                sessionsToSave = updatedSessions
                val activeUpdated = updatedSessions.firstOrNull { it.id == state.activeChatId }
                if (activeUpdated != null) {
                    state.copy(
                        chatSessions = updatedSessions,
                        chatMessages = activeUpdated.messages
                    )
                } else {
                    state.copy(chatSessions = updatedSessions)
                }
            }
            if (sessionsToSave.isNotEmpty()) {
                chatHistoryRepository.saveSessions(sessionsToSave)
            }
        }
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
        messages.joinToString("\u0001") { "${it.role.name}:${it.thinkingText.trim()}:${it.text.trim()}" }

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

        val runTask = state.preferences.showTaskModeExperimental &&
            state.preferences.taskModeEnabled
        val awaitingUploads = attachments.any {
            it.uploadStatus == AttachmentUploadStatus.PREPARING ||
                it.uploadStatus == AttachmentUploadStatus.UPLOADING
        }
        val initialStatusNotice = if (awaitingUploads && !runTask) {
            getApplication<Application>().getString(R.string.attachments_queued_send_notice)
        } else {
            null
        }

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

        val userMessageId = UUID.randomUUID().toString()
        val userMessage = ChatMessage(
            id = userMessageId,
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
                attachmentError = null,
                isStreaming = true,
                statusNotice = initialStatusNotice
            )
        }

        when {
            runTask -> startTaskAgent(
                goal = promptToSend,
                targetMessageId = modelPlaceholderId,
                attachments = attachments
            )
            state.preferences.usePlaygroundBridge -> launchPlaygroundBridgeMessage(
                userMessageId = userMessageId,
                modelPlaceholderId = modelPlaceholderId,
                userText = promptToSend,
                attachments = attachments
            )
            else -> launchStreamForMessage(
                userMessageId = userMessageId,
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
        syncBackgroundKeepAliveService()
    }

    fun setTaskEngineProfile(profile: TaskEngineProfile) {
        _uiState.update { state ->
            val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
                requested = state.preferences.thinkingLevel,
                usePlayground = state.preferences.usePlaygroundBridge,
                profile = profile
            )
            state.copy(
                preferences = state.preferences.copy(taskEngineProfile = profile),
                taskAgentState = state.taskAgentState.copy(
                    engineProfile = profile,
                    commanderModelId = resolveCommanderModelId(profile),
                    commanderThinking = cmdThinking,
                    executorModelId = resolveExecutorModelId(profile),
                    executorThinking = execThinking
                )
            )
        }
        viewModelScope.launch {
            settingsRepository.setTaskEngineProfile(profile)
        }
        if (_uiState.value.preferences.taskModeEnabled && _uiState.value.preferences.usePlaygroundBridge) {
            warmUpTaskPool()
        }
    }

    fun setKeepTabsAliveScreenOff(enabled: Boolean) {
        _uiState.update {
            it.copy(preferences = it.preferences.copy(keepTabsAliveScreenOff = enabled))
        }
        viewModelScope.launch {
            settingsRepository.setKeepTabsAliveScreenOff(enabled)
        }
        syncBackgroundKeepAliveService()
    }

    fun warmUpTaskPool() {
        warmUpPoolJob?.cancel()
        val profile = _uiState.value.preferences.taskEngineProfile
        warmUpPoolJob = viewModelScope.launch {
            taskPoolController.warmUpPool(profile = profile)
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
        val accountKey = currentAccountKey()
        _uiState.update { state ->
            val current = state.taskAgentState
            if (current.isRunning || current.needsUserAttention) state
            else {
                val nextTask = current.copy(
                    phase = TaskAgentPhase.IDLE,
                    isCardMinimized = false,
                    hasResumableCheckpoint = false,
                    pendingConfirmation = null,
                    timerRemainingSeconds = null,
                    timerTotalSeconds = null,
                    timerLabel = null
                )
                if (nextTask.hasActiveBrowserSession || nextTask.currentUrl.startsWith("http")) {
                    savedAccountTaskStates[accountKey] = nextTask.copy(isBrowserVisible = false)
                } else {
                    savedAccountTaskStates.remove(accountKey)
                }
                state.copy(
                    taskAgentState = nextTask,
                    hasSavedAccountBrowserSession = hasSavedBrowserSessions()
                )
            }
        }
        clearTaskCheckpoint(accountKey)
    }

    fun openTaskBrowser() {
        taskBrowserController.resumeDirectRouteIfNeeded()
        val accountKey = currentAccountKey()
        _uiState.update { state ->
            val nextTask = state.taskAgentState.copy(
                hasActiveBrowserSession = true,
                isBrowserVisible = true
            )
            savedAccountTaskStates[accountKey] = nextTask.copy(isBrowserVisible = false)
            state.copy(
                taskAgentState = nextTask,
                hasSavedAccountBrowserSession = true
            )
        }
    }

    fun closeTaskBrowser() {
        taskBrowserController.flushCookies()
        if (!_uiState.value.taskAgentState.isRunning) {
            taskBrowserController.restoreDefaultVpnRoute()
        }
        val accountKey = currentAccountKey()
        var closedTask: TaskAgentState? = null
        _uiState.update { state ->
            val nextTask = state.taskAgentState.copy(isBrowserVisible = false)
            closedTask = nextTask
            if (nextTask.hasActiveBrowserSession || nextTask.currentUrl.startsWith("http") || nextTask.goal.isNotBlank()) {
                savedAccountTaskStates[accountKey] = nextTask
            }
            state.copy(
                taskAgentState = nextTask,
                hasSavedAccountBrowserSession = hasSavedBrowserSessions()
            )
        }
        closedTask?.let { persistAccountBrowserSession(accountKey, it) }
    }

    fun onTaskBrowserUrlOrTitleChanged(url: String, title: String) {
        val accountKey = currentAccountKey()
        _uiState.update { state ->
            val current = state.taskAgentState
            val nextUrl = url.ifBlank { current.currentUrl }
            val nextTitle = title.ifBlank { current.pageTitle }
            val nextTask = current.copy(
                currentUrl = nextUrl,
                pageTitle = nextTitle,
                hasActiveBrowserSession = current.hasActiveBrowserSession || nextUrl.startsWith("http")
            )
            if (nextTask.hasActiveBrowserSession || nextTask.currentUrl.startsWith("http")) {
                savedAccountTaskStates[accountKey] = nextTask.copy(isBrowserVisible = false)
            }
            state.copy(
                taskAgentState = nextTask,
                hasSavedAccountBrowserSession = hasSavedBrowserSessions()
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
        var pausedToSave: TaskAgentState? = null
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
            val pausedState = current.copy(
                phase = TaskAgentPhase.PAUSED_BY_USER,
                isBrowserVisible = true,
                hasResumableCheckpoint = true,
                pauseReason = "Пауза: войдите на сайт или примите куки, затем нажмите «Продолжить».",
                timerRemainingSeconds = null,
                timerTotalSeconds = null,
                timerLabel = null,
                stepLogs = nextLogs
            )
            pausedToSave = pausedState
            state.copy(
                isStreaming = false,
                statusNotice = null,
                taskAgentState = pausedState
            )
        }
        pausedToSave?.let(::saveTaskCheckpoint)
    }

    fun resumeTaskAgent() {
        val stateSnapshot = _uiState.value
        val currentTask = stateSnapshot.taskAgentState
        if (!currentTask.isPaused || currentTask.goal.isBlank()) return

        var updatedMessages = stateSnapshot.chatMessages
        val existingMsgId = currentTask.targetMessageId
            ?.takeIf { targetId -> updatedMessages.any { it.id == targetId } }
        val targetMsgId = existingMsgId ?: UUID.randomUUID().toString().also { freshId ->
            updatedMessages = updatedMessages + ChatMessage(
                id = UUID.randomUUID().toString(),
                role = ChatRole.USER,
                text = currentTask.goal
            ) + ChatMessage(
                id = freshId,
                role = ChatRole.MODEL,
                text = "",
                isStreaming = true
            )
        }

        taskBrowserController.flushCookies()
        taskBrowserController.resumeDirectRouteIfNeeded()
        val profile = stateSnapshot.preferences.taskEngineProfile
        val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
            requested = stateSnapshot.preferences.thinkingLevel,
            usePlayground = stateSnapshot.preferences.usePlaygroundBridge,
            profile = profile
        )
        val expandedBudget = if (currentTask.stepCount >= currentTask.softStepBudget) {
            currentTask.stepCount + 25
        } else {
            currentTask.softStepBudget
        }
        val resumedState = currentTask.copy(
            phase = TaskAgentPhase.EXECUTING_STEP,
            engineProfile = profile,
            commanderModelId = resolveCommanderModelId(profile),
            commanderThinking = cmdThinking,
            executorModelId = resolveExecutorModelId(profile),
            executorThinking = execThinking,
            softStepBudget = expandedBudget,
            targetMessageId = targetMsgId,
            isBrowserVisible = false,
            hasResumableCheckpoint = false,
            pauseReason = null,
            liveActivityText = "Продолжаю выполнение задачи…",
            stepLogs = currentTask.stepLogs + TaskStepLog(
                stepNumber = currentTask.stepCount,
                actor = "Вы",
                summary = "Управление возвращено",
                url = currentTask.currentUrl
            )
        )
        _uiState.update {
            it.copy(
                chatMessages = updatedMessages,
                isStreaming = true,
                statusNotice = null,
                taskAgentState = resumedState
            )
        }
        syncBackgroundKeepAliveService()
        launchTaskRunner(initialState = resumedState, isResuming = true, targetMessageId = targetMsgId)
    }

    fun confirmPendingTaskAction() {
        val stateSnapshot = _uiState.value
        val currentTask = stateSnapshot.taskAgentState
        val pending = currentTask.pendingConfirmation ?: return
        val targetMsgId = currentTask.targetMessageId ?: return

        taskBrowserController.flushCookies()
        taskBrowserController.resumeDirectRouteIfNeeded()
        val profile = stateSnapshot.preferences.taskEngineProfile
        val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
            requested = stateSnapshot.preferences.thinkingLevel,
            usePlayground = stateSnapshot.preferences.usePlaygroundBridge,
            profile = profile
        )
        val confirmedState = currentTask.copy(
            phase = TaskAgentPhase.EXECUTING_STEP,
            engineProfile = profile,
            commanderModelId = resolveCommanderModelId(profile),
            commanderThinking = cmdThinking,
            executorModelId = resolveExecutorModelId(profile),
            executorThinking = execThinking,
            isBrowserVisible = false,
            hasResumableCheckpoint = false,
            pauseReason = null,
            liveActivityText = "Выполняю подтверждённое действие…",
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
        syncBackgroundKeepAliveService()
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
            hasResumableCheckpoint = true,
            pauseReason = "Действие отменено пользователем. Откройте браузер или нажмите «Продолжить» / Стоп.",
            liveActivityText = "Ожидает решения пользователя",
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
        saveTaskCheckpoint(cancelledState)
        syncBackgroundKeepAliveService()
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
        val accountKey = currentAccountKey()
        var stoppedTask: TaskAgentState? = null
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
            val nextTask = currentTask.copy(
                phase = if (currentTask.stepCount > 0) TaskAgentPhase.COMPLETED else TaskAgentPhase.IDLE,
                isBrowserVisible = false,
                hasResumableCheckpoint = false,
                pauseReason = null,
                liveActivityText = "",
                rateLimitCooldownSeconds = null,
                pendingConfirmation = null,
                timerRemainingSeconds = null,
                timerTotalSeconds = null,
                timerLabel = null
            )
            stoppedTask = nextTask
            if (nextTask.hasActiveBrowserSession || nextTask.currentUrl.startsWith("http")) {
                savedAccountTaskStates[accountKey] = nextTask
            } else {
                savedAccountTaskStates.remove(accountKey)
            }
            state.copy(
                chatMessages = updatedMsgs,
                isStreaming = false,
                statusNotice = null,
                taskAgentState = nextTask,
                hasSavedAccountBrowserSession = hasSavedBrowserSessions()
            )
        }
        clearTaskCheckpoint(accountKey)
        stoppedTask?.let { persistAccountBrowserSession(accountKey, it) }
        syncBackgroundKeepAliveService()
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
        val profile = snapshot.preferences.taskEngineProfile
        val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
            requested = snapshot.preferences.thinkingLevel,
            usePlayground = usePlayground,
            profile = profile
        )
        val initialTask = TaskAgentState(
            phase = TaskAgentPhase.PLANNING,
            goal = goal,
            engineProfile = profile,
            commanderModelId = resolveCommanderModelId(profile),
            commanderThinking = cmdThinking,
            executorModelId = resolveExecutorModelId(profile),
            executorThinking = execThinking,
            liveActivityText = "Готовлю план (${profile.badge})…",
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
        syncBackgroundKeepAliveService()
        launchTaskRunner(
            initialState = initialTask,
            isResuming = false,
            targetMessageId = targetMessageId,
            attachments = attachments
        )
    }

    internal fun resolveColdLaunchPreferences(rawPrefs: StudioPreferences): StudioPreferences =
        rawPrefs.copy(taskModeEnabled = false)

    internal fun resolveCommanderModelId(profile: TaskEngineProfile): String = "gemini-4-hydrogen"

    internal fun resolveExecutorModelId(profile: TaskEngineProfile): String = when (profile) {
        TaskEngineProfile.HYDROGEN_ARENA_HAIKU -> "claude-haiku-high"
        TaskEngineProfile.HYDROGEN_LIVE_THINKING -> "gemini-3.8-live-extended-thinking"
        TaskEngineProfile.HYDROGEN_HIGH_SOLO -> "gemini-4-hydrogen"
    }

    internal fun resolveTaskThinkingLevels(
        requested: ThinkingLevel,
        usePlayground: Boolean = false,
        profile: TaskEngineProfile = TaskEngineProfile.HYDROGEN_ARENA_HAIKU
    ): Pair<ThinkingLevel, ThinkingLevel> {
        val commander = if (requested == ThinkingLevel.XHIGH) ThinkingLevel.XHIGH else ThinkingLevel.HIGH
        val executor = ThinkingLevel.HIGH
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
            syncBackgroundKeepAliveService()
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
        val taskAccountKey = currentAccountKey()
        val onTaskCompleted: (String, TaskAgentState) -> Unit = { finalAnswer, finalState ->
            taskBrowserController.restoreDefaultVpnRoute()
            val completedTask = finalState.copy(
                isBrowserVisible = false,
                isCardMinimized = true,
                hasResumableCheckpoint = false,
                pendingConfirmation = null,
                rateLimitCooldownSeconds = null,
                timerRemainingSeconds = null,
                timerTotalSeconds = null,
                timerLabel = null
            )
            _uiState.update { state ->
                val updated = state.chatMessages.map { msg ->
                    if (msg.id == targetMessageId) {
                        msg.copy(text = finalAnswer, isStreaming = false, isError = false)
                    } else {
                        msg
                    }
                }
                if (completedTask.hasActiveBrowserSession || completedTask.currentUrl.startsWith("http")) {
                    savedAccountTaskStates[taskAccountKey] = completedTask
                }
                state.copy(
                    chatMessages = updated,
                    isStreaming = false,
                    statusNotice = null,
                    taskAgentState = completedTask,
                    hasSavedAccountBrowserSession = hasSavedBrowserSessions()
                )
            }
            clearTaskCheckpoint(taskAccountKey)
            persistAccountBrowserSession(taskAccountKey, completedTask)
            syncBackgroundKeepAliveService()
            persistActiveSession()
        }
        val onTaskError: (String, TaskAgentState) -> Unit = { errMsg, finalState ->
            taskBrowserController.restoreDefaultVpnRoute()
            val erroredTask = finalState.copy(
                hasResumableCheckpoint = false,
                rateLimitCooldownSeconds = null,
                timerRemainingSeconds = null,
                timerTotalSeconds = null,
                timerLabel = null
            )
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
                if (erroredTask.hasActiveBrowserSession || erroredTask.currentUrl.startsWith("http")) {
                    savedAccountTaskStates[taskAccountKey] = erroredTask.copy(isBrowserVisible = false)
                }
                state.copy(
                    chatMessages = updated,
                    isStreaming = false,
                    statusNotice = null,
                    taskAgentState = erroredTask,
                    hasSavedAccountBrowserSession = hasSavedBrowserSessions()
                )
            }
            clearTaskCheckpoint(taskAccountKey)
            persistAccountBrowserSession(taskAccountKey, erroredTask)
            syncBackgroundKeepAliveService()
            persistActiveSession()
        }

        val onCheckpoint: (TaskAgentState) -> Unit = { checkpointState ->
            saveTaskCheckpoint(checkpointState, taskAccountKey)
        }

        activeTaskJob = viewModelScope.launch {
            if (usePlayground) {
                TaskAgentRunner.runViaPlayground(
                    initialState = initialState,
                    isResuming = isResuming,
                    approvedPendingAction = approvedPendingAction,
                    attachments = attachments,
                    fallbackApiKey = apiKey,
                    poolController = taskPoolController,
                    poolResetScope = viewModelScope,
                    browserController = taskBrowserController,
                    onStateChange = onTaskStateChange,
                    onThoughtDelta = onTaskThoughtDelta,
                    onStatusNotice = onTaskStatusNotice,
                    onCheckpoint = onCheckpoint,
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
                    onCheckpoint = onCheckpoint,
                    onCompleted = onTaskCompleted,
                    onError = onTaskError
                )
            }
        }
    }

    private fun currentAccountKey(): String =
        TaskBrowserController.normalizeAccountKey(_uiState.value.preferences.preferredGoogleAuthUser)

    private fun hasSavedBrowserSessions(): Boolean =
        savedAccountTaskStates.values.any {
            it.hasActiveBrowserSession || it.currentUrl.startsWith("http") || it.goal.isNotBlank()
        } || taskBrowserController.hasAnyAccountSessions()

    private fun persistAccountBrowserSession(accountKey: String, taskState: TaskAgentState) {
        val norm = TaskBrowserController.normalizeAccountKey(accountKey)
        val persisted = taskBrowserController.exportPersistedSession(
            accountKey = norm,
            hasActiveBrowserSession = taskState.hasActiveBrowserSession,
            fallbackUrl = taskState.currentUrl,
            fallbackTitle = taskState.pageTitle
        )
        viewModelScope.launch {
            if (persisted.hasActiveBrowserSession || persisted.currentUrl.startsWith("http")) {
                taskCheckpointStore.saveBrowserSession(persisted, norm)
            } else {
                taskCheckpointStore.clearBrowserSession(norm)
            }
        }
    }

    private fun saveTaskCheckpoint(
        state: TaskAgentState,
        accountKey: String = currentAccountKey()
    ) {
        val norm = TaskBrowserController.normalizeAccountKey(accountKey)
        savedAccountTaskStates[norm] = state.copy(isBrowserVisible = false)
        val persistedBrowser = taskBrowserController.exportPersistedSession(
            accountKey = norm,
            hasActiveBrowserSession = state.hasActiveBrowserSession,
            fallbackUrl = state.currentUrl,
            fallbackTitle = state.pageTitle
        )
        viewModelScope.launch {
            taskCheckpointStore.save(state, norm)
            if (persistedBrowser.hasActiveBrowserSession || persistedBrowser.currentUrl.startsWith("http")) {
                taskCheckpointStore.saveBrowserSession(persistedBrowser, norm)
            }
        }
    }

    private fun clearTaskCheckpoint(accountKey: String = currentAccountKey()) {
        val norm = TaskBrowserController.normalizeAccountKey(accountKey)
        viewModelScope.launch {
            taskCheckpointStore.clear(norm)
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
                    userMessageId = lastUserMsg.id,
                    modelPlaceholderId = modelPlaceholderId,
                    userText = lastUserMsg.text,
                    attachments = lastUserAttachments
                )
            }
            else -> {
                launchStreamForMessage(
                    userMessageId = lastUserMsg.id,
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
                observeGoogleAccountFromReadiness(readiness)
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

    private suspend fun resolveAndAwaitAttachments(
        userMessageId: String,
        initialAttachments: List<ChatAttachment>,
        waitForPlaygroundUpload: Boolean
    ): List<ChatAttachment> {
        if (initialAttachments.isEmpty()) return emptyList()
        val app = getApplication<Application>()
        if (initialAttachments.any { it.uploadStatus == AttachmentUploadStatus.PREPARING } ||
            activeAttachmentPrepareJob?.isActive == true
        ) {
            _uiState.update { it.copy(statusNotice = app.getString(R.string.attachments_queued_send_notice)) }
            activeAttachmentPrepareJob?.join()
        }

        val resolved = initialAttachments.mapNotNull { att ->
            val latest = preparedAttachmentsById[att.id] ?: att
            if (latest.localPath != null || latest.base64Data.isNotBlank()) latest else null
        }

        if (resolved.isNotEmpty()) {
            lastUserAttachments = resolved
            val updatedMetas = resolved.map { att ->
                ChatAttachmentMeta(
                    fileName = att.fileName,
                    mimeType = att.mimeType,
                    localPath = att.localPath,
                    isImage = att.isImage,
                    isVideo = att.isVideo,
                    isAudio = att.isAudio
                )
            }
            _uiState.update { state ->
                state.copy(
                    chatMessages = state.chatMessages.map { msg ->
                        if (msg.id == userMessageId) {
                            msg.copy(
                                attachmentName = resolved.firstOrNull()?.fileName,
                                attachments = updatedMetas
                            )
                        } else msg
                    }
                )
            }
        }

        if (waitForPlaygroundUpload && activeAttachmentUploadJob?.isActive == true) {
            _uiState.update { it.copy(statusNotice = app.getString(R.string.attachments_queued_send_notice)) }
            activeAttachmentUploadJob?.join()
        }
        return resolved.filterNot { it.id in rejectedSafetyErrorsById }
    }

    private fun findSafetyRejectionForAttachments(attachments: List<ChatAttachment>): String? {
        for (att in attachments) {
            val err = rejectedSafetyErrorsById.remove(att.id)
            if (!err.isNullOrBlank()) return err
        }
        return null
    }

    private fun launchPlaygroundBridgeMessage(
        userMessageId: String,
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
                val app = getApplication<Application>()

                // 0. Wait for any in-flight attachment copying or background Playground upload
                val resolvedAttachments = resolveAndAwaitAttachments(
                    userMessageId = userMessageId,
                    initialAttachments = attachments,
                    waitForPlaygroundUpload = true
                )
                val preUploadSafetyError = findSafetyRejectionForAttachments(attachments)
                if (preUploadSafetyError != null) {
                    stripImageAttachmentsFromUserMessage(userMessageId)
                    webViewController.clearPlaygroundComposerAttachments(dismissAlerts = true)
                    failPlaygroundMessage(
                        modelPlaceholderId = modelPlaceholderId,
                        errorMessage = preUploadSafetyError,
                        status = PlaygroundStatus.READY
                    )
                    return@launch
                }

                // 1. Ensure Playground WebView matches active Google account and wait briefly for load
                val expectedAuth = PlaygroundWebBridge.normalizeAuthUserValue(
                    _uiState.value.preferences.preferredGoogleAuthUser
                )
                if (webViewController.hasAttachedWebView() &&
                    webViewController.bootedGoogleAuthUser != expectedAuth
                ) {
                    webViewController.openNewPlaygroundChat(temporary = false)
                    delay(800L)
                }
                var readiness = webViewController.inspectPlaygroundReadiness()
                observeGoogleAccountFromReadiness(readiness)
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
                            statusNotice = app.getString(R.string.playground_waiting_load)
                        )
                    }
                    delay(450L)
                    readiness = webViewController.inspectPlaygroundReadiness()
                }
                _uiState.update { it.copy(playgroundStatus = readiness.status) }

                if (readiness.status == PlaygroundStatus.LOGIN_REQUIRED) {
                    val msg = app.getString(R.string.playground_login_needed_msg)
                    failPlaygroundMessage(modelPlaceholderId, msg, PlaygroundStatus.LOGIN_REQUIRED)
                    return@launch
                }
                if (readiness.status != PlaygroundStatus.READY) {
                    failPlaygroundMessage(
                        modelPlaceholderId = modelPlaceholderId,
                        errorMessage = app.getString(R.string.playground_waiting_load),
                        status = readiness.status
                    )
                    return@launch
                }

                // 2. Check whether media was already pre-uploaded into Playground DOM
                val batchSig = buildBatchSignature(resolvedAttachments)
                val initialProbe = if (resolvedAttachments.isNotEmpty() && batchSig == preUploadedBatchSignature) {
                    webViewController.inspectPlaygroundAttachmentUploadState()
                } else {
                    PlaygroundUploadProbe()
                }
                if (!initialProbe.errorText.isNullOrBlank() &&
                    TaskAgentProtocol.isImageSafetyPolicyError(initialProbe.errorText)
                ) {
                    stripImageAttachmentsFromUserMessage(userMessageId)
                    webViewController.clearPlaygroundComposerAttachments(dismissAlerts = true)
                    failPlaygroundMessage(
                        modelPlaceholderId = modelPlaceholderId,
                        errorMessage = buildSafetyPolicyRemovedMessage(initialProbe.errorText),
                        status = PlaygroundStatus.READY
                    )
                    return@launch
                }
                val alreadyUploaded = resolvedAttachments.isNotEmpty() &&
                    batchSig == preUploadedBatchSignature &&
                    initialProbe.chipCount > 0 &&
                    initialProbe.spinnerCount == 0 &&
                    initialProbe.errorText.isNullOrBlank()

                val allowToolsForTurn = !WebGroundingEngine.isTrivialDirectQuery(userText)
                val baseConfig = PlaygroundSendConfig(
                    promptText = userText,
                    attachments = resolvedAttachments,
                    attachmentsAlreadyUploaded = alreadyUploaded,
                    modelLabel = StudioCatalog.modelById(prefs.selectedModelId).label,
                    thinkingLevel = prefs.thinkingLevel,
                    systemInstruction = combinedSystemInstruction,
                    googleSearchEnabled = prefs.googleSearchEnabled && allowToolsForTurn,
                    urlContextEnabled = prefs.urlContextEnabled && allowToolsForTurn,
                    codeExecutionEnabled = prefs.codeExecutionEnabled && allowToolsForTurn,
                    structuredOutputEnabled = prefs.structuredOutputEnabled,
                    structuredOutputSchemaJson = prefs.structuredOutputSchemaJson
                )

                // 3. Apply tools & enrich with WebGroundingEngine (search + direct page fetch) when native Search/URL Context is unavailable on model (e.g. 4 Hydrogen)
                var effectivePrompt = userText
                var clientGroundingUsed = false
                var nativeSearchEnabled = prefs.googleSearchEnabled && allowToolsForTurn
                var nativeUrlContextEnabled = prefs.urlContextEnabled && allowToolsForTurn

                if ((nativeSearchEnabled || nativeUrlContextEnabled) && !prefs.structuredOutputEnabled) {
                    val toolsStatus = webViewController.inspectPlaygroundToolsAvailability(baseConfig)
                    val urlsInPrompt = WebGroundingEngine.extractUrls(userText)
                    val needClientSearch = nativeSearchEnabled &&
                        !toolsStatus.googleSearchApplied &&
                        WebGroundingEngine.shouldRunWebSearch(userText, urlsInPrompt.isNotEmpty())
                    val needClientUrlCtx = nativeUrlContextEnabled &&
                        !toolsStatus.urlContextApplied &&
                        urlsInPrompt.isNotEmpty()

                    if (needClientSearch || needClientUrlCtx) {
                        _uiState.update { it.copy(statusNotice = app.getString(R.string.web_grounding_fetching_notice)) }
                        val grounding = WebGroundingEngine.gatherGrounding(
                            prompt = userText,
                            enableSearch = needClientSearch,
                            enableUrlContext = needClientUrlCtx
                        )
                        if (grounding.hasGrounding) {
                            clientGroundingUsed = true
                            effectivePrompt = "$userText\n\n${grounding.promptContextBlock}"
                            _uiState.update { current ->
                                val updated = current.chatMessages.map { msg ->
                                    if (msg.id == modelPlaceholderId) {
                                        msg.copy(
                                            searchQueries = (msg.searchQueries + grounding.queries).distinct(),
                                            groundingSources = (msg.groundingSources + grounding.sources).distinctBy { it.url }
                                        )
                                    } else msg
                                }
                                current.copy(
                                    chatMessages = updated,
                                    statusNotice = app.getString(R.string.web_grounding_ready_notice, grounding.sources.size)
                                )
                            }
                        }
                    }
                }

                // 4. Submit prompt & attachments directly to Playground DOM (with automatic WebGroundingEngine + rate-limit cooldown fallback)
                var attempt = 0
                var rateLimitRetries = 0
                val activeAttachments = resolvedAttachments
                while (attempt < 2) {
                    val retryProbe = if (attempt == 0) {
                        null
                    } else if (activeAttachments.isNotEmpty()) {
                        webViewController.inspectPlaygroundAttachmentUploadState()
                    } else null
                    val attemptConfig = baseConfig.copy(
                        promptText = effectivePrompt,
                        attachments = activeAttachments,
                        attachmentsAlreadyUploaded = if (attempt == 0) {
                            alreadyUploaded
                        } else {
                            activeAttachments.isNotEmpty() &&
                                retryProbe != null &&
                                retryProbe.chipCount > 0 &&
                                retryProbe.spinnerCount == 0
                        },
                        googleSearchEnabled = nativeSearchEnabled,
                        urlContextEnabled = nativeUrlContextEnabled
                    )

                    val sendResult = webViewController.sendPromptToPlayground(
                        config = attemptConfig,
                        onStatusNotice = { notice ->
                            _uiState.update { it.copy(statusNotice = notice) }
                        }
                    )
                    if (!sendResult.sent) {
                        if (sendResult.status == "IMAGE_SAFETY_ERROR" ||
                            TaskAgentProtocol.isImageSafetyPolicyError(sendResult.message)
                        ) {
                            stripImageAttachmentsFromUserMessage(userMessageId)
                            webViewController.clearPlaygroundComposerAttachments(dismissAlerts = true)
                            failPlaygroundMessage(
                                modelPlaceholderId = modelPlaceholderId,
                                errorMessage = buildSafetyPolicyRemovedMessage(sendResult.message),
                                status = PlaygroundStatus.READY
                            )
                            return@launch
                        }
                        if (TaskAgentProtocol.isRateLimitError(sendResult.message) && rateLimitRetries < 2) {
                            rateLimitRetries++
                            val waitSec = TaskAgentProtocol.parseRateLimitWaitSeconds(sendResult.message)
                            for (rem in waitSec downTo 1) {
                                _uiState.update { it.copy(statusNotice = "Лимит запросов AI Studio · повтор через $rem сек.") }
                                delay(1000L)
                            }
                            continue
                        }
                        val nextStatus = if (sendResult.status == "LOGIN_REQUIRED") {
                            PlaygroundStatus.LOGIN_REQUIRED
                        } else {
                            PlaygroundStatus.LOADING
                        }
                        val errText = if (nextStatus == PlaygroundStatus.LOGIN_REQUIRED) {
                            app.getString(R.string.playground_login_needed_msg)
                        } else {
                            sendResult.message ?: "Не удалось отправить запрос в AI Studio Playground (${sendResult.status})."
                        }
                        failPlaygroundMessage(modelPlaceholderId, errText, nextStatus)
                        return@launch
                    }

                    preUploadedBatchSignature = null
                    _uiState.update {
                        it.copy(playgroundStatus = PlaygroundStatus.READY, statusNotice = null)
                    }

                    // 5. Stream thoughts + answer live from Playground DOM
                    var lastThought = ""
                    var lastAnswer = ""
                    var lastImageCount = 0
                    var idleTicks = 0
                    val savedOutputImagesCache = LinkedHashMap<String, ChatAttachmentMeta>()
                    val streamDeadline = System.currentTimeMillis() + 180_000L
                    var shouldRetryInternalError = false
                    var shouldRetryRateLimit = false
                    var rateLimitMessage: String? = null

                    while (System.currentTimeMillis() < streamDeadline) {
                        delay(220L)
                        val snap: PlaygroundPollSnapshot = webViewController.pollPlaygroundTurn(sendResult.beforeTurnCount)
                        if (snap.status == "LOGIN_REQUIRED") {
                            val msg = app.getString(R.string.playground_login_needed_msg)
                            failPlaygroundMessage(modelPlaceholderId, msg, PlaygroundStatus.LOGIN_REQUIRED)
                            return@launch
                        }

                        if (snap.answerText.isBlank() && TaskAgentProtocol.isImageSafetyPolicyError(snap.errorText)) {
                            stripImageAttachmentsFromUserMessage(userMessageId)
                            webViewController.clearPlaygroundComposerAttachments(dismissAlerts = true)
                            failPlaygroundMessage(
                                modelPlaceholderId = modelPlaceholderId,
                                errorMessage = buildSafetyPolicyRemovedMessage(snap.errorText),
                                status = PlaygroundStatus.READY
                            )
                            return@launch
                        }

                        val rateCandidate = listOfNotNull(
                            snap.errorText,
                            snap.answerText.takeIf { it.length < 280 && TaskAgentProtocol.isRateLimitError(it) }
                        ).firstOrNull { TaskAgentProtocol.isRateLimitError(it) }
                        if (rateCandidate != null && rateLimitRetries < 2) {
                            shouldRetryRateLimit = true
                            rateLimitMessage = rateCandidate
                            break
                        }

                        val materializedImages: List<ChatAttachmentMeta> = if (snap.outputImages.isNotEmpty()) {
                            withContext(Dispatchers.IO) {
                                snap.outputImages.mapIndexedNotNull { idx, img ->
                                    val cacheKey = img.dataUrl.ifBlank { img.remoteUrl }
                                    savedOutputImagesCache[cacheKey] ?: MediaAttachmentHelper.saveExtractedImageToDisk(
                                        context = app,
                                        fileNameHint = img.fileName.ifBlank { "crop_${idx + 1}.png" },
                                        mimeType = img.mimeType,
                                        dataUrlOrBase64 = img.dataUrl,
                                        remoteUrl = img.remoteUrl
                                    )?.also { saved ->
                                        if (cacheKey.isNotBlank()) savedOutputImagesCache[cacheKey] = saved
                                    }
                                }
                            }
                        } else {
                            emptyList()
                        }

                        val thoughtChanged = snap.thoughtText != lastThought
                        val answerChanged = snap.answerText != lastAnswer
                        val imagesChanged = materializedImages.size != lastImageCount
                        if (thoughtChanged || answerChanged || imagesChanged || snap.sources.isNotEmpty() || snap.searchQueries.isNotEmpty()) {
                            lastThought = snap.thoughtText
                            lastAnswer = snap.answerText
                            lastImageCount = materializedImages.size
                            _uiState.update { current ->
                                val updated = current.chatMessages.map { msg ->
                                    if (msg.id == modelPlaceholderId) {
                                        msg.copy(
                                            thinkingText = if (snap.thoughtText.isNotBlank()) snap.thoughtText else msg.thinkingText,
                                            text = if (snap.answerText.isNotBlank()) snap.answerText else msg.text,
                                            attachments = if (materializedImages.isNotEmpty()) materializedImages else msg.attachments,
                                            searchQueries = if (snap.searchQueries.isNotEmpty()) {
                                                (msg.searchQueries + snap.searchQueries).distinct()
                                            } else msg.searchQueries,
                                            groundingSources = if (snap.sources.isNotEmpty()) {
                                                (msg.groundingSources + snap.sources).distinctBy { it.url }
                                            } else msg.groundingSources
                                        )
                                    } else {
                                        msg
                                    }
                                }
                                current.copy(chatMessages = updated, statusNotice = null)
                            }
                        }

                        val readyToFinish = !snap.isGenerating &&
                            (snap.answerText.isNotBlank() || materializedImages.isNotEmpty() || snap.errorText != null)
                        if (readyToFinish && !thoughtChanged && !answerChanged && !imagesChanged) {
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
                            val finalIsError = snap.answerText.isBlank() &&
                                materializedImages.isEmpty() &&
                                !snap.errorText.isNullOrBlank()
                            _uiState.update { current ->
                                val updated = current.chatMessages.map { msg ->
                                    if (msg.id == modelPlaceholderId) {
                                        msg.copy(
                                            thinkingText = if (snap.thoughtText.isNotBlank()) snap.thoughtText else msg.thinkingText,
                                            text = finalAnswer,
                                            attachments = if (materializedImages.isNotEmpty()) materializedImages else msg.attachments,
                                            searchQueries = if (snap.searchQueries.isNotEmpty()) {
                                                (msg.searchQueries + snap.searchQueries).distinct()
                                            } else msg.searchQueries,
                                            groundingSources = if (snap.sources.isNotEmpty()) {
                                                (msg.groundingSources + snap.sources).distinctBy { it.url }
                                            } else msg.groundingSources,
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

                    if (shouldRetryRateLimit && rateLimitRetries < 2) {
                        rateLimitRetries++
                        val waitSec = TaskAgentProtocol.parseRateLimitWaitSeconds(rateLimitMessage)
                        _uiState.update { current ->
                            val updated = current.chatMessages.map { msg ->
                                if (msg.id == modelPlaceholderId) msg.copy(text = "") else msg
                            }
                            current.copy(chatMessages = updated)
                        }
                        for (rem in waitSec downTo 1) {
                            _uiState.update { it.copy(statusNotice = "Лимит запросов AI Studio · повтор через $rem сек.") }
                            delay(1000L)
                        }
                        continue
                    }

                    if (!shouldRetryInternalError) break
                    attempt++

                    // If native Search / URL Context caused "An internal error has occurred" (common on 4 Hydrogen), switch to client-side WebGroundingEngine
                    if ((nativeSearchEnabled || nativeUrlContextEnabled) && !prefs.structuredOutputEnabled) {
                        nativeSearchEnabled = false
                        nativeUrlContextEnabled = false
                        if (!clientGroundingUsed) {
                            _uiState.update { it.copy(statusNotice = app.getString(R.string.web_grounding_fetching_notice)) }
                            val grounding = WebGroundingEngine.gatherGrounding(
                                prompt = userText,
                                enableSearch = prefs.googleSearchEnabled && allowToolsForTurn,
                                enableUrlContext = prefs.urlContextEnabled && allowToolsForTurn,
                                forceSearch = prefs.googleSearchEnabled && allowToolsForTurn
                            )
                            if (grounding.hasGrounding) {
                                clientGroundingUsed = true
                                effectivePrompt = "$userText\n\n${grounding.promptContextBlock}"
                                _uiState.update { current ->
                                    val updated = current.chatMessages.map { msg ->
                                        if (msg.id == modelPlaceholderId) {
                                            msg.copy(
                                                searchQueries = (msg.searchQueries + grounding.queries).distinct(),
                                                groundingSources = (msg.groundingSources + grounding.sources).distinctBy { it.url }
                                            )
                                        } else msg
                                    }
                                    current.copy(
                                        chatMessages = updated,
                                        statusNotice = app.getString(R.string.web_grounding_ready_notice, grounding.sources.size)
                                    )
                                }
                            } else {
                                _uiState.update { it.copy(statusNotice = "Временный сбой Playground — повторяю без встроенного поиска…") }
                            }
                        } else {
                            _uiState.update { it.copy(statusNotice = "Временный сбой Playground — повторяю отправку…") }
                        }
                    } else {
                        _uiState.update {
                            it.copy(statusNotice = "Временный сбой Playground — повторяю отправку…")
                        }
                    }
                    delay(800L)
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
        userMessageId: String,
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
            val app = getApplication<Application>()
            val resolvedAttachments = resolveAndAwaitAttachments(
                userMessageId = userMessageId,
                initialAttachments = attachments,
                waitForPlaygroundUpload = false
            )

            val allowToolsForTurn = !WebGroundingEngine.isTrivialDirectQuery(userText)
            var attempt = 0
            var effectivePrompt = userText
            var useApiSearch = prefs.googleSearchEnabled && allowToolsForTurn
            var useApiUrlContext = prefs.urlContextEnabled && allowToolsForTurn
            val useApiCodeExecution = prefs.codeExecutionEnabled && allowToolsForTurn

            while (attempt < 2) {
                var pendingToolFallbackError: String? = null
                GeminiApiClient.streamGenerateContent(
                    apiKey = prefs.geminiApiKey,
                    modelId = prefs.selectedModelId,
                    history = history,
                    latestUserText = effectivePrompt,
                    latestAttachments = resolvedAttachments,
                    systemInstruction = combinedSystemInstruction,
                    thinkingLevel = prefs.thinkingLevel,
                    videoProcessingMode = prefs.videoProcessingMode,
                    enableGoogleSearch = useApiSearch,
                    enableUrlContext = useApiUrlContext,
                    enableCodeExecution = useApiCodeExecution,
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
                        is GeminiStreamEvent.ImageDelta -> {
                            val existingImgCount = _uiState.value.chatMessages
                                .firstOrNull { it.id == modelPlaceholderId }
                                ?.attachments?.count { it.isImage } ?: 0
                            val savedMeta = withContext(Dispatchers.IO) {
                                MediaAttachmentHelper.saveExtractedImageToDisk(
                                    context = app,
                                    fileNameHint = "output_${existingImgCount + 1}.png",
                                    mimeType = event.mimeType,
                                    dataUrlOrBase64 = event.base64Data
                                )
                            }
                            if (savedMeta != null) {
                                _uiState.update { current ->
                                    val updated = current.chatMessages.map { msg ->
                                        if (msg.id == modelPlaceholderId) {
                                            val imgIdx = msg.attachments.count { it.isImage }
                                            val marker = "\n\n![crop](studio-image://$imgIdx)\n\n"
                                            msg.copy(
                                                attachments = msg.attachments + savedMeta,
                                                thinkingText = if (event.isThought) msg.thinkingText + marker else msg.thinkingText,
                                                text = if (!event.isThought) msg.text + marker else msg.text
                                            )
                                        } else {
                                            msg
                                        }
                                    }
                                    current.copy(chatMessages = updated, statusNotice = null)
                                }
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
                                            searchQueries = (msg.searchQueries + event.queries).distinct(),
                                            groundingSources = (msg.groundingSources + event.sources).distinctBy { it.url }
                                        )
                                    } else {
                                        msg
                                    }
                                }
                                current.copy(chatMessages = updated, statusNotice = null)
                            }
                        }
                        is GeminiStreamEvent.Error -> {
                            val isSafetyErr = TaskAgentProtocol.isImageSafetyPolicyError(event.message) &&
                                resolvedAttachments.any { it.isImage }
                            if (isSafetyErr) {
                                stripImageAttachmentsFromUserMessage(userMessageId)
                            }
                            val displayError = if (isSafetyErr) {
                                buildSafetyPolicyRemovedMessage(event.message)
                            } else {
                                event.message
                            }
                            val errLower = event.message.lowercase()
                            val toolRelated = errLower.contains("search") ||
                                errLower.contains("grounding") ||
                                errLower.contains("urlcontext") ||
                                errLower.contains("url_context") ||
                                errLower.contains("tool") ||
                                errLower.contains("internal") ||
                                errLower.contains("unsupported")
                            val canFallback = !isSafetyErr &&
                                attempt == 0 &&
                                (useApiSearch || useApiUrlContext) &&
                                !prefs.structuredOutputEnabled &&
                                toolRelated
                            if (canFallback) {
                                pendingToolFallbackError = event.message
                            } else {
                                _uiState.update { current ->
                                    val updated = current.chatMessages.map { msg ->
                                        if (msg.id == modelPlaceholderId) {
                                            msg.copy(
                                                text = if (msg.text.isBlank()) displayError else "${msg.text}\n\n$displayError",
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
                            return@collect
                        }
                    }
                }

                val fallbackErr = pendingToolFallbackError ?: break
                attempt++
                _uiState.update { it.copy(statusNotice = app.getString(R.string.web_grounding_fetching_notice)) }
                val grounding = WebGroundingEngine.gatherGrounding(
                    prompt = userText,
                    enableSearch = prefs.googleSearchEnabled,
                    enableUrlContext = prefs.urlContextEnabled,
                    forceSearch = prefs.googleSearchEnabled
                )
                if (!grounding.hasGrounding) {
                    _uiState.update { current ->
                        val updated = current.chatMessages.map { msg ->
                            if (msg.id == modelPlaceholderId) {
                                msg.copy(
                                    text = if (msg.text.isBlank()) fallbackErr else "${msg.text}\n\n$fallbackErr",
                                    isStreaming = false,
                                    isError = true
                                )
                            } else msg
                        }
                        current.copy(
                            chatMessages = updated,
                            isStreaming = false,
                            statusNotice = null
                        )
                    }
                    persistActiveSession()
                    break
                }

                effectivePrompt = "$userText\n\n${grounding.promptContextBlock}"
                useApiSearch = false
                useApiUrlContext = false
                _uiState.update { current ->
                    val updated = current.chatMessages.map { msg ->
                        if (msg.id == modelPlaceholderId) {
                            msg.copy(
                                searchQueries = (msg.searchQueries + grounding.queries).distinct(),
                                groundingSources = (msg.groundingSources + grounding.sources).distinctBy { it.url }
                            )
                        } else msg
                    }
                    current.copy(
                        chatMessages = updated,
                        statusNotice = app.getString(R.string.web_grounding_ready_notice, grounding.sources.size)
                    )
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
            val profile = state.preferences.taskEngineProfile
            val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
                requested = level,
                usePlayground = state.preferences.usePlaygroundBridge,
                profile = profile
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
            val profile = state.preferences.taskEngineProfile
            val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
                requested = state.preferences.thinkingLevel,
                usePlayground = enabled,
                profile = profile
            )
            state.copy(
                preferences = state.preferences.copy(usePlaygroundBridge = enabled),
                taskAgentState = state.taskAgentState.copy(
                    engineProfile = profile,
                    commanderModelId = resolveCommanderModelId(profile),
                    commanderThinking = cmdThinking,
                    executorModelId = resolveExecutorModelId(profile),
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

    fun onNavigationUrlIntercepted(url: String) {
        observeGoogleAccountFromUrl(url)
    }

    fun clearGoogleAccountPreference() {
        updatePreferredGoogleAuthUser("")
        _uiState.update {
            it.copy(preferences = it.preferences.copy(primaryGoogleAccountEmail = ""))
        }
        viewModelScope.launch {
            settingsRepository.setPrimaryGoogleAccountEmail("")
        }
    }

    internal fun observeGoogleAccountFromUrl(url: String?) {
        if (url.isNullOrBlank()) return
        if (isArenaHostUrl(url)) return
        val extracted = PlaygroundWebBridge.extractGoogleAuthUser(url) ?: return
        applyDetectedGoogleAuthUser(extracted)
    }

    private fun observeGoogleAccountFromReadiness(readiness: com.example.ui.webview.PlaygroundReadiness) {
        observeGoogleAccountFromUrl(readiness.url)
        val detectedEmail = readiness.accountEmail.trim()
        if (detectedEmail.isBlank()) return
        val prefs = _uiState.value.preferences
        val currentPreferred = PlaygroundWebBridge.normalizeAuthUserValue(prefs.preferredGoogleAuthUser)
        val normalizedUrlAuth = PlaygroundWebBridge.normalizeAuthUserValue(
            PlaygroundWebBridge.extractGoogleAuthUser(readiness.url)
        )
        val primaryEmail = prefs.primaryGoogleAccountEmail.trim()

        if (primaryEmail.isBlank()) {
            if (currentPreferred.isBlank() && normalizedUrlAuth.isBlank()) {
                _uiState.update { it.copy(preferences = it.preferences.copy(primaryGoogleAccountEmail = detectedEmail)) }
                viewModelScope.launch { settingsRepository.setPrimaryGoogleAccountEmail(detectedEmail) }
            }
            return
        }

        if (detectedEmail.equals(primaryEmail, ignoreCase = true)) {
            if (currentPreferred.isNotBlank() &&
                normalizedUrlAuth.isBlank() &&
                webViewController.bootedGoogleAuthUser == currentPreferred &&
                readiness.status == PlaygroundStatus.READY
            ) {
                updatePreferredGoogleAuthUser("")
            }
        } else if (currentPreferred.isBlank()) {
            updatePreferredGoogleAuthUser(detectedEmail)
        }
    }

    private fun applyDetectedGoogleAuthUser(rawAuth: String?) {
        if (rawAuth == null) return
        val primaryEmail = _uiState.value.preferences.primaryGoogleAccountEmail.trim()
        val normalized = if (primaryEmail.isNotBlank() && rawAuth.trim().equals(primaryEmail, ignoreCase = true)) {
            ""
        } else {
            PlaygroundWebBridge.normalizeAuthUserValue(rawAuth)
        }
        updatePreferredGoogleAuthUser(normalized)
    }

    private fun updatePreferredGoogleAuthUser(nextAuthRaw: String) {
        val normalized = PlaygroundWebBridge.normalizeAuthUserValue(nextAuthRaw)
        val current = PlaygroundWebBridge.normalizeAuthUserValue(_uiState.value.preferences.preferredGoogleAuthUser)
        webViewController.preferredGoogleAuthUser = normalized
        taskPoolController.setPreferredGoogleAuthUser(normalized)
        if (normalized == current) return

        switchAccountBrowserSession(previousAuthUser = current, nextAuthUser = normalized)
        viewModelScope.launch {
            settingsRepository.setPreferredGoogleAuthUser(normalized)
            val stateSnap = _uiState.value
            if (stateSnap.preferences.usePlaygroundBridge &&
                (stateSnap.preferences.taskModeEnabled || stateSnap.taskAgentState.hasActiveBrowserSession)
            ) {
                taskPoolController.syncAiStudioSlotsForAccount(
                    profile = stateSnap.preferences.taskEngineProfile,
                    authUser = normalized
                )
            }
        }
    }

    private fun switchAccountBrowserSession(previousAuthUser: String, nextAuthUser: String) {
        val prevKey = TaskBrowserController.normalizeAccountKey(previousAuthUser)
        val nextKey = TaskBrowserController.normalizeAccountKey(nextAuthUser)
        val snapshot = _uiState.value
        val prevTask = snapshot.taskAgentState
        val wasTaskActive = activeTaskJob?.isActive == true || prevTask.isRunning
        if (wasTaskActive) {
            activeTaskJob?.cancel()
            activeTaskJob = null
            taskBrowserController.stopLoading()
            viewModelScope.launch {
                taskPoolController.stopAllGeneration()
            }
        }

        val prevToSave = if (wasTaskActive) {
            val updatedStages = prevTask.planStages.map { st ->
                if (st.status == com.example.model.TaskPlanStageStatus.ACTIVE) {
                    st.copy(status = com.example.model.TaskPlanStageStatus.PAUSED)
                } else {
                    st
                }
            }
            val nextLogs = prevTask.stepLogs + TaskStepLog(
                stepNumber = prevTask.stepCount,
                actor = "Вы",
                summary = "Пауза при смене аккаунта — сессия браузера сохранена",
                url = prevTask.currentUrl,
                isPauseOrError = true
            )
            prevTask.copy(
                phase = TaskAgentPhase.PAUSED_BY_USER,
                planStages = updatedStages,
                isBrowserVisible = false,
                hasActiveBrowserSession = true,
                hasResumableCheckpoint = true,
                pauseReason = "Пауза при смене аккаунта — вернитесь на этот аккаунт и нажмите «Продолжить».",
                liveActivityText = "Сессия сохранена для аккаунта",
                rateLimitCooldownSeconds = null,
                timerRemainingSeconds = null,
                timerTotalSeconds = null,
                timerLabel = null,
                stepLogs = nextLogs
            )
        } else {
            prevTask.copy(isBrowserVisible = false)
        }

        val prevHasSession = prevToSave.hasActiveBrowserSession ||
            prevToSave.goal.isNotBlank() ||
            prevToSave.currentUrl.startsWith("http") ||
            taskBrowserController.hasAccountSession(prevKey)
        if (prevHasSession) {
            savedAccountTaskStates[prevKey] = prevToSave
        } else {
            savedAccountTaskStates.remove(prevKey)
        }

        val restoredBrowser = taskBrowserController.switchAccountSession(nextKey)
        val exportedPrevBrowser = taskBrowserController.exportPersistedSession(
            accountKey = prevKey,
            hasActiveBrowserSession = prevToSave.hasActiveBrowserSession,
            fallbackUrl = prevToSave.currentUrl,
            fallbackTitle = prevToSave.pageTitle
        )
        if (!prevToSave.currentUrl.startsWith("http") && exportedPrevBrowser.currentUrl.startsWith("http")) {
            savedAccountTaskStates[prevKey] = prevToSave.copy(
                currentUrl = exportedPrevBrowser.currentUrl,
                pageTitle = prevToSave.pageTitle.ifBlank { exportedPrevBrowser.pageTitle },
                hasActiveBrowserSession = true
            )
        }

        val cachedNext = savedAccountTaskStates[nextKey]
        val prefs = snapshot.preferences
        val profile = prefs.taskEngineProfile
        val (cmdThinking, execThinking) = resolveTaskThinkingLevels(
            requested = prefs.thinkingLevel,
            usePlayground = prefs.usePlaygroundBridge,
            profile = profile
        )
        val poolState = taskPoolController.poolState.value
        val nextTaskState = if (cachedNext != null) {
            val resolvedUrl = if (cachedNext.currentUrl.startsWith("http")) {
                cachedNext.currentUrl
            } else {
                restoredBrowser.currentUrl
            }
            cachedNext.copy(
                engineProfile = profile,
                commanderModelId = resolveCommanderModelId(profile),
                commanderThinking = cmdThinking,
                executorModelId = resolveExecutorModelId(profile),
                executorThinking = execThinking,
                currentUrl = resolvedUrl,
                pageTitle = cachedNext.pageTitle.ifBlank { restoredBrowser.pageTitle },
                hasActiveBrowserSession = cachedNext.hasActiveBrowserSession ||
                    restoredBrowser.hasActiveBrowserSession ||
                    prefs.taskModeEnabled,
                isBrowserVisible = false,
                poolState = poolState
            )
        } else {
            TaskAgentState(
                engineProfile = profile,
                commanderModelId = resolveCommanderModelId(profile),
                commanderThinking = cmdThinking,
                executorModelId = resolveExecutorModelId(profile),
                executorThinking = execThinking,
                currentUrl = restoredBrowser.currentUrl,
                pageTitle = restoredBrowser.pageTitle,
                hasActiveBrowserSession = restoredBrowser.hasActiveBrowserSession || prefs.taskModeEnabled,
                isBrowserVisible = false,
                poolState = poolState
            )
        }

        _uiState.update { state ->
            val updatedMsgs = if (wasTaskActive) {
                state.chatMessages.map { msg ->
                    if (msg.isStreaming || msg.id == prevTask.targetMessageId) {
                        msg.copy(
                            text = msg.text.ifBlank {
                                "Сессия поставлена на паузу при смене аккаунта."
                            },
                            isStreaming = false
                        )
                    } else {
                        msg
                    }
                }
            } else {
                state.chatMessages
            }
            state.copy(
                preferences = state.preferences.copy(preferredGoogleAuthUser = nextKey),
                chatMessages = updatedMsgs,
                isStreaming = if (wasTaskActive) false else state.isStreaming,
                statusNotice = if (wasTaskActive) null else state.statusNotice,
                taskAgentState = nextTaskState,
                hasSavedAccountBrowserSession = hasSavedBrowserSessions()
            )
        }
        syncBackgroundKeepAliveService()

        viewModelScope.launch {
            if (prevHasSession) {
                taskCheckpointStore.save(prevToSave, prevKey)
                if (exportedPrevBrowser.hasActiveBrowserSession || exportedPrevBrowser.currentUrl.startsWith("http")) {
                    taskCheckpointStore.saveBrowserSession(exportedPrevBrowser, prevKey)
                }
            } else {
                taskCheckpointStore.clear(prevKey)
                taskCheckpointStore.clearBrowserSession(prevKey)
            }

            if (cachedNext == null) {
                val diskCheckpoint = taskCheckpointStore.load(nextKey)
                val diskBrowser = taskCheckpointStore.loadBrowserSession(nextKey)
                if (diskBrowser != null) {
                    taskBrowserController.importPersistedSession(nextKey, diskBrowser)
                }
                if (currentAccountKey() == nextKey && (diskCheckpoint != null || diskBrowser != null)) {
                    val curTask = _uiState.value.taskAgentState
                    if (curTask.phase == TaskAgentPhase.IDLE &&
                        curTask.goal.isBlank() &&
                        !curTask.currentUrl.startsWith("http")
                    ) {
                        val restoredFromDisk = when {
                            diskCheckpoint != null && diskCheckpoint.goal.isNotBlank() && diskCheckpoint.isPaused -> {
                                val resolvedUrl = if (diskCheckpoint.currentUrl.startsWith("http")) {
                                    diskCheckpoint.currentUrl
                                } else {
                                    diskBrowser?.currentUrl ?: diskCheckpoint.currentUrl
                                }
                                diskCheckpoint.copy(
                                    engineProfile = curTask.engineProfile,
                                    commanderModelId = curTask.commanderModelId,
                                    commanderThinking = curTask.commanderThinking,
                                    executorModelId = curTask.executorModelId,
                                    executorThinking = curTask.executorThinking,
                                    currentUrl = resolvedUrl,
                                    pageTitle = diskCheckpoint.pageTitle.ifBlank { diskBrowser?.pageTitle.orEmpty() },
                                    hasActiveBrowserSession = true,
                                    isBrowserVisible = false,
                                    hasResumableCheckpoint = true,
                                    poolState = taskPoolController.poolState.value
                                )
                            }
                            diskBrowser != null && (diskBrowser.hasActiveBrowserSession || diskBrowser.currentUrl.startsWith("http")) -> {
                                curTask.copy(
                                    currentUrl = diskBrowser.currentUrl,
                                    pageTitle = diskBrowser.pageTitle,
                                    hasActiveBrowserSession = true,
                                    isBrowserVisible = false
                                )
                            }
                            else -> null
                        }
                        if (restoredFromDisk != null) {
                            savedAccountTaskStates[nextKey] = restoredFromDisk
                            _uiState.update { st ->
                                if (currentAccountKey() == nextKey) {
                                    st.copy(
                                        taskAgentState = restoredFromDisk,
                                        hasSavedAccountBrowserSession = true
                                    )
                                } else {
                                    st
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun onPageStarted(url: String?, canBack: Boolean, canForward: Boolean) {
        observeGoogleAccountFromUrl(url)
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
        observeGoogleAccountFromUrl(nextUrl)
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
        if (_uiState.value.activeWorkspaceMode != StudioWorkspaceMode.ARENA_WEB &&
            nextUrl.contains("temporary=true", ignoreCase = true)
        ) {
            scheduleTemporaryChatDisableSweep()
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
        observeGoogleAccountFromUrl(safeUrl)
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
        if (_uiState.value.activeWorkspaceMode != StudioWorkspaceMode.ARENA_WEB &&
            safeUrl.contains("aistudio.google.com", ignoreCase = true)
        ) {
            scheduleTemporaryChatDisableSweep()
        }
        if (_uiState.value.activeWorkspaceMode == StudioWorkspaceMode.WEB_STUDIO &&
            ChatHistoryImporter.isSyncableAiStudioChatUrl(safeUrl)
        ) {
            scheduleWebChatAutoSync(safeUrl)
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

    private fun scheduleTemporaryChatDisableSweep() {
        viewModelScope.launch {
            webViewController.disableTemporaryChat()
            delay(350L)
            if (_uiState.value.activeWorkspaceMode != StudioWorkspaceMode.ARENA_WEB) {
                webViewController.disableTemporaryChat()
            }
            delay(900L)
            if (_uiState.value.activeWorkspaceMode != StudioWorkspaceMode.ARENA_WEB) {
                webViewController.disableTemporaryChat()
            }
        }
    }

    private fun syncBackgroundKeepAliveService() {
        val state = _uiState.value
        val task = state.taskAgentState
        val keepAlive = state.preferences.keepTabsAliveScreenOff || task.isRunning || task.needsUserAttention
        val title = if (task.isRunning) {
            "Задача · ${task.engineProfile.badge}"
        } else {
            "AI Studio · Вкладки активны"
        }
        val subtitle = when {
            task.isRunning && task.liveActivityText.isNotBlank() -> task.liveActivityText
            task.needsUserAttention -> task.pauseReason ?: "Требуется подтверждение в браузере"
            else -> "Вкладки и YouTube продолжают загружаться при выключенном экране"
        }
        val key = "$keepAlive|$title|$subtitle"
        if (key == lastKeepAliveKey) return
        lastKeepAliveKey = key
        val app = getApplication<Application>()
        if (keepAlive) {
            TaskBackgroundKeepAliveService.startOrUpdate(app, title = title, subtitle = subtitle)
        } else {
            TaskBackgroundKeepAliveService.stop(app)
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
