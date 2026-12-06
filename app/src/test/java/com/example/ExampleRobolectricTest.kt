package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.GeminiApiClient
import com.example.model.StudioCatalog
import com.example.model.StudioTab
import com.example.model.StudioWorkspaceMode
import com.example.ui.StudioViewModel
import com.example.ui.components.extractHtmlBuildArtifact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read app name from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("Studio Dock", appName)
    }

    @Test
    fun `openUrl switches to web studio mode and normalizes host`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        vm.selectTab(StudioTab.SECTIONS)
        assertTrue(vm.uiState.value.isTopBarExpanded)

        vm.openUrl("aistudio.google.com/apikey")

        assertEquals(StudioTab.STUDIO, vm.uiState.value.activeTab)
        assertEquals(StudioWorkspaceMode.WEB_STUDIO, vm.uiState.value.activeWorkspaceMode)
        assertEquals("https://aistudio.google.com/apikey", vm.uiState.value.currentUrl)
        assertFalse(vm.uiState.value.isTopBarExpanded)
    }

    @Test
    fun `switchWorkspaceMode toggles between gemini app and web studio`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        vm.switchWorkspaceMode(StudioWorkspaceMode.WEB_STUDIO, StudioCatalog.BUILD_APPS_URL)
        assertEquals(StudioWorkspaceMode.WEB_STUDIO, vm.uiState.value.activeWorkspaceMode)
        assertEquals(StudioCatalog.BUILD_APPS_URL, vm.uiState.value.currentUrl)

        vm.switchWorkspaceMode(StudioWorkspaceMode.GEMINI_APP)
        assertEquals(StudioWorkspaceMode.GEMINI_APP, vm.uiState.value.activeWorkspaceMode)
    }

    @Test
    fun `wrapPromptDraft applies XML wrapper tags cleanly`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        vm.updatePromptDraft("Проанализируй функцию")
        val taskWrapper = StudioCatalog.wrappers.first { it.id == "task" }
        vm.wrapPromptDraft(taskWrapper.prefix, taskWrapper.suffix)

        val draft = vm.uiState.value.promptDraft
        assertTrue(draft.startsWith("<task>"))
        assertTrue(draft.contains("Проанализируй функцию"))
        assertTrue(draft.endsWith("</task>"))
    }

    @Test
    fun `catalog has no arena references and exposes gemini 4 and 3_8 live models`() {
        assertFalse(StudioCatalog.sections.any { it.url.contains("arena", ignoreCase = true) })
        assertFalse(StudioCatalog.templates.any { it.id.contains("arena", ignoreCase = true) })
        assertTrue(StudioCatalog.geminiModels.isNotEmpty())
        assertEquals("gemini-4-hydrogen", StudioCatalog.geminiModels.first().id)

        val liveModel = StudioCatalog.modelById("gemini-3.8-live-extended-thinking")
        assertEquals("gemini-3.8-live-extended-thinking", liveModel.id)
        assertTrue(liveModel.isLive)
    }

    @Test
    fun `extractHtmlBuildArtifact extracts runnable html from markdown code fence`() {
        val response = """
            Вот приложение:
            ```html
            <!DOCTYPE html>
            <html><body><h1>Hello Build</h1></body></html>
            ```
        """.trimIndent()
        val html = extractHtmlBuildArtifact(response)
        assertNotNull(html)
        assertTrue(html!!.contains("<h1>Hello Build</h1>"))
    }

    @Test
    fun `geminiApiClient builds valid payload with system instruction`() {
        val payload = GeminiApiClient.buildRequestPayload(
            history = emptyList(),
            latestUserText = "Привет",
            latestAttachment = null,
            systemInstruction = "Отвечай кратко"
        )
        assertEquals(1, payload.getJSONArray("contents").length())
        assertTrue(payload.has("systemInstruction"))
    }

    @Test
    fun `geminiApiClient builds valid live extended thinking setup and clientContent payloads`() {
        val setupRoot = GeminiApiClient.buildLiveSetupPayload(
            modelId = "gemini-3.8-live-extended-thinking",
            systemInstruction = "Отвечай как инженер",
            thinkingLevel = "medium"
        )
        val setup = setupRoot.getJSONObject("setup")
        assertEquals("models/gemini-3.8-live-extended-thinking", setup.getString("model"))
        assertTrue(setup.has("outputAudioTranscription"))
        assertTrue(setup.has("systemInstruction"))

        val genConfig = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", genConfig.getJSONArray("responseModalities").getString(0))
        assertEquals("medium", genConfig.getJSONObject("thinkingConfig").getString("thinkingLevel"))

        val clientRoot = GeminiApiClient.buildLiveClientContentPayload(
            history = emptyList(),
            latestUserText = "Проверь архитектуру",
            latestAttachment = null
        )
        val clientContent = clientRoot.getJSONObject("clientContent")
        assertTrue(clientContent.getBoolean("turnComplete"))
        assertEquals(1, clientContent.getJSONArray("turns").length())
    }
}
