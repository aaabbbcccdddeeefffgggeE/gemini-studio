package com.example.model

enum class TaskAgentPhase {
    IDLE,
    PLANNING,
    EXECUTING_STEP,
    REVIEWING,
    PAUSED_FOR_HUMAN,
    PAUSED_BY_USER,
    COMPLETED,
    ERROR
}

data class TaskStepLog(
    val stepNumber: Int,
    val actor: String,
    val summary: String,
    val url: String = "",
    val isPauseOrError: Boolean = false
)

data class TaskAgentState(
    val phase: TaskAgentPhase = TaskAgentPhase.IDLE,
    val goal: String = "",
    val commanderModelId: String = "gemini-4-hydrogen",
    val commanderThinking: ThinkingLevel = ThinkingLevel.HIGH,
    val executorModelId: String = "gemini-3.8-flash",
    val executorThinking: ThinkingLevel = ThinkingLevel.HIGH,
    val planSummary: String = "",
    val currentSubgoal: String = "",
    val currentUrl: String = "about:blank",
    val pageTitle: String = "",
    val isBrowserVisible: Boolean = false,
    val hasActiveBrowserSession: Boolean = false,
    val stepCount: Int = 0,
    val maxSteps: Int = 16,
    val pauseReason: String? = null,
    val stepLogs: List<TaskStepLog> = emptyList(),
    val targetMessageId: String? = null,
    val plannerChatUrl: String? = null
) {
    val isRunning: Boolean
        get() = phase == TaskAgentPhase.PLANNING ||
            phase == TaskAgentPhase.EXECUTING_STEP ||
            phase == TaskAgentPhase.REVIEWING

    val isPaused: Boolean
        get() = phase == TaskAgentPhase.PAUSED_FOR_HUMAN ||
            phase == TaskAgentPhase.PAUSED_BY_USER
}

data class DomElementInfo(
    val id: Int,
    val tag: String,
    val role: String,
    val type: String,
    val label: String,
    val value: String,
    val href: String,
    val cx: Int,
    val cy: Int
)

data class DomSnapshot(
    val url: String = "",
    val title: String = "",
    val scrollY: Int = 0,
    val scrollHeight: Int = 0,
    val viewportWidth: Int = 0,
    val viewportHeight: Int = 0,
    val visibleText: String = "",
    val elements: List<DomElementInfo> = emptyList()
) {
    fun toPromptSummary(): String = buildString {
        appendLine("URL: $url")
        if (title.isNotBlank()) appendLine("Заголовок: $title")
        appendLine("Прокрутка: $scrollY / $scrollHeight (экран ${viewportWidth}x${viewportHeight})")
        if (elements.isNotEmpty()) {
            appendLine("Интерактивные элементы:")
            elements.take(45).forEach { el ->
                val parts = buildList {
                    add("[${el.id}]")
                    add("<${el.tag}>")
                    if (el.type.isNotBlank()) add("type=${el.type}")
                    if (el.role.isNotBlank() && el.role != el.tag) add("role=${el.role}")
                    if (el.label.isNotBlank()) add("\"${el.label}\"")
                    if (el.value.isNotBlank()) add("val=\"${el.value}\"")
                    if (el.href.isNotBlank()) add("href=\"${el.href}\"")
                    add("pos=(${el.cx},${el.cy})")
                }
                appendLine(parts.joinToString(" "))
            }
        }
        if (visibleText.isNotBlank()) {
            appendLine("Видимый текст страницы:")
            appendLine(visibleText.take(2200))
        }
    }
}

data class CommanderPlanResponse(
    val planSummary: String,
    val subgoal: String,
    val startUrl: String?,
    val needsHumanFirst: Boolean = false,
    val humanReason: String? = null,
    val thoughtText: String = ""
)

data class BrowserActionResponse(
    val thought: String,
    val action: String,
    val elementId: Int? = null,
    val x: Int? = null,
    val y: Int? = null,
    val text: String? = null,
    val submit: Boolean = false,
    val url: String? = null,
    val direction: String = "down",
    val seconds: Int = 2,
    val reason: String? = null,
    val result: String? = null
)

data class CommanderReviewResponse(
    val status: String,
    val nextSubgoal: String? = null,
    val reason: String? = null,
    val finalAnswer: String? = null,
    val thoughtText: String = ""
)
