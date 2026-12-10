package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.AppThemeMode
import com.example.model.StudioCatalog
import com.example.model.StudioWorkspaceMode
import com.example.model.TaskEngineProfile
import com.example.model.ThinkingLevel
import com.example.model.VideoProcessingMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.studioDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "studio_dock_prefs"
)

data class StudioPreferences(
    val desktopMode: Boolean = false,
    val keepScreenOn: Boolean = true,
    val textZoomPercent: Int = 100,
    val themeMode: AppThemeMode = AppThemeMode.DARK,
    val defaultWorkspaceMode: StudioWorkspaceMode = StudioWorkspaceMode.GEMINI_APP,
    val startSectionId: String = "new_chat",
    val agentModulesEnabled: Boolean = true,
    val geminiApiKey: String = "",
    val selectedModelId: String = StudioCatalog.geminiModels.first().id,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.HIGH,
    val customSystemInstruction: String = "",
    val videoProcessingMode: VideoProcessingMode = VideoProcessingMode.NORMAL,
    val googleSearchEnabled: Boolean = true,
    val urlContextEnabled: Boolean = true,
    val codeExecutionEnabled: Boolean = true,
    val showThinkingInChat: Boolean = true,
    val taskModeEnabled: Boolean = false,
    val usePlaygroundBridge: Boolean = true,
    val structuredOutputEnabled: Boolean = false,
    val structuredOutputSchemaJson: String = StudioCatalog.DEFAULT_STRUCTURED_SCHEMA_JSON,
    val showTaskModeExperimental: Boolean = true,
    val taskEngineProfile: TaskEngineProfile = TaskEngineProfile.HYDROGEN_ARENA_HAIKU,
    val keepTabsAliveScreenOff: Boolean = false,
    val preferredGoogleAuthUser: String = "",
    val primaryGoogleAccountEmail: String = ""
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val DESKTOP_MODE = booleanPreferencesKey("desktop_mode")
        val KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
        val TEXT_ZOOM = intPreferencesKey("text_zoom")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DEFAULT_WORKSPACE_MODE = stringPreferencesKey("default_workspace_mode")
        val START_SECTION_ID = stringPreferencesKey("start_section_id")
        val AGENT_MODULES_ENABLED = booleanPreferencesKey("agent_modules_enabled")
        val GEMINI_API_KEY = stringPreferencesKey("gemini_api_key")
        val SELECTED_MODEL_ID = stringPreferencesKey("selected_model_id")
        val THINKING_LEVEL = stringPreferencesKey("thinking_level")
        val CUSTOM_SYSTEM_INSTRUCTION = stringPreferencesKey("custom_system_instruction")
        val VIDEO_PROCESSING_MODE = stringPreferencesKey("video_processing_mode")
        val GOOGLE_SEARCH_ENABLED = booleanPreferencesKey("google_search_enabled")
        val URL_CONTEXT_ENABLED = booleanPreferencesKey("url_context_enabled")
        val CODE_EXECUTION_ENABLED = booleanPreferencesKey("code_execution_enabled")
        val SHOW_THINKING_IN_CHAT = booleanPreferencesKey("show_thinking_in_chat")
        val TASK_MODE_ENABLED = booleanPreferencesKey("task_mode_enabled")
        val USE_PLAYGROUND_BRIDGE = booleanPreferencesKey("use_playground_bridge")
        val STRUCTURED_OUTPUT_ENABLED = booleanPreferencesKey("structured_output_enabled")
        val STRUCTURED_OUTPUT_SCHEMA_JSON = stringPreferencesKey("structured_output_schema_json")
        val SHOW_TASK_MODE_EXPERIMENTAL = booleanPreferencesKey("show_task_mode_experimental")
        val TASK_ENGINE_PROFILE = stringPreferencesKey("task_engine_profile")
        val KEEP_TABS_ALIVE_SCREEN_OFF = booleanPreferencesKey("keep_tabs_alive_screen_off")
        val PREFERRED_GOOGLE_AUTH_USER = stringPreferencesKey("preferred_google_auth_user")
        val PRIMARY_GOOGLE_ACCOUNT_EMAIL = stringPreferencesKey("primary_google_account_email")
    }

    val preferencesFlow: Flow<StudioPreferences> = context.studioDataStore.data.map { prefs ->
        val rawModel = prefs[Keys.SELECTED_MODEL_ID]
        val resolvedModel = if (
            rawModel.isNullOrBlank() ||
            StudioCatalog.geminiModels.none { it.id == rawModel }
        ) {
            StudioCatalog.geminiModels.first().id
        } else {
            rawModel
        }
        StudioPreferences(
            desktopMode = prefs[Keys.DESKTOP_MODE] ?: false,
            keepScreenOn = prefs[Keys.KEEP_SCREEN_ON] ?: true,
            textZoomPercent = (prefs[Keys.TEXT_ZOOM] ?: 100).coerceIn(75, 150),
            themeMode = AppThemeMode.fromId(prefs[Keys.THEME_MODE] ?: AppThemeMode.DARK.id),
            defaultWorkspaceMode = StudioWorkspaceMode.fromId(prefs[Keys.DEFAULT_WORKSPACE_MODE]),
            startSectionId = prefs[Keys.START_SECTION_ID] ?: "new_chat",
            agentModulesEnabled = prefs[Keys.AGENT_MODULES_ENABLED] ?: true,
            geminiApiKey = prefs[Keys.GEMINI_API_KEY] ?: "",
            selectedModelId = resolvedModel,
            thinkingLevel = ThinkingLevel.fromApiValue(prefs[Keys.THINKING_LEVEL]),
            customSystemInstruction = prefs[Keys.CUSTOM_SYSTEM_INSTRUCTION] ?: "",
            videoProcessingMode = VideoProcessingMode.fromId(prefs[Keys.VIDEO_PROCESSING_MODE]),
            googleSearchEnabled = prefs[Keys.GOOGLE_SEARCH_ENABLED] ?: true,
            urlContextEnabled = prefs[Keys.URL_CONTEXT_ENABLED] ?: true,
            codeExecutionEnabled = prefs[Keys.CODE_EXECUTION_ENABLED] ?: true,
            showThinkingInChat = prefs[Keys.SHOW_THINKING_IN_CHAT] ?: true,
            taskModeEnabled = prefs[Keys.TASK_MODE_ENABLED] ?: false,
            usePlaygroundBridge = prefs[Keys.USE_PLAYGROUND_BRIDGE] ?: true,
            structuredOutputEnabled = prefs[Keys.STRUCTURED_OUTPUT_ENABLED] ?: false,
            structuredOutputSchemaJson = prefs[Keys.STRUCTURED_OUTPUT_SCHEMA_JSON]
                ?: StudioCatalog.DEFAULT_STRUCTURED_SCHEMA_JSON,
            showTaskModeExperimental = prefs[Keys.SHOW_TASK_MODE_EXPERIMENTAL] ?: true,
            taskEngineProfile = TaskEngineProfile.fromId(prefs[Keys.TASK_ENGINE_PROFILE]),
            keepTabsAliveScreenOff = prefs[Keys.KEEP_TABS_ALIVE_SCREEN_OFF] ?: false,
            preferredGoogleAuthUser = prefs[Keys.PREFERRED_GOOGLE_AUTH_USER] ?: "",
            primaryGoogleAccountEmail = prefs[Keys.PRIMARY_GOOGLE_ACCOUNT_EMAIL] ?: ""
        )
    }

    suspend fun setDesktopMode(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.DESKTOP_MODE] = enabled }
    }

    suspend fun setKeepScreenOn(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.KEEP_SCREEN_ON] = enabled }
    }

    suspend fun setTextZoom(percent: Int) {
        context.studioDataStore.edit { it[Keys.TEXT_ZOOM] = percent.coerceIn(75, 150) }
    }

    suspend fun setThemeMode(mode: AppThemeMode) {
        context.studioDataStore.edit { it[Keys.THEME_MODE] = mode.id }
    }

    suspend fun setDefaultWorkspaceMode(mode: StudioWorkspaceMode) {
        context.studioDataStore.edit { it[Keys.DEFAULT_WORKSPACE_MODE] = mode.id }
    }

    suspend fun setStartSectionId(sectionId: String) {
        context.studioDataStore.edit { it[Keys.START_SECTION_ID] = sectionId }
    }

    suspend fun setAgentModulesEnabled(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.AGENT_MODULES_ENABLED] = enabled }
    }

    suspend fun setGeminiApiKey(apiKey: String) {
        context.studioDataStore.edit { it[Keys.GEMINI_API_KEY] = apiKey.trim() }
    }

    suspend fun setSelectedModelId(modelId: String) {
        context.studioDataStore.edit { it[Keys.SELECTED_MODEL_ID] = modelId }
    }

    suspend fun setThinkingLevel(level: ThinkingLevel) {
        context.studioDataStore.edit { it[Keys.THINKING_LEVEL] = level.apiValue }
    }

    suspend fun setCustomSystemInstruction(instruction: String) {
        context.studioDataStore.edit { it[Keys.CUSTOM_SYSTEM_INSTRUCTION] = instruction }
    }

    suspend fun setVideoProcessingMode(mode: VideoProcessingMode) {
        context.studioDataStore.edit { it[Keys.VIDEO_PROCESSING_MODE] = mode.id }
    }

    suspend fun setGoogleSearchEnabled(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.GOOGLE_SEARCH_ENABLED] = enabled }
    }

    suspend fun setUrlContextEnabled(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.URL_CONTEXT_ENABLED] = enabled }
    }

    suspend fun setCodeExecutionEnabled(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.CODE_EXECUTION_ENABLED] = enabled }
    }

    suspend fun setShowThinkingInChat(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.SHOW_THINKING_IN_CHAT] = enabled }
    }

    suspend fun setTaskModeEnabled(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.TASK_MODE_ENABLED] = enabled }
    }

    suspend fun setUsePlaygroundBridge(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.USE_PLAYGROUND_BRIDGE] = enabled }
    }

    suspend fun setStructuredOutputEnabled(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.STRUCTURED_OUTPUT_ENABLED] = enabled }
    }

    suspend fun setStructuredOutputSchemaJson(schemaJson: String) {
        context.studioDataStore.edit { it[Keys.STRUCTURED_OUTPUT_SCHEMA_JSON] = schemaJson }
    }

    suspend fun setShowTaskModeExperimental(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.SHOW_TASK_MODE_EXPERIMENTAL] = enabled }
    }

    suspend fun setTaskEngineProfile(profile: TaskEngineProfile) {
        context.studioDataStore.edit { it[Keys.TASK_ENGINE_PROFILE] = profile.id }
    }

    suspend fun setKeepTabsAliveScreenOff(enabled: Boolean) {
        context.studioDataStore.edit { it[Keys.KEEP_TABS_ALIVE_SCREEN_OFF] = enabled }
    }

    suspend fun setPreferredGoogleAuthUser(authUser: String) {
        context.studioDataStore.edit { it[Keys.PREFERRED_GOOGLE_AUTH_USER] = authUser.trim() }
    }

    suspend fun setPrimaryGoogleAccountEmail(email: String) {
        context.studioDataStore.edit { it[Keys.PRIMARY_GOOGLE_ACCOUNT_EMAIL] = email.trim().lowercase() }
    }
}
