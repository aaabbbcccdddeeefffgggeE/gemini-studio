package com.example.model

enum class TaskAgentPhase {
    IDLE,
    PLANNING,
    EXECUTING_STEP,
    REVIEWING,
    PAUSED_FOR_HUMAN,
    PAUSED_BY_USER,
    AWAITING_CONFIRMATION,
    COMPLETED,
    ERROR
}

enum class TaskEngineProfile(
    val id: String,
    val label: String,
    val badge: String,
    val usesSingleWindow: Boolean,
    val usesArenaExecutor: Boolean
) {
    HYDROGEN_ARENA_HAIKU(
        id = "hydrogen_arena_haiku",
        label = "1. Hydrogen High + Haiku High",
        badge = "1 · Haiku High",
        usesSingleWindow = false,
        usesArenaExecutor = true
    ),
    HYDROGEN_LIVE_THINKING(
        id = "hydrogen_live_thinking",
        label = "2. Hydrogen High + 3.8 Live",
        badge = "2 · Live Ex",
        usesSingleWindow = false,
        usesArenaExecutor = false
    ),
    HYDROGEN_HIGH_SOLO(
        id = "hydrogen_high_solo",
        label = "3. Hydrogen High (всё сам)",
        badge = "3 · Hydrogen High",
        usesSingleWindow = false,
        usesArenaExecutor = false
    );

    companion object {
        fun fromId(id: String?): TaskEngineProfile = when (id?.trim()?.lowercase()) {
            "hydrogen_arena_haiku", "arena_claude_hydrogen" -> HYDROGEN_ARENA_HAIKU
            "hydrogen_live_thinking", "live_thinking_single" -> HYDROGEN_LIVE_THINKING
            "hydrogen_high_solo", "standard_hydrogen_flash" -> HYDROGEN_HIGH_SOLO
            else -> HYDROGEN_ARENA_HAIKU
        }
    }
}

enum class TaskPoolSlot(val label: String) {
    MAIN("Main"),
    LOW_1("Slot-1"),
    LOW_2("Slot-2"),
    ARENA("Arena");

    fun otherLow(): TaskPoolSlot = if (this == LOW_1) LOW_2 else LOW_1
}

enum class PoolSlotStatus {
    UNINITIALIZED,
    LOADING,
    READY,
    LOGIN_REQUIRED,
    BUSY
}

enum class TaskPlanStageStatus {
    PENDING,
    ACTIVE,
    COMPLETED,
    PAUSED
}

data class TaskPlanStage(
    val stageNumber: Int,
    val title: String,
    val status: TaskPlanStageStatus = TaskPlanStageStatus.ACTIVE,
    val detail: String? = null
)

data class TaskPoolState(
    val isWarmingUp: Boolean = false,
    val mainStatus: PoolSlotStatus = PoolSlotStatus.UNINITIALIZED,
    val low1Status: PoolSlotStatus = PoolSlotStatus.UNINITIALIZED,
    val low2Status: PoolSlotStatus = PoolSlotStatus.UNINITIALIZED,
    val arenaStatus: PoolSlotStatus = PoolSlotStatus.UNINITIALIZED,
    val activeLowSlot: TaskPoolSlot = TaskPoolSlot.LOW_1
) {
    val readyCount: Int
        get() = listOf(mainStatus, low1Status, low2Status)
            .count { it == PoolSlotStatus.READY || it == PoolSlotStatus.BUSY }

    fun readyCountFor(profile: TaskEngineProfile): Int = when (profile) {
        TaskEngineProfile.HYDROGEN_ARENA_HAIKU ->
            listOf(mainStatus, arenaStatus).count { it == PoolSlotStatus.READY || it == PoolSlotStatus.BUSY }
        TaskEngineProfile.HYDROGEN_LIVE_THINKING ->
            listOf(mainStatus, low1Status).count { it == PoolSlotStatus.READY || it == PoolSlotStatus.BUSY }
        TaskEngineProfile.HYDROGEN_HIGH_SOLO ->
            listOf(mainStatus, low1Status, low2Status).count { it == PoolSlotStatus.READY || it == PoolSlotStatus.BUSY }
    }

    fun totalCountFor(profile: TaskEngineProfile): Int = when (profile) {
        TaskEngineProfile.HYDROGEN_ARENA_HAIKU -> 2
        TaskEngineProfile.HYDROGEN_LIVE_THINKING -> 2
        TaskEngineProfile.HYDROGEN_HIGH_SOLO -> 3
    }

    val needsLogin: Boolean
        get() = mainStatus == PoolSlotStatus.LOGIN_REQUIRED ||
            low1Status == PoolSlotStatus.LOGIN_REQUIRED ||
            low2Status == PoolSlotStatus.LOGIN_REQUIRED ||
            arenaStatus == PoolSlotStatus.LOGIN_REQUIRED

    fun needsLoginFor(profile: TaskEngineProfile): Boolean = when (profile) {
        TaskEngineProfile.HYDROGEN_ARENA_HAIKU ->
            mainStatus == PoolSlotStatus.LOGIN_REQUIRED ||
                arenaStatus == PoolSlotStatus.LOGIN_REQUIRED
        TaskEngineProfile.HYDROGEN_LIVE_THINKING ->
            mainStatus == PoolSlotStatus.LOGIN_REQUIRED ||
                low1Status == PoolSlotStatus.LOGIN_REQUIRED
        TaskEngineProfile.HYDROGEN_HIGH_SOLO ->
            mainStatus == PoolSlotStatus.LOGIN_REQUIRED ||
                low1Status == PoolSlotStatus.LOGIN_REQUIRED ||
                low2Status == PoolSlotStatus.LOGIN_REQUIRED
    }

    val isMainReady: Boolean
        get() = mainStatus == PoolSlotStatus.READY || mainStatus == PoolSlotStatus.BUSY

    val isArenaReady: Boolean
        get() = arenaStatus == PoolSlotStatus.READY || arenaStatus == PoolSlotStatus.BUSY

    val isAnyLowReady: Boolean
        get() = low1Status == PoolSlotStatus.READY || low2Status == PoolSlotStatus.READY

    fun statusFor(slot: TaskPoolSlot): PoolSlotStatus = when (slot) {
        TaskPoolSlot.MAIN -> mainStatus
        TaskPoolSlot.LOW_1 -> low1Status
        TaskPoolSlot.LOW_2 -> low2Status
        TaskPoolSlot.ARENA -> arenaStatus
    }

    fun withSlotStatus(slot: TaskPoolSlot, status: PoolSlotStatus): TaskPoolState = when (slot) {
        TaskPoolSlot.MAIN -> copy(mainStatus = status)
        TaskPoolSlot.LOW_1 -> copy(low1Status = status)
        TaskPoolSlot.LOW_2 -> copy(low2Status = status)
        TaskPoolSlot.ARENA -> copy(arenaStatus = status)
    }
}

