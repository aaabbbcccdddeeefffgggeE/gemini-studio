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

data class TaskFactEntry(
    val key: String,
    val value: String
)

data class TaskActionRecord(
    val stepNumber: Int,
    val action: String,
    val target: String = "",
    val outcome: String = "",
    val stateChanged: Boolean = true
)

data class TaskScratchpad(
    val visitedUrls: List<String> = emptyList(),
    val extractedFacts: List<TaskFactEntry> = emptyList(),
    val failedTargets: List<String> = emptyList(),
    val lastActions: List<TaskActionRecord> = emptyList()
) {
    fun recordVisitedUrl(url: String): TaskScratchpad {
        val clean = url.trim().take(240)
        if (clean.isBlank() || clean == "about:blank" || clean.startsWith("chrome-error://")) return this
        val next = (visitedUrls.filterNot { it == clean } + clean).takeLast(MAX_VISITED_URLS)
        return copy(visitedUrls = next)
    }

    fun recordFact(key: String, value: String): TaskScratchpad {
        val cleanKey = key.trim().take(60)
        val cleanVal = value.trim().take(240)
        if (cleanKey.isBlank() || cleanVal.isBlank()) return this
        val filtered = extractedFacts.filterNot { it.key.equals(cleanKey, ignoreCase = true) }
        return copy(extractedFacts = (filtered + TaskFactEntry(cleanKey, cleanVal)).takeLast(MAX_FACTS))
    }

    fun recordFacts(facts: Map<String, String>): TaskScratchpad {
        var cur = this
        facts.forEach { (k, v) -> cur = cur.recordFact(k, v) }
        return cur
    }

    fun recordFailedTarget(targetSignature: String): TaskScratchpad {
        val clean = targetSignature.trim().take(120)
        if (clean.isBlank()) return this
        val next = (failedTargets.filterNot { it == clean } + clean).takeLast(MAX_FAILED_TARGETS)
        return copy(failedTargets = next)
    }

    fun recordAction(record: TaskActionRecord): TaskScratchpad {
        val next = (lastActions + record).takeLast(MAX_LAST_ACTIONS)
        return copy(lastActions = next)
    }

    fun isEmpty(): Boolean =
        visitedUrls.isEmpty() && extractedFacts.isEmpty() && failedTargets.isEmpty() && lastActions.isEmpty()

    fun toPromptSummary(): String = buildString {
        if (visitedUrls.isNotEmpty()) {
            appendLine("Посещённые URL: ${visitedUrls.takeLast(8).joinToString(" -> ")}")
        }
        if (extractedFacts.isNotEmpty()) {
            appendLine("Собранные факты:")
            extractedFacts.forEach { fact ->
                appendLine("- ${fact.key}: ${fact.value}")
            }
        }
        if (failedTargets.isNotEmpty()) {
            appendLine("Неудачные цели (НЕ повторяй эти клики/ввод): ${failedTargets.joinToString("; ")}")
        }
        if (lastActions.isNotEmpty()) {
            appendLine("Последние действия (до 5):")
            lastActions.takeLast(5).forEach { act ->
                val stateLabel = if (act.stateChanged) "изменил экран" else "БЕЗ ИЗМЕНЕНИЙ"
                val targetPart = if (act.target.isNotBlank()) " (${act.target})" else ""
                appendLine("- Шаг #${act.stepNumber}: ${act.action}$targetPart -> ${act.outcome.take(90)} [$stateLabel]")
            }
        }
    }.trim()

    companion object {
        const val MAX_VISITED_URLS = 20
        const val MAX_FACTS = 25
        const val MAX_FAILED_TARGETS = 20
        const val MAX_LAST_ACTIONS = 5

        fun buildTargetSignature(url: String, elementId: Int?, x: Int?, y: Int?): String? {
            val hostOrUrl = url.trim().substringAfter("://").substringBefore('?').take(60)
            return when {
                elementId != null -> "el[$elementId]@$hostOrUrl"
                x != null && y != null -> "xy(${x},${y})@$hostOrUrl"
                else -> null
            }
        }
    }
}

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
    val timerLabel: String? = null,
    val scratchpad: TaskScratchpad = TaskScratchpad(),
    val lastDomHash: String? = null,
    val consecutiveUnchangedSteps: Int = 0,
    val lastClickFailed: Boolean = false,
    val hasResumableCheckpoint: Boolean = false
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
    val cy: Int,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0
) {
    fun toPromptLine(): String = buildList {
        add("[$id]")
        add("<$tag>")
        if (type.isNotBlank()) add("type=$type")
        if (role.isNotBlank() && role != tag) add("role=$role")
        if (label.isNotBlank()) add("\"$label\"")
        if (value.isNotBlank()) add("val=\"$value\"")
        if (href.isNotBlank()) add("href=\"$href\"")
        add("pos=($cx,$cy)")
    }.joinToString(" ")
}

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
    val diagnosticHint: String? = null,
    val stateHash: String = ""
) {
    val scrollPercent: Int
        get() {
            val maxScroll = (scrollHeight - viewportHeight).coerceAtLeast(0)
            return if (maxScroll == 0) 0 else ((scrollY * 100f) / maxScroll).toInt().coerceIn(0, 100)
        }

    fun toPromptSummary(): String = buildString {
        appendLine("URL: $url")
        if (title.isNotBlank()) appendLine("Заголовок: $title")
        if (isBlockedOrError && !diagnosticHint.isNullOrBlank()) {
            appendLine("Диагностика страницы: $diagnosticHint")
        }
        appendLine("Прокрутка: $scrollY / $scrollHeight (${scrollPercent}%, экран ${viewportWidth}x${viewportHeight})")
        if (elements.isNotEmpty()) {
            appendLine("Интерактивные элементы:")
            elements.take(45).forEach { el ->
                appendLine(el.toPromptLine())
            }
        }
        if (visibleText.isNotBlank()) {
            appendLine("Видимый текст страницы:")
            appendLine(visibleText.take(2200))
        }
    }
}

