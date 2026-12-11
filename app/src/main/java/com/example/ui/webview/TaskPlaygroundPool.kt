package com.example.ui.webview

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.model.PoolSlotStatus
import com.example.model.TaskEngineProfile
import com.example.model.TaskPoolSlot
import com.example.model.TaskPoolState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class TaskPlaygroundPoolController {
    val mainController = StudioWebViewController()
    val low1Controller = StudioWebViewController()
    val low2Controller = StudioWebViewController()
    val arenaController = StudioWebViewController()

    private val _poolState = MutableStateFlow(TaskPoolState())
    val poolState: StateFlow<TaskPoolState> = _poolState.asStateFlow()

    @Volatile
    var preferredGoogleAuthUser: String = ""
        private set

    fun setPreferredGoogleAuthUser(authUser: String) {
        val normalized = PlaygroundWebBridge.normalizeAuthUserValue(authUser)
        preferredGoogleAuthUser = normalized
        mainController.preferredGoogleAuthUser = normalized
        low1Controller.preferredGoogleAuthUser = normalized
        low2Controller.preferredGoogleAuthUser = normalized
        // Intentionally never touch arenaController when switching Google accounts
    }

    suspend fun syncAiStudioSlotsForAccount(
        profile: TaskEngineProfile,
        authUser: String
    ) {
        val normalized = PlaygroundWebBridge.normalizeAuthUserValue(authUser)
        setPreferredGoogleAuthUser(normalized)
        val aiStudioSlots = when (profile) {
            TaskEngineProfile.HYDROGEN_ARENA_HAIKU -> listOf(TaskPoolSlot.MAIN to false)
            TaskEngineProfile.HYDROGEN_LIVE_THINKING -> listOf(
                TaskPoolSlot.MAIN to false,
                TaskPoolSlot.LOW_1 to true
            )
            TaskEngineProfile.HYDROGEN_HIGH_SOLO -> listOf(
                TaskPoolSlot.MAIN to false,
                TaskPoolSlot.LOW_1 to true,
                TaskPoolSlot.LOW_2 to true
            )
        }
        for ((slot, temp) in aiStudioSlots) {
            val ctrl = controllerFor(slot)
            if (!ctrl.hasAttachedWebView()) continue
            if (_poolState.value.statusFor(slot) == PoolSlotStatus.BUSY) continue
            if (ctrl.bootedGoogleAuthUser != normalized) {
                _poolState.update { it.withSlotStatus(slot, PoolSlotStatus.LOADING) }
                ctrl.openNewPlaygroundChat(temporary = temp)
            }
        }
    }

    fun controllerFor(slot: TaskPoolSlot): StudioWebViewController = when (slot) {
        TaskPoolSlot.MAIN -> mainController
        TaskPoolSlot.LOW_1 -> low1Controller
        TaskPoolSlot.LOW_2 -> low2Controller
        TaskPoolSlot.ARENA -> arenaController
    }

    fun onSlotPageStarted(slot: TaskPoolSlot, url: String?) {
        val currentStatus = _poolState.value.statusFor(slot)
        if (currentStatus == PoolSlotStatus.BUSY) return
        val next = if (slot != TaskPoolSlot.ARENA &&
            url?.contains("accounts.google.com", ignoreCase = true) == true
        ) {
            PoolSlotStatus.LOGIN_REQUIRED
        } else {
            PoolSlotStatus.LOADING
        }
        _poolState.update { it.withSlotStatus(slot, next) }
    }

    suspend fun refreshSlotReadiness(slot: TaskPoolSlot): PoolSlotStatus {
        val controller = controllerFor(slot)
        if (!controller.hasAttachedWebView()) {
            return _poolState.value.statusFor(slot)
        }
        if (_poolState.value.statusFor(slot) == PoolSlotStatus.BUSY) {
            return PoolSlotStatus.BUSY
        }
        if (slot == TaskPoolSlot.ARENA) {
            val webView = controller.internalWebViewOrNull() ?: return _poolState.value.statusFor(slot)
            val arenaReadiness = ArenaWebBridge.inspectReadiness(webView)
            val mapped = mapArenaReadinessToSlotStatus(arenaReadiness.status)
            _poolState.update { it.withSlotStatus(slot, mapped) }
            return mapped
        }
        val readiness = controller.inspectPlaygroundReadiness()
        val mapped = mapReadinessToSlotStatus(readiness.status)
        _poolState.update { it.withSlotStatus(slot, mapped) }
        return mapped
    }

    suspend fun warmUpPool(
        profile: TaskEngineProfile = TaskEngineProfile.HYDROGEN_ARENA_HAIKU,
        timeoutPerSlotMs: Long = 18_000L
    ): TaskPoolState {
        _poolState.update { it.copy(isWarmingUp = true) }

        val requiredControllers = when (profile) {
            TaskEngineProfile.HYDROGEN_ARENA_HAIKU -> listOf(mainController, arenaController)
            TaskEngineProfile.HYDROGEN_LIVE_THINKING -> listOf(mainController, low1Controller)
            TaskEngineProfile.HYDROGEN_HIGH_SOLO -> listOf(mainController, low1Controller, low2Controller)
        }
        var waitAttach = 0
        while (requiredControllers.any { !it.hasAttachedWebView() } && waitAttach < 16) {
            delay(200L)
            waitAttach++
        }

        coroutineScope {
            when (profile) {
                TaskEngineProfile.HYDROGEN_ARENA_HAIKU -> {
                    val mainJob = async { warmUpSlot(TaskPoolSlot.MAIN, temporary = false, timeoutMs = timeoutPerSlotMs) }
                    val arenaJob = async { warmUpArenaSlot(timeoutMs = timeoutPerSlotMs) }
                    mainJob.await()
                    arenaJob.await()
                }
                TaskEngineProfile.HYDROGEN_LIVE_THINKING -> {
                    val mainJob = async { warmUpSlot(TaskPoolSlot.MAIN, temporary = false, timeoutMs = timeoutPerSlotMs) }
                    val low1Job = async { warmUpSlot(TaskPoolSlot.LOW_1, temporary = true, timeoutMs = timeoutPerSlotMs) }
                    mainJob.await()
                    low1Job.await()
                }
                TaskEngineProfile.HYDROGEN_HIGH_SOLO -> {
                    val mainJob = async { warmUpSlot(TaskPoolSlot.MAIN, temporary = false, timeoutMs = timeoutPerSlotMs) }
                    val low1Job = async { warmUpSlot(TaskPoolSlot.LOW_1, temporary = true, timeoutMs = timeoutPerSlotMs) }
                    val low2Job = async { warmUpSlot(TaskPoolSlot.LOW_2, temporary = true, timeoutMs = timeoutPerSlotMs) }
                    mainJob.await()
                    low1Job.await()
                    low2Job.await()
                }
            }
        }

        _poolState.update { it.copy(isWarmingUp = false) }
        return _poolState.value
    }

    private suspend fun warmUpArenaSlot(timeoutMs: Long) {
        val webView = arenaController.internalWebViewOrNull()
        if (webView == null) {
            _poolState.update { it.withSlotStatus(TaskPoolSlot.ARENA, PoolSlotStatus.UNINITIALIZED) }
            return
        }
        if (_poolState.value.statusFor(TaskPoolSlot.ARENA) == PoolSlotStatus.BUSY) return
        var readiness = ArenaWebBridge.inspectReadiness(webView)
        if (readiness.status == ArenaStatus.WRONG_PAGE) {
            _poolState.update { it.withSlotStatus(TaskPoolSlot.ARENA, PoolSlotStatus.LOADING) }
            ArenaWebBridge.openDirectChat(webView)
            delay(500L)
            readiness = ArenaWebBridge.awaitReady(webView, timeoutMs)
        } else if (readiness.status == ArenaStatus.LOADING) {
            _poolState.update { it.withSlotStatus(TaskPoolSlot.ARENA, PoolSlotStatus.LOADING) }
            readiness = ArenaWebBridge.awaitReady(webView, timeoutMs)
        }
        if (readiness.status == ArenaStatus.READY) {
            ArenaWebBridge.skipRandomBattleIfPresent(webView)
            if (!readiness.isDirectMode && readiness.turnCount > 0) {
                _poolState.update { it.withSlotStatus(TaskPoolSlot.ARENA, PoolSlotStatus.LOADING) }
                ArenaWebBridge.openDirectChat(webView)
                delay(550L)
                readiness = ArenaWebBridge.awaitReady(webView, timeoutMs)
            }
            if (readiness.status == ArenaStatus.READY &&
                (!ArenaWebBridge.isHaikuModelLabel(readiness.selectedModel) || !readiness.isDirectMode || readiness.hasMultipleModels)
            ) {
                val confirmed = ArenaWebBridge.ensureDirectClaudeHaikuHigh(webView)
                val postReadiness = ArenaWebBridge.inspectReadiness(webView)
                readiness = if (ArenaWebBridge.isHaikuModelLabel(confirmed) &&
                    postReadiness.selectedModel.startsWith("ICON_SINGLE", ignoreCase = true) &&
                    postReadiness.isDirectMode &&
                    !postReadiness.hasMultipleModels
                ) {
                    postReadiness.copy(selectedModel = confirmed)
                } else {
                    postReadiness
                }
            }
        }
        _poolState.update {
            it.withSlotStatus(TaskPoolSlot.ARENA, mapArenaReadinessToSlotStatus(readiness.status))
        }
    }

    private suspend fun warmUpSlot(
        slot: TaskPoolSlot,
        temporary: Boolean,
        timeoutMs: Long
    ) {
        if (slot == TaskPoolSlot.ARENA) {
            warmUpArenaSlot(timeoutMs)
            return
        }
        val controller = controllerFor(slot)
        if (!controller.hasAttachedWebView()) {
            _poolState.update { it.withSlotStatus(slot, PoolSlotStatus.UNINITIALIZED) }
            return
        }
        if (_poolState.value.statusFor(slot) == PoolSlotStatus.BUSY) return

        var readiness = controller.inspectPlaygroundReadiness()
        val targetWrongTemp = temporary && !readiness.url.contains("temporary=true", ignoreCase = true)
        val dirtyNonTemp = !temporary && readiness.url.contains("temporary=true", ignoreCase = true)
        val staleAccount = controller.bootedGoogleAuthUser != preferredGoogleAuthUser
        val hasStaleTurns = readiness.turnCount > 0
        if (readiness.status == PlaygroundStatus.WRONG_PAGE || targetWrongTemp || dirtyNonTemp || staleAccount || hasStaleTurns) {
            _poolState.update { it.withSlotStatus(slot, PoolSlotStatus.LOADING) }
            controller.openNewPlaygroundChat(temporary = temporary)
            delay(400L)
        }
        if (readiness.status != PlaygroundStatus.READY || targetWrongTemp || dirtyNonTemp || staleAccount || hasStaleTurns) {
            _poolState.update { it.withSlotStatus(slot, PoolSlotStatus.LOADING) }
            readiness = controller.awaitPlaygroundReady(timeoutMs)
        }
        _poolState.update { it.withSlotStatus(slot, mapReadinessToSlotStatus(readiness.status)) }
    }

    suspend fun ensureMainReadyForPlanning(timeoutMs: Long = 18_000L): PlaygroundReadiness {
        _poolState.update { it.withSlotStatus(TaskPoolSlot.MAIN, PoolSlotStatus.LOADING) }
        var readiness = mainController.inspectPlaygroundReadiness()
        val needsFreshChat = readiness.status == PlaygroundStatus.WRONG_PAGE ||
            readiness.turnCount > 0 ||
            readiness.url.contains("temporary=true", ignoreCase = true) ||
            mainController.bootedGoogleAuthUser != preferredGoogleAuthUser
        if (needsFreshChat) {
            mainController.openNewPlaygroundChat(temporary = false)
            delay(400L)
            readiness = mainController.awaitPlaygroundReady(timeoutMs)
        } else if (readiness.status != PlaygroundStatus.READY && readiness.status != PlaygroundStatus.LOGIN_REQUIRED) {
            readiness = mainController.awaitPlaygroundReady(timeoutMs)
        }
        val status = if (readiness.status == PlaygroundStatus.READY) {
            PoolSlotStatus.BUSY
        } else {
            mapReadinessToSlotStatus(readiness.status)
        }
        _poolState.update { it.withSlotStatus(TaskPoolSlot.MAIN, status) }
        return readiness
    }

    suspend fun ensureMainReadyForReview(
        plannerChatUrl: String?,
        timeoutMs: Long = 16_000L
    ): PlaygroundReadiness {
        var readiness = mainController.inspectPlaygroundReadiness()
        val hasInMemoryChat = readiness.status == PlaygroundStatus.READY &&
            !readiness.url.contains("temporary=true", ignoreCase = true) &&
            mainController.bootedGoogleAuthUser == preferredGoogleAuthUser &&
            readiness.turnCount > 0
        if (!hasInMemoryChat) {
            val savedUrl = plannerChatUrl
                ?.takeIf { it.startsWith("http") && !it.contains("temporary=true") && !it.contains("/new_chat") }
            if (savedUrl != null) {
                mainController.openPlaygroundUrl(savedUrl)
            } else {
                mainController.openNewPlaygroundChat(temporary = false)
            }
            delay(450L)
            readiness = mainController.awaitPlaygroundReady(timeoutMs)
        }
        val status = if (readiness.status == PlaygroundStatus.READY) {
            PoolSlotStatus.BUSY
        } else {
            mapReadinessToSlotStatus(readiness.status)
        }
        _poolState.update { it.withSlotStatus(TaskPoolSlot.MAIN, status) }
        return readiness
    }

    suspend fun ensureArenaReadyForOrchestration(
        startFresh: Boolean = false,
        timeoutMs: Long = 20_000L
    ): ArenaReadiness {
        val webView = arenaController.internalWebViewOrNull()
            ?: return ArenaReadiness(status = ArenaStatus.LOADING)
        _poolState.update { it.withSlotStatus(TaskPoolSlot.ARENA, PoolSlotStatus.LOADING) }
        var readiness = ArenaWebBridge.inspectReadiness(webView)
        if (startFresh || readiness.status == ArenaStatus.WRONG_PAGE || (!readiness.isDirectMode && readiness.turnCount > 0)) {
            if (startFresh || readiness.turnCount > 0 || readiness.status == ArenaStatus.WRONG_PAGE) {
                ArenaWebBridge.openDirectChat(webView)
                delay(500L)
            }
            readiness = ArenaWebBridge.awaitReady(webView, timeoutMs)
        } else if (readiness.status == ArenaStatus.LOADING) {
            readiness = ArenaWebBridge.awaitReady(webView, timeoutMs)
        }
        if (readiness.status == ArenaStatus.READY) {
            ArenaWebBridge.skipRandomBattleIfPresent(webView)
            if (!ArenaWebBridge.isHaikuModelLabel(readiness.selectedModel) || !readiness.isDirectMode || readiness.hasMultipleModels) {
                val confirmed = ArenaWebBridge.ensureDirectClaudeHaikuHigh(webView)
                val postReadiness = ArenaWebBridge.inspectReadiness(webView)
                readiness = if (ArenaWebBridge.isHaikuModelLabel(confirmed) &&
                    postReadiness.selectedModel.startsWith("ICON_SINGLE", ignoreCase = true) &&
                    postReadiness.isDirectMode &&
                    !postReadiness.hasMultipleModels
                ) {
                    postReadiness.copy(selectedModel = confirmed)
                } else {
                    postReadiness
                }
            }
        }
        val nextStatus = if (readiness.status == ArenaStatus.READY) {
            PoolSlotStatus.BUSY
        } else {
            mapArenaReadinessToSlotStatus(readiness.status)
        }
        _poolState.update { it.withSlotStatus(TaskPoolSlot.ARENA, nextStatus) }
        return readiness
    }

    fun releaseMainSlot(ready: Boolean = true) {
        _poolState.update {
            it.withSlotStatus(
                TaskPoolSlot.MAIN,
                if (ready) PoolSlotStatus.READY else PoolSlotStatus.LOADING
            )
        }
    }

    fun releaseArenaSlot(ready: Boolean = true) {
        _poolState.update {
            it.withSlotStatus(
                TaskPoolSlot.ARENA,
                if (ready) PoolSlotStatus.READY else PoolSlotStatus.LOADING
            )
        }
    }

    fun resetMainInBackground(scope: CoroutineScope) {
        _poolState.update { it.withSlotStatus(TaskPoolSlot.MAIN, PoolSlotStatus.LOADING) }
        scope.launch {
            if (!mainController.hasAttachedWebView()) return@launch
            mainController.openNewPlaygroundChat(temporary = false)
            delay(400L)
            val readiness = mainController.awaitPlaygroundReady(16_000L)
            _poolState.update { it.withSlotStatus(TaskPoolSlot.MAIN, mapReadinessToSlotStatus(readiness.status)) }
        }
    }

    fun selectCandidateLowSlot(state: TaskPoolState = _poolState.value): TaskPoolSlot {
        val preferred = if (state.activeLowSlot == TaskPoolSlot.LOW_2) TaskPoolSlot.LOW_2 else TaskPoolSlot.LOW_1
        val alternate = preferred.otherLow()
        val prefStatus = state.statusFor(preferred)
        val altStatus = state.statusFor(alternate)
        return when {
            prefStatus == PoolSlotStatus.READY -> preferred
            altStatus == PoolSlotStatus.READY -> alternate
            prefStatus == PoolSlotStatus.LOADING -> preferred
            altStatus == PoolSlotStatus.LOADING -> alternate
            else -> preferred
        }
    }

    suspend fun acquireReadyLow1Slot(timeoutMs: Long = 18_000L): TaskPoolSlot? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!low1Controller.hasAttachedWebView()) {
                delay(250L)
                continue
            }
            val readiness = low1Controller.inspectPlaygroundReadiness()
            val mapped = mapReadinessToSlotStatus(readiness.status)
            _poolState.update { it.withSlotStatus(TaskPoolSlot.LOW_1, mapped) }
            if (readiness.status == PlaygroundStatus.LOGIN_REQUIRED) return null
            if (readiness.status == PlaygroundStatus.READY) {
                val wrongMode = !readiness.url.contains("temporary=true", ignoreCase = true) ||
                    readiness.turnCount > 0 ||
                    low1Controller.bootedGoogleAuthUser != preferredGoogleAuthUser
                if (wrongMode) {
                    _poolState.update { it.withSlotStatus(TaskPoolSlot.LOW_1, PoolSlotStatus.LOADING) }
                    low1Controller.openNewPlaygroundChat(temporary = true)
                    delay(400L)
                    continue
                }
                _poolState.update {
                    it.withSlotStatus(TaskPoolSlot.LOW_1, PoolSlotStatus.BUSY)
                        .copy(activeLowSlot = TaskPoolSlot.LOW_1)
                }
                return TaskPoolSlot.LOW_1
            }
            if (readiness.status == PlaygroundStatus.WRONG_PAGE) {
                _poolState.update { it.withSlotStatus(TaskPoolSlot.LOW_1, PoolSlotStatus.LOADING) }
                low1Controller.openNewPlaygroundChat(temporary = true)
                delay(400L)
            }
            delay(300L)
        }
        return null
    }

    suspend fun acquireNextReadyLowSlot(timeoutMs: Long = 18_000L): TaskPoolSlot? {
        val deadline = System.currentTimeMillis() + timeoutMs
        val preferred = selectCandidateLowSlot()
        val alternate = preferred.otherLow()

        suspend fun tryClaim(slot: TaskPoolSlot): TaskPoolSlot? {
            val controller = controllerFor(slot)
            if (!controller.hasAttachedWebView()) return null
            val readiness = controller.inspectPlaygroundReadiness()
            val status = mapReadinessToSlotStatus(readiness.status)
            _poolState.update { it.withSlotStatus(slot, status) }
            if (readiness.status == PlaygroundStatus.READY) {
                val wrongMode = !readiness.url.contains("temporary=true", ignoreCase = true) ||
                    readiness.turnCount > 0 ||
                    controller.bootedGoogleAuthUser != preferredGoogleAuthUser
                if (wrongMode) {
                    _poolState.update { it.withSlotStatus(slot, PoolSlotStatus.LOADING) }
                    controller.openNewPlaygroundChat(temporary = true)
                    delay(400L)
                    return null
                }
                _poolState.update {
                    it.withSlotStatus(slot, PoolSlotStatus.BUSY).copy(activeLowSlot = slot)
                }
                return slot
            }
            if (readiness.status == PlaygroundStatus.WRONG_PAGE) {
                _poolState.update { it.withSlotStatus(slot, PoolSlotStatus.LOADING) }
                controller.openNewPlaygroundChat(temporary = true)
                delay(400L)
            }
            return null
        }

        while (System.currentTimeMillis() < deadline) {
            tryClaim(preferred)?.let { return it }
            tryClaim(alternate)?.let { return it }

            val snap = _poolState.value
            if (snap.low1Status == PoolSlotStatus.LOGIN_REQUIRED &&
                snap.low2Status == PoolSlotStatus.LOGIN_REQUIRED
            ) {
                return null
            }
            delay(300L)
        }
        return null
    }

    fun releaseAndResetLowSlot(slot: TaskPoolSlot, scope: CoroutineScope) {
        if (slot == TaskPoolSlot.MAIN) {
            releaseMainSlot()
            return
        }
        if (slot == TaskPoolSlot.ARENA) {
            releaseArenaSlot()
            return
        }
        val nextSlot = slot.otherLow()
        _poolState.update {
            it.withSlotStatus(slot, PoolSlotStatus.LOADING)
                .copy(activeLowSlot = nextSlot)
        }
        scope.launch {
            val controller = controllerFor(slot)
            if (!controller.hasAttachedWebView()) {
                _poolState.update { it.withSlotStatus(slot, PoolSlotStatus.UNINITIALIZED) }
                return@launch
            }
            runCatching {
                controller.openNewPlaygroundChat(temporary = true)
                delay(450L)
                val readiness = controller.awaitPlaygroundReady(18_000L)
                _poolState.update { state ->
                    if (state.statusFor(slot) == PoolSlotStatus.BUSY) state
                    else state.withSlotStatus(slot, mapReadinessToSlotStatus(readiness.status))
                }
            }
        }
    }

    suspend fun reloadPoolAfterLogin(
        profile: TaskEngineProfile = TaskEngineProfile.HYDROGEN_ARENA_HAIKU
    ) {
        warmUpPool(profile = profile, timeoutPerSlotMs = 18_000L)
    }

    suspend fun stopAllGeneration() {
        listOf(TaskPoolSlot.MAIN, TaskPoolSlot.LOW_1, TaskPoolSlot.LOW_2).forEach { slot ->
            val ctrl = controllerFor(slot)
            if (ctrl.hasAttachedWebView()) {
                runCatching { ctrl.stopPlaygroundGeneration() }
            }
        }
        arenaController.internalWebViewOrNull()?.let { webView ->
            runCatching { ArenaWebBridge.stopGeneration(webView) }
        }
        _poolState.update { state ->
            var updated = state.copy(isWarmingUp = false)
            TaskPoolSlot.entries.forEach { slot ->
                if (updated.statusFor(slot) == PoolSlotStatus.BUSY) {
                    updated = updated.withSlotStatus(slot, PoolSlotStatus.READY)
                }
            }
            updated
        }
    }

    companion object {
        fun mapReadinessToSlotStatus(status: PlaygroundStatus): PoolSlotStatus = when (status) {
            PlaygroundStatus.READY -> PoolSlotStatus.READY
            PlaygroundStatus.LOGIN_REQUIRED -> PoolSlotStatus.LOGIN_REQUIRED
            PlaygroundStatus.LOADING, PlaygroundStatus.WRONG_PAGE -> PoolSlotStatus.LOADING
        }

        fun mapArenaReadinessToSlotStatus(status: ArenaStatus): PoolSlotStatus = when (status) {
            ArenaStatus.READY -> PoolSlotStatus.READY
            ArenaStatus.CHALLENGE_REQUIRED -> PoolSlotStatus.LOGIN_REQUIRED
            ArenaStatus.LOADING, ArenaStatus.WRONG_PAGE -> PoolSlotStatus.LOADING
        }
    }
}

