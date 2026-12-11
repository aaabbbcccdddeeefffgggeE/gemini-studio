package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PermMedia
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.export.ExportedDocument
import com.example.model.AttachmentUploadStatus
import com.example.model.ChatAttachment
import com.example.model.ChatAttachmentMeta
import com.example.model.ChatMessage
import com.example.model.ChatRole
import com.example.model.ChatSession
import com.example.model.StudioCatalog
import com.example.model.TaskAgentPhase
import com.example.model.TaskAgentState
import com.example.model.TaskEngineProfile
import com.example.model.TaskPoolState
import com.example.model.ThinkingLevel
import com.example.model.VideoProcessingMode
import com.example.ui.components.ApiKeySetupDialog
import com.example.ui.components.AudioRecorderController
import com.example.ui.components.DetectedExportModule
import com.example.ui.components.GeminiEdgeDrawerSheet
import com.example.ui.components.GeminiFormattedResponse
import com.example.ui.components.GeminiSettingsDialog
import com.example.ui.components.GeminiTwoStarsIcon
import com.example.ui.components.GroundingSourcesRow
import com.example.ui.components.ImportHistoryDialog
import com.example.ui.components.MediaAttachmentHelper
import com.example.ui.components.MediaImagePreviewDialog
import com.example.ui.components.PreviewImagePayload
import com.example.ui.components.TaskAgentLiveCard
import com.example.ui.components.TaskPoolStatusBanner
import com.example.ui.components.ThinkingDisclosureCard
import com.example.ui.components.detectExportableModules
import com.example.ui.components.rememberAttachmentThumbnail
import com.example.ui.components.rememberHighResImageBitmap
import com.example.ui.components.stripInlineImagePlaceholders
import com.example.ui.webview.PlaygroundStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun GeminiChatScreen(
    apiKey: String,
    selectedModelId: String,
    thinkingLevel: ThinkingLevel,
    videoProcessingMode: VideoProcessingMode,
    googleSearchEnabled: Boolean,
    urlContextEnabled: Boolean,
    codeExecutionEnabled: Boolean,
    showThinkingInChat: Boolean,
    customSystemInstruction: String,
    usePlaygroundBridge: Boolean = true,
    playgroundStatus: PlaygroundStatus = PlaygroundStatus.LOADING,
    structuredOutputEnabled: Boolean = false,
    structuredOutputSchemaJson: String = StudioCatalog.DEFAULT_STRUCTURED_SCHEMA_JSON,
    showTaskModeExperimental: Boolean = false,
    messages: List<ChatMessage>,
    chatSessions: List<ChatSession>,
    activeChatId: String,
    hasOpenedWebStudio: Boolean,
    composerText: String,
    pendingAttachments: List<ChatAttachment>,
    attachmentError: String? = null,
    isStreaming: Boolean,
    statusNotice: String?,
    onComposerChange: (String) -> Unit,
    onDismissAttachmentError: () -> Unit = {},
    onSendMessage: () -> Unit,
    onStopStreaming: () -> Unit,
    onNewChat: () -> Unit,
    onRegenerateLast: () -> Unit,
    onSelectModel: (String) -> Unit,
    onSelectThinkingLevel: (ThinkingLevel) -> Unit,
    onSelectVideoProcessingMode: (VideoProcessingMode) -> Unit,
    onToggleGoogleSearch: (Boolean) -> Unit,
    onToggleUrlContext: (Boolean) -> Unit,
    onToggleCodeExecution: (Boolean) -> Unit,
    onToggleShowThinking: (Boolean) -> Unit,
    onTogglePlaygroundBridge: (Boolean) -> Unit = {},
    onToggleStructuredOutput: (Boolean) -> Unit = {},
    onSaveStructuredSchema: (String) -> Unit = {},
    onToggleShowTaskExperimental: (Boolean) -> Unit = {},
    onSaveApiKey: (String) -> Unit,
    onSaveSystemInstruction: (String) -> Unit,
    onAddAttachments: (List<ChatAttachment>) -> Unit,
    onAttachMediaUris: (List<Uri>) -> Unit = {},
    onRemoveAttachment: (Int) -> Unit,
    onApplyStarterPrompt: (prompt: String) -> Unit,
    onSelectSession: (String) -> Unit,
    onDeleteSession: (String) -> Unit,
    onImportHistoryRaw: (rawContent: String, preferredTitle: String?, rawMode: Boolean) -> List<ChatSession>,
    onImportFromWebStudio: (rawMode: Boolean) -> Unit,
    onRefreshWebSync: () -> Unit = {},
    onSwitchToWebStudio: (url: String?) -> Unit,
    onOpenUrl: (String) -> Unit,
    onCopyText: (String) -> Unit,
    onExportDocument: (ExportedDocument) -> Unit,
    onShowMessage: (String) -> Unit,
    taskModeEnabled: Boolean = false,
    taskAgentState: TaskAgentState = TaskAgentState(),
    taskPoolState: TaskPoolState = taskAgentState.poolState,
    taskEngineProfile: TaskEngineProfile = TaskEngineProfile.HYDROGEN_ARENA_HAIKU,
    keepTabsAliveScreenOff: Boolean = false,
    onToggleTaskMode: (Boolean) -> Unit = {},
    onSelectTaskEngineProfile: (TaskEngineProfile) -> Unit = {},
    onToggleKeepTabsAliveScreenOff: (Boolean) -> Unit = {},
    onOpenTaskBrowser: () -> Unit = {},
    onPauseTaskAgent: () -> Unit = {},
    onResumeTaskAgent: () -> Unit = {},
    onConfirmPendingTaskAction: () -> Unit = {},
    onCancelPendingTaskAction: () -> Unit = {},
    onToggleTaskCardMinimized: () -> Unit = {},
    onStopTaskAgent: () -> Unit = {},
    onDismissTaskCard: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)

    var showModelMenu by remember { mutableStateOf(false) }
    var showThinkingMenu by remember { mutableStateOf(false) }
    var showAttachMenu by remember { mutableStateOf(false) }
    var showTaskProfileMenu by remember { mutableStateOf(false) }
    var showApiKeyDialog by remember { mutableStateOf(false) }
    var showSystemDialog by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }
    var previewImagePayload by remember { mutableStateOf<PreviewImagePayload?>(null) }

    var pendingCameraFile by remember { mutableStateOf<File?>(null) }
    val audioRecorder = remember(context) { AudioRecorderController(context) }
    var isRecordingAudio by remember { mutableStateOf(false) }
    var recordingSeconds by remember { mutableIntStateOf(0) }

    DisposableEffect(audioRecorder) {
        onDispose {
            if (isRecordingAudio) {
                audioRecorder.cancelRecording()
            }
        }
    }

    LaunchedEffect(isRecordingAudio) {
        if (isRecordingAudio) {
            recordingSeconds = 0
            while (isRecordingAudio) {
                delay(1000L)
                recordingSeconds++
            }
        }
    }

    val selectedModel = remember(selectedModelId) { StudioCatalog.modelById(selectedModelId) }
    val effectiveThinkingLabel = remember(thinkingLevel, selectedModel, taskModeEnabled) {
        if (thinkingLevel == ThinkingLevel.XHIGH && !taskModeEnabled && !selectedModel.supportsXHighThinking) {
            ThinkingLevel.HIGH.label
        } else {
            thinkingLevel.label
        }
    }
    val hasApiKey = apiKey.isNotBlank()

    BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }

    LaunchedEffect(drawerState.isOpen) {
        if (drawerState.isOpen && hasOpenedWebStudio) {
            onRefreshWebSync()
        }
    }

    // Zero-permission multi-visual media picker (up to 10 photos/videos)
    val multiMediaPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(StudioCatalog.MAX_MEDIA_ATTACHMENTS)
    ) { uris ->
        if (uris.isNotEmpty()) {
            onAttachMediaUris(uris)
        }
    }

    val documentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onAttachMediaUris(listOf(uri))
        }
    }

    val takePictureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { saved ->
        val file = pendingCameraFile
        pendingCameraFile = null
        if (saved && file != null) {
            scope.launch {
                val att = MediaAttachmentHelper.readCapturedCameraFile(context, file)
                if (att != null) {
                    if (pendingAttachments.size >= StudioCatalog.MAX_MEDIA_ATTACHMENTS) {
                        onShowMessage(context.getString(R.string.msg_media_limit_reached))
                    } else {
                        onAddAttachments(listOf(att))
                    }
                } else {
                    onShowMessage(context.getString(R.string.msg_attachment_error))
                }
            }
        } else {
            file?.delete()
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            val (uri, file) = MediaAttachmentHelper.createCameraTempTarget(context)
            pendingCameraFile = file
            takePictureLauncher.launch(uri)
        } else {
            onShowMessage(context.getString(R.string.msg_camera_denied))
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (audioRecorder.startRecording()) {
                isRecordingAudio = true
            } else {
                onShowMessage(context.getString(R.string.msg_audio_record_error))
            }
        } else {
            onShowMessage(context.getString(R.string.msg_mic_denied))
        }
    }

    fun launchCameraCapture() {
        if (pendingAttachments.size >= StudioCatalog.MAX_MEDIA_ATTACHMENTS) {
            onShowMessage(context.getString(R.string.msg_media_limit_reached))
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            val (uri, file) = MediaAttachmentHelper.createCameraTempTarget(context)
            pendingCameraFile = file
            takePictureLauncher.launch(uri)
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    fun startAudioRecording() {
        if (pendingAttachments.size >= StudioCatalog.MAX_MEDIA_ATTACHMENTS) {
            onShowMessage(context.getString(R.string.msg_media_limit_reached))
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            if (audioRecorder.startRecording()) {
                isRecordingAudio = true
            } else {
                onShowMessage(context.getString(R.string.msg_audio_record_error))
            }
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val lastMessageLength = messages.lastOrNull()?.text?.length ?: 0
    val lastThoughtLength = messages.lastOrNull()?.thinkingText?.length ?: 0
    LaunchedEffect(messages.size, lastMessageLength, lastThoughtLength) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = true,
        drawerContent = {
            GeminiEdgeDrawerSheet(
                sessions = chatSessions,
                activeChatId = activeChatId,
                onCloseDrawer = { scope.launch { drawerState.close() } },
                onNewChat = onNewChat,
                onOpenImportHistory = { showImportDialog = true },
                onSelectSession = onSelectSession,
                onDeleteSession = onDeleteSession
            )
        }
    ) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
        ) {
            // Sleek Gemini App Top Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    IconButton(
                        onClick = { scope.launch { drawerState.open() } },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("gemini_menu_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Menu,
                            contentDescription = stringResource(R.string.cd_expand_bar)
                        )
                    }

                    Box {
                        Surface(
                            onClick = { showModelMenu = true },
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.testTag("gemini_model_selector")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                GeminiTwoStarsIcon(size = 18.dp)
                                Text(
                                    text = "Gemini",
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1
                                )
                                Text(
                                    text = selectedModel.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Icon(
                                    imageVector = Icons.Rounded.KeyboardArrowDown,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        DropdownMenu(
                            expanded = showModelMenu,
                            onDismissRequest = { showModelMenu = false }
                        ) {
                            StudioCatalog.geminiModels.forEach { model ->
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                Text(
                                                    text = "Gemini ${model.label}",
                                                    style = MaterialTheme.typography.titleSmall
                                                )
                                                Surface(
                                                    shape = RoundedCornerShape(6.dp),
                                                    color = MaterialTheme.colorScheme.primaryContainer
                                                ) {
                                                    Text(
                                                        text = model.badge,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                            Text(
                                                text = model.description,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    },
                                    trailingIcon = if (model.id == selectedModelId) {
                                        {
                                            Icon(
                                                imageVector = Icons.Rounded.CheckCircle,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    } else null,
                                    onClick = {
                                        onSelectModel(model.id)
                                        showModelMenu = false
                                    }
                                )
                            }
                        }
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (usePlaygroundBridge) {
                        val isLoginNeeded = playgroundStatus == PlaygroundStatus.LOGIN_REQUIRED
                        val isReady = playgroundStatus == PlaygroundStatus.READY
                        Surface(
                            onClick = {
                                if (isLoginNeeded) {
                                    onSwitchToWebStudio(StudioCatalog.sectionById("new_chat").url)
                                } else {
                                    showSystemDialog = true
                                }
                            },
                            shape = RoundedCornerShape(999.dp),
                            color = when {
                                isLoginNeeded -> MaterialTheme.colorScheme.errorContainer
                                isReady -> MaterialTheme.colorScheme.surfaceContainer
                                else -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                            },
                            modifier = Modifier.testTag("gemini_playground_pill")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(
                                            when {
                                                isLoginNeeded -> MaterialTheme.colorScheme.error
                                                isReady -> MaterialTheme.colorScheme.secondary
                                                else -> MaterialTheme.colorScheme.primary
                                            }
                                        )
                                )
                                Text(
                                    text = stringResource(
                                        when {
                                            isLoginNeeded -> R.string.playground_badge_login
                                            isReady -> R.string.playground_badge_ready
                                            else -> R.string.playground_badge_loading
                                        }
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isLoginNeeded) {
                                        MaterialTheme.colorScheme.onErrorContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                        }
                    } else {
                        Surface(
                            onClick = { showApiKeyDialog = true },
                            shape = RoundedCornerShape(999.dp),
                            color = if (hasApiKey) {
                                MaterialTheme.colorScheme.surfaceContainer
                            } else {
                                MaterialTheme.colorScheme.primaryContainer
                            },
                            modifier = Modifier.testTag("gemini_api_key_pill")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (hasApiKey) {
                                                MaterialTheme.colorScheme.secondary
                                            } else {
                                                MaterialTheme.colorScheme.error
                                            }
                                        )
                                )
                                Icon(
                                    imageVector = Icons.Rounded.Key,
                                    contentDescription = stringResource(R.string.action_configure_api_key),
                                    modifier = Modifier.size(15.dp),
                                    tint = if (hasApiKey) {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    } else {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    }
                                )
                                if (!hasApiKey) {
                                    Text(
                                        text = stringResource(R.string.badge_api_key_needed),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            }
                        }
                    }

                    IconButton(
                        onClick = onNewChat,
                        enabled = messages.isNotEmpty() || composerText.isNotEmpty() || pendingAttachments.isNotEmpty(),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("gemini_new_chat_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.EditNote,
                            contentDescription = stringResource(R.string.action_new_chat)
                        )
                    }
                }
            }

            // Main Body: Welcome Greeting or Chat History
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.TopCenter
            ) {
                if (messages.isEmpty()) {
                    GeminiWelcomeView(
                        hasApiKey = hasApiKey,
                        usePlaygroundBridge = usePlaygroundBridge,
                        playgroundStatus = playgroundStatus,
                        onOpenWebLogin = { onSwitchToWebStudio(StudioCatalog.sectionById("new_chat").url) },
                        onSaveInlineKey = onSaveApiKey,
                        onOpenGetKeyPage = { onSwitchToWebStudio(StudioCatalog.API_KEY_URL) },
                        onSelectStarter = onApplyStarterPrompt,
                        onOpenApiKeyDialog = { showApiKeyDialog = true },
                        modifier = Modifier
                            .fillMaxSize()
                            .widthIn(max = 780.dp)
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .widthIn(max = 780.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(27.dp)
                    ) {
                        items(messages, key = { it.id }) { msg ->
                            if (msg.role == ChatRole.USER) {
                                UserMessageBubble(
                                    message = msg,
                                    onCopy = onCopyText,
                                    onPreviewImage = { previewImagePayload = it }
                                )
                            } else {
                                val isLastModel = msg.id == messages.lastOrNull { it.role == ChatRole.MODEL }?.id
                                val isTaskActiveForMsg = msg.id == taskAgentState.targetMessageId &&
                                    (taskAgentState.isRunning || taskAgentState.needsUserAttention)
                                ModelMessageBlock(
                                    message = msg,
                                    isLastModelMessage = isLastModel,
                                    isStreaming = isStreaming || taskAgentState.isRunning,
                                    isLiveModel = selectedModel.isLive,
                                    isTaskActiveForMessage = isTaskActiveForMsg,
                                    taskSubgoal = taskAgentState.currentSubgoal,
                                    statusNotice = if (isLastModel) statusNotice else null,
                                    showWebLoginAction = usePlaygroundBridge && msg.isError && msg.text.contains("вход", ignoreCase = true),
                                    onOpenWebLogin = { onSwitchToWebStudio(StudioCatalog.sectionById("new_chat").url) },
                                    onCopy = onCopyText,
                                    onRegenerate = onRegenerateLast,
                                    onOpenSourceUrl = onOpenUrl,
                                    onPreviewImage = { previewImagePayload = it },
                                    onExportModule = { module ->
                                        val doc = module.buildDocument()
                                        if (doc != null) {
                                            onExportDocument(doc)
                                        } else {
                                            onShowMessage(context.getString(R.string.msg_download_error))
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Live Task Agent status card & 3-window Pool readiness banner
            val showTaskLiveCard = (showTaskModeExperimental || taskAgentState.isRunning || taskAgentState.needsUserAttention) &&
                taskAgentState.phase != TaskAgentPhase.IDLE &&
                (taskAgentState.isRunning ||
                    taskAgentState.needsUserAttention ||
                    taskAgentState.phase == TaskAgentPhase.ERROR ||
                    (taskModeEnabled && taskAgentState.phase == TaskAgentPhase.COMPLETED))
            if (showTaskLiveCard) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    TaskAgentLiveCard(
                        taskState = taskAgentState,
                        onOpenBrowser = onOpenTaskBrowser,
                        onPauseAndTakeOver = onPauseTaskAgent,
                        onResume = onResumeTaskAgent,
                        onConfirmPendingAction = onConfirmPendingTaskAction,
                        onCancelPendingAction = onCancelPendingTaskAction,
                        onToggleMinimized = onToggleTaskCardMinimized,
                        onStop = onStopTaskAgent,
                        onDismissCompleted = onDismissTaskCard,
                        modifier = Modifier.widthIn(max = 780.dp)
                    )
                }
            } else if (showTaskModeExperimental && taskModeEnabled && usePlaygroundBridge) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    TaskPoolStatusBanner(
                        poolState = taskPoolState,
                        commanderThinkingLabel = effectiveThinkingLabel,
                        engineProfile = taskEngineProfile,
                        onOpenWebLogin = { onSwitchToWebStudio(StudioCatalog.sectionById("new_chat").url) },
                        modifier = Modifier.widthIn(max = 780.dp)
                    )
                }
            }

            // Official Gemini-style segmented Chat / Task mode switcher
            if (showTaskModeExperimental) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(
                            width = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Surface(
                                onClick = { if (taskModeEnabled) onToggleTaskMode(false) },
                                shape = CircleShape,
                                color = if (!taskModeEnabled) {
                                    MaterialTheme.colorScheme.surfaceContainerHighest
                                } else {
                                    Color.Transparent
                                },
                                modifier = Modifier.testTag("gemini_mode_chat_tab")
                            ) {
                                Text(
                                    text = stringResource(R.string.task_chat_label),
                                    style = MaterialTheme.typography.labelLarge.copy(
                                        fontWeight = if (!taskModeEnabled) FontWeight.SemiBold else FontWeight.Normal
                                    ),
                                    color = if (!taskModeEnabled) {
                                        MaterialTheme.colorScheme.onSurface
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp)
                                )
                            }
                            Surface(
                                onClick = { if (!taskModeEnabled) onToggleTaskMode(true) },
                                shape = CircleShape,
                                color = if (taskModeEnabled) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.78f)
                                } else {
                                    Color.Transparent
                                },
                                modifier = Modifier.testTag("gemini_mode_task_tab")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    GeminiTwoStarsIcon(size = 14.dp)
                                    Text(
                                        text = stringResource(R.string.task_mode_label),
                                        style = MaterialTheme.typography.labelLarge.copy(
                                            fontWeight = if (taskModeEnabled) FontWeight.SemiBold else FontWeight.Normal
                                        ),
                                        color = if (taskModeEnabled) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                            }
                        }
                    }

                    if (taskModeEnabled) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Box {
                            Surface(
                                onClick = { showTaskProfileMenu = true },
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                border = BorderStroke(
                                    width = 1.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
                                ),
                                modifier = Modifier.testTag("gemini_task_profile_chip")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = taskEngineProfile.badge,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1
                                    )
                                    Icon(
                                        imageVector = Icons.Rounded.KeyboardArrowDown,
                                        contentDescription = stringResource(R.string.task_engine_profile_title),
                                        modifier = Modifier.size(14.dp),
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                            DropdownMenu(
                                expanded = showTaskProfileMenu,
                                onDismissRequest = { showTaskProfileMenu = false }
                            ) {
                                TaskEngineProfile.entries.forEach { profile ->
                                    val desc = when (profile) {
                                        TaskEngineProfile.HYDROGEN_ARENA_HAIKU -> stringResource(R.string.task_engine_arena_desc)
                                        TaskEngineProfile.HYDROGEN_LIVE_THINKING -> stringResource(R.string.task_engine_live_desc)
                                        TaskEngineProfile.HYDROGEN_HIGH_SOLO -> stringResource(R.string.task_engine_standard_desc)
                                    }
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(
                                                    text = profile.label,
                                                    style = MaterialTheme.typography.titleSmall
                                                )
                                                Text(
                                                    text = desc,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        },
                                        trailingIcon = if (profile == taskEngineProfile) {
                                            {
                                                Icon(
                                                    imageVector = Icons.Rounded.CheckCircle,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        } else null,
                                        onClick = {
                                            onSelectTaskEngineProfile(profile)
                                            showTaskProfileMenu = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Floating Gemini Bottom Composer Pill
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = RoundedCornerShape(26.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    ),
                    tonalElevation = 2.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 780.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        AnimatedVisibility(visible = !attachmentError.isNullOrBlank()) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.errorContainer,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("composer_attachment_error_banner")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Text(
                                        text = attachmentError.orEmpty(),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.weight(1f)
                                    )
                                    IconButton(
                                        onClick = onDismissAttachmentError,
                                        modifier = Modifier
                                            .size(28.dp)
                                            .testTag("dismiss_attachment_error_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = stringResource(R.string.action_close),
                                            tint = MaterialTheme.colorScheme.onErrorContainer,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            }
                        }

                        // Up to 10 pending media/file attachments with clickable image preview & live upload progress
                        AnimatedVisibility(visible = pendingAttachments.isNotEmpty()) {
                            val isAnyLoading = pendingAttachments.any {
                                it.uploadStatus == AttachmentUploadStatus.PREPARING ||
                                    it.uploadStatus == AttachmentUploadStatus.UPLOADING
                            }
                            val allReady = pendingAttachments.isNotEmpty() &&
                                pendingAttachments.all { it.uploadStatus == AttachmentUploadStatus.READY }
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier
                                        .padding(horizontal = 2.dp)
                                        .testTag("attachments_upload_banner")
                                ) {
                                    if (isAnyLoading) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(12.dp),
                                            strokeWidth = 1.8.dp
                                        )
                                    }
                                    val bannerSuffix = when {
                                        isAnyLoading -> " · ${stringResource(R.string.attachments_uploading_banner)}"
                                        allReady && usePlaygroundBridge -> " · ${stringResource(R.string.attachments_ready_banner)}"
                                        else -> ""
                                    }
                                    Text(
                                        text = "Вложения: ${pendingAttachments.size}/${StudioCatalog.MAX_MEDIA_ATTACHMENTS}$bannerSuffix",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isAnyLoading) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    pendingAttachments.forEachIndexed { index, att ->
                                        ComposerAttachmentChip(
                                            attachment = att,
                                            showUploadState = usePlaygroundBridge || att.uploadStatus != AttachmentUploadStatus.READY,
                                            onClickImage = {
                                                previewImagePayload = PreviewImagePayload(
                                                    title = att.fileName,
                                                    localPath = att.localPath,
                                                    base64Data = att.base64Data
                                                )
                                            },
                                            onRemove = { onRemoveAttachment(index) }
                                        )
                                    }
                                }
                            }
                        }

                        // Audio recording indicator bar
                        AnimatedVisibility(visible = isRecordingAudio) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("audio_recording_bar")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.error)
                                        )
                                        Text(
                                            text = "${stringResource(R.string.recording_audio_label)} · ${formatDuration(recordingSeconds)}",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onErrorContainer
                                        )
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        IconButton(
                                            onClick = {
                                                audioRecorder.cancelRecording()
                                                isRecordingAudio = false
                                            },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Close,
                                                contentDescription = stringResource(R.string.cd_cancel_recording),
                                                tint = MaterialTheme.colorScheme.onErrorContainer
                                            )
                                        }
                                        Surface(
                                            onClick = {
                                                scope.launch {
                                                    isRecordingAudio = false
                                                    val att = audioRecorder.stopAndCreateAttachment()
                                                    if (att != null) {
                                                        onAddAttachments(listOf(att))
                                                    } else {
                                                        onShowMessage(context.getString(R.string.msg_audio_record_error))
                                                    }
                                                }
                                            },
                                            shape = CircleShape,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier
                                                .size(32.dp)
                                                .testTag("audio_record_attach_button")
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Check,
                                                    contentDescription = stringResource(R.string.cd_stop_recording),
                                                    tint = MaterialTheme.colorScheme.onPrimary,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                        ) {
                            if (composerText.isEmpty()) {
                                Text(
                                    text = stringResource(
                                        if (showTaskModeExperimental && taskModeEnabled) R.string.task_input_placeholder
                                        else R.string.gemini_input_placeholder
                                    ),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            BasicTextField(
                                value = composerText,
                                onValueChange = onComposerChange,
                                textStyle = MaterialTheme.typography.bodyLarge.copy(
                                    color = MaterialTheme.colorScheme.onSurface
                                ),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                maxLines = 6,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("gemini_composer_input")
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Box {
                                    IconButton(
                                        onClick = { showAttachMenu = true },
                                        modifier = Modifier
                                            .size(38.dp)
                                            .testTag("gemini_attach_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Add,
                                            contentDescription = stringResource(R.string.action_attach)
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = showAttachMenu,
                                        onDismissRequest = { showAttachMenu = false }
                                    ) {
                                        DropdownMenuItem(
                                            leadingIcon = { Icon(Icons.Rounded.PermMedia, contentDescription = null) },
                                            text = { Text(stringResource(R.string.attach_media_multi)) },
                                            onClick = {
                                                showAttachMenu = false
                                                multiMediaPickerLauncher.launch(
                                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                                                )
                                            }
                                        )
                                        DropdownMenuItem(
                                            leadingIcon = { Icon(Icons.Rounded.CameraAlt, contentDescription = null) },
                                            text = { Text(stringResource(R.string.attach_take_photo)) },
                                            onClick = {
                                                showAttachMenu = false
                                                launchCameraCapture()
                                            }
                                        )
                                        DropdownMenuItem(
                                            leadingIcon = { Icon(Icons.Rounded.Mic, contentDescription = null) },
                                            text = { Text(stringResource(R.string.attach_record_audio)) },
                                            onClick = {
                                                showAttachMenu = false
                                                startAudioRecording()
                                            }
                                        )
                                        DropdownMenuItem(
                                            leadingIcon = { Icon(Icons.Rounded.AttachFile, contentDescription = null) },
                                            text = { Text(stringResource(R.string.attach_file)) },
                                            onClick = {
                                                showAttachMenu = false
                                                documentPickerLauncher.launch(arrayOf("text/*", "application/json", "audio/*", "*/*"))
                                            }
                                        )
                                    }
                                }

                                IconButton(
                                    onClick = { launchCameraCapture() },
                                    modifier = Modifier
                                        .size(36.dp)
                                        .testTag("gemini_camera_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CameraAlt,
                                        contentDescription = stringResource(R.string.attach_take_photo),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }

                                IconButton(
                                    onClick = {
                                        if (isRecordingAudio) {
                                            scope.launch {
                                                isRecordingAudio = false
                                                val att = audioRecorder.stopAndCreateAttachment()
                                                if (att != null) onAddAttachments(listOf(att))
                                            }
                                        } else {
                                            startAudioRecording()
                                        }
                                    },
                                    modifier = Modifier
                                        .size(36.dp)
                                        .testTag("gemini_mic_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Mic,
                                        contentDescription = stringResource(R.string.attach_record_audio),
                                        tint = if (isRecordingAudio) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }

                                Box {
                                    AssistChip(
                                        onClick = { showThinkingMenu = true },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Rounded.Psychology,
                                                contentDescription = null,
                                                modifier = Modifier.size(15.dp),
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        },
                                        label = { Text(effectiveThinkingLabel) },
                                        modifier = Modifier.testTag("gemini_thinking_level_chip")
                                    )
                                    DropdownMenu(
                                        expanded = showThinkingMenu,
                                        onDismissRequest = { showThinkingMenu = false }
                                    ) {
                                        ThinkingLevel.entries.forEach { level ->
                                            val isCurrent = level == thinkingLevel
                                            DropdownMenuItem(
                                                text = {
                                                    Column {
                                                        Row(
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                        ) {
                                                            Text(level.label, style = MaterialTheme.typography.titleSmall)
                                                            if (level == ThinkingLevel.XHIGH && !taskModeEnabled && !selectedModel.supportsXHighThinking) {
                                                                Text(
                                                                    text = stringResource(R.string.thinking_xhigh_note),
                                                                    style = MaterialTheme.typography.labelSmall,
                                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                                )
                                                            }
                                                        }
                                                        Text(
                                                            text = level.subtitle,
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                },
                                                trailingIcon = if (isCurrent) {
                                                    {
                                                        Icon(
                                                            imageVector = Icons.Rounded.CheckCircle,
                                                            contentDescription = null,
                                                            tint = MaterialTheme.colorScheme.primary,
                                                            modifier = Modifier.size(18.dp)
                                                        )
                                                    }
                                                } else null,
                                                onClick = {
                                                    onSelectThinkingLevel(level)
                                                    showThinkingMenu = false
                                                }
                                            )
                                        }
                                    }
                                }

                                val hasCustomSettings = customSystemInstruction.isNotBlank() ||
                                    videoProcessingMode == VideoProcessingMode.AGENTIC ||
                                    structuredOutputEnabled
                                IconButton(
                                    onClick = { showSystemDialog = true },
                                    modifier = Modifier
                                        .size(36.dp)
                                        .testTag("gemini_system_instruction_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Tune,
                                        contentDescription = stringResource(R.string.gemini_settings_dialog_title),
                                        tint = if (hasCustomSettings) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.width(6.dp))

                            val isBusy = isStreaming || taskAgentState.isRunning
                            val canSend = composerText.isNotBlank() || pendingAttachments.isNotEmpty()
                            Surface(
                                onClick = {
                                    if (isBusy) {
                                        onStopStreaming()
                                    } else if (canSend) {
                                        onSendMessage()
                                    }
                                },
                                shape = CircleShape,
                                color = when {
                                    isBusy -> MaterialTheme.colorScheme.errorContainer
                                    canSend -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.surfaceContainerHigh
                                },
                                modifier = Modifier
                                    .size(40.dp)
                                    .testTag("gemini_send_button")
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = if (isBusy) {
                                            Icons.Rounded.Stop
                                        } else {
                                            Icons.AutoMirrored.Rounded.Send
                                        },
                                        contentDescription = stringResource(
                                            if (isBusy) R.string.cd_stop else R.string.action_send
                                        ),
                                        tint = when {
                                            isBusy -> MaterialTheme.colorScheme.onErrorContainer
                                            canSend -> MaterialTheme.colorScheme.onPrimary
                                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showApiKeyDialog) {
        ApiKeySetupDialog(
            currentApiKey = apiKey,
            onSaveApiKey = onSaveApiKey,
            onOpenGetApiKeyPage = { onSwitchToWebStudio(StudioCatalog.API_KEY_URL) },
            onDismiss = { showApiKeyDialog = false }
        )
    }

    if (showSystemDialog) {
        GeminiSettingsDialog(
            currentInstruction = customSystemInstruction,
            videoProcessingMode = videoProcessingMode,
            googleSearchEnabled = googleSearchEnabled,
            urlContextEnabled = urlContextEnabled,
            codeExecutionEnabled = codeExecutionEnabled,
            showThinkingInChat = showThinkingInChat,
            usePlaygroundBridge = usePlaygroundBridge,
            structuredOutputEnabled = structuredOutputEnabled,
            structuredOutputSchemaJson = structuredOutputSchemaJson,
            showTaskModeExperimental = showTaskModeExperimental,
            taskEngineProfile = taskEngineProfile,
            keepTabsAliveScreenOff = keepTabsAliveScreenOff,
            onSaveInstruction = onSaveSystemInstruction,
            onSelectVideoProcessingMode = onSelectVideoProcessingMode,
            onToggleGoogleSearch = onToggleGoogleSearch,
            onToggleUrlContext = onToggleUrlContext,
            onToggleCodeExecution = onToggleCodeExecution,
            onToggleShowThinking = onToggleShowThinking,
            onTogglePlaygroundBridge = onTogglePlaygroundBridge,
            onToggleStructuredOutput = onToggleStructuredOutput,
            onSaveStructuredSchema = onSaveStructuredSchema,
            onToggleShowTaskExperimental = onToggleShowTaskExperimental,
            onSelectTaskEngineProfile = onSelectTaskEngineProfile,
            onToggleKeepTabsAliveScreenOff = onToggleKeepTabsAliveScreenOff,
            onOpenTaskBrowser = onOpenTaskBrowser,
            onDismiss = { showSystemDialog = false }
        )
    }

    if (showImportDialog) {
        ImportHistoryDialog(
            hasOpenedWebStudio = hasOpenedWebStudio || usePlaygroundBridge,
            onImportRaw = { raw, title, rawMode ->
                val imported = onImportHistoryRaw(raw, title, rawMode)
                when {
                    imported.size > 1 -> {
                        onShowMessage(
                            context.getString(R.string.msg_import_multiple_success, imported.size)
                        )
                        true
                    }
                    imported.size == 1 -> {
                        val first = imported.first()
                        onShowMessage(
                            context.getString(
                                R.string.msg_import_success,
                                first.title,
                                first.messages.size
                            )
                        )
                        true
                    }
                    else -> false
                }
            },
            onImportFromWebStudio = onImportFromWebStudio,
            onDismiss = { showImportDialog = false }
        )
    }

    previewImagePayload?.let { payload ->
        MediaImagePreviewDialog(
            payload = payload,
            onDismiss = { previewImagePayload = null }
        )
    }
}

@Composable
private fun ComposerAttachmentChip(
    attachment: ChatAttachment,
    showUploadState: Boolean,
    onClickImage: () -> Unit,
    onRemove: () -> Unit
) {
    val thumb = rememberAttachmentThumbnail(
        localPath = attachment.localPath,
        base64Data = attachment.base64Data,
        isVideo = attachment.isVideo
    )
    val isUploading = attachment.uploadStatus == AttachmentUploadStatus.PREPARING ||
        attachment.uploadStatus == AttachmentUploadStatus.UPLOADING
    val isError = attachment.uploadStatus == AttachmentUploadStatus.ERROR

    val statusLabel = when (attachment.uploadStatus) {
        AttachmentUploadStatus.PREPARING -> stringResource(R.string.attachment_status_preparing)
        AttachmentUploadStatus.UPLOADING -> stringResource(R.string.attachment_status_uploading)
        AttachmentUploadStatus.READY -> if (showUploadState) stringResource(R.string.attachment_status_ready) else ""
        AttachmentUploadStatus.ERROR -> attachment.uploadError?.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.attachment_status_error)
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isError) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        modifier = Modifier.testTag("attachment_chip_${attachment.id}")
    ) {
        Row(
            modifier = Modifier.padding(start = 6.dp, top = 5.dp, bottom = 5.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainer)
                    .then(
                        if (attachment.isImage && thumb != null && !isUploading) {
                            Modifier.clickable(onClick = onClickImage)
                        } else Modifier
                    ),
                contentAlignment = Alignment.Center
            ) {
                when {
                    attachment.isImage && thumb != null -> {
                        Image(
                            bitmap = thumb,
                            contentDescription = attachment.fileName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    attachment.isVideo -> {
                        if (thumb != null) {
                            Image(
                                bitmap = thumb,
                                contentDescription = attachment.fileName,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                        if (!isUploading) {
                            Icon(
                                imageVector = Icons.Rounded.PlayCircle,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    attachment.isAudio -> {
                        Icon(
                            imageVector = Icons.Rounded.GraphicEq,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    else -> {
                        Icon(
                            imageVector = Icons.Rounded.AttachFile,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                if (isUploading) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.45f)),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = Color.White
                        )
                    }
                } else if (isError) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.error.copy(alpha = 0.72f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = statusLabel,
                            tint = MaterialTheme.colorScheme.onError,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.widthIn(max = 110.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Text(
                    text = attachment.fileName,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (statusLabel.isNotBlank()) {
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            isError -> MaterialTheme.colorScheme.error
                            isUploading -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.secondary
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("attachment_chip_status_${attachment.id}")
                    )
                }
            }

            IconButton(
                onClick = onRemove,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .size(28.dp)
                    .testTag("attachment_remove_${attachment.id}")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.action_close),
                    modifier = Modifier.size(15.dp)
                )
            }
        }
    }
}

@Composable
private fun GeminiWelcomeView(
    hasApiKey: Boolean,
    usePlaygroundBridge: Boolean,
    playgroundStatus: PlaygroundStatus,
    onOpenWebLogin: () -> Unit,
    onSaveInlineKey: (String) -> Unit,
    onOpenGetKeyPage: () -> Unit,
    onSelectStarter: (prompt: String) -> Unit,
    onOpenApiKeyDialog: () -> Unit,
    modifier: Modifier = Modifier
) {
    var inlineKey by remember { mutableStateOf("") }
    val greetingGradient = Brush.linearGradient(
        colors = listOf(
            Color(0xFF4285F4),
            Color(0xFF38BDF8),
            Color(0xFFA78BFA)
        )
    )

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        Spacer(modifier = Modifier.height(6.dp))

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            GeminiTwoStarsIcon(size = 44.dp)
            Text(
                text = stringResource(R.string.gemini_greeting_title),
                style = MaterialTheme.typography.headlineMedium.merge(
                    TextStyle(brush = greetingGradient, fontSize = 30.sp)
                )
            )
            Text(
                text = stringResource(R.string.gemini_greeting_subtitle),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (usePlaygroundBridge && playgroundStatus == PlaygroundStatus.LOGIN_REQUIRED) {
            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("gemini_playground_login_card")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.action_open_web_login),
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = stringResource(R.string.playground_login_needed_msg),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Button(onClick = onOpenWebLogin) {
                        Text(stringResource(R.string.playground_badge_login))
                    }
                }
            }
        } else if (!usePlaygroundBridge && !hasApiKey) {
            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("gemini_inline_apikey_card")
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Key,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = stringResource(R.string.api_key_card_title),
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    Text(
                        text = stringResource(R.string.api_key_where_steps),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = inlineKey,
                        onValueChange = { inlineKey = it },
                        label = { Text(stringResource(R.string.api_key_input_label)) },
                        placeholder = { Text("AIzaSy...") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("inline_api_key_input")
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onOpenGetKeyPage,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = stringResource(R.string.action_get_key_short),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Button(
                            onClick = {
                                if (inlineKey.isNotBlank()) {
                                    onSaveInlineKey(inlineKey.trim())
                                } else {
                                    onOpenApiKeyDialog()
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("inline_api_key_save_button")
                        ) {
                            Text(stringResource(R.string.action_save))
                        }
                    }
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = stringResource(R.string.gemini_suggestions_header),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            StudioCatalog.starterPrompts.chunked(2).forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    rowItems.forEach { starter ->
                        Surface(
                            onClick = { onSelectStarter(starter.prompt) },
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("starter_card_${starter.id}")
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = starter.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = starter.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun UserMessageBubble(
    message: ChatMessage,
    onCopy: (String) -> Unit,
    onPreviewImage: (PreviewImagePayload) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.widthIn(max = 320.dp)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 15.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val visualMetas = message.attachments.filter { it.isImage || it.isVideo }
                val nonVisualMetas = message.attachments.filterNot { it.isImage || it.isVideo }

                if (visualMetas.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        visualMetas.forEach { att ->
                            val thumb = rememberAttachmentThumbnail(
                                localPath = att.localPath,
                                isVideo = att.isVideo
                            )
                            Box(
                                modifier = Modifier
                                    .size(78.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainer)
                                    .then(
                                        if (att.isImage) {
                                            Modifier.clickable {
                                                onPreviewImage(
                                                    PreviewImagePayload(
                                                        title = att.fileName,
                                                        localPath = att.localPath
                                                    )
                                                )
                                            }
                                        } else Modifier
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                if (thumb != null) {
                                    Image(
                                        bitmap = thumb,
                                        contentDescription = att.fileName,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                                if (att.isVideo) {
                                    Icon(
                                        imageVector = Icons.Rounded.PlayCircle,
                                        contentDescription = att.fileName,
                                        tint = Color.White,
                                        modifier = Modifier.size(26.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                if (nonVisualMetas.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        nonVisualMetas.forEach { att ->
                            AttachmentMetaPill(att)
                        }
                    }
                } else if (message.attachments.isEmpty() && !message.attachmentName.isNullOrBlank()) {
                    AttachmentMetaPill(
                        ChatAttachmentMeta(
                            fileName = message.attachmentName,
                            mimeType = "application/octet-stream"
                        )
                    )
                }

                if (message.text.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            text = message.text,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }

        if (message.text.isNotBlank()) {
            IconButton(
                onClick = { onCopy(message.text) },
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .size(34.dp)
                    .testTag("copy_user_message_${message.id}")
            ) {
                Icon(
                    imageVector = Icons.Rounded.ContentCopy,
                    contentDescription = stringResource(R.string.action_copy_prompt),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun AttachmentMetaPill(meta: ChatAttachmentMeta) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = if (meta.isAudio) Icons.Rounded.AudioFile else Icons.Rounded.AttachFile,
                contentDescription = null,
                modifier = Modifier.size(13.dp),
                tint = MaterialTheme.colorScheme.onPrimaryContainer
            )
            Text(
                text = meta.fileName,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ModelMessageBlock(
    message: ChatMessage,
    isLastModelMessage: Boolean,
    isStreaming: Boolean,
    isLiveModel: Boolean,
    isTaskActiveForMessage: Boolean = false,
    taskSubgoal: String = "",
    statusNotice: String?,
    showWebLoginAction: Boolean = false,
    onOpenWebLogin: () -> Unit = {},
    onCopy: (String) -> Unit,
    onRegenerate: () -> Unit,
    onOpenSourceUrl: (String) -> Unit,
    onPreviewImage: (PreviewImagePayload) -> Unit = {},
    onExportModule: (DetectedExportModule) -> Unit
) {
    val exportModules = remember(message.text, message.isStreaming) {
        if (!message.isStreaming) detectExportableModules(message.text) else emptyList()
    }
    val imageAttachments = remember(message.attachments) {
        message.attachments.filter { it.isImage }
    }
    val unreferencedImages = remember(imageAttachments, message.text, message.thinkingText) {
        if (imageAttachments.isEmpty()) emptyList()
        else {
            val combined = "${message.thinkingText}\n${message.text}"
            val referencedIndices = Regex("studio-image://(\\d+)")
                .findAll(combined)
                .mapNotNull { it.groupValues[1].toIntOrNull() }
                .toSet()
            imageAttachments.filterIndexed { index, _ -> index !in referencedIndices }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(modifier = Modifier.padding(top = 3.dp)) {
            GeminiTwoStarsIcon(size = 24.dp)
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (!statusNotice.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.testTag("model_status_notice")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (message.isStreaming) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp
                            )
                        }
                        Text(
                            text = statusNotice,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }

            if (message.thinkingText.isNotBlank()) {
                ThinkingDisclosureCard(
                    thinkingText = message.thinkingText,
                    isStreaming = message.isStreaming && message.text.isBlank(),
                    onCopy = onCopy,
                    attachments = message.attachments,
                    onPreviewImage = onPreviewImage
                )
            }

            if (message.isStreaming && message.text.isBlank() && message.thinkingText.isBlank() &&
                imageAttachments.isEmpty() && statusNotice.isNullOrBlank()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(
                        text = when {
                            isTaskActiveForMessage && taskSubgoal.isNotBlank() ->
                                taskSubgoal
                            isTaskActiveForMessage ->
                                stringResource(R.string.task_phase_planning)
                            isLiveModel ->
                                stringResource(R.string.gemini_live_thinking)
                            else ->
                                stringResource(R.string.gemini_thinking)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else if (message.text.isNotBlank()) {
                GeminiFormattedResponse(
                    text = message.text,
                    isError = message.isError,
                    onCopyCode = onCopy,
                    attachments = message.attachments,
                    onPreviewImage = onPreviewImage
                )
                if (showWebLoginAction) {
                    FilledTonalButton(
                        onClick = onOpenWebLogin,
                        modifier = Modifier.testTag("message_open_web_login_button")
                    ) {
                        Text(stringResource(R.string.action_open_web_login))
                    }
                }
            }

            if (unreferencedImages.isNotEmpty()) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    unreferencedImages.forEachIndexed { idx, imgMeta ->
                        val bmp = rememberHighResImageBitmap(localPath = imgMeta.localPath)
                        Surface(
                            onClick = {
                                onPreviewImage(
                                    PreviewImagePayload(
                                        title = imgMeta.fileName,
                                        localPath = imgMeta.localPath
                                    )
                                )
                            },
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.testTag("model_gallery_image_$idx")
                        ) {
                            if (bmp != null) {
                                Image(
                                    bitmap = bmp,
                                    contentDescription = imgMeta.fileName,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .widthIn(min = 120.dp, max = 280.dp)
                                        .heightIn(min = 90.dp, max = 240.dp)
                                )
                            } else {
                                Text(
                                    text = imgMeta.fileName,
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(12.dp)
                                )
                            }
                        }
                    }
                }
            }

            if (message.searchQueries.isNotEmpty() || message.groundingSources.isNotEmpty()) {
                GroundingSourcesRow(
                    queries = message.searchQueries,
                    sources = message.groundingSources,
                    onOpenUrl = onOpenSourceUrl
                )
            }

            if (exportModules.isNotEmpty()) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    exportModules.forEach { mod ->
                        FilledTonalButton(onClick = { onExportModule(mod) }) {
                            Icon(
                                imageVector = Icons.Rounded.Download,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(mod.label)
                        }
                    }
                }
            }

            if (!message.isStreaming && (message.text.isNotBlank() || imageAttachments.isNotEmpty())) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val copyableText = stripInlineImagePlaceholders(message.text)
                    if (copyableText.isNotEmpty()) {
                        IconButton(
                            onClick = { onCopy(copyableText) },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = stringResource(R.string.action_copy_prompt),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                    if (isLastModelMessage && !isStreaming) {
                        IconButton(
                            onClick = onRegenerate,
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = stringResource(R.string.action_regenerate),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatDuration(totalSeconds: Int): String {
    val mins = totalSeconds / 60
    val secs = totalSeconds % 60
    return "%02d:%02d".format(mins, secs)
}
