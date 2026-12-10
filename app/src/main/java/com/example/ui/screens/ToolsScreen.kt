package com.example.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.VerticalAlignTop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.BuildConfig
import com.example.R
import com.example.data.StudioPreferences
import com.example.model.AppThemeMode
import com.example.model.StudioCatalog
import com.example.model.TaskEngineProfile
import com.example.model.ThinkingLevel
import com.example.model.VideoProcessingMode
import com.example.ui.components.ApiKeySetupDialog
import kotlin.math.roundToInt

@Composable
fun ToolsScreen(
    preferences: StudioPreferences,
    onSaveApiKey: (String) -> Unit,
    onSelectModelId: (String) -> Unit,
    onSelectThinkingLevel: (ThinkingLevel) -> Unit,
    onSelectVideoProcessingMode: (VideoProcessingMode) -> Unit,
    onToggleGoogleSearch: (Boolean) -> Unit,
    onToggleUrlContext: (Boolean) -> Unit,
    onToggleCodeExecution: (Boolean) -> Unit,
    onToggleShowThinking: (Boolean) -> Unit,
    onOpenGetApiKeyPage: () -> Unit,
    onDesktopModeChange: (Boolean) -> Unit,
    onKeepScreenOnChange: (Boolean) -> Unit,
    onSelectTaskEngineProfile: (TaskEngineProfile) -> Unit = {},
    onToggleKeepTabsAliveScreenOff: (Boolean) -> Unit = {},
    onTextZoomChange: (Int) -> Unit,
    onThemeModeChange: (AppThemeMode) -> Unit,
    onStartSectionChange: (String) -> Unit,
    onAgentModulesEnabledChange: (Boolean) -> Unit,
    onCopyModulesInstruction: () -> Unit,
    onOpenFindInPage: () -> Unit,
    onEnterZenMode: () -> Unit,
    onScrollToTop: () -> Unit,
    onOpenDownloads: () -> Unit,
    onShareCurrentUrl: () -> Unit,
    onCopyCurrentUrl: () -> Unit,
    onOpenInExternalBrowser: () -> Unit,
    onClearCache: () -> Unit,
    onClearCookies: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showResetDialog by remember { mutableStateOf(false) }
    var showApiKeyDialog by remember { mutableStateOf(false) }
    var hasMicPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
        )
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        onToggleKeepTabsAliveScreenOff(true)
    }

    fun handleKeepTabsAliveToggle(enable: Boolean) {
        if (!enable) {
            onToggleKeepTabsAliveScreenOff(false)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        onToggleKeepTabsAliveScreenOff(true)
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasMicPermission = granted
        if (!granted) {
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null)
                    )
                )
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasMicPermission = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 820.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Column {
                    Text(
                        text = stringResource(R.string.tools_header),
                        style = MaterialTheme.typography.headlineSmall
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.tools_subheader),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            item {
                SectionGroupCard(title = stringResource(R.string.group_gemini_api)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showApiKeyDialog = true }
                            .padding(horizontal = 16.dp, vertical = 14.dp)
                            .testTag("tools_api_key_row"),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Key,
                            contentDescription = null,
                            tint = if (preferences.geminiApiKey.isNotBlank()) {
                                MaterialTheme.colorScheme.secondary
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.setting_api_key_title),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = if (preferences.geminiApiKey.isNotBlank()) {
                                    "Настроен (${preferences.geminiApiKey.take(6)}••••${preferences.geminiApiKey.takeLast(4)})"
                                } else {
                                    stringResource(R.string.setting_api_key_missing)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    ActionRow(
                        icon = Icons.AutoMirrored.Rounded.OpenInNew,
                        title = stringResource(R.string.action_get_api_key),
                        onClick = onOpenGetApiKeyPage,
                        testTag = "tools_get_api_key_page_action"
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.setting_gemini_model_title),
                            style = MaterialTheme.typography.titleSmall
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(StudioCatalog.geminiModels, key = { it.id }) { model ->
                                FilterChip(
                                    selected = preferences.selectedModelId == model.id,
                                    onClick = { onSelectModelId(model.id) },
                                    label = { Text(model.label) }
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(4.dp))

                        Text(
                            text = stringResource(R.string.setting_thinking_level_title),
                            style = MaterialTheme.typography.titleSmall
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(ThinkingLevel.entries, key = { it.apiValue }) { level ->
                                FilterChip(
                                    selected = preferences.thinkingLevel == level,
                                    onClick = { onSelectThinkingLevel(level) },
                                    label = { Text(level.label) }
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(4.dp))

                        Text(
                            text = stringResource(R.string.gemini_video_mode_label),
                            style = MaterialTheme.typography.titleSmall
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(VideoProcessingMode.entries, key = { it.id }) { mode ->
                                FilterChip(
                                    selected = preferences.videoProcessingMode == mode,
                                    onClick = { onSelectVideoProcessingMode(mode) },
                                    label = { Text(mode.label) }
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(4.dp))

                        Text(
                            text = stringResource(R.string.gemini_tools_title),
                            style = MaterialTheme.typography.titleSmall
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            item {
                                FilterChip(
                                    selected = preferences.googleSearchEnabled,
                                    onClick = { onToggleGoogleSearch(!preferences.googleSearchEnabled) },
                                    label = { Text("Google Search") }
                                )
                            }
                            item {
                                FilterChip(
                                    selected = preferences.urlContextEnabled,
                                    onClick = { onToggleUrlContext(!preferences.urlContextEnabled) },
                                    label = { Text("URL Context") }
                                )
                            }
                            item {
                                FilterChip(
                                    selected = preferences.codeExecutionEnabled,
                                    onClick = { onToggleCodeExecution(!preferences.codeExecutionEnabled) },
                                    label = { Text("Code Execution") }
                                )
                            }
                            item {
                                FilterChip(
                                    selected = preferences.showThinkingInChat,
                                    onClick = { onToggleShowThinking(!preferences.showThinkingInChat) },
                                    label = { Text("Размышления") }
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(4.dp))

                        Text(
                            text = stringResource(R.string.task_engine_profile_title),
                            style = MaterialTheme.typography.titleSmall
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(TaskEngineProfile.entries, key = { it.id }) { profile ->
                                FilterChip(
                                    selected = preferences.taskEngineProfile == profile,
                                    onClick = { onSelectTaskEngineProfile(profile) },
                                    label = { Text(profile.label) },
                                    modifier = Modifier.testTag("tools_task_profile_${profile.id}")
                                )
                            }
                        }
                    }
                }
            }

            item {
                SectionGroupCard(title = stringResource(R.string.group_workspace)) {
                    SwitchSettingRow(
                        icon = Icons.Rounded.Computer,
                        title = stringResource(R.string.setting_desktop_title),
                        subtitle = stringResource(R.string.setting_desktop_desc),
                        checked = preferences.desktopMode,
                        onCheckedChange = onDesktopModeChange,
                        testTag = "tools_desktop_switch"
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    SwitchSettingRow(
                        icon = Icons.Rounded.LightMode,
                        title = stringResource(R.string.setting_keep_screen_title),
                        subtitle = stringResource(R.string.setting_keep_screen_desc),
                        checked = preferences.keepScreenOn,
                        onCheckedChange = onKeepScreenOnChange,
                        testTag = "tools_keep_screen_switch"
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    SwitchSettingRow(
                        icon = Icons.Rounded.AutoAwesome,
                        title = stringResource(R.string.setting_keep_tabs_alive_title),
                        subtitle = stringResource(R.string.setting_keep_tabs_alive_desc),
                        checked = preferences.keepTabsAliveScreenOff,
                        onCheckedChange = ::handleKeepTabsAliveToggle,
                        testTag = "tools_keep_tabs_alive_switch"
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    SwitchSettingRow(
                        icon = Icons.Rounded.AutoAwesome,
                        title = stringResource(R.string.setting_agent_modules_title),
                        subtitle = stringResource(R.string.setting_agent_modules_desc),
                        checked = preferences.agentModulesEnabled,
                        onCheckedChange = onAgentModulesEnabledChange,
                        testTag = "tools_agent_modules_switch"
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    ActionRow(
                        icon = Icons.Rounded.ContentCopy,
                        title = stringResource(R.string.action_copy_modules_prompt),
                        onClick = onCopyModulesInstruction,
                        testTag = "tools_copy_modules_instruction_action"
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.setting_zoom_title),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = "${preferences.textZoomPercent}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Slider(
                            value = preferences.textZoomPercent.toFloat(),
                            onValueChange = { value ->
                                val stepped = ((value / 5f).roundToInt() * 5).coerceIn(75, 150)
                                onTextZoomChange(stepped)
                            },
                            valueRange = 75f..150f,
                            steps = 14,
                            modifier = Modifier.testTag("tools_zoom_slider")
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.setting_start_page_title),
                            style = MaterialTheme.typography.titleSmall
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(StudioCatalog.aiStudioSections.take(5), key = { it.id }) { section ->
                                FilterChip(
                                    selected = preferences.startSectionId == section.id,
                                    onClick = { onStartSectionChange(section.id) },
                                    label = { Text(section.title) }
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (hasMicPermission) {
                                    runCatching {
                                        context.startActivity(
                                            Intent(
                                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                Uri.fromParts("package", context.packageName, null)
                                            )
                                        )
                                    }
                                } else {
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp)
                            .testTag("tools_mic_permission_row"),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (hasMicPermission) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                            contentDescription = null,
                            tint = if (hasMicPermission) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.setting_mic_title),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = stringResource(
                                    if (hasMicPermission) R.string.setting_mic_granted else R.string.setting_mic_needed
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            item {
                SectionGroupCard(title = stringResource(R.string.group_page_actions)) {
                    ActionRow(
                        icon = Icons.Rounded.Fullscreen,
                        title = stringResource(R.string.cd_zen_mode),
                        onClick = onEnterZenMode,
                        testTag = "tools_zen_action"
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ActionRow(
                        icon = Icons.Rounded.Search,
                        title = stringResource(R.string.action_find_in_page),
                        onClick = onOpenFindInPage,
                        testTag = "tools_find_action"
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ActionRow(
                        icon = Icons.Rounded.VerticalAlignTop,
                        title = stringResource(R.string.action_scroll_top),
                        onClick = onScrollToTop,
                        testTag = "tools_scroll_top_action"
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ActionRow(
                        icon = Icons.Rounded.Download,
                        title = stringResource(R.string.action_open_downloads),
                        onClick = onOpenDownloads,
                        testTag = "tools_open_downloads_action"
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ActionRow(
                        icon = Icons.Rounded.Share,
                        title = stringResource(R.string.action_share_url),
                        onClick = onShareCurrentUrl,
                        testTag = "tools_share_action"
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ActionRow(
                        icon = Icons.Rounded.ContentCopy,
                        title = stringResource(R.string.action_copy_url),
                        onClick = onCopyCurrentUrl,
                        testTag = "tools_copy_url_action"
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ActionRow(
                        icon = Icons.AutoMirrored.Rounded.OpenInNew,
                        title = stringResource(R.string.action_open_external),
                        onClick = onOpenInExternalBrowser,
                        testTag = "tools_external_browser_action"
                    )
                }
            }

            item {
                SectionGroupCard(title = stringResource(R.string.group_appearance)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val options = listOf(
                            AppThemeMode.SYSTEM to R.string.theme_system,
                            AppThemeMode.DARK to R.string.theme_dark,
                            AppThemeMode.LIGHT to R.string.theme_light
                        )
                        options.forEach { (mode, labelRes) ->
                            FilterChip(
                                selected = preferences.themeMode == mode,
                                onClick = { onThemeModeChange(mode) },
                                label = { Text(stringResource(labelRes)) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("theme_chip_${mode.id}")
                            )
                        }
                    }
                }
            }

            item {
                SectionGroupCard(title = stringResource(R.string.group_session)) {
                    ActionRow(
                        icon = Icons.Rounded.CleaningServices,
                        title = stringResource(R.string.action_clear_cache),
                        onClick = onClearCache,
                        testTag = "tools_clear_cache_action"
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ActionRow(
                        icon = Icons.Rounded.DeleteForever,
                        title = stringResource(R.string.action_clear_cookies),
                        isDestructive = true,
                        onClick = { showResetDialog = true },
                        testTag = "tools_clear_cookies_action"
                    )
                }
            }

            item {
                Text(
                    text = stringResource(
                        R.string.label_app_version,
                        BuildConfig.VERSION_NAME,
                        BuildConfig.VERSION_CODE
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 4.dp)
                )
            }
        }
    }

    if (showApiKeyDialog) {
        ApiKeySetupDialog(
            currentApiKey = preferences.geminiApiKey,
            onSaveApiKey = onSaveApiKey,
            onOpenGetApiKeyPage = onOpenGetApiKeyPage,
            onDismiss = { showApiKeyDialog = false }
        )
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text(stringResource(R.string.dialog_reset_title)) },
            text = { Text(stringResource(R.string.dialog_reset_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetDialog = false
                        onClearCookies()
                    }
                ) {
                    Text(
                        text = stringResource(R.string.action_confirm_reset),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun SectionGroupCard(
    title: String,
    content: @Composable () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
        Card(
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer
            )
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                content()
            }
        }
    }
}

@Composable
private fun SwitchSettingRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
private fun ActionRow(
    icon: ImageVector,
    title: String,
    isDestructive: Boolean = false,
    onClick: () -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 16.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (isDestructive) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(14.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = if (isDestructive) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurface
            }
        )
    }
}
