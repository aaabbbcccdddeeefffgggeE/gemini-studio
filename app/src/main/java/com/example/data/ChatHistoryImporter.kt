package com.example.data

import com.example.model.ChatMessage
import com.example.model.ChatRole
import com.example.model.ChatSession
import com.example.model.StudioCatalog
import com.example.ui.webview.PlaygroundExtractedImage
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ImportedChatResult(
    val session: ChatSession,
    val systemInstruction: String? = null,
    val pendingImagesByMessageId: Map<String, List<PlaygroundExtractedImage>> = emptyMap()
)

/**
 * Parses exported conversations or stories from:
 * - Google AI Studio JSON (`chunkedPrompt.chunks`, `contents`, `runSettings`, Drive prompt files)
 * - Multi-conversation JSON exports (ChatGPT `conversations.json`, `chats`, `sessions`, arrays)
 * - Google Takeout / Gemini Apps Activity JSON
 * - Generic OpenAI / Gemini JSON (`messages`, `turns`, `history`, `mapping`)
 * - Plain-text or Markdown transcripts (`User:` / `Model:`, or standalone role lines)
 * - Raw plain-text story or prompt notes (imported as the starting turn)
 */
object ChatHistoryImporter {

    private val genericPageTitles = setOf(
        "google ai studio",
        "ai studio",
        "arena",
        "arena ai",
        "lmarena",
        "gemini"
    )

    private val uiNoiseLines = setOf(
        "more_vert",
        "content_copy",
        "thumb_up",
        "thumb_down",
        "edit",
        "delete",
        "refresh",
        "autorenew",
        "expand_more",
        "expand_less",
        "checkpoint",
        "render start",
        "render end",
        "build successful."
    )

    private val buildTelemetryRegexes = listOf(
        Regex("^>?\\s*Task\\s*:\\s*[A-Za-z0-9_:-]+(\\s+(UP-TO-DATE|NO-SOURCE|FROM-CACHE|SKIPPED|FAILED))?$", RegexOption.IGNORE_CASE),
        Regex("^BUILD\\s+(SUCCESSFUL|FAILED)\\s+in\\b", RegexOption.IGNORE_CASE),
        Regex("^Build\\s+successful\\.?$", RegexOption.IGNORE_CASE),
        Regex("^\\d+\\s+actionable\\s+tasks?:", RegexOption.IGNORE_CASE),
        Regex("^Configuration\\s+cache\\s+entry\\b", RegexOption.IGNORE_CASE),
        Regex("^Environment\\s+variables\\s+updated\\.", RegexOption.IGNORE_CASE),
        Regex("^Dev\\s+server\\s+(not\\s+)?running\\.?$", RegexOption.IGNORE_CASE),
        Regex("^Render\\s+(Start|End)$", RegexOption.IGNORE_CASE),
        Regex("^Checkpoint(\\s+.*)?$", RegexOption.IGNORE_CASE),
        Regex("AIS_METADATA_SECTION_(START|END)"),
        Regex("/\\.aistudio/artifacts/"),
        Regex("step_\\d+_media_\\d+", RegexOption.IGNORE_CASE),
        Regex("^Starting a Gradle Daemon\\b", RegexOption.IGNORE_CASE)
    )

    fun isBuildTelemetryLine(line: String): Boolean {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return false
        return buildTelemetryRegexes.any { it.containsMatchIn(trimmed) }
    }

    fun stripBuildTelemetry(text: String): String {
        if (text.isBlank()) return ""
        val lines = text.lines()
        val kept = ArrayList<String>(lines.size)
        var strippedCount = 0
        var inFence = false
        for (line in lines) {
            if (line.trimStart().startsWith("```")) inFence = !inFence
            if (!inFence && isBuildTelemetryLine(line)) {
                strippedCount++
            } else {
                kept += line
            }
        }
        val joined = kept.joinToString("\n").trim()
        if (joined.isEmpty()) return ""
        if (strippedCount > 0 && kept.size <= 2 && joined.length < 80 &&
            Regex("^(File Manager|Studio Dock|Edit|Write|Delete|Compile)", RegexOption.IGNORE_CASE).containsMatchIn(joined)
        ) {
            return ""
        }
        return joined
    }

