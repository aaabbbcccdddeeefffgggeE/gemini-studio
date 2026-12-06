package com.example.data

import com.example.model.ChatMessage
import com.example.model.ChatRole
import com.example.model.ChatSession
import com.example.model.StudioCatalog
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ImportedChatResult(
    val session: ChatSession,
    val systemInstruction: String? = null
)

/**
 * Parses exported conversations or stories from:
 * - Google AI Studio JSON (`chunkedPrompt.chunks`, `contents`)
 * - ChatGPT / OpenAI / Gemini generic JSON (`messages`, `mapping`, array of turns)
 * - Plain-text or Markdown transcripts (`User:` / `Model:` / `Gemini:` / `Вы:`)
 * - Raw plain-text story or prompt notes (imported as the starting turn)
 */
object ChatHistoryImporter {

    fun parse(
        rawContent: String,
        preferredTitle: String? = null,
        fallbackModelId: String = StudioCatalog.geminiModels.first().id
    ): ImportedChatResult? {
        val trimmed = rawContent.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("{")) {
            parseJsonObject(trimmed, preferredTitle, fallbackModelId)?.let { return it }
        } else if (trimmed.startsWith("[")) {
            parseJsonArray(trimmed, preferredTitle, fallbackModelId)?.let { return it }
        }

