package com.example.data

import android.content.Context
import com.example.model.TaskActionRecord
import com.example.model.TaskAgentPhase
import com.example.model.TaskAgentState
import com.example.model.TaskEngineProfile
import com.example.model.TaskFactEntry
import com.example.model.TaskPlanStage
import com.example.model.TaskPlanStageStatus
import com.example.model.TaskScratchpad
import com.example.model.TaskStepLog
import com.example.model.ThinkingLevel
import com.example.ui.webview.PersistedBrowserSession
import com.example.ui.webview.PlaygroundWebBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

class TaskCheckpointStore(private val context: Context) {

    private fun checkpointFileFor(accountKey: String): File {
        val norm = PlaygroundWebBridge.normalizeAuthUserValue(accountKey)
        val fileName = if (norm.isBlank()) {
            CHECKPOINT_FILE_NAME
        } else {
            "task_agent_checkpoint_${accountSlug(norm)}.json"
        }
        return File(context.filesDir, fileName)
    }

    private fun browserSessionFileFor(accountKey: String): File {
        val norm = PlaygroundWebBridge.normalizeAuthUserValue(accountKey)
        val fileName = if (norm.isBlank()) {
            BROWSER_SESSION_FILE_NAME
        } else {
            "task_browser_session_${accountSlug(norm)}.json"
        }
        return File(context.filesDir, fileName)
    }

