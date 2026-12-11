package com.example.data

import android.webkit.WebView
import com.example.model.BrowserActionResponse
import com.example.model.ChatAttachment
import com.example.model.CommanderPlanResponse
import com.example.model.DomDiff
import com.example.model.DomSnapshot
import com.example.model.PendingCriticalAction
import com.example.model.TaskActionRecord
import com.example.model.TaskAgentPhase
import com.example.model.TaskAgentState
import com.example.model.TaskEngineProfile
import com.example.model.TaskPlanStage
import com.example.model.TaskPlanStageStatus
import com.example.model.TaskPoolSlot
import com.example.model.TaskScratchpad
import com.example.model.TaskStepLog
import com.example.model.ThinkingLevel
import kotlin.math.abs
import com.example.ui.webview.ArenaPollSnapshot
import com.example.ui.webview.ArenaStatus
import com.example.ui.webview.ArenaWebBridge
import com.example.ui.webview.PlaygroundPollSnapshot
import com.example.ui.webview.PlaygroundSendConfig
import com.example.ui.webview.PlaygroundStatus
import com.example.ui.webview.PlaygroundWebBridge
import com.example.ui.webview.StudioWebViewController
import com.example.ui.webview.TaskBrowserController
import com.example.ui.webview.TaskPlaygroundPoolController
import com.example.ui.webview.TaskRouteMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

object TaskAgentRunner {

    private const val SOFT_STEP_INCREMENT = 25
    private const val MAX_RATE_LIMIT_RETRIES = 3
    private const val MAX_ESCALATIONS_PER_TASK = 4

    suspend fun run(
        apiKey: String,
        initialState: TaskAgentState,
        isResuming: Boolean,
        approvedPendingAction: PendingCriticalAction? = null,
        browserController: TaskBrowserController,
        onStateChange: (TaskAgentState) -> Unit,
        onThoughtDelta: (String) -> Unit,
        onStatusNotice: (String?) -> Unit,
        onCompleted: (finalAnswer: String, finalState: TaskAgentState) -> Unit,
        onError: (errorMessage: String, finalState: TaskAgentState) -> Unit,
        onCheckpoint: ((TaskAgentState) -> Unit)? = null
    ) {
        if (!isResuming) {
            browserController.resetDomDiffBaseline()
        }
        var state = initialState.copy(
            hasActiveBrowserSession = true,
            pauseReason = null,
            pendingConfirmation = null,
            timerRemainingSeconds = null,
            timerTotalSeconds = null,
            timerLabel = null,
            rateLimitCooldownSeconds = null,
            hasResumableCheckpoint = false,
            planStages = if (isResuming) resumePausedStages(initialState.planStages) else emptyList()
        )
        onStateChange(state)

        try {
            if (!isResuming) {
                val trivialPrompt = WebGroundingEngine.isTrivialDirectQuery(state.goal)
                state = state.copy(
                    phase = TaskAgentPhase.PLANNING,
                    liveActivityText = "Составляю план и проверяю, нужен ли браузер…"
                )
                onStateChange(state)

                val initSnapshot = if (browserController.hasAttachedWebView()) {
                    browserController.extractDomSnapshot()
                } else {
                    DomSnapshot(url = state.currentUrl, title = state.pageTitle)
                }
                val initSomScreenshot = if (!trivialPrompt && browserController.hasAttachedWebView() && initSnapshot.url.startsWith("http")) {
                    browserController.captureSomAnnotatedScreenshotBase64(initSnapshot.elements)
                } else {
                    null
                }
                val basePlanPrompt = TaskAgentProtocol.buildCommanderPlanPrompt(
                    userGoal = state.goal,
                    currentBrowserUrl = initSnapshot.url.ifBlank { state.currentUrl },
                    currentBrowserTitle = initSnapshot.title,
                    scratchpad = state.scratchpad
                )
                val planPrompt = if (trivialPrompt) {
                    "$basePlanPrompt\n\nПРИМЕЧАНИЕ: это самодостаточный/простой вопрос. Обязательно поставь \"needsBrowser\": false и дай готовый ответ в \"directAnswer\"."
                } else {
                    basePlanPrompt
                }

                val planRes = callApiWithRateLimitRetry(
                    apiKey = apiKey,
                    modelId = state.commanderModelId,
                    promptText = planPrompt,
                    systemInstruction = TaskAgentProtocol.COMMANDER_SYSTEM_INSTRUCTION,
                    thinkingLevel = state.commanderThinking,
                    screenshotJpegBase64 = initSomScreenshot,
                    includeThoughts = true,
                    expectJson = true,
                    responseSchemaJson = TaskAgentProtocol.COMMANDER_PLAN_SCHEMA_JSON,
                    stateProvider = { state },
                    onStateChange = { state = it; onStateChange(it) },
                    onStatusNotice = onStatusNotice
                )

                when (planRes) {
                    is StructuredStepResult.Failure -> {
                        val failed = state.copy(phase = TaskAgentPhase.ERROR, liveActivityText = "")
                        onError(planRes.message, failed)
                        return
                    }
                    is StructuredStepResult.Success -> {
                        if (planRes.thoughtText.isNotBlank()) {
                            onThoughtDelta("${planRes.thoughtText}\n\n")
                        }
                        var plan = TaskAgentProtocol.parseCommanderPlan(planRes.text, planRes.thoughtText)
                        if (trivialPrompt && plan.needsBrowser) {
                            plan = plan.copy(needsBrowser = false, startUrl = null)
                        }

                        state = state.copy(
                            planSummary = plan.planSummary,
                            selfPlanLines = plan.selfPlan,
                            needsBrowser = plan.needsBrowser,
                            planStages = initFirstPlanStage(plan.planSummary, plan.subgoal),
                            currentSubgoal = plan.subgoal,
                            scratchpad = state.scratchpad
                                .recordVisitedUrl(initSnapshot.url)
                                .recordFacts(plan.extractedFacts),
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = state.stepCount,
                                actor = "План",
                                summary = if (plan.needsBrowser) plan.planSummary else "Прямой ответ без браузера",
                                url = initSnapshot.url
                            )
                        )
                        onStateChange(state)
                        emitCheckpoint(state, onCheckpoint)
                        onStatusNotice(null)

                        if (!plan.needsBrowser) {
                            val directText = plan.directAnswer?.takeIf { it.isNotBlank() }
                                ?: synthesizeDirectNoBrowserAnswerApi(
                                    apiKey = apiKey,
                                    state = state,
                                    onStatusNotice = onStatusNotice
                                )
                                ?: plan.planSummary
                            val finished = state.copy(
                                phase = TaskAgentPhase.COMPLETED,
                                needsBrowser = false,
                                liveActivityText = "Ответ готов (без браузера)",
                                planStages = completePlanStages(state.planStages),
                                stepLogs = state.stepLogs + TaskStepLog(
                                    stepNumber = state.stepCount,
                                    actor = "Готово",
                                    summary = "Ответил сразу без открытия браузера"
                                )
                            )
                            onStateChange(finished)
                            onCompleted(directText, finished)
                            return
                        }

                        if (!awaitBrowserMount(browserController)) {
                            val failed = state.copy(
                                phase = TaskAgentPhase.ERROR,
                                pauseReason = "Отдельный браузер ещё не инициализирован",
                                liveActivityText = ""
                            )
                            onError("Не удалось инициализировать отдельный браузер Task.", failed)
                            return
                        }

                        val targetStartUrl = plan.startUrl
                            ?: if (initSnapshot.url.isBlank() || initSnapshot.url == "about:blank") {
                                "https://www.google.com"
                            } else {
                                null
                            }

                        if (!targetStartUrl.isNullOrBlank()) {
                            state = state.copy(liveActivityText = "Открываю ${shortHost(targetStartUrl)}…")
                            onStateChange(state)
                            browserController.executeAction(
                                BrowserActionResponse(
                                    thought = "Открываю стартовую страницу",
                                    action = "navigate",
                                    url = targetStartUrl
                                ),
                                initSnapshot
                            )
                        }

                        if (plan.needsHumanFirst) {
                            val reason = plan.humanReason
                                ?: "Войдите на сайт или подтвердите cookies в браузере, затем нажмите «Продолжить»."
                            val paused = state.copy(
                                phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                                isBrowserVisible = true,
                                pauseReason = reason,
                                liveActivityText = "Жду подтверждения или входа в браузере",
                                planStages = pausePlanStages(state.planStages, reason),
                                stepLogs = state.stepLogs + TaskStepLog(
                                    stepNumber = state.stepCount,
                                    actor = "Пауза",
                                    summary = plan.humanReason ?: "Ожидание ручного входа пользователя",
                                    isPauseOrError = true
                                )
                            )
                            onStateChange(paused)
                            return
                        }
                    }
                }
            }

            if (!awaitBrowserMount(browserController)) {
                val failed = state.copy(
                    phase = TaskAgentPhase.ERROR,
                    pauseReason = "Отдельный браузер ещё не инициализирован",
                    liveActivityText = ""
                )
                onError("Не удалось инициализировать отдельный браузер Task.", failed)
                return
            }

            if (isResuming && approvedPendingAction != null) {
                state = state.copy(liveActivityText = "Выполняю подтверждённое действие…")
                onStateChange(state)
                val execOutcome = browserController.executeAction(
                    approvedPendingAction.pendingAction,
                    approvedPendingAction.snapshot
                )
                delay(450L)
                val postConfirmSnap = browserController.extractDomSnapshot()
                val postConfirmShot = browserController.captureScreenshotBase64()
                state = state.copy(
                    currentUrl = postConfirmSnap.url.ifBlank { state.currentUrl },
                    pageTitle = postConfirmSnap.title.ifBlank { state.pageTitle },
                    latestScreenshotBase64 = postConfirmShot ?: state.latestScreenshotBase64,
                    lastActionSummary = execOutcome,
                    stepLogs = state.stepLogs + TaskStepLog(
                        stepNumber = state.stepCount,
                        actor = "Подтверждено",
                        summary = "Подтверждено пользователем: $execOutcome",
                        url = postConfirmSnap.url
                    )
                )
                onStateChange(state)
            }

            var currentStep = state.stepCount
            var safetyTextOnlyMode = false
            var orchestratorHint: String? = null
            var pendingForcedEscalationReason: String? = null
            var previousSnapshot: DomSnapshot? = null
            val autoDirectFallbackUrls = mutableSetOf<String>()

            while (currentCoroutineContext().isActive && currentStep < state.softStepBudget) {
                currentStep++
                state = state.copy(
                    phase = TaskAgentPhase.EXECUTING_STEP,
                    stepCount = currentStep,
                    timerRemainingSeconds = null,
                    timerTotalSeconds = null,
                    timerLabel = null,
                    rateLimitCooldownSeconds = null,
                    liveActivityText = "Шаг $currentStep: читаю экран и DOM сайта…"
                )
                onStateChange(state)

                delay(350L)
                var snapshot = browserController.extractDomSnapshot()
                if (snapshot.isBlockedOrError &&
                    browserController.routeState.value.mode == TaskRouteMode.VPN &&
                    snapshot.url.startsWith("http") &&
                    snapshot.url !in autoDirectFallbackUrls
                ) {
                    autoDirectFallbackUrls += snapshot.url
                    onStatusNotice("Сбой через VPN — автоматически пробую без VPN…")
                    state = state.copy(liveActivityText = "Пробую без VPN для ${shortHost(snapshot.url)}…")
                    onStateChange(state)
                    browserController.switchRouteTo(TaskRouteMode.DIRECT, snapshot.url)
                    browserController.waitForPageSettle(6500L)
                    snapshot = browserController.extractDomSnapshot()
                    onStatusNotice(null)
                }

                val domDiff = TaskBrowserController.computeDomDiff(previousSnapshot, snapshot)
                previousSnapshot = snapshot

                val previewScreenshot = browserController.captureScreenshotBase64()
                val somScreenshotForExecutor = if (!safetyTextOnlyMode && state.lastClickFailed) {
                    browserController.captureSomAnnotatedScreenshotBase64(snapshot.elements)
                } else {
                    null
                }
                state = state.copy(
                    currentUrl = snapshot.url.ifBlank { state.currentUrl },
                    pageTitle = snapshot.title.ifBlank { state.pageTitle },
                    latestScreenshotBase64 = previewScreenshot ?: state.latestScreenshotBase64,
                    lastDomHash = snapshot.stateHash,
                    scratchpad = state.scratchpad.recordVisitedUrl(snapshot.url),
                    liveActivityText = "Шаг $currentStep: ${state.executorModelId} анализирует экран…"
                )
                onStateChange(state)

                var resolvedAction: BrowserActionResponse
                val forcedEsc = pendingForcedEscalationReason
                pendingForcedEscalationReason = null

                if (forcedEsc != null) {
                    resolvedAction = if (state.escalationCount < MAX_ESCALATIONS_PER_TASK) {
                        BrowserActionResponse(
                            thought = "Стагнация на странице — передаю главному оркестратору",
                            action = "escalate_to_main",
                            reason = forcedEsc
                        )
                    } else {
                        BrowserActionResponse(
                            thought = "Повторяющиеся шаги не меняют страницу — завершаю сбор данных",
                            action = "done",
                            result = forcedEsc
                        )
                    }
                } else {
                    val execPrompt = TaskAgentProtocol.buildExecutorStepPrompt(
                        userGoal = state.goal,
                        subgoal = state.currentSubgoal.ifBlank { state.goal },
                        snapshot = snapshot,
                        recentLogs = state.stepLogs,
                        stepNumber = currentStep,
                        orchestratorHint = orchestratorHint,
                        domDiff = domDiff,
                        scratchpad = state.scratchpad
                    )
                    orchestratorHint = null

                    var action: BrowserActionResponse? = null
                    var omitImageThisStep = safetyTextOnlyMode || somScreenshotForExecutor == null
                    for (attempt in 0..1) {
                        val promptForAttempt = when {
                            attempt == 0 -> execPrompt
                            omitImageThisStep -> "$execPrompt\n\nПРИМЕЧАНИЕ: ориентируйся строго по URL, DOM Diff, элементам DOM и памяти задачи."
                            else -> "$execPrompt\n\nПРЕДЫДУЩИЙ ОТВЕТ БЫЛ ОБРЕЗАН. Верни строго ОДИН полный JSON-объект!"
                        }
                        val execRes = callApiWithRateLimitRetry(
                            apiKey = apiKey,
                            modelId = resolveApiExecutorModelId(state),
                            promptText = promptForAttempt,
                            systemInstruction = TaskAgentProtocol.EXECUTOR_SYSTEM_INSTRUCTION,
                            thinkingLevel = state.executorThinking,
                            screenshotJpegBase64 = if (omitImageThisStep) null else somScreenshotForExecutor,
                            includeThoughts = true,
                            expectJson = true,
                            responseSchemaJson = TaskAgentProtocol.EXECUTOR_ACTION_SCHEMA_JSON,
                            stateProvider = { state },
                            onStateChange = { state = it; onStateChange(it) },
                            onStatusNotice = onStatusNotice
                        )
                        when (execRes) {
                            is StructuredStepResult.Failure -> {
                                if (TaskAgentProtocol.isImageSafetyPolicyError(execRes.message) && !omitImageThisStep) {
                                    omitImageThisStep = true
                                    safetyTextOnlyMode = true
                                    onStatusNotice("Скриншот отклонён политикой безопасности — продолжаю по DOM")
                                    delay(350L)
                                    continue
                                }
                                if (attempt == 1) {
                                    val failed = state.copy(
                                        phase = TaskAgentPhase.ERROR,
                                        liveActivityText = "",
                                        planStages = pausePlanStages(state.planStages, execRes.message)
                                    )
                                    onError(execRes.message, failed)
                                    return
                                }
                                delay(800L)
                            }
                            is StructuredStepResult.Success -> {
                                onStatusNotice(null)
                                val parsed = TaskAgentProtocol.parseBrowserAction(execRes.text, execRes.thoughtText)
                                if (parsed.action == "malformed_retry" && attempt == 0) {
                                    continue
                                }
                                val thoughtSnippet = parsed.thought.ifBlank { execRes.thoughtText }
                                if (thoughtSnippet.isNotBlank()) {
                                    onThoughtDelta("Шаг $currentStep: $thoughtSnippet\n")
                                }
                                action = parsed
                                break
                            }
                        }
                    }
                    resolvedAction = action ?: BrowserActionResponse(
                        thought = "Подожду стабилизации страницы",
                        action = "wait_for",
                        domIdleMs = 600
                    )
                    if (resolvedAction.extractedFacts.isNotEmpty()) {
                        state = state.copy(
                            scratchpad = state.scratchpad.recordFacts(resolvedAction.extractedFacts)
                        )
                    }
                    if (state.lastClickFailed) {
                        state = state.copy(lastClickFailed = false)
                    }
                }

                // Prevent repeating an already-failed click/type target
                if (resolvedAction.action in setOf("click", "type")) {
                    val sig = TaskScratchpad.buildTargetSignature(
                        snapshot.url,
                        resolvedAction.elementId,
                        resolvedAction.x,
                        resolvedAction.y
                    )
                    if (sig != null && sig in state.scratchpad.failedTargets) {
                        val canScrollFurther = snapshot.scrollY < (snapshot.scrollHeight - snapshot.viewportHeight - 60)
                        val rescue = if (canScrollFurther && state.consecutiveUnchangedSteps == 0) {
                            BrowserActionResponse(
                                thought = "Цель $sig уже помечена как неудачная — прокручиваю страницу",
                                action = "scroll",
                                direction = "down"
                            )
                        } else if (state.escalationCount < MAX_ESCALATIONS_PER_TASK) {
                            BrowserActionResponse(
                                thought = "Цель $sig не сработала ранее — эскалирую главному оркестратору",
                                action = "escalate_to_main",
                                reason = "Исполнитель снова выбрал неудачную цель ($sig) на ${snapshot.url}."
                            )
                        } else {
                            BrowserActionResponse(
                                thought = "Цель $sig не даёт прогресса — завершаю отчёт",
                                action = "done",
                                result = "Повторная неудачная цель ($sig) на ${snapshot.url}."
                            )
                        }
                        state = state.copy(
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "Защита",
                                summary = "Пропущена неудачная цель $sig",
                                url = snapshot.url,
                                isPauseOrError = true
                            )
                        )
                        onStateChange(state)
                        resolvedAction = rescue
                    }
                }

                val sensitivePending = TaskAgentProtocol.detectSensitivePurchaseAction(resolvedAction, snapshot)
                if (sensitivePending != null) {
                    val coordsBadge = formatActionCoordinatesBadge(sensitivePending.pendingAction, snapshot)
                    val awaiting = state.copy(
                        phase = TaskAgentPhase.AWAITING_CONFIRMATION,
                        isBrowserVisible = false,
                        isCardMinimized = false,
                        pauseReason = sensitivePending.description,
                        lastActionSummary = sensitivePending.title,
                        liveActivityText = "Ожидаю подтверждения важного действия",
                        pendingConfirmation = sensitivePending,
                        planStages = pausePlanStages(state.planStages, sensitivePending.title),
                        stepLogs = state.stepLogs + TaskStepLog(
                            stepNumber = currentStep,
                            actor = "Подтверждение",
                            summary = "${sensitivePending.title}: ${sensitivePending.description}",
                            url = snapshot.url,
                            isPauseOrError = true,
                            coordinatesText = coordsBadge
                        )
                    )
                    onStateChange(awaiting)
                    emitCheckpoint(awaiting, onCheckpoint)
                    return
                }

                when (resolvedAction.action) {
                    "malformed_retry" -> {
                        state = state.copy(liveActivityText = "Шаг $currentStep: повтор чтения страницы…")
                        onStateChange(state)
                        val fallbackWait = BrowserActionResponse(
                            thought = "Жду полной загрузки страницы перед следующим шагом",
                            action = "wait",
                            seconds = 1
                        )
                        val outcome = browserController.executeAction(fallbackWait, snapshot)
                        state = state.copy(
                            lastActionSummary = outcome,
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "Браузер",
                                summary = outcome,
                                url = snapshot.url
                            )
                        )
                        onStateChange(state)
                    }

                    "timer" -> {
                        val (afterTimerState, _) = executeLiveTimer(
                            seconds = resolvedAction.seconds,
                            reason = resolvedAction.reason ?: resolvedAction.thought,
                            initialState = state,
                            currentStep = currentStep,
                            slotTag = null,
                            browserController = browserController,
                            onStateChange = onStateChange,
                            onStatusNotice = onStatusNotice
                        )
                        state = afterTimerState
                    }

                    "need_human" -> {
                        val reason = resolvedAction.reason
                            ?: "Сайт требует ручного входа, капчи или подтверждения cookies."
                        val paused = state.copy(
                            phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                            isBrowserVisible = true,
                            pauseReason = reason,
                            liveActivityText = "Требуется ваше действие в браузере",
                            planStages = pausePlanStages(state.planStages, reason),
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "Пауза",
                                summary = "Пауза: $reason",
                                url = snapshot.url,
                                isPauseOrError = true
                            )
                        )
                        onStateChange(paused)
                        emitCheckpoint(paused, onCheckpoint)
                        return
                    }