        return parseTranscriptOrStory(trimmed, preferredTitle, fallbackModelId)
    }

    private fun parseJsonObject(
        rawJson: String,
        preferredTitle: String?,
        fallbackModelId: String
    ): ImportedChatResult? {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null

        val systemInstruction = extractSystemInstruction(obj)
        val jsonTitle = obj.optString("title").takeIf { it.isNotBlank() }
            ?: obj.optString("name").takeIf { it.isNotBlank() }

        // 1. Google AI Studio format: chunkedPrompt.chunks
        val chunkedPrompt = obj.optJSONObject("chunkedPrompt")
        val chunks = chunkedPrompt?.optJSONArray("chunks")
        if (chunks != null && chunks.length() > 0) {
            val msgs = parseChunksArray(chunks)
            if (msgs.isNotEmpty()) {
                return buildResult(msgs, preferredTitle ?: jsonTitle, fallbackModelId, systemInstruction)
            }
        }

        // 2. Gemini API / AI Studio contents array
        val contents = obj.optJSONArray("contents")
        if (contents != null && contents.length() > 0) {
            val msgs = parseTurnArray(contents)
            if (msgs.isNotEmpty()) {
                return buildResult(msgs, preferredTitle ?: jsonTitle, fallbackModelId, systemInstruction)
            }
        }

        // 3. Generic messages / turns / history array
        val genericArr = obj.optJSONArray("messages")
            ?: obj.optJSONArray("turns")
            ?: obj.optJSONArray("history")
        if (genericArr != null && genericArr.length() > 0) {
            val msgs = parseTurnArray(genericArr)
            if (msgs.isNotEmpty()) {
                return buildResult(msgs, preferredTitle ?: jsonTitle, fallbackModelId, systemInstruction)
            }
        }

        // 4. ChatGPT mapping object
        val mapping = obj.optJSONObject("mapping")
        if (mapping != null) {
            val msgs = parseChatGptMapping(mapping)
            if (msgs.isNotEmpty()) {
                return buildResult(msgs, preferredTitle ?: jsonTitle, fallbackModelId, systemInstruction)
            }
        }

        return null
    }

    private fun parseJsonArray(
        rawJson: String,
        preferredTitle: String?,
        fallbackModelId: String
    ): ImportedChatResult? {
        val arr = runCatching { JSONArray(rawJson) }.getOrNull() ?: return null
        if (arr.length() == 0) return null

        // ChatGPT export array of conversations -> take the first non-empty conversation
        val firstObj = arr.optJSONObject(0)
        if (firstObj != null && (firstObj.has("mapping") || firstObj.has("messages") || firstObj.has("chunkedPrompt"))) {
            for (i in 0 until arr.length()) {
                val conv = arr.optJSONObject(i) ?: continue
                val parsed = parseJsonObject(conv.toString(), preferredTitle, fallbackModelId)
                if (parsed != null && parsed.session.messages.isNotEmpty()) {
                    return parsed
                }
            }
        }

        val msgs = parseTurnArray(arr)
        if (msgs.isNotEmpty()) {
            return buildResult(msgs, preferredTitle, fallbackModelId, null)
        }
        return null
    }

    private fun parseChunksArray(chunks: JSONArray): List<ChatMessage> {
        val now = System.currentTimeMillis()
        val messages = mutableListOf<ChatMessage>()
        for (i in 0 until chunks.length()) {
            val chunk = chunks.optJSONObject(i) ?: continue
            if (chunk.optBoolean("isThought", false)) continue
            val text = extractTextFromObj(chunk)
            if (text.isBlank()) continue
            val role = mapRole(chunk.optString("role", "user"))
            messages += ChatMessage(
                id = UUID.randomUUID().toString(),
                role = role,
                text = text,
                timestampMillis = now + i
            )
        }
        return messages
    }

    private fun parseTurnArray(arr: JSONArray): List<ChatMessage> {
        val now = System.currentTimeMillis()
        val messages = mutableListOf<ChatMessage>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val rawRole = item.optString("role")
                .ifBlank { item.optString("author") }
                .ifBlank { item.optString("sender") }
            if (rawRole.equals("system", ignoreCase = true)) continue
            val text = extractTextFromObj(item)
            if (text.isBlank()) continue
            messages += ChatMessage(
                id = UUID.randomUUID().toString(),
                role = mapRole(rawRole.ifBlank { if (i % 2 == 0) "user" else "model" }),
                text = text,
                timestampMillis = now + i
            )
        }
        return messages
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
                        if (partVal is String && partVal.isNotBlank()) {
                            if (isNotEmpty()) append('\n')
                            append(partVal)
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
        fallbackModelId: String
    ): ImportedChatResult {
        val roleRegex = Regex(
            "^(?:#{1,4}\\s*|\\*\\*)?(User|Вы|Пользователь|Human|Prompt|You|Model|Gemini|Assistant|AI|Ответ)(?:\\*\\*)?\\s*:\\s*(.*)\$",
            RegexOption.IGNORE_CASE
        )

        val parsed = mutableListOf<ChatMessage>()
        var currentRole: ChatRole? = null
        val buffer = StringBuilder()
        val now = System.currentTimeMillis()

        fun flushTurn() {
            val content = buffer.toString().trim()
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

        rawText.lines().forEach { line ->
            val match = roleRegex.find(line.trimEnd())
            if (match != null) {
                flushTurn()
                val label = match.groupValues[1].lowercase()
                currentRole = if (label in setOf("model", "gemini", "assistant", "ai", "ответ")) {
                    ChatRole.MODEL
                } else {
                    ChatRole.USER
                }
                val inlineRemainder = match.groupValues[2].trim()
                if (inlineRemainder.isNotEmpty()) {
                    buffer.append(inlineRemainder)
                }
            } else if (currentRole != null) {
                if (buffer.isNotEmpty()) buffer.append('\n')
                buffer.append(line)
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
                    text = rawText,
                    timestampMillis = now
                )
            )
        }

        return buildResult(finalMessages, preferredTitle, fallbackModelId, null)
    }

    private fun extractSystemInstruction(obj: JSONObject): String? {
        val sys = obj.opt("systemInstruction") ?: return null
        return when (sys) {
            is String -> sys.trim().takeIf { it.isNotEmpty() }
            is JSONObject -> extractTextFromObj(sys).takeIf { it.isNotBlank() }
            else -> null
        }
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

    private fun buildResult(
        messages: List<ChatMessage>,
        preferredTitle: String?,
        fallbackModelId: String,
        systemInstruction: String?
    ): ImportedChatResult {
        val autoTitle = preferredTitle?.trim()?.takeIf { it.isNotBlank() }
            ?: deriveSessionTitle(messages)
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
            messages = messages
        )
        return ImportedChatResult(session = session, systemInstruction = systemInstruction)
    }

    fun deriveSessionTitle(messages: List<ChatMessage>): String {
        val seed = messages.firstOrNull { it.role == ChatRole.USER && it.text.isNotBlank() }?.text
            ?: messages.firstOrNull { it.text.isNotBlank() }?.text
            ?: "Импортированный чат"
        val singleLine = seed.replace(Regex("\\s+"), " ").trim()
        return if (singleLine.length <= 44) singleLine else singleLine.take(43).trimEnd() + "…"
    }
}