    fun canonicalSourceKey(url: String?): String? {
        val raw = url?.trim()?.takeIf { it.isNotBlank() && it != "null" } ?: return null
        val pathOnly = raw.substringBefore('#').substringBefore('?')
        val normalized = if (pathOnly.contains("://")) pathOnly else "https://$pathOnly"
        val hostPathMatch = Regex("^https?://([^/]+)(/.*)?$", RegexOption.IGNORE_CASE).find(normalized)
            ?: return null
        val host = hostPathMatch.groupValues[1].lowercase()
        if (host != "aistudio.google.com" && !host.endsWith(".aistudio.google.com")) {
            return null
        }
        var path = hostPathMatch.groupValues[2].trimEnd('/')
        path = path.replace(Regex("^/u/\\d+(?=/|$)"), "")
        if (path.isBlank()) return null

        val promptMatch = Regex("^/prompts/([^/]+)$", RegexOption.IGNORE_CASE).find(path)
        if (promptMatch != null) {
            val id = promptMatch.groupValues[1]
            if (id.isNotBlank() && !id.equals("new_chat", ignoreCase = true)) {
                return "aistudio:prompts/$id"
            }
            return null
        }

        val appDriveMatch = Regex("^/apps/drive/([^/]+)$", RegexOption.IGNORE_CASE).find(path)
        if (appDriveMatch != null) {
            val id = appDriveMatch.groupValues[1]
            if (id.isNotBlank()) return "aistudio:apps/$id"
        }

        val appMatch = Regex("^/apps/([^/]+)$", RegexOption.IGNORE_CASE).find(path)
        if (appMatch != null) {
            val id = appMatch.groupValues[1]
            if (id.isNotBlank() && id.lowercase() !in setOf("new", "create", "gallery", "marketplace")) {
                return "aistudio:apps/$id"
            }
        }

        return null
    }

    fun isSyncableAiStudioChatUrl(url: String?): Boolean = canonicalSourceKey(url) != null

    fun isInternalTaskProtocolSession(messages: List<ChatMessage>): Boolean {
        val firstUser = messages.firstOrNull { it.role == ChatRole.USER }?.text ?: return false
        val hasPlanScaffolding = firstUser.contains("Задача пользователя:") &&
            (firstUser.contains("Текущее состояние отдельного браузера:") ||
                firstUser.contains("Сформируй начальный план в JSON:"))
        val hasExecutorScaffolding = firstUser.contains("Твоя задача: выполнить ОДИН следующий шаг в браузере") ||
            firstUser.contains("Интерактивные элементы:") && firstUser.contains("Подцель:")
        return hasPlanScaffolding || hasExecutorScaffolding
    }

    private fun stripInlineTimestampPrefix(text: String): String = text
        .replace(
            Regex(
                "^\\s*(?:User|Model|Gemini|Assistant|You|Вы|Пользователь)(?:\\s*[•·]?\\s*\\d{1,2}:\\d{2}(?:\\s*[AP]M)?)\\s*",
                RegexOption.IGNORE_CASE
            ),
            ""
        )
        .replace(Regex("^\\s*[•·]?\\s*\\d{1,2}:\\d{2}(?:\\s*[AP]M)?\\s*", RegexOption.IGNORE_CASE), "")
        .trim()

    fun parse(
        rawContent: String,
        preferredTitle: String? = null,
        fallbackModelId: String = StudioCatalog.geminiModels.first().id,
        sourceUrlOverride: String? = null,
        rawMode: Boolean = false
    ): ImportedChatResult? = parseAll(
        rawContent = rawContent,
        preferredTitle = preferredTitle,
        fallbackModelId = fallbackModelId,
        sourceUrlOverride = sourceUrlOverride,
        rawMode = rawMode
    ).firstOrNull()

    fun parseAll(
        rawContent: String,
        preferredTitle: String? = null,
        fallbackModelId: String = StudioCatalog.geminiModels.first().id,
        sourceUrlOverride: String? = null,
        rawMode: Boolean = false
    ): List<ImportedChatResult> {
        val trimmed = rawContent.trim().removePrefix("\uFEFF")
        if (trimmed.isEmpty()) return emptyList()

        val cleanPreferredTitle = sanitizeTitle(preferredTitle)
        val cleanSourceUrl = sourceUrlOverride?.trim()?.takeIf { it.isNotBlank() && it != "null" }

        // Never fall back to plain-text story mode for JSON payloads in standard mode;
        // in rawMode, if JSON isn't a recognized chat schema, import it verbatim as a raw message.
        if (trimmed.startsWith("{")) {
            val parsedObj = parseJsonObjectAll(
                rawJson = trimmed,
                preferredTitle = cleanPreferredTitle,
                fallbackModelId = fallbackModelId,
                sourceUrlOverride = cleanSourceUrl,
                rawMode = rawMode
            )
            if (parsedObj.isNotEmpty() || !rawMode) return parsedObj
            return listOf(buildRawSingleMessageResult(trimmed, cleanPreferredTitle, fallbackModelId, cleanSourceUrl))
        }
        if (trimmed.startsWith("[")) {
            val parsedArr = parseJsonArrayAll(
                rawJson = trimmed,
                preferredTitle = cleanPreferredTitle,
                fallbackModelId = fallbackModelId,
                sourceUrlOverride = cleanSourceUrl,
                rawMode = rawMode
            )
            if (parsedArr.isNotEmpty() || !rawMode) return parsedArr
            return listOf(buildRawSingleMessageResult(trimmed, cleanPreferredTitle, fallbackModelId, cleanSourceUrl))
        }

        return listOfNotNull(
            parseTranscriptOrStory(
                rawText = trimmed,
                preferredTitle = cleanPreferredTitle,
                fallbackModelId = fallbackModelId,
                sourceUrl = cleanSourceUrl,
                rawMode = rawMode
            )
        )
    }

