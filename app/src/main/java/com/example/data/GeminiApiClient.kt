package com.example.data

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import com.example.model.ChatAttachment
import com.example.model.ChatMessage
import com.example.model.ChatRole
import com.example.model.GroundingSource
import com.example.model.StudioCatalog
import com.example.model.ThinkingLevel
import com.example.model.VideoProcessingMode
import com.example.ui.webview.TaskNetworkRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

sealed class GeminiStreamEvent {
    data class Delta(val text: String) : GeminiStreamEvent()
    data class ThoughtDelta(val text: String) : GeminiStreamEvent()
    data class ImageDelta(
        val mimeType: String,
        val base64Data: String,
        val isThought: Boolean = false
    ) : GeminiStreamEvent()
    data class StatusNotice(val message: String) : GeminiStreamEvent()
    data class GroundingUpdate(
        val queries: List<String>,
        val sources: List<GroundingSource>
    ) : GeminiStreamEvent()
    data class Error(val message: String) : GeminiStreamEvent()
    data object Completed : GeminiStreamEvent()
}

sealed class ApiKeyCheckResult {
    data object Valid : ApiKeyCheckResult()
    data class Invalid(val reason: String) : ApiKeyCheckResult()
}

data class UploadedGeminiFile(
    val fileUri: String,
    val mimeType: String,
    val isVideo: Boolean
)

data class ExtractedInlineImage(
    val mimeType: String,
    val base64Data: String,
    val isThought: Boolean = false
)

data class ParsedSseChunk(
    val textDelta: String? = null,
    val thoughtDelta: String? = null,
    val searchQueries: List<String> = emptyList(),
    val groundingSources: List<GroundingSource> = emptyList(),
    val inlineImages: List<ExtractedInlineImage> = emptyList()
)

data class GeminiHttpResult(
    val statusCode: Int,
    val sseBodyLines: List<String>? = null,
    val errorBody: String = ""
)

sealed class StructuredStepResult {
    data class Success(
        val text: String,
        val thoughtText: String = ""
    ) : StructuredStepResult()

    data class Failure(val message: String) : StructuredStepResult()
}

object GeminiApiClient {

    private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
    private const val UPLOAD_BASE_URL = "https://generativelanguage.googleapis.com/upload/v1beta/files"
    private const val LIVE_WS_BASE_URL =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    private const val INLINE_BYTE_THRESHOLD = 3_500_000L
    private const val MAX_504_RETRIES = 3
    private const val MAX_429_RETRIES = 2
    internal const val RETRY_504_DELAY_MS = 5_000L

