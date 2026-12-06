package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.ChatHistoryImporter
import com.example.data.ChatHistoryRepository
import com.example.data.GeminiApiClient
import com.example.model.ChatRole
import com.example.model.StudioCatalog
import com.example.model.StudioTab
import com.example.model.StudioWorkspaceMode
import com.example.model.ThinkingLevel
import androidx.compose.ui.graphics.Color
import com.example.ui.StudioViewModel
import com.example.ui.components.LatexMathRenderer
import com.example.ui.components.MarkdownBlock
import com.example.ui.components.MessageSegment
import com.example.ui.components.buildInlineMarkdown
import com.example.ui.components.extractHtmlBuildArtifact
import com.example.ui.components.parseMarkdownBlocks
import com.example.ui.components.parseMessageSegments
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
        assertEquals("AI Studio", appName)
    }

    @Test
    fun `openUrl switches to web studio or arena mode and normalizes host`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        vm.selectTab(StudioTab.SECTIONS)
        assertTrue(vm.uiState.value.isTopBarExpanded)

        vm.openUrl("aistudio.google.com/apikey")

        assertEquals(StudioTab.STUDIO, vm.uiState.value.activeTab)
        assertEquals(StudioWorkspaceMode.WEB_STUDIO, vm.uiState.value.activeWorkspaceMode)
        assertEquals("https://aistudio.google.com/apikey", vm.uiState.value.currentUrl)
        assertFalse(vm.uiState.value.isTopBarExpanded)

        vm.openUrl("arena.ai")
        assertEquals(StudioWorkspaceMode.ARENA_WEB, vm.uiState.value.activeWorkspaceMode)
        assertEquals("https://arena.ai", vm.uiState.value.currentUrl)
    }

    @Test
    fun `switchWorkspaceMode toggles between gemini app, web studio, and arena web`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        vm.switchWorkspaceMode(StudioWorkspaceMode.WEB_STUDIO, StudioCatalog.BUILD_APPS_URL)
        assertEquals(StudioWorkspaceMode.WEB_STUDIO, vm.uiState.value.activeWorkspaceMode)
        assertEquals(StudioCatalog.BUILD_APPS_URL, vm.uiState.value.currentUrl)

        vm.switchWorkspaceMode(StudioWorkspaceMode.ARENA_WEB)
        assertEquals(StudioWorkspaceMode.ARENA_WEB, vm.uiState.value.activeWorkspaceMode)
        assertEquals(StudioCatalog.ARENA_URL, vm.uiState.value.currentUrl)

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
    fun `catalog keeps api key sections, removes web chat and arena web from sections, and exposes gemini 4 and 3_8 live models`() {
        assertTrue(StudioCatalog.sections.any { it.id == "apikey" && it.url == StudioCatalog.API_KEY_URL })
        assertTrue(StudioCatalog.sections.any { it.id == "arena_platform" && it.url == StudioCatalog.ARENA_PLATFORM_URL })
        assertTrue(StudioCatalog.sections.none { it.id == "new_chat" || it.id == "arena_web" })
        assertEquals(listOf("Gemini", "AI Studio", "Arena AI"), StudioWorkspaceMode.entries.map { it.label })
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

    @Test
    fun `latex renderer formats roots arrows inequalities and fractions without raw syntax`() {
        val rootEq = LatexMathRenderer.toPlainText("x_1 = -\\sqrt{3}")
        assertEquals("x1 = −√3", rootEq)

        val arrowEq = LatexMathRenderer.toPlainText("x^2 = 0 \\Rightarrow x = 0")
        assertEquals("x2 = 0 ⇒ x = 0", arrowEq)

        val geq = LatexMathRenderer.toPlainText("x^2 \\ge 0")
        assertEquals("x2 ≥ 0", geq)

        val btnHint = LatexMathRenderer.toPlainText("\\div/\\sqrt{}")
        assertEquals("÷/√", btnHint)

        val frac = LatexMathRenderer.toPlainText("\\frac{x+1}{2}")
        assertEquals("(x+1)/2", frac)
    }

    @Test
    fun `inline markdown renders italic wrapping math and keeps currency intact`() {
        val italicWithMath = buildInlineMarkdown(
            text = "*(Используйте $\\div/\\sqrt{}$ внутри поля.)*",
            inlineCodeBg = Color.Gray,
            accentColor = Color.Blue
        )
        assertFalse(italicWithMath.text.contains("*"))
        assertFalse(italicWithMath.text.contains("$"))
        assertTrue(italicWithMath.text.contains("÷/√"))

        val currency = buildInlineMarkdown(
            text = "Цена $5 и $10",
            inlineCodeBg = Color.Gray,
            accentColor = Color.Blue
        )
        assertEquals("Цена $5 и $10", currency.text)
    }

    @Test
    fun `parseMessageSegments and parseMarkdownBlocks extract display math divider and table`() {
        val sample = listOf(
            "Условие:",
            "\$\$x^4 + 64x^2 = 0\$\$",
            "---",
            "| x | y |",
            "| --- | --- |",
            "| 0 | 0 |"
        ).joinToString("\n")

        val segments = parseMessageSegments(sample)
        assertTrue(segments.any { it is MessageSegment.DisplayMath && it.latex == "x^4 + 64x^2 = 0" })

        val tailMarkdown = (segments.last() as MessageSegment.MarkdownText).text
        val blocks = parseMarkdownBlocks(tailMarkdown)
        assertTrue(blocks.any { it is MarkdownBlock.Divider })
        assertTrue(blocks.any { it is MarkdownBlock.Table && it.headers == listOf("x", "y") })
    }

    @Test
    fun `chatHistoryImporter parses AI Studio JSON, transcripts, and plain stories`() {
        val aiStudioJson = """
            {
              "systemInstruction": {"parts": [{"text": "Будь краток"}]},
              "chunkedPrompt": {
                "chunks": [
                  {"text": "Привет, расскажи историю", "role": "user"},
                  {"text": "Думаю...", "role": "model", "isThought": true},
                  {"text": "Однажды в городе алгоритмов...", "role": "model"}
                ]
              }
            }
        """.trimIndent()
        val parsedStudio = ChatHistoryImporter.parse(aiStudioJson)
        assertNotNull(parsedStudio)
        assertEquals(2, parsedStudio!!.session.messages.size)
        assertEquals(ChatRole.USER, parsedStudio.session.messages[0].role)
        assertEquals(ChatRole.MODEL, parsedStudio.session.messages[1].role)
        assertEquals("Будь краток", parsedStudio.systemInstruction)

        val transcript = """
            User: Привет
            Gemini: Здравствуй! Чем помочь?
        """.trimIndent()
        val parsedTranscript = ChatHistoryImporter.parse(transcript)
        assertNotNull(parsedTranscript)
        assertEquals(2, parsedTranscript!!.session.messages.size)

        val storyText = "Давным-давно на далёкой планете жил инженер-исследователь."
        val parsedStory = ChatHistoryImporter.parse(storyText, preferredTitle = "Моя история")
        assertNotNull(parsedStory)
        assertEquals("Моя история", parsedStory!!.session.title)
        assertEquals(1, parsedStory.session.messages.size)
        assertEquals(ChatRole.USER, parsedStory.session.messages[0].role)
    }

    @Test
    fun `viewModel imports story into history and supports switching and deleting sessions`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        val session = vm.importStoryOrHistory(
            rawContent = "User: Начнём квест\nModel: Вы стоите у ворот замка.",
            preferredTitle = "Фэнтези история"
        )
        assertNotNull(session)
        assertEquals(2, vm.uiState.value.chatMessages.size)
        assertTrue(vm.uiState.value.chatSessions.any { it.id == session!!.id })

        vm.startNewChat()
        assertTrue(vm.uiState.value.chatMessages.isEmpty())
        assertFalse(vm.uiState.value.isBuildMode)

        vm.selectChatSession(session!!.id)
        assertEquals(2, vm.uiState.value.chatMessages.size)
        assertFalse(vm.uiState.value.isBuildMode)

        val encoded = ChatHistoryRepository.encodeSessionsJson(vm.uiState.value.chatSessions)
        val decoded = ChatHistoryRepository.decodeSessionsJson(encoded)
        assertEquals(1, decoded.size)
        assertEquals("Фэнтези история", decoded.first().title)

        vm.deleteChatSession(session.id)
        assertTrue(vm.uiState.value.chatSessions.none { it.id == session.id })
        assertTrue(vm.uiState.value.chatMessages.isEmpty())
    }

    @Test
    fun `chatHistoryImporter parses multiple sessions, standalone headers, and rejects unknown json`() {
        val multiJson = """
            [
              {
                "title": "Первый чат",
                "messages": [
                  {"role": "user", "text": "Привет 1"},
                  {"role": "model", "text": "Ответ 1"}
                ]
              },
              {
                "title": "Второй чат",
                "chunkedPrompt": {
                  "chunks": [
                    {"role": "user", "text": "Привет 2"},
                    {"role": "model", "text": "Ответ 2"}
                  ]
                }
              }
            ]
        """.trimIndent()
        val all = ChatHistoryImporter.parseAll(multiJson)
        assertEquals(2, all.size)
        assertEquals("Первый чат", all[0].session.title)
        assertEquals("Второй чат", all[1].session.title)

        val standalone = """
            User
            Расскажи про графы
            more_vert
            Model
            Граф состоит из вершин и рёбер.
            content_copy
        """.trimIndent()
        val parsedStandalone = ChatHistoryImporter.parse(standalone, preferredTitle = "Графы | Google AI Studio")
        assertNotNull(parsedStandalone)
        assertEquals("Графы", parsedStandalone!!.session.title)
        assertEquals(2, parsedStandalone.session.messages.size)
        assertEquals(ChatRole.USER, parsedStandalone.session.messages[0].role)
        assertEquals(ChatRole.MODEL, parsedStandalone.session.messages[1].role)
        assertFalse(parsedStandalone.session.messages[0].text.contains("more_vert"))

        // Unrecognized JSON must NOT be dumped as 1 giant prompt
        val unknownJson = """{"status": "ok", "settings": {"theme": "dark"}}"""
        assertTrue(ChatHistoryImporter.parseAll(unknownJson).isEmpty())
    }

    @Test
    fun `selectTab STUDIO preserves active workspace mode while switchWorkspaceMode switches between gemini, ai studio, and arena ai`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        vm.openUrl("arena.ai")
        assertEquals(StudioWorkspaceMode.ARENA_WEB, vm.uiState.value.activeWorkspaceMode)

        vm.selectTab(StudioTab.SECTIONS)
        assertEquals(StudioTab.SECTIONS, vm.uiState.value.activeTab)

        vm.selectTab(StudioTab.STUDIO)
        assertEquals(StudioWorkspaceMode.ARENA_WEB, vm.uiState.value.activeWorkspaceMode)
        assertEquals(StudioTab.STUDIO, vm.uiState.value.activeTab)

        vm.switchWorkspaceMode(StudioWorkspaceMode.GEMINI_APP)
        assertEquals(StudioWorkspaceMode.GEMINI_APP, vm.uiState.value.activeWorkspaceMode)
        assertEquals(StudioTab.STUDIO, vm.uiState.value.activeTab)

        vm.openUrl("aistudio.google.com/apps")
        assertEquals(StudioWorkspaceMode.WEB_STUDIO, vm.uiState.value.activeWorkspaceMode)

        vm.returnToGeminiApp()
        assertEquals(StudioWorkspaceMode.GEMINI_APP, vm.uiState.value.activeWorkspaceMode)
        assertEquals(StudioTab.STUDIO, vm.uiState.value.activeTab)
    }

    @Test
    fun `thinkingLevel enum exposes low medium high xhigh and defaults from unknown to high`() {
        assertEquals(
            listOf(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH, ThinkingLevel.XHIGH),
            ThinkingLevel.entries
        )
        assertEquals(ThinkingLevel.LOW, ThinkingLevel.fromApiValue("low"))
        assertEquals(ThinkingLevel.MEDIUM, ThinkingLevel.fromApiValue("MEDIUM"))
        assertEquals(ThinkingLevel.HIGH, ThinkingLevel.fromApiValue("HIGH"))
        assertEquals(ThinkingLevel.XHIGH, ThinkingLevel.fromApiValue("xhigh"))
        assertEquals(ThinkingLevel.HIGH, ThinkingLevel.fromApiValue("unknown_value"))
        assertEquals(ThinkingLevel.HIGH, ThinkingLevel.fromApiValue(null))
    }

    @Test
    fun `geminiApiClient writes thinkingConfig into generationConfig and clamps xhigh on 3_8`() {
        for (level in ThinkingLevel.entries) {
            val payload = GeminiApiClient.buildRequestPayload(
                history = emptyList(),
                latestUserText = "Реши задачу",
                latestAttachment = null,
                systemInstruction = "",
                thinkingLevel = level
            )
            val thinkingConfig = payload
                .getJSONObject("generationConfig")
                .getJSONObject("thinkingConfig")
            assertEquals(level.apiValue, thinkingConfig.getString("thinkingLevel"))
        }

        assertEquals(
            ThinkingLevel.XHIGH,
            GeminiApiClient.resolveEffectiveThinkingLevel("gemini-4-hydrogen", ThinkingLevel.XHIGH)
        )
        assertEquals(
            ThinkingLevel.XHIGH,
            GeminiApiClient.resolveEffectiveThinkingLevel("gemini-4-neon", ThinkingLevel.XHIGH)
        )
        assertEquals(
            ThinkingLevel.XHIGH,
            GeminiApiClient.resolveEffectiveThinkingLevel("gemini-4-carbon", ThinkingLevel.XHIGH)
        )
        assertEquals(
            ThinkingLevel.HIGH,
            GeminiApiClient.resolveEffectiveThinkingLevel("gemini-3.8-flash", ThinkingLevel.XHIGH)
        )
        assertEquals(
            ThinkingLevel.HIGH,
            GeminiApiClient.resolveEffectiveThinkingLevel("gemini-3.8-live-extended-thinking", ThinkingLevel.XHIGH)
        )
        assertEquals(
            ThinkingLevel.LOW,
            GeminiApiClient.resolveEffectiveThinkingLevel("gemini-3.8-flash", ThinkingLevel.LOW)
        )
    }

    @Test
    fun `viewModel updates thinkingLevel preference across all levels`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        vm.setThinkingLevel(ThinkingLevel.LOW)
        assertEquals(ThinkingLevel.LOW, vm.uiState.value.preferences.thinkingLevel)

        vm.setThinkingLevel(ThinkingLevel.XHIGH)
        assertEquals(ThinkingLevel.XHIGH, vm.uiState.value.preferences.thinkingLevel)

        vm.setThinkingLevel(ThinkingLevel.MEDIUM)
        assertEquals(ThinkingLevel.MEDIUM, vm.uiState.value.preferences.thinkingLevel)

        vm.setThinkingLevel(ThinkingLevel.HIGH)
        assertEquals(ThinkingLevel.HIGH, vm.uiState.value.preferences.thinkingLevel)
    }
}
