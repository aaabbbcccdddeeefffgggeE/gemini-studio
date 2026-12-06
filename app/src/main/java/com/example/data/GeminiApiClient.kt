package com.example.data

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import com.example.model.ChatAttachment
import com.example.model.ChatMessage
import com.example.model.ChatRole
import com.example.model.StudioCatalog
import com.example.model.ThinkingLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

sealed class GeminiStreamEvent {
    data class Delta(val text: String) : GeminiStreamEvent()
    data class Error(val message: String) : GeminiStreamEvent()
    data object Completed : GeminiStreamEvent()
}

sealed class ApiKeyCheckResult {
    data object Valid : ApiKeyCheckResult()
    data class Invalid(val reason: String) : ApiKeyCheckResult()
}

object GeminiApiClient {

    private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
    private const val LIVE_WS_BASE_URL =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    private val wsClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    fun streamGenerateContent(
        apiKey: String,
        modelId: String,
        history: List<ChatMessage>,
        latestUserText: String,
        latestAttachment: ChatAttachment?,
        systemInstruction: String,
        thinkingLevel: ThinkingLevel = ThinkingLevel.HIGH
    ): Flow<GeminiStreamEvent> {
        val modelOption = StudioCatalog.modelById(modelId)
        val effectiveLevel = resolveEffectiveThinkingLevel(modelOption.id, thinkingLevel)
        return if (modelOption.isLive || modelId.contains("live", ignoreCase = true)) {
            streamLiveWebSocket(
                apiKey = apiKey,
                modelId = modelId,
                history = history,
                latestUserText = latestUserText,
                latestAttachment = latestAttachment,
                systemInstruction = systemInstruction,
                thinkingLevel = effectiveLevel
            )
        } else {
            streamSseGenerateContent(
                apiKey = apiKey,
                modelId = modelId,
                history = history,
                latestUserText = latestUserText,
                latestAttachment = latestAttachment,
                systemInstruction = systemInstruction,
                thinkingLevel = effectiveLevel
            )
        }
    }

    internal fun resolveEffectiveThinkingLevel(
        modelId: String,
        requested: ThinkingLevel
    ): ThinkingLevel {
        val modelOption = StudioCatalog.modelById(modelId)
        return if (requested == ThinkingLevel.XHIGH && !modelOption.supportsXHighThinking) {
            ThinkingLevel.HIGH
        } else {
            requested
        }
    }

    private fun streamSseGenerateContent(
        apiKey: String,
        modelId: String,
        history: List<ChatMessage>,
        latestUserText: String,
        latestAttachment: ChatAttachment?,
        systemInstruction: String,
        thinkingLevel: ThinkingLevel
    ): Flow<GeminiStreamEvent> = flow {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            emit(GeminiStreamEvent.Error("API-ключ не задан. Нажмите «Ключ API» и вставьте ключ из aistudio.google.com/apikey."))
            return@flow
        }

        val endpoint = "$BASE_URL/models/${modelId}:streamGenerateContent?alt=sse"
        val payload = buildRequestPayload(
            history = history,
            latestUserText = latestUserText,
            latestAttachment = latestAttachment,
            systemInstruction = systemInstruction,
            thinkingLevel = thinkingLevel
        )

        var connection: HttpURLConnection? = null
        try {
            connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 20_000
                readTimeout = 90_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("x-goog-api-key", cleanKey)
            }

            connection.outputStream.use { out ->
                out.write(payload.toString().toByteArray(Charsets.UTF_8))
                out.flush()
            }

