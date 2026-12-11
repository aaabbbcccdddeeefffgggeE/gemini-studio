package com.example.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.export.ExportedDocument
import com.example.model.StudioCatalog
import com.example.model.StudioTab
import com.example.model.StudioWorkspaceMode
import com.example.ui.screens.GeminiChatScreen
import com.example.ui.screens.PromptHelperScreen
import com.example.ui.screens.SectionsScreen
import com.example.ui.screens.StudioTopBar
import com.example.ui.screens.ToolsScreen
import com.example.ui.webview.StudioWebViewPane
import com.example.ui.webview.TaskBrowserOverlayHost
import com.example.ui.webview.TaskPlaygroundPoolHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun StudioApp(
    viewModel: StudioViewModel
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val view = LocalView.current
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    fun showMessage(message: String) {
        coroutineScope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    fun copyToClipboard(text: String, toastMessage: String = context.getString(R.string.msg_copied)) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("AI Studio", text))
        showMessage(toastMessage)
    }

    fun saveAndOpenDocument(doc: ExportedDocument) {
        coroutineScope.launch {
            val (savedUri, cacheUri) = withContext(Dispatchers.IO) {
                val mediaUri = saveDocumentToDownloads(context, doc.fileName, doc.mimeType, doc.bytes)
                val fileUri = runCatching {
                    val dir = File(context.cacheDir, "exports").apply { mkdirs() }
                    val file = File(dir, doc.fileName)
                    file.writeBytes(doc.bytes)
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }.getOrNull()
                mediaUri to fileUri
            }
            val openUri = cacheUri ?: savedUri
            if (openUri != null) {
                val opened = runCatching {
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(openUri, doc.mimeType)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(intent)
                }.isSuccess
                when {
                    opened && savedUri != null ->
                        showMessage(context.getString(R.string.msg_download_saved, doc.fileName))
                    savedUri != null ->
                        showMessage(context.getString(R.string.msg_export_saved_no_viewer, doc.fileName))
                }
            } else {
                showMessage(context.getString(R.string.msg_download_error))
            }
        }
    }

    DisposableEffect(uiState.preferences.keepScreenOn) {
        view.keepScreenOn = uiState.preferences.keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    val handleBack = !uiState.taskAgentState.isBrowserVisible && (
        uiState.isZenMode ||
            uiState.isFindBarOpen ||
            (uiState.activeTab == StudioTab.STUDIO && uiState.isTopBarExpanded) ||
            uiState.activeTab != StudioTab.STUDIO ||
            (uiState.activeWorkspaceMode.isWebWorkspace && uiState.canGoBack)
        )

    BackHandler(enabled = handleBack) {
        when {
            uiState.isZenMode -> viewModel.setZenMode(false)
            uiState.isFindBarOpen -> viewModel.closeFindBar()
            uiState.activeTab != StudioTab.STUDIO -> viewModel.selectTab(StudioTab.STUDIO)
            uiState.isTopBarExpanded -> viewModel.setTopBarExpanded(false)
            uiState.activeWorkspaceMode.isWebWorkspace && uiState.canGoBack ->
                viewModel.webViewController.goBack()
        }
    }

    Scaffold(
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.navigationBarsPadding()
            )
        },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            if (!uiState.isZenMode) {
                StudioTopBar(
                    isExpanded = uiState.isTopBarExpanded || uiState.activeTab != StudioTab.STUDIO,
                    activeTab = uiState.activeTab,
                    activeWorkspaceMode = uiState.activeWorkspaceMode,
                    currentUrl = uiState.currentUrl,
                    pageTitle = uiState.pageTitle,
                    isLoading = uiState.isLoading,
                    loadProgress = uiState.loadProgress,
                    canGoBack = uiState.canGoBack,
                    canGoForward = uiState.canGoForward,
                    desktopMode = uiState.preferences.desktopMode,
                    isFindBarOpen = uiState.isFindBarOpen,
                    findQuery = uiState.findQuery,
                    findActiveMatch = uiState.findActiveMatch,
                    findTotalMatches = uiState.findTotalMatches,
                    onToggleExpanded = {
                        if (uiState.activeTab != StudioTab.STUDIO) {
                            viewModel.selectTab(StudioTab.STUDIO)
                        } else {
                            viewModel.toggleTopBarExpanded()
                        }
                    },
                    onSelectTab = viewModel::selectTab,
                    onSwitchWorkspaceMode = { mode -> viewModel.switchWorkspaceMode(mode) },
                    onBack = { viewModel.webViewController.goBack() },
                    onForward = { viewModel.webViewController.goForward() },
                    onReloadOrStop = {
                        if (uiState.isLoading) {
                            viewModel.webViewController.stopLoading()
                        } else {
                            viewModel.webViewController.reload()
                        }
                    },
                    onToggleDesktopMode = { viewModel.toggleDesktopMode() },
                    onOpenFind = viewModel::openFindBar,
                    onEnterZenMode = { viewModel.setZenMode(true) },
                    onFindQueryChange = viewModel::updateFindQuery,
                    onFindNext = viewModel::findNext,
                    onCloseFind = viewModel::closeFindBar
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .then(
                    if (uiState.isZenMode) {
                        Modifier.statusBarsPadding()
                    } else {
                        Modifier
                    }
                )
                .navigationBarsPadding()
                .imePadding()
        ) {
            if (uiState.isInitialized) {
                val keepAliveInBackground = uiState.preferences.keepTabsAliveScreenOff ||
                    uiState.taskAgentState.isRunning ||
                    uiState.taskAgentState.needsUserAttention

                // Keep WebView alive silently underneath Gemini GUI so Playground preloads at launch
                if (uiState.preferences.usePlaygroundBridge || uiState.hasOpenedWebStudio || uiState.activeWorkspaceMode.isWebWorkspace) {
                    StudioWebViewPane(
                        initialUrl = uiState.initialUrl,
                        currentUrl = uiState.currentUrl,
                        desktopMode = uiState.preferences.desktopMode,
                        textZoomPercent = uiState.preferences.textZoomPercent,
                        agentModulesEnabled = uiState.preferences.agentModulesEnabled,
                        hasError = uiState.hasError,
                        errorDescription = uiState.errorDescription,
                        controller = viewModel.webViewController,
                        onPageStarted = viewModel::onPageStarted,
                        onPageProgress = viewModel::onPageProgress,
                        onPageTitle = viewModel::onPageTitle,
                        onPageFinished = viewModel::onPageFinished,
                        onHistoryUpdated = viewModel::onHistoryUpdated,
                        onPageError = viewModel::onPageError,
                        onFindResults = viewModel::onFindResults,
                        onShowMessage = ::showMessage,
                        onNavigationUrlDetected = viewModel::onNavigationUrlIntercepted,
                        keepAliveInBackground = keepAliveInBackground
                    )
                }

                // Dedicated Task Browser WebView (kept off-layer when hidden so viewport & cookies persist per account)
                if (uiState.taskAgentState.hasActiveBrowserSession ||
                    uiState.hasSavedAccountBrowserSession ||
                    (uiState.preferences.showTaskModeExperimental && uiState.preferences.taskModeEnabled)
                ) {
                    TaskBrowserOverlayHost(
                        isVisible = uiState.taskAgentState.isBrowserVisible,
                        taskState = uiState.taskAgentState,
                        controller = viewModel.taskBrowserController,
                        onUrlOrTitleChanged = viewModel::onTaskBrowserUrlOrTitleChanged,
                        onPauseAgent = viewModel::pauseTaskAgent,
                        onResumeAgent = viewModel::resumeTaskAgent,
                        onConfirmPendingAction = viewModel::confirmPendingTaskAction,
                        onCancelPendingAction = viewModel::cancelPendingTaskAction,
                        onStopAgent = viewModel::stopTaskAgent,
                        onCloseOverlay = viewModel::closeTaskBrowser,
                        onShowMessage = ::showMessage,
                        keepAliveInBackground = keepAliveInBackground || uiState.taskAgentState.hasActiveBrowserSession,
                        activeAccountKey = uiState.preferences.preferredGoogleAuthUser
                    )
                }

                // Playground Pool for Task Mode (Main/Low1/Low2 or Live single or Arena+Hydrogen)
                if (uiState.preferences.usePlaygroundBridge &&
                    uiState.preferences.showTaskModeExperimental &&
                    (uiState.preferences.taskModeEnabled ||
                        uiState.taskAgentState.hasActiveBrowserSession ||
                        uiState.taskAgentState.isRunning ||
                        uiState.taskAgentState.needsUserAttention)
                ) {
                    TaskPlaygroundPoolHost(
                        poolController = viewModel.taskPoolController,
                        engineProfile = uiState.preferences.taskEngineProfile,
                        preferredGoogleAuthUser = uiState.preferences.preferredGoogleAuthUser,
                        keepAliveInBackground = keepAliveInBackground,
                        onSlotPageStarted = viewModel::onTaskPoolSlotStarted,
                        onSlotPageFinished = viewModel::onTaskPoolSlotFinished
                    )
                }

                // Gemini App mode (instant native GUI backed by Playground bridge or direct API)
                if (uiState.activeWorkspaceMode == StudioWorkspaceMode.GEMINI_APP) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .zIndex(1f)
                            .background(MaterialTheme.colorScheme.background)
                    ) {
                        LaunchedEffect(uiState.attachmentError) {
                            val err = uiState.attachmentError
                            if (!err.isNullOrBlank()) {
                                showMessage(err)
                            }
                        }
                        GeminiChatScreen(
                            apiKey = uiState.preferences.geminiApiKey,
                            selectedModelId = uiState.preferences.selectedModelId,
                            thinkingLevel = uiState.preferences.thinkingLevel,
                            videoProcessingMode = uiState.preferences.videoProcessingMode,
                            googleSearchEnabled = uiState.preferences.googleSearchEnabled,
                            urlContextEnabled = uiState.preferences.urlContextEnabled,
                            codeExecutionEnabled = uiState.preferences.codeExecutionEnabled,
                            showThinkingInChat = uiState.preferences.showThinkingInChat,
                            customSystemInstruction = uiState.preferences.customSystemInstruction,
                            usePlaygroundBridge = uiState.preferences.usePlaygroundBridge,
                            playgroundStatus = uiState.playgroundStatus,
                            structuredOutputEnabled = uiState.preferences.structuredOutputEnabled,
                            structuredOutputSchemaJson = uiState.preferences.structuredOutputSchemaJson,
                            showTaskModeExperimental = uiState.preferences.showTaskModeExperimental,
                            messages = uiState.chatMessages,
                            chatSessions = uiState.chatSessions,
                            activeChatId = uiState.activeChatId,
                            hasOpenedWebStudio = uiState.hasOpenedWebStudio,
                            composerText = uiState.composerText,
                            pendingAttachments = uiState.pendingAttachments,
                            attachmentError = uiState.attachmentError,
                            isStreaming = uiState.isStreaming,
                            statusNotice = uiState.statusNotice,
                            onComposerChange = viewModel::updateComposerText,
                            onDismissAttachmentError = viewModel::dismissAttachmentError,
                            onSendMessage = viewModel::sendGeminiMessage,
                            onStopStreaming = viewModel::stopStreaming,
                            onNewChat = { viewModel.startNewChat() },
                            onRegenerateLast = viewModel::regenerateLastResponse,
                            onSelectModel = viewModel::setSelectedModelId,
                            onSelectThinkingLevel = viewModel::setThinkingLevel,
                            onSelectVideoProcessingMode = viewModel::setVideoProcessingMode,
                            onToggleGoogleSearch = viewModel::setGoogleSearchEnabled,
                            onToggleUrlContext = viewModel::setUrlContextEnabled,
                            onToggleCodeExecution = viewModel::setCodeExecutionEnabled,
                            onToggleShowThinking = viewModel::setShowThinkingInChat,
                            onTogglePlaygroundBridge = viewModel::setUsePlaygroundBridge,
                            onToggleStructuredOutput = viewModel::setStructuredOutputEnabled,
                            onSaveStructuredSchema = viewModel::setStructuredOutputSchemaJson,
                            onToggleShowTaskExperimental = viewModel::setShowTaskModeExperimental,
                            onSaveApiKey = { key ->
                                viewModel.setGeminiApiKey(key)
                                showMessage(
                                    if (key.isNotBlank()) context.getString(R.string.msg_api_key_saved)
                                    else context.getString(R.string.msg_api_key_cleared)
                                )
                            },
                            onSaveSystemInstruction = viewModel::setCustomSystemInstruction,
                            onAddAttachments = viewModel::addAttachments,
                            onAttachMediaUris = { uris ->
                                viewModel.attachMediaUris(uris, onMessage = ::showMessage)
                            },
                            onRemoveAttachment = viewModel::removeAttachment,
                            onApplyStarterPrompt = viewModel::applyStarterPrompt,
                            onSelectSession = viewModel::selectChatSession,
                            onDeleteSession = viewModel::deleteChatSession,
                            onImportHistoryRaw = { raw, title, rawMode ->
                                viewModel.importAllStoriesOrHistory(raw, title, rawMode = rawMode)
                            },
                            onImportFromWebStudio = { rawMode ->
                                viewModel.importFromWebStudio(rawMode = rawMode) { imported ->
                                    if (imported != null) {
                                        showMessage(
                                            context.getString(
                                                R.string.msg_import_success,
                                                imported.title,
                                                imported.messages.size
                                            )
                                        )
                                    } else {
                                        showMessage(context.getString(R.string.msg_import_web_empty))
                                    }
                                }
                            },
                            onRefreshWebSync = viewModel::syncVisitedWebChatNow,
                            onSwitchToWebStudio = { url ->
                                viewModel.switchWorkspaceMode(StudioWorkspaceMode.WEB_STUDIO, url)
                            },
                            onOpenUrl = viewModel::openUrl,
                            onCopyText = { text -> copyToClipboard(text) },
                            onExportDocument = ::saveAndOpenDocument,
                            onShowMessage = ::showMessage,
                            taskModeEnabled = uiState.preferences.taskModeEnabled,
                            taskAgentState = uiState.taskAgentState,
                            taskPoolState = uiState.taskAgentState.poolState,
                            taskEngineProfile = uiState.preferences.taskEngineProfile,
                            keepTabsAliveScreenOff = uiState.preferences.keepTabsAliveScreenOff,
                            onToggleTaskMode = viewModel::setTaskModeEnabled,
                            onSelectTaskEngineProfile = viewModel::setTaskEngineProfile,
                            onToggleKeepTabsAliveScreenOff = viewModel::setKeepTabsAliveScreenOff,
                            onOpenTaskBrowser = viewModel::openTaskBrowser,
                            onPauseTaskAgent = viewModel::pauseTaskAgent,
                            onResumeTaskAgent = viewModel::resumeTaskAgent,
                            onConfirmPendingTaskAction = viewModel::confirmPendingTaskAction,
                            onCancelPendingTaskAction = viewModel::cancelPendingTaskAction,
                            onToggleTaskCardMinimized = viewModel::toggleTaskCardMinimized,
                            onStopTaskAgent = viewModel::stopTaskAgent,
                            onDismissTaskCard = viewModel::dismissTaskCard
                        )
                    }
                }
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            }

            // Secondary tabs overlay cleanly above chat/web panes
            AnimatedVisibility(
                visible = uiState.activeTab != StudioTab.STUDIO,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.zIndex(5f)
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    when (uiState.activeTab) {
                        StudioTab.SECTIONS -> SectionsScreen(
                            currentUrl = uiState.currentUrl,
                            recentPages = uiState.recentPages,
                            onOpenUrl = viewModel::openUrl,
                            onCopyUrl = { url -> copyToClipboard(url) }
                        )
                        StudioTab.PROMPTS -> PromptHelperScreen(
                            draft = uiState.promptDraft,
                            onDraftChange = viewModel::updatePromptDraft,
                            onWrapDraft = viewModel::wrapPromptDraft,
                            onApplyTemplate = viewModel::applyPromptTemplate,
                            onInjectIntoStudio = { text ->
                                if (uiState.activeWorkspaceMode == StudioWorkspaceMode.GEMINI_APP) {
                                    viewModel.updateComposerText(text)
                                    viewModel.selectTab(StudioTab.STUDIO)
                                    showMessage(context.getString(R.string.msg_injected_chat))
                                } else {
                                    viewModel.selectTab(StudioTab.STUDIO)
                                    viewModel.webViewController.injectPromptText(text) { injected ->
                                        if (injected) {
                                            showMessage(context.getString(R.string.msg_injected))
                                        } else {
                                            copyToClipboard(
                                                text = text,
                                                toastMessage = context.getString(R.string.msg_inject_fallback)
                                            )
                                        }
                                    }
                                }
                            },
                            onCopyPrompt = { text -> copyToClipboard(text) }
                        )
                        StudioTab.TOOLS -> ToolsScreen(
                            preferences = uiState.preferences,
                            onSaveApiKey = { key ->
                                viewModel.setGeminiApiKey(key)
                                showMessage(
                                    if (key.isNotBlank()) context.getString(R.string.msg_api_key_saved)
                                    else context.getString(R.string.msg_api_key_cleared)
                                )
                            },
                            onSelectModelId = viewModel::setSelectedModelId,
                            onSelectThinkingLevel = viewModel::setThinkingLevel,
                            onSelectVideoProcessingMode = viewModel::setVideoProcessingMode,
                            onToggleGoogleSearch = viewModel::setGoogleSearchEnabled,
                            onToggleUrlContext = viewModel::setUrlContextEnabled,
                            onToggleCodeExecution = viewModel::setCodeExecutionEnabled,
                            onToggleShowThinking = viewModel::setShowThinkingInChat,
                            onOpenGetApiKeyPage = {
                                viewModel.openUrl(StudioCatalog.API_KEY_URL)
                            },
                            onDesktopModeChange = viewModel::setDesktopMode,
                            onKeepScreenOnChange = viewModel::setKeepScreenOn,
                            onSelectTaskEngineProfile = viewModel::setTaskEngineProfile,
                            onToggleKeepTabsAliveScreenOff = viewModel::setKeepTabsAliveScreenOff,
                            onTextZoomChange = viewModel::setTextZoom,
                            onThemeModeChange = viewModel::setThemeMode,
                            onStartSectionChange = viewModel::setStartSection,
                            onAgentModulesEnabledChange = viewModel::setAgentModulesEnabled,
                            onCopyModulesInstruction = {
                                copyToClipboard(
                                    text = StudioCatalog.agentModulesSystemInstruction,
                                    toastMessage = context.getString(R.string.msg_modules_prompt_copied)
                                )
                            },
                            onOpenFindInPage = viewModel::openFindBar,
                            onEnterZenMode = { viewModel.setZenMode(true) },
                            onScrollToTop = {
                                if (!uiState.activeWorkspaceMode.isWebWorkspace) {
                                    viewModel.switchWorkspaceMode(StudioWorkspaceMode.WEB_STUDIO)
                                }
                                viewModel.webViewController.scrollToTop()
                            },
                            onOpenDownloads = {
                                runCatching {
                                    context.startActivity(
                                        Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)
                                    )
                                }
                            },
                            onShareCurrentUrl = {
                                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_SUBJECT, uiState.pageTitle)
                                    putExtra(Intent.EXTRA_TEXT, uiState.currentUrl)
                                }
                                context.startActivity(
                                    Intent.createChooser(shareIntent, uiState.pageTitle)
                                )
                            },
                            onCopyCurrentUrl = { copyToClipboard(uiState.currentUrl) },
                            onOpenInExternalBrowser = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(uiState.currentUrl))
                                    )
                                }
                            },
                            onClearCache = {
                                viewModel.webViewController.clearCache()
                                showMessage(context.getString(R.string.msg_cache_cleared))
                            },
                            onClearCookies = {
                                val targetMode = if (uiState.activeWorkspaceMode == StudioWorkspaceMode.ARENA_WEB) {
                                    StudioWorkspaceMode.ARENA_WEB
                                } else {
                                    StudioWorkspaceMode.WEB_STUDIO
                                }
                                if (targetMode != StudioWorkspaceMode.ARENA_WEB) {
                                    viewModel.clearGoogleAccountPreference()
                                }
                                val resetUrl = if (targetMode == StudioWorkspaceMode.ARENA_WEB) {
                                    StudioCatalog.ARENA_URL
                                } else {
                                    StudioCatalog.sectionById(uiState.preferences.startSectionId).url
                                }
                                viewModel.webViewController.clearCookiesAndReload(resetUrl)
                                viewModel.switchWorkspaceMode(targetMode, resetUrl)
                                showMessage(context.getString(R.string.msg_cookies_cleared))
                            }
                        )
                        StudioTab.STUDIO -> Unit
                    }
                }
            }

            AnimatedVisibility(
                visible = uiState.isZenMode,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
                    .zIndex(6f)
            ) {
                Surface(
                    onClick = { viewModel.setZenMode(false) },
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
                    tonalElevation = 6.dp,
                    shadowElevation = 6.dp,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("exit_zen_fab")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FullscreenExit,
                            contentDescription = stringResource(R.string.cd_exit_zen),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(R.string.exit_zen_label),
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }
        }
    }
}

private fun saveDocumentToDownloads(
    context: Context,
    fileName: String,
    mimeType: String,
    bytes: ByteArray
): Uri? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
        put(MediaStore.Downloads.MIME_TYPE, mimeType)
        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        put(MediaStore.Downloads.IS_PENDING, 1)
    }
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
    val ok = runCatching {
        resolver.openOutputStream(uri)?.use { it.write(bytes) } != null
    }.getOrDefault(false)
    if (!ok) {
        runCatching { resolver.delete(uri, null, null) }
        return null
    }
    resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
    return uri
}
