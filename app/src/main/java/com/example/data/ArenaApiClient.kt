package com.example.data

import android.util.Base64
import com.example.model.ChatAttachment
import com.example.model.ChatMessage
import com.example.model.ChatRole
import com.example.model.StudioCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

sealed class ArenaStreamEvent {
    data class Delta(val text: String) : ArenaStreamEvent()
    data class ThoughtDelta(val text: String) : ArenaStreamEvent()
    data class StatusNotice(val message: String) : ArenaStreamEvent()
    data class Error(val message: String) : ArenaStreamEvent()
    data object Completed : ArenaStreamEvent()
}

sealed class ArenaKeyCheckResult {
    data class Valid(val resolvedModelId: String) : ArenaKeyCheckResult()
    data class Invalid(val reason: String) : ArenaKeyCheckResult()
}

data class ParsedArenaChunk(
    val textDelta: String? = null,
    val thoughtDelta: String? = null
)

object ArenaApiClient {

    private const val BASE_URL = StudioCatalog.ARENA_API_BASE_URL
    private const val MAX_504_RETRIES = 3

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    suspend fun verifyApiKeyAndResolveModel(apiKey: String): ArenaKeyCheckResult =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val cleanKey = apiKey.trim()
            if (cleanKey.isEmpty()) {
                return@withContext ArenaKeyCheckResult.Invalid("Введите Arena API-ключ")
            }
            try {
                val request = Request.Builder()
                    .url("$BASE_URL/models")
                    .addHeader("Authorization", "Bearer $cleanKey")
                    .addHeader("x-api-key", cleanKey)
                    .get()
                    .build()

                client.newCall(request).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext ArenaKeyCheckResult.Invalid(
                            parseArenaErrorMessage(resp.code, body)
                        )
                    }
                    val resolved = resolveClaude55HighFromModelsJson(body)
                        ?: StudioCatalog.ARENA_CLAUDE_MODEL_ID
                    ArenaKeyCheckResult.Valid(resolved)
                }
            } catch (t: Throwable) {
                ArenaKeyCheckResult.Invalid(
                    t.localizedMessage?.takeIf { it.isNotBlank() } ?: "Не удалось проверить Arena API-ключ"
                )
            }
        }

    internal fun resolveClaude55HighFromModelsJson(rawJson: String): String? {
        return runCatching {
            val data = JSONObject(rawJson).optJSONArray("data") ?: return@runCatching null
            val ids = (0 until data.length()).mapNotNull { idx ->
                data.optJSONObject(idx)?.optString("id")?.takeIf { it.isNotBlank() }
            }
            ids.firstOrNull { it.equals("claude-opus-5-5-high", ignoreCase = true) }
                ?: ids.firstOrNull { id ->
                    val l = id.lowercase()
                    l.contains("claude") && (l.contains("5-5") || l.contains("5.5")) && l.contains("high")
                }
                ?: ids.firstOrNull { id ->
                    val l = id.lowercase()
                    l.contains("claude") && (l.contains("5-5") || l.contains("5.5"))
                }
        }.getOrNull()
    }

    fun streamChatCompletion(
        apiKey: String,
        modelId: String = StudioCatalog.ARENA_CLAUDE_MODEL_ID,
        history: List<ChatMessage>,
        latestUserText: String,
        latestAttachments: List<ChatAttachment> = emptyList(),
        retryDelayMs: Long = 5_000L
    ): Flow<ArenaStreamEvent> = flow {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            emit(
                ArenaStreamEvent.Error(
                    "Arena API-ключ не задан. Получите ключ на platform.arena.ai и вставьте его в поле выше."
                )
            )
            return@flow
        }

        val resolvedModel = modelId.trim().ifBlank { StudioCatalog.ARENA_CLAUDE_MODEL_ID }
        val payload = buildChatCompletionsPayload(
            modelId = resolvedModel,
            history = history,
            latestUserText = latestUserText,
            latestAttachments = latestAttachments
        )
        val payloadBytes = payload.toString().toByteArray(Charsets.UTF_8)

        var attempt = 0
        while (attempt <= MAX_504_RETRIES) {
            val request = Request.Builder()
                .url("$BASE_URL/chat/completions")
                .addHeader("Authorization", "Bearer $cleanKey")
                .addHeader("x-api-key", cleanKey)
                .addHeader("Accept", "text/event-stream")
                .post(payloadBytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            try {
                var retry504 = false
                var receivedAny = false

                client.newCall(request).execute().use { response ->
                    val code = response.code
                    if (code == 504) {
                        if (attempt < MAX_504_RETRIES) {
                            retry504 = true
                        } else {
                            emit(
                                ArenaStreamEvent.Error(
                                    "Error 504: Arena API перегружен (таймаут шлюза) после $MAX_504_RETRIES повторов."
                                )
                            )
                            return@flow
                        }
                    } else if (!response.isSuccessful) {
                        val errBody = response.body?.string().orEmpty()
                        emit(ArenaStreamEvent.Error(parseArenaErrorMessage(code, errBody)))
                        return@flow
                    } else {
                        val stream = response.body?.byteStream()
                        if (stream == null) {
                            emit(ArenaStreamEvent.Error("Пустой поток ответа от Arena API."))
                            return@flow
                        }
                        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                            val dataBuffer = StringBuilder()
                            while (currentCoroutineContext().isActive) {
                                val line = reader.readLine() ?: break
                                if (line.startsWith("data:")) {
                                    val jsonPart = line.removePrefix("data:").trim()
                                    if (jsonPart == "[DONE]") {
                                        if (dataBuffer.isNotEmpty()) {
                                            val parsed = parseSseChunk(dataBuffer.toString())
                                            dataBuffer.setLength(0)
                                            if (parsed != null) {
                                                if (!parsed.thoughtDelta.isNullOrEmpty()) {
                                                    receivedAny = true
                                                    emit(ArenaStreamEvent.ThoughtDelta(parsed.thoughtDelta))
                                                }
                                                if (!parsed.textDelta.isNullOrEmpty()) {
                                                    receivedAny = true
                                                    emit(ArenaStreamEvent.Delta(parsed.textDelta))
                                                }
                                            }
                                        }
                                        continue
                                    }
                                    if (dataBuffer.isNotEmpty()) dataBuffer.append('\n')
                                    dataBuffer.append(jsonPart)
                                } else if (line.isBlank() && dataBuffer.isNotEmpty()) {
                                    val parsed = parseSseChunk(dataBuffer.toString())
                                    dataBuffer.setLength(0)
                                    if (parsed != null) {
                                        if (!parsed.thoughtDelta.isNullOrEmpty()) {
                                            receivedAny = true
                                            emit(ArenaStreamEvent.ThoughtDelta(parsed.thoughtDelta))
                                        }
                                        if (!parsed.textDelta.isNullOrEmpty()) {
                                            receivedAny = true
                                            emit(ArenaStreamEvent.Delta(parsed.textDelta))
                                        }
                                    }
                                }
                            }
                            if (dataBuffer.isNotEmpty()) {
                                val parsed = parseSseChunk(dataBuffer.toString())
                                if (parsed != null) {
                                    if (!parsed.thoughtDelta.isNullOrEmpty()) {
                                        receivedAny = true
                                        emit(ArenaStreamEvent.ThoughtDelta(parsed.thoughtDelta))
                                    }
                                    if (!parsed.textDelta.isNullOrEmpty()) {
                                        receivedAny = true
                                        emit(ArenaStreamEvent.Delta(parsed.textDelta))
                                    }
                                }
                            }
                        }
                    }
                }

                if (retry504) {
                    val retrySec = (retryDelayMs / 1000L).coerceAtLeast(1L)
                    emit(
                        ArenaStreamEvent.StatusNotice(
                            "Error 504: Модель в Arena сейчас перегружена. Повтор через $retrySec секунд… (${attempt + 1}/$MAX_504_RETRIES)"
                        )
                    )
                    delay(retryDelayMs)
                    attempt++
                    continue
                }

                if (!receivedAny) {
                    emit(ArenaStreamEvent.Error("Arena API вернул пустой ответ."))
                } else {
                    emit(ArenaStreamEvent.Completed)
                }
                return@flow
            } catch (t: Throwable) {
                emit(
                    ArenaStreamEvent.Error(
                        t.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: "Ошибка сети при обращении к api.arena.ai"
                    )
                )
                return@flow
            }
        }
    }.flowOn(Dispatchers.IO)

    internal fun buildChatCompletionsPayload(
        modelId: String = StudioCatalog.ARENA_CLAUDE_MODEL_ID,
        history: List<ChatMessage>,
        latestUserText: String,
        latestAttachments: List<ChatAttachment> = emptyList()
    ): JSONObject {
        val messagesArr = JSONArray()
        history.filter { !it.isError && it.text.isNotBlank() }.forEach { msg ->
            messagesArr.put(
                JSONObject()
                    .put("role", if (msg.role == ChatRole.USER) "user" else "assistant")
                    .put("content", msg.text)
            )
        }

        val imageAttachments = latestAttachments.filter { it.isImage && it.base64Data.isNotBlank() }
        val textFiles = latestAttachments.filter { !it.isImage && !it.isVideo && !it.isAudio && it.base64Data.isNotBlank() }

        val fullUserPrompt = buildString {
            textFiles.forEach { fileAtt ->
                val decoded = runCatching {
                    String(Base64.decode(fileAtt.base64Data, Base64.DEFAULT), Charsets.UTF_8)
                }.getOrNull()
                if (!decoded.isNullOrBlank()) {
                    append("Прикреплённый файл (${fileAtt.fileName}):\n```\n")
                    append(decoded)
                    append("\n```\n\n")
                }
            }
            append(latestUserText.ifBlank { "Проанализируй изображение." })
        }.trim()

        if (imageAttachments.isEmpty()) {
            messagesArr.put(
                JSONObject()
                    .put("role", "user")
                    .put("content", fullUserPrompt)
            )
        } else {
            val contentParts = JSONArray().apply {
                put(JSONObject().put("type", "text").put("text", fullUserPrompt))
                imageAttachments.forEach { img ->
                    put(
                        JSONObject()
                            .put("type", "image_url")
                            .put(
                                "image_url",
                                JSONObject().put("url", "data:${img.mimeType};base64,${img.base64Data}")
                            )
                    )
                }
            }
            messagesArr.put(
                JSONObject()
                    .put("role", "user")
                    .put("content", contentParts)
            )
        }

        return JSONObject()
            .put("model", modelId)
            .put("stream", true)
            .put("reasoning_effort", "high")
            .put("messages", messagesArr)
    }

    internal fun parseSseChunk(rawJson: String): ParsedArenaChunk? {
        return runCatching {
            val json = JSONObject(rawJson)
            val choices = json.optJSONArray("choices")
            if (choices != null && choices.length() > 0) {
                val delta = choices.optJSONObject(0)?.optJSONObject("delta")
                    ?: choices.optJSONObject(0)?.optJSONObject("message")
                    ?: return@runCatching null
                val content = delta.optString("content", "").takeIf { it.isNotEmpty() && it != "null" }
                val reasoning = delta.optString("reasoning_content", "")
                    .ifEmpty { delta.optString("reasoning", "") }
                    .ifEmpty { delta.optString("thinking", "") }
                    .takeIf { it.isNotEmpty() && it != "null" }
                if (content != null || reasoning != null) {
                    return@runCatching ParsedArenaChunk(textDelta = content, thoughtDelta = reasoning)
                }
            }
            // Fallback for Anthropic Messages delta format if proxy emits it
            val deltaObj = json.optJSONObject("delta")
            if (deltaObj != null) {
                val text = deltaObj.optString("text", "").takeIf { it.isNotEmpty() }
                val thought = deltaObj.optString("thinking", "").takeIf { it.isNotEmpty() }
                if (text != null || thought != null) {
                    return@runCatching ParsedArenaChunk(textDelta = text, thoughtDelta = thought)
                }
            }
            null
        }.getOrNull()
    }

    internal fun parseArenaErrorMessage(statusCode: Int, rawBody: String): String {
        val apiMsg = runCatching {
            val obj = JSONObject(rawBody)
            obj.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                ?: obj.optString("message").takeIf { it.isNotBlank() }
        }.getOrNull()

        return when (statusCode) {
            401 -> "Неверный Arena API-ключ (401). Проверьте ключ на platform.arena.ai."
            402, 403 -> "Доступ отклонён ($statusCode): ${apiMsg ?: "В Arena API бесплатные стартовые кредиты обычно привязаны к coding-router-preview; для Claude 5.5 High требуется пополнение баланса на platform.arena.ai."}"
            404 -> "Модель не найдена в Arena API (404): ${apiMsg ?: "Попробуйте проверить доступный ID модели на platform.arena.ai."}"
            429 -> "Превышен лимит запросов Arena API (429). Повторите чуть позже."
            504 -> "Error 504: Шлюз Arena API перегружен (таймаут)."
            else -> apiMsg?.let { "Ошибка Arena API ($statusCode): $it" } ?: "Ошибка Arena API (HTTP $statusCode)"
        }
    }
}
