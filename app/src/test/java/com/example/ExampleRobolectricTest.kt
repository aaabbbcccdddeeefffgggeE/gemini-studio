package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.ChatHistoryImporter
import com.example.data.ChatHistoryRepository
import com.example.data.GeminiApiClient
import com.example.data.GeminiHttpResult
import com.example.data.GeminiStreamEvent
import com.example.data.StudioPreferences
import com.example.data.TaskAgentProtocol
import com.example.data.TaskCheckpointStore
import com.example.data.WebGroundingEngine
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.example.model.AttachmentUploadStatus
import com.example.model.BrowserActionResponse
import com.example.model.ChatAttachment
import com.example.model.ChatAttachmentMeta
import com.example.model.ChatMessage
import com.example.model.ChatRole
import com.example.model.DomElementInfo
import com.example.model.DomSnapshot
import com.example.model.PoolSlotStatus
import com.example.model.SectionKind
import com.example.model.StudioCatalog
import com.example.model.StudioTab
import com.example.model.StudioWorkspaceMode
import com.example.model.TaskAgentPhase
import com.example.model.TaskAgentState
import com.example.model.TaskEngineProfile
import com.example.model.TaskPoolSlot
import com.example.model.TaskPoolState
import com.example.model.ThinkingLevel
import com.example.model.VideoProcessingMode
import androidx.compose.ui.graphics.Color
import com.example.ui.StudioViewModel
import com.example.ui.components.GeminiFormattedResponse
import com.example.ui.components.LatexMathRenderer
import com.example.ui.components.MarkdownBlock
import com.example.ui.components.MediaAttachmentHelper
import com.example.ui.components.MessageSegment
import com.example.ui.components.PreviewImagePayload
import com.example.ui.components.buildInlineMarkdown
import com.example.ui.components.extractHtmlBuildArtifact
import com.example.ui.components.parseMarkdownBlocks
import com.example.ui.components.parseMessageSegments
import com.example.ui.components.stripInlineImagePlaceholders
import com.example.ui.webview.ArenaSendResult
import com.example.ui.webview.ArenaStatus
import com.example.ui.webview.ArenaWebBridge
import com.example.ui.webview.PersistedBrowserSession
import com.example.ui.webview.PlaygroundStatus
import com.example.ui.webview.PlaygroundWebBridge
import com.example.ui.webview.TaskBrowserController
import com.example.ui.webview.TaskPlaygroundPoolController
import com.example.ui.webview.TaskRouteMode
import com.example.ui.screens.UserMessageBubble
import com.example.ui.theme.StudioDockTheme
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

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
    fun `catalog exposes new_chat section and api key section, excludes arena_platform, and exposes gemini 4 and 3_8 live models`() {
        assertTrue(StudioCatalog.sections.any { it.id == "apikey" && it.url == StudioCatalog.API_KEY_URL })
        val chatSection = StudioCatalog.sections.firstOrNull { it.id == "new_chat" }
        assertNotNull(chatSection)
        assertEquals("Чат", chatSection!!.title)
        assertEquals(SectionKind.NEW_CHAT, chatSection.kind)
        assertEquals("https://aistudio.google.com/prompts/new_chat", chatSection.url)
        assertTrue(StudioCatalog.sections.none { it.id == "arena_web" || it.id == "arena_platform" })
        assertEquals(listOf(StudioTab.STUDIO, StudioTab.SECTIONS, StudioTab.PROMPTS, StudioTab.TOOLS), StudioTab.entries)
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

    @Test
    fun `geminiApiClient serializes up to 10 attachments, videoMetadata mode, tools, and includeThoughts`() {
        val attachments = (1..10).map { idx ->
            if (idx <= 2) {
                ChatAttachment(
                    fileName = "clip_$idx.mp4",
                    mimeType = "video/mp4",
                    base64Data = "AAAA",
                    isVideo = true
                )
            } else {
                ChatAttachment(
                    fileName = "photo_$idx.jpg",
                    mimeType = "image/jpeg",
                    base64Data = "BBBB",
                    isImage = true
                )
            }
        }

        val payloadAgentic = GeminiApiClient.buildRequestPayload(
            history = emptyList(),
            latestUserText = "Разбери видео и фото",
            latestAttachments = attachments,
            systemInstruction = "",
            thinkingLevel = ThinkingLevel.HIGH,
            videoProcessingMode = VideoProcessingMode.AGENTIC,
            enableGoogleSearch = true,
            enableUrlContext = true,
            enableCodeExecution = true,
            includeThoughts = true
        )

        val parts = payloadAgentic
            .getJSONArray("contents")
            .getJSONObject(0)
            .getJSONArray("parts")
        assertEquals(11, parts.length()) // 10 media + 1 text prompt

        val videoPart = parts.getJSONObject(0)
        assertEquals("AGENTIC", videoPart.getJSONObject("videoMetadata").getString("mediaProcessing"))

        val payloadNormal = GeminiApiClient.buildRequestPayload(
            history = emptyList(),
            latestUserText = "Видео",
            latestAttachments = listOf(attachments.first()),
            systemInstruction = "",
            videoProcessingMode = VideoProcessingMode.NORMAL
        )
        val normalVideoPart = payloadNormal
            .getJSONArray("contents")
            .getJSONObject(0)
            .getJSONArray("parts")
            .getJSONObject(0)
        assertEquals("STATIC", normalVideoPart.getJSONObject("videoMetadata").getString("mediaProcessing"))

        val thinkingConfig = payloadAgentic
            .getJSONObject("generationConfig")
            .getJSONObject("thinkingConfig")
        assertTrue(thinkingConfig.getBoolean("includeThoughts"))

        val tools = payloadAgentic.getJSONArray("tools")
        val toolKeys = (0 until tools.length()).flatMap { i ->
            tools.getJSONObject(i).keys().asSequence().toList()
        }.toSet()
        assertTrue("googleSearch" in toolKeys)
        assertTrue("urlContext" in toolKeys)
        assertTrue("codeExecution" in toolKeys)
    }

    @Test
    fun `geminiApiClient parseSseChunk extracts thoughts, executableCode, codeExecutionResult, search grounding and urlContext`() {
        val rawChunk = """
            {
              "candidates": [{
                "content": {
                  "parts": [
                    {"text": "Проверю сумму через Python.", "thought": true},
                    {"executableCode": {"language": "PYTHON", "code": "print(2 + 2)"}},
                    {"codeExecutionResult": {"outcome": "OUTCOME_OK", "output": "4"}},
                    {"text": "Ответ равен 4."}
                  ]
                },
                "groundingMetadata": {
                  "webSearchQueries": ["android 16 compose release"],
                  "groundingChunks": [
                    {"web": {"uri": "https://developer.android.com/compose", "title": "Jetpack Compose"}}
                  ]
                },
                "urlContextMetadata": {
                  "urlMetadata": [
                    {"retrievedUrl": "https://example.org/spec", "urlRetrievalStatus": "URL_RETRIEVAL_STATUS_SUCCESS"}
                  ]
                }
              }]
            }
        """.trimIndent()

        val parsed = GeminiApiClient.parseSseChunk(rawChunk)
        assertNotNull(parsed)
        assertEquals("Проверю сумму через Python.", parsed!!.thoughtDelta)
        val deltaText = parsed.textDelta!!
        assertTrue(deltaText.contains("```python"))
        assertTrue(deltaText.contains("print(2 + 2)"))
        assertTrue(deltaText.contains("Код выполнен"))
        assertTrue(deltaText.contains("Ответ равен 4."))
        assertEquals(listOf("android 16 compose release"), parsed.searchQueries)
        assertEquals(2, parsed.groundingSources.size)
        assertEquals("https://developer.android.com/compose", parsed.groundingSources[0].url)
        assertFalse(parsed.groundingSources[0].isUrlContext)
        assertEquals("https://example.org/spec", parsed.groundingSources[1].url)
        assertTrue(parsed.groundingSources[1].isUrlContext)
    }

    @Test
    fun `geminiApiClient streamSseWithRetry retries on 504 after notice and succeeds on second attempt`() = kotlinx.coroutines.runBlocking {
        var calls = 0
        val events = mutableListOf<GeminiStreamEvent>()

        GeminiApiClient.streamSseWithRetry(
            retryDelayMs = 10L,
            maxRetries = 2
        ) { onChunk ->
            calls++
            if (calls == 1) {
                GeminiHttpResult(statusCode = 504)
            } else {
                onChunk("""{"candidates":[{"content":{"parts":[{"text":"Готово!"}]}}]}""")
                GeminiHttpResult(statusCode = 200)
            }
        }.collect { event ->
            events += event
        }

        assertEquals(2, calls)
        assertTrue(events.any { it is GeminiStreamEvent.StatusNotice && it.message.contains("504") })
        assertTrue(events.any { it is GeminiStreamEvent.Delta && it.text == "Готово!" })
        assertTrue(events.last() is GeminiStreamEvent.Completed)
    }

    @Test
    fun `geminiApiClient exposes real 429 reason on 4 Hydrogen and retries transient 429`() = kotlinx.coroutines.runBlocking {
        val searchQuotaBody = """
            {
              "error": {
                "code": 429,
                "message": "Quota exceeded for quota metric 'search_grounding_requests', limit: 0.",
                "details": [
                  {
                    "@type": "type.googleapis.com/google.rpc.QuotaFailure",
                    "violations": [{"quotaMetric": "search_grounding_requests", "quotaValue": "0"}]
                  }
                ]
              }
            }
        """.trimIndent()

        val rateInfo = GeminiApiClient.parseRateLimitInfo(searchQuotaBody)
        assertTrue(rateInfo.isZeroQuota)
        val errMsg = GeminiApiClient.parseApiErrorMessage(429, searchQuotaBody, "gemini-4-hydrogen")
        assertTrue(errMsg.contains("search_grounding_requests"))
        assertFalse(errMsg.contains("переключитесь на бесплатную модель 4 Hydrogen"))

        val transientBody = """
            {
              "error": {
                "code": 429,
                "message": "Resource has been exhausted (RPM).",
                "details": [
                  {"@type": "type.googleapis.com/google.rpc.RetryInfo", "retryDelay": "4s"}
                ]
              }
            }
        """.trimIndent()
        var calls = 0
        val events = mutableListOf<GeminiStreamEvent>()
        GeminiApiClient.streamSseWithRetry(
            modelId = "gemini-4-hydrogen",
            retryDelayMs = 10L
        ) { onChunk ->
            calls++
            if (calls == 1) {
                GeminiHttpResult(statusCode = 429, errorBody = transientBody)
            } else {
                onChunk("""{"candidates":[{"content":{"parts":[{"text":"Успех!"}]}}]}""")
                GeminiHttpResult(statusCode = 200)
            }
        }.collect { event ->
            events += event
        }

        assertEquals(2, calls)
        assertTrue(events.any { it is GeminiStreamEvent.StatusNotice && it.message.contains("429") })
        assertTrue(events.any { it is GeminiStreamEvent.Delta && it.text == "Успех!" })
        assertTrue(events.last() is GeminiStreamEvent.Completed)
    }

    @Test
    fun `viewModel caps pending attachments at 10 and updates videoProcessingMode`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        val twelve = (1..12).map { i ->
            ChatAttachment(fileName = "img_$i.jpg", mimeType = "image/jpeg", base64Data = "AA", isImage = true)
        }
        vm.addAttachments(twelve)
        assertEquals(StudioCatalog.MAX_MEDIA_ATTACHMENTS, vm.uiState.value.pendingAttachments.size)

        vm.removeAttachment(0)
        assertEquals(9, vm.uiState.value.pendingAttachments.size)

        vm.setVideoProcessingMode(VideoProcessingMode.AGENTIC)
        assertEquals(VideoProcessingMode.AGENTIC, vm.uiState.value.preferences.videoProcessingMode)
    }

    @Test
    fun `chatHistoryImporter canonicalizes AI Studio URLs and strips Gradle build telemetry`() {
        assertEquals(
            "aistudio:prompts/abc123",
            ChatHistoryImporter.canonicalSourceKey("https://aistudio.google.com/prompts/abc123?showAssistant=true")
        )
        assertEquals(
            "aistudio:prompts/abc123",
            ChatHistoryImporter.canonicalSourceKey("https://aistudio.google.com/u/1/prompts/abc123")
        )
        assertEquals(
            "aistudio:apps/myApp99",
            ChatHistoryImporter.canonicalSourceKey("https://aistudio.google.com/apps/drive/myApp99")
        )
        assertNull(ChatHistoryImporter.canonicalSourceKey("https://aistudio.google.com/prompts/new_chat"))
        assertNull(ChatHistoryImporter.canonicalSourceKey("https://aistudio.google.com/apikey"))
        assertNull(ChatHistoryImporter.canonicalSourceKey("https://aistudio.google.com/apps"))
        assertTrue(ChatHistoryImporter.isSyncableAiStudioChatUrl("https://aistudio.google.com/prompts/abc123"))
        assertFalse(ChatHistoryImporter.isSyncableAiStudioChatUrl("https://aistudio.google.com/prompts/new_chat"))

        val buildSpamJson = """
            {
              "url": "https://aistudio.google.com/apps/drive/myApp99",
              "title": "ArenaChatScreen",
              "messages": [
                {"role": "user", "text": "> Task: app:mergeDebugJniLibFolders UP-TO-DATE"},
                {"role": "model", "text": "> Task: app:processDebugMainManifest UP-TO-DATE"},
                {"role": "user", "text": "BUILD SUCCESSFUL in 1s"},
                {"role": "model", "text": "Configuration cache entry reused."},
                {"role": "user", "text": "Render End"},
                {"role": "model", "text": "Environment variables updated. Dev server not running."},
                {"role": "user", "text": "step_375_media_0.jpg"}
              ]
            }
        """.trimIndent()
        assertTrue(ChatHistoryImporter.parseAll(buildSpamJson).isEmpty())

        val spamTranscript = """
            > Task: app:compileDebugKotlin UP-TO-DATE
            38 actionable tasks: 38 up-to-date
            BUILD SUCCESSFUL in 1s
            Checkpoint
        """.trimIndent()
        assertNull(ChatHistoryImporter.parse(spamTranscript))
    }

    @Test
    fun `viewModel upserts visited AI Studio chat in-place without duplicates and repository preserves sourceUrl`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)
        val chatUrl = "https://aistudio.google.com/prompts/chat_42"

        val initialPayload = """
            {
              "url": "$chatUrl",
              "title": "Архитектура Android",
              "messages": [
                {"role": "user", "text": "Как устроен ViewModel?"},
                {"role": "model", "text": "ViewModel переживает смену конфигурации."}
              ]
            }
        """.trimIndent()

        val firstSession = vm.upsertSyncedWebSession(
            rawContent = initialPayload,
            preferredTitle = "Архитектура Android",
            sourceUrl = chatUrl,
            switchToSession = true
        )
        assertNotNull(firstSession)
        assertEquals(chatUrl, firstSession!!.sourceUrl)
        assertEquals(2, vm.uiState.value.chatMessages.size)
        assertEquals(1, vm.uiState.value.chatSessions.count { it.id == firstSession.id })

        val updatedPayload = """
            {
              "url": "https://aistudio.google.com/u/0/prompts/chat_42?usp=sharing",
              "title": "Архитектура Android",
              "messages": [
                {"role": "user", "text": "Как устроен ViewModel?"},
                {"role": "model", "text": "ViewModel переживает смену конфигурации."},
                {"role": "user", "text": "А как добавить StateFlow?"},
                {"role": "model", "text": "Используйте MutableStateFlow и asStateFlow()."}
              ]
            }
        """.trimIndent()

        val updatedSession = vm.upsertSyncedWebSession(
            rawContent = updatedPayload,
            preferredTitle = "Архитектура Android",
            sourceUrl = "https://aistudio.google.com/u/0/prompts/chat_42?usp=sharing",
            switchToSession = false
        )
        assertNotNull(updatedSession)
        assertEquals(firstSession.id, updatedSession!!.id)
        assertEquals(4, updatedSession.messages.size)
        assertEquals(1, vm.uiState.value.chatSessions.count { ChatHistoryImporter.canonicalSourceKey(it.sourceUrl) == "aistudio:prompts/chat_42" })
        // Active chat messages also updated in-place
        assertEquals(4, vm.uiState.value.chatMessages.size)

        val encoded = ChatHistoryRepository.encodeSessionsJson(vm.uiState.value.chatSessions)
        val decoded = ChatHistoryRepository.decodeSessionsJson(encoded)
        val persisted = decoded.first { it.id == firstSession.id }
        assertNotNull(persisted.sourceUrl)
        assertEquals(4, persisted.messages.size)
    }

    @Test
    fun `taskAgentProtocol parses commander plan, browser action, and commander review from fenced JSON`() {
        val planRaw = """
            ```json
            {
              "planSummary": "Открою сайт и найду цену подписки",
              "subgoal": "Перейти на example.com/pricing",
              "startUrl": "https://example.com/pricing",
              "needsHumanFirst": false,
              "humanReason": null
            }
            ```
        """.trimIndent()
        val plan = TaskAgentProtocol.parseCommanderPlan(planRaw, thoughtText = "Планирую")
        assertEquals("Открою сайт и найду цену подписки", plan.planSummary)
        assertEquals("Перейти на example.com/pricing", plan.subgoal)
        assertEquals("https://example.com/pricing", plan.startUrl)
        assertFalse(plan.needsHumanFirst)
        assertNull(plan.humanReason)

        val typeActionRaw = """
            {
              "thought": "Ввожу запрос в поле поиска",
              "action": "type",
              "elementId": 4,
              "text": "gemini 4",
              "submit": true
            }
        """.trimIndent()
        val typeAction = TaskAgentProtocol.parseBrowserAction(typeActionRaw)
        assertEquals("type", typeAction.action)
        assertEquals(4, typeAction.elementId)
        assertEquals("gemini 4", typeAction.text)
        assertTrue(typeAction.submit)

        val humanAction = TaskAgentProtocol.parseBrowserAction(
            """{"action": "need_human", "reason": "Введите код 2FA"}"""
        )
        assertEquals("need_human", humanAction.action)
        assertEquals("Введите код 2FA", humanAction.reason)

        val review = TaskAgentProtocol.parseCommanderReview(
            """{"status": "complete", "finalAnswer": "Готово: тариф Pro стоит $20."}"""
        )
        assertEquals("complete", review.status)
        assertEquals("Готово: тариф Pro стоит $20.", review.finalAnswer)
    }

    @Test
    fun `taskAgentProtocol parseCookieAssignments parses JSON arrays and Cookie header strings cleanly`() {
        val jsonCookies = """
            [
              {"name": "session_id", "value": "xyz123", "path": "/app", "secure": true},
              {"name": "theme", "value": "dark"}
            ]
        """.trimIndent()
        val parsedJson = TaskAgentProtocol.parseCookieAssignments(jsonCookies)
        assertEquals(2, parsedJson.size)
        assertEquals("session_id=xyz123; Path=/app; Secure", parsedJson[0])
        assertEquals("theme=dark; Path=/", parsedJson[1])

        val headerCookies = "cf_clearance=abc; Path=/; HttpOnly; Secure; auth_token=tok999"
        val parsedHeader = TaskAgentProtocol.parseCookieAssignments(headerCookies)
        assertEquals(2, parsedHeader.size)
        assertEquals("cf_clearance=abc; Path=/", parsedHeader[0])
        assertEquals("auth_token=tok999; Path=/", parsedHeader[1])
    }

    @Test
    fun `geminiApiClient builds multimodal structured step payload with screenshot and JSON mimeType`() {
        val payload = GeminiApiClient.buildStructuredStepPayload(
            promptText = "Нажми кнопку Войти",
            systemInstruction = TaskAgentProtocol.EXECUTOR_SYSTEM_INSTRUCTION,
            thinkingLevel = ThinkingLevel.MEDIUM,
            screenshotJpegBase64 = "ZmFrZV9qcGVn",
            includeThoughts = true,
            expectJson = true
        )

        val parts = payload
            .getJSONArray("contents")
            .getJSONObject(0)
            .getJSONArray("parts")
        assertEquals(2, parts.length())
        val inline = parts.getJSONObject(0).getJSONObject("inlineData")
        assertEquals("image/jpeg", inline.getString("mimeType"))
        assertEquals("ZmFrZV9qcGVn", inline.getString("data"))

        val genConfig = payload.getJSONObject("generationConfig")
        assertEquals("application/json", genConfig.getString("responseMimeType"))
        val thinkingConfig = genConfig.getJSONObject("thinkingConfig")
        assertEquals(ThinkingLevel.MEDIUM.apiValue, thinkingConfig.getString("thinkingLevel"))
        assertTrue(thinkingConfig.getBoolean("includeThoughts"))
        assertTrue(payload.has("systemInstruction"))
        assertFalse(payload.has("tools"))
    }

    @Test
    fun `viewModel configures Task mode thinking levels dynamically and browser takeover state`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        val defaults = vm.uiState.value.taskAgentState
        assertEquals(TaskEngineProfile.HYDROGEN_ARENA_HAIKU, defaults.engineProfile)
        assertEquals("gemini-4-hydrogen", defaults.commanderModelId)
        assertEquals(ThinkingLevel.HIGH, defaults.commanderThinking)
        assertEquals("claude-haiku-high", defaults.executorModelId)
        assertEquals(ThinkingLevel.HIGH, defaults.executorThinking)
        assertEquals("Slot-1", TaskPoolSlot.LOW_1.label)
        assertEquals("Slot-2", TaskPoolSlot.LOW_2.label)
        assertEquals(TaskAgentPhase.IDLE, defaults.phase)
        assertFalse(defaults.isBrowserVisible)

        vm.setThinkingLevel(ThinkingLevel.LOW)
        assertEquals(ThinkingLevel.HIGH, vm.uiState.value.taskAgentState.commanderThinking)
        assertEquals(ThinkingLevel.HIGH, vm.uiState.value.taskAgentState.executorThinking)

        vm.setThinkingLevel(ThinkingLevel.MEDIUM)
        assertEquals(ThinkingLevel.HIGH, vm.uiState.value.taskAgentState.commanderThinking)
        assertEquals(ThinkingLevel.HIGH, vm.uiState.value.taskAgentState.executorThinking)

        vm.setThinkingLevel(ThinkingLevel.XHIGH)
        assertEquals(ThinkingLevel.XHIGH, vm.uiState.value.taskAgentState.commanderThinking)
        assertEquals(ThinkingLevel.HIGH, vm.uiState.value.taskAgentState.executorThinking)

        // Direct API fallback also enforces Hydrogen High (or XHigh) + High executor
        assertEquals(
            ThinkingLevel.XHIGH to ThinkingLevel.HIGH,
            vm.resolveTaskThinkingLevels(ThinkingLevel.XHIGH, usePlayground = false)
        )

        vm.setThinkingLevel(ThinkingLevel.HIGH)
        vm.setTaskModeEnabled(true)
        assertTrue(vm.uiState.value.preferences.taskModeEnabled)
        assertTrue(vm.uiState.value.taskAgentState.hasActiveBrowserSession)

        vm.openTaskBrowser()
        assertTrue(vm.uiState.value.taskAgentState.isBrowserVisible)

        vm.onTaskBrowserUrlOrTitleChanged("https://github.com/login", "Sign in to GitHub")
        assertEquals("https://github.com/login", vm.uiState.value.taskAgentState.currentUrl)
        assertEquals("Sign in to GitHub", vm.uiState.value.taskAgentState.pageTitle)

        vm.closeTaskBrowser()
        assertFalse(vm.uiState.value.taskAgentState.isBrowserVisible)

        vm.pauseTaskAgent()
        assertTrue(vm.uiState.value.taskAgentState.isBrowserVisible)

        vm.stopTaskAgent()
        assertFalse(vm.uiState.value.taskAgentState.isBrowserVisible)

        vm.dismissTaskCard()
        assertEquals(TaskAgentPhase.IDLE, vm.uiState.value.taskAgentState.phase)
    }

    @Test
    fun `taskPlaygroundPoolController alternates Low-1 and Low-2 slots and tracks readiness flags`() {
        assertEquals(TaskPoolSlot.LOW_2, TaskPoolSlot.LOW_1.otherLow())
        assertEquals(TaskPoolSlot.LOW_1, TaskPoolSlot.LOW_2.otherLow())

        val poolController = TaskPlaygroundPoolController()

        val allReady = TaskPoolState(
            mainStatus = PoolSlotStatus.READY,
            low1Status = PoolSlotStatus.READY,
            low2Status = PoolSlotStatus.READY,
            activeLowSlot = TaskPoolSlot.LOW_1
        )
        assertEquals(3, allReady.readyCount)
        assertTrue(allReady.isMainReady)
        assertTrue(allReady.isAnyLowReady)
        assertFalse(allReady.needsLogin)
        assertEquals(TaskPoolSlot.LOW_1, poolController.selectCandidateLowSlot(allReady))

        // While Low-1 is resetting (LOADING) after finishing a step, orchestrator selects preloaded Low-2
        val pingPongToTwo = allReady.copy(
            low1Status = PoolSlotStatus.LOADING,
            low2Status = PoolSlotStatus.READY,
            activeLowSlot = TaskPoolSlot.LOW_2
        )
        assertEquals(TaskPoolSlot.LOW_2, poolController.selectCandidateLowSlot(pingPongToTwo))

        // If preferred slot is BUSY or LOADING, falls back immediately to ready alternate
        val fallbackToLow1 = TaskPoolState(
            mainStatus = PoolSlotStatus.READY,
            low1Status = PoolSlotStatus.READY,
            low2Status = PoolSlotStatus.BUSY,
            activeLowSlot = TaskPoolSlot.LOW_2
        )
        assertEquals(TaskPoolSlot.LOW_1, poolController.selectCandidateLowSlot(fallbackToLow1))

        val loginRequired = allReady.copy(low2Status = PoolSlotStatus.LOGIN_REQUIRED)
        assertTrue(loginRequired.needsLogin)
    }

    @Test
    fun `selectTab across all 4 top sections and workspace switches closes Task browser`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        for (tab in StudioTab.entries) {
            vm.openTaskBrowser()
            assertTrue(vm.uiState.value.taskAgentState.isBrowserVisible)

            vm.selectTab(tab)
            assertEquals(tab, vm.uiState.value.activeTab)
            assertFalse(vm.uiState.value.taskAgentState.isBrowserVisible)
        }

        vm.openTaskBrowser()
        assertTrue(vm.uiState.value.taskAgentState.isBrowserVisible)
        vm.switchWorkspaceMode(StudioWorkspaceMode.WEB_STUDIO)
        assertFalse(vm.uiState.value.taskAgentState.isBrowserVisible)
    }

    @Test
    fun `taskBrowserController tries VPN first with 5s timeout then switches to Direct on error or host cache`() {
        assertEquals(5_000L, TaskBrowserController.VPN_TIMEOUT_MS)
        val controller = TaskBrowserController()
        controller.restoreDefaultVpnRoute()
        assertEquals(TaskRouteMode.VPN, controller.routeState.value.mode)

        // Start a navigation in VPN mode
        controller.prepareNavigationAttempt("https://blocked-by-vpn.example.ru/login", forceFreshMode = true)
        assertEquals(TaskRouteMode.VPN, controller.routeState.value.mode)

        // Main-frame timeout/network failure triggers Direct fallback and caches host
        controller.onMainFrameNetworkError(
            url = "https://blocked-by-vpn.example.ru/login",
            errorCode = android.webkit.WebViewClient.ERROR_TIMEOUT,
            description = "net::ERR_TIMED_OUT"
        )
        assertEquals(TaskRouteMode.DIRECT, controller.routeState.value.mode)
        assertTrue(controller.routeState.value.isFallbackAttempt)

        // Different host starts in VPN again
        controller.prepareNavigationAttempt("https://google.com", forceFreshMode = true)
        assertEquals(TaskRouteMode.VPN, controller.routeState.value.mode)

        // Previously failed host immediately uses Direct
        controller.prepareNavigationAttempt("https://blocked-by-vpn.example.ru/profile", forceFreshMode = true)
        assertEquals(TaskRouteMode.DIRECT, controller.routeState.value.mode)

        controller.restoreDefaultVpnRoute()
        assertEquals(TaskRouteMode.VPN, controller.routeState.value.mode)
    }

    @Test
    fun `geminiApiClient injects responseMimeType and responseSchema when structuredOutput is enabled`() {
        val payload = GeminiApiClient.buildRequestPayload(
            history = emptyList(),
            latestUserText = "Разбери задачу",
            latestAttachments = emptyList(),
            systemInstruction = "",
            structuredOutputEnabled = true,
            structuredOutputSchemaJson = StudioCatalog.DEFAULT_STRUCTURED_SCHEMA_JSON
        )
        val genConfig = payload.getJSONObject("generationConfig")
        assertEquals("application/json", genConfig.getString("responseMimeType"))
        assertTrue(genConfig.has("responseSchema"))
        assertEquals("OBJECT", genConfig.getJSONObject("responseSchema").getString("type"))

        val stepPayload = GeminiApiClient.buildStructuredStepPayload(
            promptText = "План",
            systemInstruction = TaskAgentProtocol.COMMANDER_SYSTEM_INSTRUCTION,
            thinkingLevel = ThinkingLevel.HIGH,
            expectJson = true,
            responseSchemaJson = TaskAgentProtocol.COMMANDER_PLAN_SCHEMA_JSON
        )
        val stepGenConfig = stepPayload.getJSONObject("generationConfig")
        assertEquals("application/json", stepGenConfig.getString("responseMimeType"))
        assertTrue(stepGenConfig.has("responseSchema"))
        val props = stepGenConfig.getJSONObject("responseSchema").getJSONObject("properties")
        assertTrue(props.has("planSummary"))
        assertTrue(props.has("startUrl"))
    }

    @Test
    fun `playgroundWebBridge parses readiness, send result, and streamed thoughts snapshot cleanly`() {
        val ready = PlaygroundWebBridge.parseReadinessJson(
            """"{\"status\":\"READY\",\"url\":\"https://aistudio.google.com/prompts/new_chat\",\"turnCount\":2}""""
        )
        assertEquals(PlaygroundStatus.READY, ready.status)
        assertEquals(2, ready.turnCount)

        val login = PlaygroundWebBridge.parseReadinessJson(
            """{"status":"LOGIN_REQUIRED","url":"https://accounts.google.com/ServiceLogin","turnCount":0}"""
        )
        assertEquals(PlaygroundStatus.LOGIN_REQUIRED, login.status)

        val sendRes = PlaygroundWebBridge.parseSendResultJson(
            """{"sent":true,"status":"SENT","beforeTurnCount":4}"""
        )
        assertTrue(sendRes.sent)
        assertEquals("SENT", sendRes.status)
        assertEquals(4, sendRes.beforeTurnCount)

        val snap = PlaygroundWebBridge.parsePollSnapshotJson(
            """{
              "status":"STREAMING",
              "thoughtText":"Сначала проверю формулу.",
              "answerText":"Готовый ответ",
              "isGenerating":true,
              "turnCount":6,
              "chatUrl":"https://aistudio.google.com/prompts/abc",
              "sources":[
                {"title":"fandom.com","url":"https://hollowknight.fandom.com/"},
                {"title":"fandom.com","url":"https://hollowknight.fandom.com/"},
                {"title":"Docs","url":"https://ai.google.dev/"}
              ]
            }""".trimIndent()
        )
        assertEquals("STREAMING", snap.status)
        assertEquals("Сначала проверю формулу.", snap.thoughtText)
        assertEquals("Готовый ответ", snap.answerText)
        assertTrue(snap.isGenerating)
        assertEquals(2, snap.sources.size)
        assertEquals("https://hollowknight.fandom.com/", snap.sources[0].url)
        assertEquals("https://ai.google.dev/", snap.sources[1].url)
    }

    @Test
    fun `taskAgentProtocol schemas are valid JSON objects and ViewModel hides Task mode unless experimental enabled`() {
        listOf(
            StudioCatalog.DEFAULT_STRUCTURED_SCHEMA_JSON,
            StudioCatalog.TASK_ACTION_SCHEMA_JSON,
            TaskAgentProtocol.COMMANDER_PLAN_SCHEMA_JSON,
            TaskAgentProtocol.EXECUTOR_ACTION_SCHEMA_JSON,
            TaskAgentProtocol.COMMANDER_REVIEW_SCHEMA_JSON
        ).forEach { schema ->
            val obj = JSONObject(schema)
            assertEquals("OBJECT", obj.getString("type"))
            assertTrue(obj.has("properties"))
        }

        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)
        assertTrue(vm.uiState.value.preferences.usePlaygroundBridge)
        assertTrue(vm.uiState.value.preferences.showTaskModeExperimental)
        assertNull(vm.uiState.value.taskAgentState.plannerChatUrl)

        vm.setTaskModeEnabled(true)
        assertTrue(vm.uiState.value.preferences.taskModeEnabled)

        vm.setShowTaskModeExperimental(false)
        assertFalse(vm.uiState.value.preferences.showTaskModeExperimental)
        assertFalse(vm.uiState.value.preferences.taskModeEnabled)

        vm.setShowTaskModeExperimental(true)
        assertTrue(vm.uiState.value.preferences.showTaskModeExperimental)

        vm.setStructuredOutputEnabled(true)
        vm.setStructuredOutputSchemaJson(StudioCatalog.TASK_ACTION_SCHEMA_JSON)
        assertTrue(vm.uiState.value.preferences.structuredOutputEnabled)
        assertTrue(vm.uiState.value.preferences.structuredOutputSchemaJson.contains("action"))
    }

    @Test
    fun `chatHistoryImporter strips AI Studio inline role timestamps and StudioViewModel skips internal Task protocol sync`() {
        val messyTranscript = """
            User 1:46 PMПривет, помоги с алгеброй
            Model • 11:33 AM
            11:33 AM
            Конечно! Разберём шаг за шагом.
        """.trimIndent()
        val parsed = ChatHistoryImporter.parse(messyTranscript)
        assertNotNull(parsed)
        val msgs = parsed!!.session.messages
        assertEquals(2, msgs.size)
        assertEquals(ChatRole.USER, msgs[0].role)
        assertEquals("Привет, помоги с алгеброй", msgs[0].text)
        assertEquals(ChatRole.MODEL, msgs[1].role)
        assertEquals("Конечно! Разберём шаг за шагом.", msgs[1].text)
        assertFalse(ChatHistoryImporter.isInternalTaskProtocolSession(msgs))

        val internalTaskRaw = """
            User 1:46 PMЗадача пользователя:найди всю инфу о SPTS
            Текущее состояние отдельного браузера:URL: chrome-error://chromewebdata/
            Сформируй начальный план в JSON:{"planSummary":"..."}
            Model 1:46 PM{"planSummary":"План"}
        """.trimIndent()
        val parsedTask = ChatHistoryImporter.parse(internalTaskRaw)
        assertNotNull(parsedTask)
        assertTrue(ChatHistoryImporter.isInternalTaskProtocolSession(parsedTask!!.session.messages))

        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)
        val initialSessionCount = vm.uiState.value.chatSessions.size

        // Background auto-sync ignores internal Task orchestrator prompts
        val ignored = vm.upsertSyncedWebSession(
            rawContent = internalTaskRaw,
            preferredTitle = "Task Run",
            sourceUrl = "https://aistudio.google.com/prompts/internal_task_99",
            switchToSession = false
        )
        assertNull(ignored)
        assertEquals(initialSessionCount, vm.uiState.value.chatSessions.size)

        // Regular AI Studio conversation auto-syncs cleanly with timestamps stripped
        val synced = vm.upsertSyncedWebSession(
            rawContent = messyTranscript,
            preferredTitle = "Алгебра",
            sourceUrl = "https://aistudio.google.com/prompts/regular_chat_42",
            switchToSession = false
        )
        assertNotNull(synced)
        assertEquals("Привет, помоги с алгеброй", synced!!.messages.first().text)
        assertTrue(vm.uiState.value.chatSessions.any { it.id == synced.id })
    }

    @Test
    fun `taskBrowserController filters chrome error URLs, ignores trailing slash diffs, and preserves URL on route toggle`() {
        val controller = TaskBrowserController()
        controller.restoreDefaultVpnRoute()

        assertTrue(controller.isErrorUrl("chrome-error://chromewebdata/"))
        assertTrue(controller.isErrorUrl("data:text/html,chromewebdata"))
        assertFalse(controller.isErrorUrl("https://school.mos.ru/"))

        assertTrue(
            TaskBrowserController.urlsMatchIgnoringSlash(
                "https://school.mos.ru",
                "https://school.mos.ru/"
            )
        )
        assertFalse(
            TaskBrowserController.urlsMatchIgnoringSlash(
                "https://school.mos.ru/login",
                "https://school.mos.ru/"
            )
        )

        assertTrue(
            TaskBrowserController.isVpnRelevantError(
                android.webkit.WebViewClient.ERROR_UNKNOWN,
                "net::ERR_EMPTY_RESPONSE"
            )
        )
        assertTrue(
            TaskBrowserController.isVpnRelevantError(
                android.webkit.WebViewClient.ERROR_UNKNOWN,
                "net::ERR_QUIC_PROTOCOL_ERROR"
            )
        )

        // Manual VPN -> DIRECT toggle with user-entered URL in bar preserves school.mos.ru instead of resetting to google.com
        controller.toggleRouteModeAndReload("school.mos.ru")
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(TaskRouteMode.DIRECT, controller.routeState.value.mode)

        // Ensure chrome-error URL does not trigger a spurious redirect or crash onPageStarted
        controller.onPageStarted("chrome-error://chromewebdata/")
        assertEquals(TaskRouteMode.DIRECT, controller.routeState.value.mode)

        // Manual toggle back DIRECT -> VPN
        controller.toggleRouteModeAndReload("school.mos.ru")
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(TaskRouteMode.VPN, controller.routeState.value.mode)
    }

    @Test
    fun `taskAgentProtocol recovers truncated JSON without leaking raw JSON into finalAnswer`() {
        val truncatedReview = """
            "nextSubgoal": "Перейди на https://school.mos.ru/ (
            "reason": null,
        """.trimIndent()
        val review = TaskAgentProtocol.parseCommanderReview(truncatedReview)
        assertEquals("continue", review.status)
        assertNull(review.finalAnswer)
        assertTrue(TaskAgentProtocol.looksLikeRawJson(truncatedReview))
        assertTrue(TaskAgentProtocol.looksLikeIncompleteJson("""{"status": "continue", "nextSubgoal": "Открыть"""))

        val truncatedAction = """{"thought": "Пытаюсь нажать на ссылку", "extra": "abc"""
        val parsedAction = TaskAgentProtocol.parseBrowserAction(truncatedAction)
        assertEquals("malformed_retry", parsedAction.action)
    }

    @Test
    fun `taskAgentProtocol detectSensitivePurchaseAction intercepts payment and order buttons while allowing safe clicks`() {
        val snapshot = DomSnapshot(
            url = "https://shop.example.ru/checkout",
            title = "Оформление заказа",
            elements = listOf(
                DomElementInfo(0, "button", "button", "submit", "Оплатить заказ 1490 ₽", "", "", 500, 750),
                DomElementInfo(1, "button", "button", "button", "Домашние задания", "", "", 300, 200),
                DomElementInfo(2, "button", "button", "submit", "Place Order", "", "", 500, 820)
            )
        )

        val payClick = BrowserActionResponse(thought = "Нажимаю оплату", action = "click", elementId = 0)
        val interceptedPay = TaskAgentProtocol.detectSensitivePurchaseAction(payClick, snapshot)
        assertNotNull(interceptedPay)
        assertEquals("Оплатить заказ 1490 ₽", interceptedPay!!.pendingAction.let { snapshot.elements[0].label })

        val placeOrderClick = BrowserActionResponse(thought = "Submitting", action = "click", elementId = 2)
        assertNotNull(TaskAgentProtocol.detectSensitivePurchaseAction(placeOrderClick, snapshot))

        val explicitConfirm = BrowserActionResponse(
            thought = "Нужно подтвердить покупку",
            action = "confirm_action",
            elementId = 0,
            confirmationTitle = "Оплата курса",
            confirmationDetails = "Списание 1490 ₽"
        )
        val interceptedExplicit = TaskAgentProtocol.detectSensitivePurchaseAction(explicitConfirm, snapshot)
        assertNotNull(interceptedExplicit)
        assertEquals("click", interceptedExplicit!!.pendingAction.action)
        assertEquals("Оплата курса", interceptedExplicit.title)

        val safeClick = BrowserActionResponse(thought = "Открываю раздел ДЗ", action = "click", elementId = 1)
        assertNull(TaskAgentProtocol.detectSensitivePurchaseAction(safeClick, snapshot))
    }

    @Test
    fun `viewModel toggles task card minimized state and resets cleanly on new chat`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        assertFalse(vm.uiState.value.taskAgentState.isCardMinimized)
        vm.toggleTaskCardMinimized()
        assertTrue(vm.uiState.value.taskAgentState.isCardMinimized)
        vm.toggleTaskCardMinimized()
        assertFalse(vm.uiState.value.taskAgentState.isCardMinimized)

        vm.toggleTaskCardMinimized()
        assertTrue(vm.uiState.value.taskAgentState.isCardMinimized)
        vm.startNewChat()
        assertFalse(vm.uiState.value.taskAgentState.isCardMinimized)
        assertNull(vm.uiState.value.taskAgentState.pendingConfirmation)
    }

    @Test
    fun `rawMode import preserves raw text, leading preamble, and unrecognized json verbatim`() {
        val rawStory = """
            Предисловие без префикса роли
            11:34 AM
            User: Проверь raw JSON: {"foo":"bar"}
            Model:
            14:02
            run `npm run dev`
            ```json
            {"raw": true}
            ```
        """.trimIndent()

        val importedRaw = ChatHistoryImporter.parseAll(
            rawContent = rawStory,
            preferredTitle = "Raw диалог",
            fallbackModelId = "gemini-4-hydrogen",
            rawMode = true
        )
        assertEquals(1, importedRaw.size)
        val messages = importedRaw.first().session.messages
        assertEquals(3, messages.size)
        assertEquals(ChatRole.USER, messages[0].role)
        assertTrue(messages[0].text.contains("Предисловие без префикса роли"))
        assertTrue(messages[0].text.contains("11:34 AM"))
        assertEquals(ChatRole.USER, messages[1].role)
        assertTrue(messages[1].text.contains("{\"foo\":\"bar\"}"))
        assertEquals(ChatRole.MODEL, messages[2].role)
        assertTrue(messages[2].text.contains("14:02"))
        assertTrue(messages[2].text.contains("run `npm run dev`"))

        val unrecognizedJson = """{"custom_payload": [1, 2, 3], "mode": "raw"}"""
        assertTrue(ChatHistoryImporter.parseAll(unrecognizedJson, rawMode = false).isEmpty())

        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)
        val rawSessions = vm.importAllStoriesOrHistory(
            rawContent = unrecognizedJson,
            preferredTitle = "Сырой JSON",
            rawMode = true
        )
        assertEquals(1, rawSessions.size)
        assertEquals(1, rawSessions.first().messages.size)
        assertEquals(unrecognizedJson, rawSessions.first().messages.first().text)
    }

    @Test
    fun `switching to web studio or opening ai studio url strips temporary chat parameter`() {
        assertEquals(
            "https://aistudio.google.com/prompts/new_chat",
            PlaygroundWebBridge.stripTemporaryChatParam("https://aistudio.google.com/prompts/new_chat?temporary=true")
        )
        assertEquals(
            "https://aistudio.google.com/prompts/123?model=gemini-4-hydrogen",
            PlaygroundWebBridge.stripTemporaryChatParam("https://aistudio.google.com/prompts/123?temporary=true&model=gemini-4-hydrogen")
        )

        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        vm.switchWorkspaceMode(
            StudioWorkspaceMode.WEB_STUDIO,
            "https://aistudio.google.com/prompts/new_chat?temporary=true"
        )
        assertEquals(StudioWorkspaceMode.WEB_STUDIO, vm.uiState.value.activeWorkspaceMode)
        assertEquals("https://aistudio.google.com/prompts/new_chat", vm.uiState.value.currentUrl)

        vm.openUrl("https://aistudio.google.com/prompts/abc?temporary=true&usp=sharing")
        assertEquals(StudioWorkspaceMode.WEB_STUDIO, vm.uiState.value.activeWorkspaceMode)
        assertEquals("https://aistudio.google.com/prompts/abc?usp=sharing", vm.uiState.value.currentUrl)
    }

    @Test
    fun `webGroundingEngine extracts urls, cleans queries, parses search results, and strips html noise`() {
        val urls = WebGroundingEngine.extractUrls(
            "Почитай https://example.com/article?id=1, и ещё (https://docs.test.org/guide)!"
        )
        assertEquals(listOf("https://example.com/article?id=1", "https://docs.test.org/guide"), urls)

        assertTrue(WebGroundingEngine.shouldRunWebSearch("найди всю инфу о SPTS (roblox)(все механики, обновления...)"))
        assertFalse(WebGroundingEngine.shouldRunWebSearch("привет"))
        assertEquals(
            "SPTS (roblox)(все механики, обновления...)",
            WebGroundingEngine.cleanSearchQuery("найди всю инфу о SPTS (roblox)(все механики, обновления...)")
        )

        assertEquals(
            "https://roblox.fandom.com/wiki/SPTS",
            WebGroundingEngine.unwrapDuckDuckGoHref("//duckduckgo.com/l/?uddg=https%3A%2F%2Froblox.fandom.com%2Fwiki%2FSPTS&rut=abc")
        )

        val ddgHtml = """
            <div class="result">
              <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Froblox.fandom.com%2Fwiki%2FSPTS&amp;rut=1">SPTS Wiki | Fandom</a>
              <a class="result__snippet">All stats, fusions and updates in SPTS.</a>
            </div>
        """.trimIndent()
        val ddgHits = WebGroundingEngine.parseDuckDuckGoResults(ddgHtml)
        assertEquals(1, ddgHits.size)
        assertEquals("SPTS Wiki | Fandom", ddgHits.first().title)
        assertEquals("https://roblox.fandom.com/wiki/SPTS", ddgHits.first().url)
        assertTrue(ddgHits.first().snippet.contains("All stats"))

        val bingHtml = """
            <ol id="b_results">
              <li class="b_algo">
                <h2><a href="https://spts.example.com/updates">SPTS Changelog</a></h2>
                <p>Update 14 added new zones.</p>
              </li>
            </ol>
        """.trimIndent()
        val bingHits = WebGroundingEngine.parseBingResults(bingHtml)
        assertEquals(1, bingHits.size)
        assertEquals("https://spts.example.com/updates", bingHits.first().url)

        val pageHtml = """
            <html>
              <head><title>SPTS Mechanics &amp; Stats</title><style>.hidden{}</style><script>alert(1)</script></head>
              <body>
                <nav>Home | About</nav>
                <article><h1>Fist Strength</h1><p>Train at the crystal &amp; unlock multipliers.</p></article>
                <footer>Copyright 2026</footer>
              </body>
            </html>
        """.trimIndent()
        val parsed = WebGroundingEngine.extractReadablePage(pageHtml, "https://roblox.fandom.com/wiki/SPTS")
        assertEquals("SPTS Mechanics & Stats", parsed.title)
        assertTrue(parsed.text.contains("Fist Strength"))
        assertTrue(parsed.text.contains("Train at the crystal & unlock multipliers."))
        assertFalse(parsed.text.contains("alert(1)"))
        assertFalse(parsed.text.contains("Home | About"))
        assertFalse(parsed.text.contains("Copyright 2026"))
    }

    @Test
    fun `playgroundWebBridge parses upload probe json and viewModel queues send while media is uploading`() {
        val probe = PlaygroundWebBridge.parseUploadProbeJson(
            """{"status":"UPLOADING","chipCount":2,"spinnerCount":1,"runEnabled":false}"""
        )
        assertEquals("UPLOADING", probe.status)
        assertEquals(2, probe.chipCount)
        assertEquals(1, probe.spinnerCount)
        assertFalse(probe.runEnabled)

        val readyProbe = PlaygroundWebBridge.parseUploadProbeJson(
            """{"status":"READY","chipCount":2,"spinnerCount":0,"runEnabled":true}"""
        )
        assertEquals("READY", readyProbe.status)
        assertTrue(readyProbe.runEnabled)

        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)
        vm.setUsePlaygroundBridge(true)

        val videoAtt = ChatAttachment(
            fileName = "clip.mp4",
            mimeType = "video/mp4",
            base64Data = "AAAA",
            isVideo = true,
            sizeBytes = 4096L
        )
        vm.addAttachments(listOf(videoAtt))
        assertEquals(1, vm.uiState.value.pendingAttachments.size)
        assertEquals(AttachmentUploadStatus.UPLOADING, vm.uiState.value.pendingAttachments.first().uploadStatus)

        vm.updateComposerText("Что на этом видео?")
        vm.sendGeminiMessage()

        assertTrue(vm.uiState.value.pendingAttachments.isEmpty())
        assertTrue(vm.uiState.value.isStreaming)
        assertEquals(2, vm.uiState.value.chatMessages.size)
        assertEquals(
            app.getString(R.string.attachments_queued_send_notice),
            vm.uiState.value.statusNotice
        )

        vm.stopStreaming()
    }

    @Test
    fun `taskAgentProtocol parses timer and additional browser actions with safe clamping`() {
        val timerAction = TaskAgentProtocol.parseBrowserAction(
            """{"thought":"Жду таймер генерации","action":"timer","seconds":45,"reason":"Ожидание отчёта"}"""
        )
        assertEquals("timer", timerAction.action)
        assertEquals(45, timerAction.seconds)
        assertEquals("Ожидание отчёта", timerAction.reason)

        val clampedTimer = TaskAgentProtocol.parseBrowserAction(
            """{"action":"timer","seconds":999,"reason":"Очень долгий таймер"}"""
        )
        assertEquals("timer", clampedTimer.action)
        assertEquals(120, clampedTimer.seconds)

        val clampedWait = TaskAgentProtocol.parseBrowserAction(
            """{"action":"wait","seconds":50}"""
        )
        assertEquals("wait", clampedWait.action)
        assertEquals(10, clampedWait.seconds)

        val pressKeyAction = TaskAgentProtocol.parseBrowserAction(
            """{"action":"press_key","elementId":2,"text":"Enter"}"""
        )
        assertEquals("press_key", pressKeyAction.action)
        assertEquals(2, pressKeyAction.elementId)
        assertEquals("Enter", pressKeyAction.text)

        val refreshAction = TaskAgentProtocol.parseBrowserAction("""{"action":"refresh"}""")
        assertEquals("refresh", refreshAction.action)

        val scrollTopAction = TaskAgentProtocol.parseBrowserAction("""{"action":"scroll_top"}""")
        assertEquals("scroll_top", scrollTopAction.action)

        val scrollBottomAction = TaskAgentProtocol.parseBrowserAction("""{"action":"scroll_bottom"}""")
        assertEquals("scroll_bottom", scrollBottomAction.action)

        val switchRouteAction = TaskAgentProtocol.parseBrowserAction(
            """{"action":"switch_route","direction":"direct"}"""
        )
        assertEquals("switch_route", switchRouteAction.action)
        assertEquals("direct", switchRouteAction.direction)
    }

    @Test
    fun `taskAgentProtocol detects safety image policy errors, validates URLs, and normalizes stage titles`() {
        assertTrue(
            TaskAgentProtocol.isImageSafetyPolicyError(
                "The input image conflicts with our safety policies. Please try again with a different image."
            )
        )
        assertFalse(TaskAgentProtocol.isImageSafetyPolicyError("Network timeout after 10s"))

        assertTrue(TaskAgentProtocol.isValidNavigationUrl("https://school.mos.ru/diary"))
        assertFalse(TaskAgentProtocol.isValidNavigationUrl("javascript:alert(1)"))
        assertFalse(TaskAgentProtocol.isValidNavigationUrl("data:text/html,evil"))
        assertFalse(TaskAgentProtocol.isValidNavigationUrl("about:blank"))

        assertEquals(
            "1. Открыть сайт и найти оценки",
            TaskAgentProtocol.buildStageTitle(1, "Этап 1: Открыть сайт и найти оценки")
        )
        assertEquals(
            "2. Проверить расписание",
            TaskAgentProtocol.buildStageTitle(2, "2: Проверить расписание")
        )
    }

    @Test
    fun `studioViewModel cold launch resets persisted taskModeEnabled and opens normal chat`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        assertFalse(vm.uiState.value.preferences.taskModeEnabled)
        assertEquals(StudioWorkspaceMode.GEMINI_APP, vm.uiState.value.activeWorkspaceMode)
        assertFalse(vm.uiState.value.hasOpenedWebStudio)
        assertFalse(vm.uiState.value.currentUrl.contains("temporary=true"))
        assertFalse(vm.uiState.value.initialUrl.contains("temporary=true"))

        val persistedWithTask = StudioPreferences(taskModeEnabled = true, showTaskModeExperimental = true)
        val coldNormalized = vm.resolveColdLaunchPreferences(persistedWithTask)
        assertFalse(coldNormalized.taskModeEnabled)
        assertTrue(coldNormalized.showTaskModeExperimental)
    }

    @Test
    fun `typography scales font sizes ~1_2x with generous line height and parseUploadProbeJson extracts safety errors`() {
        assertTrue(com.example.ui.theme.StudioTypography.bodyLarge.fontSize.value >= 18f)
        assertTrue(com.example.ui.theme.StudioTypography.bodyLarge.lineHeight.value >= 30f)
        assertTrue(com.example.ui.theme.StudioTypography.bodyMedium.fontSize.value >= 16f)

        val safetyProbe = PlaygroundWebBridge.parseUploadProbeJson(
            """{"status":"ERROR","chipCount":1,"spinnerCount":1,"runEnabled":false,"errorText":"The input image conflicts with our safety policies. Please try again with a different image."}"""
        )
        assertEquals("ERROR", safetyProbe.status)
        assertTrue(TaskAgentProtocol.isImageSafetyPolicyError(safetyProbe.errorText))

        val pollSnap = PlaygroundWebBridge.parsePollSnapshotJson(
            """{"status":"DONE","thoughtText":"Assessed Current State\n\nI'm focused on the input.","answerText":"На связи!","isGenerating":false,"turnCount":2}"""
        )
        assertEquals("DONE", pollSnap.status)
        assertFalse(pollSnap.isGenerating)
        assertTrue(pollSnap.thoughtText.contains("Assessed Current State"))
        assertEquals("На связи!", pollSnap.answerText)
    }

    @Test
    fun `rejectUnsafeImageAttachments removes violating image, preserves non-image files, and surfaces error`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        val badPhoto = ChatAttachment(
            id = "bad-img-1",
            fileName = "photo.jpg",
            mimeType = "image/jpeg",
            base64Data = "BBBB",
            isImage = true,
            sizeBytes = 1024L
        )
        val notesFile = ChatAttachment(
            id = "doc-1",
            fileName = "notes.txt",
            mimeType = "text/plain",
            base64Data = "SGVsbG8=",
            isImage = false,
            sizeBytes = 128L
        )
        vm.addAttachments(listOf(badPhoto, notesFile))
        assertEquals(2, vm.uiState.value.pendingAttachments.size)

        val errMsg = vm.rejectUnsafeImageAttachments(
            rejectedIds = setOf("bad-img-1", "doc-1"),
            errorText = "The input image conflicts with our safety policies. Please try again with a different image."
        )

        assertTrue(errMsg.contains("политики безопасности"))
        assertEquals(1, vm.uiState.value.pendingAttachments.size)
        assertEquals("doc-1", vm.uiState.value.pendingAttachments.first().id)
        assertEquals(errMsg, vm.uiState.value.attachmentError)

        vm.dismissAttachmentError()
        assertNull(vm.uiState.value.attachmentError)
    }

    @Test
    fun `webGroundingEngine skips web search for trivial direct queries like coin flip`() {
        assertTrue(WebGroundingEngine.isTrivialDirectQuery("орел или решка"))
        assertTrue(WebGroundingEngine.isTrivialDirectQuery("подбрось монетку"))
        assertTrue(WebGroundingEngine.isTrivialDirectQuery("случайное число от 1 до 10"))
        assertFalse(WebGroundingEngine.shouldRunWebSearch("орел или решка"))
        assertFalse(WebGroundingEngine.shouldRunWebSearch("орёл или решка"))

        assertFalse(WebGroundingEngine.isTrivialDirectQuery("найди последние новости про Android 16"))
        assertTrue(WebGroundingEngine.shouldRunWebSearch("найди последние новости про Android 16"))
    }

    @Test
    fun `taskAgentProtocol parses selfPlan, needsBrowser directAnswer, escalate_to_main, and rate limit helpers`() {
        val directPlanRaw = """
            {
              "planSummary": "Отвечу сразу без браузера",
              "selfPlan": ["Выбрать случайно орёл или решка", "Вернуть короткий ответ"],
              "needsBrowser": false,
              "directAnswer": "Выпала решка.",
              "subgoal": "",
              "startUrl": null
            }
        """.trimIndent()
        val parsedDirect = TaskAgentProtocol.parseCommanderPlan(directPlanRaw)
        assertFalse(parsedDirect.needsBrowser)
        assertEquals("Выпала решка.", parsedDirect.directAnswer)
        assertEquals(2, parsedDirect.selfPlan.size)
        assertEquals("Выбрать случайно орёл или решка", parsedDirect.selfPlan[0])

        val escalateRaw = """{"action":"escalate_to_main","reason":"Нужен новый маршрут — ссылка не открылась","thought":"Упёрся в ошибку"}"""
        val escalateAction = TaskAgentProtocol.parseBrowserAction(escalateRaw)
        assertEquals("escalate_to_main", escalateAction.action)
        assertEquals("Нужен новый маршрут — ссылка не открылась", escalateAction.reason)

        assertTrue(TaskAgentProtocol.isRateLimitError("You've exceeded rate limit, please wait"))
        assertTrue(TaskAgentProtocol.isRateLimitError("HTTP 429 Too Many Requests"))
        assertTrue(TaskAgentProtocol.isRateLimitError("Resource exhausted"))
        assertFalse(TaskAgentProtocol.isRateLimitError("Connection reset by peer"))
        assertEquals(18, TaskAgentProtocol.parseRateLimitWaitSeconds("Exceeded rate limit. Retry after 18s"))
    }

    @Test
    fun `taskPoolState and viewModel handle all three reworked TaskEngineProfiles and batch askVerify`() {
        assertEquals(
            listOf(
                TaskEngineProfile.HYDROGEN_ARENA_HAIKU,
                TaskEngineProfile.HYDROGEN_LIVE_THINKING,
                TaskEngineProfile.HYDROGEN_HIGH_SOLO
            ),
            TaskEngineProfile.entries
        )
        assertEquals(TaskEngineProfile.HYDROGEN_ARENA_HAIKU, TaskEngineProfile.fromId(null))
        assertEquals(TaskEngineProfile.HYDROGEN_ARENA_HAIKU, TaskEngineProfile.fromId("arena_claude_hydrogen"))
        assertEquals(TaskEngineProfile.HYDROGEN_LIVE_THINKING, TaskEngineProfile.fromId("live_thinking_single"))
        assertEquals(TaskEngineProfile.HYDROGEN_HIGH_SOLO, TaskEngineProfile.fromId("standard_hydrogen_flash"))

        val pool = TaskPoolState(
            mainStatus = PoolSlotStatus.READY,
            low1Status = PoolSlotStatus.READY,
            low2Status = PoolSlotStatus.UNINITIALIZED,
            arenaStatus = PoolSlotStatus.LOGIN_REQUIRED
        )
        // Mode 1: Main + Arena (total 2)
        assertEquals(1, pool.readyCountFor(TaskEngineProfile.HYDROGEN_ARENA_HAIKU))
        assertEquals(2, pool.totalCountFor(TaskEngineProfile.HYDROGEN_ARENA_HAIKU))
        assertTrue(pool.needsLoginFor(TaskEngineProfile.HYDROGEN_ARENA_HAIKU))

        // Mode 2: Main + Low-1 (total 2)
        assertEquals(2, pool.readyCountFor(TaskEngineProfile.HYDROGEN_LIVE_THINKING))
        assertEquals(2, pool.totalCountFor(TaskEngineProfile.HYDROGEN_LIVE_THINKING))
        assertFalse(pool.needsLoginFor(TaskEngineProfile.HYDROGEN_LIVE_THINKING))

        // Mode 3: Main + Low-1 + Low-2 (total 3)
        assertEquals(2, pool.readyCountFor(TaskEngineProfile.HYDROGEN_HIGH_SOLO))
        assertEquals(3, pool.totalCountFor(TaskEngineProfile.HYDROGEN_HIGH_SOLO))
        assertFalse(pool.needsLoginFor(TaskEngineProfile.HYDROGEN_HIGH_SOLO))

        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)
        assertEquals(TaskEngineProfile.HYDROGEN_ARENA_HAIKU, vm.uiState.value.preferences.taskEngineProfile)

        vm.setTaskEngineProfile(TaskEngineProfile.HYDROGEN_LIVE_THINKING)
        assertEquals(TaskEngineProfile.HYDROGEN_LIVE_THINKING, vm.uiState.value.preferences.taskEngineProfile)
        assertEquals("gemini-4-hydrogen", vm.uiState.value.taskAgentState.commanderModelId)
        assertEquals("gemini-3.8-live-extended-thinking", vm.uiState.value.taskAgentState.executorModelId)

        vm.setTaskEngineProfile(TaskEngineProfile.HYDROGEN_HIGH_SOLO)
        assertEquals(TaskEngineProfile.HYDROGEN_HIGH_SOLO, vm.uiState.value.preferences.taskEngineProfile)
        assertEquals("gemini-4-hydrogen", vm.uiState.value.taskAgentState.commanderModelId)
        assertEquals("gemini-4-hydrogen", vm.uiState.value.taskAgentState.executorModelId)

        vm.setKeepTabsAliveScreenOff(true)
        assertTrue(vm.uiState.value.preferences.keepTabsAliveScreenOff)
        vm.setKeepTabsAliveScreenOff(false)
        assertFalse(vm.uiState.value.preferences.keepTabsAliveScreenOff)

        // Multi-action batch parsing with askVerify=true
        val batchJson = """
            {
              "thought": "Ввожу запрос и нажимаю поиск, затем прошу Hydrogen проверить",
              "action": "type",
              "askVerify": true,
              "actions": [
                {"thought": "Ввожу запрос", "action": "type", "elementId": 4, "text": "kotlin", "submit": false},
                {"thought": "Нажимаю кнопку поиска", "action": "click", "elementId": 5}
              ],
              "result": "Поиск выполнен, проверь результаты"
            }
        """.trimIndent()
        val primary = TaskAgentProtocol.parseBrowserAction(batchJson)
        assertTrue(primary.askVerify)
        assertEquals(2, primary.batchActions.size)
        assertEquals("type", primary.batchActions[0].action)
        assertEquals("click", primary.batchActions[1].action)
        assertEquals(5, primary.batchActions[1].elementId)
    }

    @Test
    fun `arenaWebBridge parses readiness, challenge status, and streamed answers`() {
        val ready = ArenaWebBridge.parseReadinessJson(
            """{"status":"READY","url":"https://arena.ai/?mode=direct","selectedModel":"claude-haiku-5.5-high","turnCount":0,"isDirectMode":true,"hasMultipleModels":false}"""
        )
        assertEquals(ArenaStatus.READY, ready.status)
        assertEquals("claude-haiku-5.5-high", ready.selectedModel)
        assertTrue(ready.isDirectMode)
        assertFalse(ready.hasMultipleModels)

        val battleMulti = ArenaWebBridge.parseReadinessJson(
            """{"status":"READY","url":"https://arena.ai/?mode=battle","selectedModel":"MULTI_MODEL (Max, Anthropic)","turnCount":2,"isDirectMode":false,"hasMultipleModels":true}"""
        )
        assertEquals(ArenaStatus.READY, battleMulti.status)
        assertFalse(battleMulti.isDirectMode)
        assertTrue(battleMulti.hasMultipleModels)

        val challenge = ArenaWebBridge.parseReadinessJson(
            """{"status":"CHALLENGE_REQUIRED","url":"https://arena.ai/","selectedModel":"","turnCount":0}"""
        )
        assertEquals(ArenaStatus.CHALLENGE_REQUIRED, challenge.status)

        val snap = ArenaWebBridge.parsePollSnapshotJson(
            """{"status":"DONE","answerText":"План готов","isGenerating":false,"turnCount":2,"url":"https://arena.ai/?mode=direct"}"""
        )
        assertEquals("DONE", snap.status)
        assertEquals("План готов", snap.answerText)
        assertFalse(snap.isGenerating)
        assertEquals(2, snap.turnCount)

        val skippedSnap = ArenaWebBridge.parsePollSnapshotJson(
            """{"status":"BATTLE_SKIPPED","answerText":"","isGenerating":false,"turnCount":2,"url":"https://arena.ai/?mode=direct","randomBattleDetected":true,"skipClicked":true}"""
        )
        assertEquals("BATTLE_SKIPPED", skippedSnap.status)
        assertTrue(skippedSnap.randomBattleDetected)
        assertTrue(skippedSnap.skipClicked)

        val wrongModelSnap = ArenaWebBridge.parsePollSnapshotJson(
            """{"status":"WRONG_MODEL","answerText":"","isGenerating":false,"turnCount":3,"url":"https://arena.ai/?mode=direct","responderModel":"max"}"""
        )
        assertEquals("WRONG_MODEL", wrongModelSnap.status)
        assertEquals("max", wrongModelSnap.responderModel)

        assertTrue(ArenaWebBridge.isHaikuModelLabel("claude-haiku-5.5-high"))
        assertFalse(ArenaWebBridge.isHaikuModelLabel("Max"))
        assertFalse(ArenaWebBridge.isHaikuModelLabel("Max, claude-haiku-5.5-high"))
        assertFalse(ArenaWebBridge.isHaikuModelLabel("MULTI_MODEL (Max, Anthropic)"))
        assertFalse(ArenaWebBridge.isHaikuModelLabel("ICON_SINGLE (Anthropic)"))
        assertFalse(ArenaWebBridge.isHaikuModelLabel("2 models"))
        assertFalse(ArenaWebBridge.isHaikuModelLabel("claude-haiku-5.5-high +1"))

        assertTrue(ArenaWebBridge.isWrongResponderModel("Max"))
        assertTrue(ArenaWebBridge.isWrongResponderModel("MULTI_MODEL (Max, Anthropic)"))
        assertTrue(ArenaWebBridge.isWrongResponderModel("Max, claude-haiku-5.5-high"))
        assertTrue(ArenaWebBridge.isWrongResponderModel("2 models"))
        assertTrue(ArenaWebBridge.isWrongResponderModel("claude-haiku-5.5-high +1"))
        assertTrue(ArenaWebBridge.isWrongResponderModel("deepseek-v4.1-flash-high"))
        assertTrue(ArenaWebBridge.isWrongResponderModel("mimo-v2.8-pro"))
        assertFalse(ArenaWebBridge.isWrongResponderModel("claude-haiku-5.5-high"))

        val sendResult = ArenaSendResult(
            sent = true,
            status = "SENT",
            beforeTurnCount = 2,
            selectedModel = "claude-haiku-5.5-high",
            baselineLastText = "prev answer",
            promptPreview = "Step prompt preview",
            beforeCandidateCount = 1
        )
        val pollScript = ArenaWebBridge.buildPollScript(
            beforeTurnCount = sendResult.beforeTurnCount,
            baselineLastText = sendResult.baselineLastText,
            promptPreview = sendResult.promptPreview,
            beforeCandidateCount = sendResult.beforeCandidateCount
        )
        assertTrue(pollScript.contains("collectArenaTurnInfo"))
        assertTrue(pollScript.contains("hasNewTurn"))
        assertTrue(pollScript.contains("if (hasNewTurn && responderModel"))
        assertTrue(pollScript.contains("modelTriggerEl && cardRoot.contains(modelTriggerEl)"))
        assertTrue(pollScript.contains("isBattleUiVisible"))
        assertTrue(pollScript.contains("лучше"))
        assertTrue(pollScript.contains("MULTI_MODEL"))
        assertTrue(pollScript.contains("ICON_SINGLE"))
        assertTrue(pollScript.contains("\"prev answer\""))
        assertTrue(pollScript.contains("\"Step prompt preview\""))
    }

    @Test
    fun `google authuser helpers extract, apply, preserve across sections, and never touch arena or external domains`() {
        assertEquals("1", PlaygroundWebBridge.extractGoogleAuthUser("https://aistudio.google.com/prompts/new_chat?authuser=1"))
        assertEquals("2", PlaygroundWebBridge.extractGoogleAuthUser("https://aistudio.google.com/u/2/library"))
        assertEquals(
            "1",
            PlaygroundWebBridge.extractGoogleAuthUser(
                "https://accounts.google.com/AccountChooser?continue=https%3A%2F%2Faistudio.google.com%2F%3Fauthuser%3D1"
            )
        )
        assertEquals(
            "second@gmail.com",
            PlaygroundWebBridge.extractGoogleAuthUser(
                "https://accounts.google.com/AccountChooser?Email=second%40gmail.com&continue=https%3A%2F%2Faistudio.google.com%2F"
            )
        )
        assertEquals("0", PlaygroundWebBridge.extractGoogleAuthUser("https://aistudio.google.com/prompts/new_chat?authuser=0"))
        assertNull(PlaygroundWebBridge.extractGoogleAuthUser("https://arena.ai/?mode=direct&authuser=1"))
        assertNull(PlaygroundWebBridge.extractGoogleAuthUser("https://ai.google.dev/gemini-api/docs?authuser=1"))

        assertEquals(
            "https://aistudio.google.com/prompts/new_chat?authuser=1",
            PlaygroundWebBridge.applyGoogleAuthUser("https://aistudio.google.com/prompts/new_chat", "1")
        )
        assertEquals(
            "https://aistudio.google.com/prompts/new_chat?temporary=true&authuser=1",
            PlaygroundWebBridge.buildChatUrl(temporary = true, authUser = "1")
        )
        assertEquals(
            "https://aistudio.google.com/prompts/new_chat?authuser=1",
            PlaygroundWebBridge.stripTemporaryChatParam("https://aistudio.google.com/prompts/new_chat?temporary=true&authuser=1")
        )
        // Arena and third-party URLs must NEVER receive Google authuser parameters
        assertEquals(
            "https://arena.ai/?mode=direct",
            PlaygroundWebBridge.applyGoogleAuthUser("https://arena.ai/?mode=direct", "1")
        )
        assertEquals(
            "https://ai.google.dev/gemini-api/docs",
            PlaygroundWebBridge.applyGoogleAuthUser("https://ai.google.dev/gemini-api/docs", "1")
        )

        // Sections screen must recognize active section even with authuser or /u/1/
        assertTrue(
            PlaygroundWebBridge.matchesSectionUrl(
                "https://aistudio.google.com/prompts/new_chat?authuser=1",
                "https://aistudio.google.com/prompts/new_chat"
            )
        )
        assertTrue(
            PlaygroundWebBridge.matchesSectionUrl(
                "https://aistudio.google.com/u/1/apikey?authuser=1",
                "https://aistudio.google.com/apikey"
            )
        )
    }

    @Test
    fun `studioViewModel preserves non-primary account on Sections and Gemini while keeping arena untouched`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        // User switches to secondary Google account (#1) in Web Studio
        vm.onNavigationUrlIntercepted("https://aistudio.google.com/prompts/new_chat?authuser=1")
        assertEquals("1", vm.uiState.value.preferences.preferredGoogleAuthUser)
        assertEquals("1", vm.webViewController.preferredGoogleAuthUser)
        assertEquals("1", vm.taskPoolController.preferredGoogleAuthUser)
        assertEquals("", vm.taskPoolController.arenaController.preferredGoogleAuthUser)

        // Even if Angular SPA strips ?authuser=1 from subsequent page history URLs, preference stays "1"
        vm.onPageFinished("https://aistudio.google.com/library", "Library", canBack = true, canForward = false)
        assertEquals("1", vm.uiState.value.preferences.preferredGoogleAuthUser)

        // Tapping "Чат" in Sections (which passes bare base URL without authuser) preserves ?authuser=1
        vm.openUrl(StudioCatalog.sectionById("new_chat").url)
        assertEquals(StudioWorkspaceMode.WEB_STUDIO, vm.uiState.value.activeWorkspaceMode)
        assertEquals("https://aistudio.google.com/prompts/new_chat?authuser=1", vm.uiState.value.currentUrl)

        // Switching to Gemini App keeps secondary account active for Playground and AI Studio pool slots
        vm.switchWorkspaceMode(StudioWorkspaceMode.GEMINI_APP)
        assertEquals(StudioWorkspaceMode.GEMINI_APP, vm.uiState.value.activeWorkspaceMode)
        assertEquals("1", vm.webViewController.preferredGoogleAuthUser)
        assertEquals("1", vm.taskPoolController.preferredGoogleAuthUser)
        assertEquals("", vm.taskPoolController.arenaController.preferredGoogleAuthUser)

        // Switching to Arena never appends authuser and never clears AI Studio's secondary account
        vm.switchWorkspaceMode(StudioWorkspaceMode.ARENA_WEB)
        assertEquals(StudioWorkspaceMode.ARENA_WEB, vm.uiState.value.activeWorkspaceMode)
        assertEquals("https://arena.ai/", vm.uiState.value.currentUrl)
        assertEquals("1", vm.uiState.value.preferences.preferredGoogleAuthUser)

        // Explicit switch back to primary account (?authuser=0) resets preference back to ""
        vm.openUrl("https://aistudio.google.com/prompts/new_chat?authuser=0")
        assertEquals("", vm.uiState.value.preferences.preferredGoogleAuthUser)
        assertEquals("https://aistudio.google.com/prompts/new_chat?authuser=0", vm.uiState.value.currentUrl)
        vm.openUrl(StudioCatalog.sectionById("new_chat").url)
        assertEquals("https://aistudio.google.com/prompts/new_chat", vm.uiState.value.currentUrl)
    }

    @Test
    fun `userMessageBubble allows copying previous user messages and hides button for blank text`() {
        var copiedText: String? = null
        val previousUserMsg = ChatMessage(
            id = "user_msg_1",
            role = ChatRole.USER,
            text = "Объясни теорему Байеса простыми словами"
        )
        val attachmentOnlyMsg = ChatMessage(
            id = "user_msg_blank",
            role = ChatRole.USER,
            text = "",
            attachments = listOf(ChatAttachmentMeta(fileName = "notes.txt", mimeType = "text/plain"))
        )

        composeRule.setContent {
            StudioDockTheme {
                androidx.compose.foundation.layout.Column {
                    UserMessageBubble(
                        message = previousUserMsg,
                        onCopy = { copiedText = it },
                        onPreviewImage = {}
                    )
                    UserMessageBubble(
                        message = attachmentOnlyMsg,
                        onCopy = { copiedText = it },
                        onPreviewImage = {}
                    )
                }
            }
        }

        composeRule.onNodeWithText("Объясни теорему Байеса простыми словами").assertIsDisplayed()
        composeRule.onNodeWithTag("copy_user_message_user_msg_1")
            .assertIsDisplayed()
            .performClick()

        assertEquals("Объясни теорему Байеса простыми словами", copiedText)
        composeRule.onNodeWithTag("copy_user_message_user_msg_blank").assertDoesNotExist()
    }

    @Test
    fun `taskCheckpointStore isolates checkpoints and browser sessions per google account`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = TaskCheckpointStore(context)
        kotlinx.coroutines.runBlocking {
            store.clear("")
            store.clear("1")
            store.clearBrowserSession("")
            store.clearBrowserSession("1")

            val cpPrimary = TaskAgentState(
                phase = TaskAgentPhase.PAUSED_BY_USER,
                goal = "Открыть дневник",
                currentUrl = "https://school.mos.ru/diary",
                pageTitle = "МЭШ",
                stepCount = 4
            )
            val cpSecondary = TaskAgentState(
                phase = TaskAgentPhase.PAUSED_BY_USER,
                goal = "Проверить почту",
                currentUrl = "https://mail.example/inbox",
                pageTitle = "Почта",
                stepCount = 2
            )
            store.save(cpPrimary, "")
            store.save(cpSecondary, "1")

            store.saveBrowserSession(
                PersistedBrowserSession(
                    accountKey = "",
                    currentUrl = "https://school.mos.ru/diary",
                    pageTitle = "МЭШ",
                    hasActiveBrowserSession = true,
                    cookiesByOrigin = mapOf("https://school.mos.ru/" to "sid=primary")
                ),
                ""
            )
            store.saveBrowserSession(
                PersistedBrowserSession(
                    accountKey = "1",
                    currentUrl = "https://mail.example/inbox",
                    pageTitle = "Почта",
                    hasActiveBrowserSession = true,
                    cookiesByOrigin = mapOf("https://mail.example/" to "sid=second")
                ),
                "1"
            )

            val loadedPrimary = store.load("")
            val loadedSecondary = store.load("1")
            assertEquals("Открыть дневник", loadedPrimary?.goal)
            assertEquals("Проверить почту", loadedSecondary?.goal)

            val browserPrimary = store.loadBrowserSession("")
            val browserSecondary = store.loadBrowserSession("1")
            assertEquals("https://school.mos.ru/diary", browserPrimary?.currentUrl)
            assertEquals("sid=primary", browserPrimary?.cookiesByOrigin?.get("https://school.mos.ru/"))
            assertEquals("https://mail.example/inbox", browserSecondary?.currentUrl)
            assertEquals("sid=second", browserSecondary?.cookiesByOrigin?.get("https://mail.example/"))

            store.clear("")
            store.clear("1")
            store.clearBrowserSession("")
            store.clearBrowserSession("1")
        }
    }

    @Test
    fun `studioViewModel saves and restores separate browser session when switching accounts`() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val vm = StudioViewModel(app)

        // Account 0 opens Task Browser and navigates to a site
        vm.openTaskBrowser()
        vm.taskBrowserController.onPageFinishedForAccount("", "https://school.mos.ru/diary", "Дневник")
        vm.onTaskBrowserUrlOrTitleChanged("https://school.mos.ru/diary", "Дневник")
        assertEquals("https://school.mos.ru/diary", vm.uiState.value.taskAgentState.currentUrl)
        assertTrue(vm.uiState.value.taskAgentState.hasActiveBrowserSession)

        // Switch to secondary Google Account (#1) -> starts clean session while keeping #0 saved
        vm.onNavigationUrlIntercepted("https://aistudio.google.com/prompts/new_chat?authuser=1")
        assertEquals("1", vm.uiState.value.preferences.preferredGoogleAuthUser)
        assertEquals("1", vm.taskBrowserController.activeAccountKey)
        assertEquals("about:blank", vm.uiState.value.taskAgentState.currentUrl)
        assertFalse(vm.uiState.value.taskAgentState.hasActiveBrowserSession)
        assertTrue(vm.uiState.value.hasSavedAccountBrowserSession)

        // Account #1 opens its own browser session
        vm.openTaskBrowser()
        vm.taskBrowserController.onPageFinishedForAccount("1", "https://news.example/feed", "Новости")
        vm.onTaskBrowserUrlOrTitleChanged("https://news.example/feed", "Новости")
        assertEquals("https://news.example/feed", vm.uiState.value.taskAgentState.currentUrl)

        // Switch back to Account 0 -> restores Account 0's session automatically
        vm.openUrl("https://aistudio.google.com/prompts/new_chat?authuser=0")
        assertEquals("", vm.uiState.value.preferences.preferredGoogleAuthUser)
        assertEquals("", vm.taskBrowserController.activeAccountKey)
        assertEquals("https://school.mos.ru/diary", vm.uiState.value.taskAgentState.currentUrl)
        assertEquals("Дневник", vm.uiState.value.taskAgentState.pageTitle)
        assertTrue(vm.uiState.value.taskAgentState.hasActiveBrowserSession)

        // Switch back to Account #1 again -> restores Account #1's saved session too
        vm.openUrl("https://aistudio.google.com/prompts/new_chat?authuser=1")
        assertEquals("1", vm.taskBrowserController.activeAccountKey)
        assertEquals("https://news.example/feed", vm.uiState.value.taskAgentState.currentUrl)
        assertEquals("Новости", vm.uiState.value.taskAgentState.pageTitle)
    }

    @Test
    fun `taskBrowserController isolates urls titles and sessions per account key`() {
        val controller = TaskBrowserController()
        assertEquals("", controller.activeAccountKey)

        controller.onPageFinishedForAccount("", "https://school.mos.ru/diary", "МЭШ Дневник")
        val switchedToSecond = controller.switchAccountSession("1")
        assertEquals("1", controller.activeAccountKey)
        assertEquals("about:blank", switchedToSecond.currentUrl)
        assertFalse(switchedToSecond.hasActiveBrowserSession)

        controller.onPageFinishedForAccount("1", "https://news.example/today", "Новости")
        val backToFirst = controller.switchAccountSession("")
        assertEquals("", controller.activeAccountKey)
        assertEquals("https://school.mos.ru/diary", backToFirst.currentUrl)
        assertEquals("МЭШ Дневник", backToFirst.pageTitle)
        assertTrue(backToFirst.hasActiveBrowserSession)

        val backToSecond = controller.switchAccountSession("1")
        assertEquals("1", controller.activeAccountKey)
        assertEquals("https://news.example/today", backToSecond.currentUrl)
        assertEquals("Новости", backToSecond.pageTitle)
    }

    @Test
    fun `geminiApiClient parseSseChunk extracts inlineData cropped images alongside multi-stage code execution`() {
        val pngBase64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
        val rawChunk = """
            {
              "candidates": [{
                "content": {
                  "parts": [
                    {"text": "Сначала обрежу область графика.", "thought": true},
                    {"executableCode": {"language": "PYTHON", "code": "crop = img.crop((0, 0, 100, 100))"}},
                    {"codeExecutionResult": {"outcome": "OUTCOME_OK", "output": "cropped 100x100"}},
                    {"inlineData": {"mimeType": "image/png", "data": "$pngBase64"}},
                    {"executableCode": {"language": "PYTHON", "code": "print(20 * 2)"}},
                    {"codeExecutionResult": {"outcome": "OUTCOME_OK", "output": "40"}},
                    {"text": "> Дано: ${'$'}F = 20\\text{ Н}${'$'}\n\nИтоговый ответ: ${'$'}${'$'}\\boxed{40\\text{ Дж}}${'$'}${'$'}"}
                  ]
                }
              }]
            }
        """.trimIndent()

        val parsed = GeminiApiClient.parseSseChunk(rawChunk)
        assertNotNull(parsed)
        assertEquals(1, parsed!!.inlineImages.size)
        assertEquals("image/png", parsed.inlineImages.first().mimeType)
        assertEquals(pngBase64, parsed.inlineImages.first().base64Data)
        assertFalse(parsed.inlineImages.first().isThought)
        val delta = parsed.textDelta!!
        assertTrue(delta.contains("img.crop((0, 0, 100, 100))"))
        assertTrue(delta.contains("cropped 100x100"))
        assertTrue(delta.contains("print(20 * 2)"))
        assertTrue(delta.contains("> Дано:"))
        assertTrue(delta.contains("\\boxed{40\\text{ Дж}}"))
    }

    @Test
    fun `playgroundWebBridge parsePollSnapshotJson parses outputImages quotes code stages and math`() {
        val pngDataUrl = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
        val payload = JSONObject().apply {
            put("status", "DONE")
            put("thoughtText", "```python\nx = 20\n```\n\n![thought_crop](studio-image://0)")
            put("answerText", "> Цитата условия\n\n```python\nprint(x)\n```\n\n```output\n20\n```\n\n${'$'}A = F \\cdot s \\cos\\alpha${'$'}")
            put("isGenerating", false)
            put("turnCount", 2)
            put(
                "images",
                org.json.JSONArray().put(
                    JSONObject().apply {
                        put("fileName", "crop_1.png")
                        put("mimeType", "image/png")
                        put("dataUrl", pngDataUrl)
                        put("alt", "Кроп графика")
                    }
                )
            )
        }.toString()

        val snap = PlaygroundWebBridge.parsePollSnapshotJson(payload)
        assertEquals("DONE", snap.status)
        assertFalse(snap.isGenerating)
        assertTrue(snap.thoughtText.contains("![thought_crop](studio-image://0)"))
        assertTrue(snap.answerText.contains("> Цитата условия"))
        assertTrue(snap.answerText.contains("```output\n20\n```"))
        assertEquals(1, snap.outputImages.size)
        assertEquals("crop_1.png", snap.outputImages[0].fileName)
        assertEquals(pngDataUrl, snap.outputImages[0].dataUrl)
        assertEquals("Кроп графика", snap.outputImages[0].alt)
    }

    @Test
    fun `chatHistoryImporter parses synced studio turns preserving quotes math code stages and pending images`() {
        val pngDataUrl = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
        val syncedJson = org.json.JSONArray().apply {
            put(
                JSONObject().apply {
                    put("role", "user")
                    put("text", "Реши задачу по графику")
                }
            )
            put(
                JSONObject().apply {
                    put("role", "model")
                    put(
                        "thoughtText",
                        "Этап 1:\n```python\ncrop = area[0:50]\n```\n\n![Кроп](studio-image://0)"
                    )
                    put(
                        "text",
                        "> Из графика видно, что ${'$'}F = 20\\text{ Н}${'$'}.\n\n" +
                            "```python\nA = 20 * 2.5\nprint(A)\n```\n\n" +
                            "```output\nTask :app:check\n50.0\n```\n\n" +
                            "${'$'}${'$'}\\frac{kx^2}{2} = 50\\text{ Дж}${'$'}${'$'}"
                    )
                    put(
                        "images",
                        org.json.JSONArray().put(
                            JSONObject().apply {
                                put("fileName", "crop_1.png")
                                put("mimeType", "image/png")
                                put("dataUrl", pngDataUrl)
                                put("alt", "Кроп")
                            }
                        )
                    )
                }
            )
        }.toString()

        val imported = ChatHistoryImporter.parse(syncedJson, preferredTitle = "Физика | Google AI Studio")
        assertNotNull(imported)
        assertEquals(2, imported!!.session.messages.size)
        val modelMsg = imported.session.messages[1]
        assertEquals(ChatRole.MODEL, modelMsg.role)
        assertTrue(modelMsg.thinkingText.contains("![Кроп](studio-image://0)"))
        assertTrue(modelMsg.text.contains("> Из графика видно"))
        assertTrue(modelMsg.text.contains("```output\nTask :app:check\n50.0\n```"))
        assertTrue(modelMsg.text.contains("\\frac{kx^2}{2}"))
        val pendingImgs = imported.pendingImagesByMessageId[modelMsg.id]
        assertNotNull(pendingImgs)
        assertEquals(1, pendingImgs!!.size)
        assertEquals("crop_1.png", pendingImgs[0].fileName)
    }

    @Test
    fun `message parser and latex renderer handle physics formulas quotes multi-stage code unclosed fence and studio images`() {
        val raw = listOf(
            "> Условие: сила \$F = 20\\text{ Н}\$ под углом \$45^\\circ\$.",
            "",
            "```python",
            "print(20)",
            "```",
            "",
            "![Кроп графика](studio-image://0)",
            "",
            "\$\$\\boxed{\\frac{kx^2}{2}} = A = F \\cdot s \\cos\\alpha\$\$",
            "",
            "```output",
            "40"
        ).joinToString("\n")

        val segments = parseMessageSegments(raw)
        assertEquals(5, segments.size)
        assertTrue(segments[0] is MessageSegment.MarkdownText)
        assertTrue(segments[1] is MessageSegment.CodeBlock && (segments[1] as MessageSegment.CodeBlock).language == "python")
        assertTrue(segments[2] is MessageSegment.InlineImage && (segments[2] as MessageSegment.InlineImage).index == 0)
        assertTrue(segments[3] is MessageSegment.DisplayMath)
        assertTrue(segments[4] is MessageSegment.CodeBlock && (segments[4] as MessageSegment.CodeBlock).language == "output")

        val quoteBlocks = parseMarkdownBlocks((segments[0] as MessageSegment.MarkdownText).text)
        assertTrue(quoteBlocks.single() is MarkdownBlock.Blockquote)
        val renderedInline = buildInlineMarkdown(
            text = (quoteBlocks.single() as MarkdownBlock.Blockquote).text,
            inlineCodeBg = Color.Gray,
            accentColor = Color.Blue
        ).text
        assertTrue(renderedInline.contains("F = 20 Н"))
        assertTrue(renderedInline.contains("45°"))

        val displayPlain = LatexMathRenderer.toPlainText((segments[3] as MessageSegment.DisplayMath).latex)
        assertFalse(displayPlain.contains("\\boxed"))
        assertFalse(displayPlain.contains("\\frac"))
        assertTrue(displayPlain.contains("(kx2)/2 = A = F · s cosα"))

        val strippedCopy = stripInlineImagePlaceholders(raw)
        assertFalse(strippedCopy.contains("studio-image://0"))
        assertTrue(strippedCopy.contains("> Условие:"))
    }

    @Test
    fun `geminiFormattedResponse renders quotes code stages math and clickable cropped image card`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pngBase64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
        val savedMeta = MediaAttachmentHelper.saveExtractedImageToDisk(
            context = context,
            fileNameHint = "physics_crop.png",
            mimeType = "image/png",
            dataUrlOrBase64 = pngBase64
        )
        assertNotNull(savedMeta)

        var previewed: PreviewImagePayload? = null
        val content = listOf(
            "> Важная цитата из решения",
            "",
            "```python",
            "energy = 20 * 2",
            "```",
            "",
            "![Кроп графика](studio-image://0)",
            "",
            "\$\$A = F \\cdot s\$\$"
        ).joinToString("\n")

        composeRule.setContent {
            StudioDockTheme {
                GeminiFormattedResponse(
                    text = content,
                    isError = false,
                    onCopyCode = {},
                    attachments = listOf(savedMeta!!),
                    onPreviewImage = { previewed = it }
                )
            }
        }

        composeRule.onNodeWithText("Важная цитата из решения").assertIsDisplayed()
        composeRule.onNodeWithText("energy = 20 * 2").assertIsDisplayed()
        composeRule.onNodeWithText("A = F · s").assertIsDisplayed()
        composeRule.onNodeWithTag("message_inline_image_0")
            .assertIsDisplayed()
            .performClick()

        assertNotNull(previewed)
        assertEquals("Кроп графика", previewed!!.title)
        assertEquals(savedMeta!!.localPath, previewed!!.localPath)
    }
}
