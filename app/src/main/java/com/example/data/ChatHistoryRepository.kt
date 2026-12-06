package com.example.data

import android.content.Context
import com.example.model.ChatMessage
import com.example.model.ChatRole
import com.example.model.ChatSession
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

    companion object {
        private const val HISTORY_FILE_NAME = "gemini_chat_history.json"
        private const val MAX_SAVED_SESSIONS = 50

        internal fun encodeSessionsJson(sessions: List<ChatSession>): String {
            val root = JSONArray()
            sessions.forEach { session ->
                val msgArray = JSONArray()
                session.messages.forEach { msg ->
                    msgArray.put(
                        JSONObject()
                            .put("id", msg.id)
                            .put("role", msg.role.name)
                            .put("text", msg.text)
                            .put("timestampMillis", msg.timestampMillis)
                            .put("attachmentName", msg.attachmentName)
                            .put("isError", msg.isError)
                            .put("isBuildMode", msg.isBuildMode)
                    )
                }
                root.put(
                    JSONObject()
                        .put("id", session.id)
                        .put("title", session.title)
                        .put("modelId", session.modelId)
                        .put("isBuildMode", session.isBuildMode)
                        .put("updatedAtMillis", session.updatedAtMillis)
                        .put("messages", msgArray)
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
                val messages = mutableListOf<ChatMessage>()
                for (j in 0 until msgArr.length()) {
                    val mObj = msgArr.optJSONObject(j) ?: continue
                    val role = if (mObj.optString("role") == ChatRole.MODEL.name) {
                        ChatRole.MODEL
                    } else {
                        ChatRole.USER
                    }
                    messages += ChatMessage(
                        id = mObj.optString("id").ifBlank { UUID.randomUUID().toString() },
                        role = role,
                        text = mObj.optString("text", ""),
                        timestampMillis = mObj.optLong("timestampMillis", updatedAt),
                        attachmentName = mObj.optString("attachmentName").takeIf { it.isNotBlank() && it != "null" },
                        isStreaming = false,
                        isError = mObj.optBoolean("isError", false),
                        isBuildMode = mObj.optBoolean("isBuildMode", isBuild)
                    )
                }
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
    }
}