data class DomDiff(
    val url: String = "",
    val title: String = "",
    val stateHash: String = "",
    val isFullSnapshot: Boolean = true,
    val scrollY: Int = 0,
    val scrollHeight: Int = 0,
    val scrollPercent: Int = 0,
    val viewportWidth: Int = 0,
    val viewportHeight: Int = 0,
    val addedOrChangedElements: List<DomElementInfo> = emptyList(),
    val removedElementIds: List<Int> = emptyList(),
    val visibleText: String = "",
    val textChanged: Boolean = true,
    val isBlockedOrError: Boolean = false,
    val diagnosticHint: String? = null
) {
    fun toPromptSummary(): String = buildString {
        if (isFullSnapshot) {
            appendLine("URL: $url")
            if (title.isNotBlank()) appendLine("Заголовок: $title")
            if (isBlockedOrError && !diagnosticHint.isNullOrBlank()) {
                appendLine("Диагностика страницы: $diagnosticHint")
            }
            appendLine("Прокрутка: $scrollY / $scrollHeight (${scrollPercent}%, экран ${viewportWidth}x${viewportHeight})")
            if (addedOrChangedElements.isNotEmpty()) {
                appendLine("Интерактивные элементы:")
                addedOrChangedElements.take(45).forEach { el ->
                    appendLine(el.toPromptLine())
                }
            }
            if (visibleText.isNotBlank()) {
                appendLine("Видимый текст страницы:")
                appendLine(visibleText.take(2200))
            }
        } else {
            appendLine("URL (без перехода): $url")
            if (title.isNotBlank()) appendLine("Заголовок: $title")
            if (isBlockedOrError && !diagnosticHint.isNullOrBlank()) {
                appendLine("Диагностика страницы: $diagnosticHint")
            }
            appendLine("DOM Diff | Прокрутка: $scrollPercent% ($scrollY/$scrollHeight) | Экран: ${viewportWidth}x${viewportHeight}")
            if (addedOrChangedElements.isNotEmpty()) {
                appendLine("Новые/обновлённые элементы (${addedOrChangedElements.size}):")
                addedOrChangedElements.take(35).forEach { el ->
                    appendLine(el.toPromptLine())
                }
            } else {
                appendLine("Интерактивные элементы: без изменений")
            }
            if (removedElementIds.isNotEmpty()) {
                appendLine("Исчезли элементы: ${removedElementIds.take(20).joinToString(",") { "[$it]" }}")
            }
            if (textChanged && visibleText.isNotBlank()) {
                appendLine("Обновлённый текст страницы:")
                appendLine(visibleText.take(1800))
            } else if (!textChanged) {
                appendLine("Видимый текст страницы не изменился.")
            }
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
    val thoughtText: String = "",
    val extractedFacts: Map<String, String> = emptyMap()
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
    val batchActions: List<BrowserActionResponse> = emptyList(),
    val selector: String? = null,
    val urlContains: String? = null,
    val domIdleMs: Int? = null,
    val timeoutMs: Int? = null,
    val extractedFacts: Map<String, String> = emptyMap()
)

data class CommanderReviewResponse(
    val status: String,
    val nextSubgoal: String? = null,
    val reason: String? = null,
    val finalAnswer: String? = null,
    val thoughtText: String = "",
    val selfPlan: List<String> = emptyList(),
    val extractedFacts: Map<String, String> = emptyMap()
)
