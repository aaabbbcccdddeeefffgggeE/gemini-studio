package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.minimumInteractiveComponentSize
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.data.ArenaApiClient
import com.example.data.ArenaKeyCheckResult
import com.example.model.ChatAttachment
import com.example.model.ChatMessage
import com.example.model.ChatRole
import com.example.model.StudioCatalog
import com.example.ui.components.GeminiFormattedResponse
import com.example.ui.components.MediaAttachmentHelper
import com.example.ui.components.MediaImagePreviewDialog
import com.example.ui.components.PreviewImagePayload
import com.example.ui.components.ThinkingDisclosureCard
import com.example.ui.components.rememberAttachmentThumbnail
import com.example.ui.theme.StudioShapes
import com.example.ui.theme.StudioTypography
import kotlinx.coroutines.launch
import java.io.File

// Arena website aesthetic: crisp light gray canvas + clean white cards + vibrant Arena orange
private val ArenaCanvasGray = Color(0xFFF4F4F5)
private val ArenaSurfaceWhite = Color(0xFFFFFFFF)
private val ArenaContainerMuted = Color(0xFFEEEEF0)
private val ArenaBorderGray = Color(0xFFE4E4E7)
private val ArenaInkDark = Color(0xFF18181B)
private val ArenaInkSecondary = Color(0xFF52525B)
private val ArenaOrange = Color(0xFFEA580C)
private val ArenaOrangeBright = Color(0xFFF97316)
private val ArenaOrangeSoft = Color(0xFFFFF7ED)
private val ArenaOrangeInk = Color(0xFF9A3412)

private val ArenaLightColorScheme = lightColorScheme(
    primary = ArenaOrange,
    onPrimary = Color.White,
    primaryContainer = ArenaOrangeSoft,
    onPrimaryContainer = ArenaOrangeInk,
    secondary = ArenaOrangeBright,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFEDD5),
    onSecondaryContainer = ArenaOrangeInk,
    background = ArenaCanvasGray,
    onBackground = ArenaInkDark,
    surface = ArenaSurfaceWhite,
    onSurface = ArenaInkDark,
    surfaceVariant = ArenaContainerMuted,
    onSurfaceVariant = ArenaInkSecondary,
    surfaceContainerLowest = ArenaSurfaceWhite,
    surfaceContainerLow = Color(0xFFFAFAFA),
    surfaceContainer = ArenaSurfaceWhite,
    surfaceContainerHigh = Color(0xFFE9E9EC),
    outline = Color(0xFFD4D4D8),
    outlineVariant = ArenaBorderGray,
    error = Color(0xFFDC2626)
)