@Composable
fun TaskPlaygroundPoolHost(
    poolController: TaskPlaygroundPoolController,
    engineProfile: TaskEngineProfile = TaskEngineProfile.HYDROGEN_ARENA_HAIKU,
    preferredGoogleAuthUser: String = "",
    keepAliveInBackground: Boolean = false,
    onSlotPageStarted: (TaskPoolSlot, String?) -> Unit,
    onSlotPageFinished: (TaskPoolSlot) -> Unit,
    modifier: Modifier = Modifier
) {
    val mainInitialUrl = PlaygroundWebBridge.buildChatUrl(temporary = false, authUser = preferredGoogleAuthUser)
    val tempInitialUrl = PlaygroundWebBridge.buildChatUrl(temporary = true, authUser = preferredGoogleAuthUser)
    // Hidden behind main UI with full layout bounds so Angular/React DOM/getBoundingClientRect checks always succeed
    Box(
        modifier = modifier
            .fillMaxSize()
            .zIndex(-3f)
    ) {
        when (engineProfile) {
            TaskEngineProfile.HYDROGEN_ARENA_HAIKU -> {
                PoolSlotWebView(
                    slot = TaskPoolSlot.MAIN,
                    initialUrl = mainInitialUrl,
                    controller = poolController.mainController,
                    keepAliveInBackground = keepAliveInBackground,
                    onPageStarted = { url -> onSlotPageStarted(TaskPoolSlot.MAIN, url) },
                    onPageFinished = { onSlotPageFinished(TaskPoolSlot.MAIN) }
                )
                PoolSlotWebView(
                    slot = TaskPoolSlot.ARENA,
                    initialUrl = ArenaWebBridge.ARENA_DIRECT_URL,
                    controller = poolController.arenaController,
                    keepAliveInBackground = keepAliveInBackground,
                    onPageStarted = { url -> onSlotPageStarted(TaskPoolSlot.ARENA, url) },
                    onPageFinished = { onSlotPageFinished(TaskPoolSlot.ARENA) }
                )
            }
            TaskEngineProfile.HYDROGEN_LIVE_THINKING -> {
                PoolSlotWebView(
                    slot = TaskPoolSlot.MAIN,
                    initialUrl = mainInitialUrl,
                    controller = poolController.mainController,
                    keepAliveInBackground = keepAliveInBackground,
                    onPageStarted = { url -> onSlotPageStarted(TaskPoolSlot.MAIN, url) },
                    onPageFinished = { onSlotPageFinished(TaskPoolSlot.MAIN) }
                )
                PoolSlotWebView(
                    slot = TaskPoolSlot.LOW_1,
                    initialUrl = tempInitialUrl,
                    controller = poolController.low1Controller,
                    keepAliveInBackground = keepAliveInBackground,
                    onPageStarted = { url -> onSlotPageStarted(TaskPoolSlot.LOW_1, url) },
                    onPageFinished = { onSlotPageFinished(TaskPoolSlot.LOW_1) }
                )
            }
            TaskEngineProfile.HYDROGEN_HIGH_SOLO -> {
                PoolSlotWebView(
                    slot = TaskPoolSlot.MAIN,
                    initialUrl = mainInitialUrl,
                    controller = poolController.mainController,
                    keepAliveInBackground = keepAliveInBackground,
                    onPageStarted = { url -> onSlotPageStarted(TaskPoolSlot.MAIN, url) },
                    onPageFinished = { onSlotPageFinished(TaskPoolSlot.MAIN) }
                )
                PoolSlotWebView(
                    slot = TaskPoolSlot.LOW_1,
                    initialUrl = tempInitialUrl,
                    controller = poolController.low1Controller,
                    keepAliveInBackground = keepAliveInBackground,
                    onPageStarted = { url -> onSlotPageStarted(TaskPoolSlot.LOW_1, url) },
                    onPageFinished = { onSlotPageFinished(TaskPoolSlot.LOW_1) }
                )
                PoolSlotWebView(
                    slot = TaskPoolSlot.LOW_2,
                    initialUrl = tempInitialUrl,
                    controller = poolController.low2Controller,
                    keepAliveInBackground = keepAliveInBackground,
                    onPageStarted = { url -> onSlotPageStarted(TaskPoolSlot.LOW_2, url) },
                    onPageFinished = { onSlotPageFinished(TaskPoolSlot.LOW_2) }
                )
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun PoolSlotWebView(
    slot: TaskPoolSlot,
    initialUrl: String,
    controller: StudioWebViewController,
    keepAliveInBackground: Boolean,
    onPageStarted: (String?) -> Unit,
    onPageFinished: () -> Unit
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestKeepAlive by rememberUpdatedState(keepAliveInBackground)
    var webViewInstance by remember(slot) { mutableStateOf<WebView?>(null) }
    var sessionKey by remember(slot) { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner, webViewInstance) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> webViewInstance?.onResume()
                Lifecycle.Event.ON_PAUSE -> {
                    if (!latestKeepAlive) {
                        webViewInstance?.onPause()
                    }
                    CookieManager.getInstance().flush()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    key(sessionKey) {
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .testTag("task_pool_webview_${slot.name.lowercase()}"),
            factory = { ctx ->
                WebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    val target = this
                    CookieManager.getInstance().apply {
                        setAcceptCookie(true)
                        setAcceptThirdPartyCookies(target, true)
                    }
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        allowContentAccess = true
                        allowFileAccess = false
                        mediaPlaybackRequiresUserGesture = false
                        useWideViewPort = true
                        loadWithOverviewMode = false
                        javaScriptCanOpenWindowsAutomatically = true
                        setSupportMultipleWindows(false)
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        cacheMode = WebSettings.LOAD_DEFAULT
                    }

                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            onPageStarted(url)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            CookieManager.getInstance().flush()
                            onPageFinished()
                        }

                        override fun doUpdateVisitedHistory(
                            view: WebView?,
                            url: String?,
                            isReload: Boolean
                        ) {
                            onPageFinished()
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?
                        ) {
                            if (request?.isForMainFrame == true) {
                                onPageFinished()
                            }
                        }

                        override fun onRenderProcessGone(
                            view: WebView?,
                            detail: RenderProcessGoneDetail?
                        ): Boolean {
                            (view?.parent as? ViewGroup)?.removeView(view)
                            view?.destroy()
                            webViewInstance = null
                            sessionKey += 1
                            return true
                        }
                    }

                    controller.attach(this, desktopMode = false, textZoomPercent = 100)
                    if (slot != TaskPoolSlot.ARENA) {
                        controller.bootedGoogleAuthUser = PlaygroundWebBridge.extractGoogleAuthUser(initialUrl)
                            ?.let(PlaygroundWebBridge::normalizeAuthUserValue)
                            ?: ""
                    }
                    loadUrl(initialUrl)
                    webViewInstance = this
                }
            }
        )
    }
}
