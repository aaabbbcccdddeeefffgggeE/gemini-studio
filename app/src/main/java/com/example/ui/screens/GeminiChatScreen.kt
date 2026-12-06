package com.example.ui.screens

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.PlayArrow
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
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.export.ExportedDocument
import com.example.model.ChatAttachment
import com.example.model.ChatMessage
import com.example.model.ChatRole
import com.example.model.ChatSession
import com.example.model.StudioCatalog
import com.example.model.StudioTab
import com.example.model.ThinkingLevel
import com.example.ui.components.ApiKeySetupDialog
import com.example.ui.components.BuildPreviewDialog
import com.example.ui.components.GeminiEdgeDrawerSheet
import com.example.ui.components.GeminiFormattedResponse
import com.example.ui.components.GeminiTwoStarsIcon
import com.example.ui.components.ImportHistoryDialog
import com.example.ui.components.SystemInstructionDialog
import com.example.ui.components.detectExportableModules
import com.example.ui.components.extractHtmlBuildArtifact
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun GeminiChatScreen(
    apiKey: String,
    selectedModelId: String,
    thinkingLevel: ThinkingLevel,
    customSystemInstruction: String,
    messages: List<ChatMessage>,
    chatSessions: List<ChatSession>,
    activeChatId: String,
    hasOpenedWebStudio: Boolean,
    composerText: String,
    pendingAttachment: ChatAttachment?,
    isStreaming: Boolean,
    isBuildMode: Boolean,
    isTopBarExpanded: Boolean,
    onComposerChange: (String) -> Unit,
    onSendMessage: () -> Unit,
    onStopStreaming: () -> Unit,
    onNewChat: () -> Unit,
    onRegenerateLast: () -> Unit,
    onSelectModel: (String) -> Unit,
    onSelectThinkingLevel: (ThinkingLevel) -> Unit,
    onSaveApiKey: (String) -> Unit,
    onSaveSystemInstruction: (String) -> Unit,
    onToggleBuildMode: (Boolean) -> Unit,
    onSelectAttachment: (ChatAttachment?) -> Unit,
    onApplyStarterPrompt: (prompt: String, enableBuild: Boolean) -> Unit,
    onSelectSession: (String) -> Unit,
    onDeleteSession: (String) -> Unit,
    onImportHistoryRaw: (rawContent: String, preferredTitle: String?) -> ChatSession?,
    onImportFromWebStudio: () -> Unit,
    onNavigateTab: (StudioTab) -> Unit,
    onSwitchToWebStudio: (url: String?) -> Unit,
    onOpenArenaWeb: () -> Unit,
    onCopyText: (String) -> Unit,
    onExportDocument: (ExportedDocument) -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)

    var showModelMenu by remember { mutableStateOf(false) }
    var showThinkingMenu by remember { mutableStateOf(false) }
    var showAttachMenu by remember { mutableStateOf(false) }
    var showApiKeyDialog by remember { mutableStateOf(false) }
    var showSystemDialog by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }
    var previewHtml by remember { mutableStateOf<String?>(null) }

    val selectedModel = remember(selectedModelId) { StudioCatalog.modelById(selectedModelId) }
    val effectiveThinkingLabel = remember(thinkingLevel, selectedModel) {
        if (thinkingLevel == ThinkingLevel.XHIGH && !selectedModel.supportsXHighThinking) {
            ThinkingLevel.HIGH.label
        } else {
            thinkingLevel.label
        }
    }
    val hasApiKey = apiKey.isNotBlank()

    BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }

    // Zero-permission Photo Picker per Google Play policy
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val attachment = readAttachmentFromUri(context, uri, forceImage = true)
                if (attachment != null) {
                    onSelectAttachment(attachment)
                } else {
                    onShowMessage(context.getString(R.string.msg_attachment_error))
                }
            }
        }
    }

    val documentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val attachment = readAttachmentFromUri(context, uri, forceImage = false)
                if (attachment != null) {
                    onSelectAttachment(attachment)
                } else {
                    onShowMessage(context.getString(R.string.msg_attachment_error))
                }
            }
        }
    }

    val lastMessageLength = messages.lastOrNull()?.text?.length ?: 0
    LaunchedEffect(messages.size, lastMessageLength) {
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
                isBuildMode = isBuildMode,
                thinkingLevel = thinkingLevel,
                supportsXHighThinking = selectedModel.supportsXHighThinking,
                hasApiKey = hasApiKey,
                hasCustomSystemInstruction = customSystemInstruction.isNotBlank(),
                onCloseDrawer = { scope.launch { drawerState.close() } },
                onNewChat = onNewChat,
                onSelectChatMode = { build -> onToggleBuildMode(build) },
                onSelectThinkingLevel = onSelectThinkingLevel,
                onOpenImportHistory = { showImportDialog = true },
                onSelectSession = onSelectSession,
                onDeleteSession = onDeleteSession,
                onOpenApiKeyDialog = { showApiKeyDialog = true },
                onOpenSystemDialog = { showSystemDialog = true },
                onOpenBuildAppsWeb = { onSwitchToWebStudio(StudioCatalog.BUILD_APPS_URL) },
                onOpenArenaWeb = onOpenArenaWeb,
                onNavigateTab = onNavigateTab
            )
        }
    ) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .then(if (!isTopBarExpanded) Modifier.statusBarsPadding() else Modifier)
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
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = selectedModel.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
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

                IconButton(
                    onClick = onNewChat,
                    enabled = messages.isNotEmpty() || composerText.isNotEmpty(),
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
                    onSaveInlineKey = onSaveApiKey,
                    onOpenGetKeyPage = { onSwitchToWebStudio(StudioCatalog.API_KEY_URL) },
                    onOpenImportHistory = { showImportDialog = true },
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
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    items(messages, key = { it.id }) { msg ->
                        if (msg.role == ChatRole.USER) {
                            UserMessageBubble(message = msg)
                        } else {
                            ModelMessageBlock(
                                message = msg,
                                isLastModelMessage = msg.id == messages.lastOrNull { it.role == ChatRole.MODEL }?.id,
                                isStreaming = isStreaming,
                                isLiveModel = selectedModel.isLive,
                                onCopy = onCopyText,
                                onRegenerate = onRegenerateLast,
                                onRunBuildPreview = { html -> previewHtml = html },
                                onExportHtml = { html ->
                                    onExportDocument(
                                        ExportedDocument(
                                            fileName = "gemini_build_${System.currentTimeMillis() / 1000}.html",
                                            mimeType = "text/html",
                                            bytes = html.toByteArray(Charsets.UTF_8)
                                        )
                                    )
                                },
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
                    color = if (isBuildMode) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    }
                ),
                tonalElevation = 2.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 780.dp)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AnimatedVisibility(visible = pendingAttachment != null) {
                        pendingAttachment?.let { att ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = if (att.isImage) Icons.Rounded.Image else Icons.Rounded.AttachFile,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = att.fileName,
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    IconButton(
                                        onClick = { onSelectAttachment(null) },
                                        modifier = Modifier.size(20.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = stringResource(R.string.action_close),
                                            modifier = Modifier.size(14.dp)
                                        )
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
                                    if (isBuildMode) R.string.gemini_build_placeholder else R.string.gemini_input_placeholder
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
                                        leadingIcon = { Icon(Icons.Rounded.Image, contentDescription = null) },
                                        text = { Text(stringResource(R.string.attach_image)) },
                                        onClick = {
                                            showAttachMenu = false
                                            photoPickerLauncher.launch(
                                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                            )
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = { Icon(Icons.Rounded.AttachFile, contentDescription = null) },
                                        text = { Text(stringResource(R.string.attach_file)) },
                                        onClick = {
                                            showAttachMenu = false
                                            documentPickerLauncher.launch(arrayOf("text/*", "application/json", "*/*"))
                                        }
                                    )
                                }
                            }

                            FilterChip(
                                selected = isBuildMode,
                                onClick = { onToggleBuildMode(!isBuildMode) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Rounded.Code,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                label = { Text("Build") },
                                modifier = Modifier.testTag("gemini_build_mode_chip")
                            )

                            Box {
                                AssistChip(
                                    onClick = { showThinkingMenu = true },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Rounded.Psychology,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    },
                                    label = { Text(effectiveThinkingLabel) },
                                    trailingIcon = {
                                        Icon(
                                            imageVector = Icons.Rounded.KeyboardArrowDown,
                                            contentDescription = null,
                                            modifier = Modifier.size(15.dp)
                                        )
                                    },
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
                                                        Text(
                                                            text = level.label,
                                                            style = MaterialTheme.typography.titleSmall
                                                        )
                                                        if (level == ThinkingLevel.XHIGH && !selectedModel.supportsXHighThinking) {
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

                            IconButton(
                                onClick = { showSystemDialog = true },
                                modifier = Modifier
                                    .size(38.dp)
                                    .testTag("gemini_system_instruction_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Tune,
                                    contentDescription = stringResource(R.string.system_instruction_title),
                                    tint = if (customSystemInstruction.isNotBlank()) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                        }

                        val canSend = composerText.isNotBlank() || pendingAttachment != null
                        Surface(
                            onClick = {
                                if (isStreaming) {
                                    onStopStreaming()
                                } else if (canSend) {
                                    onSendMessage()
                                }
                            },
                            shape = CircleShape,
                            color = when {
                                isStreaming -> MaterialTheme.colorScheme.errorContainer
                                canSend -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                            modifier = Modifier
                                .size(40.dp)
                                .testTag("gemini_send_button")
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (isStreaming) {
                                        Icons.Rounded.Stop
                                    } else {
                                        Icons.AutoMirrored.Rounded.Send
                                    },
                                    contentDescription = stringResource(
                                        if (isStreaming) R.string.cd_stop else R.string.action_send
                                    ),
                                    tint = when {
                                        isStreaming -> MaterialTheme.colorScheme.onErrorContainer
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
        SystemInstructionDialog(
            currentInstruction = customSystemInstruction,
            onSave = onSaveSystemInstruction,
            onDismiss = { showSystemDialog = false }
        )
    }

    if (showImportDialog) {
        ImportHistoryDialog(
            hasOpenedWebStudio = hasOpenedWebStudio,
            onImportRaw = { raw, title ->
                val imported = onImportHistoryRaw(raw, title)
                if (imported != null) {
                    onShowMessage(
                        context.getString(
                            R.string.msg_import_success,
                            imported.title,
                            imported.messages.size
                        )
                    )
                    true
                } else {
                    false
                }
            },
            onImportFromWebStudio = onImportFromWebStudio,
            onDismiss = { showImportDialog = false }
        )
    }

    previewHtml?.let { html ->
        BuildPreviewDialog(
            htmlCode = html,
            onExportHtml = { code ->
                onExportDocument(
                    ExportedDocument(
                        fileName = "gemini_build_${System.currentTimeMillis() / 1000}.html",
                        mimeType = "text/html",
                        bytes = code.toByteArray(Charsets.UTF_8)
                    )
                )
            },
            onDismiss = { previewHtml = null }
        )
    }
}

@Composable
private fun GeminiWelcomeView(
    hasApiKey: Boolean,
    onSaveInlineKey: (String) -> Unit,
    onOpenGetKeyPage: () -> Unit,
    onOpenImportHistory: () -> Unit,
    onSelectStarter: (prompt: String, enableBuild: Boolean) -> Unit,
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

        if (!hasApiKey) {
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
                            onClick = { onSelectStarter(starter.prompt, starter.isBuild) },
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
                                    color = if (starter.isBuild) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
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

        // Build Variants quick switcher card
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Code,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.build_variants_title),
                        style = MaterialTheme.typography.titleSmall
                    )
                }
                Text(
                    text = stringResource(R.string.build_variants_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = {
                            onSelectStarter(
                                StudioCatalog.starterPrompts.first().prompt,
                                true
                            )
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = stringResource(R.string.build_variant_local),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = onOpenImportHistory,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("welcome_import_history_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FileUpload,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.drawer_import_history),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UserMessageBubble(message: ChatMessage) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End
    ) {
        Surface(
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.widthIn(max = 320.dp)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (!message.attachmentName.isNullOrBlank()) {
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
                                imageVector = Icons.Rounded.AttachFile,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = message.attachmentName,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                Text(
                    text = message.text,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun ModelMessageBlock(
    message: ChatMessage,
    isLastModelMessage: Boolean,
    isStreaming: Boolean,
    isLiveModel: Boolean,
    onCopy: (String) -> Unit,
    onRegenerate: () -> Unit,
    onRunBuildPreview: (String) -> Unit,
    onExportHtml: (String) -> Unit,
    onExportModule: (com.example.ui.components.DetectedExportModule) -> Unit
) {
    val htmlArtifact = remember(message.text, message.isStreaming) {
        if (!message.isStreaming) extractHtmlBuildArtifact(message.text) else null
    }
    val exportModules = remember(message.text, message.isStreaming) {
        if (!message.isStreaming) detectExportableModules(message.text) else emptyList()
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(modifier = Modifier.padding(top = 2.dp)) {
            GeminiTwoStarsIcon(size = 24.dp)
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (message.isStreaming && message.text.isBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(
                        text = stringResource(
                            if (isLiveModel) R.string.gemini_live_thinking else R.string.gemini_thinking
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                GeminiFormattedResponse(
                    text = message.text,
                    isError = message.isError,
                    onCopyCode = onCopy
                )
            }

            if (htmlArtifact != null) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { onRunBuildPreview(htmlArtifact) },
                        modifier = Modifier.testTag("run_build_preview_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.action_run_build_preview))
                    }
                    FilledTonalButton(
                        onClick = { onExportHtml(htmlArtifact) }
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.action_export_html))
                    }
                }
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

            if (!message.isStreaming && message.text.isNotBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    IconButton(
                        onClick = { onCopy(message.text) },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentCopy,
                            contentDescription = stringResource(R.string.action_copy_prompt),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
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

private suspend fun readAttachmentFromUri(
    context: Context,
    uri: Uri,
    forceImage: Boolean
): ChatAttachment? = withContext(Dispatchers.IO) {
    runCatching {
        val resolver = context.contentResolver
        val rawMime = resolver.getType(uri) ?: if (forceImage) "image/jpeg" else "text/plain"
        val isImg = forceImage || rawMime.startsWith("image/")
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: if (isImg) "image.jpg" else "attachment.txt"

        val maxBytes = 4_000_000
        val bytes = resolver.openInputStream(uri)?.use { stream ->
            val raw = stream.readBytes()
            if (raw.size > maxBytes) raw.copyOf(maxBytes) else raw
        } ?: return@runCatching null

        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        ChatAttachment(
            fileName = name,
            mimeType = rawMime,
            base64Data = b64,
            isImage = isImg
        )
    }.getOrNull()
}