@Composable
fun ArenaChatScreen(
    arenaApiKey: String,
    arenaModelId: String,
    messages: List<ChatMessage>,
    composerText: String,
    pendingAttachments: List<ChatAttachment>,
    isStreaming: Boolean,
    statusNotice: String?,
    onComposerChange: (String) -> Unit,
    onSendMessage: () -> Unit,
    onStopStreaming: () -> Unit,
    onNewChat: () -> Unit,
    onRegenerateLast: () -> Unit,
    onSaveArenaApiKey: (String) -> Unit,
    onSaveArenaModelId: (String) -> Unit,
    onAddAttachments: (List<ChatAttachment>) -> Unit,
    onRemoveAttachment: (Int) -> Unit,
    onOpenPlatformPage: () -> Unit,
    onCopyText: (String) -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    MaterialTheme(
        colorScheme = ArenaLightColorScheme,
        typography = StudioTypography,
        shapes = StudioShapes
    ) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val listState = rememberLazyListState()

        var showAttachMenu by remember { mutableStateOf(false) }
        var showKeyDialog by remember { mutableStateOf(false) }
        var previewPayload by remember { mutableStateOf<PreviewImagePayload?>(null) }
        var pendingCameraFile by remember { mutableStateOf<File?>(null) }

        val hasApiKey = arenaApiKey.isNotBlank()

        val multiImagePicker = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.PickMultipleVisualMedia(StudioCatalog.MAX_MEDIA_ATTACHMENTS)
        ) { uris ->
            if (uris.isNotEmpty()) {
                scope.launch {
                    val items = uris.mapNotNull { uri ->
                        MediaAttachmentHelper.readAttachmentFromUri(context, uri, forceImage = true)
                    }
                    if (items.isNotEmpty()) onAddAttachments(items)
                }
            }
        }

        val docPicker = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) {
                scope.launch {
                    val att = MediaAttachmentHelper.readAttachmentFromUri(context, uri)
                    if (att != null) onAddAttachments(listOf(att))
                    else onShowMessage(context.getString(R.string.msg_attachment_error))
                }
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
                    if (att != null) onAddAttachments(listOf(att))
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

        fun launchCameraCapture() {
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

        val lastLen = messages.lastOrNull()?.text?.length ?: 0
        LaunchedEffect(messages.size, lastLen) {
            if (messages.isNotEmpty()) {
                listState.animateScrollToItem(messages.lastIndex)
            }
        }

        Column(
            modifier = modifier
                .fillMaxSize()
                .background(ArenaCanvasGray)
                .testTag("arena_chat_screen")
        ) {
            // Light Arena Header Bar
            Surface(
                color = ArenaSurfaceWhite,
                shadowElevation = 0.dp,
                border = BorderStroke(0.5.dp, ArenaBorderGray)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = ArenaOrange,
                            modifier = Modifier.size(32.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.Forum,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        Column {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "Arena",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    color = ArenaInkDark
                                )
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = ArenaOrangeSoft,
                                    border = BorderStroke(1.dp, Color(0xFFFED7AA))
                                ) {
                                    Text(
                                        text = StudioCatalog.ARENA_CLAUDE_MODEL_LABEL,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = ArenaOrange,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }
                            Text(
                                text = arenaModelId,
                                style = MaterialTheme.typography.labelSmall,
                                color = ArenaInkSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Surface(
                            onClick = { showKeyDialog = true },
                            shape = RoundedCornerShape(999.dp),
                            color = if (hasApiKey) ArenaCanvasGray else ArenaOrangeSoft,
                            border = BorderStroke(
                                1.dp,
                                if (hasApiKey) ArenaBorderGray else Color(0xFFFDBA74)
                            ),
                            modifier = Modifier.testTag("arena_api_key_pill")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(if (hasApiKey) Color(0xFF16A34A) else ArenaOrange)
                                )
                                Icon(
                                    imageVector = Icons.Rounded.Key,
                                    contentDescription = stringResource(R.string.arena_api_key_title),
                                    tint = if (hasApiKey) ArenaInkSecondary else ArenaOrange,
                                    modifier = Modifier.size(15.dp)
                                )
                                if (!hasApiKey) {
                                    Text(
                                        text = stringResource(R.string.badge_api_key_needed),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = ArenaOrangeInk
                                    )
                                }
                            }
                        }

                        IconButton(
                            onClick = onNewChat,
                            enabled = messages.isNotEmpty() || composerText.isNotEmpty(),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("arena_new_chat_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.EditNote,
                                contentDescription = stringResource(R.string.action_new_chat),
                                tint = ArenaInkDark
                            )
                        }
                    }
                }
            }

            // Messages or Welcome View
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.TopCenter
            ) {
                if (messages.isEmpty()) {
                    ArenaWelcomeView(
                        hasApiKey = hasApiKey,
                        onSaveInlineKey = onSaveArenaApiKey,
                        onOpenPlatformPage = onOpenPlatformPage,
                        onSelectPrompt = { prompt ->
                            onComposerChange(prompt)
                            if (hasApiKey) onSendMessage()
                        },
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
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        items(messages, key = { it.id }) { msg ->
                            if (msg.role == ChatRole.USER) {
                                ArenaUserBubble(
                                    message = msg,
                                    onPreviewImage = { previewPayload = it }
                                )
                            } else {
                                ArenaModelBlock(
                                    message = msg,
                                    isLastModelMessage = msg.id == messages.lastOrNull { it.role == ChatRole.MODEL }?.id,
                                    isStreaming = isStreaming,
                                    statusNotice = if (msg.id == messages.lastOrNull()?.id) statusNotice else null,
                                    onCopy = onCopyText,
                                    onRegenerate = onRegenerateLast
                                )
                            }
                        }
                    }
                }
            }

            // Bottom White Composer
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = ArenaSurfaceWhite,
                    border = BorderStroke(1.dp, ArenaBorderGray),
                    shadowElevation = 2.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 780.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AnimatedVisibility(visible = pendingAttachments.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                pendingAttachments.forEachIndexed { index, att ->
                                    val thumb = rememberAttachmentThumbnail(
                                        localPath = att.localPath,
                                        base64Data = att.base64Data,
                                        isVideo = false
                                    )
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = ArenaCanvasGray,
                                        border = BorderStroke(1.dp, ArenaBorderGray)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            if (att.isImage && thumb != null) {
                                                Image(
                                                    bitmap = thumb,
                                                    contentDescription = att.fileName,
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier
                                                        .size(40.dp)
                                                        .clip(RoundedCornerShape(8.dp))
                                                        .clickable {
                                                            previewPayload = PreviewImagePayload(
                                                                title = att.fileName,
                                                                localPath = att.localPath,
                                                                base64Data = att.base64Data
                                                            )
                                                        }
                                                )
                                            } else {
                                                Icon(
                                                    imageVector = Icons.Rounded.AttachFile,
                                                    contentDescription = null,
                                                    tint = ArenaOrange,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            }
                                            Text(
                                                text = att.fileName,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = ArenaInkDark,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.width(88.dp)
                                            )
                                            IconButton(
                                                onClick = { onRemoveAttachment(index) },
                                                modifier = Modifier.size(20.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Close,
                                                    contentDescription = stringResource(R.string.action_close),
                                                    tint = ArenaInkSecondary,
                                                    modifier = Modifier.size(14.dp)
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
                                    text = stringResource(R.string.arena_input_placeholder),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = ArenaInkSecondary
                                )
                            }
                            BasicTextField(
                                value = composerText,
                                onValueChange = onComposerChange,
                                textStyle = MaterialTheme.typography.bodyLarge.copy(color = ArenaInkDark),
                                cursorBrush = SolidColor(ArenaOrange),
                                maxLines = 6,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("arena_composer_input")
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
                                            .testTag("arena_attach_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Add,
                                            contentDescription = stringResource(R.string.action_attach),
                                            tint = ArenaInkDark
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = showAttachMenu,
                                        onDismissRequest = { showAttachMenu = false }
                                    ) {
                                        DropdownMenuItem(
                                            leadingIcon = { Icon(Icons.Rounded.Image, null, tint = ArenaOrange) },
                                            text = { Text(stringResource(R.string.attach_image)) },
                                            onClick = {
                                                showAttachMenu = false
                                                multiImagePicker.launch(
                                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                                )
                                            }
                                        )
                                        DropdownMenuItem(
                                            leadingIcon = { Icon(Icons.Rounded.CameraAlt, null, tint = ArenaOrange) },
                                            text = { Text(stringResource(R.string.attach_take_photo)) },
                                            onClick = {
                                                showAttachMenu = false
                                                launchCameraCapture()
                                            }
                                        )
                                        DropdownMenuItem(
                                            leadingIcon = { Icon(Icons.Rounded.AttachFile, null, tint = ArenaInkSecondary) },
                                            text = { Text(stringResource(R.string.attach_file)) },
                                            onClick = {
                                                showAttachMenu = false
                                                docPicker.launch(arrayOf("text/*", "application/json", "*/*"))
                                            }
                                        )
                                    }
                                }

                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = ArenaOrangeSoft,
                                    border = BorderStroke(0.5.dp, Color(0xFFFED7AA))
                                ) {
                                    Text(
                                        text = "Claude 5.5 High · Reasoning",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = ArenaOrangeInk,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                    )
                                }
                            }

                            val canSend = composerText.isNotBlank() || pendingAttachments.isNotEmpty()
                            Surface(
                                onClick = {
                                    if (isStreaming) onStopStreaming()
                                    else if (canSend) onSendMessage()
                                },
                                shape = CircleShape,
                                color = when {
                                    isStreaming -> Color(0xFFFEE2E2)
                                    canSend -> ArenaOrange
                                    else -> ArenaContainerMuted
                                },
                                modifier = Modifier
                                    .size(40.dp)
                                    .testTag("arena_send_button")
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = if (isStreaming) Icons.Rounded.Stop else Icons.AutoMirrored.Rounded.Send,
                                        contentDescription = stringResource(if (isStreaming) R.string.cd_stop else R.string.action_send),
                                        tint = when {
                                            isStreaming -> Color(0xFFDC2626)
                                            canSend -> Color.White
                                            else -> ArenaInkSecondary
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

        if (showKeyDialog) {
            ArenaApiKeyDialog(
                currentApiKey = arenaApiKey,
                currentModelId = arenaModelId,
                onSaveApiKey = onSaveArenaApiKey,
                onSaveModelId = onSaveArenaModelId,
                onOpenPlatformPage = onOpenPlatformPage,
                onDismiss = { showKeyDialog = false }
            )
        }

        previewPayload?.let { payload ->
            MediaImagePreviewDialog(
                payload = payload,
                onDismiss = { previewPayload = null }
            )
        }
    }
}

@Composable
private fun ArenaWelcomeView(
    hasApiKey: Boolean,
    onSaveInlineKey: (String) -> Unit,
    onOpenPlatformPage: () -> Unit,
    onSelectPrompt: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var inlineKey by remember { mutableStateOf("") }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = ArenaOrangeSoft,
            border = BorderStroke(1.dp, Color(0xFFFDBA74))
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(ArenaOrange)
                )
                Text(
                    text = "Arena · Claude 5.5 High",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = ArenaOrangeInk
                )
            }
        }

        Text(
            text = "Общайтесь с Claude 5.5 High через Arena API",
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
            color = ArenaInkDark
        )

        if (!hasApiKey) {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = ArenaSurfaceWhite),
                border = BorderStroke(1.dp, ArenaBorderGray),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = stringResource(R.string.arena_api_key_title),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = ArenaInkDark
                    )
                    Text(
                        text = stringResource(R.string.arena_api_key_where_steps),
                        style = MaterialTheme.typography.bodySmall,
                        color = ArenaInkSecondary
                    )
                    OutlinedTextField(
                        value = inlineKey,
                        onValueChange = { inlineKey = it },
                        label = { Text("Arena API Key") },
                        placeholder = { Text("sk-arena-...") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("arena_inline_apikey_input")
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onOpenPlatformPage,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, modifier = Modifier.size(15.dp))
                            Spacer(modifier = Modifier.width(5.dp))
                            Text("platform.arena.ai", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Button(
                            onClick = { if (inlineKey.isNotBlank()) onSaveInlineKey(inlineKey.trim()) },
                            colors = ButtonDefaults.buttonColors(containerColor = ArenaOrange),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(stringResource(R.string.action_save))
                        }
                    }
                }
            }
        }

        val arenaStarters = listOf(
            "Архитектурный разбор" to "Спроектируй чистую архитектуру Android-приложения с офлайн-синхронизацией и минимизацией расхода батареи.",
            "Сложный код-ревью" to "Найди потенциальные состояния гонки и утечки памяти в корутинах Kotlin с SharedFlow/StateFlow."
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            arenaStarters.forEach { (title, prompt) ->
                Surface(
                    onClick = { onSelectPrompt(prompt) },
                    shape = RoundedCornerShape(16.dp),
                    color = ArenaSurfaceWhite,
                    border = BorderStroke(1.dp, ArenaBorderGray),
                    modifier = Modifier.weight(1f)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = ArenaOrange
                        )
                        Text(
                            text = prompt,
                            style = MaterialTheme.typography.bodySmall,
                            color = ArenaInkSecondary,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ArenaUserBubble(
    message: ChatMessage,
    onPreviewImage: (PreviewImagePayload) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End
    ) {
        Surface(
            shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 4.dp),
            color = Color(0xFFE4E4E7),
            modifier = Modifier.widthIn(max = 320.dp)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val imageMetas = message.attachments.filter { it.isImage }
                if (imageMetas.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        imageMetas.forEach { att ->
                            val thumb = rememberAttachmentThumbnail(localPath = att.localPath, isVideo = false)
                            if (thumb != null) {
                                Image(
                                    bitmap = thumb,
                                    contentDescription = att.fileName,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(80.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable {
                                            onPreviewImage(
                                                PreviewImagePayload(title = att.fileName, localPath = att.localPath)
                                            )
                                        }
                                )
                            }
                        }
                    }
                }
                Text(
                    text = message.text,
                    style = MaterialTheme.typography.bodyLarge,
                    color = ArenaInkDark
                )
            }
        }
    }
}

