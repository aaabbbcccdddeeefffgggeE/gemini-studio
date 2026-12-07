package com.example.data

import android.content.Context
import com.example.model.ChatAttachmentMeta
import com.example.model.ChatMessage
import com.example.model.ChatRole
import com.example.model.ChatSession
import com.example.model.GroundingSource
import com.example.model.StudioCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class ChatHistoryRepository(private val context: Context) {

    private val historyFile: File
        get() = File(context.filesDir, HISTORY_FILE_NAME)

    private val arenaHistoryFile: File
        get() = File(context.filesDir, ARENA_HISTORY_FILE_NAME)

    suspend fun loadSessions(): List<ChatSession> = withContext(Dispatchers.IO) {
        runCatching {
            if (!historyFile.exists()) return@runCatching emptyList()
            val raw = historyFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) return@runCatching emptyList()
            decodeSessionsJson(raw)
        }.getOrDefault(emptyList())
    }

    suspend fun saveSessions(sessions: List<ChatSession>) = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = sessions
                .filter { it.messages.isNotEmpty() }
                .sortedByDescending { it.updatedAtMillis }
                .take(MAX_SAVED_SESSIONS)
            historyFile.writeText(encodeSessionsJson(trimmed), Charsets.UTF_8)
        }
    }

    suspend fun loadArenaMessages(): List<ChatMessage> = withContext(Dispatchers.IO) {
        runCatching {
            if (!arenaHistoryFile.exists()) return@runCatching emptyList()
            val raw = arenaHistoryFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) return@runCatching emptyList()
            decodeMessagesArray(JSONArray(raw), defaultBuildMode = false)
        }.getOrDefault(emptyList())
    }

    suspend fun saveArenaMessages(messages: List<ChatMessage>) = withContext(Dispatchers.IO) {
        runCatching {
            val clean = messages.map { it.copy(isStreaming = false) }
            arenaHistoryFile.writeText(encodeMessagesArray(clean).toString(), Charsets.UTF_8)
        }
    }

    companion object {
        private const val HISTORY_FILE_NAME = "gemini_chat_history.json"
        private const val ARENA_HISTORY_FILE_NAME = "arena_chat_history.json"
        private const val MAX_SAVED_SESSIONS = 50

        internal fun encodeSessionsJson(sessions: List<ChatSession>): String {
            val root = JSONArray()
            sessions.forEach { session ->
                root.put(
                    JSONObject()
                        .put("id", session.id)
                        .put("title", session.title)
                        .put("modelId", session.modelId)
                        .put("isBuildMode", session.isBuildMode)
                        .put("updatedAtMillis", session.updatedAtMillis)
                        .put("messages", encodeMessagesArray(session.messages))
                )
            }
            return root.toString()
        }

        internal fun decodeSessionsJson(rawJson: String): List<ChatSession> {
            val array = JSONArray(rawJson)
            val result = mutableListOf<ChatSession>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
                val title = obj.optString("title").ifBlank { "Чат" }
                val rawModel = obj.optString("modelId")
                val modelId = StudioCatalog.modelById(rawModel).id
                val isBuild = obj.optBoolean("isBuildMode", false)
                val updatedAt = obj.optLong("updatedAtMillis", System.currentTimeMillis())
                val msgArr = obj.optJSONArray("messages") ?: JSONArray()
                val messages = decodeMessagesArray(msgArr, defaultBuildMode = isBuild, fallbackTimestamp = updatedAt)
                if (messages.isNotEmpty()) {
                    result += ChatSession(
                        id = id,
                        title = title,
                        modelId = modelId,
                        isBuildMode = isBuild,
                        updatedAtMillis = updatedAt,
                        messages = messages
                    )
                }
            }
            return result.sortedByDescending { it.updatedAtMillis }
        }

        private fun encodeMessagesArray(messages: List<ChatMessage>): JSONArray {
            val msgArray = JSONArray()
            messages.forEach { msg ->
                val attArray = JSONArray().apply {
                    msg.attachments.forEach { att ->
                        put(
                            JSONObject()
                                .put("fileName", att.fileName)
                                .put("mimeType", att.mimeType)
                                .put("localPath", att.localPath)
                                .put("isImage", att.isImage)
                                .put("isVideo", att.isVideo)
                                .put("isAudio", att.isAudio)
                        )
                    }
                }
                val sourcesArray = JSONArray().apply {
                    msg.groundingSources.forEach { src ->
                        put(
                            JSONObject()
                                .put("title", src.title)
                                .put("url", src.url)
                                .put("isUrlContext", src.isUrlContext)
                        )
                    }
                }
                val queriesArray = JSONArray().apply {
                    msg.searchQueries.forEach { put(it) }
                }

                msgArray.put(
                    JSONObject()
                        .put("id", msg.id)
                        .put("role", msg.role.name)
                        .put("text", msg.text)
                        .put("thinkingText", msg.thinkingText)
                        .put("timestampMillis", msg.timestampMillis)
                        .put("attachmentName", msg.attachmentName)
                        .put("attachments", attArray)
                        .put("groundingSources", sourcesArray)
                        .put("searchQueries", queriesArray)
                        .put("isError", msg.isError)
                        .put("isBuildMode", msg.isBuildMode)
                )
            }
            return msgArray
        }

        private fun decodeMessagesArray(
            msgArr: JSONArray,
            defaultBuildMode: Boolean,
            fallbackTimestamp: Long = System.currentTimeMillis()
        ): List<ChatMessage> {
            val messages = mutableListOf<ChatMessage>()
            for (j in 0 until msgArr.length()) {
                val mObj = msgArr.optJSONObject(j) ?: continue
                val role = if (mObj.optString("role") == ChatRole.MODEL.name) {
                    ChatRole.MODEL
                } else {
                    ChatRole.USER
                }

                val attList = mutableListOf<ChatAttachmentMeta>()
                val attArr = mObj.optJSONArray("attachments")
                if (attArr != null) {
                    for (k in 0 until attArr.length()) {
                        val aObj = attArr.optJSONObject(k) ?: continue
                        val fileName = aObj.optString("fileName").takeIf { it.isNotBlank() } ?: continue
                        attList += ChatAttachmentMeta(
                            fileName = fileName,
                            mimeType = aObj.optString("mimeType", "application/octet-stream"),
                            localPath = aObj.optString("localPath").takeIf { it.isNotBlank() && it != "null" },
                            isImage = aObj.optBoolean("isImage", false),
                            isVideo = aObj.optBoolean("isVideo", false),
                            isAudio = aObj.optBoolean("isAudio", false)
                        )
                    }
                }

                val sourceList = mutableListOf<GroundingSource>()
                val srcArr = mObj.optJSONArray("groundingSources")
                if (srcArr != null) {
                    for (k in 0 until srcArr.length()) {
                        val sObj = srcArr.optJSONObject(k) ?: continue
                        val url = sObj.optString("url").takeIf { it.isNotBlank() } ?: continue
                        val title = sObj.optString("title").ifBlank { url }
                        sourceList += GroundingSource(
                            title = title,
                            url = url,
                            isUrlContext = sObj.optBoolean("isUrlContext", false)
                        )
                    }
                }

                val queryList = mutableListOf<String>()
                val qArr = mObj.optJSONArray("searchQueries")
                if (qArr != null) {
                    for (k in 0 until qArr.length()) {
                        val q = qArr.optString(k).takeIf { it.isNotBlank() }
                        if (q != null) queryList += q
                    }
                }

                messages += ChatMessage(
                    id = mObj.optString("id").ifBlank { UUID.randomUUID().toString() },
                    role = role,
                    text = mObj.optString("text", ""),
                    thinkingText = mObj.optString("thinkingText", ""),
                    timestampMillis = mObj.optLong("timestampMillis", fallbackTimestamp),
                    attachmentName = mObj.optString("attachmentName").takeIf { it.isNotBlank() && it != "null" },
                    attachments = attList,
                    groundingSources = sourceList,
                    searchQueries = queryList,
                    isStreaming = false,
                    isError = mObj.optBoolean("isError", false),
                    isBuildMode = mObj.optBoolean("isBuildMode", defaultBuildMode)
                )
            }
            return messages
        }
    }
}
