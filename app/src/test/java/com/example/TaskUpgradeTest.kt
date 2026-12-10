package com.example

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.example.data.TaskAgentProtocol
import com.example.data.TaskCheckpointStore
import com.example.model.DomElementInfo
import com.example.model.DomSnapshot
import com.example.model.TaskActionRecord
import com.example.model.TaskAgentPhase
import com.example.model.TaskAgentState
import com.example.model.TaskFactEntry
import com.example.model.TaskPlanStage
import com.example.model.TaskPlanStageStatus
import com.example.model.TaskScratchpad
import com.example.model.TaskStepLog
import com.example.ui.components.TaskAgentLiveCard
import com.example.ui.theme.StudioDockTheme
import com.example.ui.webview.TaskBrowserController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TaskUpgradeTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `taskScratchpad caps history, deduplicates failed targets, and formats prompt summary`() {
        var pad = TaskScratchpad()
        repeat(8) { idx ->
            pad = pad.recordAction(
                TaskActionRecord(
                    stepNumber = idx + 1,
                    action = "click",
                    target = "el#$idx",
                    outcome = "clicked $idx",
                    stateChanged = idx % 2 == 0
                )
            )
        }
        assertEquals(5, pad.lastActions.size)
        assertEquals(4, pad.lastActions.first().stepNumber)
        assertEquals(8, pad.lastActions.last().stepNumber)

        val sig = requireNotNull(
            TaskScratchpad.buildTargetSignature("https://example.com/cart?a=1#frag", 4, 200, 300)
        )
        assertEquals("el[4]@example.com/cart", sig)
        pad = pad.recordFailedTarget(sig).recordFailedTarget(sig)
        assertEquals(1, pad.failedTargets.size)

        pad = pad.recordVisitedUrl("https://example.com/cart")
            .recordFacts(mapOf("Цена" to "1990 ₽"))
        val summary = pad.toPromptSummary()
        assertTrue(summary.contains("Цена: 1990 ₽"))
        assertTrue(summary.contains("el[4]@example.com/cart"))
        assertTrue(summary.contains("https://example.com/cart"))
    }

    @Test
    fun `domDiff returns compact diff on same url and full snapshot after navigation`() {
        val el1 = DomElementInfo(
            id = 1,
            tag = "button",
            role = "button",
            type = "",
            label = "Купить",
            value = "",
            href = "",
            cx = 100,
            cy = 200,
            left = 50,
            top = 180,
            right = 150,
            bottom = 220
        )
        val el2 = DomElementInfo(
            id = 2,
            tag = "a",
            role = "link",
            type = "",
            label = "Корзина",
            value = "",
            href = "/cart",
            cx = 300,
            cy = 120,
            left = 250,
            top = 100,
            right = 350,
            bottom = 140
        )
        val prev = DomSnapshot(
            url = "https://shop.example/item",
            title = "Товар",
            scrollY = 0,
            scrollHeight = 2000,
            viewportHeight = 1000,
            elements = listOf(el1),
            stateHash = TaskBrowserController.computeStateHash("https://shop.example/item", listOf(el1))
        )
        val sameUrlUpdated = DomSnapshot(
            url = "https://shop.example/item",
            title = "Товар",
            scrollY = 500,
            scrollHeight = 2000,
            viewportHeight = 1000,
            elements = listOf(el1, el2),
            stateHash = TaskBrowserController.computeStateHash("https://shop.example/item", listOf(el1, el2))
        )
        val diff = TaskBrowserController.computeDomDiff(prev, sameUrlUpdated)
        assertFalse(diff.isFullSnapshot)
        assertTrue(diff.addedOrChangedElements.any { it.id == 2 })
        assertEquals(50, diff.scrollPercent)

        val navigated = sameUrlUpdated.copy(
            url = "https://shop.example/checkout",
            elements = listOf(el2),
            stateHash = TaskBrowserController.computeStateHash("https://shop.example/checkout", listOf(el2))
        )
        val navDiff = TaskBrowserController.computeDomDiff(sameUrlUpdated, navigated)
        assertTrue(navDiff.isFullSnapshot)
    }

    @Test
    fun `som overlay renderer draws bounding boxes onto bitmap`() {
        val base = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888)
        base.eraseColor(Color.WHITE)
        val elements = listOf(
            DomElementInfo(
                id = 1,
                tag = "button",
                role = "button",
                type = "",
                label = "Поиск",
                value = "",
                href = "",
                cx = 500,
                cy = 300,
                left = 420,
                top = 260,
                right = 580,
                bottom = 340
            ),
            DomElementInfo(
                id = 2,
                tag = "input",
                role = "textbox",
                type = "text",
                label = "Запрос",
                value = "",
                href = "",
                cx = 200,
                cy = 100
            )
        )
        TaskBrowserController.drawSomOverlaysOnBitmap(base, elements)
        // Bounding box border pixel at (420/1000 * 400 = 168, 300/1000 * 600 = 180) should no longer be pure white
        assertTrue(base.getPixel(168, 180) != Color.WHITE)
    }

    @Test
    fun `protocol parses wait_for, caps batch at 3 actions, extracts facts and selfPlan, and injects scratchpad`() {
        val rawAction = """
            {
              "thought": "Ввожу запрос и жду результаты",
              "action": "type",
              "elementId": 1,
              "text": "кофеварка",
              "extractedFacts": {"Магазин": "DemoStore"},
              "actions": [
                {"action": "type", "elementId": 1, "text": "кофеварка"},
                {"action": "click", "elementId": 2},
                {"action": "wait_for", "text": "Результаты", "domIdleMs": 500, "timeoutMs": 6000},
                {"action": "scroll", "direction": "down"}
              ]
            }
        """.trimIndent()
        val parsed = TaskAgentProtocol.parseBrowserAction(rawAction)
        assertEquals(3, parsed.batchActions.size)
        assertEquals("wait_for", parsed.batchActions[2].action)
        assertEquals("Результаты", parsed.batchActions[2].text)
        assertEquals(500, parsed.batchActions[2].domIdleMs)
        assertEquals(6000, parsed.batchActions[2].timeoutMs)
        assertEquals("DemoStore", parsed.extractedFacts["Магазин"])

        val reviewRaw = """
            {
              "status": "continue",
              "nextSubgoal": "Открыть карточку товара",
              "selfPlan": ["Открыть товар", "Проверить цену"],
              "extractedFacts": {"Модель": "AeroPress"}
            }
        """.trimIndent()
        val review = TaskAgentProtocol.parseCommanderReview(reviewRaw)
        assertEquals("continue", review.status)
        assertEquals(listOf("Открыть товар", "Проверить цену"), review.selfPlan)
        assertEquals("AeroPress", review.extractedFacts["Модель"])

        val pad = TaskScratchpad(extractedFacts = listOf(TaskFactEntry("Модель", "AeroPress")))
        val snap = DomSnapshot(url = "https://store.example", title = "Store")
        val prompt = TaskAgentProtocol.buildExecutorStepPrompt(
            userGoal = "Найти AeroPress",
            subgoal = "Выбрать товар",
            snapshot = snap,
            recentLogs = emptyList(),
            stepNumber = 2,
            scratchpad = pad
        )
        assertTrue(prompt.contains("Модель: AeroPress"))
    }

    @Test
    fun `checkpoint store round-trips active state, scratchpad, stages, and logs`() {
        val original = TaskAgentState(
            phase = TaskAgentPhase.EXECUTING_STEP,
            goal = "Проверить расписание поездов",
            planSummary = "Открыть сайт и найти рейс",
            selfPlanLines = listOf("Открыть расписание", "Выбрать дату"),
            currentSubgoal = "Ввести город отправления",
            stepCount = 4,
            softStepBudget = 25,
            currentUrl = "https://rail.example/search",
            pageTitle = "Поиск билетов",
            targetMessageId = "msg-42",
            plannerChatUrl = "https://aistudio.google.com/prompts/abc",
            scratchpad = TaskScratchpad(
                visitedUrls = listOf("https://rail.example/search"),
                extractedFacts = listOf(TaskFactEntry("Маршрут", "Москва - Казань")),
                failedTargets = listOf("el[9]@rail.example/search"),
                lastActions = listOf(TaskActionRecord(4, "click", "id=3", "ok", true))
            ),
            planStages = listOf(
                TaskPlanStage(1, "Поиск", TaskPlanStageStatus.ACTIVE, "Ввод города")
            ),
            stepLogs = listOf(
                TaskStepLog(4, "Браузер", "Клик по полю", url = "https://rail.example/search")
            )
        )
        val json = TaskCheckpointStore.encodeCheckpointJson(original)
        val restored = TaskCheckpointStore.decodeCheckpointJson(json)
        assertNotNull(restored)
        assertEquals(TaskAgentPhase.PAUSED_BY_USER, restored!!.phase)
        assertTrue(restored.hasResumableCheckpoint)
        assertEquals("Проверить расписание поездов", restored.goal)
        assertEquals(4, restored.stepCount)
        assertEquals("Москва - Казань", restored.scratchpad.extractedFacts.first().value)
        assertEquals("el[9]@rail.example/search", restored.scratchpad.failedTargets.first())
        assertEquals(1, restored.planStages.size)
        assertEquals(1, restored.stepLogs.size)
    }

    @Test
    fun `taskAgentLiveCard renders checkpoint badge and scratchpad extracted facts`() {
        val state = TaskAgentState(
            phase = TaskAgentPhase.PAUSED_BY_USER,
            goal = "Сравнить цены на билеты",
            stepCount = 3,
            hasResumableCheckpoint = true,
            pauseReason = "Подтвердите вход",
            scratchpad = TaskScratchpad(
                extractedFacts = listOf(
                    TaskFactEntry("Мин. цена", "4 250 ₽"),
                    TaskFactEntry("Рейс", "SU-102")
                )
            )
        )
        composeRule.setContent {
            StudioDockTheme {
                TaskAgentLiveCard(
                    taskState = state,
                    onOpenBrowser = {},
                    onPauseAndTakeOver = {},
                    onResume = {},
                    onStop = {}
                )
            }
        }
        composeRule.onNodeWithTag("task_agent_live_card").assertIsDisplayed()
        composeRule.onNodeWithTag("task_checkpoint_badge").assertIsDisplayed()
        composeRule.onNodeWithTag("task_scratchpad_facts_card").assertIsDisplayed()
        composeRule.onNodeWithText("4 250 ₽").assertIsDisplayed()
    }
}