    private fun buildRawSingleMessageResult(
        rawText: String,
        preferredTitle: String?,
        fallbackModelId: String,
        sourceUrl: String?
    ): ImportedChatResult {
        val msg = ChatMessage(
            id = UUID.randomUUID().toString(),
            role = ChatRole.USER,
            text = rawText,
            timestampMillis = System.currentTimeMillis()
        )
        return buildResult(listOf(msg), preferredTitle, fallbackModelId, null, sourceUrl)
    }

    private fun parseJsonObjectAll(
        rawJson: String,
        preferredTitle: String?,
        fallbackModelId: String,
        sourceUrlOverride: String?,
        rawMode: Boolean = false
    ): List<ImportedChatResult> {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
        return extractFromJsonObject(obj, preferredTitle, fallbackModelId, sourceUrlOverride, depth = 0, rawMode = rawMode)
    }

    private fun extractFromJsonObject(
        obj: JSONObject,
        preferredTitle: String?,
        fallbackModelId: String,
        sourceUrlOverride: String?,
        depth: Int,
        rawMode: Boolean = false
    ): List<ImportedChatResult> {
        if (depth > 5) return emptyList()

        val systemInstruction = extractSystemInstruction(obj)
        val jsonTitle = sanitizeTitle(
            obj.optString("title").takeIf { it.isNotBlank() }
                ?: obj.optString("name").takeIf { it.isNotBlank() }
        )
        val resolvedTitle = preferredTitle ?: jsonTitle
        val jsonUrl = obj.optString("url").trim().takeIf { it.isNotBlank() && it != "null" }
        val resolvedSourceUrl = jsonUrl ?: sourceUrlOverride
        val modelId = extractModelId(obj) ?: fallbackModelId

        // 0. Multi-session wrappers (`conversations`, `chats`, `sessions`, `threads`)
        val multiKeys = listOf("conversations", "chats", "sessions", "threads")
        for (key in multiKeys) {
            val arr = obj.optJSONArray(key)
            if (arr != null && arr.length() > 0) {
                val collected = extractFromJsonArray(arr, preferredTitle, modelId, resolvedSourceUrl, depth + 1, rawMode)
                if (collected.isNotEmpty()) return collected
            }
        }

        // 1. Google AI Studio format: chunkedPrompt.chunks (+ pendingInputs)
        val chunkedPrompt = obj.optJSONObject("chunkedPrompt")
        if (chunkedPrompt != null) {
            val chunks = chunkedPrompt.optJSONArray("chunks")
            val pending = chunkedPrompt.optJSONArray("pendingInputs")
            val msgs = mutableListOf<ChatMessage>()
            if (chunks != null && chunks.length() > 0) {
                msgs += parseChunksArray(chunks, rawMode)
            }
            if (pending != null && pending.length() > 0) {
                msgs += parseChunksArray(pending, rawMode)
            }
            if (msgs.isNotEmpty()) {
                return listOf(buildResult(msgs, resolvedTitle, modelId, systemInstruction, resolvedSourceUrl))
            }
        }

        // 2. Direct chunks array at root
        val rootChunks = obj.optJSONArray("chunks")
        if (rootChunks != null && rootChunks.length() > 0) {
            val msgs = parseChunksArray(rootChunks, rawMode)
            if (msgs.isNotEmpty()) {
                return listOf(buildResult(msgs, resolvedTitle, modelId, systemInstruction, resolvedSourceUrl))
            }
        }

        // 3. Gemini API / AI Studio contents array
        val contents = obj.optJSONArray("contents")
        if (contents != null && contents.length() > 0) {
            val (msgs, pendingImages) = parseTurnArrayWithImages(contents, rawMode)
            if (msgs.isNotEmpty()) {
                return listOf(buildResult(msgs, resolvedTitle, modelId, systemInstruction, resolvedSourceUrl, pendingImages))
            }
        }

        // 4. Generic messages / turns / history array
        val genericArr = obj.optJSONArray("messages")
            ?: obj.optJSONArray("turns")
            ?: obj.optJSONArray("history")
        if (genericArr != null && genericArr.length() > 0) {
            val (msgs, pendingImages) = parseTurnArrayWithImages(genericArr, rawMode)
            if (msgs.isNotEmpty()) {
                return listOf(buildResult(msgs, resolvedTitle, modelId, systemInstruction, resolvedSourceUrl, pendingImages))
            }
        }

        // 5. ChatGPT mapping object
        val mapping = obj.optJSONObject("mapping")
        if (mapping != null) {
            val msgs = parseChatGptMapping(mapping)
            if (msgs.isNotEmpty()) {
                return listOf(buildResult(msgs, resolvedTitle, modelId, systemInstruction, resolvedSourceUrl))
            }
        }

        // 6. Prompt + response pair JSON
        val rawPromptField = obj.optString("prompt").trim()
            .takeIf { it.isNotEmpty() && !it.startsWith("{") }
            ?: obj.optString("input").trim().takeIf { it.isNotEmpty() && !it.startsWith("{") }
        val promptText = if (rawMode) rawPromptField else rawPromptField?.let(::stripBuildTelemetry)?.takeIf { it.isNotEmpty() }

        val rawResponseField = obj.optString("response").trim()
            .takeIf { it.isNotEmpty() && !it.startsWith("{") }
            ?: obj.optString("output").trim().takeIf { it.isNotEmpty() && !it.startsWith("{") }
        val responseText = if (rawMode) rawResponseField else rawResponseField?.let(::stripBuildTelemetry)?.takeIf { it.isNotEmpty() }

        if (promptText != null || responseText != null) {
            val now = System.currentTimeMillis()
            val pairMsgs = buildList {
                if (promptText != null) {
                    add(ChatMessage(id = UUID.randomUUID().toString(), role = ChatRole.USER, text = promptText, timestampMillis = now))
                }
                if (responseText != null) {
                    add(ChatMessage(id = UUID.randomUUID().toString(), role = ChatRole.MODEL, text = responseText, timestampMillis = now + 1))
                }
            }
            if (pairMsgs.isNotEmpty()) {
                return listOf(buildResult(pairMsgs, resolvedTitle, modelId, systemInstruction, resolvedSourceUrl))
            }
        }

        // 7. Nested container fallback (e.g. {"data": {...}} or {"payload": {...}})
        val nestedKeys = listOf("data", "payload", "conversation", "chat", "prompt")
        for (key in nestedKeys) {
            val childObj = obj.optJSONObject(key)
            if (childObj != null) {
                val nested = extractFromJsonObject(childObj, resolvedTitle, modelId, resolvedSourceUrl, depth + 1, rawMode)
                if (nested.isNotEmpty()) return nested
            }
        }

        return emptyList()
    }

