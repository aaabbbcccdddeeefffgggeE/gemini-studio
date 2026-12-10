package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.example.R
import com.example.data.ApiKeyCheckResult
import com.example.data.GeminiApiClient
import com.example.model.StudioCatalog
import com.example.model.TaskEngineProfile
import com.example.model.VideoProcessingMode
import kotlinx.coroutines.launch

@Composable
fun ApiKeySetupDialog(
    currentApiKey: String,
    onSaveApiKey: (String) -> Unit,
    onOpenGetApiKeyPage: () -> Unit,
    onDismiss: () -> Unit
) {
    var draftKey by remember(currentApiKey) { mutableStateOf(currentApiKey) }
    var showKey by remember { mutableStateOf(false) }
    var isVerifying by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.Key,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Text(stringResource(R.string.api_key_dialog_title))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.api_key_where_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = stringResource(R.string.api_key_where_steps),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                OutlinedButton(
                    onClick = {
                        onDismiss()
                        onOpenGetApiKeyPage()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("dialog_open_apikey_page_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.size(6.dp))
                    Text(stringResource(R.string.action_get_api_key))
                }

                OutlinedTextField(
                    value = draftKey,
                    onValueChange = {
                        draftKey = it
                        statusMessage = null
                    },
                    label = { Text(stringResource(R.string.api_key_input_label)) },
                    placeholder = { Text("AIzaSy...") },
                    singleLine = true,
                    visualTransformation = if (showKey) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = { showKey = !showKey }) {
                            Icon(
                                imageVector = if (showKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = null
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("api_key_dialog_input")
                )

                statusMessage?.let { (isSuccess, msg) ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = if (isSuccess) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = if (isSuccess) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isSuccess) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error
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
                        statusMessage = null
                        scope.launch {
                            when (val res = GeminiApiClient.verifyApiKey(draftKey)) {
                                is ApiKeyCheckResult.Valid -> {
                                    isVerifying = false
                                    onSaveApiKey(draftKey.trim())
                                    onDismiss()
                                }
                                is ApiKeyCheckResult.Invalid -> {
                                    isVerifying = false
                                    statusMessage = false to res.reason
                                }
                            }
                        }
                    },
                    modifier = Modifier.testTag("api_key_verify_save_button")
                ) {
                    if (isVerifying) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text(stringResource(R.string.action_verify_and_save))
                    }
                }
                Button(
                    onClick = {
                        onSaveApiKey(draftKey.trim())
                        onDismiss()
                    },
                    modifier = Modifier.testTag("api_key_save_button")
                ) {
                    Text(stringResource(R.string.action_save))
                }
            }
        },
        dismissButton = {
            Row {
                if (currentApiKey.isNotBlank()) {
                    TextButton(
                        onClick = {
                            onSaveApiKey("")
                            onDismiss()
                        }
                    ) {
                        Text(
                            text = stringResource(R.string.action_clear_prompt),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        }
    )
}

@Composable
fun SystemInstructionDialog(
    currentInstruction: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var draft by remember(currentInstruction) { mutableStateOf(currentInstruction) }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.AutoAwesome,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = { Text(stringResource(R.string.system_instruction_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.system_instruction_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    minLines = 4,
                    maxLines = 8,
                    placeholder = { Text(stringResource(R.string.system_instruction_placeholder)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("system_instruction_input")
                )
                FilledTonalButton(
                    onClick = { draft = StudioCatalog.agentModulesSystemInstruction },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.action_insert_modules_instruction))
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(draft.trim())
                    onDismiss()
                },
                modifier = Modifier.testTag("system_instruction_save_button")
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            Row {
                if (draft.isNotEmpty()) {
                    TextButton(onClick = { draft = "" }) {
                        Text(stringResource(R.string.action_clear_prompt))
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        }
    )
}

@Composable
fun GeminiSettingsDialog(
    currentInstruction: String,
    videoProcessingMode: VideoProcessingMode,
    googleSearchEnabled: Boolean,
    urlContextEnabled: Boolean,
    codeExecutionEnabled: Boolean,
    showThinkingInChat: Boolean,
    usePlaygroundBridge: Boolean = true,
    structuredOutputEnabled: Boolean = false,
    structuredOutputSchemaJson: String = StudioCatalog.DEFAULT_STRUCTURED_SCHEMA_JSON,
    showTaskModeExperimental: Boolean = false,
    taskEngineProfile: TaskEngineProfile = TaskEngineProfile.STANDARD_HYDROGEN_FLASH,
    keepTabsAliveScreenOff: Boolean = false,
    onSaveInstruction: (String) -> Unit,
    onSelectVideoProcessingMode: (VideoProcessingMode) -> Unit,
    onToggleGoogleSearch: (Boolean) -> Unit,
    onToggleUrlContext: (Boolean) -> Unit,
    onToggleCodeExecution: (Boolean) -> Unit,
    onToggleShowThinking: (Boolean) -> Unit,
    onTogglePlaygroundBridge: (Boolean) -> Unit = {},
    onToggleStructuredOutput: (Boolean) -> Unit = {},
    onSaveStructuredSchema: (String) -> Unit = {},
    onToggleShowTaskExperimental: (Boolean) -> Unit = {},
    onSelectTaskEngineProfile: (TaskEngineProfile) -> Unit = {},
    onToggleKeepTabsAliveScreenOff: (Boolean) -> Unit = {},
    onOpenTaskBrowser: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var draftInstruction by remember(currentInstruction) { mutableStateOf(currentInstruction) }
    var draftSchema by remember(structuredOutputSchemaJson) { mutableStateOf(structuredOutputSchemaJson) }
    val notificationPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        onToggleKeepTabsAliveScreenOff(true)
    }

    fun requestKeepTabsAlive(enable: Boolean) {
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
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        onToggleKeepTabsAliveScreenOff(true)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.Tune,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = { Text(stringResource(R.string.gemini_settings_dialog_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 490.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = stringResource(R.string.playground_source_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SettingsRadioOptionCard(
                        title = stringResource(R.string.playground_source_web),
                        description = stringResource(R.string.playground_source_web_desc),
                        selected = usePlaygroundBridge,
                        onClick = { onTogglePlaygroundBridge(true) },
                        testTag = "settings_source_playground"
                    )
                    SettingsRadioOptionCard(
                        title = stringResource(R.string.playground_source_api),
                        description = stringResource(R.string.playground_source_api_desc),
                        selected = !usePlaygroundBridge,
                        onClick = { onTogglePlaygroundBridge(false) },
                        testTag = "settings_source_api"
                    )
                }

                HorizontalDivider()

                Text(
                    text = stringResource(R.string.system_instruction_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = stringResource(R.string.system_instruction_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = draftInstruction,
                    onValueChange = { draftInstruction = it },
                    minLines = 3,
                    maxLines = 6,
                    placeholder = { Text(stringResource(R.string.system_instruction_placeholder)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("system_instruction_input")
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(
                        onClick = { draftInstruction = StudioCatalog.agentModulesSystemInstruction },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.action_insert_modules_instruction))
                    }
                    if (draftInstruction.isNotEmpty()) {
                        TextButton(onClick = { draftInstruction = "" }) {
                            Text(stringResource(R.string.action_clear_prompt))
                        }
                    }
                }

                HorizontalDivider()

                Text(
                    text = stringResource(R.string.structured_output_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = stringResource(R.string.structured_output_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                SettingsToggleRow(
                    label = stringResource(R.string.structured_output_toggle),
                    checked = structuredOutputEnabled,
                    onCheckedChange = onToggleStructuredOutput,
                    testTag = "settings_toggle_structured_output"
                )
                if (structuredOutputEnabled) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilledTonalButton(
                            onClick = { draftSchema = StudioCatalog.DEFAULT_STRUCTURED_SCHEMA_JSON },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("settings_schema_preset_general")
                        ) {
                            Text(
                                text = stringResource(R.string.structured_preset_general),
                                maxLines = 1
                            )
                        }
                        FilledTonalButton(
                            onClick = { draftSchema = StudioCatalog.TASK_ACTION_SCHEMA_JSON },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("settings_schema_preset_action")
                        ) {
                            Text(
                                text = stringResource(R.string.structured_preset_action),
                                maxLines = 1
                            )
                        }
                        FilledTonalButton(
                            onClick = { draftSchema = com.example.data.TaskAgentProtocol.COMMANDER_PLAN_SCHEMA_JSON.trimIndent() },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("settings_schema_preset_plan")
                        ) {
                            Text(
                                text = stringResource(R.string.structured_preset_plan),
                                maxLines = 1
                            )
                        }
                    }
                    OutlinedTextField(
                        value = draftSchema,
                        onValueChange = { draftSchema = it },
                        label = { Text(stringResource(R.string.structured_output_schema_label)) },
                        minLines = 4,
                        maxLines = 8,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("settings_structured_schema_input")
                    )
                }

                HorizontalDivider()

                Text(
                    text = stringResource(R.string.gemini_video_mode_label),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    VideoProcessingMode.entries.forEach { vMode ->
                        SettingsRadioOptionCard(
                            title = vMode.label,
                            description = vMode.description,
                            selected = vMode == videoProcessingMode,
                            onClick = { onSelectVideoProcessingMode(vMode) },
                            testTag = "settings_video_mode_${vMode.name.lowercase()}"
                        )
                    }
                }

                HorizontalDivider()

                Text(
                    text = stringResource(R.string.gemini_tools_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )

                SettingsToggleRow(
                    label = stringResource(R.string.tool_google_search),
                    checked = googleSearchEnabled,
                    onCheckedChange = onToggleGoogleSearch,
                    testTag = "settings_toggle_google_search"
                )
                SettingsToggleRow(
                    label = stringResource(R.string.tool_url_context),
                    checked = urlContextEnabled,
                    onCheckedChange = onToggleUrlContext,
                    testTag = "settings_toggle_url_context"
                )
                SettingsToggleRow(
                    label = stringResource(R.string.tool_code_execution),
                    checked = codeExecutionEnabled,
                    onCheckedChange = onToggleCodeExecution,
                    testTag = "settings_toggle_code_execution"
                )
                SettingsToggleRow(
                    label = stringResource(R.string.tool_show_thoughts),
                    checked = showThinkingInChat,
                    onCheckedChange = onToggleShowThinking,
                    testTag = "settings_toggle_show_thoughts"
                )

                HorizontalDivider()

                Text(
                    text = stringResource(R.string.experimental_section_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                SettingsToggleRow(
                    label = stringResource(R.string.experimental_task_toggle),
                    checked = showTaskModeExperimental,
                    onCheckedChange = onToggleShowTaskExperimental,
                    testTag = "settings_toggle_experimental_task"
                )
                if (showTaskModeExperimental) {
                    Text(
                        text = stringResource(R.string.task_engine_profile_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        TaskEngineProfile.entries.forEach { profile ->
                            val desc = when (profile) {
                                TaskEngineProfile.STANDARD_HYDROGEN_FLASH -> stringResource(R.string.task_engine_standard_desc)
                                TaskEngineProfile.LIVE_THINKING_SINGLE -> stringResource(R.string.task_engine_live_desc)
                                TaskEngineProfile.ARENA_CLAUDE_HYDROGEN -> stringResource(R.string.task_engine_arena_desc)
                            }
                            SettingsRadioOptionCard(
                                title = profile.label,
                                description = desc,
                                selected = profile == taskEngineProfile,
                                onClick = { onSelectTaskEngineProfile(profile) },
                                testTag = "settings_task_profile_${profile.id}"
                            )
                        }
                    }

                    SettingsToggleRow(
                        label = stringResource(R.string.setting_keep_tabs_alive_title),
                        checked = keepTabsAliveScreenOff,
                        onCheckedChange = ::requestKeepTabsAlive,
                        testTag = "settings_toggle_keep_tabs_alive"
                    )

                    FilledTonalButton(
                        onClick = {
                            onDismiss()
                            onOpenTaskBrowser()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize()
                            .testTag("settings_open_task_browser_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.OpenInBrowser,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.action_open_task_browser_settings))
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSaveInstruction(draftInstruction.trim())
                    onSaveStructuredSchema(draftSchema.trim())
                    onDismiss()
                },
                modifier = Modifier.testTag("system_instruction_save_button")
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
private fun SettingsRadioOptionCard(
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        border = if (selected) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
        } else null,
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = if (selected) {
                    Icons.Rounded.RadioButtonChecked
                } else {
                    Icons.Rounded.RadioButtonUnchecked
                },
                contentDescription = null,
                tint = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(20.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SettingsToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable { onCheckedChange(!checked) }
            .minimumInteractiveComponentSize()
            .padding(horizontal = 4.dp, vertical = 2.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
        )
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}