data class TaskStepLog(
    val stepNumber: Int,
    val actor: String,
    val summary: String,
    val url: String = "",
    val isPauseOrError: Boolean = false,
    val slotTag: String? = null,
    val coordinatesText: String? = null
)

data class PendingCriticalAction(
    val title: String,
    val description: String,
    val actionType: String = "payment_or_order",
    val detailsSummary: String = "",
    val pendingAction: BrowserActionResponse,
    val snapshot: DomSnapshot
)

data class TaskAgentState(
    val phase: TaskAgentPhase = TaskAgentPhase.IDLE,
    val goal: String = "",
    val engineProfile: TaskEngineProfile = TaskEngineProfile.HYDROGEN_ARENA_HAIKU,
    val commanderModelId: String = "gemini-4-hydrogen",
    val commanderThinking: ThinkingLevel = ThinkingLevel.HIGH,
    val executorModelId: String = "claude-haiku-high",
    val executorThinking: ThinkingLevel = ThinkingLevel.HIGH,
    val planSummary: String = "",
    val selfPlanLines: List<String> = emptyList(),
    val needsBrowser: Boolean = true,
    val liveActivityText: String = "",
    val rateLimitCooldownSeconds: Int? = null,
    val escalationCount: Int = 0,
    val planStages: List<TaskPlanStage> = emptyList(),
    val currentSubgoal: String = "",
    val currentUrl: String = "about:blank",
    val pageTitle: String = "",
    val isBrowserVisible: Boolean = false,
    val hasActiveBrowserSession: Boolean = false,
    val stepCount: Int = 0,
    val maxSteps: Int = 40,
    val softStepBudget: Int = 40,
    val pauseReason: String? = null,
    val stepLogs: List<TaskStepLog> = emptyList(),
    val targetMessageId: String? = null,
    val plannerChatUrl: String? = null,
    val poolState: TaskPoolState = TaskPoolState(),
    val latestScreenshotBase64: String? = null,
    val lastActionSummary: String? = null,
    val isCardMinimized: Boolean = false,
    val pendingConfirmation: PendingCriticalAction? = null,
    val timerRemainingSeconds: Int? = null,
    val timerTotalSeconds: Int? = null,
    val timerLabel: String? = null
) {
    val isRunning: Boolean
        get() = phase == TaskAgentPhase.PLANNING ||
            phase == TaskAgentPhase.EXECUTING_STEP ||
            phase == TaskAgentPhase.REVIEWING

    val isPaused: Boolean
        get() = phase == TaskAgentPhase.PAUSED_FOR_HUMAN ||
            phase == TaskAgentPhase.PAUSED_BY_USER

    val isAwaitingConfirmation: Boolean
        get() = phase == TaskAgentPhase.AWAITING_CONFIRMATION

    val needsUserAttention: Boolean
        get() = isPaused || isAwaitingConfirmation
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
    val elements: List<DomElementInfo> = emptyList(),
    val isBlockedOrError: Boolean = false,
    val diagnosticHint: String? = null
) {
    fun toPromptSummary(): String = buildString {
        appendLine("URL: $url")
        if (title.isNotBlank()) appendLine("Заголовок: $title")
        if (isBlockedOrError && !diagnosticHint.isNullOrBlank()) {
            appendLine("Диагностика страницы: $diagnosticHint")
        }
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
    val selfPlan: List<String> = emptyList(),
    val needsBrowser: Boolean = true,
    val directAnswer: String? = null,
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
    val result: String? = null,
    val confirmationTitle: String? = null,
    val confirmationDetails: String? = null,
    val askVerify: Boolean = false,
    val batchActions: List<BrowserActionResponse> = emptyList()
)

data class CommanderReviewResponse(
    val status: String,
    val nextSubgoal: String? = null,
    val reason: String? = null,
    val finalAnswer: String? = null,
    val thoughtText: String = ""
)