    private fun parseJsonArrayAll(
        rawJson: String,
        preferredTitle: String?,
        fallbackModelId: String,
        sourceUrlOverride: String?,
        rawMode: Boolean = false
    ): List<ImportedChatResult> {
        val arr = runCatching { JSONArray(rawJson) }.getOrNull() ?: return emptyList()
        return extractFromJsonArray(arr, preferredTitle, fallbackModelId, sourceUrlOverride, depth = 0, rawMode = rawMode)
    }

    private fun extractFromJsonArray(
        arr: JSONArray,
        preferredTitle: String?,
        fallbackModelId: String,
        sourceUrlOverride: String?,
        depth: Int,
        rawMode: Boolean = false
    ): List<ImportedChatResult> {
        if (arr.length() == 0 || depth > 5) return emptyList()

        // Check if elements represent full conversation objects (ChatGPT conversations.json, multi-chat exports)
        val multiSessions = mutableListOf<ImportedChatResult>()
        var hasConversationObjects = false
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (
                item.has("mapping") ||
                item.has("chunkedPrompt") ||
                item.has("messages") ||
                item.has("contents") ||
                item.has("turns") ||
                item.has("history") ||
                item.has("chunks")
            ) {
                hasConversationObjects = true
                val itemTitle = if (arr.length() == 1) preferredTitle else null
                multiSessions += extractFromJsonObject(item, itemTitle, fallbackModelId, sourceUrlOverride, depth + 1, rawMode)
            }
        }
        if (hasConversationObjects) {
            return multiSessions
        }

        // Google Takeout Gemini Apps Activity array (`[{"header":..., "title":"Prompted ...", ...}]`)
        val takeoutMsgs = parseGoogleTakeoutActivityArray(arr)
        if (takeoutMsgs.isNotEmpty()) {
            return listOf(buildResult(takeoutMsgs, preferredTitle, fallbackModelId, null, sourceUrlOverride))
        }