@Composable
private fun ArenaModelBlock(
    message: ChatMessage,
    isLastModelMessage: Boolean,
    isStreaming: Boolean,
    statusNotice: String?,
    onCopy: (String) -> Unit,
    onRegenerate: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = ArenaSurfaceWhite,
        border = BorderStroke(1.dp, ArenaBorderGray),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = ArenaOrangeSoft,
                    modifier = Modifier.size(26.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = "C",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = ArenaOrange
                        )
                    }
                }
                Text(
                    text = StudioCatalog.ARENA_CLAUDE_MODEL_LABEL,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = ArenaInkDark
                )
            }

            if (!statusNotice.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = ArenaOrangeSoft,
                    border = BorderStroke(1.dp, Color(0xFFFDBA74))
                ) {
                    Text(
                        text = statusNotice,
                        style = MaterialTheme.typography.bodySmall,
                        color = ArenaOrangeInk,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
            }

            if (message.thinkingText.isNotBlank()) {
                ThinkingDisclosureCard(
                    thinkingText = message.thinkingText,
                    isStreaming = message.isStreaming && message.text.isBlank(),
                    onCopy = onCopy
                )
            }

            if (message.isStreaming && message.text.isBlank() && message.thinkingText.isBlank() && statusNotice.isNullOrBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = ArenaOrange
                    )
                    Text(
                        text = stringResource(R.string.arena_thinking),
                        style = MaterialTheme.typography.bodyMedium,
                        color = ArenaInkSecondary
                    )
                }
            } else if (message.text.isNotBlank()) {
                GeminiFormattedResponse(
                    text = message.text,
                    isError = message.isError,
                    onCopyCode = onCopy
                )
            }

            if (!message.isStreaming && message.text.isNotBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    IconButton(onClick = { onCopy(message.text) }, modifier = Modifier.size(32.dp)) {
                        Icon(
                            imageVector = Icons.Rounded.ContentCopy,
                            contentDescription = stringResource(R.string.action_copy_prompt),
                            tint = ArenaInkSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    if (isLastModelMessage && !isStreaming) {
                        IconButton(onClick = onRegenerate, modifier = Modifier.size(32.dp)) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = stringResource(R.string.action_regenerate),
                                tint = ArenaInkSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArenaApiKeyDialog(
    currentApiKey: String,
    currentModelId: String,
    onSaveApiKey: (String) -> Unit,
    onSaveModelId: (String) -> Unit,
    onOpenPlatformPage: () -> Unit,
    onDismiss: () -> Unit
) {
    var draftKey by remember(currentApiKey) { mutableStateOf(currentApiKey) }
    var draftModel by remember(currentModelId) { mutableStateOf(currentModelId) }
    var showKey by remember { mutableStateOf(false) }
    var isVerifying by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Key, contentDescription = null, tint = ArenaOrange) },
        title = { Text(stringResource(R.string.arena_api_key_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.arena_api_key_where_steps),
                    style = MaterialTheme.typography.bodySmall,
                    color = ArenaInkSecondary
                )
                OutlinedButton(
                    onClick = {
                        onDismiss()
                        onOpenPlatformPage()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("platform.arena.ai")
                }
                OutlinedTextField(
                    value = draftKey,
                    onValueChange = {
                        draftKey = it
                        status = null
                    },
                    label = { Text("Arena API Key") },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showKey = !showKey }) {
                            Icon(if (showKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = draftModel,
                    onValueChange = { draftModel = it },
                    label = { Text(stringResource(R.string.arena_model_override_label)) },
                    placeholder = { Text(StudioCatalog.ARENA_CLAUDE_MODEL_ID) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                status?.let { (ok, msg) ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = if (ok) Color(0xFF16A34A) else Color(0xFFDC2626),
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (ok) Color(0xFF16A34A) else Color(0xFFDC2626)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    enabled = !isVerifying && draftKey.isNotBlank(),
                    onClick = {
                        isVerifying = true
                        status = null
                        scope.launch {
                            when (val res = ArenaApiClient.verifyApiKeyAndResolveModel(draftKey)) {
                                is ArenaKeyCheckResult.Valid -> {
                                    isVerifying = false
                                    onSaveApiKey(draftKey.trim())
                                    onSaveModelId(res.resolvedModelId)
                                    onDismiss()
                                }
                                is ArenaKeyCheckResult.Invalid -> {
                                    isVerifying = false
                                    status = false to res.reason
                                }
                            }
                        }
                    }
                ) {
                    if (isVerifying) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    else Text(stringResource(R.string.action_verify_and_save))
                }
                Button(
                    onClick = {
                        onSaveApiKey(draftKey.trim())
                        if (draftModel.isNotBlank()) onSaveModelId(draftModel.trim())
                        onDismiss()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ArenaOrange)
                ) {
                    Text(stringResource(R.string.action_save))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}