    suspend fun save(state: TaskAgentState, accountKey: String = "") = withContext(Dispatchers.IO) {
        if (state.phase == TaskAgentPhase.IDLE || state.goal.isBlank()) {
            clearSync(accountKey)
            return@withContext
        }
        val targetFile = checkpointFileFor(accountKey)
        runCatching {
            val encoded = encodeCheckpointJson(state)
            val tmp = File(context.filesDir, "${targetFile.name}.tmp")
            tmp.writeText(encoded, Charsets.UTF_8)
            if (!tmp.renameTo(targetFile)) {
                targetFile.writeText(encoded, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    suspend fun load(accountKey: String = ""): TaskAgentState? = withContext(Dispatchers.IO) {
        val targetFile = checkpointFileFor(accountKey)
        runCatching {
            if (!targetFile.exists()) return@runCatching null
            val raw = targetFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) return@runCatching null
            decodeCheckpointJson(raw)
        }.getOrNull()
    }

    suspend fun clear(accountKey: String = "") = withContext(Dispatchers.IO) {
        clearSync(accountKey)
    }

    suspend fun saveBrowserSession(
        session: PersistedBrowserSession,
        accountKey: String = session.accountKey
    ) = withContext(Dispatchers.IO) {
        if (!session.hasActiveBrowserSession && !session.currentUrl.startsWith("http")) {
            clearBrowserSessionSync(accountKey)
            return@withContext
        }
        val targetFile = browserSessionFileFor(accountKey)
        runCatching {
            val encoded = encodeBrowserSessionJson(session)
            val tmp = File(context.filesDir, "${targetFile.name}.tmp")
            tmp.writeText(encoded, Charsets.UTF_8)
            if (!tmp.renameTo(targetFile)) {
                targetFile.writeText(encoded, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    suspend fun loadBrowserSession(accountKey: String = ""): PersistedBrowserSession? = withContext(Dispatchers.IO) {
        val targetFile = browserSessionFileFor(accountKey)
        runCatching {
            if (!targetFile.exists()) return@runCatching null
            val raw = targetFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) return@runCatching null
            decodeBrowserSessionJson(raw)
        }.getOrNull()
    }

    suspend fun clearBrowserSession(accountKey: String = "") = withContext(Dispatchers.IO) {
        clearBrowserSessionSync(accountKey)
    }

    private fun clearSync(accountKey: String = "") {
        val targetFile = checkpointFileFor(accountKey)
        runCatching {
            if (targetFile.exists()) targetFile.delete()
        }
    }

    private fun clearBrowserSessionSync(accountKey: String = "") {
        val targetFile = browserSessionFileFor(accountKey)
        runCatching {
            if (targetFile.exists()) targetFile.delete()
        }
    }

    companion object {
        private const val CHECKPOINT_FILE_NAME = "task_agent_checkpoint.json"
        private const val BROWSER_SESSION_FILE_NAME = "task_browser_session.json"
        private const val SCHEMA_VERSION = 1

        fun accountSlug(normalizedAccountKey: String): String {
            if (normalizedAccountKey.isBlank()) return "primary"
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(normalizedAccountKey.lowercase().toByteArray(Charsets.UTF_8))
                .take(8)
                .joinToString("") { "%02x".format(it) }
            val safePrefix = normalizedAccountKey
                .lowercase()
                .replace(Regex("[^a-z0-9]"), "_")
                .trim('_')
                .take(16)
                .ifBlank { "acct" }
            return "${safePrefix}_$digest"
        }

        fun encodeCheckpointJson(state: TaskAgentState): String {
            val root = JSONObject()
                .put("version", SCHEMA_VERSION)
                .put("savedAtMillis", System.currentTimeMillis())
                .put("phase", state.phase.name)
                .put("goal", state.goal)
                .put("engineProfile", state.engineProfile.id)
                .put("commanderModelId", state.commanderModelId)
                .put("commanderThinking", state.commanderThinking.apiValue)
                .put("executorModelId", state.executorModelId)
                .put("executorThinking", state.executorThinking.apiValue)
                .put("planSummary", state.planSummary)
                .put("needsBrowser", state.needsBrowser)
                .put("liveActivityText", state.liveActivityText)
                .put("escalationCount", state.escalationCount)
                .put("currentSubgoal", state.currentSubgoal)
                .put("currentUrl", state.currentUrl)
                .put("pageTitle", state.pageTitle)
                .put("stepCount", state.stepCount)
                .put("maxSteps", state.maxSteps)
                .put("softStepBudget", state.softStepBudget)
                .put("pauseReason", state.pauseReason)
                .put("targetMessageId", state.targetMessageId)
                .put("plannerChatUrl", state.plannerChatUrl)
                .put("lastActionSummary", state.lastActionSummary)
                .put("lastDomHash", state.lastDomHash)
                .put("consecutiveUnchangedSteps", state.consecutiveUnchangedSteps)
                .put("lastClickFailed", state.lastClickFailed)

            val selfPlanArr = JSONArray()
            state.selfPlanLines.forEach { selfPlanArr.put(it) }
            root.put("selfPlanLines", selfPlanArr)

            val stagesArr = JSONArray()
            state.planStages.forEach { st ->
                stagesArr.put(
                    JSONObject()
                        .put("stageNumber", st.stageNumber)
                        .put("title", st.title)
                        .put("status", st.status.name)
                        .put("detail", st.detail)
                )
            }
            root.put("planStages", stagesArr)

            val logsArr = JSONArray()
            state.stepLogs.takeLast(80).forEach { log ->
                logsArr.put(
                    JSONObject()
                        .put("stepNumber", log.stepNumber)
                        .put("actor", log.actor)
                        .put("summary", log.summary)
                        .put("url", log.url)
                        .put("isPauseOrError", log.isPauseOrError)
                        .put("slotTag", log.slotTag)
                        .put("coordinatesText", log.coordinatesText)
                )
            }
            root.put("stepLogs", logsArr)
            root.put("scratchpad", encodeScratchpad(state.scratchpad))

            return root.toString()
        }

        fun decodeCheckpointJson(rawJson: String): TaskAgentState? {
            val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
            val goal = obj.optString("goal").trim()
            if (goal.isBlank()) return null

            val rawPhase = runCatching {
                TaskAgentPhase.valueOf(obj.optString("phase", TaskAgentPhase.PAUSED_BY_USER.name))
            }.getOrDefault(TaskAgentPhase.PAUSED_BY_USER)

            if (rawPhase == TaskAgentPhase.IDLE || rawPhase == TaskAgentPhase.COMPLETED) {
                return null
            }

            val profile = TaskEngineProfile.fromId(obj.optString("engineProfile"))
            val stepCount = obj.optInt("stepCount", 0).coerceAtLeast(0)

            // Convert interrupted running phases safely into a resumable paused state
            val restoredPhase = when (rawPhase) {
                TaskAgentPhase.PLANNING,
                TaskAgentPhase.EXECUTING_STEP,
                TaskAgentPhase.REVIEWING,
                TaskAgentPhase.AWAITING_CONFIRMATION -> TaskAgentPhase.PAUSED_BY_USER
                else -> rawPhase
            }

            val selfPlanLines = buildList {
                val arr = obj.optJSONArray("selfPlanLines")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val line = arr.optString(i).trim()
                        if (line.isNotBlank()) add(line)
                    }
                }
            }

            val stages = buildList {
                val arr = obj.optJSONArray("planStages")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val sObj = arr.optJSONObject(i) ?: continue
                        val status = runCatching {
                            TaskPlanStageStatus.valueOf(sObj.optString("status"))
                        }.getOrDefault(TaskPlanStageStatus.PAUSED)
                        val normalizedStatus = if (status == TaskPlanStageStatus.ACTIVE) {
                            TaskPlanStageStatus.PAUSED
                        } else {
                            status
                        }
                        add(
                            TaskPlanStage(
                                stageNumber = sObj.optInt("stageNumber", i + 1),
                                title = sObj.optString("title"),
                                status = normalizedStatus,
                                detail = sObj.optString("detail").takeIf { it.isNotBlank() && it != "null" }
                            )
                        )
                    }
                }
            }

            val stepLogs = buildList {
                val arr = obj.optJSONArray("stepLogs")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val lObj = arr.optJSONObject(i) ?: continue
                        add(
                            TaskStepLog(
                                stepNumber = lObj.optInt("stepNumber", 0),
                                actor = lObj.optString("actor"),
                                summary = lObj.optString("summary"),
                                url = lObj.optString("url"),
                                isPauseOrError = lObj.optBoolean("isPauseOrError", false),
                                slotTag = lObj.optString("slotTag").takeIf { it.isNotBlank() && it != "null" },
                                coordinatesText = lObj.optString("coordinatesText").takeIf { it.isNotBlank() && it != "null" }
                            )
                        )
                    }
                }
            }

            val savedPauseReason = obj.optString("pauseReason").takeIf { it.isNotBlank() && it != "null" }
            val restoredPauseReason = savedPauseReason
                ?: "Восстановлено с шага $stepCount. Нажмите «Продолжить», чтобы возобновить выполнение."

            return TaskAgentState(
                phase = restoredPhase,
                goal = goal,
                engineProfile = profile,
                commanderModelId = obj.optString("commanderModelId").ifBlank { "gemini-4-hydrogen" },
                commanderThinking = ThinkingLevel.fromApiValue(obj.optString("commanderThinking")),
                executorModelId = obj.optString("executorModelId").ifBlank { "claude-haiku-high" },
                executorThinking = ThinkingLevel.fromApiValue(obj.optString("executorThinking")),
                planSummary = obj.optString("planSummary"),
                selfPlanLines = selfPlanLines,
                needsBrowser = obj.optBoolean("needsBrowser", true),
                liveActivityText = "Готово к продолжению с шага $stepCount",
                escalationCount = obj.optInt("escalationCount", 0),
                planStages = stages,
                currentSubgoal = obj.optString("currentSubgoal"),
                currentUrl = obj.optString("currentUrl").ifBlank { "about:blank" },
                pageTitle = obj.optString("pageTitle"),
                isBrowserVisible = false,
                hasActiveBrowserSession = true,
                stepCount = stepCount,
                maxSteps = obj.optInt("maxSteps", 40).coerceAtLeast(10),
                softStepBudget = obj.optInt("softStepBudget", 40).coerceAtLeast(stepCount + 10),
                pauseReason = restoredPauseReason,
                stepLogs = stepLogs,
                targetMessageId = obj.optString("targetMessageId").takeIf { it.isNotBlank() && it != "null" },
                plannerChatUrl = obj.optString("plannerChatUrl").takeIf { it.isNotBlank() && it != "null" },
                lastActionSummary = obj.optString("lastActionSummary").takeIf { it.isNotBlank() && it != "null" },
                scratchpad = decodeScratchpad(obj.optJSONObject("scratchpad")),
                lastDomHash = obj.optString("lastDomHash").takeIf { it.isNotBlank() && it != "null" },
                consecutiveUnchangedSteps = obj.optInt("consecutiveUnchangedSteps", 0),
                lastClickFailed = obj.optBoolean("lastClickFailed", false),
                hasResumableCheckpoint = true
            )
        }

        fun encodeScratchpad(scratchpad: TaskScratchpad): JSONObject {
            val urls = JSONArray()
            scratchpad.visitedUrls.forEach { urls.put(it) }

            val facts = JSONArray()
            scratchpad.extractedFacts.forEach { entry ->
                facts.put(JSONObject().put("key", entry.key).put("value", entry.value))
            }

            val failed = JSONArray()
            scratchpad.failedTargets.forEach { failed.put(it) }

            val actions = JSONArray()
            scratchpad.lastActions.forEach { act ->
                actions.put(
                    JSONObject()
                        .put("stepNumber", act.stepNumber)
                        .put("action", act.action)
                        .put("target", act.target)
                        .put("outcome", act.outcome)
                        .put("stateChanged", act.stateChanged)
                )
            }

            return JSONObject()
                .put("visitedUrls", urls)
                .put("extractedFacts", facts)
                .put("failedTargets", failed)
                .put("lastActions", actions)
        }

        fun decodeScratchpad(obj: JSONObject?): TaskScratchpad {
            if (obj == null) return TaskScratchpad()
            val urls = buildList {
                val arr = obj.optJSONArray("visitedUrls")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val u = arr.optString(i).trim()
                        if (u.isNotBlank()) add(u)
                    }
                }
            }
            val facts = buildList {
                val arr = obj.optJSONArray("extractedFacts")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val f = arr.optJSONObject(i) ?: continue
                        val k = f.optString("key").trim()
                        val v = f.optString("value").trim()
                        if (k.isNotBlank() && v.isNotBlank()) add(TaskFactEntry(k, v))
                    }
                }
            }
            val failed = buildList {
                val arr = obj.optJSONArray("failedTargets")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val t = arr.optString(i).trim()
                        if (t.isNotBlank()) add(t)
                    }
                }
            }
            val actions = buildList {
                val arr = obj.optJSONArray("lastActions")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val a = arr.optJSONObject(i) ?: continue
                        add(
                            TaskActionRecord(
                                stepNumber = a.optInt("stepNumber", 0),
                                action = a.optString("action"),
                                target = a.optString("target"),
                                outcome = a.optString("outcome"),
                                stateChanged = a.optBoolean("stateChanged", true)
                            )
                        )
                    }
                }
            }
            return TaskScratchpad(
                visitedUrls = urls.takeLast(TaskScratchpad.MAX_VISITED_URLS),
                extractedFacts = facts.takeLast(TaskScratchpad.MAX_FACTS),
                failedTargets = failed.takeLast(TaskScratchpad.MAX_FAILED_TARGETS),
                lastActions = actions.takeLast(TaskScratchpad.MAX_LAST_ACTIONS)
            )
        }

        fun encodeBrowserSessionJson(session: PersistedBrowserSession): String {
            val directArr = JSONArray()
            session.directHosts.forEach { directArr.put(it) }

            val visitedArr = JSONArray()
            session.visitedOrigins.forEach { visitedArr.put(it) }

            val cookiesObj = JSONObject()
            session.cookiesByOrigin.forEach { (origin, cookie) ->
                if (origin.isNotBlank() && cookie.isNotBlank()) {
                    cookiesObj.put(origin, cookie)
                }
            }

            return JSONObject()
                .put("version", SCHEMA_VERSION)
                .put("accountKey", PlaygroundWebBridge.normalizeAuthUserValue(session.accountKey))
                .put("currentUrl", session.currentUrl)
                .put("pageTitle", session.pageTitle)
                .put("hasActiveBrowserSession", session.hasActiveBrowserSession)
                .put("desktopMode", session.desktopMode)
                .put("manualPinnedModeName", session.manualPinnedModeName)
                .put("directHosts", directArr)
                .put("visitedOrigins", visitedArr)
                .put("cookiesByOrigin", cookiesObj)
                .toString()
        }

        fun decodeBrowserSessionJson(rawJson: String): PersistedBrowserSession? {
            val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
            val currentUrl = obj.optString("currentUrl").ifBlank { "about:blank" }
            val hasActive = obj.optBoolean("hasActiveBrowserSession", currentUrl.startsWith("http"))
            if (!hasActive && !currentUrl.startsWith("http")) return null

            val directHosts = buildList {
                val arr = obj.optJSONArray("directHosts")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val h = arr.optString(i).trim()
                        if (h.isNotBlank()) add(h)
                    }
                }
            }
            val visitedOrigins = buildList {
                val arr = obj.optJSONArray("visitedOrigins")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optString(i).trim()
                        if (o.isNotBlank()) add(o)
                    }
                }
            }
            val cookiesByOrigin = linkedMapOf<String, String>()
            val cookiesObj = obj.optJSONObject("cookiesByOrigin")
            if (cookiesObj != null) {
                val keys = cookiesObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = cookiesObj.optString(k)
                    if (k.isNotBlank() && v.isNotBlank()) {
                        cookiesByOrigin[k] = v
                    }
                }
            }

            return PersistedBrowserSession(
                accountKey = PlaygroundWebBridge.normalizeAuthUserValue(obj.optString("accountKey")),
                currentUrl = currentUrl,
                pageTitle = obj.optString("pageTitle"),
                hasActiveBrowserSession = hasActive,
                desktopMode = obj.optBoolean("desktopMode", false),
                manualPinnedModeName = obj.optString("manualPinnedModeName").takeIf { it.isNotBlank() && it != "null" },
                directHosts = directHosts,
                visitedOrigins = visitedOrigins,
                cookiesByOrigin = cookiesByOrigin
            )
        }
    }
}