        // Plain turn array (`[{"role":"user","text":"..."}, ...]`)
        val (msgs, pendingImages) = parseTurnArrayWithImages(arr, rawMode)
        if (msgs.isNotEmpty()) {
            return listOf(buildResult(msgs, preferredTitle, fallbackModelId, null, sourceUrlOverride, pendingImages))
        }
        return emptyList()
    }

    private fun parseGoogleTakeoutActivityArray(arr: JSONArray): List<ChatMessage> {
        val messages = mutableListOf<ChatMessage>()
        val now = System.currentTimeMillis()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val header = item.optString("header")
            val rawTitle = item.optString("title")
            if (!header.contains("Gemini", ignoreCase = true) && !rawTitle.startsWith("Prompted", ignoreCase = true)) {
                continue
            }
            val userPrompt = rawTitle
                .removePrefix("Prompted ")
                .removePrefix("prompted ")
                .trim()
            if (userPrompt.isNotBlank()) {
                messages += ChatMessage(
                    id = UUID.randomUUID().toString(),
                    role = ChatRole.USER,
                    text = userPrompt,
                    timestampMillis = now + messages.size
                )
            }
            val safeHtml = item.optJSONArray("safeHtmlItem")
            if (safeHtml != null) {
                for (j in 0 until safeHtml.length()) {
                    val html = safeHtml.optJSONObject(j)?.optString("html").orEmpty()
                    val plain = html
                        .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
                        .replace(Regex("</p>", RegexOption.IGNORE_CASE), "\n\n")
                        .replace(Regex("<[^>]+>"), "")
                        .trim()
                    if (plain.isNotBlank()) {
                        messages += ChatMessage(
                            id = UUID.randomUUID().toString(),
                            role = ChatRole.MODEL,
                            text = plain,
                            timestampMillis = now + messages.size
                        )
                    }
                }
            }
        }
        return messages
    }

    private fun parseChunksArray(chunks: JSONArray, rawMode: Boolean = false): List<ChatMessage> {
        val now = System.currentTimeMillis()
        val messages = mutableListOf<ChatMessage>()
        for (i in 0 until chunks.length()) {
            val chunk = chunks.optJSONObject(i) ?: continue
            if (chunk.optBoolean("isThought", false) || chunk.optBoolean("thought", false)) continue
            val rawExtracted = extractTextFromObj(chunk)
            val text = if (rawMode) rawExtracted else stripBuildTelemetry(rawExtracted)
            if (text.isBlank()) continue
            val rawRole = chunk.optString("role")
                .ifBlank { chunk.optString("author") }
                .ifBlank { if (i % 2 == 0) "user" else "model" }
            val role = mapRole(rawRole)
            messages += ChatMessage(
                id = UUID.randomUUID().toString(),
                role = role,
                text = text,
                timestampMillis = now + i
            )
        }
        return mergeConsecutiveSameRole(messages)
    }

    private fun parseTurnArrayWithImages(
        arr: JSONArray,
        rawMode: Boolean = false
    ): Pair<List<ChatMessage>, Map<String, List<PlaygroundExtractedImage>>> {
        val now = System.currentTimeMillis()
        val messages = mutableListOf<ChatMessage>()
        val pendingImages = mutableMapOf<String, List<PlaygroundExtractedImage>>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optBoolean("isThought", false) || item.optBoolean("thought", false)) continue
            val rawRole = item.optString("role")
                .ifBlank { item.optString("author") }
                .ifBlank { item.optString("sender") }
            if (rawRole.equals("system", ignoreCase = true)) continue
            val rawExtracted = extractTextFromObj(item)
            val text = if (rawMode) rawExtracted else stripBuildTelemetry(rawExtracted)
            val thoughtText = item.optString("thoughtText").trim()
            val imagesArr = item.optJSONArray("images")
            val turnImages = mutableListOf<PlaygroundExtractedImage>()
            if (imagesArr != null) {
                for (im in 0 until imagesArr.length()) {
                    val imgObj = imagesArr.optJSONObject(im) ?: continue
                    val dataUrl = imgObj.optString("dataUrl").trim()
                    val remoteUrl = imgObj.optString("remoteUrl").trim()
                    if (dataUrl.isBlank() && remoteUrl.isBlank()) continue
                    val mime = imgObj.optString("mimeType").trim().ifBlank { "image/png" }
                    val fileName = imgObj.optString("fileName").trim().ifBlank { "crop_${im + 1}.png" }
                    turnImages += PlaygroundExtractedImage(
                        fileName = fileName,
                        mimeType = mime,
                        dataUrl = dataUrl,
                        remoteUrl = remoteUrl,
                        alt = imgObj.optString("alt").trim()
                    )
                }
            }
            if (text.isBlank() && turnImages.isEmpty()) continue
            val msgId = UUID.randomUUID().toString()
            if (turnImages.isNotEmpty()) {
                pendingImages[msgId] = turnImages
            }
            messages += ChatMessage(
                id = msgId,
                role = mapRole(rawRole.ifBlank { if (i % 2 == 0) "user" else "model" }),
                text = text,
                thinkingText = thoughtText,
                timestampMillis = now + i
            )
        }
        return messages to pendingImages
    }

    private fun parseChatGptMapping(mapping: JSONObject): List<ChatMessage> {
        val collected = mutableListOf<Pair<Double, ChatMessage>>()
        val keys = mapping.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val node = mapping.optJSONObject(key) ?: continue
            val msgObj = node.optJSONObject("message") ?: continue
            val authorRole = msgObj.optJSONObject("author")?.optString("role").orEmpty()
            if (authorRole == "system" || authorRole == "tool") continue
            val contentObj = msgObj.optJSONObject("content")
            val parts = contentObj?.optJSONArray("parts")
            val text = buildString {
                if (parts != null) {
                    for (p in 0 until parts.length()) {
                        val partVal = parts.opt(p)
                        when (partVal) {
                            is String -> if (partVal.isNotBlank()) {
                                if (isNotEmpty()) append('\n')
                                append(partVal)
                            }
                            is JSONObject -> {
                                val t = partVal.optString("text")
                                if (t.isNotBlank()) {
                                    if (isNotEmpty()) append('\n')
                                    append(t)
                                }
                            }
                        }
                    }
                }
            }.trim()
            if (text.isEmpty()) continue
            val createTime = msgObj.optDouble("create_time", collected.size.toDouble())
            collected += createTime to ChatMessage(
                id = UUID.randomUUID().toString(),
                role = mapRole(authorRole),
                text = text,
                timestampMillis = (createTime * 1000).toLong().takeIf { it > 0 } ?: System.currentTimeMillis()
            )
        }
        return collected.sortedBy { it.first }.map { it.second }
    }

    private fun parseTranscriptOrStory(
        rawText: String,
        preferredTitle: String?,
        fallbackModelId: String,
        sourceUrl: String?,
        rawMode: Boolean = false
    ): ImportedChatResult? {
        val standaloneTimestampRegex = Regex("^[•·]?\\s*\\d{1,2}:\\d{2}(?:\\s*[AP]M)?\\s*$", RegexOption.IGNORE_CASE)
        val cleanedLines = if (rawMode) {
            rawText.lines()
        } else {
            rawText.lines().filterNot { line ->
                val trimmed = line.trim()
                val trimmedLower = trimmed.lowercase()
                trimmedLower in uiNoiseLines ||
                    standaloneTimestampRegex.matches(trimmed) ||
                    isBuildTelemetryLine(line)
            }
        }
        val cleanedRaw = if (rawMode) {
            rawText.trim()
        } else {
            stripInlineTimestampPrefix(stripBuildTelemetry(cleanedLines.joinToString("\n")))
        }
        if (cleanedRaw.isEmpty()) return null

        // Matches `User: hello`, `**Model:** hi`, `User 1:46 PM hello`, `Model • 11:33 AM\nhi`, and standalone headers
        val roleWithTimestampRegex = Regex(
            "^(?:#{1,4}\\s*|\\*\\*)?(User|Вы|Пользователь|Human|Prompt|You|Model|Gemini|Assistant|AI|Ответ)(?:\\*\\*)?(?:\\s*[•·]?\\s*\\d{1,2}:\\d{2}(?:\\s*[AP]M)?)(?:\\s*[:\\-–—]\\s*|\\s*)(.*)\$",
            RegexOption.IGNORE_CASE
        )
        val roleColonRegex = Regex(
            "^(?:#{1,4}\\s*|\\*\\*)?(User|Вы|Пользователь|Human|Prompt|You|Model|Gemini|Assistant|AI|Ответ)(?:\\*\\*)?\\s*:\\s*(.*)\$",
            RegexOption.IGNORE_CASE
        )
        val roleHeaderOnlyRegex = Regex(
            "^(?:#{1,4}\\s*|\\*\\*)?(User|Вы|Пользователь|Human|You|Model|Gemini|Assistant|AI|Ответ)(?:\\*\\*)?\\s*\$",
            RegexOption.IGNORE_CASE
        )

        val parsed = mutableListOf<ChatMessage>()
        var currentRole: ChatRole? = null
        val buffer = StringBuilder()
        val leadingBuffer = StringBuilder()
        val now = System.currentTimeMillis()

        fun flushTurn() {
            val content = if (rawMode) {
                buffer.toString().trim()
            } else {
                stripInlineTimestampPrefix(stripBuildTelemetry(buffer.toString()))
            }
            val role = currentRole
            if (role != null && content.isNotEmpty()) {
                parsed += ChatMessage(
                    id = UUID.randomUUID().toString(),
                    role = role,
                    text = content,
                    timestampMillis = now + parsed.size
                )
            }
            buffer.setLength(0)
        }

        fun flushLeadingIfNeeded() {
            if (leadingBuffer.isNotEmpty() && parsed.isEmpty()) {
                val leading = if (rawMode) {
                    leadingBuffer.toString().trim()
                } else {
                    stripInlineTimestampPrefix(stripBuildTelemetry(leadingBuffer.toString()))
                }
                if (leading.isNotEmpty()) {
                    parsed += ChatMessage(
                        id = UUID.randomUUID().toString(),
                        role = ChatRole.USER,
                        text = leading,
                        timestampMillis = now
                    )
                }
            }
            leadingBuffer.setLength(0)
        }

        cleanedLines.forEach { line ->
            val trimmedLine = line.trimEnd()
            val timestampMatch = roleWithTimestampRegex.find(trimmedLine)
            val colonMatch = if (timestampMatch == null) roleColonRegex.find(trimmedLine) else null
            val headerMatch = if (timestampMatch == null && colonMatch == null) {
                roleHeaderOnlyRegex.find(trimmedLine.trim())
            } else {
                null
            }

            when {
                timestampMatch != null -> {
                    flushLeadingIfNeeded()
                    flushTurn()
                    currentRole = classifyRoleLabel(timestampMatch.groupValues[1])
                    val inlineRemainder = timestampMatch.groupValues[2].trim()
                    if (inlineRemainder.isNotEmpty()) {
                        buffer.append(inlineRemainder)
                    }
                }
                colonMatch != null -> {
                    flushLeadingIfNeeded()
                    flushTurn()
                    currentRole = classifyRoleLabel(colonMatch.groupValues[1])
                    val inlineRemainder = colonMatch.groupValues[2].trim()
                    if (inlineRemainder.isNotEmpty()) {
                        buffer.append(inlineRemainder)
                    }
                }
                headerMatch != null -> {
                    flushLeadingIfNeeded()
                    flushTurn()
                    currentRole = classifyRoleLabel(headerMatch.groupValues[1])
                }
                currentRole != null -> {
                    if (buffer.isNotEmpty()) buffer.append('\n')
                    buffer.append(line)
                }
                else -> {
                    if (leadingBuffer.isNotEmpty()) leadingBuffer.append('\n')
                    leadingBuffer.append(line)
                }
            }
        }
        flushTurn()

        val finalMessages = if (parsed.isNotEmpty()) {
            parsed
        } else {
            // Plain story / article / prompt without role prefixes: import directly as the opening turn
            listOf(
                ChatMessage(
                    id = UUID.randomUUID().toString(),
                    role = ChatRole.USER,
                    text = cleanedRaw,
                    timestampMillis = now
                )
            )
        }

        return buildResult(finalMessages, preferredTitle, fallbackModelId, null, sourceUrl)
    }

    private fun classifyRoleLabel(rawLabel: String): ChatRole {
        val label = rawLabel.lowercase()
        return if (label in setOf("model", "gemini", "assistant", "ai", "ответ")) {
            ChatRole.MODEL
        } else {
            ChatRole.USER
        }
    }

    private fun mergeConsecutiveSameRole(messages: List<ChatMessage>): List<ChatMessage> {
        if (messages.size <= 1) return messages
        val merged = mutableListOf<ChatMessage>()
        for (msg in messages) {
            val prev = merged.lastOrNull()
            if (prev != null && prev.role == msg.role) {
                merged[merged.lastIndex] = prev.copy(
                    text = "${prev.text}\n\n${msg.text}".trim()
                )
            } else {
                merged += msg
            }
        }
        return merged
    }

    private fun extractSystemInstruction(obj: JSONObject): String? {
        val sys = obj.opt("systemInstruction")
            ?: obj.optJSONObject("runSettings")?.opt("systemInstruction")
            ?: return null
        return when (sys) {
            is String -> sys.trim().takeIf { it.isNotEmpty() }
            is JSONObject -> extractTextFromObj(sys).takeIf { it.isNotBlank() }
            else -> null
        }
    }

    private fun extractModelId(obj: JSONObject): String? {
        val raw = obj.optJSONObject("runSettings")?.optString("model")?.takeIf { it.isNotBlank() }
            ?: obj.optString("model")
        val clean = raw.removePrefix("models/").trim()
        return clean.takeIf { it.isNotEmpty() && StudioCatalog.geminiModels.any { m -> m.id == it } }
    }

    private fun extractTextFromObj(obj: JSONObject): String {
        val directText = obj.optString("text").takeIf { it.isNotBlank() }
            ?: obj.optString("content").takeIf { it.isNotBlank() && !it.startsWith("{") }
        if (!directText.isNullOrBlank()) return directText.trim()

        val parts = obj.optJSONArray("parts") ?: obj.optJSONObject("content")?.optJSONArray("parts")
        if (parts != null) {
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.opt(i)
                when (p) {
                    is JSONObject -> {
                        if (!p.optBoolean("thought", false)) {
                            val t = p.optString("text")
                            if (t.isNotEmpty()) {
                                if (sb.isNotEmpty()) sb.append('\n')
                                sb.append(t)
                            }
                            val execCode = p.optJSONObject("executableCode")
                            if (execCode != null) {
                                val lang = execCode.optString("language", "python").lowercase()
                                val code = execCode.optString("code", "").trimEnd()
                                if (code.isNotEmpty()) {
                                    if (sb.isNotEmpty()) sb.append('\n')
                                    sb.append("```").append(lang).append('\n').append(code).append("\n```")
                                }
                            }
                            val execResult = p.optJSONObject("codeExecutionResult")
                            if (execResult != null) {
                                val output = execResult.optString("output", "").trimEnd()
                                if (output.isNotEmpty()) {
                                    if (sb.isNotEmpty()) sb.append('\n')
                                    sb.append("> **Результат выполнения:**\n```text\n").append(output).append("\n```")
                                }
                            }
                        }
                    }
                    is String -> if (p.isNotEmpty()) {
                        if (sb.isNotEmpty()) sb.append('\n')
                        sb.append(p)
                    }
                }
            }
            return sb.toString().trim()
        }
        return ""
    }

    private fun mapRole(rawRole: String): ChatRole {
        val r = rawRole.trim().lowercase()
        return if (r == "model" || r == "assistant" || r == "gemini" || r == "ai") {
            ChatRole.MODEL
        } else {
            ChatRole.USER
        }
    }

    private fun sanitizeTitle(rawTitle: String?): String? {
        val cleaned = rawTitle
            ?.replace(Regex("\\s*[|–—-]\\s*Google AI Studio.*$", RegexOption.IGNORE_CASE), "")
            ?.replace(Regex("\\s*[|–—-]\\s*AI Studio.*$", RegexOption.IGNORE_CASE), "")
            ?.replace(Regex("\\s*[|–—-]\\s*(Arena|LMArena).*$", RegexOption.IGNORE_CASE), "")
            ?.trim()
            ?.takeIf { it.isNotBlank() && it.lowercase() !in genericPageTitles }
        return cleaned
    }

    private fun buildResult(
        messages: List<ChatMessage>,
        preferredTitle: String?,
        fallbackModelId: String,
        systemInstruction: String?,
        sourceUrl: String? = null,
        pendingImagesByMessageId: Map<String, List<PlaygroundExtractedImage>> = emptyMap()
    ): ImportedChatResult {
        val autoTitle = sanitizeTitle(preferredTitle) ?: deriveSessionTitle(messages)
        val hasHtmlBuild = messages.any {
            it.text.contains("<!DOCTYPE html", ignoreCase = true) ||
                it.text.contains("```html", ignoreCase = true)
        }
        val session = ChatSession(
            id = UUID.randomUUID().toString(),
            title = autoTitle,
            modelId = StudioCatalog.modelById(fallbackModelId).id,
            isBuildMode = hasHtmlBuild,
            updatedAtMillis = System.currentTimeMillis(),
            messages = messages,
            sourceUrl = sourceUrl?.trim()?.takeIf { it.isNotBlank() && it != "null" }
        )
        return ImportedChatResult(
            session = session,
            systemInstruction = systemInstruction,
            pendingImagesByMessageId = pendingImagesByMessageId
        )
    }

    fun deriveSessionTitle(messages: List<ChatMessage>): String {
        val seed = messages.firstOrNull { it.role == ChatRole.USER && it.text.isNotBlank() }?.text
            ?: messages.firstOrNull { it.text.isNotBlank() }?.text
            ?: "Импортированный чат"
        val singleLine = seed.replace(Regex("\\s+"), " ").trim()
        return if (singleLine.length <= 44) singleLine else singleLine.take(43).trimEnd() + "…"
    }
}