            val code = connection.responseCode
            if (code !in 200..299) {
                val errorBody = runCatching {
                    connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull().orEmpty()
                emit(GeminiStreamEvent.Error(parseApiErrorMessage(code, errorBody)))
                return@flow
            }

            var receivedAnyText = false
            BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use { reader ->
                val dataBuffer = StringBuilder()
                while (currentCoroutineContext().isActive) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("data:")) {
                        val jsonPart = line.removePrefix("data:").trim()
                        if (jsonPart == "[DONE]") continue
                        if (dataBuffer.isNotEmpty()) dataBuffer.append('\n')
                        dataBuffer.append(jsonPart)
                    } else if (line.isBlank() && dataBuffer.isNotEmpty()) {
                        val chunkText = extractTextFromChunk(dataBuffer.toString())
                        dataBuffer.setLength(0)
                        if (!chunkText.isNullOrEmpty()) {
                            receivedAnyText = true
                            emit(GeminiStreamEvent.Delta(chunkText))
                        }
                    }
                }
                if (dataBuffer.isNotEmpty()) {
                    val chunkText = extractTextFromChunk(dataBuffer.toString())
                    if (!chunkText.isNullOrEmpty()) {
                        receivedAnyText = true
                        emit(GeminiStreamEvent.Delta(chunkText))
                    }
                }
            }

            if (!receivedAnyText) {
                emit(GeminiStreamEvent.Error("Модель вернула пустой ответ. Попробуйте переформулировать запрос."))
            } else {
                emit(GeminiStreamEvent.Completed)
            }
        } catch (t: Throwable) {
            emit(
                GeminiStreamEvent.Error(
                    t.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: "Ошибка сети при обращении к Gemini API"
                )
            )
        } finally {
            connection?.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    private fun streamLiveWebSocket(
        apiKey: String,
        modelId: String,
        history: List<ChatMessage>,
        latestUserText: String,
        latestAttachment: ChatAttachment?,
        systemInstruction: String,
        thinkingLevel: ThinkingLevel
    ): Flow<GeminiStreamEvent> = callbackFlow {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            trySend(GeminiStreamEvent.Error("API-ключ не задан. Нажмите «Ключ API» и вставьте ключ из aistudio.google.com/apikey."))
            close()
            return@callbackFlow
        }

        val finished = AtomicBoolean(false)
        val receivedAnyText = AtomicBoolean(false)
        val sentPrompt = AtomicBoolean(false)
        val audioPlayer = LivePcmAudioPlayer()

        val wsUrl = "$LIVE_WS_BASE_URL?key=$cleanKey"
        val request = Request.Builder().url(wsUrl).build()

        val setupJson = buildLiveSetupPayload(
            modelId = modelId,
            systemInstruction = systemInstruction,
            thinkingLevel = thinkingLevel.apiValue.lowercase()
        ).toString()

        val clientContentJson = buildLiveClientContentPayload(
            history = history,
            latestUserText = latestUserText,
            latestAttachment = latestAttachment
        ).toString()

        val webSocket = wsClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(setupJson)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleLiveFrame(webSocket, text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    handleLiveFrame(webSocket, bytes.utf8())
                }

                private fun handleLiveFrame(webSocket: WebSocket, rawJson: String) {
                    val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return

                    val errObj = json.optJSONObject("error")
                    if (errObj != null) {
                        val msg = errObj.optString("message").takeIf { it.isNotBlank() }
                            ?: "Ошибка Gemini Live API"
                        if (finished.compareAndSet(false, true)) {
                            trySend(GeminiStreamEvent.Error(msg))
                            webSocket.close(1000, "error")
                            close()
                        }
                        return
                    }

                    if (json.has("setupComplete") && sentPrompt.compareAndSet(false, true)) {
                        webSocket.send(clientContentJson)
                        return
                    }

                    val serverContent = json.optJSONObject("serverContent") ?: return

                    val outputTranscription = serverContent.optJSONObject("outputTranscription")
                    val transcriptText = outputTranscription?.optString("text").orEmpty()
                    if (transcriptText.isNotEmpty()) {
                        receivedAnyText.set(true)
                        trySend(GeminiStreamEvent.Delta(transcriptText))
                    }

                    val modelTurn = serverContent.optJSONObject("modelTurn")
                    val parts = modelTurn?.optJSONArray("parts")
                    if (parts != null) {
                        for (i in 0 until parts.length()) {
                            val part = parts.optJSONObject(i) ?: continue
                            if (!part.optBoolean("thought", false)) {
                                val text = part.optString("text", "")
                                if (text.isNotEmpty() && transcriptText.isEmpty()) {
                                    receivedAnyText.set(true)
                                    trySend(GeminiStreamEvent.Delta(text))
                                }
                            }
                            val inlineData = part.optJSONObject("inlineData")
                            if (inlineData != null) {
                                val mime = inlineData.optString("mimeType", "")
                                val b64 = inlineData.optString("data", "")
                                if (mime.startsWith("audio/pcm", ignoreCase = true) && b64.isNotEmpty()) {
                                    audioPlayer.enqueueBase64Pcm(b64)
                                }
                            }
                        }
                    }

                    if (serverContent.optBoolean("turnComplete", false)) {
                        if (finished.compareAndSet(false, true)) {
                            if (!receivedAnyText.get()) {
                                trySend(GeminiStreamEvent.Delta("Голосовой ответ Live воспроизведён."))
                            }
                            trySend(GeminiStreamEvent.Completed)
                            webSocket.close(1000, "done")
                            close()
                        }
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                    if (finished.compareAndSet(false, true)) {
                        if (code == 1000 && receivedAnyText.get()) {
                            trySend(GeminiStreamEvent.Completed)
                        } else {
                            val detail = reason.takeIf { it.isNotBlank() } ?: "Соединение закрыто ($code)"
                            trySend(GeminiStreamEvent.Error("Gemini Live: $detail"))
                        }
                        close()
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (finished.compareAndSet(false, true)) {
                        val httpDetail = response?.let { "HTTP ${it.code} ${it.message}" }
                        val msg = t.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: httpDetail
                            ?: "Ошибка WebSocket при обращении к Gemini Live API"
                        trySend(GeminiStreamEvent.Error(msg))
                        close()
                    }
                }
            }
        )

        awaitClose {
            if (finished.compareAndSet(false, true)) {
                webSocket.close(1000, "cancelled")
            }
            webSocket.cancel()
            audioPlayer.release()
        }
    }.flowOn(Dispatchers.IO)

    suspend fun verifyApiKey(apiKey: String): ApiKeyCheckResult = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext ApiKeyCheckResult.Invalid("Введите API-ключ")
        }
        var connection: HttpURLConnection? = null
        try {
            connection = (URL("$BASE_URL/models?pageSize=1").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12_000
                readTimeout = 12_000
                setRequestProperty("x-goog-api-key", cleanKey)
            }
            val code = connection.responseCode
            if (code in 200..299) {
                ApiKeyCheckResult.Valid
            } else {
                val errorBody = runCatching {
                    connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull().orEmpty()
                ApiKeyCheckResult.Invalid(parseApiErrorMessage(code, errorBody))
            }
        } catch (t: Throwable) {
            ApiKeyCheckResult.Invalid(
                t.localizedMessage?.takeIf { it.isNotBlank() } ?: "Не удалось проверить ключ"
            )
        } finally {
            connection?.disconnect()
        }
    }

    internal fun buildLiveSetupPayload(
        modelId: String,
        systemInstruction: String,
        thinkingLevel: String = "medium"
    ): JSONObject {
        val fullModelName = if (modelId.startsWith("models/")) modelId else "models/$modelId"
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", "Puck")
                    )
                )
            )
            .put(
                "thinkingConfig",
                JSONObject().put("thinkingLevel", thinkingLevel)
            )

        val setup = JSONObject()
            .put("model", fullModelName)
            .put("generationConfig", generationConfig)
            .put("outputAudioTranscription", JSONObject())

        if (systemInstruction.isNotBlank()) {
            setup.put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemInstruction))
                )
            )
        }

        return JSONObject().put("setup", setup)
    }

    internal fun buildLiveClientContentPayload(
        history: List<ChatMessage>,
        latestUserText: String,
        latestAttachment: ChatAttachment?
    ): JSONObject {
        val turns = buildConversationContents(
            history = history,
            latestUserText = latestUserText,
            latestAttachment = latestAttachment
        )
        return JSONObject().put(
            "clientContent",
            JSONObject()
                .put("turns", turns)
                .put("turnComplete", true)
        )
    }

    internal fun buildRequestPayload(
        history: List<ChatMessage>,
        latestUserText: String,
        latestAttachment: ChatAttachment?,
        systemInstruction: String,
        thinkingLevel: ThinkingLevel = ThinkingLevel.HIGH
    ): JSONObject {
        val contents = buildConversationContents(
            history = history,
            latestUserText = latestUserText,
            latestAttachment = latestAttachment
        )

        val root = JSONObject()
            .put("contents", contents)
            .put(
                "generationConfig",
                JSONObject().put(
                    "thinkingConfig",
                    JSONObject().put("thinkingLevel", thinkingLevel.apiValue)
                )
            )
        if (systemInstruction.isNotBlank()) {
            root.put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemInstruction))
                )
            )
        }
        return root
    }

    private fun buildConversationContents(
        history: List<ChatMessage>,
        latestUserText: String,
        latestAttachment: ChatAttachment?
    ): JSONArray {
        val contents = JSONArray()

        history.filter { !it.isError && it.text.isNotBlank() }.forEach { msg ->
            val roleStr = if (msg.role == ChatRole.USER) "user" else "model"
            val parts = JSONArray().apply {
                put(JSONObject().put("text", msg.text))
            }
            contents.put(
                JSONObject()
                    .put("role", roleStr)
                    .put("parts", parts)
            )
        }

        val currentParts = JSONArray()
        if (latestAttachment != null) {
            if (latestAttachment.isImage) {
                currentParts.put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject()
                            .put("mimeType", latestAttachment.mimeType)
                            .put("data", latestAttachment.base64Data)
                    )
                )
            } else {
                val decodedText = runCatching {
                    String(
                        Base64.decode(latestAttachment.base64Data, Base64.DEFAULT),
                        Charsets.UTF_8
                    )
                }.getOrNull()
                if (!decodedText.isNullOrBlank()) {
                    currentParts.put(
                        JSONObject().put(
                            "text",
                            "Прикреплённый файл (${latestAttachment.fileName}):\n```\n$decodedText\n```"
                        )
                    )
                }
            }
        }
        if (latestUserText.isNotBlank()) {
            currentParts.put(JSONObject().put("text", latestUserText))
        } else if (currentParts.length() > 0) {
            currentParts.put(JSONObject().put("text", "Проанализируй вложение."))
        }

        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", currentParts)
        )

        return contents
    }

    internal fun extractTextFromChunk(rawJson: String): String? {
        return runCatching {
            val json = JSONObject(rawJson)
            val candidates = json.optJSONArray("candidates") ?: return@runCatching null
            if (candidates.length() == 0) return@runCatching null
            val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return@runCatching null
            val parts = content.optJSONArray("parts") ?: return@runCatching null
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (!part.optBoolean("thought", false)) {
                    val txt = part.optString("text", "")
                    if (txt.isNotEmpty()) sb.append(txt)
                }
            }
            sb.toString().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private fun parseApiErrorMessage(statusCode: Int, rawBody: String): String {
        val apiMessage = runCatching {
            JSONObject(rawBody).optJSONObject("error")?.optString("message")
        }.getOrNull()?.takeIf { it.isNotBlank() }

        return when {
            statusCode == 400 && apiMessage?.contains("API key", ignoreCase = true) == true ->
                "Неверный API-ключ. Проверьте ключ в Google AI Studio (aistudio.google.com/apikey)."
            statusCode == 401 || statusCode == 403 ->
                "Доступ отклонён ($statusCode). Проверьте валидность API-ключа в aistudio.google.com/apikey."
            statusCode == 429 ->
                "Превышен лимит запросов (429). Подождите немного или переключитесь на бесплатную модель 4 Hydrogen."
            apiMessage != null -> "Ошибка Gemini API ($statusCode): $apiMessage"
            else -> "Ошибка Gemini API (HTTP $statusCode)"
        }
    }

    private class LivePcmAudioPlayer {
        private var audioTrack: AudioTrack? = null
        private var failedInit = false

        @Synchronized
        fun enqueueBase64Pcm(base64Pcm: String) {
            if (failedInit) return
            runCatching {
                val pcmBytes = Base64.decode(base64Pcm, Base64.DEFAULT)
                if (pcmBytes.isEmpty()) return

                val track = audioTrack ?: createTrack()?.also { created ->
                    audioTrack = created
                    created.play()
                }
                if (track == null) {
                    failedInit = true
                } else {
                    track.write(pcmBytes, 0, pcmBytes.size)
                }
            }
        }

        private fun createTrack(): AudioTrack? {
            val sampleRate = 24_000
            val minBuffer = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(8192)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuffer * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            return if (track.state == AudioTrack.STATE_INITIALIZED) track else {
                runCatching { track.release() }
                null
            }
        }

        @Synchronized
        fun release() {
            runCatching {
                audioTrack?.stop()
            }
            runCatching {
                audioTrack?.release()
            }
            audioTrack = null
        }
    }
}
