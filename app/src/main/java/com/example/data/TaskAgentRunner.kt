package com.example.data

import com.example.model.BrowserActionResponse
import com.example.model.ChatAttachment
import com.example.model.DomSnapshot
import com.example.model.PendingCriticalAction
import com.example.model.TaskAgentPhase
import com.example.model.TaskAgentState
import com.example.model.TaskStepLog
import com.example.model.ThinkingLevel
import com.example.ui.webview.PlaygroundSendConfig
import com.example.ui.webview.PlaygroundWebBridge
import com.example.ui.webview.StudioWebViewController
import com.example.ui.webview.TaskBrowserController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

object TaskAgentRunner {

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
        onError: (errorMessage: String, finalState: TaskAgentState) -> Unit
    ) {
        var state = initialState.copy(
            hasActiveBrowserSession = true,
            pauseReason = null,
            pendingConfirmation = null
        )
        onStateChange(state)

        // Wait up to 3s for Task Browser WebView to mount if just toggled on
        var mountWait = 0
        while (!browserController.hasAttachedWebView() && mountWait < 12) {
            delay(250L)
            mountWait++
        }
        if (!browserController.hasAttachedWebView()) {
            val failed = state.copy(
                phase = TaskAgentPhase.ERROR,
                pauseReason = "Отдельный браузер ещё не инициализирован"
            )
            onError("Не удалось инициализировать отдельный браузер Task.", failed)
            return
        }

        try {
            if (!isResuming) {
                state = state.copy(phase = TaskAgentPhase.PLANNING)
                onStateChange(state)

                val initSnapshot = browserController.extractDomSnapshot()
                val planPrompt = TaskAgentProtocol.buildCommanderPlanPrompt(
                    userGoal = state.goal,
                    currentBrowserUrl = initSnapshot.url.ifBlank { state.currentUrl },
                    currentBrowserTitle = initSnapshot.title
                )

                val planRes = GeminiApiClient.generateStructuredStep(
                    apiKey = apiKey,
                    modelId = state.commanderModelId,
                    promptText = planPrompt,
                    systemInstruction = TaskAgentProtocol.COMMANDER_SYSTEM_INSTRUCTION,
                    thinkingLevel = state.commanderThinking,
                    includeThoughts = true,
                    expectJson = true,
                    responseSchemaJson = TaskAgentProtocol.COMMANDER_PLAN_SCHEMA_JSON,
                    onRetryNotice = onStatusNotice
                )

                when (planRes) {
                    is StructuredStepResult.Failure -> {
                        val failed = state.copy(phase = TaskAgentPhase.ERROR)
                        onError(planRes.message, failed)
                        return
                    }
                    is StructuredStepResult.Success -> {
                        if (planRes.thoughtText.isNotBlank()) {
                            onThoughtDelta("${planRes.thoughtText}\n\n")
                        }
                        val plan = TaskAgentProtocol.parseCommanderPlan(planRes.text, planRes.thoughtText)
                        val logs = state.stepLogs + TaskStepLog(
                            stepNumber = state.stepCount,
                            actor = "План",
                            summary = plan.planSummary,
                            url = initSnapshot.url
                        )
                        state = state.copy(
                            planSummary = plan.planSummary,
                            currentSubgoal = plan.subgoal,
                            stepLogs = logs
                        )
                        onStateChange(state)
                        onStatusNotice(null)

                        val targetStartUrl = plan.startUrl
                            ?: if (initSnapshot.url.isBlank() || initSnapshot.url == "about:blank") {
                                "https://www.google.com"
                            } else {
                                null
                            }

                        if (!targetStartUrl.isNullOrBlank()) {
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
                            val paused = state.copy(
                                phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                                isBrowserVisible = true,
                                pauseReason = plan.humanReason
                                    ?: "Войдите на сайт или подтвердите cookies в браузере, затем нажмите «Продолжить».",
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

            if (isResuming && approvedPendingAction != null) {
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
            while (currentCoroutineContext().isActive && currentStep < state.maxSteps) {
                currentStep++
                state = state.copy(
                    phase = TaskAgentPhase.EXECUTING_STEP,
                    stepCount = currentStep
                )
                onStateChange(state)

                delay(350L)
                val snapshot = browserController.extractDomSnapshot()
                val screenshot = browserController.captureScreenshotBase64()
                state = state.copy(
                    currentUrl = snapshot.url.ifBlank { state.currentUrl },
                    pageTitle = snapshot.title.ifBlank { state.pageTitle },
                    latestScreenshotBase64 = screenshot ?: state.latestScreenshotBase64
                )
                onStateChange(state)

                val execPrompt = TaskAgentProtocol.buildExecutorStepPrompt(
                    userGoal = state.goal,
                    subgoal = state.currentSubgoal.ifBlank { state.goal },
                    snapshot = snapshot,
                    recentLogs = state.stepLogs,
                    stepNumber = currentStep,
                    maxSteps = state.maxSteps
                )

                var action: BrowserActionResponse? = null
                for (attempt in 0..1) {
                    val promptForAttempt = if (attempt == 0) {
                        execPrompt
                    } else {
                        "$execPrompt\n\nПРЕДЫДУЩИЙ ОТВЕТ БЫЛ ОБРЕЗАН. Верни строго ОДИН полный JSON-объект!"
                    }
                    val execRes = GeminiApiClient.generateStructuredStep(
                        apiKey = apiKey,
                        modelId = state.executorModelId,
                        promptText = promptForAttempt,
                        systemInstruction = TaskAgentProtocol.EXECUTOR_SYSTEM_INSTRUCTION,
                        thinkingLevel = state.executorThinking,
                        screenshotJpegBase64 = screenshot,
                        includeThoughts = true,
                        expectJson = true,
                        responseSchemaJson = TaskAgentProtocol.EXECUTOR_ACTION_SCHEMA_JSON,
                        onRetryNotice = onStatusNotice
                    )
                    when (execRes) {
                        is StructuredStepResult.Failure -> {
                            if (attempt == 1) {
                                val failed = state.copy(phase = TaskAgentPhase.ERROR)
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
                val resolvedAction = action ?: BrowserActionResponse(
                    thought = "Подожду стабилизации страницы",
                    action = "wait",
                    seconds = 2
                )

                val sensitivePending = TaskAgentProtocol.detectSensitivePurchaseAction(resolvedAction, snapshot)
                if (sensitivePending != null) {
                    val coordsBadge = formatActionCoordinatesBadge(sensitivePending.pendingAction, snapshot)
                    val awaiting = state.copy(
                        phase = TaskAgentPhase.AWAITING_CONFIRMATION,
                        isBrowserVisible = false,
                        isCardMinimized = false,
                        pauseReason = sensitivePending.description,
                        pendingConfirmation = sensitivePending,
                        lastActionSummary = sensitivePending.title,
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
                    return
                }

                when (resolvedAction.action) {
                    "malformed_retry" -> {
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

                    "need_human" -> {
                        val reason = resolvedAction.reason
                            ?: "Сайт требует ручного входа, капчи или подтверждения cookies."
                        val paused = state.copy(
                            phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                            isBrowserVisible = true,
                            pauseReason = reason,
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "Пауза",
                                summary = "Пауза: $reason",
                                url = snapshot.url,
                                isPauseOrError = true
                            )
                        )
                        onStateChange(paused)
                        return
                    }

                    "done" -> {
                        val report = resolvedAction.result ?: resolvedAction.thought
                        state = state.copy(
                            phase = TaskAgentPhase.REVIEWING,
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
                            screenshotBase64 = screenshot,
                            stepsRemaining = (state.maxSteps - currentStep).coerceAtLeast(0),
                            onThoughtDelta = onThoughtDelta,
                            onStatusNotice = onStatusNotice
                        )

                        when (reviewOutcome) {
                            is ReviewDecision.Error -> {
                                val failed = state.copy(phase = TaskAgentPhase.ERROR)
                                onError(reviewOutcome.message, failed)
                                return
                            }
                            is ReviewDecision.NeedHuman -> {
                                val paused = state.copy(
                                    phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                                    isBrowserVisible = true,
                                    pauseReason = reviewOutcome.reason,
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "Пауза",
                                        summary = "Нужен вход: ${reviewOutcome.reason}",
                                        url = snapshot.url,
                                        isPauseOrError = true
                                    )
                                )
                                onStateChange(paused)
                                return
                            }
                            is ReviewDecision.Continue -> {
                                val nextSubgoal = reviewOutcome.nextSubgoal
                                state = state.copy(
                                    currentSubgoal = nextSubgoal,
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "План",
                                        summary = "Следующая цель: $nextSubgoal",
                                        url = snapshot.url
                                    )
                                )
                                onStateChange(state)
                                continue
                            }
                            is ReviewDecision.Complete -> {
                                val finished = state.copy(
                                    phase = TaskAgentPhase.COMPLETED,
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
                        val execOutcome = browserController.executeAction(resolvedAction, snapshot)
                        delay(420L)
                        val afterSnapshot = browserController.extractDomSnapshot()
                        val afterScreenshot = browserController.captureScreenshotBase64()
                        state = state.copy(
                            currentUrl = afterSnapshot.url.ifBlank { state.currentUrl },
                            pageTitle = afterSnapshot.title.ifBlank { state.pageTitle },
                            latestScreenshotBase64 = afterScreenshot ?: state.latestScreenshotBase64,
                            lastActionSummary = execOutcome,
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "Браузер",
                                summary = execOutcome,
                                url = afterSnapshot.url
                            )
                        )
                        onStateChange(state)

                        // Periodic supervisor checkpoint every 5 steps or when step budget runs out
                        if (currentStep % 5 == 0 || currentStep >= state.maxSteps) {
                            state = state.copy(phase = TaskAgentPhase.REVIEWING)
                            onStateChange(state)
                            val checkpointShot = browserController.captureScreenshotBase64()
                            val reviewOutcome = runCommanderReview(
                                apiKey = apiKey,
                                state = state,
                                executorSummary = "Выполнен шаг $currentStep ($execOutcome). Проверь прогресс.",
                                snapshot = afterSnapshot,
                                screenshotBase64 = checkpointShot,
                                stepsRemaining = (state.maxSteps - currentStep).coerceAtLeast(0),
                                onThoughtDelta = onThoughtDelta,
                                onStatusNotice = onStatusNotice
                            )
                            when (reviewOutcome) {
                                is ReviewDecision.Error -> {
                                    val failed = state.copy(phase = TaskAgentPhase.ERROR)
                                    onError(reviewOutcome.message, failed)
                                    return
                                }
                                is ReviewDecision.NeedHuman -> {
                                    val paused = state.copy(
                                        phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                                        isBrowserVisible = true,
                                        pauseReason = reviewOutcome.reason,
                                        stepLogs = state.stepLogs + TaskStepLog(
                                            stepNumber = currentStep,
                                            actor = "Пауза",
                                            summary = "Нужен вход: ${reviewOutcome.reason}",
                                            isPauseOrError = true
                                        )
                                    )
                                    onStateChange(paused)
                                    return
                                }
                                is ReviewDecision.Continue -> {
                                    if (currentStep < state.maxSteps) {
                                        state = state.copy(
                                            currentSubgoal = reviewOutcome.nextSubgoal,
                                            stepLogs = state.stepLogs + TaskStepLog(
                                                stepNumber = currentStep,
                                                actor = "План",
                                                summary = "Корректировка: ${reviewOutcome.nextSubgoal}",
                                                url = afterSnapshot.url
                                            )
                                        )
                                        onStateChange(state)
                                    } else {
                                        val finalSummary = buildFallbackSummary(state, afterSnapshot)
                                        val finished = state.copy(phase = TaskAgentPhase.COMPLETED)
                                        onStateChange(finished)
                                        onCompleted(finalSummary, finished)
                                        return
                                    }
                                }
                                is ReviewDecision.Complete -> {
                                    val finished = state.copy(
                                        phase = TaskAgentPhase.COMPLETED,
                                        stepLogs = state.stepLogs + TaskStepLog(
                                            stepNumber = currentStep,
                                            actor = "Готово",
                                            summary = "Итоговый отчёт готов",
                                            url = afterSnapshot.url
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
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val failed = state.copy(phase = TaskAgentPhase.ERROR)
            onError(
                t.localizedMessage?.takeIf { it.isNotBlank() } ?: "Ошибка выполнения задачи в браузере",
                failed
            )
        }
    }

    private sealed class ReviewDecision {
        data class Complete(val finalAnswer: String) : ReviewDecision()
        data class Continue(val nextSubgoal: String) : ReviewDecision()
        data class NeedHuman(val reason: String) : ReviewDecision()
        data class Error(val message: String) : ReviewDecision()
    }

    private suspend fun runCommanderReview(
        apiKey: String,
        state: TaskAgentState,
        executorSummary: String,
        snapshot: DomSnapshot,
        screenshotBase64: String?,
        stepsRemaining: Int,
        onThoughtDelta: (String) -> Unit,
        onStatusNotice: (String?) -> Unit
    ): ReviewDecision {
        val reviewPrompt = TaskAgentProtocol.buildCommanderReviewPrompt(
            userGoal = state.goal,
            currentSubgoal = state.currentSubgoal,
            executorSummary = executorSummary,
            snapshot = snapshot,
            recentLogs = state.stepLogs,
            stepsRemaining = stepsRemaining
        )
        val res = GeminiApiClient.generateStructuredStep(
            apiKey = apiKey,
            modelId = state.commanderModelId,
            promptText = reviewPrompt,
            systemInstruction = TaskAgentProtocol.COMMANDER_SYSTEM_INSTRUCTION,
            thinkingLevel = state.commanderThinking,
            screenshotJpegBase64 = screenshotBase64,
            includeThoughts = true,
            expectJson = true,
            responseSchemaJson = TaskAgentProtocol.COMMANDER_REVIEW_SCHEMA_JSON,
            onRetryNotice = onStatusNotice
        )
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
                        review.reason ?: "Требуется ручной вход или подтверждение на сайте."
                    )
                    review.status == "continue" && stepsRemaining > 0 ->
                        ReviewDecision.Continue(
                            review.nextSubgoal?.takeIf { it.isNotBlank() }
                                ?: "Продолжить поиск данных по задаче на открытом сайте"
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
                        ReviewDecision.Complete(cleanAnswer)
                    }
                }
            }
        }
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
        val res = GeminiApiClient.generateStructuredStep(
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
     * Universal zero-API-key 3-window Playground Task runner:
     * 1. Main window (Gemini 4 Hydrogen, user's selected ThinkingLevel, Structured JSON) plans & reviews.
     * 2. Dual Temporary Chat pool (`Low-1` <-> `Low-2`, Gemini 4 Hydrogen Low, Structured JSON) alternates
     *    steps in ping-pong fashion: after each step completes, the active Low slot resets asynchronously
     *    while the next step immediately runs in the other preloaded Low slot.
     * 3. Findings & latest site screenshot return to the open Main window for review & final answer.
     */
    suspend fun runViaPlayground(
        initialState: TaskAgentState,
        isResuming: Boolean,
        approvedPendingAction: PendingCriticalAction? = null,
        attachments: List<ChatAttachment> = emptyList(),
        poolController: com.example.ui.webview.TaskPlaygroundPoolController,
        poolResetScope: kotlinx.coroutines.CoroutineScope,
        browserController: TaskBrowserController,
        onStateChange: (TaskAgentState) -> Unit,
        onThoughtDelta: (String) -> Unit,
        onStatusNotice: (String?) -> Unit,
        onCompleted: (finalAnswer: String, finalState: TaskAgentState) -> Unit,
        onError: (errorMessage: String, finalState: TaskAgentState) -> Unit
    ) {
        var state = initialState.copy(
            hasActiveBrowserSession = true,
            pauseReason = null,
            pendingConfirmation = null
        )
        onStateChange(state)

        // Wait up to 3s for Task Browser WebView to mount
        var mountWait = 0
        while (!browserController.hasAttachedWebView() && mountWait < 12) {
            delay(250L)
            mountWait++
        }
        if (!browserController.hasAttachedWebView()) {
            val failed = state.copy(
                phase = TaskAgentPhase.ERROR,
                pauseReason = "Отдельный браузер ещё не инициализирован"
            )
            onError("Не удалось инициализировать отдельный браузер Task.", failed)
            return
        }

        // Ensure 3-window pool WebViews are attached & warmed up
        onStatusNotice("Проверяю пул окон AI Studio (Main + Low-1 + Low-2)…")
        var attachWait = 0
        while (!poolController.mainController.hasAttachedWebView() && attachWait < 16) {
            delay(250L)
            attachWait++
        }
        if (!poolController.mainController.hasAttachedWebView()) {
            val failed = state.copy(phase = TaskAgentPhase.ERROR)
            onError("Пул окон AI Studio ещё не инициализирован.", failed)
            return
        }

        try {
            if (!isResuming) {
                state = state.copy(phase = TaskAgentPhase.PLANNING)
                onStateChange(state)
                onStatusNotice("Main (${state.commanderThinking.label}) составляет план в Playground…")

                browserController.suspendDirectForPlayground()
                val plannerReady = poolController.ensureMainReadyForPlanning(20_000L)
                if (plannerReady.status == com.example.ui.webview.PlaygroundStatus.LOGIN_REQUIRED) {
                    val failed = state.copy(phase = TaskAgentPhase.ERROR)
                    onError("Нужен вход в Google AI Studio, чтобы запускать режим «Задача».", failed)
                    return
                }
                if (plannerReady.status != com.example.ui.webview.PlaygroundStatus.READY) {
                    poolController.releaseMainSlot(ready = false)
                    val failed = state.copy(phase = TaskAgentPhase.ERROR)
                    onError("Основное окно AI Studio ещё не готово (${plannerReady.status}).", failed)
                    return
                }

                val initSnapshot = browserController.extractDomSnapshot()
                val initScreenshot = if (initSnapshot.url.startsWith("http")) {
                    browserController.captureScreenshotBase64()
                } else {
                    null
                }
                if (!initScreenshot.isNullOrBlank()) {
                    state = state.copy(latestScreenshotBase64 = initScreenshot)
                    onStateChange(state)
                }

                val planPrompt = TaskAgentProtocol.buildCommanderPlanPrompt(
                    userGoal = state.goal,
                    currentBrowserUrl = initSnapshot.url.ifBlank { state.currentUrl },
                    currentBrowserTitle = initSnapshot.title
                )

                var planSnap = com.example.ui.webview.PlaygroundPollSnapshot()
                var planSendSuccess = false
                for (planAttempt in 0..1) {
                    val promptForAttempt = if (planAttempt == 0) {
                        planPrompt
                    } else {
                        "$planPrompt\n\nОтветь строго одним JSON-объектом."
                    }
                    val planSend = poolController.mainController.sendPromptToPlayground(
                        PlaygroundSendConfig(
                            promptText = promptForAttempt,
                            attachments = attachments,
                            modelLabel = "4 Hydrogen",
                            thinkingLevel = state.commanderThinking,
                            systemInstruction = TaskAgentProtocol.COMMANDER_SYSTEM_INSTRUCTION,
                            structuredOutputEnabled = true,
                            structuredOutputSchemaJson = TaskAgentProtocol.COMMANDER_PLAN_SCHEMA_JSON,
                            useNativeStructuredOutputUi = false,
                            temporaryChat = false
                        )
                    )
                    if (!planSend.sent) {
                        if (planAttempt == 1) {
                            poolController.releaseMainSlot(ready = true)
                            val failed = state.copy(phase = TaskAgentPhase.ERROR)
                            onError(planSend.message ?: "Основное окно Playground не смогло отправить запрос планирования.", failed)
                            return
                        }
                        delay(800L)
                        continue
                    }

                    planSnap = awaitPlaygroundDone(
                        controller = poolController.mainController,
                        beforeTurnCount = planSend.beforeTurnCount,
                        thoughtPrefix = "План (Main · ${state.commanderThinking.label}): ",
                        onThoughtDelta = onThoughtDelta
                    )
                    planSendSuccess = true
                    if (planSnap.status == "LOGIN_REQUIRED") break
                    val transientErr = planSnap.errorText?.contains("internal", ignoreCase = true) == true ||
                        (planSnap.answerText.isBlank() && planSnap.errorText != null)
                    if (!transientErr || planAttempt == 1) break
                    onStatusNotice("Повтор планирования после временного сбоя AI Studio…")
                    poolController.mainController.openNewPlaygroundChat(temporary = false)
                    delay(900L)
                }
                poolController.releaseMainSlot(ready = true)

                if (planSnap.status == "LOGIN_REQUIRED") {
                    val failed = state.copy(phase = TaskAgentPhase.ERROR)
                    onError("Требуется вход в аккаунт Google в AI Studio (Web).", failed)
                    return
                }
                if (!planSendSuccess || (planSnap.errorText != null && planSnap.answerText.isBlank())) {
                    val failed = state.copy(phase = TaskAgentPhase.ERROR)
                    onError(planSnap.errorText ?: "Не удалось получить план от Main.", failed)
                    return
                }

                val savedUrl = poolController.mainController.waitForSavedPlaygroundChatUrl(1_200L)
                    .ifBlank { planSnap.chatUrl }
                    .ifBlank { PlaygroundWebBridge.NEW_CHAT_URL }
                val plan = TaskAgentProtocol.parseCommanderPlan(planSnap.answerText, planSnap.thoughtText)

                state = state.copy(
                    planSummary = plan.planSummary,
                    currentSubgoal = plan.subgoal,
                    plannerChatUrl = savedUrl,
                    stepLogs = state.stepLogs + TaskStepLog(
                        stepNumber = state.stepCount,
                        actor = "План",
                        summary = plan.planSummary,
                        url = initSnapshot.url,
                        slotTag = "Main · ${state.commanderThinking.label}"
                    )
                )
                onStateChange(state)
                onStatusNotice(null)

                val targetStartUrl = plan.startUrl
                    ?: if (initSnapshot.url.isBlank() || initSnapshot.url == "about:blank") {
                        "https://www.google.com"
                    } else {
                        null
                    }

                if (!targetStartUrl.isNullOrBlank()) {
                    browserController.resumeDirectRouteIfNeeded()
                    if (browserController.routeState.value.mode == com.example.ui.webview.TaskRouteMode.DIRECT) {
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
                    val paused = state.copy(
                        phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                        isBrowserVisible = true,
                        pauseReason = plan.humanReason
                            ?: "Войдите на сайт или подтвердите cookies в браузере, затем нажмите «Продолжить».",
                        stepLogs = state.stepLogs + TaskStepLog(
                            stepNumber = state.stepCount,
                            actor = "Пауза",
                            summary = plan.humanReason ?: "Ожидание ручного входа пользователя",
                            isPauseOrError = true,
                            slotTag = "Main"
                        )
                    )
                    onStateChange(paused)
                    return
                }
            }

            if (isResuming && approvedPendingAction != null) {
                browserController.resumeDirectRouteIfNeeded()
                if (browserController.routeState.value.mode == com.example.ui.webview.TaskRouteMode.DIRECT) {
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
            while (currentCoroutineContext().isActive && currentStep < state.maxSteps) {
                currentStep++
                state = state.copy(
                    phase = TaskAgentPhase.EXECUTING_STEP,
                    stepCount = currentStep
                )
                onStateChange(state)

                delay(350L)
                val snapshot = browserController.extractDomSnapshot()
                val screenshot = browserController.captureScreenshotBase64()
                state = state.copy(
                    currentUrl = snapshot.url.ifBlank { state.currentUrl },
                    pageTitle = snapshot.title.ifBlank { state.pageTitle },
                    latestScreenshotBase64 = screenshot ?: state.latestScreenshotBase64
                )
                onStateChange(state)

                val stepPrompt = TaskAgentProtocol.buildExecutorStepPrompt(
                    userGoal = state.goal,
                    subgoal = state.currentSubgoal.ifBlank { state.goal },
                    snapshot = snapshot,
                    recentLogs = state.stepLogs,
                    stepNumber = currentStep,
                    maxSteps = state.maxSteps
                )
                val stepAttachments = if (!screenshot.isNullOrBlank()) {
                    listOf(
                        ChatAttachment(
                            fileName = "site_step_$currentStep.jpg",
                            mimeType = "image/jpeg",
                            base64Data = screenshot,
                            isImage = true
                        )
                    )
                } else {
                    emptyList()
                }

                var action = BrowserActionResponse(
                    thought = "Ожидаю полной загрузки страницы",
                    action = "wait",
                    seconds = 2
                )
                var usedSlotLabel = com.example.model.TaskPoolSlot.LOW_1.label
                var fatalStepError: String? = null

                for (attempt in 0..1) {
                    onStatusNotice("Подключаю свободный Temporary Chat (Low) · шаг $currentStep…")
                    browserController.suspendDirectForPlayground()
                    val activeSlot = poolController.acquireNextReadyLowSlot(20_000L)
                    if (activeSlot == null) {
                        val poolSnap = poolController.poolState.value
                        fatalStepError = if (poolSnap.needsLogin) {
                            "Требуется вход в аккаунт Google в AI Studio (Web)."
                        } else {
                            "Окна Temporary Chat (Low-1 / Low-2) не успели загрузиться."
                        }
                        break
                    }
                    usedSlotLabel = activeSlot.label
                    val execController = poolController.controllerFor(activeSlot)
                    onStatusNotice("${activeSlot.label} (Temp Low) анализирует экран сайта…")

                    val promptForAttempt = if (attempt == 0) {
                        stepPrompt
                    } else {
                        "$stepPrompt\n\nВАЖНО: предыдущий ответ был неполным или со сбоем. Верни строго ОДИН валидный JSON!"
                    }

                    val execSend = execController.sendPromptToPlayground(
                        PlaygroundSendConfig(
                            promptText = promptForAttempt,
                            attachments = stepAttachments,
                            modelLabel = "4 Hydrogen",
                            thinkingLevel = ThinkingLevel.LOW,
                            systemInstruction = TaskAgentProtocol.EXECUTOR_SYSTEM_INSTRUCTION,
                            structuredOutputEnabled = true,
                            structuredOutputSchemaJson = TaskAgentProtocol.EXECUTOR_ACTION_SCHEMA_JSON,
                            useNativeStructuredOutputUi = false,
                            temporaryChat = true
                        )
                    )
                    if (!execSend.sent) {
                        poolController.releaseAndResetLowSlot(activeSlot, poolResetScope)
                        if (attempt == 1) {
                            fatalStepError = execSend.message ?: "Не удалось отправить скриншот в ${activeSlot.label}."
                        }
                        delay(700L)
                        continue
                    }

                    val execSnap = awaitPlaygroundDone(
                        controller = execController,
                        beforeTurnCount = execSend.beforeTurnCount,
                        thoughtPrefix = "Шаг $currentStep (${activeSlot.label}): ",
                        onThoughtDelta = onThoughtDelta
                    )
                    // Immediately rotate to the alternate Low slot and reset used slot asynchronously
                    poolController.releaseAndResetLowSlot(activeSlot, poolResetScope)
                    onStatusNotice(null)

                    if (execSnap.status == "LOGIN_REQUIRED") {
                        fatalStepError = "Требуется вход в аккаунт Google в AI Studio (Web)."
                        break
                    }
                    if (execSnap.errorText != null && execSnap.answerText.isBlank()) {
                        if (attempt == 0) {
                            delay(700L)
                            continue
                        }
                        fatalStepError = execSnap.errorText
                        break
                    }

                    val parsedAction = TaskAgentProtocol.parseBrowserAction(execSnap.answerText, execSnap.thoughtText)
                    if (parsedAction.action == "malformed_retry" && attempt == 0) {
                        continue
                    }
                    val execThought = parsedAction.thought.ifBlank { execSnap.thoughtText }
                    if (execThought.isNotBlank() && execSnap.thoughtText.isBlank()) {
                        onThoughtDelta("Шаг $currentStep (${activeSlot.label}): $execThought\n")
                    }
                    action = parsedAction
                    break
                }

                if (fatalStepError != null) {
                    val failed = state.copy(phase = TaskAgentPhase.ERROR)
                    onError(fatalStepError, failed)
                    return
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
                    return
                }

                when (action.action) {
                    "malformed_retry" -> {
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

                    "need_human" -> {
                        browserController.resumeDirectRouteIfNeeded()
                        val reason = action.reason
                            ?: "Сайт требует ручного входа, капчи или подтверждения cookies."
                        val paused = state.copy(
                            phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                            isBrowserVisible = true,
                            pauseReason = reason,
                            lastActionSummary = reason,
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
                        return
                    }

                    "done" -> {
                        val report = action.result ?: action.thought
                        state = state.copy(
                            phase = TaskAgentPhase.REVIEWING,
                            lastActionSummary = "Проверка результата в Main",
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = usedSlotLabel,
                                summary = "Передал данные в Main (${state.commanderThinking.label}): ${report.take(120)}",
                                url = snapshot.url,
                                slotTag = usedSlotLabel
                            )
                        )
                        onStateChange(state)

                        val reviewOutcome = runPlaygroundCommanderReview(
                            poolController = poolController,
                            state = state,
                            executorSummary = report,
                            snapshot = snapshot,
                            screenshotBase64 = screenshot,
                            stepsRemaining = (state.maxSteps - currentStep).coerceAtLeast(0),
                            onThoughtDelta = onThoughtDelta,
                            onStatusNotice = onStatusNotice
                        )

                        when (reviewOutcome) {
                            is ReviewDecision.Error -> {
                                val failed = state.copy(phase = TaskAgentPhase.ERROR)
                                onError(reviewOutcome.message, failed)
                                return
                            }
                            is ReviewDecision.NeedHuman -> {
                                browserController.resumeDirectRouteIfNeeded()
                                val paused = state.copy(
                                    phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                                    isBrowserVisible = true,
                                    pauseReason = reviewOutcome.reason,
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "Пауза",
                                        summary = "Нужен вход: ${reviewOutcome.reason}",
                                        url = snapshot.url,
                                        isPauseOrError = true,
                                        slotTag = "Main"
                                    )
                                )
                                onStateChange(paused)
                                return
                            }
                            is ReviewDecision.Continue -> {
                                val nextSubgoal = reviewOutcome.nextSubgoal
                                state = state.copy(
                                    currentSubgoal = nextSubgoal,
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "План",
                                        summary = "Следующая цель: $nextSubgoal",
                                        url = snapshot.url,
                                        slotTag = "Main"
                                    )
                                )
                                onStateChange(state)
                                continue
                            }
                            is ReviewDecision.Complete -> {
                                val finished = state.copy(
                                    phase = TaskAgentPhase.COMPLETED,
                                    stepLogs = state.stepLogs + TaskStepLog(
                                        stepNumber = currentStep,
                                        actor = "Готово",
                                        summary = "Итоговый отчёт готов",
                                        url = snapshot.url,
                                        slotTag = "Main"
                                    )
                                )
                                onStateChange(finished)
                                onCompleted(reviewOutcome.finalAnswer, finished)
                                return
                            }
                        }
                    }

                    else -> {
                        browserController.resumeDirectRouteIfNeeded()
                        if (browserController.routeState.value.mode == com.example.ui.webview.TaskRouteMode.DIRECT) {
                            delay(150L)
                        }
                        val execOutcome = browserController.executeAction(action, snapshot)
                        delay(260L)
                        val afterSnapshot = browserController.extractDomSnapshot()
                        val afterScreenshot = browserController.captureScreenshotBase64()
                        state = state.copy(
                            currentUrl = afterSnapshot.url.ifBlank { state.currentUrl },
                            pageTitle = afterSnapshot.title.ifBlank { state.pageTitle },
                            latestScreenshotBase64 = afterScreenshot ?: state.latestScreenshotBase64,
                            lastActionSummary = execOutcome,
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "Браузер",
                                summary = execOutcome,
                                url = afterSnapshot.url,
                                slotTag = usedSlotLabel,
                                coordinatesText = coordsBadge
                            )
                        )
                        onStateChange(state)

                        if (currentStep % 5 == 0 || currentStep >= state.maxSteps) {
                            state = state.copy(phase = TaskAgentPhase.REVIEWING)
                            onStateChange(state)
                            val checkpointShot = afterScreenshot ?: browserController.captureScreenshotBase64()
                            browserController.suspendDirectForPlayground()
                            val reviewOutcome = runPlaygroundCommanderReview(
                                poolController = poolController,
                                state = state,
                                executorSummary = "Выполнен шаг $currentStep ($execOutcome). Проверь прогресс.",
                                snapshot = afterSnapshot,
                                screenshotBase64 = checkpointShot,
                                stepsRemaining = (state.maxSteps - currentStep).coerceAtLeast(0),
                                onThoughtDelta = onThoughtDelta,
                                onStatusNotice = onStatusNotice
                            )
                            when (reviewOutcome) {
                                is ReviewDecision.Error -> {
                                    val failed = state.copy(phase = TaskAgentPhase.ERROR)
                                    onError(reviewOutcome.message, failed)
                                    return
                                }
                                is ReviewDecision.NeedHuman -> {
                                    browserController.resumeDirectRouteIfNeeded()
                                    val paused = state.copy(
                                        phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                                        isBrowserVisible = true,
                                        pauseReason = reviewOutcome.reason,
                                        stepLogs = state.stepLogs + TaskStepLog(
                                            stepNumber = currentStep,
                                            actor = "Пауза",
                                            summary = "Нужен вход: ${reviewOutcome.reason}",
                                            isPauseOrError = true,
                                            slotTag = "Main"
                                        )
                                    )
                                    onStateChange(paused)
                                    return
                                }
                                is ReviewDecision.Continue -> {
                                    if (currentStep < state.maxSteps) {
                                        state = state.copy(
                                            currentSubgoal = reviewOutcome.nextSubgoal,
                                            stepLogs = state.stepLogs + TaskStepLog(
                                                stepNumber = currentStep,
                                                actor = "План",
                                                summary = "Корректировка: ${reviewOutcome.nextSubgoal}",
                                                url = afterSnapshot.url,
                                                slotTag = "Main"
                                            )
                                        )
                                        onStateChange(state)
                                    } else {
                                        val finalSummary = buildFallbackSummary(state, afterSnapshot)
                                        val finished = state.copy(phase = TaskAgentPhase.COMPLETED)
                                        onStateChange(finished)
                                        onCompleted(finalSummary, finished)
                                        return
                                    }
                                }
                                is ReviewDecision.Complete -> {
                                    val finished = state.copy(
                                        phase = TaskAgentPhase.COMPLETED,
                                        stepLogs = state.stepLogs + TaskStepLog(
                                            stepNumber = currentStep,
                                            actor = "Готово",
                                            summary = "Итоговый отчёт готов",
                                            url = afterSnapshot.url,
                                            slotTag = "Main"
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
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            poolController.releaseMainSlot(ready = true)
            val failed = state.copy(phase = TaskAgentPhase.ERROR)
            onError(
                t.localizedMessage?.takeIf { it.isNotBlank() } ?: "Ошибка выполнения задачи в Playground",
                failed
            )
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

    private suspend fun runPlaygroundCommanderReview(
        poolController: com.example.ui.webview.TaskPlaygroundPoolController,
        state: TaskAgentState,
        executorSummary: String,
        snapshot: DomSnapshot,
        screenshotBase64: String?,
        stepsRemaining: Int,
        onThoughtDelta: (String) -> Unit,
        onStatusNotice: (String?) -> Unit
    ): ReviewDecision {
        onStatusNotice("Передаю данные в открытый чат Main (${state.commanderThinking.label})…")
        val ready = poolController.ensureMainReadyForReview(state.plannerChatUrl, 16_000L)
        if (ready.status == com.example.ui.webview.PlaygroundStatus.LOGIN_REQUIRED) {
            poolController.releaseMainSlot(ready = false)
            return ReviewDecision.Error("Требуется вход в аккаунт Google в AI Studio (Web).")
        }
        if (ready.status != com.example.ui.webview.PlaygroundStatus.READY) {
            poolController.releaseMainSlot(ready = false)
            return ReviewDecision.Complete(buildFallbackSummary(state, snapshot, executorSummary))
        }

        val reviewPrompt = TaskAgentProtocol.buildCommanderReviewPrompt(
            userGoal = state.goal,
            currentSubgoal = state.currentSubgoal,
            executorSummary = executorSummary,
            snapshot = snapshot,
            recentLogs = state.stepLogs,
            stepsRemaining = stepsRemaining
        )
        val finalAttachments = if (!screenshotBase64.isNullOrBlank()) {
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

        var reviewSnap = com.example.ui.webview.PlaygroundPollSnapshot()
        var reviewSent = false
        for (attempt in 0..1) {
            val promptForAttempt = if (attempt == 0) {
                reviewPrompt
            } else {
                "$reviewPrompt\n\nВАЖНО: ответь одним валидным JSON со статусом complete / continue / need_human и понятным текстом в finalAnswer."
            }
            val reviewSend = poolController.mainController.sendPromptToPlayground(
                PlaygroundSendConfig(
                    promptText = promptForAttempt,
                    attachments = finalAttachments,
                    modelLabel = "4 Hydrogen",
                    thinkingLevel = state.commanderThinking,
                    systemInstruction = TaskAgentProtocol.COMMANDER_SYSTEM_INSTRUCTION,
                    structuredOutputEnabled = true,
                    structuredOutputSchemaJson = TaskAgentProtocol.COMMANDER_REVIEW_SCHEMA_JSON,
                    useNativeStructuredOutputUi = false,
                    temporaryChat = false
                )
            )
            if (!reviewSend.sent) {
                if (attempt == 1) {
                    poolController.releaseMainSlot(ready = true)
                    return ReviewDecision.Complete(buildFallbackSummary(state, snapshot, executorSummary))
                }
                delay(700L)
                continue
            }

            reviewSnap = awaitPlaygroundDone(
                controller = poolController.mainController,
                beforeTurnCount = reviewSend.beforeTurnCount,
                thoughtPrefix = "\nИтоговый разбор (Main · ${state.commanderThinking.label}): ",
                onThoughtDelta = onThoughtDelta
            )
            reviewSent = true
            if (reviewSnap.status == "LOGIN_REQUIRED") break
            val transientErr = reviewSnap.errorText?.contains("internal", ignoreCase = true) == true ||
                (reviewSnap.answerText.isBlank() && reviewSnap.errorText != null)
            if (!transientErr || attempt == 1) break
            onStatusNotice("Повтор проверки результата в Main…")
            delay(850L)
        }

        if (!reviewSent) {
            poolController.releaseMainSlot(ready = true)
            onStatusNotice(null)
            return ReviewDecision.Complete(buildFallbackSummary(state, snapshot, executorSummary))
        }

        if (reviewSnap.errorText != null && reviewSnap.answerText.isBlank()) {
            poolController.releaseMainSlot(ready = true)
            onStatusNotice(null)
            return ReviewDecision.Error(reviewSnap.errorText)
        }

        val review = TaskAgentProtocol.parseCommanderReview(reviewSnap.answerText, reviewSnap.thoughtText)
        val decision = when {
            review.status == "need_human" -> ReviewDecision.NeedHuman(
                review.reason ?: "Требуется ручной вход или подтверждение на сайте."
            )
            review.status == "continue" && stepsRemaining > 0 ->
                ReviewDecision.Continue(
                    review.nextSubgoal?.takeIf { it.isNotBlank() }
                        ?: "Перейти к цели задачи на целевом сайте и собрать данные"
                )
            else -> {
                val cleanFinal = review.finalAnswer
                    ?.takeIf { it.isNotBlank() && !TaskAgentProtocol.looksLikeRawJson(it) }
                    ?: synthesizePlainTextFinalAnswerPlayground(
                        poolController = poolController,
                        state = state,
                        snapshot = snapshot,
                        executorSummary = executorSummary,
                        screenshotBase64 = screenshotBase64,
                        onThoughtDelta = onThoughtDelta
                    )
                    ?: buildFallbackSummary(state, snapshot, executorSummary)
                ReviewDecision.Complete(cleanFinal)
            }
        }
        poolController.releaseMainSlot(ready = true)
        onStatusNotice(null)
        return decision
    }

    private suspend fun synthesizePlainTextFinalAnswerPlayground(
        poolController: com.example.ui.webview.TaskPlaygroundPoolController,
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
        val sendRes = poolController.mainController.sendPromptToPlayground(
            PlaygroundSendConfig(
                promptText = summaryPrompt,
                attachments = atts,
                modelLabel = "4 Hydrogen",
                thinkingLevel = state.commanderThinking,
                systemInstruction = "Отвечай пользователю понятно и подробно на русском языке, без JSON.",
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
        return snap.answerText
            .trim()
            .takeIf { it.isNotBlank() && !TaskAgentProtocol.looksLikeRawJson(it) }
    }

    private suspend fun awaitPlaygroundDone(
        controller: StudioWebViewController,
        beforeTurnCount: Int,
        thoughtPrefix: String = "",
        onThoughtDelta: (String) -> Unit
    ): com.example.ui.webview.PlaygroundPollSnapshot {
        var lastThoughtLen = 0
        var lastAnswerLen = 0
        var sentPrefix = false
        var stableIdleCount = 0
        var latest = com.example.ui.webview.PlaygroundPollSnapshot()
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
}
