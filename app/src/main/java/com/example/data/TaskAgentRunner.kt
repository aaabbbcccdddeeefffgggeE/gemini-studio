package com.example.data

import com.example.model.BrowserActionResponse
import com.example.model.DomSnapshot
import com.example.model.TaskAgentPhase
import com.example.model.TaskAgentState
import com.example.model.TaskStepLog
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
        browserController: TaskBrowserController,
        onStateChange: (TaskAgentState) -> Unit,
        onThoughtDelta: (String) -> Unit,
        onStatusNotice: (String?) -> Unit,
        onCompleted: (finalAnswer: String, finalState: TaskAgentState) -> Unit,
        onError: (errorMessage: String, finalState: TaskAgentState) -> Unit
    ) {
        var state = initialState.copy(
            hasActiveBrowserSession = true,
            pauseReason = null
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
                            onThoughtDelta("Hydrogen (High): ${planRes.thoughtText}\n\n")
                        }
                        val plan = TaskAgentProtocol.parseCommanderPlan(planRes.text, planRes.thoughtText)
                        val logs = state.stepLogs + TaskStepLog(
                            stepNumber = state.stepCount,
                            actor = "4 Hydrogen · High",
                            summary = "План: ${plan.planSummary}",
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
                                    actor = "4 Hydrogen",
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
                    pageTitle = snapshot.title.ifBlank { state.pageTitle }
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

                val execRes = GeminiApiClient.generateStructuredStep(
                    apiKey = apiKey,
                    modelId = state.executorModelId,
                    promptText = execPrompt,
                    systemInstruction = TaskAgentProtocol.EXECUTOR_SYSTEM_INSTRUCTION,
                    thinkingLevel = state.executorThinking,
                    screenshotJpegBase64 = screenshot,
                    includeThoughts = true,
                    expectJson = true,
                    onRetryNotice = onStatusNotice
                )

                val action = when (execRes) {
                    is StructuredStepResult.Failure -> {
                        val failed = state.copy(phase = TaskAgentPhase.ERROR)
                        onError(execRes.message, failed)
                        return
                    }
                    is StructuredStepResult.Success -> {
                        onStatusNotice(null)
                        val parsed = TaskAgentProtocol.parseBrowserAction(execRes.text, execRes.thoughtText)
                        val thoughtSnippet = parsed.thought.ifBlank { execRes.thoughtText }
                        if (thoughtSnippet.isNotBlank()) {
                            onThoughtDelta("Шаг $currentStep (3.8 Flash · Med): $thoughtSnippet\n")
                        }
                        parsed
                    }
                }

                when (action.action) {
                    "need_human" -> {
                        val reason = action.reason
                            ?: "Сайт требует ручного входа, капчи или подтверждения cookies."
                        val paused = state.copy(
                            phase = TaskAgentPhase.PAUSED_FOR_HUMAN,
                            isBrowserVisible = true,
                            pauseReason = reason,
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "3.8 Flash",
                                summary = "Пауза: $reason",
                                url = snapshot.url,
                                isPauseOrError = true
                            )
                        )
                        onStateChange(paused)
                        return
                    }

                    "done" -> {
                        val report = action.result ?: action.thought
                        state = state.copy(
                            phase = TaskAgentPhase.REVIEWING,
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "3.8 Flash · Med",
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
                                        actor = "4 Hydrogen",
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
                                        actor = "4 Hydrogen · High",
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
                                        actor = "4 Hydrogen · High",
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
                        val execOutcome = browserController.executeAction(action, snapshot)
                        val afterSnapshot = browserController.extractDomSnapshot()
                        state = state.copy(
                            currentUrl = afterSnapshot.url.ifBlank { state.currentUrl },
                            pageTitle = afterSnapshot.title.ifBlank { state.pageTitle },
                            stepLogs = state.stepLogs + TaskStepLog(
                                stepNumber = currentStep,
                                actor = "3.8 Flash · Med",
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
                                            actor = "4 Hydrogen",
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
                                                actor = "4 Hydrogen · High",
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
                                            actor = "4 Hydrogen · High",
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
            onRetryNotice = onStatusNotice
        )
        return when (res) {
            is StructuredStepResult.Failure -> ReviewDecision.Error(res.message)
            is StructuredStepResult.Success -> {
                onStatusNotice(null)
                if (res.thoughtText.isNotBlank()) {
                    onThoughtDelta("\nHydrogen (High): ${res.thoughtText}\n")
                }
                val review = TaskAgentProtocol.parseCommanderReview(res.text, res.thoughtText)
                when {
                    review.status == "need_human" -> ReviewDecision.NeedHuman(
                        review.reason ?: "Требуется ручной вход или подтверждение на сайте."
                    )
                    review.status == "continue" && !review.nextSubgoal.isNullOrBlank() && stepsRemaining > 0 ->
                        ReviewDecision.Continue(review.nextSubgoal)
                    else -> ReviewDecision.Complete(
                        review.finalAnswer ?: buildFallbackSummary(state, snapshot, executorSummary)
                    )
                }
            }
        }
    }

    private fun buildFallbackSummary(
        state: TaskAgentState,
        snapshot: DomSnapshot,
        extra: String = ""
    ): String = buildString {
        appendLine("Задача завершена (последняя открытая страница: ${snapshot.url.ifBlank { state.currentUrl }}).")
        if (extra.isNotBlank()) {
            appendLine()
            appendLine(extra)
        }
        if (snapshot.visibleText.isNotBlank()) {
            appendLine()
            appendLine(snapshot.visibleText.take(1200))
        }
    }
}