    private val wsClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    private val uploadHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    fun streamGenerateContent(
        apiKey: String,
        modelId: String,
        history: List<ChatMessage>,
        latestUserText: String,
        latestAttachment: ChatAttachment? = null,
        latestAttachments: List<ChatAttachment> = listOfNotNull(latestAttachment),
        systemInstruction: String,
        thinkingLevel: ThinkingLevel = ThinkingLevel.HIGH,
        videoProcessingMode: VideoProcessingMode = VideoProcessingMode.NORMAL,
        enableGoogleSearch: Boolean = true,
        enableUrlContext: Boolean = true,
        enableCodeExecution: Boolean = true,
        includeThoughts: Boolean = true,
        structuredOutputEnabled: Boolean = false,
        structuredOutputSchemaJson: String = ""
    ): Flow<GeminiStreamEvent> {
        val modelOption = StudioCatalog.modelById(modelId)
        val effectiveLevel = resolveEffectiveThinkingLevel(modelOption.id, thinkingLevel)
        return if (modelOption.isLive || modelId.contains("live", ignoreCase = true)) {
            streamLiveWebSocket(
                apiKey = apiKey,
                modelId = modelId,
                history = history,
                latestUserText = latestUserText,
                latestAttachments = latestAttachments,
                systemInstruction = systemInstruction,
                thinkingLevel = effectiveLevel,
                videoProcessingMode = videoProcessingMode,
                enableGoogleSearch = enableGoogleSearch,
                muteAudio = false
            )
        } else {
            streamSseGenerateContent(
                apiKey = apiKey,
                modelId = modelId,
                history = history,
                latestUserText = latestUserText,
                latestAttachments = latestAttachments,
                systemInstruction = systemInstruction,
                thinkingLevel = effectiveLevel,
                videoProcessingMode = videoProcessingMode,
                enableGoogleSearch = enableGoogleSearch,
                enableUrlContext = enableUrlContext,
                enableCodeExecution = enableCodeExecution,
                includeThoughts = includeThoughts,
                structuredOutputEnabled = structuredOutputEnabled,
                structuredOutputSchemaJson = structuredOutputSchemaJson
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
        latestAttachments: List<ChatAttachment>,
        systemInstruction: String,
        thinkingLevel: ThinkingLevel,
        videoProcessingMode: VideoProcessingMode,
        enableGoogleSearch: Boolean,
        enableUrlContext: Boolean,
        enableCodeExecution: Boolean,
        includeThoughts: Boolean,
        structuredOutputEnabled: Boolean = false,
        structuredOutputSchemaJson: String = ""
    ): Flow<GeminiStreamEvent> = flow {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            emit(GeminiStreamEvent.Error("API-ключ не задан. Нажмите «Ключ API» и вставьте ключ из aistudio.google.com/apikey."))
            return@flow
        }

        val uploadedFilesMap = mutableMapOf<Int, UploadedGeminiFile>()
        val attachmentsRequiringUpload = latestAttachments.withIndex().filter { (_, att) ->
            requiresFilesApiUpload(att)
        }
        if (attachmentsRequiringUpload.isNotEmpty()) {
            emit(GeminiStreamEvent.StatusNotice("Загрузка видео/файлов в Gemini Files API…"))
            for ((idx, att) in attachmentsRequiringUpload) {
                val uploaded = uploadAttachmentToFilesApi(cleanKey, att)
                if (uploaded == null) {
                    emit(GeminiStreamEvent.Error("Не удалось загрузить файл «${att.fileName}» в Gemini Files API."))
                    return@flow
                }
                uploadedFilesMap[idx] = uploaded
            }
        }

        val endpoint = "$BASE_URL/models/${modelId}:streamGenerateContent?alt=sse"
        val payload = buildRequestPayload(
            history = history,
            latestUserText = latestUserText,
            latestAttachments = latestAttachments,
            uploadedFiles = uploadedFilesMap,
            systemInstruction = systemInstruction,
            thinkingLevel = thinkingLevel,
            videoProcessingMode = videoProcessingMode,
            enableGoogleSearch = enableGoogleSearch,
            enableUrlContext = enableUrlContext,
            enableCodeExecution = enableCodeExecution,
            includeThoughts = includeThoughts,
            structuredOutputEnabled = structuredOutputEnabled,
            structuredOutputSchemaJson = structuredOutputSchemaJson
        )
        val payloadBytes = payload.toString().toByteArray(Charsets.UTF_8)

        streamSseWithRetry(
            modelId = modelId,
            retryDelayMs = RETRY_504_DELAY_MS,
            openAndStream = { onChunk ->
                var connection: HttpURLConnection? = null
                try {
                    connection = TaskNetworkRouter.openConnectionPreferringVpn(URL(endpoint)).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 25_000
                        readTimeout = 120_000
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        setRequestProperty("Accept", "text/event-stream")
                        setRequestProperty("x-goog-api-key", cleanKey)
                    }

                    connection.outputStream.use { out ->
                        out.write(payloadBytes)
                        out.flush()
                    }

                    val code = connection.responseCode
                    if (code !in 200..299) {
                        val errorBody = runCatching {
                            connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        }.getOrNull().orEmpty()
                        return@streamSseWithRetry GeminiHttpResult(statusCode = code, errorBody = errorBody)
                    }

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
                                val rawChunk = dataBuffer.toString()
                                dataBuffer.setLength(0)
                                onChunk(rawChunk)
                            }
                        }
                        if (dataBuffer.isNotEmpty()) {
                            onChunk(dataBuffer.toString())
                        }
                    }
                    GeminiHttpResult(statusCode = code)
                } finally {
                    connection?.disconnect()
                }
            }
        ).collect { event ->
            emit(event)
        }
    }.flowOn(Dispatchers.IO)

    internal fun streamSseWithRetry(
        modelId: String = "",
        retryDelayMs: Long = RETRY_504_DELAY_MS,
        maxRetries: Int = MAX_504_RETRIES,
        openAndStream: suspend (onChunk: suspend (String) -> Unit) -> GeminiHttpResult
    ): Flow<GeminiStreamEvent> = flow {
        var retry504Attempt = 0
        var retry429Attempt = 0
        while (true) {
            var receivedAnyOutput = false
            val accumulatedQueries = LinkedHashSet<String>()
            val accumulatedSources = linkedMapOf<String, GroundingSource>()

            val result = try {
                openAndStream { rawChunk ->
                    val parsed = parseSseChunk(rawChunk)
                    if (parsed != null) {
                        if (!parsed.thoughtDelta.isNullOrEmpty()) {
                            receivedAnyOutput = true
                            emit(GeminiStreamEvent.ThoughtDelta(parsed.thoughtDelta))
                        }
                        if (!parsed.textDelta.isNullOrEmpty()) {
                            receivedAnyOutput = true
                            emit(GeminiStreamEvent.Delta(parsed.textDelta))
                        }
                        parsed.inlineImages.forEach { img ->
                            receivedAnyOutput = true
                            emit(
                                GeminiStreamEvent.ImageDelta(
                                    mimeType = img.mimeType,
                                    base64Data = img.base64Data,
                                    isThought = img.isThought
                                )
                            )
                        }
                        if (parsed.searchQueries.isNotEmpty() || parsed.groundingSources.isNotEmpty()) {
                            accumulatedQueries.addAll(parsed.searchQueries)
                            parsed.groundingSources.forEach { src ->
                                accumulatedSources.putIfAbsent(src.url, src)
                            }
                            emit(
                                GeminiStreamEvent.GroundingUpdate(
                                    queries = accumulatedQueries.toList(),
                                    sources = accumulatedSources.values.toList()
                                )
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                emit(
                    GeminiStreamEvent.Error(
                        t.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: "Ошибка сети при обращении к Gemini API"
                    )
                )
                return@flow
            }

            if (result.statusCode == 504) {
                if (retry504Attempt < maxRetries) {
                    val retrySec = (retryDelayMs / 1000L).coerceAtLeast(1L)
                    emit(
                        GeminiStreamEvent.StatusNotice(
                            "Error 504: Модель сейчас используется слишком часто (высокая нагрузка / таймаут шлюза). Повтор через $retrySec секунд… (${retry504Attempt + 1}/$maxRetries)"
                        )
                    )
                    delay(retryDelayMs)
                    retry504Attempt++
                    continue
                } else {
                    emit(
                        GeminiStreamEvent.Error(
                            "Error 504: Модель сейчас перегружена (высокая нагрузка) после $maxRetries попыток повтора. Попробуйте чуть позже."
                        )
                    )
                    return@flow
                }
            }

            if (result.statusCode == 429) {
                val rateInfo = parseRateLimitInfo(result.errorBody)
                val serverSuggestedMs = rateInfo.retryDelayMs
                val effectiveDelayMs = when {
                    retryDelayMs < 1_000L -> retryDelayMs
                    serverSuggestedMs != null -> serverSuggestedMs.coerceIn(2_000L, 12_000L)
                    else -> retryDelayMs
                }
                val canAutoRetry = !rateInfo.isZeroQuota &&
                    retry429Attempt < MAX_429_RETRIES &&
                    (serverSuggestedMs == null || serverSuggestedMs <= 12_000L)

                if (canAutoRetry) {
                    val waitSec = (effectiveDelayMs / 1000L).coerceAtLeast(1L)
                    emit(
                        GeminiStreamEvent.StatusNotice(
                            "Error 429: Лимит запросов в минуту. Повтор через $waitSec секунд… (${retry429Attempt + 1}/$MAX_429_RETRIES)"
                        )
                    )
                    delay(effectiveDelayMs)
                    retry429Attempt++
                    continue
                } else {
                    emit(
                        GeminiStreamEvent.Error(
                            parseApiErrorMessage(429, result.errorBody, modelId)
                        )
                    )
                    return@flow
                }
            }

            if (result.statusCode !in 200..299) {
                emit(
                    GeminiStreamEvent.Error(
                        parseApiErrorMessage(result.statusCode, result.errorBody, modelId)
                    )
                )
                return@flow
            }

            if (!receivedAnyOutput) {
                emit(GeminiStreamEvent.Error("Модель вернула пустой ответ. Попробуйте переформулировать запрос."))
            } else {
                emit(GeminiStreamEvent.Completed)
            }
            return@flow
        }
    }

    private fun requiresFilesApiUpload(att: ChatAttachment): Boolean {
        if (att.isVideo) return true
        val localSize = att.localPath?.let { File(it).takeIf(File::exists)?.length() } ?: att.sizeBytes
        return localSize > INLINE_BYTE_THRESHOLD || att.base64Data.isBlank()
    }

    private suspend fun uploadAttachmentToFilesApi(
        apiKey: String,
        att: ChatAttachment
    ): UploadedGeminiFile? {
        val localFile = att.localPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
        val bytesFallback = if (localFile == null && att.base64Data.isNotBlank()) {
            runCatching { Base64.decode(att.base64Data, Base64.DEFAULT) }.getOrNull()
        } else {
            null
        }
        val contentLength = localFile?.length() ?: bytesFallback?.size?.toLong() ?: return null
        val mime = att.mimeType.ifBlank { if (att.isVideo) "video/mp4" else "application/octet-stream" }

        // Step 1: Initiate resumable upload
        val startMetaJson = JSONObject()
            .put("file", JSONObject().put("display_name", att.fileName))
            .toString()

        val startReq = Request.Builder()
            .url(UPLOAD_BASE_URL)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("X-Goog-Upload-Protocol", "resumable")
            .addHeader("X-Goog-Upload-Command", "start")
            .addHeader("X-Goog-Upload-Header-Content-Length", contentLength.toString())
            .addHeader("X-Goog-Upload-Header-Content-Type", mime)
            .post(startMetaJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val activeUploadClient = TaskNetworkRouter.createVpnSocketFactoryOrNull()?.let { sf ->
            uploadHttpClient.newBuilder().socketFactory(sf).build()
        } ?: uploadHttpClient

        val uploadUrl = activeUploadClient.newCall(startReq).execute().use { resp ->
            if (!resp.isSuccessful) return null
            resp.header("X-Goog-Upload-URL")
        } ?: return null

        // Step 2: Upload bytes and finalize
        val body = if (localFile != null) {
            localFile.asRequestBody(mime.toMediaType())
        } else {
            bytesFallback!!.toRequestBody(mime.toMediaType())
        }

        val uploadReq = Request.Builder()
            .url(uploadUrl)
            .addHeader("X-Goog-Upload-Offset", "0")
            .addHeader("X-Goog-Upload-Command", "upload, finalize")
            .post(body)
            .build()

        val fileObj = activeUploadClient.newCall(uploadReq).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val raw = resp.body?.string().orEmpty()
            runCatching { JSONObject(raw).optJSONObject("file") ?: JSONObject(raw) }.getOrNull()
        } ?: return null

        var fileName = fileObj.optString("name")
        var fileUri = fileObj.optString("uri")
        var state = fileObj.optString("state", "ACTIVE")

        // Step 3: Poll until video / large file finishes processing
        var pollCount = 0
        while (state.equals("PROCESSING", ignoreCase = true) && pollCount < 60 && fileName.isNotBlank()) {
            delay(1_200L)
            pollCount++
            val pollReq = Request.Builder()
                .url("$BASE_URL/$fileName")
                .addHeader("x-goog-api-key", apiKey)
                .get()
                .build()
            val polled = activeUploadClient.newCall(pollReq).execute().use { resp ->
                if (!resp.isSuccessful) null
                else runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
            }
            if (polled != null) {
                val target = polled.optJSONObject("file") ?: polled
                state = target.optString("state", state)
                fileUri = target.optString("uri").ifBlank { fileUri }
                fileName = target.optString("name").ifBlank { fileName }
            }
        }

        if (state.equals("FAILED", ignoreCase = true) || fileUri.isBlank()) {
            return null
        }

        return UploadedGeminiFile(
            fileUri = fileUri,
            mimeType = mime,
            isVideo = att.isVideo
        )
    }

    private fun streamLiveWebSocket(
        apiKey: String,
        modelId: String,
        history: List<ChatMessage>,
        latestUserText: String,
        latestAttachments: List<ChatAttachment>,
        systemInstruction: String,
        thinkingLevel: ThinkingLevel,
        videoProcessingMode: VideoProcessingMode,
        enableGoogleSearch: Boolean = true,
        muteAudio: Boolean = false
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
        val audioPlayer = if (muteAudio) null else LivePcmAudioPlayer()

        val wsUrl = "$LIVE_WS_BASE_URL?key=$cleanKey"
        val request = Request.Builder().url(wsUrl).build()

        val setupJson = buildLiveSetupPayload(
            modelId = modelId,
            systemInstruction = systemInstruction,
            thinkingLevel = thinkingLevel.apiValue.lowercase(),
            enableGoogleSearch = enableGoogleSearch
        ).toString()

        val clientContentJson = buildLiveClientContentPayload(
            history = history,
            latestUserText = latestUserText,
            latestAttachments = latestAttachments,
            videoProcessingMode = videoProcessingMode
        ).toString()

        val activeWsClient = TaskNetworkRouter.createVpnSocketFactoryOrNull()?.let { sf ->
            wsClient.newBuilder().socketFactory(sf).build()
        } ?: wsClient
        val webSocket = activeWsClient.newWebSocket(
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
                            val text = part.optString("text", "")
                            if (part.optBoolean("thought", false)) {
                                if (text.isNotEmpty()) {
                                    receivedAnyText.set(true)
                                    trySend(GeminiStreamEvent.ThoughtDelta(text))
                                }
                            } else if (text.isNotEmpty() && transcriptText.isEmpty()) {
                                receivedAnyText.set(true)
                                trySend(GeminiStreamEvent.Delta(text))
                            }
                            val inlineData = part.optJSONObject("inlineData")
                            if (inlineData != null && !muteAudio) {
                                val mime = inlineData.optString("mimeType", "")
                                val b64 = inlineData.optString("data", "")
                                if (mime.startsWith("audio/pcm", ignoreCase = true) && b64.isNotEmpty()) {
                                    audioPlayer?.enqueueBase64Pcm(b64)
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
            audioPlayer?.release()
        }
    }.flowOn(Dispatchers.IO)

    suspend fun verifyApiKey(apiKey: String): ApiKeyCheckResult = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext ApiKeyCheckResult.Invalid("Введите API-ключ")
        }
        var connection: HttpURLConnection? = null
        try {
            connection = TaskNetworkRouter.openConnectionPreferringVpn(URL("$BASE_URL/models?pageSize=1")).apply {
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
        thinkingLevel: String = "medium",
        enableGoogleSearch: Boolean = true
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
                JSONObject()
                    .put("thinkingLevel", thinkingLevel)
                    .put("includeThoughts", true)
            )

        val setup = JSONObject()
            .put("model", fullModelName)
            .put("generationConfig", generationConfig)
            .put("outputAudioTranscription", JSONObject())
        if (enableGoogleSearch) {
            setup.put("tools", JSONArray().put(JSONObject().put("googleSearch", JSONObject())))
        }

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
        latestAttachment: ChatAttachment? = null,
        latestAttachments: List<ChatAttachment> = listOfNotNull(latestAttachment),
        videoProcessingMode: VideoProcessingMode = VideoProcessingMode.NORMAL
    ): JSONObject {
        val turns = buildConversationContents(
            history = history,
            latestUserText = latestUserText,
            latestAttachments = latestAttachments,
            uploadedFiles = emptyMap(),
            videoProcessingMode = videoProcessingMode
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
        latestAttachment: ChatAttachment? = null,
        latestAttachments: List<ChatAttachment> = listOfNotNull(latestAttachment),
        uploadedFiles: Map<Int, UploadedGeminiFile> = emptyMap(),
        systemInstruction: String,
        thinkingLevel: ThinkingLevel = ThinkingLevel.HIGH,
        videoProcessingMode: VideoProcessingMode = VideoProcessingMode.NORMAL,
        enableGoogleSearch: Boolean = true,
        enableUrlContext: Boolean = true,
        enableCodeExecution: Boolean = true,
        includeThoughts: Boolean = true,
        structuredOutputEnabled: Boolean = false,
        structuredOutputSchemaJson: String = ""
    ): JSONObject {
        val contents = buildConversationContents(
            history = history,
            latestUserText = latestUserText,
            latestAttachments = latestAttachments,
            uploadedFiles = uploadedFiles,
            videoProcessingMode = videoProcessingMode
        )

        val thinkingConfig = JSONObject()
            .put("thinkingLevel", thinkingLevel.apiValue)
        if (includeThoughts) {
            thinkingConfig.put("includeThoughts", true)
        }

        val generationConfig = JSONObject()
            .put("thinkingConfig", thinkingConfig)
        if (structuredOutputEnabled) {
            generationConfig.put("responseMimeType", "application/json")
            val parsedSchema = structuredOutputSchemaJson.trim().takeIf { it.isNotEmpty() }?.let { raw ->
                runCatching { JSONObject(raw) }.getOrNull()
            }
            if (parsedSchema != null) {
                generationConfig.put("responseSchema", parsedSchema)
            }
        }

        val root = JSONObject()
            .put("contents", contents)
            .put("generationConfig", generationConfig)

        val tools = JSONArray()
        if (enableGoogleSearch) {
            tools.put(JSONObject().put("googleSearch", JSONObject()))
        }
        if (enableUrlContext) {
            tools.put(JSONObject().put("urlContext", JSONObject()))
        }
        if (enableCodeExecution) {
            tools.put(JSONObject().put("codeExecution", JSONObject()))
        }
        if (tools.length() > 0) {
            root.put("tools", tools)
        }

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
        latestAttachments: List<ChatAttachment>,
        uploadedFiles: Map<Int, UploadedGeminiFile>,
        videoProcessingMode: VideoProcessingMode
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
        latestAttachments.forEachIndexed { idx, att ->
            val uploaded = uploadedFiles[idx]
            when {
                uploaded != null -> {
                    val partObj = JSONObject().put(
                        "fileData",
                        JSONObject()
                            .put("mimeType", uploaded.mimeType)
                            .put("fileUri", uploaded.fileUri)
                    )
                    if (uploaded.isVideo || att.isVideo) {
                        partObj.put(
                            "videoMetadata",
                            JSONObject().put("mediaProcessing", videoProcessingMode.apiMediaProcessing)
                        )
                    }
                    currentParts.put(partObj)
                }

                att.isImage || att.isVideo || att.isAudio -> {
                    if (att.base64Data.isNotBlank()) {
                        val partObj = JSONObject().put(
                            "inlineData",
                            JSONObject()
                                .put("mimeType", att.mimeType)
                                .put("data", att.base64Data)
                        )
                        if (att.isVideo) {
                            partObj.put(
                                "videoMetadata",
                                JSONObject().put("mediaProcessing", videoProcessingMode.apiMediaProcessing)
                            )
                        }
                        currentParts.put(partObj)
                    }
                }

                else -> {
                    val decodedText = runCatching {
                        String(
                            Base64.decode(att.base64Data, Base64.DEFAULT),
                            Charsets.UTF_8
                        )
                    }.getOrNull()
                    if (!decodedText.isNullOrBlank()) {
                        currentParts.put(
                            JSONObject().put(
                                "text",
                                "Прикреплённый файл (${att.fileName}):\n```\n$decodedText\n```"
                            )
                        )
                    }
                }
            }
        }

        if (latestUserText.isNotBlank()) {
            currentParts.put(JSONObject().put("text", latestUserText))
        } else if (currentParts.length() > 0) {
            currentParts.put(JSONObject().put("text", "Проанализируй вложения."))
        }

        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", currentParts)
        )

        return contents
    }

    internal fun parseSseChunk(rawJson: String): ParsedSseChunk? {
        return runCatching {
            val json = JSONObject(rawJson)
            val candidates = json.optJSONArray("candidates") ?: return@runCatching null
            if (candidates.length() == 0) return@runCatching null
            val firstCandidate = candidates.optJSONObject(0) ?: return@runCatching null
            val content = firstCandidate.optJSONObject("content")
            val parts = content?.optJSONArray("parts")

            val textSb = StringBuilder()
            val thoughtSb = StringBuilder()
            val images = mutableListOf<ExtractedInlineImage>()

            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val isThought = part.optBoolean("thought", false)

                    val txt = part.optString("text", "")
                    if (txt.isNotEmpty()) {
                        if (isThought) {
                            thoughtSb.append(txt)
                        } else {
                            textSb.append(txt)
                        }
                    }

                    val execCode = part.optJSONObject("executableCode")
                    if (execCode != null) {
                        val lang = execCode.optString("language", "python").lowercase()
                        val code = execCode.optString("code", "").trimEnd()
                        if (code.isNotEmpty()) {
                            if (textSb.isNotEmpty() && !textSb.endsWith("\n")) textSb.append('\n')
                            textSb.append("\n```").append(lang).append('\n').append(code).append("\n```\n")
                        }
                    }

                    val execResult = part.optJSONObject("codeExecutionResult")
                    if (execResult != null) {
                        val outcome = execResult.optString("outcome", "OUTCOME_OK")
                        val output = execResult.optString("output", "").trimEnd()
                        val outcomeLabel = when (outcome) {
                            "OUTCOME_OK" -> "Код выполнен"
                            "OUTCOME_FAILED" -> "Ошибка выполнения кода"
                            "OUTCOME_DEADLINE_EXCEEDED" -> "Превышено время выполнения"
                            else -> outcome
                        }
                        if (textSb.isNotEmpty() && !textSb.endsWith("\n")) textSb.append('\n')
                        if (output.isNotEmpty()) {
                            textSb.append("\n> **$outcomeLabel:**\n```text\n").append(output).append("\n```\n")
                        } else {
                            textSb.append("\n> **$outcomeLabel**\n")
                        }
                    }

                    val inlineObj = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                    if (inlineObj != null) {
                        val mime = inlineObj.optString("mimeType").ifBlank { inlineObj.optString("mime_type") }.trim()
                        val b64 = inlineObj.optString("data").trim()
                        if (mime.startsWith("image/", ignoreCase = true) && b64.isNotEmpty()) {
                            images += ExtractedInlineImage(
                                mimeType = mime,
                                base64Data = b64,
                                isThought = isThought
                            )
                        }
                    }
                }
            }

            val queries = mutableListOf<String>()
            val sources = mutableListOf<GroundingSource>()

            val groundingMeta = firstCandidate.optJSONObject("groundingMetadata")
            if (groundingMeta != null) {
                val webQueries = groundingMeta.optJSONArray("webSearchQueries")
                if (webQueries != null) {
                    for (q in 0 until webQueries.length()) {
                        val query = webQueries.optString(q).trim()
                        if (query.isNotEmpty()) queries += query
                    }
                }
                val chunks = groundingMeta.optJSONArray("groundingChunks")
                if (chunks != null) {
                    for (c in 0 until chunks.length()) {
                        val web = chunks.optJSONObject(c)?.optJSONObject("web") ?: continue
                        val url = web.optString("uri").trim()
                        if (url.isNotEmpty()) {
                            val title = web.optString("title").trim().ifBlank { url }
                            sources += GroundingSource(title = title, url = url, isUrlContext = false)
                        }
                    }
                }
            }

            val urlContextMeta = firstCandidate.optJSONObject("urlContextMetadata")
            val urlMetadataArr = urlContextMeta?.optJSONArray("urlMetadata")
            if (urlMetadataArr != null) {
                for (u in 0 until urlMetadataArr.length()) {
                    val item = urlMetadataArr.optJSONObject(u) ?: continue
                    val retrievedUrl = item.optString("retrievedUrl").trim()
                    if (retrievedUrl.isNotEmpty()) {
                        val status = item.optString("urlRetrievalStatus")
                        val label = if (status.contains("SUCCESS", ignoreCase = true) || status.isBlank()) {
                            retrievedUrl
                        } else {
                            "$retrievedUrl ($status)"
                        }
                        sources += GroundingSource(title = label, url = retrievedUrl, isUrlContext = true)
                    }
                }
            }

            val textOut = textSb.toString().takeIf { it.isNotEmpty() }
            val thoughtOut = thoughtSb.toString().takeIf { it.isNotEmpty() }
            if (textOut == null && thoughtOut == null && queries.isEmpty() && sources.isEmpty() && images.isEmpty()) {
                null
            } else {
                ParsedSseChunk(
                    textDelta = textOut,
                    thoughtDelta = thoughtOut,
                    searchQueries = queries,
                    groundingSources = sources,
                    inlineImages = images
                )
            }
        }.getOrNull()
    }

    internal fun extractTextFromChunk(rawJson: String): String? =
        parseSseChunk(rawJson)?.textDelta

    internal data class RateLimitInfo(
        val apiMessage: String? = null,
        val retryDelayMs: Long? = null,
        val isZeroQuota: Boolean = false,
        val quotaMetrics: List<String> = emptyList()
    )

    internal fun parseRateLimitInfo(rawBody: String): RateLimitInfo {
        if (rawBody.isBlank()) return RateLimitInfo()
        return runCatching {
            val err = JSONObject(rawBody).optJSONObject("error") ?: return@runCatching RateLimitInfo()
            val msg = err.optString("message").takeIf { it.isNotBlank() }
            var retryMs: Long? = null
            var zeroQuota = msg?.contains("limit: 0", ignoreCase = true) == true ||
                msg?.contains("limit:0", ignoreCase = true) == true
            val metrics = mutableListOf<String>()

            val details = err.optJSONArray("details")
            if (details != null) {
                for (i in 0 until details.length()) {
                    val item = details.optJSONObject(i) ?: continue
                    val type = item.optString("@type")
                    if (type.endsWith("RetryInfo") || item.has("retryDelay")) {
                        val delayStr = item.optString("retryDelay").trim().removeSuffix("s")
                        delayStr.toDoubleOrNull()?.let { sec ->
                            retryMs = (sec * 1000.0).toLong().coerceAtLeast(1000L)
                        }
                    }
                    val violations = item.optJSONArray("violations")
                    if (violations != null) {
                        for (v in 0 until violations.length()) {
                            val vio = violations.optJSONObject(v) ?: continue
                            val metric = vio.optString("quotaMetric").ifBlank { vio.optString("quotaId") }
                            if (metric.isNotBlank()) metrics += metric
                            if (vio.optString("quotaValue") == "0") zeroQuota = true
                        }
                    }
                }
            }
            RateLimitInfo(
                apiMessage = msg,
                retryDelayMs = retryMs,
                isZeroQuota = zeroQuota,
                quotaMetrics = metrics
            )
        }.getOrDefault(RateLimitInfo())
    }

    internal fun parseApiErrorMessage(
        statusCode: Int,
        rawBody: String,
        modelId: String = ""
    ): String {
        val apiMessage = runCatching {
            JSONObject(rawBody).optJSONObject("error")?.optString("message")
        }.getOrNull()?.takeIf { it.isNotBlank() }

        return when {
            statusCode == 400 && apiMessage?.contains("API key", ignoreCase = true) == true ->
                "Неверный API-ключ. Проверьте ключ в Google AI Studio (aistudio.google.com/apikey)."
            statusCode == 401 || statusCode == 403 ->
                "Доступ отклонён ($statusCode). Проверьте валидность API-ключа в aistudio.google.com/apikey."
            statusCode == 429 -> {
                val rateInfo = parseRateLimitInfo(rawBody)
                val isHydrogen = modelId.equals("gemini-4-hydrogen", ignoreCase = true)
                val mentionsSearchOrUrl = apiMessage?.contains("search", ignoreCase = true) == true ||
                    apiMessage?.contains("grounding", ignoreCase = true) == true ||
                    rateInfo.quotaMetrics.any {
                        it.contains("search", ignoreCase = true) || it.contains("grounding", ignoreCase = true)
                    }
                val hint = when {
                    mentionsSearchOrUrl ->
                        "У Google Search Grounding / URL Context отдельные жёсткие лимиты на бесплатном тарифе — попробуйте отключить их в инструментах (⚙ рядом с 1 FPS)."
                    rateInfo.isZeroQuota ->
                        "Для этого ключа или текущей комбинации модели/инструментов на бесплатном тарифе квота равна 0 (или отключите Google Search / URL Context в ⚙, или проверьте лимиты в aistudio.google.com/usage)."
                    !isHydrogen && modelId.isNotBlank() ->
                        "Подождите немного или переключитесь на бесплатную модель 4 Hydrogen."
                    else ->
                        "Превышена квота запросов (RPM/RPD) или лимит инструментов. Подождите 10–30 сек, либо отключите лишние инструменты в ⚙ и проверьте aistudio.google.com/usage."
                }
                if (apiMessage != null) {
                    "Error 429 ($hint)\n\nОтвет Google: $apiMessage"
                } else {
                    "Error 429: $hint"
                }
            }
            statusCode == 504 ->
                "Error 504: Модель сейчас перегружена (высокая нагрузка / таймаут шлюза)."
            apiMessage != null -> "Ошибка Gemini API ($statusCode): $apiMessage"
            else -> "Ошибка Gemini API (HTTP $statusCode)"
        }
    }

    suspend fun generateStructuredStep(
        apiKey: String,
        modelId: String,
        promptText: String,
        systemInstruction: String,
        thinkingLevel: ThinkingLevel,
        screenshotJpegBase64: String? = null,
        includeThoughts: Boolean = true,
        expectJson: Boolean = true,
        responseSchemaJson: String? = null,
        onRetryNotice: ((String) -> Unit)? = null
    ): StructuredStepResult = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext StructuredStepResult.Failure(
                "API-ключ не задан. Нажмите «Ключ API» и вставьте ключ из aistudio.google.com/apikey."
            )
        }
        val effectiveLevel = resolveEffectiveThinkingLevel(modelId, thinkingLevel)
        if (modelId.contains("live", ignoreCase = true)) {
            return@withContext generateLiveTextTurn(
                apiKey = cleanKey,
                modelId = modelId,
                promptText = promptText,
                systemInstruction = systemInstruction,
                thinkingLevel = effectiveLevel,
                screenshotJpegBase64 = screenshotJpegBase64
            )
        }
        val payload = buildStructuredStepPayload(
            promptText = promptText,
            systemInstruction = systemInstruction,
            thinkingLevel = effectiveLevel,
            screenshotJpegBase64 = screenshotJpegBase64,
            includeThoughts = includeThoughts,
            expectJson = expectJson,
            responseSchemaJson = responseSchemaJson
        )
        val payloadBytes = payload.toString().toByteArray(Charsets.UTF_8)
        val endpoint = "$BASE_URL/models/${modelId}:streamGenerateContent?alt=sse"

        val textSb = StringBuilder()
        val thoughtSb = StringBuilder()
        var errorMsg: String? = null

        streamSseWithRetry(
            modelId = modelId,
            retryDelayMs = RETRY_504_DELAY_MS,
            openAndStream = { onChunk ->
                var connection: HttpURLConnection? = null
                try {
                    connection = TaskNetworkRouter.openConnectionPreferringVpn(URL(endpoint)).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 25_000
                        readTimeout = 120_000
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        setRequestProperty("Accept", "text/event-stream")
                        setRequestProperty("x-goog-api-key", cleanKey)
                    }
                    connection.outputStream.use { out ->
                        out.write(payloadBytes)
                        out.flush()
                    }
                    val code = connection.responseCode
                    if (code !in 200..299) {
                        val errorBody = runCatching {
                            connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        }.getOrNull().orEmpty()
                        return@streamSseWithRetry GeminiHttpResult(statusCode = code, errorBody = errorBody)
                    }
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
                                val rawChunk = dataBuffer.toString()
                                dataBuffer.setLength(0)
                                onChunk(rawChunk)
                            }
                        }
                        if (dataBuffer.isNotEmpty()) {
                            onChunk(dataBuffer.toString())
                        }
                    }
                    GeminiHttpResult(statusCode = code)
                } finally {
                    connection?.disconnect()
                }
            }
        ).collect { event ->
            when (event) {
                is GeminiStreamEvent.Delta -> textSb.append(event.text)
                is GeminiStreamEvent.ThoughtDelta -> thoughtSb.append(event.text)
                is GeminiStreamEvent.StatusNotice -> onRetryNotice?.invoke(event.message)
                is GeminiStreamEvent.Error -> errorMsg = event.message
                is GeminiStreamEvent.ImageDelta,
                is GeminiStreamEvent.GroundingUpdate,
                GeminiStreamEvent.Completed -> Unit
            }
        }

        val err = errorMsg
        if (err != null) {
            StructuredStepResult.Failure(err)
        } else {
            StructuredStepResult.Success(
                text = textSb.toString().trim(),
                thoughtText = thoughtSb.toString().trim()
            )
        }
    }

    suspend fun generateLiveTextTurn(
        apiKey: String,
        modelId: String,
        promptText: String,
        systemInstruction: String,
        thinkingLevel: ThinkingLevel,
        screenshotJpegBase64: String? = null
    ): StructuredStepResult {
        val attachments = if (!screenshotJpegBase64.isNullOrBlank()) {
            listOf(
                ChatAttachment(
                    fileName = "live_step.jpg",
                    mimeType = "image/jpeg",
                    base64Data = screenshotJpegBase64,
                    isImage = true
                )
            )
        } else {
            emptyList()
        }
        val textSb = StringBuilder()
        val thoughtSb = StringBuilder()
        var errorMsg: String? = null
        streamLiveWebSocket(
            apiKey = apiKey,
            modelId = modelId,
            history = emptyList(),
            latestUserText = promptText,
            latestAttachments = attachments,
            systemInstruction = systemInstruction,
            thinkingLevel = thinkingLevel,
            videoProcessingMode = VideoProcessingMode.NORMAL,
            enableGoogleSearch = false,
            muteAudio = true
        ).collect { event ->
            when (event) {
                is GeminiStreamEvent.Delta -> textSb.append(event.text)
                is GeminiStreamEvent.ThoughtDelta -> thoughtSb.append(event.text)
                is GeminiStreamEvent.Error -> errorMsg = event.message
                is GeminiStreamEvent.ImageDelta,
                is GeminiStreamEvent.StatusNotice,
                is GeminiStreamEvent.GroundingUpdate,
                GeminiStreamEvent.Completed -> Unit
            }
        }
        val err = errorMsg
        return if (err != null && textSb.isBlank()) {
            StructuredStepResult.Failure(err)
        } else {
            StructuredStepResult.Success(
                text = textSb.toString().trim(),
                thoughtText = thoughtSb.toString().trim()
            )
        }
    }

    internal fun buildStructuredStepPayload(
        promptText: String,
        systemInstruction: String,
        thinkingLevel: ThinkingLevel,
        screenshotJpegBase64: String? = null,
        includeThoughts: Boolean = true,
        expectJson: Boolean = true,
        responseSchemaJson: String? = null
    ): JSONObject {
        val parts = JSONArray()
        if (!screenshotJpegBase64.isNullOrBlank()) {
            parts.put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", screenshotJpegBase64)
                )
            )
        }
        parts.put(JSONObject().put("text", promptText))

        val contents = JSONArray().put(
            JSONObject()
                .put("role", "user")
                .put("parts", parts)
        )

        val thinkingConfig = JSONObject()
            .put("thinkingLevel", thinkingLevel.apiValue)
        if (includeThoughts) {
            thinkingConfig.put("includeThoughts", true)
        }

        val generationConfig = JSONObject()
            .put("thinkingConfig", thinkingConfig)
        if (expectJson) {
            generationConfig.put("responseMimeType", "application/json")
            val schemaObj = responseSchemaJson?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                runCatching { JSONObject(raw) }.getOrNull()
            }
            if (schemaObj != null) {
                generationConfig.put("responseSchema", schemaObj)
            }
        }

        val root = JSONObject()
            .put("contents", contents)
            .put("generationConfig", generationConfig)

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