                    "escalate_to_main" -> {
                        val escReason = resolvedAction.reason
                            ?: resolvedAction.thought.ifBlank { "Исполнитель не нашёл нужный путь на странице." }
                        val somEscShot = if (safetyTextOnlyMode) null else {
                            browserController.captureSomAnnotatedScreenshotBase64(snapshot.elements)
                        }
                        state = state.copy(
                            phase = TaskAgentPhase.REVIEWING,
                            escalationCount = state.escalationCount + 1,
                            consecutiveUnchangedSteps = 0,
                            liveActivityText = "Эскалация главному оркестратору на 1 шаг…",
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "Эскалация",
                                summary = escReason.take(120),
                                url = snapshot.url
                            )
                        )
                        onStateChange(state)

                        val escDecision = runCommanderEscalationApi(
                            apiKey = apiKey,
                            state = state,
                            escalationReason = escReason,
                            snapshot = snapshot,
                            domDiff = domDiff,
                            screenshotBase64 = somEscShot,
                            stepNumber = currentStep,
                            onThoughtDelta = onThoughtDelta,
                            onStatusNotice = onStatusNotice
                        )

                        when (escDecision) {
                            is ReviewDecision.Error -> {
                                val failed = state.copy(
                                    phase = TaskAgentPhase.ERROR,
                                    liveActivityText = "",
                                    planStages = pausePlanStages(state.planStages, escDecision.message)
                                )
                                onError(escDecision.message, failed)
                                return
                            }
                            is ReviewDecision.NeedHuman -> {
                                val paused = state.copy(
                                    phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                                    isBrowserVisible = true,
                                    pauseReason = escDecision.reason,
                                    liveActivityText = "Требуется вмешательство пользователя",
                                    scratchpad = state.scratchpad.recordFacts(escDecision.extractedFacts),
                                    planStages = pausePlanStages(state.planStages, escDecision.reason),
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "Пауза",
                                        summary = "Нужен вход: ${escDecision.reason}",
                                        url = snapshot.url,
                                        isPauseOrError = true
                                    )
                                )
                                onStateChange(paused)
                                emitCheckpoint(paused, onCheckpoint)
                                return
                            }
                            is ReviewDecision.Continue -> {
                                orchestratorHint = escDecision.nextSubgoal
                                val nextStages = advancePlanStages(state.planStages, escReason, escDecision.nextSubgoal)
                                state = state.copy(
                                    planSummary = nextStages.lastOrNull()?.title ?: state.planSummary,
                                    selfPlanLines = escDecision.selfPlan.ifEmpty { state.selfPlanLines },
                                    planStages = nextStages,
                                    currentSubgoal = escDecision.nextSubgoal,
                                    scratchpad = state.scratchpad.recordFacts(escDecision.extractedFacts),
                                    liveActivityText = "Получена подсказка — продолжаю работу",
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "Оркестратор",
                                        summary = "Новый курс: ${escDecision.nextSubgoal}",
                                        url = snapshot.url
                                    )
                                )
                                onStateChange(state)
                                emitCheckpoint(state, onCheckpoint)
                                continue
                            }
                            is ReviewDecision.Complete -> {
                                val finished = state.copy(
                                    phase = TaskAgentPhase.COMPLETED,
                                    liveActivityText = "Готово",
                                    scratchpad = state.scratchpad.recordFacts(escDecision.extractedFacts),
                                    planStages = completePlanStages(state.planStages),
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "Готово",
                                        summary = "Итоговый отчёт готов",
                                        url = snapshot.url
                                    )
                                )
                                onStateChange(finished)
                                onCompleted(escDecision.finalAnswer, finished)
                                return
                            }
                        }
                    }

                    "done" -> {
                        val report = resolvedAction.result ?: resolvedAction.thought
                        val somReviewShot = if (safetyTextOnlyMode) null else {
                            browserController.captureSomAnnotatedScreenshotBase64(snapshot.elements)
                        }
                        state = state.copy(
                            phase = TaskAgentPhase.REVIEWING,
                            liveActivityText = "Проверяю собранный результат…",
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "Браузер",
                                summary = "Собрал данные: ${report.take(120)}",
                                url = snapshot.url
                            )
                        )
                        onStateChange(state)

                        val reviewOutcome = runCommanderReview(
                            apiKey = apiKey,
                            state = state,
                            executorSummary = report,
                            snapshot = snapshot,
                            screenshotBase64 = somReviewShot,
                            stepNumber = currentStep,
                            onThoughtDelta = onThoughtDelta,
                            onStatusNotice = onStatusNotice
                        )

                        when (reviewOutcome) {
                            is ReviewDecision.Error -> {
                                val failed = state.copy(
                                    phase = TaskAgentPhase.ERROR,
                                    liveActivityText = "",
                                    planStages = pausePlanStages(state.planStages, reviewOutcome.message)
                                )
                                onError(reviewOutcome.message, failed)
                                return
                            }
                            is ReviewDecision.NeedHuman -> {
                                val paused = state.copy(
                                    phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                                    isBrowserVisible = true,
                                    pauseReason = reviewOutcome.reason,
                                    liveActivityText = "Нужно участие пользователя",
                                    scratchpad = state.scratchpad.recordFacts(reviewOutcome.extractedFacts),
                                    planStages = pausePlanStages(state.planStages, reviewOutcome.reason),
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "Пауза",
                                        summary = "Нужен вход: ${reviewOutcome.reason}",
                                        url = snapshot.url,
                                        isPauseOrError = true
                                    )
                                )
                                onStateChange(paused)
                                emitCheckpoint(paused, onCheckpoint)
                                return
                            }
                            is ReviewDecision.Continue -> {
                                val nextSubgoal = reviewOutcome.nextSubgoal
                                val nextStages = advancePlanStages(state.planStages, report, nextSubgoal)
                                state = state.copy(
                                    planSummary = nextStages.lastOrNull()?.title ?: state.planSummary,
                                    selfPlanLines = reviewOutcome.selfPlan.ifEmpty { state.selfPlanLines },
                                    planStages = nextStages,
                                    currentSubgoal = nextSubgoal,
                                    scratchpad = state.scratchpad.recordFacts(reviewOutcome.extractedFacts),
                                    liveActivityText = "Переход к следующему этапу…",
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "Этап ${nextStages.size}",
                                        summary = "Следующий этап: $nextSubgoal",
                                        url = snapshot.url
                                    )
                                )
                                onStateChange(state)
                                emitCheckpoint(state, onCheckpoint)
                                continue
                            }
                            is ReviewDecision.Complete -> {
                                val finished = state.copy(
                                    phase = TaskAgentPhase.COMPLETED,
                                    liveActivityText = "Задача выполнена",
                                    scratchpad = state.scratchpad.recordFacts(reviewOutcome.extractedFacts),
                                    planStages = completePlanStages(state.planStages),
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "Готово",
                                        summary = "Итоговый отчёт готов",
                                        url = snapshot.url
                                    )
                                )
                                onStateChange(finished)
                                onCompleted(reviewOutcome.finalAnswer, finished)
                                return
                            }
                        }
                    }

                    else -> {
                        val batchList = (resolvedAction.batchActions.ifEmpty { listOf(resolvedAction) }).take(3)
                        var batchSnapshot = snapshot
                        var batchScreenshot = previewScreenshot
                        val batchSummaryParts = mutableListOf<String>()
                        var batchStoppedForVerify = false
                        var anyStateChanged = false
                        var hadMutatingAction = false
                        var clickFailedThisStep = false

                        for ((idx, subAction) in batchList.withIndex()) {
                            if (subAction.action in setOf("done", "need_human", "escalate_to_main", "confirm_action", "timer")) {
                                if (subAction.action == "done" || subAction.action == "escalate_to_main") {
                                    batchSummaryParts += (subAction.result ?: subAction.reason ?: subAction.thought)
                                    batchStoppedForVerify = true
                                }
                                break
                            }
                            if (idx > 0) {
                                val subSensitive = TaskAgentProtocol.detectSensitivePurchaseAction(subAction, batchSnapshot)
                                if (subSensitive != null) {
                                    val subCoords = formatActionCoordinatesBadge(subSensitive.pendingAction, batchSnapshot)
                                    val awaiting = state.copy(
                                        phase = TaskAgentPhase.AWAITING_CONFIRMATION,
                                        isBrowserVisible = false,
                                        isCardMinimized = false,
                                        pauseReason = subSensitive.description,
                                        lastActionSummary = subSensitive.title,
                                        liveActivityText = "Ожидаю подтверждения важного действия",
                                        pendingConfirmation = subSensitive,
                                        planStages = pausePlanStages(state.planStages, subSensitive.title),
                                        stepLogs = state.stepLogs + TaskStepLog(
                                            stepNumber = currentStep,
                                            actor = "Подтверждение",
                                            summary = "${subSensitive.title}: ${subSensitive.description}",
                                            url = batchSnapshot.url,
                                            isPauseOrError = true,
                                            coordinatesText = subCoords
                                        )
                                    )
                                    onStateChange(awaiting)
                                    emitCheckpoint(awaiting, onCheckpoint)
                                    return
                                }
                            }
                            val preSubSnap = batchSnapshot
                            val subTarget = TaskScratchpad.buildTargetSignature(
                                preSubSnap.url,
                                subAction.elementId,
                                subAction.x,
                                subAction.y
                            )
                            state = state.copy(liveActivityText = describeBrowserAction(subAction, preSubSnap))
                            onStateChange(state)
                            val execResult = browserController.executeActionWithOutcome(subAction, preSubSnap)
                            batchSummaryParts += execResult.message
                            delay(if (subAction.action == "navigate") 420L else 240L)
                            batchSnapshot = browserController.extractDomSnapshot()
                            previousSnapshot = batchSnapshot
                            batchScreenshot = browserController.captureScreenshotBase64()
                            val subChanged = batchSnapshot.stateHash != preSubSnap.stateHash ||
                                batchSnapshot.url != preSubSnap.url ||
                                abs(batchSnapshot.scrollY - preSubSnap.scrollY) > 15
                            if (subChanged) anyStateChanged = true
                            if (subAction.action in setOf("click", "type", "press_key", "scroll", "scroll_top", "scroll_bottom", "navigate")) {
                                hadMutatingAction = true
                            }
                            var nextScratchpad = state.scratchpad
                                .recordVisitedUrl(batchSnapshot.url)
                                .recordFacts(subAction.extractedFacts)
                                .recordAction(
                                    TaskActionRecord(
                                        stepNumber = currentStep,
                                        action = subAction.action,
                                        target = subTarget.orEmpty(),
                                        outcome = execResult.message,
                                        stateChanged = subChanged
                                    )
                                )
                            if (!execResult.succeeded && subTarget != null) {
                                nextScratchpad = nextScratchpad.recordFailedTarget(subTarget)
                            }
                            if (!execResult.succeeded && subAction.action == "click") {
                                clickFailedThisStep = true
                            }
                            state = state.copy(
                                currentUrl = batchSnapshot.url.ifBlank { state.currentUrl },
                                pageTitle = batchSnapshot.title.ifBlank { state.pageTitle },
                                latestScreenshotBase64 = batchScreenshot ?: state.latestScreenshotBase64,
                                lastActionSummary = execResult.message,
                                lastDomHash = batchSnapshot.stateHash,
                                scratchpad = nextScratchpad,
                                stepLogs = state.stepLogs + TaskStepLog(
                                    stepNumber = currentStep,
                                    actor = "Браузер",
                                    summary = execResult.message,
                                    url = batchSnapshot.url
                                )
                            )
                            onStateChange(state)
                            if (!execResult.succeeded || execResult.navigated || (batchSnapshot.url != preSubSnap.url && batchSnapshot.url.isNotBlank())) {
                                break
                            }
                        }

                        if (hadMutatingAction && !anyStateChanged) {
                            val primaryTarget = TaskScratchpad.buildTargetSignature(
                                snapshot.url,
                                resolvedAction.elementId,
                                resolvedAction.x,
                                resolvedAction.y
                            )
                            val updatedScratchpad = if (primaryTarget != null) {
                                state.scratchpad.recordFailedTarget(primaryTarget)
                            } else {
                                state.scratchpad
                            }
                            val nextUnchanged = state.consecutiveUnchangedSteps + 1
                            if (resolvedAction.action == "click") clickFailedThisStep = true
                            state = state.copy(
                                consecutiveUnchangedSteps = nextUnchanged,
                                lastClickFailed = clickFailedThisStep,
                                scratchpad = updatedScratchpad
                            )
                            if (nextUnchanged >= 2) {
                                pendingForcedEscalationReason =
                                    "2 шага подряд (${resolvedAction.action}) не изменили DOM или URL на ${batchSnapshot.url}."
                            }
                        } else {
                            state = state.copy(
                                consecutiveUnchangedSteps = if (anyStateChanged) 0 else state.consecutiveUnchangedSteps,
                                lastClickFailed = clickFailedThisStep
                            )
                        }
                        onStateChange(state)
                        emitCheckpoint(state, onCheckpoint)

                        if (resolvedAction.askVerify || batchStoppedForVerify) {
                            val verifyReport = resolvedAction.result?.takeIf { it.isNotBlank() }
                                ?: batchSummaryParts.joinToString(" -> ").ifBlank { resolvedAction.thought }
                            val somVerifyShot = if (safetyTextOnlyMode) null else {
                                browserController.captureSomAnnotatedScreenshotBase64(batchSnapshot.elements)
                            }
                            state = state.copy(
                                phase = TaskAgentPhase.REVIEWING,
                                liveActivityText = "Проверяю результат в 4 Hydrogen High…",
                                stepLogs = state.stepLogs + TaskStepLog(
                                    stepNumber = currentStep,
                                    actor = "Проверка",
                                    summary = "Запрос проверки оркестратором: ${verifyReport.take(120)}",
                                    url = batchSnapshot.url
                                )
                            )
                            onStateChange(state)
                            when (val reviewOutcome = runCommanderReview(
                                apiKey = apiKey,
                                state = state,
                                executorSummary = verifyReport,
                                snapshot = batchSnapshot,
                                screenshotBase64 = somVerifyShot,
                                stepNumber = currentStep,
                                onThoughtDelta = onThoughtDelta,
                                onStatusNotice = onStatusNotice
                            )) {
                                is ReviewDecision.Error -> {
                                    val failed = state.copy(
                                        phase = TaskAgentPhase.ERROR,
                                        liveActivityText = "",
                                        planStages = pausePlanStages(state.planStages, reviewOutcome.message)
                                    )
                                    onError(reviewOutcome.message, failed)
                                    return
                                }
                                is ReviewDecision.NeedHuman -> {
                                    val paused = state.copy(
                                        phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                                        isBrowserVisible = true,
                                        pauseReason = reviewOutcome.reason,
                                        liveActivityText = "Нужно участие пользователя",
                                        scratchpad = state.scratchpad.recordFacts(reviewOutcome.extractedFacts),
                                        planStages = pausePlanStages(state.planStages, reviewOutcome.reason),
                                        stepLogs = state.stepLogs + TaskStepLog(
                                            stepNumber = currentStep,
                                            actor = "Пауза",
                                            summary = "Нужен вход: ${reviewOutcome.reason}",
                                            url = batchSnapshot.url,
                                            isPauseOrError = true
                                        )
                                    )
                                    onStateChange(paused)
                                    emitCheckpoint(paused, onCheckpoint)
                                    return
                                }
                                is ReviewDecision.Continue -> {
                                    val nextStages = advancePlanStages(state.planStages, verifyReport, reviewOutcome.nextSubgoal)
                                    state = state.copy(
                                        planSummary = nextStages.lastOrNull()?.title ?: state.planSummary,
                                        selfPlanLines = reviewOutcome.selfPlan.ifEmpty { state.selfPlanLines },
                                        planStages = nextStages,
                                        currentSubgoal = reviewOutcome.nextSubgoal,
                                        scratchpad = state.scratchpad.recordFacts(reviewOutcome.extractedFacts),
                                        liveActivityText = "Проверка пройдена — перехожу к следующему этапу…"
                                    )
                                    onStateChange(state)
                                    emitCheckpoint(state, onCheckpoint)
                                    continue
                                }
                                is ReviewDecision.Complete -> {
                                    val finished = state.copy(
                                        phase = TaskAgentPhase.COMPLETED,
                                        liveActivityText = "Задача выполнена",
                                        scratchpad = state.scratchpad.recordFacts(reviewOutcome.extractedFacts),
                                        planStages = completePlanStages(state.planStages),
                                        stepLogs = state.stepLogs + TaskStepLog(
                                            stepNumber = currentStep,
                                            actor = "Готово",
                                            summary = "Итоговый отчёт готов",
                                            url = batchSnapshot.url
                                        )
                                    )
                                    onStateChange(finished)
                                    onCompleted(reviewOutcome.finalAnswer, finished)
                                    return
                                }
                            }
                        }
                    }
                }
            }

            if (currentCoroutineContext().isActive) {
                val budgetPauseMsg =
                    "Выполнено $currentStep шагов. Нажмите «Продолжить», чтобы выделить ещё $SOFT_STEP_INCREMENT шагов, или остановите задачу."
                val paused = state.copy(
                    phase = TaskAgentPhase.PAUSED_BY_USER,
                    pauseReason = budgetPauseMsg,
                    liveActivityText = "Пауза после $currentStep шагов",
                    planStages = pausePlanStages(state.planStages, budgetPauseMsg),
                    stepLogs = state.stepLogs + TaskStepLog(
                        stepNumber = currentStep,
                        actor = "Пауза",
                        summary = budgetPauseMsg,
                        url = state.currentUrl,
                        isPauseOrError = true
                    )
                )
                onStateChange(paused)
                emitCheckpoint(paused, onCheckpoint)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val failed = state.copy(
                phase = TaskAgentPhase.ERROR,
                liveActivityText = "",
                rateLimitCooldownSeconds = null,
                timerRemainingSeconds = null,
                timerTotalSeconds = null,
                timerLabel = null
            )
            onError(
                t.localizedMessage?.takeIf { it.isNotBlank() } ?: "Ошибка выполнения задачи в браузере",
                failed
            )
        }
    }

    private sealed class ReviewDecision {
        data class Complete(
            val finalAnswer: String,
            val extractedFacts: Map<String, String> = emptyMap()
        ) : ReviewDecision()
        data class Continue(
            val nextSubgoal: String,
            val selfPlan: List<String> = emptyList(),
            val extractedFacts: Map<String, String> = emptyMap()
        ) : ReviewDecision()
        data class NeedHuman(
            val reason: String,
            val extractedFacts: Map<String, String> = emptyMap()
        ) : ReviewDecision()
        data class Error(val message: String) : ReviewDecision()
    }

    private suspend fun callApiWithRateLimitRetry(
        apiKey: String,
        modelId: String,
        promptText: String,
        systemInstruction: String,
        thinkingLevel: ThinkingLevel,
        screenshotJpegBase64: String?,
        includeThoughts: Boolean,
        expectJson: Boolean,
        responseSchemaJson: String?,
        stateProvider: () -> TaskAgentState,
        onStateChange: (TaskAgentState) -> Unit,
        onStatusNotice: (String?) -> Unit
    ): StructuredStepResult {
        var rateAttempt = 0
        while (true) {
            val res = GeminiApiClient.generateStructuredStep(
                apiKey = apiKey,
                modelId = modelId,
                promptText = promptText,
                systemInstruction = systemInstruction,
                thinkingLevel = thinkingLevel,
                screenshotJpegBase64 = screenshotJpegBase64,
                includeThoughts = includeThoughts,
                expectJson = expectJson,
                responseSchemaJson = responseSchemaJson,
                onRetryNotice = onStatusNotice
            )
            if (res is StructuredStepResult.Failure &&
                TaskAgentProtocol.isRateLimitError(res.message) &&
                rateAttempt < MAX_RATE_LIMIT_RETRIES
            ) {
                rateAttempt++
                val waitSec = TaskAgentProtocol.parseRateLimitWaitSeconds(res.message)
                val cooled = runRateLimitCountdown(
                    seconds = waitSec,
                    reason = "Лимит API — повтор через",
                    initialState = stateProvider(),
                    onStateChange = onStateChange,
                    onStatusNotice = onStatusNotice
                )
                onStateChange(cooled)
                continue
            }
            return res
        }
    }

    private suspend fun runCommanderEscalationApi(
        apiKey: String,
        state: TaskAgentState,
        escalationReason: String,
        snapshot: DomSnapshot,
        domDiff: DomDiff?,
        screenshotBase64: String?,
        stepNumber: Int,
        onThoughtDelta: (String) -> Unit,
        onStatusNotice: (String?) -> Unit
    ): ReviewDecision {
        var mutableState = state
        val prompt = TaskAgentProtocol.buildCommanderEscalationPrompt(
            userGoal = state.goal,
            currentSubgoal = state.currentSubgoal,
            escalationReason = escalationReason,
            snapshot = snapshot,
            recentLogs = state.stepLogs,
            stepNumber = stepNumber,
            scratchpad = state.scratchpad,
            domDiff = domDiff
        )
        var res = callApiWithRateLimitRetry(
            apiKey = apiKey,
            modelId = state.commanderModelId,
            promptText = prompt,
            systemInstruction = TaskAgentProtocol.COMMANDER_SYSTEM_INSTRUCTION,
            thinkingLevel = state.commanderThinking,
            screenshotJpegBase64 = screenshotBase64,
            includeThoughts = true,
            expectJson = true,
            responseSchemaJson = TaskAgentProtocol.COMMANDER_REVIEW_SCHEMA_JSON,
            stateProvider = { mutableState },
            onStateChange = { mutableState = it },
            onStatusNotice = onStatusNotice
        )
        if (res is StructuredStepResult.Failure &&
            screenshotBase64 != null &&
            TaskAgentProtocol.isImageSafetyPolicyError(res.message)
        ) {
            res = callApiWithRateLimitRetry(
                apiKey = apiKey,
                modelId = state.commanderModelId,
                promptText = prompt,
                systemInstruction = TaskAgentProtocol.COMMANDER_SYSTEM_INSTRUCTION,
                thinkingLevel = state.commanderThinking,
                screenshotJpegBase64 = null,
                includeThoughts = true,
                expectJson = true,
                responseSchemaJson = TaskAgentProtocol.COMMANDER_REVIEW_SCHEMA_JSON,
                stateProvider = { mutableState },
                onStateChange = { mutableState = it },
                onStatusNotice = onStatusNotice
            )
        }
        return when (res) {
            is StructuredStepResult.Failure -> ReviewDecision.Error(res.message)
            is StructuredStepResult.Success -> {
                onStatusNotice(null)
                if (res.thoughtText.isNotBlank()) onThoughtDelta("\n${res.thoughtText}\n")
                val review = TaskAgentProtocol.parseCommanderReview(res.text, res.thoughtText)
                when {
                    review.status == "need_human" -> ReviewDecision.NeedHuman(
                        reason = review.reason ?: "Требуется ручной вход или подтверждение на сайте.",
                        extractedFacts = review.extractedFacts
                    )
                    review.status == "continue" -> ReviewDecision.Continue(
                        nextSubgoal = review.nextSubgoal?.takeIf { it.isNotBlank() }
                            ?: "Попробовать другой путь на странице ${snapshot.url}",
                        selfPlan = review.selfPlan,
                        extractedFacts = review.extractedFacts
                    )
                    else -> ReviewDecision.Complete(
                        finalAnswer = review.finalAnswer?.takeIf { it.isNotBlank() && !TaskAgentProtocol.looksLikeRawJson(it) }
                            ?: buildFallbackSummary(state, snapshot, escalationReason),
                        extractedFacts = review.extractedFacts
                    )
                }
            }
        }
    }

    private suspend fun runCommanderReview(
        apiKey: String,
        state: TaskAgentState,
        executorSummary: String,
        snapshot: DomSnapshot,
        screenshotBase64: String?,
        stepNumber: Int,
        onThoughtDelta: (String) -> Unit,
        onStatusNotice: (String?) -> Unit
    ): ReviewDecision {
        var mutableState = state
        val reviewPrompt = TaskAgentProtocol.buildCommanderReviewPrompt(
            userGoal = state.goal,
            currentSubgoal = state.currentSubgoal,
            executorSummary = executorSummary,
            snapshot = snapshot,
            recentLogs = state.stepLogs,
            stepNumber = stepNumber,
            scratchpad = state.scratchpad
        )
        var res = callApiWithRateLimitRetry(
            apiKey = apiKey,
            modelId = state.commanderModelId,
            promptText = reviewPrompt,
            systemInstruction = TaskAgentProtocol.COMMANDER_SYSTEM_INSTRUCTION,
            thinkingLevel = state.commanderThinking,
            screenshotJpegBase64 = screenshotBase64,
            includeThoughts = true,
            expectJson = true,
            responseSchemaJson = TaskAgentProtocol.COMMANDER_REVIEW_SCHEMA_JSON,
            stateProvider = { mutableState },
            onStateChange = { mutableState = it },
            onStatusNotice = onStatusNotice
        )
        if (res is StructuredStepResult.Failure &&
            screenshotBase64 != null &&
            TaskAgentProtocol.isImageSafetyPolicyError(res.message)
        ) {
            onStatusNotice("Скриншот отклонён политикой безопасности — проверяю отчёт без картинки…")
            res = callApiWithRateLimitRetry(
                apiKey = apiKey,
                modelId = state.commanderModelId,
                promptText = reviewPrompt,
                systemInstruction = TaskAgentProtocol.COMMANDER_SYSTEM_INSTRUCTION,
                thinkingLevel = state.commanderThinking,
                screenshotJpegBase64 = null,
                includeThoughts = true,
                expectJson = true,
                responseSchemaJson = TaskAgentProtocol.COMMANDER_REVIEW_SCHEMA_JSON,
                stateProvider = { mutableState },
                onStateChange = { mutableState = it },
                onStatusNotice = onStatusNotice
            )
        }
        return when (res) {
            is StructuredStepResult.Failure -> ReviewDecision.Error(res.message)
            is StructuredStepResult.Success -> {
                onStatusNotice(null)
                if (res.thoughtText.isNotBlank()) {
                    onThoughtDelta("\n${res.thoughtText}\n")
                }
                val review = TaskAgentProtocol.parseCommanderReview(res.text, res.thoughtText)
                when {
                    review.status == "need_human" -> ReviewDecision.NeedHuman(
                        reason = review.reason ?: "Требуется ручной вход или подтверждение на сайте.",
                        extractedFacts = review.extractedFacts
                    )
                    review.status == "continue" -> ReviewDecision.Continue(
                        nextSubgoal = review.nextSubgoal?.takeIf { it.isNotBlank() }
                            ?: "Продолжить выполнение задачи на открытом сайте",
                        selfPlan = review.selfPlan,
                        extractedFacts = review.extractedFacts
                    )
                    else -> {
                        val cleanAnswer = review.finalAnswer
                            ?.takeIf { it.isNotBlank() && !TaskAgentProtocol.looksLikeRawJson(it) }
                            ?: synthesizePlainTextFinalAnswerApi(
                                apiKey = apiKey,
                                state = state,
                                snapshot = snapshot,
                                executorSummary = executorSummary,
                                screenshotBase64 = screenshotBase64,
                                onStatusNotice = onStatusNotice
                            )
                            ?: buildFallbackSummary(state, snapshot, executorSummary)
                        ReviewDecision.Complete(
                            finalAnswer = cleanAnswer,
                            extractedFacts = review.extractedFacts
                        )
                    }
                }
            }
        }
    }

    private suspend fun synthesizeDirectNoBrowserAnswerApi(
        apiKey: String,
        state: TaskAgentState,
        onStatusNotice: (String?) -> Unit
    ): String? {
        val res = GeminiApiClient.generateStructuredStep(
            apiKey = apiKey,
            modelId = state.commanderModelId,
            promptText = state.goal,
            systemInstruction = "Ответь пользователю сразу, чётко и по делу на русском языке (без JSON и без отсылок в поиск).",
            thinkingLevel = state.commanderThinking,
            screenshotJpegBase64 = null,
            includeThoughts = false,
            expectJson = false,
            onRetryNotice = onStatusNotice
        )
        return (res as? StructuredStepResult.Success)
            ?.text
            ?.trim()
            ?.takeIf { it.isNotBlank() && !TaskAgentProtocol.looksLikeRawJson(it) }
    }

    private suspend fun synthesizePlainTextFinalAnswerApi(
        apiKey: String,
        state: TaskAgentState,
        snapshot: DomSnapshot,
        executorSummary: String,
        screenshotBase64: String?,
        onStatusNotice: (String?) -> Unit
    ): String? {
        val prompt = """
Задача пользователя: ${state.goal}
Текущая страница: ${snapshot.url} (${snapshot.title})
Собранные данные: $executorSummary
Видимый текст:
${snapshot.visibleText.take(2400)}

Напиши чёткий, полезный итоговый ответ пользователю на русском языке в обычном тексте / Markdown (БЕЗ JSON и технических ключей).
        """.trimIndent()
        var res = GeminiApiClient.generateStructuredStep(
            apiKey = apiKey,
            modelId = state.commanderModelId,
            promptText = prompt,
            systemInstruction = "Отвечай пользователю понятно и по делу на русском языке, без JSON.",
            thinkingLevel = state.commanderThinking,
            screenshotJpegBase64 = screenshotBase64,
            includeThoughts = false,
            expectJson = false,
            onRetryNotice = onStatusNotice
        )
        if (res is StructuredStepResult.Failure &&
            screenshotBase64 != null &&
            TaskAgentProtocol.isImageSafetyPolicyError(res.message)
        ) {
            res = GeminiApiClient.generateStructuredStep(
                apiKey = apiKey,
                modelId = state.commanderModelId,
                promptText = prompt,
                systemInstruction = "Отвечай пользователю понятно и по делу на русском языке, без JSON.",
                thinkingLevel = state.commanderThinking,
                screenshotJpegBase64 = null,
                includeThoughts = false,
                expectJson = false,
                onRetryNotice = onStatusNotice
            )
        }
        return (res as? StructuredStepResult.Success)
            ?.text
            ?.trim()
            ?.takeIf { it.isNotBlank() && !TaskAgentProtocol.looksLikeRawJson(it) }
    }

    private fun buildFallbackSummary(
        state: TaskAgentState,
        snapshot: DomSnapshot,
        extra: String = ""
    ): String = buildString {
        val pageLabel = snapshot.url.ifBlank { state.currentUrl }.ifBlank { "текущая вкладка" }
        appendLine("Готово! Последняя открытая страница: $pageLabel")
        val cleanExtra = extra.trim().takeUnless { TaskAgentProtocol.looksLikeRawJson(it) }
        if (!cleanExtra.isNullOrBlank()) {
            appendLine()
            appendLine(cleanExtra)
        }
        val cleanText = snapshot.visibleText.trim()
        if (cleanText.isNotBlank()) {
            appendLine()
            appendLine(cleanText.take(1400))
        } else if (cleanExtra.isNullOrBlank()) {
            appendLine()
            appendLine("Страница не содержит текстовых данных (возможно, требуется вход в аккаунт или отключение VPN для этого сайта).")
        }
    }.trim()

    /**
     * Multi-profile Web Playground Task runner:
     * 1. HYDROGEN_ARENA_HAIKU (default): Main (4 Hydrogen High) orchestrator + Arena AI (Claude Haiku High) executor
     * 2. HYDROGEN_LIVE_THINKING: Main (4 Hydrogen High) orchestrator + Slot-1 (3.8 Live Extended Thinking) executor
     * 3. HYDROGEN_HIGH_SOLO: Main (4 Hydrogen High) orchestrator + alternating Slot-1 <-> Slot-2 (4 Hydrogen High) executor
     */
    suspend fun runViaPlayground(
        initialState: TaskAgentState,
        isResuming: Boolean,
        approvedPendingAction: PendingCriticalAction? = null,
        attachments: List<ChatAttachment> = emptyList(),
        poolController: TaskPlaygroundPoolController,
        poolResetScope: CoroutineScope,
        browserController: TaskBrowserController,
        onStateChange: (TaskAgentState) -> Unit,
        onThoughtDelta: (String) -> Unit,
        onStatusNotice: (String?) -> Unit,
        onCompleted: (finalAnswer: String, finalState: TaskAgentState) -> Unit,
        onError: (errorMessage: String, finalState: TaskAgentState) -> Unit,
        fallbackApiKey: String = "",
        onCheckpoint: ((TaskAgentState) -> Unit)? = null
    ) {
        if (!isResuming) {
            browserController.resetDomDiffBaseline()
        }
        val profile = initialState.engineProfile
        var state = initialState.copy(
            hasActiveBrowserSession = true,
            pauseReason = null,
            pendingConfirmation = null,
            timerRemainingSeconds = null,
            timerTotalSeconds = null,
            timerLabel = null,
            rateLimitCooldownSeconds = null,
            hasResumableCheckpoint = false,
            planStages = if (isResuming) resumePausedStages(initialState.planStages) else emptyList()
        )
        onStateChange(state)

        // Ensure orchestrator WebView window (Main = 4 Hydrogen High in all 3 modes) is mounted
        val orchReadyNotice = when (profile) {
            TaskEngineProfile.HYDROGEN_ARENA_HAIKU -> "Подключаю 4 Hydrogen High (Main) + Haiku High (Arena AI)…"
            TaskEngineProfile.HYDROGEN_LIVE_THINKING -> "Подключаю 4 Hydrogen High (Main) + 3.8 Live Extended…"
            TaskEngineProfile.HYDROGEN_HIGH_SOLO -> "Подключаю 4 Hydrogen High (Main + 2 слота)…"
        }
        onStatusNotice(orchReadyNotice)
        state = state.copy(liveActivityText = orchReadyNotice)
        onStateChange(state)

        val primaryAttachedCheck: () -> Boolean = { poolController.mainController.hasAttachedWebView() }
        var attachWait = 0
        while (!primaryAttachedCheck() && attachWait < 20) {
            delay(250L)
            attachWait++
        }
        if (!primaryAttachedCheck()) {
            val failed = state.copy(phase = TaskAgentPhase.ERROR, liveActivityText = "")
            onError("Окно оркестратора (${profile.label}) ещё не инициализировано.", failed)
            return
        }

        try {
            if (!isResuming) {
                val trivialPrompt = WebGroundingEngine.isTrivialDirectQuery(state.goal) && attachments.isEmpty()
                state = state.copy(
                    phase = TaskAgentPhase.PLANNING,
                    liveActivityText = "Составляю короткий план (${profile.badge})…"
                )
                onStateChange(state)
                onStatusNotice("${orchestratorLabel(profile, state)} формирует план и проверяет, нужен ли браузер…")

                val initSnapshot = if (browserController.hasAttachedWebView()) {
                    browserController.extractDomSnapshot()
                } else {
                    DomSnapshot(url = state.currentUrl, title = state.pageTitle)
                }
                val initScreenshot = if (!trivialPrompt && browserController.hasAttachedWebView() && initSnapshot.url.startsWith("http")) {
                    browserController.captureScreenshotBase64()
                } else {
                    null
                }
                if (!initScreenshot.isNullOrBlank()) {
                    state = state.copy(latestScreenshotBase64 = initScreenshot)
                    onStateChange(state)
                }
                val somPlanScreenshot = if (!trivialPrompt && browserController.hasAttachedWebView() && initSnapshot.url.startsWith("http")) {
                    browserController.captureSomAnnotatedScreenshotBase64(initSnapshot.elements)
                } else {
                    null
                }
                val planAttachments = buildList {
                    if (!trivialPrompt) addAll(attachments)
                    if (!somPlanScreenshot.isNullOrBlank()) {
                        add(
                            ChatAttachment(
                                fileName = "plan_som_screen.jpg",
                                mimeType = "image/jpeg",
                                base64Data = somPlanScreenshot,
                                isImage = true
                            )
                        )
                    }
                }

                val basePlanPrompt = TaskAgentProtocol.buildCommanderPlanPrompt(
                    userGoal = state.goal,
                    currentBrowserUrl = initSnapshot.url.ifBlank { state.currentUrl },
                    currentBrowserTitle = initSnapshot.title,
                    scratchpad = state.scratchpad
                )
                val planPrompt = if (trivialPrompt) {
                    "$basePlanPrompt\n\nВАЖНО: это простой прямой вопрос (НЕ открывай Google и браузер!). Обязательно поставь \"needsBrowser\": false, напиши короткий selfPlan и дай готовый ответ в \"directAnswer\"."
                } else {
                    basePlanPrompt
                }

                val planResult = executeOrchestratorPlan(
                    profile = profile,
                    planPrompt = planPrompt,
                    attachments = planAttachments,
                    poolController = poolController,
                    browserController = browserController,
                    stateProvider = { state },
                    onStateChange = { state = it; onStateChange(it) },
                    onThoughtDelta = onThoughtDelta,
                    onStatusNotice = onStatusNotice
                )

                when (planResult) {
                    is OrchestratorPlanOutcome.NeedHuman -> {
                        val paused = state.copy(
                            phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                            isBrowserVisible = false,
                            pauseReason = planResult.reason,
                            liveActivityText = planResult.reason,
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = state.stepCount,
                                actor = "Пауза",
                                summary = planResult.reason,
                                isPauseOrError = true,
                                slotTag = orchestratorSlotTag(profile)
                            )
                        )
                        onStateChange(paused)
                        emitCheckpoint(paused, onCheckpoint)
                        return
                    }
                    is OrchestratorPlanOutcome.Failure -> {
                        val failed = state.copy(phase = TaskAgentPhase.ERROR, liveActivityText = "")
                        onError(planResult.message, failed)
                        return
                    }
                    is OrchestratorPlanOutcome.Success -> {
                        var plan = planResult.plan
                        if (trivialPrompt && plan.needsBrowser) {
                            plan = plan.copy(needsBrowser = false, startUrl = null)
                        }

                        state = state.copy(
                            planSummary = plan.planSummary,
                            selfPlanLines = plan.selfPlan,
                            needsBrowser = plan.needsBrowser,
                            planStages = initFirstPlanStage(plan.planSummary, plan.subgoal),
                            currentSubgoal = plan.subgoal,
                            plannerChatUrl = planResult.savedChatUrl ?: state.plannerChatUrl,
                            scratchpad = state.scratchpad
                                .recordVisitedUrl(initSnapshot.url)
                                .recordFacts(plan.extractedFacts),
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = state.stepCount,
                                actor = "План",
                                summary = if (plan.needsBrowser) plan.planSummary else "Прямой ответ без браузера",
                                url = initSnapshot.url,
                                slotTag = orchestratorSlotTag(profile)
                            )
                        )
                        onStateChange(state)
                        emitCheckpoint(state, onCheckpoint)
                        onStatusNotice(null)

                        if (!plan.needsBrowser) {
                            val directText = plan.directAnswer?.takeIf { it.isNotBlank() }
                                ?: synthesizeDirectNoBrowserAnswerPlayground(
                                    profile = profile,
                                    poolController = poolController,
                                    state = state,
                                    onThoughtDelta = onThoughtDelta
                                )
                                ?: plan.planSummary
                            val finished = state.copy(
                                phase = TaskAgentPhase.COMPLETED,
                                needsBrowser = false,
                                liveActivityText = "Ответ готов (без браузера)",
                                planStages = completePlanStages(state.planStages),
                                stepLogs = state.stepLogs + TaskStepLog(
                                    stepNumber = state.stepCount,
                                    actor = "Готово",
                                    summary = "Ответил сразу без открытия браузера",
                                    slotTag = orchestratorSlotTag(profile)
                                )
                            )
                            onStateChange(finished)
                            onCompleted(directText, finished)
                            return
                        }

                        if (!awaitBrowserMount(browserController)) {
                            val failed = state.copy(
                                phase = TaskAgentPhase.ERROR,
                                pauseReason = "Отдельный браузер ещё не инициализирован",
                                liveActivityText = ""
                            )
                            onError("Не удалось инициализировать отдельный браузер Task.", failed)
                            return
                        }

                        val targetStartUrl = plan.startUrl
                            ?: if (initSnapshot.url.isBlank() || initSnapshot.url == "about:blank") {
                                "https://www.google.com"
                            } else {
                                null
                            }

                        if (!targetStartUrl.isNullOrBlank()) {
                            state = state.copy(liveActivityText = "Открываю ${shortHost(targetStartUrl)}…")
                            onStateChange(state)
                            browserController.resumeDirectRouteIfNeeded()
                            if (browserController.routeState.value.mode == TaskRouteMode.DIRECT) {
                                delay(150L)
                            }
                            browserController.executeAction(
                                BrowserActionResponse(
                                    thought = "Открываю стартовую страницу",
                                    action = "navigate",
                                    url = targetStartUrl
                                ),
                                initSnapshot
                            )
                            delay(350L)
                            val postNavSnap = browserController.extractDomSnapshot()
                            val postNavShot = browserController.captureScreenshotBase64()
                            state = state.copy(
                                currentUrl = postNavSnap.url.ifBlank { targetStartUrl },
                                pageTitle = postNavSnap.title.ifBlank { state.pageTitle },
                                latestScreenshotBase64 = postNavShot ?: state.latestScreenshotBase64
                            )
                            onStateChange(state)
                        }

                        if (plan.needsHumanFirst) {
                            browserController.resumeDirectRouteIfNeeded()
                            val reason = plan.humanReason
                                ?: "Войдите на сайт или подтвердите cookies в браузере, затем нажмите «Продолжить»."
                            val paused = state.copy(
                                phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                                isBrowserVisible = true,
                                pauseReason = reason,
                                liveActivityText = "Жду вашего входа или подтверждения в браузере",
                                planStages = pausePlanStages(state.planStages, reason),
                                stepLogs = state.stepLogs + TaskStepLog(
                                    stepNumber = state.stepCount,
                                    actor = "Пауза",
                                    summary = plan.humanReason ?: "Ожидание ручного входа пользователя",
                                    isPauseOrError = true,
                                    slotTag = orchestratorSlotTag(profile)
                                )
                            )
                            onStateChange(paused)
                            emitCheckpoint(paused, onCheckpoint)
                            return
                        }
                    }
                }
            }

            if (!awaitBrowserMount(browserController)) {
                val failed = state.copy(
                    phase = TaskAgentPhase.ERROR,
                    pauseReason = "Отдельный браузер ещё не инициализирован",
                    liveActivityText = ""
                )
                onError("Не удалось инициализировать отдельный браузер Task.", failed)
                return
            }

            if (isResuming && approvedPendingAction != null) {
                state = state.copy(liveActivityText = "Выполняю подтверждённое действие…")
                onStateChange(state)
                browserController.resumeDirectRouteIfNeeded()
                if (browserController.routeState.value.mode == TaskRouteMode.DIRECT) {
                    delay(150L)
                }
                val confirmOutcome = browserController.executeAction(
                    approvedPendingAction.pendingAction,
                    approvedPendingAction.snapshot
                )
                delay(450L)
                val postConfirmSnap = browserController.extractDomSnapshot()
                val postConfirmShot = browserController.captureScreenshotBase64()
                state = state.copy(
                    currentUrl = postConfirmSnap.url.ifBlank { state.currentUrl },
                    pageTitle = postConfirmSnap.title.ifBlank { state.pageTitle },
                    latestScreenshotBase64 = postConfirmShot ?: state.latestScreenshotBase64,
                    lastActionSummary = confirmOutcome,
                    stepLogs = state.stepLogs + TaskStepLog(
                        stepNumber = state.stepCount,
                        actor = "Подтверждено",
                        summary = "Подтверждено пользователем: $confirmOutcome",
                        url = postConfirmSnap.url,
                        slotTag = "Вы"
                    )
                )
                onStateChange(state)
            }

            var currentStep = state.stepCount
            var safetyTextOnlyMode = false
            var orchestratorHint: String? = null
            var pendingForcedEscalationReason: String? = null
            var previousSnapshot: DomSnapshot? = null
            val autoDirectFallbackUrls = mutableSetOf<String>()

            while (currentCoroutineContext().isActive && currentStep < state.softStepBudget) {
                currentStep++
                state = state.copy(
                    phase = TaskAgentPhase.EXECUTING_STEP,
                    stepCount = currentStep,
                    timerRemainingSeconds = null,
                    timerTotalSeconds = null,
                    timerLabel = null,
                    rateLimitCooldownSeconds = null,
                    liveActivityText = "Шаг $currentStep: читаю экран и DOM сайта…"
                )
                onStateChange(state)

                delay(350L)
                var snapshot = browserController.extractDomSnapshot()
                if (snapshot.isBlockedOrError &&
                    browserController.routeState.value.mode == TaskRouteMode.VPN &&
                    snapshot.url.startsWith("http") &&
                    snapshot.url !in autoDirectFallbackUrls
                ) {
                    autoDirectFallbackUrls += snapshot.url
                    onStatusNotice("Сбой через VPN — автоматически пробую без VPN…")
                    state = state.copy(liveActivityText = "Пробую прямой маршрут без VPN…")
                    onStateChange(state)
                    browserController.switchRouteTo(TaskRouteMode.DIRECT, snapshot.url)
                    browserController.waitForPageSettle(6500L)
                    snapshot = browserController.extractDomSnapshot()
                    onStatusNotice(null)
                }

                val domDiff = TaskBrowserController.computeDomDiff(previousSnapshot, snapshot)
                previousSnapshot = snapshot

                val previewScreenshot = browserController.captureScreenshotBase64()
                val somExecutorShot = if (!safetyTextOnlyMode && state.lastClickFailed) {
                    browserController.captureSomAnnotatedScreenshotBase64(snapshot.elements)
                } else {
                    null
                }
                state = state.copy(
                    currentUrl = snapshot.url.ifBlank { state.currentUrl },
                    pageTitle = snapshot.title.ifBlank { state.pageTitle },
                    latestScreenshotBase64 = previewScreenshot ?: state.latestScreenshotBase64,
                    lastDomHash = snapshot.stateHash,
                    scratchpad = state.scratchpad.recordVisitedUrl(snapshot.url),
                    liveActivityText = "Шаг $currentStep: ${executorModelDisplay(profile)} оценивает экран…"
                )
                onStateChange(state)

                val stepPrompt = TaskAgentProtocol.buildExecutorStepPrompt(
                    userGoal = state.goal,
                    subgoal = state.currentSubgoal.ifBlank { state.goal },
                    snapshot = snapshot,
                    recentLogs = state.stepLogs,
                    stepNumber = currentStep,
                    orchestratorHint = orchestratorHint,
                    domDiff = domDiff,
                    scratchpad = state.scratchpad
                )
                orchestratorHint = null

                val fullStepAttachments = if (!somExecutorShot.isNullOrBlank()) {
                    listOf(
                        ChatAttachment(
                            fileName = "site_som_step_$currentStep.jpg",
                            mimeType = "image/jpeg",
                            base64Data = somExecutorShot,
                            isImage = true
                        )
                    )
                } else {
                    emptyList()
                }

                var action = BrowserActionResponse(
                    thought = "Ожидаю стабилизации страницы",
                    action = "wait_for",
                    domIdleMs = 600
                )
                var usedSlotLabel = executorDefaultSlotTag(profile)
                var fatalStepError: String? = null
                val omitImageThisStep = safetyTextOnlyMode || fullStepAttachments.isEmpty()

                var humanPauseFromExecutor: String? = null
                val forcedEsc = pendingForcedEscalationReason
                pendingForcedEscalationReason = null

                if (forcedEsc == null) {
                    val fetchOutcome = if (profile == TaskEngineProfile.HYDROGEN_ARENA_HAIKU) {
                        fetchArenaExecutorAction(
                            poolController = poolController,
                            fallbackApiKey = fallbackApiKey,
                            currentStep = currentStep,
                            isResuming = isResuming,
                            snapshot = snapshot,
                            stepPrompt = stepPrompt,
                            somExecutorShot = somExecutorShot,
                            omitImageThisStep = omitImageThisStep,
                            stateProvider = { state },
                            onStateChange = { state = it; onStateChange(it) },
                            onThoughtDelta = onThoughtDelta,
                            onStatusNotice = onStatusNotice
                        )
                    } else {
                        fetchPlaygroundSlotExecutorAction(
                            profile = profile,
                            poolController = poolController,
                            poolResetScope = poolResetScope,
                            browserController = browserController,
                            fallbackApiKey = fallbackApiKey,
                            currentStep = currentStep,
                            snapshot = snapshot,
                            stepPrompt = stepPrompt,
                            somExecutorShot = somExecutorShot,
                            fullStepAttachments = fullStepAttachments,
                            initialOmitImage = omitImageThisStep,
                            stateProvider = { state },
                            onStateChange = { state = it; onStateChange(it) },
                            onThoughtDelta = onThoughtDelta,
                            onStatusNotice = onStatusNotice
                        )
                    }
                    action = fetchOutcome.action
                    usedSlotLabel = fetchOutcome.usedSlotLabel
                    if (fetchOutcome.triggeredSafetyTextOnly) {
                        safetyTextOnlyMode = true
                    }
                    fatalStepError = fetchOutcome.fatalError
                    humanPauseFromExecutor = fetchOutcome.humanPauseReason
                }

                if (forcedEsc != null) {
                    action = if (state.escalationCount < MAX_ESCALATIONS_PER_TASK) {
                        BrowserActionResponse(
                            thought = "Стагнация на странице — передаю главному оркестратору",
                            action = "escalate_to_main",
                            reason = forcedEsc
                        )
                    } else {
                        BrowserActionResponse(
                            thought = "Повторяющиеся шаги не меняют страницу — передаю собранные данные командиру",
                            action = "done",
                            result = forcedEsc
                        )
                    }
                } else {
                    if (action.extractedFacts.isNotEmpty()) {
                        state = state.copy(
                            scratchpad = state.scratchpad.recordFacts(action.extractedFacts)
                        )
                    }
                    if (state.lastClickFailed) {
                        state = state.copy(lastClickFailed = false)
                    }
                }

                if (humanPauseFromExecutor != null) {
                    val paused = state.copy(
                        phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                        isBrowserVisible = false,
                        pauseReason = humanPauseFromExecutor,
                        liveActivityText = humanPauseFromExecutor,
                        planStages = pausePlanStages(state.planStages, humanPauseFromExecutor),
                        stepLogs = state.stepLogs + TaskStepLog(
                            stepNumber = currentStep,
                            actor = "Пауза",
                            summary = humanPauseFromExecutor,
                            url = snapshot.url,
                            isPauseOrError = true,
                            slotTag = TaskPoolSlot.ARENA.label
                        )
                    )
                    onStateChange(paused)
                    emitCheckpoint(paused, onCheckpoint)
                    return
                }

                if (fatalStepError != null) {
                    val failed = state.copy(
                        phase = TaskAgentPhase.ERROR,
                        liveActivityText = "",
                        planStages = pausePlanStages(state.planStages, fatalStepError)
                    )
                    onError(fatalStepError, failed)
                    return
                }

                // Prevent repeating an already-failed click/type target
                if (action.action in setOf("click", "type")) {
                    val sig = TaskScratchpad.buildTargetSignature(
                        snapshot.url,
                        action.elementId,
                        action.x,
                        action.y
                    )
                    if (sig != null && sig in state.scratchpad.failedTargets) {
                        val canScrollFurther = snapshot.scrollY < (snapshot.scrollHeight - snapshot.viewportHeight - 60)
                        val rescue = when {
                            canScrollFurther && state.consecutiveUnchangedSteps == 0 -> BrowserActionResponse(
                                thought = "Цель $sig уже помечена как неудачная — прокручиваю страницу",
                                action = "scroll",
                                direction = "down"
                            )
                            state.escalationCount < MAX_ESCALATIONS_PER_TASK -> BrowserActionResponse(
                                thought = "Цель $sig не дала эффекта — эскалация главному оркестратору на 1 шаг",
                                action = "escalate_to_main",
                                reason = "Исполнитель снова выбрал неудачную цель ($sig) на ${snapshot.url}."
                            )
                            else -> BrowserActionResponse(
                                thought = "Цель $sig не меняет страницу — передаю отчёт в Main",
                                action = "done",
                                result = "Повторная неудачная цель ($sig) на ${snapshot.url}. Отправляю собранные данные командиру."
                            )
                        }
                        state = state.copy(
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "Защита",
                                summary = "Пропущена неудачная цель $sig",
                                url = snapshot.url,
                                isPauseOrError = true,
                                slotTag = usedSlotLabel
                            )
                        )
                        onStateChange(state)
                        action = rescue
                    }
                }

                val coordsBadge = formatActionCoordinatesBadge(action, snapshot)
                val sensitivePending = TaskAgentProtocol.detectSensitivePurchaseAction(action, snapshot)
                if (sensitivePending != null) {
                    browserController.resumeDirectRouteIfNeeded()
                    val awaiting = state.copy(
                        phase = TaskAgentPhase.AWAITING_CONFIRMATION,
                        isBrowserVisible = false,
                        isCardMinimized = false,
                        pauseReason = sensitivePending.description,
                        pendingConfirmation = sensitivePending,
                        lastActionSummary = sensitivePending.title,
                        liveActivityText = "Жду подтверждения оплаты или заказа",
                        planStages = pausePlanStages(state.planStages, sensitivePending.title),
                        stepLogs = state.stepLogs + TaskStepLog(
                            stepNumber = currentStep,
                            actor = "Подтверждение",
                            summary = "${sensitivePending.title}: ${sensitivePending.description}",
                            url = snapshot.url,
                            isPauseOrError = true,
                            slotTag = usedSlotLabel,
                            coordinatesText = coordsBadge
                        )
                    )
                    onStateChange(awaiting)
                    emitCheckpoint(awaiting, onCheckpoint)
                    return
                }

                when (action.action) {
                    "malformed_retry" -> {
                        state = state.copy(liveActivityText = "Повторяю чтение страницы…")
                        onStateChange(state)
                        browserController.resumeDirectRouteIfNeeded()
                        val waitAction = BrowserActionResponse(
                            thought = "Повторяю чтение страницы после обрыва ответа модели",
                            action = "wait",
                            seconds = 1
                        )
                        val execOutcome = browserController.executeAction(waitAction, snapshot)
                        state = state.copy(
                            lastActionSummary = execOutcome,
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "Браузер",
                                summary = execOutcome,
                                url = snapshot.url,
                                slotTag = usedSlotLabel
                            )
                        )
                        onStateChange(state)
                    }

                    "timer" -> {
                        browserController.resumeDirectRouteIfNeeded()
                        val (afterTimerState, _) = executeLiveTimer(
                            seconds = action.seconds,
                            reason = action.reason ?: action.thought,
                            initialState = state,
                            currentStep = currentStep,
                            slotTag = usedSlotLabel,
                            browserController = browserController,
                            onStateChange = onStateChange,
                            onStatusNotice = onStatusNotice
                        )
                        state = afterTimerState
                    }

                    "need_human" -> {
                        browserController.resumeDirectRouteIfNeeded()
                        val reason = action.reason
                            ?: "Сайт требует ручного входа, капчи или подтверждения cookies."
                        val paused = state.copy(
                            phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                            isBrowserVisible = true,
                            pauseReason = reason,
                            lastActionSummary = reason,
                            liveActivityText = "Нужно ваше действие в браузере",
                            planStages = pausePlanStages(state.planStages, reason),
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "Пауза",
                                summary = "Пауза: $reason",
                                url = snapshot.url,
                                isPauseOrError = true,
                                slotTag = usedSlotLabel,
                                coordinatesText = coordsBadge
                            )
                        )
                        onStateChange(paused)
                        emitCheckpoint(paused, onCheckpoint)
                        return
                    }

                    "escalate_to_main" -> {
                        val escReason = action.reason
                            ?: action.thought.ifBlank { "Исполнитель не может найти нужный элемент или данные." }
                        val somEscShot = if (safetyTextOnlyMode) null else {
                            browserController.captureSomAnnotatedScreenshotBase64(snapshot.elements) ?: previewScreenshot
                        }
                        state = state.copy(
                            phase = TaskAgentPhase.REVIEWING,
                            escalationCount = state.escalationCount + 1,
                            consecutiveUnchangedSteps = 0,
                            lastClickFailed = false,
                            lastActionSummary = "Эскалация главному оркестратору",
                            liveActivityText = "Эскалация главному оркестратору (${orchestratorLabel(profile, state)}) на 1 шаг…",
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "Эскалация",
                                summary = escReason.take(120),
                                url = snapshot.url,
                                slotTag = usedSlotLabel
                            )
                        )
                        onStateChange(state)

                        val escPrompt = TaskAgentProtocol.buildCommanderEscalationPrompt(
                            userGoal = state.goal,
                            currentSubgoal = state.currentSubgoal,
                            escalationReason = escReason,
                            snapshot = snapshot,
                            recentLogs = state.stepLogs,
                            stepNumber = currentStep,
                            domDiff = domDiff,
                            scratchpad = state.scratchpad
                        )
                        val escDecision = runPlaygroundOrArenaReview(
                            profile = profile,
                            poolController = poolController,
                            promptText = escPrompt,
                            state = state,
                            snapshot = snapshot,
                            screenshotBase64 = somEscShot,
                            fallbackSummary = escReason,
                            thoughtPrefix = "\nЭскалация (1 шаг): ",
                            stateProvider = { state },
                            onStateChange = { state = it; onStateChange(it) },
                            onThoughtDelta = onThoughtDelta,
                            onStatusNotice = onStatusNotice
                        )

                        when (escDecision) {
                            is ReviewDecision.Error -> {
                                val failed = state.copy(
                                    phase = TaskAgentPhase.ERROR,
                                    liveActivityText = "",
                                    planStages = pausePlanStages(state.planStages, escDecision.message)
                                )
                                onError(escDecision.message, failed)
                                return
                            }
                            is ReviewDecision.NeedHuman -> {
                                browserController.resumeDirectRouteIfNeeded()
                                val paused = state.copy(
                                    phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                                    isBrowserVisible = true,
                                    pauseReason = escDecision.reason,
                                    liveActivityText = escDecision.reason,
                                    scratchpad = state.scratchpad.recordFacts(escDecision.extractedFacts),
                                    planStages = pausePlanStages(state.planStages, escDecision.reason),
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "Пауза",
                                        summary = escDecision.reason,
                                        url = snapshot.url,
                                        isPauseOrError = true,
                                        slotTag = orchestratorSlotTag(profile)
                                    )
                                )
                                onStateChange(paused)
                                emitCheckpoint(paused, onCheckpoint)
                                return
                            }
                            is ReviewDecision.Continue -> {
                                orchestratorHint = escDecision.nextSubgoal
                                val nextStages = advancePlanStages(state.planStages, escReason, escDecision.nextSubgoal)
                                state = state.copy(
                                    planSummary = nextStages.lastOrNull()?.title ?: state.planSummary,
                                    selfPlanLines = escDecision.selfPlan.ifEmpty { state.selfPlanLines },
                                    planStages = nextStages,
                                    currentSubgoal = escDecision.nextSubgoal,
                                    scratchpad = state.scratchpad.recordFacts(escDecision.extractedFacts),
                                    liveActivityText = "Получена директива оркестратора — продолжаю",
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = orchestratorSlotTag(profile),
                                        summary = "Новый путь: ${escDecision.nextSubgoal}",
                                        url = snapshot.url,
                                        slotTag = orchestratorSlotTag(profile)
                                    )
                                )
                                onStateChange(state)
                                emitCheckpoint(state, onCheckpoint)
                                continue
                            }
                            is ReviewDecision.Complete -> {
                                val finished = state.copy(
                                    phase = TaskAgentPhase.COMPLETED,
                                    liveActivityText = "Готово",
                                    scratchpad = state.scratchpad.recordFacts(escDecision.extractedFacts),
                                    planStages = completePlanStages(state.planStages),
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "Готово",
                                        summary = "Итоговый отчёт готов",
                                        url = snapshot.url,
                                        slotTag = orchestratorSlotTag(profile)
                                    )
                                )
                                onStateChange(finished)
                                onCompleted(escDecision.finalAnswer, finished)
                                return
                            }
                        }
                    }

                    "done" -> {
                        val report = action.result ?: action.thought
                        val somReviewShot = if (safetyTextOnlyMode) null else {
                            browserController.captureSomAnnotatedScreenshotBase64(snapshot.elements) ?: previewScreenshot
                        }
                        state = state.copy(
                            phase = TaskAgentPhase.REVIEWING,
                            lastActionSummary = "Проверка результата (${orchestratorLabel(profile, state)})",
                            liveActivityText = "Проверяю результат в ${orchestratorLabel(profile, state)}…",
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = usedSlotLabel,
                                summary = "Передал данные оркестратору: ${report.take(120)}",
                                url = snapshot.url,
                                slotTag = usedSlotLabel
                            )
                        )
                        onStateChange(state)

                        val reviewPrompt = TaskAgentProtocol.buildCommanderReviewPrompt(
                            userGoal = state.goal,
                            currentSubgoal = state.currentSubgoal,
                            executorSummary = report,
                            snapshot = snapshot,
                            recentLogs = state.stepLogs,
                            stepNumber = currentStep,
                            scratchpad = state.scratchpad
                        )
                        val reviewOutcome = runPlaygroundOrArenaReview(
                            profile = profile,
                            poolController = poolController,
                            promptText = reviewPrompt,
                            state = state,
                            snapshot = snapshot,
                            screenshotBase64 = somReviewShot,
                            fallbackSummary = report,
                            thoughtPrefix = "\nИтоговый разбор (${orchestratorSlotTag(profile)}): ",
                            stateProvider = { state },
                            onStateChange = { state = it; onStateChange(it) },
                            onThoughtDelta = onThoughtDelta,
                            onStatusNotice = onStatusNotice
                        )

                        when (reviewOutcome) {
                            is ReviewDecision.Error -> {
                                val failed = state.copy(
                                    phase = TaskAgentPhase.ERROR,
                                    liveActivityText = "",
                                    planStages = pausePlanStages(state.planStages, reviewOutcome.message)
                                )
                                onError(reviewOutcome.message, failed)
                                return
                            }
                            is ReviewDecision.NeedHuman -> {
                                browserController.resumeDirectRouteIfNeeded()
                                val paused = state.copy(
                                    phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                                    isBrowserVisible = true,
                                    pauseReason = reviewOutcome.reason,
                                    liveActivityText = reviewOutcome.reason,
                                    scratchpad = state.scratchpad.recordFacts(reviewOutcome.extractedFacts),
                                    planStages = pausePlanStages(state.planStages, reviewOutcome.reason),
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "Пауза",
                                        summary = "Нужен вход: ${reviewOutcome.reason}",
                                        url = snapshot.url,
                                        isPauseOrError = true,
                                        slotTag = orchestratorSlotTag(profile)
                                    )
                                )
                                onStateChange(paused)
                                emitCheckpoint(paused, onCheckpoint)
                                return
                            }
                            is ReviewDecision.Continue -> {
                                val nextSubgoal = reviewOutcome.nextSubgoal
                                val nextStages = advancePlanStages(state.planStages, report, nextSubgoal)
                                state = state.copy(
                                    planSummary = nextStages.lastOrNull()?.title ?: state.planSummary,
                                    selfPlanLines = reviewOutcome.selfPlan.ifEmpty { state.selfPlanLines },
                                    planStages = nextStages,
                                    currentSubgoal = nextSubgoal,
                                    scratchpad = state.scratchpad.recordFacts(reviewOutcome.extractedFacts),
                                    liveActivityText = "Перехожу к этапу ${nextStages.size}…",
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "Этап ${nextStages.size}",
                                        summary = "Следующий этап: $nextSubgoal",
                                        url = snapshot.url,
                                        slotTag = orchestratorSlotTag(profile)
                                    )
                                )
                                onStateChange(state)
                                emitCheckpoint(state, onCheckpoint)
                                continue
                            }
                            is ReviewDecision.Complete -> {
                                val finished = state.copy(
                                    phase = TaskAgentPhase.COMPLETED,
                                    liveActivityText = "Задача выполнена",
                                    scratchpad = state.scratchpad.recordFacts(reviewOutcome.extractedFacts),
                                    planStages = completePlanStages(state.planStages),
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "Готово",
                                        summary = "Итоговый отчёт готов",
                                        url = snapshot.url,
                                        slotTag = orchestratorSlotTag(profile)
                                    )
                                )
                                onStateChange(finished)
                                onCompleted(reviewOutcome.finalAnswer, finished)
                                return
                            }
                        }
                    }

                    else -> {
                        val batchList = (action.batchActions.ifEmpty { listOf(action) }).take(3)
                        var batchSnapshot = snapshot
                        var batchScreenshot = previewScreenshot
                        val batchSummaryParts = mutableListOf<String>()
                        var batchStoppedForVerify = false
                        var anyStateChanged = false
                        var hadMutatingAction = false
                        var clickFailedThisStep = false

                        for ((idx, subAction) in batchList.withIndex()) {
                            if (subAction.action in setOf("done", "need_human", "escalate_to_main", "confirm_action", "timer")) {
                                if (subAction.action == "done" || subAction.action == "escalate_to_main") {
                                    batchSummaryParts += (subAction.result ?: subAction.reason ?: subAction.thought)
                                    batchStoppedForVerify = true
                                }
                                break
                            }
                            if (idx > 0) {
                                val subSensitive = TaskAgentProtocol.detectSensitivePurchaseAction(subAction, batchSnapshot)
                                if (subSensitive != null) {
                                    browserController.resumeDirectRouteIfNeeded()
                                    val subCoords = formatActionCoordinatesBadge(subSensitive.pendingAction, batchSnapshot)
                                    val awaiting = state.copy(
                                        phase = TaskAgentPhase.AWAITING_CONFIRMATION,
                                        isBrowserVisible = false,
                                        isCardMinimized = false,
                                        pauseReason = subSensitive.description,
                                        pendingConfirmation = subSensitive,
                                        lastActionSummary = subSensitive.title,
                                        liveActivityText = "Жду подтверждения оплаты или заказа",
                                        planStages = pausePlanStages(state.planStages, subSensitive.title),
                                        stepLogs = state.stepLogs + TaskStepLog(
                                            stepNumber = currentStep,
                                            actor = "Подтверждение",
                                            summary = "${subSensitive.title}: ${subSensitive.description}",
                                            url = batchSnapshot.url,
                                            isPauseOrError = true,
                                            slotTag = usedSlotLabel,
                                            coordinatesText = subCoords
                                        )
                                    )
                                    onStateChange(awaiting)
                                    emitCheckpoint(awaiting, onCheckpoint)
                                    return
                                }
                            }
                            val preSubSnap = batchSnapshot
                            val subTarget = TaskScratchpad.buildTargetSignature(
                                preSubSnap.url,
                                subAction.elementId,
                                subAction.x,
                                subAction.y
                            )
                            state = state.copy(liveActivityText = describeBrowserAction(subAction, preSubSnap))
                            onStateChange(state)
                            browserController.resumeDirectRouteIfNeeded()
                            if (browserController.routeState.value.mode == TaskRouteMode.DIRECT) {
                                delay(150L)
                            }
                            val subCoords = formatActionCoordinatesBadge(subAction, preSubSnap)
                            val execResult = browserController.executeActionWithOutcome(subAction, preSubSnap)
                            batchSummaryParts += execResult.message
                            delay(if (subAction.action == "navigate") 420L else 240L)
                            batchSnapshot = browserController.extractDomSnapshot()
                            previousSnapshot = batchSnapshot
                            batchScreenshot = browserController.captureScreenshotBase64()
                            val subChanged = batchSnapshot.stateHash != preSubSnap.stateHash ||
                                batchSnapshot.url != preSubSnap.url ||
                                abs(batchSnapshot.scrollY - preSubSnap.scrollY) > 15
                            if (subChanged) anyStateChanged = true
                            if (subAction.action in setOf("click", "type", "press_key", "scroll", "scroll_top", "scroll_bottom", "navigate")) {
                                hadMutatingAction = true
                            }
                            var nextScratchpad = state.scratchpad
                                .recordVisitedUrl(batchSnapshot.url)
                                .recordFacts(subAction.extractedFacts)
                                .recordAction(
                                    TaskActionRecord(
                                        stepNumber = currentStep,
                                        action = subAction.action,
                                        target = subTarget.orEmpty(),
                                        outcome = execResult.message,
                                        stateChanged = subChanged
                                    )
                                )
                            if (!execResult.succeeded && subTarget != null) {
                                nextScratchpad = nextScratchpad.recordFailedTarget(subTarget)
                            }
                            if (!execResult.succeeded && subAction.action == "click") {
                                clickFailedThisStep = true
                            }
                            state = state.copy(
                                currentUrl = batchSnapshot.url.ifBlank { state.currentUrl },
                                pageTitle = batchSnapshot.title.ifBlank { state.pageTitle },
                                latestScreenshotBase64 = batchScreenshot ?: state.latestScreenshotBase64,
                                lastActionSummary = execResult.message,
                                lastDomHash = batchSnapshot.stateHash,
                                scratchpad = nextScratchpad,
                                stepLogs = state.stepLogs + TaskStepLog(
                                    stepNumber = currentStep,
                                    actor = "Браузер",
                                    summary = execResult.message,
                                    url = batchSnapshot.url,
                                    slotTag = usedSlotLabel,
                                    coordinatesText = subCoords
                                )
                            )
                            onStateChange(state)
                            if (!execResult.succeeded || execResult.navigated || (batchSnapshot.url != preSubSnap.url && batchSnapshot.url.isNotBlank())) {
                                break
                            }
                        }

                        if (hadMutatingAction && !anyStateChanged) {
                            val primaryTarget = TaskScratchpad.buildTargetSignature(
                                snapshot.url,
                                action.elementId,
                                action.x,
                                action.y
                            )
                            val updatedScratchpad = if (primaryTarget != null) {
                                state.scratchpad.recordFailedTarget(primaryTarget)
                            } else {
                                state.scratchpad
                            }
                            val nextUnchanged = state.consecutiveUnchangedSteps + 1
                            if (action.action == "click") clickFailedThisStep = true
                            state = state.copy(
                                consecutiveUnchangedSteps = nextUnchanged,
                                lastClickFailed = clickFailedThisStep,
                                scratchpad = updatedScratchpad
                            )
                            if (nextUnchanged >= 2) {
                                pendingForcedEscalationReason =
                                    "2 шага подряд (${action.action}) не изменили DOM или URL на ${batchSnapshot.url}."
                            }
                        } else {
                            state = state.copy(
                                consecutiveUnchangedSteps = if (anyStateChanged) 0 else state.consecutiveUnchangedSteps,
                                lastClickFailed = clickFailedThisStep
                            )
                        }
                        onStateChange(state)
                        emitCheckpoint(state, onCheckpoint)

                        if (action.askVerify || batchStoppedForVerify) {
                            val verifyReport = action.result?.takeIf { it.isNotBlank() }
                                ?: batchSummaryParts.joinToString(" -> ").ifBlank { action.thought }
                            val somVerifyShot = if (safetyTextOnlyMode) null else {
                                browserController.captureSomAnnotatedScreenshotBase64(batchSnapshot.elements) ?: batchScreenshot
                            }
                            state = state.copy(
                                phase = TaskAgentPhase.REVIEWING,
                                lastActionSummary = "Проверка оркестратором (${orchestratorLabel(profile, state)})",
                                liveActivityText = "Проверяю выполненное в ${orchestratorLabel(profile, state)}…",
                                stepLogs = state.stepLogs + TaskStepLog(
                                    stepNumber = currentStep,
                                    actor = "Проверка",
                                    summary = "$usedSlotLabel просит проверить: ${verifyReport.take(120)}",
                                    url = batchSnapshot.url,
                                    slotTag = usedSlotLabel
                                )
                            )
                            onStateChange(state)
                            val verifyPrompt = TaskAgentProtocol.buildCommanderReviewPrompt(
                                userGoal = state.goal,
                                currentSubgoal = state.currentSubgoal,
                                executorSummary = "Исполнитель выполнил действие(я) и попросил проверить результат: $verifyReport",
                                snapshot = batchSnapshot,
                                recentLogs = state.stepLogs,
                                stepNumber = currentStep,
                                scratchpad = state.scratchpad
                            )
                            when (val reviewOutcome = runPlaygroundOrArenaReview(
                                profile = profile,
                                poolController = poolController,
                                promptText = verifyPrompt,
                                state = state,
                                snapshot = batchSnapshot,
                                screenshotBase64 = somVerifyShot,
                                fallbackSummary = verifyReport,
                                thoughtPrefix = "\nПроверка (${orchestratorSlotTag(profile)}): ",
                                stateProvider = { state },
                                onStateChange = { state = it; onStateChange(it) },
                                onThoughtDelta = onThoughtDelta,
                                onStatusNotice = onStatusNotice
                            )) {
                                is ReviewDecision.Error -> {
                                    val failed = state.copy(
                                        phase = TaskAgentPhase.ERROR,
                                        liveActivityText = "",
                                        planStages = pausePlanStages(state.planStages, reviewOutcome.message)
                                    )
                                    onError(reviewOutcome.message, failed)
                                    return
                                }
                                is ReviewDecision.NeedHuman -> {
                                    browserController.resumeDirectRouteIfNeeded()
                                    val paused = state.copy(
                                        phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                                        isBrowserVisible = true,
                                        pauseReason = reviewOutcome.reason,
                                        liveActivityText = reviewOutcome.reason,
                                        scratchpad = state.scratchpad.recordFacts(reviewOutcome.extractedFacts),
                                        planStages = pausePlanStages(state.planStages, reviewOutcome.reason),
                                        stepLogs = state.stepLogs + TaskStepLog(
                                            stepNumber = currentStep,
                                            actor = "Пауза",
                                            summary = "Нужен вход: ${reviewOutcome.reason}",
                                            url = batchSnapshot.url,
                                            isPauseOrError = true,
                                            slotTag = orchestratorSlotTag(profile)
                                        )
                                    )
                                    onStateChange(paused)
                                    emitCheckpoint(paused, onCheckpoint)
                                    return
                                }
                                is ReviewDecision.Continue -> {
                                    val nextSubgoal = reviewOutcome.nextSubgoal
                                    val nextStages = advancePlanStages(state.planStages, verifyReport, nextSubgoal)
                                    state = state.copy(
                                        planSummary = nextStages.lastOrNull()?.title ?: state.planSummary,
                                        selfPlanLines = reviewOutcome.selfPlan.ifEmpty { state.selfPlanLines },
                                        planStages = nextStages,
                                        currentSubgoal = nextSubgoal,
                                        scratchpad = state.scratchpad.recordFacts(reviewOutcome.extractedFacts),
                                        liveActivityText = "Проверено — перехожу к этапу ${nextStages.size}…",
                                        stepLogs = state.stepLogs + TaskStepLog(
                                            stepNumber = currentStep,
                                            actor = "Этап ${nextStages.size}",
                                            summary = "Проверено оркестратором: $nextSubgoal",
                                            url = batchSnapshot.url,
                                            slotTag = orchestratorSlotTag(profile)
                                        )
                                    )
                                    onStateChange(state)
                                    emitCheckpoint(state, onCheckpoint)
                                    continue
                                }
                                is ReviewDecision.Complete -> {
                                    val finished = state.copy(
                                        phase = TaskAgentPhase.COMPLETED,
                                        liveActivityText = "Задача выполнена",
                                        scratchpad = state.scratchpad.recordFacts(reviewOutcome.extractedFacts),
                                        planStages = completePlanStages(state.planStages),
                                        stepLogs = state.stepLogs + TaskStepLog(
                                            stepNumber = currentStep,
                                            actor = "Готово",
                                            summary = "Итоговый отчёт проверен и готов",
                                            url = batchSnapshot.url,
                                            slotTag = orchestratorSlotTag(profile)
                                        )
                                    )
                                    onStateChange(finished)
                                    onCompleted(reviewOutcome.finalAnswer, finished)
                                    return
                                }
                            }
                        }
                    }
                }
            }

            if (currentCoroutineContext().isActive) {
                val budgetPauseMsg =
                    "Выполнено $currentStep шагов. Нажмите «Продолжить», чтобы выделить ещё $SOFT_STEP_INCREMENT шагов, или остановите задачу."
                val paused = state.copy(
                    phase = TaskAgentPhase.PAUSED_BY_USER,
                    pauseReason = budgetPauseMsg,
                    liveActivityText = "Пауза после $currentStep шагов",
                    planStages = pausePlanStages(state.planStages, budgetPauseMsg),
                    stepLogs = state.stepLogs + TaskStepLog(
                        stepNumber = currentStep,
                        actor = "Пауза",
                        summary = budgetPauseMsg,
                        url = state.currentUrl,
                        isPauseOrError = true,
                        slotTag = orchestratorSlotTag(profile)
                    )
                )
                onStateChange(paused)
                emitCheckpoint(paused, onCheckpoint)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            poolController.releaseMainSlot(ready = true)
            poolController.releaseArenaSlot(ready = true)
            val failed = state.copy(
                phase = TaskAgentPhase.ERROR,
                liveActivityText = "",
                rateLimitCooldownSeconds = null,
                timerRemainingSeconds = null,
                timerTotalSeconds = null,
                timerLabel = null
            )
            onError(
                t.localizedMessage?.takeIf { it.isNotBlank() } ?: "Ошибка выполнения задачи в Playground",
                failed
            )
        }
    }

    private data class ExecutorFetchOutcome(
        val action: BrowserActionResponse,
        val usedSlotLabel: String,
        val triggeredSafetyTextOnly: Boolean = false,
        val fatalError: String? = null,
        val humanPauseReason: String? = null
    )

    private suspend fun fetchArenaExecutorAction(
        poolController: TaskPlaygroundPoolController,
        fallbackApiKey: String,
        currentStep: Int,
        isResuming: Boolean,
        snapshot: DomSnapshot,
        stepPrompt: String,
        somExecutorShot: String?,
        omitImageThisStep: Boolean,
        stateProvider: () -> TaskAgentState,
        onStateChange: (TaskAgentState) -> Unit,
        onThoughtDelta: (String) -> Unit,
        onStatusNotice: (String?) -> Unit
    ): ExecutorFetchOutcome {
        val usedSlotLabel = TaskPoolSlot.ARENA.label
        val arenaWebView = poolController.arenaController.internalWebViewOrNull()
        if (arenaWebView == null) {
            tryFallbackExecutorViaApi(
                fallbackApiKey = fallbackApiKey,
                state = stateProvider(),
                stepPrompt = stepPrompt,
                somShotBase64 = somExecutorShot,
                omitImage = omitImageThisStep,
                currentStep = currentStep,
                onThoughtDelta = onThoughtDelta,
                onStatusNotice = onStatusNotice,
                onStateChange = onStateChange
            )?.let { return ExecutorFetchOutcome(it, "API Failover") }
            return ExecutorFetchOutcome(
                action = BrowserActionResponse(thought = "Arena не готова", action = "wait_for", domIdleMs = 600),
                usedSlotLabel = usedSlotLabel,
                fatalError = "Скрытое окно Arena AI (Haiku High) ещё не готово."
            )
        }

        var attempt = 0
        var rateLimitRetries = 0
        var arenaFirstTurnSent = false
        var forceSystemHeader = false
        var arenaBattleRecoveryRetries = 0

        while (attempt <= 1) {
            onStatusNotice("Подключаю Claude Haiku High (Arena AI) · шаг $currentStep…")
            val readiness = poolController.ensureArenaReadyForOrchestration(
                startFresh = (currentStep == 1 && attempt == 0 && !isResuming && !arenaFirstTurnSent),
                timeoutMs = 20_000L
            )
            if (readiness.status == ArenaStatus.CHALLENGE_REQUIRED) {
                poolController.releaseArenaSlot(ready = false)
                tryFallbackExecutorViaApi(
                    fallbackApiKey = fallbackApiKey,
                    state = stateProvider(),
                    stepPrompt = stepPrompt,
                    somShotBase64 = somExecutorShot,
                    omitImage = omitImageThisStep,
                    currentStep = currentStep,
                    onThoughtDelta = onThoughtDelta,
                    onStatusNotice = onStatusNotice,
                    onStateChange = onStateChange
                )?.let { return ExecutorFetchOutcome(it, "API Failover") }
                return ExecutorFetchOutcome(
                    action = BrowserActionResponse(thought = "Проверка Cloudflare", action = "wait_for", domIdleMs = 600),
                    usedSlotLabel = usedSlotLabel,
                    humanPauseReason = "Arena AI (Haiku High) запросила проверку Cloudflare или вход. Откройте вкладку «Arena AI» в верхнем меню, пройдите проверку и нажмите «Продолжить»."
                )
            }
            if (readiness.status != ArenaStatus.READY) {
                poolController.releaseArenaSlot(ready = false)
                tryFallbackExecutorViaApi(
                    fallbackApiKey = fallbackApiKey,
                    state = stateProvider(),
                    stepPrompt = stepPrompt,
                    somShotBase64 = somExecutorShot,
                    omitImage = omitImageThisStep,
                    currentStep = currentStep,
                    onThoughtDelta = onThoughtDelta,
                    onStatusNotice = onStatusNotice,
                    onStateChange = onStateChange
                )?.let { return ExecutorFetchOutcome(it, "API Failover") }
                return ExecutorFetchOutcome(
                    action = BrowserActionResponse(thought = "Arena не загрузилась", action = "wait_for", domIdleMs = 600),
                    usedSlotLabel = usedSlotLabel,
                    fatalError = "Arena AI (Haiku High) не успела загрузиться (${readiness.status})."
                )
            }

            val roleHeader = if (currentStep == 1 || attempt > 0 || forceSystemHeader) {
                "${TaskAgentProtocol.EXECUTOR_SYSTEM_INSTRUCTION}\n\n"
            } else {
                ""
            }
            val promptForAttempt = if (attempt == 0) {
                "$roleHeader$stepPrompt"
            } else {
                "$roleHeader$stepPrompt\n\nВАЖНО: верни строго ОДИН валидный JSON-объект по схеме (без markdown и пояснений вокруг)."
            }
            val activityMsg = "Arena (Haiku High) анализирует сайт…"
            onStatusNotice(activityMsg)
            onStateChange(stateProvider().copy(liveActivityText = activityMsg))

            val sendRes = ArenaWebBridge.sendPrompt(arenaWebView, promptForAttempt)
            if (!sendRes.sent) {
                poolController.releaseArenaSlot(ready = sendRes.status != "CHALLENGE_REQUIRED")
                if (sendRes.status == "CHALLENGE_REQUIRED") {
                    tryFallbackExecutorViaApi(
                        fallbackApiKey = fallbackApiKey,
                        state = stateProvider(),
                        stepPrompt = stepPrompt,
                        somShotBase64 = somExecutorShot,
                        omitImage = omitImageThisStep,
                        currentStep = currentStep,
                        onThoughtDelta = onThoughtDelta,
                        onStatusNotice = onStatusNotice,
                        onStateChange = onStateChange
                    )?.let { return ExecutorFetchOutcome(it, "API Failover") }
                    return ExecutorFetchOutcome(
                        action = BrowserActionResponse(thought = "Проверка Cloudflare", action = "wait_for", domIdleMs = 600),
                        usedSlotLabel = usedSlotLabel,
                        humanPauseReason = "Arena AI запросила проверку Cloudflare. Откройте вкладку «Arena AI», подтвердите проверку и нажмите «Продолжить»."
                    )
                }
                if (sendRes.status in setOf("WRONG_MODEL_SELECTED", "BATTLE_MODE_STUCK") && arenaBattleRecoveryRetries < 4) {
                    arenaBattleRecoveryRetries++
                    val recoveryMsg = if (sendRes.status == "BATTLE_MODE_STUCK") {
                        "Arena AI переключилась в Battle — возвращаю Direct Chat с claude-haiku-5.5-high…"
                    } else {
                        "Сбрасываю Arena MAX и выбираю claude-haiku-5.5-high…"
                    }
                    onStatusNotice(recoveryMsg)
                    ArenaWebBridge.openDirectChat(arenaWebView)
                    delay(600L)
                    ArenaWebBridge.awaitReady(arenaWebView, 15_000L)
                    ArenaWebBridge.ensureDirectClaudeHaikuHigh(arenaWebView)
                    forceSystemHeader = true
                    arenaFirstTurnSent = false
                    continue
                }
                val errMsg = sendRes.message ?: "Arena AI (Haiku High) не смогла отправить шаг."
                if (TaskAgentProtocol.isRateLimitError(errMsg) && rateLimitRetries < MAX_RATE_LIMIT_RETRIES) {
                    rateLimitRetries++
                    val waitSec = TaskAgentProtocol.parseRateLimitWaitSeconds(errMsg)
                    val waited = runRateLimitCountdown(
                        seconds = waitSec,
                        reason = "Лимит Arena AI — пауза",
                        initialState = stateProvider(),
                        onStateChange = onStateChange,
                        onStatusNotice = onStatusNotice
                    )
                    onStateChange(waited)
                    continue
                }
                tryFallbackExecutorViaApi(
                    fallbackApiKey = fallbackApiKey,
                    state = stateProvider(),
                    stepPrompt = stepPrompt,
                    somShotBase64 = somExecutorShot,
                    omitImage = omitImageThisStep,
                    currentStep = currentStep,
                    onThoughtDelta = onThoughtDelta,
                    onStatusNotice = onStatusNotice,
                    onStateChange = onStateChange
                )?.let { return ExecutorFetchOutcome(it, "API Failover") }
                if (attempt == 0 && sendRes.status in setOf("SEND_NOT_STARTED", "INPUT_NOT_FOUND", "INPUT_FILL_FAILED")) {
                    onStatusNotice("Переоткрываю Direct-чат Arena AI…")
                    ArenaWebBridge.openDirectChat(arenaWebView)
                    delay(600L)
                    ArenaWebBridge.awaitReady(arenaWebView, 15_000L)
                    ArenaWebBridge.ensureDirectClaudeHaikuHigh(arenaWebView)
                    forceSystemHeader = true
                    arenaFirstTurnSent = false
                    attempt++
                    continue
                }
                if (attempt == 1) {
                    return ExecutorFetchOutcome(
                        action = BrowserActionResponse(thought = errMsg, action = "wait_for", domIdleMs = 600),
                        usedSlotLabel = usedSlotLabel,
                        fatalError = errMsg
                    )
                }
                attempt++
                delay(700L)
                continue
            }

            arenaFirstTurnSent = true
            val arenaSnap = awaitArenaDone(
                webView = arenaWebView,
                beforeTurnCount = sendRes.beforeTurnCount,
                baselineLastText = sendRes.baselineLastText,
                promptPreview = sendRes.promptPreview,
                beforeCandidateCount = sendRes.beforeCandidateCount
            )
            poolController.releaseArenaSlot(ready = true)
            onStatusNotice(null)

            if (arenaSnap.status == "CHALLENGE_REQUIRED") {
                tryFallbackExecutorViaApi(
                    fallbackApiKey = fallbackApiKey,
                    state = stateProvider(),
                    stepPrompt = stepPrompt,
                    somShotBase64 = somExecutorShot,
                    omitImage = omitImageThisStep,
                    currentStep = currentStep,
                    onThoughtDelta = onThoughtDelta,
                    onStatusNotice = onStatusNotice,
                    onStateChange = onStateChange
                )?.let { return ExecutorFetchOutcome(it, "API Failover") }
                return ExecutorFetchOutcome(
                    action = BrowserActionResponse(thought = "Проверка Cloudflare", action = "wait_for", domIdleMs = 600),
                    usedSlotLabel = usedSlotLabel,
                    humanPauseReason = "Arena AI запросила проверку Cloudflare. Пройдите её во вкладке «Arena AI» и нажмите «Продолжить»."
                )
            }

            if (arenaSnap.status in setOf("BATTLE_SKIPPED", "RANDOM_BATTLE", "WRONG_MODEL")) {
                if (arenaBattleRecoveryRetries < 4) {
                    arenaBattleRecoveryRetries++
                    val recoveryLabel = when (arenaSnap.status) {
                        "BATTLE_SKIPPED" -> "Пропустил рандомный баттл Arena AI (Skip) — повторяю в Haiku High"
                        "RANDOM_BATTLE" -> "Обнаружен рандомный баттл Arena AI — нажимаю Skip и переключаюсь на Haiku High"
                        else -> "Arena AI ответила через «${arenaSnap.responderModel}» вместо Haiku High — переключаю"
                    }
                    onStatusNotice(recoveryLabel)
                    val cur = stateProvider()
                    onStateChange(
                        cur.copy(
                            liveActivityText = recoveryLabel,
                            stepLogs = cur.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "Arena",
                                summary = recoveryLabel,
                                url = snapshot.url,
                                slotTag = usedSlotLabel
                            )
                        )
                    )
                    ArenaWebBridge.stopGeneration(arenaWebView)
                    delay(350L)
                    val skippedNow = ArenaWebBridge.skipRandomBattleIfPresent(arenaWebView)
                    if (arenaSnap.status == "WRONG_MODEL" || (!skippedNow && arenaSnap.status == "RANDOM_BATTLE")) {
                        ArenaWebBridge.openDirectChat(arenaWebView)
                        delay(550L)
                        ArenaWebBridge.awaitReady(arenaWebView, 15_000L)
                        forceSystemHeader = true
                        arenaFirstTurnSent = false
                    }
                    ArenaWebBridge.ensureDirectClaudeHaikuHigh(arenaWebView)
                    continue
                }
                tryFallbackExecutorViaApi(
                    fallbackApiKey = fallbackApiKey,
                    state = stateProvider(),
                    stepPrompt = stepPrompt,
                    somShotBase64 = somExecutorShot,
                    omitImage = omitImageThisStep,
                    currentStep = currentStep,
                    onThoughtDelta = onThoughtDelta,
                    onStatusNotice = onStatusNotice,
                    onStateChange = onStateChange
                )?.let { return ExecutorFetchOutcome(it, "API Failover") }
                val exhaustionErr = if (arenaSnap.status == "WRONG_MODEL") {
                    "Arena AI переключилась на «${arenaSnap.responderModel}» вместо Claude Haiku High."
                } else {
                    "Arena AI продолжает открывать баттл вместо Direct-чата с Claude Haiku High."
                }
                return ExecutorFetchOutcome(
                    action = BrowserActionResponse(thought = exhaustionErr, action = "wait_for", domIdleMs = 600),
                    usedSlotLabel = usedSlotLabel,
                    fatalError = exhaustionErr
                )
            }

            val combinedArenaErr = listOfNotNull(
                arenaSnap.errorText,
                arenaSnap.answerText.takeIf { it.length < 260 && TaskAgentProtocol.isRateLimitError(it) }
            ).firstOrNull()
            if (combinedArenaErr != null && TaskAgentProtocol.isRateLimitError(combinedArenaErr) && rateLimitRetries < MAX_RATE_LIMIT_RETRIES) {
                rateLimitRetries++
                val waitSec = TaskAgentProtocol.parseRateLimitWaitSeconds(combinedArenaErr)
                val waited = runRateLimitCountdown(
                    seconds = waitSec,
                    reason = "Лимит Arena AI — жду",
                    initialState = stateProvider(),
                    onStateChange = onStateChange,
                    onStatusNotice = onStatusNotice
                )
                onStateChange(waited)
                continue
            }

            if (arenaSnap.answerText.isBlank()) {
                tryFallbackExecutorViaApi(
                    fallbackApiKey = fallbackApiKey,
                    state = stateProvider(),
                    stepPrompt = stepPrompt,
                    somShotBase64 = somExecutorShot,
                    omitImage = omitImageThisStep,
                    currentStep = currentStep,
                    onThoughtDelta = onThoughtDelta,
                    onStatusNotice = onStatusNotice,
                    onStateChange = onStateChange
                )?.let { return ExecutorFetchOutcome(it, "API Failover") }
                if (attempt == 0) {
                    onStatusNotice("Arena AI не начала ответ — переоткрываю Direct-чат…")
                    ArenaWebBridge.openDirectChat(arenaWebView)
                    delay(550L)
                    ArenaWebBridge.awaitReady(arenaWebView, 15_000L)
                    ArenaWebBridge.ensureDirectClaudeHaikuHigh(arenaWebView)
                    forceSystemHeader = true
                    arenaFirstTurnSent = false
                    attempt++
                    continue
                }
                val emptyErr = arenaSnap.errorText ?: "Arena AI (Haiku High) не ответила на запрос."
                return ExecutorFetchOutcome(
                    action = BrowserActionResponse(thought = emptyErr, action = "wait_for", domIdleMs = 600),
                    usedSlotLabel = usedSlotLabel,
                    fatalError = emptyErr
                )
            }

            val parsedAction = TaskAgentProtocol.parseBrowserAction(arenaSnap.answerText)
            if (parsedAction.action == "malformed_retry" && attempt == 0) {
                attempt++
                continue
            }
            if (parsedAction.thought.isNotBlank()) {
                onThoughtDelta("Шаг $currentStep (Haiku): ${parsedAction.thought}\n")
            }
            return ExecutorFetchOutcome(parsedAction, usedSlotLabel)
        }

        return ExecutorFetchOutcome(
            action = BrowserActionResponse(thought = "Ожидаю стабилизации страницы", action = "wait_for", domIdleMs = 600),
            usedSlotLabel = usedSlotLabel
        )
    }

    private suspend fun fetchPlaygroundSlotExecutorAction(
        profile: TaskEngineProfile,
        poolController: TaskPlaygroundPoolController,
        poolResetScope: CoroutineScope,
        browserController: TaskBrowserController,
        fallbackApiKey: String,
        currentStep: Int,
        snapshot: DomSnapshot,
        stepPrompt: String,
        somExecutorShot: String?,
        fullStepAttachments: List<ChatAttachment>,
        initialOmitImage: Boolean,
        stateProvider: () -> TaskAgentState,
        onStateChange: (TaskAgentState) -> Unit,
        onThoughtDelta: (String) -> Unit,
        onStatusNotice: (String?) -> Unit
    ): ExecutorFetchOutcome {
        var omitImageThisStep = initialOmitImage
        var safetyTriggered = false
        var rateLimitRetries = 0
        var attempt = 0
        var usedSlotLabel = executorDefaultSlotTag(profile)
        val execModelLabel = executorPlaygroundModelLabel(profile)
        val execThinking = executorThinkingLevel(profile)

        while (attempt <= 1) {
            onStatusNotice("Подключаю $execModelLabel · шаг $currentStep…")
            browserController.suspendDirectForPlayground()

            val activeSlot: TaskPoolSlot? = when (profile) {
                TaskEngineProfile.HYDROGEN_LIVE_THINKING -> poolController.acquireReadyLow1Slot(20_000L)
                TaskEngineProfile.HYDROGEN_HIGH_SOLO -> poolController.acquireNextReadyLowSlot(20_000L)
                TaskEngineProfile.HYDROGEN_ARENA_HAIKU -> null
            }

            if (activeSlot == null) {
                tryFallbackExecutorViaApi(
                    fallbackApiKey = fallbackApiKey,
                    state = stateProvider(),
                    stepPrompt = stepPrompt,
                    somShotBase64 = somExecutorShot,
                    omitImage = omitImageThisStep,
                    currentStep = currentStep,
                    onThoughtDelta = onThoughtDelta,
                    onStatusNotice = onStatusNotice,
                    onStateChange = onStateChange
                )?.let { return ExecutorFetchOutcome(it, "API Failover", safetyTriggered) }
                val poolSnap = poolController.poolState.value
                val errMsg = if (poolSnap.needsLoginFor(profile)) {
                    "Требуется вход в аккаунт Google в AI Studio (Web)."
                } else {
                    "Окно исполнителя (${profile.badge}) не успело загрузиться."
                }
                return ExecutorFetchOutcome(
                    action = BrowserActionResponse(thought = errMsg, action = "wait_for", domIdleMs = 600),
                    usedSlotLabel = usedSlotLabel,
                    triggeredSafetyTextOnly = safetyTriggered,
                    fatalError = errMsg
                )
            }

            usedSlotLabel = executorSlotTag(profile, activeSlot)
            val execController = poolController.controllerFor(activeSlot)
            val activityMsg = "$usedSlotLabel ($execModelLabel ${execThinking.shortLabel}) анализирует сайт…"
            onStatusNotice(activityMsg)
            onStateChange(stateProvider().copy(liveActivityText = activityMsg))

            val promptForAttempt = when {
                attempt == 0 -> stepPrompt
                omitImageThisStep -> "$stepPrompt\n\nВАЖНО: скриншот отключён политикой безопасности, ориентируйся по DOM-элементам и тексту страницы. Верни строго ОДИН JSON!"
                else -> "$stepPrompt\n\nВАЖНО: предыдущий ответ был неполным или со сбоем. Верни строго ОДИН валидный JSON!"
            }
            val attemptAttachments = if (omitImageThisStep) emptyList() else fullStepAttachments

            val execSend = execController.sendPromptToPlayground(
                PlaygroundSendConfig(
                    promptText = promptForAttempt,
                    attachments = attemptAttachments,
                    modelLabel = execModelLabel,
                    thinkingLevel = execThinking,
                    systemInstruction = TaskAgentProtocol.EXECUTOR_SYSTEM_INSTRUCTION,
                    structuredOutputEnabled = true,
                    structuredOutputSchemaJson = TaskAgentProtocol.EXECUTOR_ACTION_SCHEMA_JSON,
                    useNativeStructuredOutputUi = false,
                    temporaryChat = true
                )
            )
            if (!execSend.sent) {
                releaseSlotAfterStep(activeSlot, poolController, poolResetScope)
                val errMsg = execSend.message ?: "Не удалось отправить шаг в $usedSlotLabel."
                if (TaskAgentProtocol.isRateLimitError(errMsg) && rateLimitRetries < MAX_RATE_LIMIT_RETRIES) {
                    rateLimitRetries++
                    val waitSec = TaskAgentProtocol.parseRateLimitWaitSeconds(errMsg)
                    val waited = runRateLimitCountdown(
                        seconds = waitSec,
                        reason = "Лимит запросов в $usedSlotLabel — пауза",
                        initialState = stateProvider(),
                        onStateChange = onStateChange,
                        onStatusNotice = onStatusNotice
                    )
                    onStateChange(waited)
                    continue
                }
                tryFallbackExecutorViaApi(
                    fallbackApiKey = fallbackApiKey,
                    state = stateProvider(),
                    stepPrompt = stepPrompt,
                    somShotBase64 = somExecutorShot,
                    omitImage = omitImageThisStep,
                    currentStep = currentStep,
                    onThoughtDelta = onThoughtDelta,
                    onStatusNotice = onStatusNotice,
                    onStateChange = onStateChange
                )?.let { return ExecutorFetchOutcome(it, "API Failover", safetyTriggered) }
                if (attempt == 1) {
                    return ExecutorFetchOutcome(
                        action = BrowserActionResponse(thought = errMsg, action = "wait_for", domIdleMs = 600),
                        usedSlotLabel = usedSlotLabel,
                        triggeredSafetyTextOnly = safetyTriggered,
                        fatalError = errMsg
                    )
                }
                attempt++
                delay(700L)
                continue
            }

            val execSnap = awaitPlaygroundDone(
                controller = execController,
                beforeTurnCount = execSend.beforeTurnCount,
                thoughtPrefix = "Шаг $currentStep ($usedSlotLabel): ",
                onThoughtDelta = onThoughtDelta
            )
            releaseSlotAfterStep(activeSlot, poolController, poolResetScope)
            onStatusNotice(null)

            if (execSnap.status == "LOGIN_REQUIRED") {
                tryFallbackExecutorViaApi(
                    fallbackApiKey = fallbackApiKey,
                    state = stateProvider(),
                    stepPrompt = stepPrompt,
                    somShotBase64 = somExecutorShot,
                    omitImage = omitImageThisStep,
                    currentStep = currentStep,
                    onThoughtDelta = onThoughtDelta,
                    onStatusNotice = onStatusNotice,
                    onStateChange = onStateChange
                )?.let { return ExecutorFetchOutcome(it, "API Failover", safetyTriggered) }
                return ExecutorFetchOutcome(
                    action = BrowserActionResponse(thought = "Требуется вход", action = "wait_for", domIdleMs = 600),
                    usedSlotLabel = usedSlotLabel,
                    triggeredSafetyTextOnly = safetyTriggered,
                    fatalError = "Требуется вход в аккаунт Google в AI Studio (Web)."
                )
            }

            if (TaskAgentProtocol.isImageSafetyPolicyError(execSnap.errorText) && !omitImageThisStep) {
                omitImageThisStep = true
                safetyTriggered = true
                onStatusNotice("Скриншот отклонён политикой безопасности — повторяю шаг по DOM…")
                val cur = stateProvider()
                onStateChange(
                    cur.copy(
                        stepLogs = cur.stepLogs + TaskStepLog(
                            stepNumber = currentStep,
                            actor = "Защита",
                            summary = "Скриншот отклонён политикой безопасности — переключился на DOM-анализ",
                            url = snapshot.url,
                            slotTag = usedSlotLabel
                        )
                    )
                )
                delay(500L)
                continue
            }

            val combinedErr = listOfNotNull(
                execSnap.errorText,
                execSnap.answerText.takeIf { it.length < 260 && TaskAgentProtocol.isRateLimitError(it) }
            ).firstOrNull()
            if (combinedErr != null && TaskAgentProtocol.isRateLimitError(combinedErr)) {
                if (rateLimitRetries < MAX_RATE_LIMIT_RETRIES) {
                    rateLimitRetries++
                    val waitSec = TaskAgentProtocol.parseRateLimitWaitSeconds(combinedErr)
                    val waited = runRateLimitCountdown(
                        seconds = waitSec,
                        reason = "Лимит запросов ($usedSlotLabel) — жду",
                        initialState = stateProvider(),
                        onStateChange = onStateChange,
                        onStatusNotice = onStatusNotice
                    )
                    onStateChange(waited)
                    continue
                }
                tryFallbackExecutorViaApi(
                    fallbackApiKey = fallbackApiKey,
                    state = stateProvider(),
                    stepPrompt = stepPrompt,
                    somShotBase64 = somExecutorShot,
                    omitImage = omitImageThisStep,
                    currentStep = currentStep,
                    onThoughtDelta = onThoughtDelta,
                    onStatusNotice = onStatusNotice,
                    onStateChange = onStateChange
                )?.let { return ExecutorFetchOutcome(it, "API Failover", safetyTriggered) }
            }

            if (execSnap.errorText != null && execSnap.answerText.isBlank()) {
                if (attempt == 0) {
                    attempt++
                    delay(700L)
                    continue
                }
                tryFallbackExecutorViaApi(
                    fallbackApiKey = fallbackApiKey,
                    state = stateProvider(),
                    stepPrompt = stepPrompt,
                    somShotBase64 = somExecutorShot,
                    omitImage = omitImageThisStep,
                    currentStep = currentStep,
                    onThoughtDelta = onThoughtDelta,
                    onStatusNotice = onStatusNotice,
                    onStateChange = onStateChange
                )?.let { return ExecutorFetchOutcome(it, "API Failover", safetyTriggered) }
                return ExecutorFetchOutcome(
                    action = BrowserActionResponse(thought = execSnap.errorText, action = "wait_for", domIdleMs = 600),
                    usedSlotLabel = usedSlotLabel,
                    triggeredSafetyTextOnly = safetyTriggered,
                    fatalError = execSnap.errorText
                )
            }

            val parsedAction = TaskAgentProtocol.parseBrowserAction(execSnap.answerText, execSnap.thoughtText)
            if (parsedAction.action == "malformed_retry" && attempt == 0) {
                attempt++
                continue
            }
            val execThought = parsedAction.thought.ifBlank { execSnap.thoughtText }
            if (execThought.isNotBlank() && execSnap.thoughtText.isBlank()) {
                onThoughtDelta("Шаг $currentStep ($usedSlotLabel): $execThought\n")
            }
            return ExecutorFetchOutcome(parsedAction, usedSlotLabel, safetyTriggered)
        }

        return ExecutorFetchOutcome(
            action = BrowserActionResponse(thought = "Ожидаю стабилизации страницы", action = "wait_for", domIdleMs = 600),
            usedSlotLabel = usedSlotLabel,
            triggeredSafetyTextOnly = safetyTriggered
        )
    }

    private sealed class OrchestratorPlanOutcome {
        data class Success(
            val plan: CommanderPlanResponse,
            val savedChatUrl: String?
        ) : OrchestratorPlanOutcome()
        data class NeedHuman(val reason: String) : OrchestratorPlanOutcome()
        data class Failure(val message: String) : OrchestratorPlanOutcome()
    }

    private suspend fun executeOrchestratorPlan(
        profile: TaskEngineProfile,
        planPrompt: String,
        attachments: List<ChatAttachment>,
        poolController: TaskPlaygroundPoolController,
        browserController: TaskBrowserController,
        stateProvider: () -> TaskAgentState,
        onStateChange: (TaskAgentState) -> Unit,
        onThoughtDelta: (String) -> Unit,
        onStatusNotice: (String?) -> Unit
    ): OrchestratorPlanOutcome {
        // All 3 modes plan via 4 Hydrogen High in Playground Main window
        browserController.suspendDirectForPlayground()
        val plannerReady = poolController.ensureMainReadyForPlanning(20_000L)
        if (plannerReady.status == PlaygroundStatus.LOGIN_REQUIRED) {
            return OrchestratorPlanOutcome.Failure("Нужен вход в Google AI Studio, чтобы запускать режим «Задача».")
        }
        if (plannerReady.status != PlaygroundStatus.READY) {
            poolController.releaseMainSlot(ready = false)
            return OrchestratorPlanOutcome.Failure("Основное окно AI Studio ещё не готово (${plannerReady.status}).")
        }

        val state = stateProvider()
        val modelLabel = orchestratorPlaygroundModelLabel(profile)
        val thinkLevel = orchestratorThinkingLevel(profile, state.commanderThinking)

        var planSnap = PlaygroundPollSnapshot()
        var planSendSuccess = false
        var planAttachments = attachments
        var rateAttempt = 0
        var planAttempt = 0

        while (planAttempt <= 1) {
            val promptForAttempt = if (planAttempt == 0) {
                planPrompt
            } else {
                "$planPrompt\n\nОтветь строго одним JSON-объектом (1-й этап)."
            }
            val planSend = poolController.mainController.sendPromptToPlayground(
                PlaygroundSendConfig(
                    promptText = promptForAttempt,
                    attachments = planAttachments,
                    modelLabel = modelLabel,
                    thinkingLevel = thinkLevel,
                    systemInstruction = TaskAgentProtocol.COMMANDER_SYSTEM_INSTRUCTION,
                    structuredOutputEnabled = true,
                    structuredOutputSchemaJson = TaskAgentProtocol.COMMANDER_PLAN_SCHEMA_JSON,
                    useNativeStructuredOutputUi = false,
                    temporaryChat = false
                )
            )
            if (!planSend.sent) {
                val msg = planSend.message ?: "Основное окно Playground не смогло отправить запрос планирования."
                if (TaskAgentProtocol.isRateLimitError(msg) && rateAttempt < MAX_RATE_LIMIT_RETRIES) {
                    rateAttempt++
                    val waited = runRateLimitCountdown(
                        seconds = TaskAgentProtocol.parseRateLimitWaitSeconds(msg),
                        reason = "Лимит запросов при планировании — жду",
                        initialState = stateProvider(),
                        onStateChange = onStateChange,
                        onStatusNotice = onStatusNotice
                    )
                    onStateChange(waited)
                    continue
                }
                if (planAttempt == 1) {
                    poolController.releaseMainSlot(ready = true)
                    return OrchestratorPlanOutcome.Failure(msg)
                }
                planAttempt++
                delay(800L)
                continue
            }

            planSnap = awaitPlaygroundDone(
                controller = poolController.mainController,
                beforeTurnCount = planSend.beforeTurnCount,
                thoughtPrefix = "План (${orchestratorSlotTag(profile)} · ${thinkLevel.label}): ",
                onThoughtDelta = onThoughtDelta
            )
            planSendSuccess = true
            if (planSnap.status == "LOGIN_REQUIRED") break

            val rateMsg = listOfNotNull(
                planSnap.errorText,
                planSnap.answerText.takeIf { it.length < 280 && TaskAgentProtocol.isRateLimitError(it) }
            ).firstOrNull { TaskAgentProtocol.isRateLimitError(it) }
            if (rateMsg != null && rateAttempt < MAX_RATE_LIMIT_RETRIES) {
                rateAttempt++
                val waited = runRateLimitCountdown(
                    seconds = TaskAgentProtocol.parseRateLimitWaitSeconds(rateMsg),
                    reason = "Лимит AI Studio — жду",
                    initialState = stateProvider(),
                    onStateChange = onStateChange,
                    onStatusNotice = onStatusNotice
                )
                onStateChange(waited)
                poolController.mainController.openNewPlaygroundChat(temporary = false)
                delay(800L)
                continue
            }

            if (TaskAgentProtocol.isImageSafetyPolicyError(planSnap.errorText) && planAttempt == 0) {
                onStatusNotice("Изображение отклонено политикой безопасности — планирую по тексту…")
                poolController.mainController.clearPlaygroundComposerAttachments()
                planAttachments = emptyList()
                poolController.mainController.openNewPlaygroundChat(temporary = false)
                planAttempt++
                delay(800L)
                continue
            }
            val transientErr = planSnap.errorText?.contains("internal", ignoreCase = true) == true ||
                (planSnap.answerText.isBlank() && planSnap.errorText != null)
            if (!transientErr || planAttempt == 1) break
            onStatusNotice("Повтор планирования после временного сбоя AI Studio…")
            poolController.mainController.openNewPlaygroundChat(temporary = false)
            planAttempt++
            delay(900L)
        }
        poolController.releaseMainSlot(ready = true)

        if (planSnap.status == "LOGIN_REQUIRED") {
            return OrchestratorPlanOutcome.Failure("Требуется вход в аккаунт Google в AI Studio (Web).")
        }
        if (!planSendSuccess || (planSnap.errorText != null && planSnap.answerText.isBlank())) {
            return OrchestratorPlanOutcome.Failure(planSnap.errorText ?: "Не удалось получить план от оркестратора.")
        }

        val savedUrl = poolController.mainController.waitForSavedPlaygroundChatUrl(1_200L)
            .ifBlank { planSnap.chatUrl }
            .ifBlank {
                PlaygroundWebBridge.buildChatUrl(
                    temporary = false,
                    authUser = poolController.preferredGoogleAuthUser
                )
            }
        return OrchestratorPlanOutcome.Success(
            plan = TaskAgentProtocol.parseCommanderPlan(planSnap.answerText, planSnap.thoughtText),
            savedChatUrl = savedUrl
        )
    }

    private suspend fun synthesizeDirectNoBrowserAnswerPlayground(
        profile: TaskEngineProfile,
        poolController: TaskPlaygroundPoolController,
        state: TaskAgentState,
        onThoughtDelta: (String) -> Unit
    ): String? {
        val modelLabel = orchestratorPlaygroundModelLabel(profile)
        val thinkLevel = orchestratorThinkingLevel(profile, state.commanderThinking)
        val sendRes = poolController.mainController.sendPromptToPlayground(
            PlaygroundSendConfig(
                promptText = state.goal,
                attachments = emptyList(),
                modelLabel = modelLabel,
                thinkingLevel = thinkLevel,
                systemInstruction = "Отвечай пользователю понятно и сразу по делу на русском языке (без JSON).",
                structuredOutputEnabled = false,
                useNativeStructuredOutputUi = false,
                temporaryChat = false
            )
        )
        if (!sendRes.sent) return null
        val snap = awaitPlaygroundDone(
            controller = poolController.mainController,
            beforeTurnCount = sendRes.beforeTurnCount,
            thoughtPrefix = "",
            onThoughtDelta = onThoughtDelta
        )
        poolController.releaseMainSlot(ready = true)
        return snap.answerText.trim().takeIf { it.isNotBlank() && !TaskAgentProtocol.looksLikeRawJson(it) }
    }

    private suspend fun runPlaygroundOrArenaReview(
        profile: TaskEngineProfile,
        poolController: TaskPlaygroundPoolController,
        promptText: String,
        state: TaskAgentState,
        snapshot: DomSnapshot,
        screenshotBase64: String?,
        fallbackSummary: String,
        thoughtPrefix: String,
        stateProvider: () -> TaskAgentState,
        onStateChange: (TaskAgentState) -> Unit,
        onThoughtDelta: (String) -> Unit,
        onStatusNotice: (String?) -> Unit
    ): ReviewDecision {
        // Main Playground review (4 Hydrogen High in all 3 modes)
        val modelLabel = orchestratorPlaygroundModelLabel(profile)
        val thinkLevel = orchestratorThinkingLevel(profile, state.commanderThinking)
        onStatusNotice("Передаю данные в открытый чат ${orchestratorSlotTag(profile)} (${thinkLevel.label})…")
        val ready = poolController.ensureMainReadyForReview(state.plannerChatUrl, 16_000L)
        if (ready.status == PlaygroundStatus.LOGIN_REQUIRED) {
            poolController.releaseMainSlot(ready = false)
            return ReviewDecision.Error("Требуется вход в аккаунт Google в AI Studio (Web).")
        }
        if (ready.status != PlaygroundStatus.READY) {
            poolController.releaseMainSlot(ready = false)
            return ReviewDecision.Complete(buildFallbackSummary(state, snapshot, fallbackSummary))
        }

        val fullFinalAttachments = if (!screenshotBase64.isNullOrBlank()) {
            listOf(
                ChatAttachment(
                    fileName = "site_review_result.jpg",
                    mimeType = "image/jpeg",
                    base64Data = screenshotBase64,
                    isImage = true
                )
            )
        } else {
            emptyList()
        }

        var reviewSnap = PlaygroundPollSnapshot()
        var reviewSent = false
        var omitReviewImage = fullFinalAttachments.isEmpty()
        var rateAttempt = 0
        var attempt = 0

        while (attempt <= 1) {
            val promptForAttempt = if (attempt == 0) {
                promptText
            } else {
                "$promptText\n\nВАЖНО: ответь одним валидным JSON со статусом complete / continue / need_human и понятным текстом в finalAnswer."
            }
            val reviewSend = poolController.mainController.sendPromptToPlayground(
                PlaygroundSendConfig(
                    promptText = promptForAttempt,
                    attachments = if (omitReviewImage) emptyList() else fullFinalAttachments,
                    modelLabel = modelLabel,
                    thinkingLevel = thinkLevel,
                    systemInstruction = TaskAgentProtocol.COMMANDER_SYSTEM_INSTRUCTION,
                    structuredOutputEnabled = true,
                    structuredOutputSchemaJson = TaskAgentProtocol.COMMANDER_REVIEW_SCHEMA_JSON,
                    useNativeStructuredOutputUi = false,
                    temporaryChat = false
                )
            )
            if (!reviewSend.sent) {
                val msg = reviewSend.message ?: ""
                if (TaskAgentProtocol.isRateLimitError(msg) && rateAttempt < MAX_RATE_LIMIT_RETRIES) {
                    rateAttempt++
                    val waited = runRateLimitCountdown(
                        seconds = TaskAgentProtocol.parseRateLimitWaitSeconds(msg),
                        reason = "Лимит AI Studio при проверке — жду",
                        initialState = stateProvider(),
                        onStateChange = onStateChange,
                        onStatusNotice = onStatusNotice
                    )
                    onStateChange(waited)
                    continue
                }
                if (attempt == 1) {
                    poolController.releaseMainSlot(ready = true)
                    return ReviewDecision.Complete(buildFallbackSummary(state, snapshot, fallbackSummary))
                }
                attempt++
                delay(700L)
                continue
            }

            reviewSnap = awaitPlaygroundDone(
                controller = poolController.mainController,
                beforeTurnCount = reviewSend.beforeTurnCount,
                thoughtPrefix = thoughtPrefix,
                onThoughtDelta = onThoughtDelta
            )
            reviewSent = true
            if (reviewSnap.status == "LOGIN_REQUIRED") break

            val rateMsg = listOfNotNull(
                reviewSnap.errorText,
                reviewSnap.answerText.takeIf { it.length < 280 && TaskAgentProtocol.isRateLimitError(it) }
            ).firstOrNull { TaskAgentProtocol.isRateLimitError(it) }
            if (rateMsg != null && rateAttempt < MAX_RATE_LIMIT_RETRIES) {
                rateAttempt++
                val waited = runRateLimitCountdown(
                    seconds = TaskAgentProtocol.parseRateLimitWaitSeconds(rateMsg),
                    reason = "Лимит AI Studio — жду",
                    initialState = stateProvider(),
                    onStateChange = onStateChange,
                    onStatusNotice = onStatusNotice
                )
                onStateChange(waited)
                continue
            }

            if (TaskAgentProtocol.isImageSafetyPolicyError(reviewSnap.errorText) && !omitReviewImage) {
                omitReviewImage = true
                onStatusNotice("Скриншот отклонён политикой безопасности — проверяю результат по тексту…")
                poolController.mainController.clearPlaygroundComposerAttachments()
                attempt++
                delay(650L)
                continue
            }
            val transientErr = reviewSnap.errorText?.contains("internal", ignoreCase = true) == true ||
                (reviewSnap.answerText.isBlank() && reviewSnap.errorText != null)
            if (!transientErr || attempt == 1) break
            onStatusNotice("Повтор проверки результата в Main…")
            attempt++
            delay(850L)
        }

        if (!reviewSent) {
            poolController.releaseMainSlot(ready = true)
            onStatusNotice(null)
            return ReviewDecision.Complete(buildFallbackSummary(state, snapshot, fallbackSummary))
        }

        if (reviewSnap.errorText != null && reviewSnap.answerText.isBlank()) {
            poolController.releaseMainSlot(ready = true)
            onStatusNotice(null)
            return ReviewDecision.Error(reviewSnap.errorText)
        }

        val review = TaskAgentProtocol.parseCommanderReview(reviewSnap.answerText, reviewSnap.thoughtText)
        val decision = when {
            review.status == "need_human" -> ReviewDecision.NeedHuman(
                reason = review.reason ?: "Требуется ручной вход или подтверждение на сайте.",
                extractedFacts = review.extractedFacts
            )
            review.status == "continue" -> ReviewDecision.Continue(
                nextSubgoal = review.nextSubgoal?.takeIf { it.isNotBlank() }
                    ?: "Перейти к цели задачи на целевом сайте и собрать данные",
                selfPlan = review.selfPlan,
                extractedFacts = review.extractedFacts
            )
            else -> {
                val cleanFinal = review.finalAnswer
                    ?.takeIf { it.isNotBlank() && !TaskAgentProtocol.looksLikeRawJson(it) }
                    ?: synthesizePlainTextFinalAnswerPlayground(
                        poolController = poolController,
                        profile = profile,
                        state = state,
                        snapshot = snapshot,
                        executorSummary = fallbackSummary,
                        screenshotBase64 = if (omitReviewImage) null else screenshotBase64,
                        onThoughtDelta = onThoughtDelta
                    )
                    ?: buildFallbackSummary(state, snapshot, fallbackSummary)
                ReviewDecision.Complete(
                    finalAnswer = cleanFinal,
                    extractedFacts = review.extractedFacts
                )
            }
        }
        poolController.releaseMainSlot(ready = true)
        onStatusNotice(null)
        return decision
    }

    private suspend fun synthesizePlainTextFinalAnswerPlayground(
        poolController: TaskPlaygroundPoolController,
        profile: TaskEngineProfile,
        state: TaskAgentState,
        snapshot: DomSnapshot,
        executorSummary: String,
        screenshotBase64: String?,
        onThoughtDelta: (String) -> Unit
    ): String? {
        val summaryPrompt = """
Задача пользователя: ${state.goal}
Открытая страница: ${snapshot.url} (${snapshot.title})
Собранная информация: $executorSummary
Видимый текст:
${snapshot.visibleText.take(2400)}

Напиши подробный, понятный итоговый ответ пользователю на русском языке (обычным текстом / Markdown, БЕЗ JSON и технических полей).
        """.trimIndent()
        val atts = if (!screenshotBase64.isNullOrBlank()) {
            listOf(
                ChatAttachment(
                    fileName = "final_summary.jpg",
                    mimeType = "image/jpeg",
                    base64Data = screenshotBase64,
                    isImage = true
                )
            )
        } else {
            emptyList()
        }
        val modelLabel = orchestratorPlaygroundModelLabel(profile)
        val thinkLevel = orchestratorThinkingLevel(profile, state.commanderThinking)
        var sendRes = poolController.mainController.sendPromptToPlayground(
            PlaygroundSendConfig(
                promptText = summaryPrompt,
                attachments = atts,
                modelLabel = modelLabel,
                thinkingLevel = thinkLevel,
                systemInstruction = "Отвечай пользователю понятно и подробно на русском языке, без JSON.",
                structuredOutputEnabled = false,
                useNativeStructuredOutputUi = false,
                temporaryChat = false
            )
        )
        if (!sendRes.sent) return null
        var snap = awaitPlaygroundDone(
            controller = poolController.mainController,
            beforeTurnCount = sendRes.beforeTurnCount,
            thoughtPrefix = "",
            onThoughtDelta = onThoughtDelta
        )
        if (TaskAgentProtocol.isImageSafetyPolicyError(snap.errorText) && atts.isNotEmpty()) {
            poolController.mainController.clearPlaygroundComposerAttachments()
            sendRes = poolController.mainController.sendPromptToPlayground(
                PlaygroundSendConfig(
                    promptText = summaryPrompt,
                    attachments = emptyList(),
                    modelLabel = modelLabel,
                    thinkingLevel = thinkLevel,
                    systemInstruction = "Отвечай пользователю понятно и подробно на русском языке, без JSON.",
                    structuredOutputEnabled = false,
                    useNativeStructuredOutputUi = false,
                    temporaryChat = false
                )
            )
            if (sendRes.sent) {
                snap = awaitPlaygroundDone(
                    controller = poolController.mainController,
                    beforeTurnCount = sendRes.beforeTurnCount,
                    thoughtPrefix = "",
                    onThoughtDelta = onThoughtDelta
                )
            }
        }
        return snap.answerText
            .trim()
            .takeIf { it.isNotBlank() && !TaskAgentProtocol.looksLikeRawJson(it) }
    }

    private suspend fun runRateLimitCountdown(
        seconds: Int,
        reason: String,
        initialState: TaskAgentState,
        onStateChange: (TaskAgentState) -> Unit,
        onStatusNotice: (String?) -> Unit
    ): TaskAgentState {
        val total = seconds.coerceIn(3, 90)
        var cur = initialState
        for (rem in total downTo 1) {
            val msg = "$reason · ${rem} сек."
            cur = cur.copy(
                rateLimitCooldownSeconds = rem,
                liveActivityText = msg,
                lastActionSummary = msg
            )
            onStateChange(cur)
            onStatusNotice(msg)
            delay(1000L)
        }
        val finished = cur.copy(
            rateLimitCooldownSeconds = null,
            liveActivityText = "Пауза после лимита завершена — повторяю запрос…"
        )
        onStatusNotice(null)
        onStateChange(finished)
        return finished
    }

    private suspend fun executeLiveTimer(
        seconds: Int,
        reason: String?,
        initialState: TaskAgentState,
        currentStep: Int,
        slotTag: String?,
        browserController: TaskBrowserController,
        onStateChange: (TaskAgentState) -> Unit,
        onStatusNotice: (String?) -> Unit
    ): Pair<TaskAgentState, String> {
        val total = seconds.coerceIn(1, 120)
        val cleanLabel = reason?.trim()?.takeIf { it.isNotBlank() }?.take(120)
            ?: "Ожидание перед продолжением"
        var cur = initialState
        for (rem in total downTo 1) {
            cur = cur.copy(
                timerRemainingSeconds = rem,
                timerTotalSeconds = total,
                timerLabel = cleanLabel,
                liveActivityText = "Таймер: $rem сек. ($cleanLabel)",
                lastActionSummary = "Таймер: $rem сек."
            )
            onStateChange(cur)
            onStatusNotice("Таймер: $rem сек. — $cleanLabel")
            delay(1000L)
        }
        browserController.triggerLivePreviewCapture(force = true)
        delay(200L)
        val afterSnap = browserController.extractDomSnapshot()
        val afterShot = browserController.captureScreenshotBase64()
        val finishedMsg = "Таймер (${total} сек) завершён — продолжаю: $cleanLabel"
        val updated = cur.copy(
            timerRemainingSeconds = null,
            timerTotalSeconds = null,
            timerLabel = null,
            currentUrl = afterSnap.url.ifBlank { cur.currentUrl },
            pageTitle = afterSnap.title.ifBlank { cur.pageTitle },
            latestScreenshotBase64 = afterShot ?: cur.latestScreenshotBase64,
            liveActivityText = finishedMsg,
            lastActionSummary = finishedMsg,
            stepLogs = cur.stepLogs + TaskStepLog(
                stepNumber = currentStep,
                actor = "Таймер",
                summary = finishedMsg,
                url = afterSnap.url,
                slotTag = slotTag
            )
        )
        onStatusNotice(null)
        onStateChange(updated)
        return updated to finishedMsg
    }

    private suspend fun tryFallbackExecutorViaApi(
        fallbackApiKey: String,
        state: TaskAgentState,
        stepPrompt: String,
        somShotBase64: String?,
        omitImage: Boolean,
        currentStep: Int,
        onThoughtDelta: (String) -> Unit,
        onStatusNotice: (String?) -> Unit,
        onStateChange: (TaskAgentState) -> Unit
    ): BrowserActionResponse? {
        if (fallbackApiKey.isBlank()) return null
        onStatusNotice("Переключаю шаг #$currentStep на резервный API…")
        val res = callApiWithRateLimitRetry(
            apiKey = fallbackApiKey,
            modelId = resolveApiExecutorModelId(state),
            promptText = stepPrompt,
            systemInstruction = TaskAgentProtocol.EXECUTOR_SYSTEM_INSTRUCTION,
            thinkingLevel = state.executorThinking,
            screenshotJpegBase64 = if (omitImage) null else somShotBase64,
            includeThoughts = true,
            expectJson = true,
            responseSchemaJson = TaskAgentProtocol.EXECUTOR_ACTION_SCHEMA_JSON,
            stateProvider = { state },
            onStateChange = onStateChange,
            onStatusNotice = onStatusNotice
        )
        if (res is StructuredStepResult.Success) {
            onStatusNotice(null)
            val parsed = TaskAgentProtocol.parseBrowserAction(res.text, res.thoughtText)
            if (parsed.action != "malformed_retry") {
                val thoughtSnippet = parsed.thought.ifBlank { res.thoughtText }
                if (thoughtSnippet.isNotBlank()) {
                    onThoughtDelta("Шаг $currentStep (API Failover): $thoughtSnippet\n")
                }
                return parsed
            }
        }
        return null
    }

    private fun emitCheckpoint(
        state: TaskAgentState,
        onCheckpoint: ((TaskAgentState) -> Unit)?
    ) {
        onCheckpoint?.invoke(state)
    }

    private suspend fun awaitBrowserMount(browserController: TaskBrowserController): Boolean {
        var mountWait = 0
        while (!browserController.hasAttachedWebView() && mountWait < 14) {
            delay(250L)
            mountWait++
        }
        return browserController.hasAttachedWebView()
    }

    private fun resolveApiExecutorModelId(state: TaskAgentState): String =
        if (state.executorModelId == "claude-haiku-high") {
            "gemini-4-hydrogen"
        } else {
            state.executorModelId
        }

    private fun releaseSlotAfterStep(
        slot: TaskPoolSlot,
        poolController: TaskPlaygroundPoolController,
        poolResetScope: CoroutineScope
    ) {
        poolController.releaseAndResetLowSlot(slot, poolResetScope)
    }

    private fun orchestratorLabel(profile: TaskEngineProfile, state: TaskAgentState): String =
        "4 Hydrogen (${state.commanderThinking.label})"

    private fun orchestratorSlotTag(profile: TaskEngineProfile): String = "Main"

    private fun orchestratorPlaygroundModelLabel(profile: TaskEngineProfile): String = "4 Hydrogen"

    private fun orchestratorThinkingLevel(
        profile: TaskEngineProfile,
        requested: ThinkingLevel
    ): ThinkingLevel = if (requested == ThinkingLevel.XHIGH) ThinkingLevel.XHIGH else ThinkingLevel.HIGH

    private fun executorModelDisplay(profile: TaskEngineProfile): String = when (profile) {
        TaskEngineProfile.HYDROGEN_ARENA_HAIKU -> "Haiku High"
        TaskEngineProfile.HYDROGEN_LIVE_THINKING -> "3.8 Live Extended"
        TaskEngineProfile.HYDROGEN_HIGH_SOLO -> "4 Hydrogen High"
    }

    private fun executorPlaygroundModelLabel(profile: TaskEngineProfile): String = when (profile) {
        TaskEngineProfile.HYDROGEN_ARENA_HAIKU -> "4 Hydrogen"
        TaskEngineProfile.HYDROGEN_LIVE_THINKING -> "3.8 Live Thinking"
        TaskEngineProfile.HYDROGEN_HIGH_SOLO -> "4 Hydrogen"
    }

    private fun executorThinkingLevel(profile: TaskEngineProfile): ThinkingLevel = ThinkingLevel.HIGH

    private fun executorDefaultSlotTag(profile: TaskEngineProfile): String = when (profile) {
        TaskEngineProfile.HYDROGEN_ARENA_HAIKU -> TaskPoolSlot.ARENA.label
        TaskEngineProfile.HYDROGEN_LIVE_THINKING -> "Live Ex"
        TaskEngineProfile.HYDROGEN_HIGH_SOLO -> "Hydrogen-1"
    }

    private fun executorSlotTag(profile: TaskEngineProfile, slot: TaskPoolSlot): String = when (profile) {
        TaskEngineProfile.HYDROGEN_ARENA_HAIKU -> TaskPoolSlot.ARENA.label
        TaskEngineProfile.HYDROGEN_LIVE_THINKING -> "Live Ex"
        TaskEngineProfile.HYDROGEN_HIGH_SOLO -> if (slot == TaskPoolSlot.LOW_2) "Hydrogen-2" else "Hydrogen-1"
    }

    private fun shortHost(rawUrl: String): String {
        val cleaned = rawUrl.removePrefix("https://").removePrefix("http://").removePrefix("www.")
        return cleaned.substringBefore('/').take(40).ifBlank { "страницу" }
    }

    private fun describeBrowserAction(action: BrowserActionResponse, snapshot: DomSnapshot): String {
        val targetLabel = action.elementId
            ?.let { id -> snapshot.elements.firstOrNull { it.id == id }?.label }
            ?.takeIf { it.isNotBlank() }
            ?.take(36)
        return when (action.action) {
            "navigate" -> "Открывает ${shortHost(action.url.orEmpty())}"
            "click" -> if (targetLabel != null) "Нажимает «$targetLabel»" else "Нажимает элемент на странице"
            "type" -> "Вводит текст${if (targetLabel != null) " в «$targetLabel»" else ""}…"
            "wait_for" -> when {
                !action.text.isNullOrBlank() -> "Ждёт «${action.text.take(28)}»…"
                !action.selector.isNullOrBlank() -> "Ждёт элемент на странице…"
                !action.urlContains.isNullOrBlank() -> "Ждёт перехода (${action.urlContains.take(24)})…"
                else -> "Ждёт стабилизации страницы…"
            }
            "scroll" -> "Прокручивает страницу (${action.direction})"
            "scroll_top" -> "Прокручивает в начало страницы"
            "scroll_bottom" -> "Прокручивает в конец страницы"
            "press_key" -> "Нажимает клавишу ${action.text.orEmpty()}"
            "refresh" -> "Обновляет страницу"
            "back" -> "Возвращается назад в браузере"
            "wait" -> "Ожидает загрузки страницы (${action.seconds} сек)"
            "switch_route" -> "Меняет маршрут сети (${action.direction})"
            else -> "Выполняет действие в браузере…"
        }
    }

    private fun formatActionCoordinatesBadge(
        action: BrowserActionResponse,
        snapshot: DomSnapshot
    ): String? {
        if (action.action != "click" && action.action != "type") return null
        val matched = action.elementId?.let { id -> snapshot.elements.firstOrNull { it.id == id } }
        val cx = matched?.cx ?: action.x
        val cy = matched?.cy ?: action.y
        return when {
            action.elementId != null && cx != null && cy != null -> "#${action.elementId} ($cx, $cy)"
            cx != null && cy != null -> "($cx, $cy)"
            action.elementId != null -> "#${action.elementId}"
            else -> null
        }
    }

    private fun initFirstPlanStage(planSummary: String, subgoal: String): List<TaskPlanStage> {
        val raw = planSummary.ifBlank { subgoal }
        return listOf(
            TaskPlanStage(
                stageNumber = 1,
                title = TaskAgentProtocol.buildStageTitle(1, raw),
                status = TaskPlanStageStatus.ACTIVE,
                detail = subgoal.takeIf { it.isNotBlank() && it != planSummary }
            )
        )
    }

    private fun advancePlanStages(
        stages: List<TaskPlanStage>,
        completedDetail: String?,
        nextSubgoal: String
    ): List<TaskPlanStage> {
        val cleanedDetail = completedDetail?.trim()
            ?.takeIf { it.isNotBlank() && !TaskAgentProtocol.looksLikeRawJson(it) }
            ?.take(90)
        val completed = stages.map { stage ->
            if (stage.status == TaskPlanStageStatus.ACTIVE || stage.status == TaskPlanStageStatus.PAUSED) {
                stage.copy(
                    status = TaskPlanStageStatus.COMPLETED,
                    detail = cleanedDetail ?: stage.detail
                )
            } else {
                stage
            }
        }
        val nextNumber = (completed.maxOfOrNull { it.stageNumber } ?: 0) + 1
        return completed + TaskPlanStage(
            stageNumber = nextNumber,
            title = TaskAgentProtocol.buildStageTitle(nextNumber, nextSubgoal),
            status = TaskPlanStageStatus.ACTIVE,
            detail = null
        )
    }

    private fun completePlanStages(stages: List<TaskPlanStage>): List<TaskPlanStage> {
        return stages.map { it.copy(status = TaskPlanStageStatus.COMPLETED) }
    }

    private fun pausePlanStages(stages: List<TaskPlanStage>, reason: String?): List<TaskPlanStage> {
        val cleanReason = reason?.trim()?.take(90)
        return stages.map { stage ->
            if (stage.status == TaskPlanStageStatus.ACTIVE) {
                stage.copy(
                    status = TaskPlanStageStatus.PAUSED,
                    detail = cleanReason ?: stage.detail
                )
            } else {
                stage
            }
        }
    }

    private fun resumePausedStages(stages: List<TaskPlanStage>): List<TaskPlanStage> {
        return stages.map { stage ->
            if (stage.status == TaskPlanStageStatus.PAUSED) {
                stage.copy(status = TaskPlanStageStatus.ACTIVE)
            } else {
                stage
            }
        }
    }

    private suspend fun awaitPlaygroundDone(
        controller: StudioWebViewController,
        beforeTurnCount: Int,
        thoughtPrefix: String = "",
        onThoughtDelta: (String) -> Unit
    ): PlaygroundPollSnapshot {
        var lastThoughtLen = 0
        var lastAnswerLen = 0
        var sentPrefix = false
        var stableIdleCount = 0
        var latest = PlaygroundPollSnapshot()
        for (i in 0 until 360) {
            delay(240L)
            latest = controller.pollPlaygroundTurn(beforeTurnCount)
            if (latest.status == "LOGIN_REQUIRED") break
            val thoughtGrew = latest.thoughtText.length > lastThoughtLen
            val answerChanged = latest.answerText.length != lastAnswerLen
            if (thoughtGrew) {
                val delta = latest.thoughtText.substring(lastThoughtLen)
                if (!sentPrefix && thoughtPrefix.isNotBlank()) {
                    onThoughtDelta("$thoughtPrefix$delta")
                    sentPrefix = true
                } else {
                    onThoughtDelta(delta)
                }
                lastThoughtLen = latest.thoughtText.length
            }
            if (answerChanged) {
                lastAnswerLen = latest.answerText.length
            }

            if (!latest.isGenerating &&
                !thoughtGrew &&
                !answerChanged &&
                (latest.answerText.isNotBlank() || !latest.errorText.isNullOrBlank())
            ) {
                stableIdleCount++
                val requiredIdle = if (TaskAgentProtocol.looksLikeIncompleteJson(latest.answerText)) 18 else 6
                if (stableIdleCount >= requiredIdle) break
            } else {
                stableIdleCount = 0
            }
        }
        if (sentPrefix) {
            onThoughtDelta("\n\n")
        }
        return latest
    }

    private suspend fun awaitArenaDone(
        webView: WebView,
        beforeTurnCount: Int,
        baselineLastText: String = "",
        promptPreview: String = "",
        beforeCandidateCount: Int = 0
    ): ArenaPollSnapshot {
        var lastAnswerLen = 0
        var stableIdleCount = 0
        var latest = ArenaPollSnapshot()
        for (i in 0 until 360) {
            delay(280L)
            latest = ArenaWebBridge.pollTurn(
                webView = webView,
                beforeTurnCount = beforeTurnCount,
                baselineLastText = baselineLastText,
                promptPreview = promptPreview,
                beforeCandidateCount = beforeCandidateCount
            )
            if (latest.status in setOf("CHALLENGE_REQUIRED", "BATTLE_SKIPPED", "RANDOM_BATTLE", "WRONG_MODEL")) {
                break
            }
            if (latest.status == "ERROR" && !latest.errorText.isNullOrBlank()) {
                break
            }
            val answerChanged = latest.answerText.length != lastAnswerLen
            if (answerChanged) {
                lastAnswerLen = latest.answerText.length
            }
            if (i >= 160 && !latest.isGenerating && latest.answerText.isBlank() && latest.errorText.isNullOrBlank() && lastAnswerLen == 0) {
                break
            }
            if (!latest.isGenerating &&
                !answerChanged &&
                (latest.answerText.isNotBlank() || !latest.errorText.isNullOrBlank())
            ) {
                stableIdleCount++
                val requiredIdle = if (TaskAgentProtocol.looksLikeIncompleteJson(latest.answerText)) 16 else 5
                if (stableIdleCount >= requiredIdle) break
            } else {
                stableIdleCount = 0
            }
        }
        return latest
    }
}
