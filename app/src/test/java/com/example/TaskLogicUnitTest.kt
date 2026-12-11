package com.example

import com.example.model.DomElementInfo
import com.example.model.DomSnapshot
import com.example.model.TaskActionRecord
import com.example.model.TaskScratchpad
import com.example.ui.webview.TaskBrowserController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskLogicUnitTest {

    @Test
    fun `taskScratchpad caps history, deduplicates failed targets, and formats summary`() {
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
    fun `domDiff returns compact diff on same url and full snapshot on navigation`() {
        val el1 = DomElementInfo(1, "button", "button", "", "Купить", "", "", 100, 200, 50, 180, 150, 220)
        val el2 = DomElementInfo(2, "a", "link", "", "Корзина", "", "/cart", 300, 120, 250, 100, 350, 140)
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
        assertTrue(TaskBrowserController.computeDomDiff(sameUrlUpdated, navigated).isFullSnapshot)
    }

    @Test
    fun `cookie isolation protects google youtube and arena while extracting third-party origins`() {
        assertTrue(TaskBrowserController.isProtectedSharedAuthHost("accounts.google.com"))
        assertTrue(TaskBrowserController.isProtectedSharedAuthHost("aistudio.google.com"))
        assertTrue(TaskBrowserController.isProtectedSharedAuthHost("www.youtube.com"))
        assertTrue(TaskBrowserController.isProtectedSharedAuthHost("arena.ai"))
        assertFalse(TaskBrowserController.isProtectedSharedAuthHost("school.mos.ru"))
        assertFalse(TaskBrowserController.isProtectedSharedAuthHost("shop.example.org"))

        assertTrue(TaskBrowserController.extractCookieOrigins("https://aistudio.google.com/prompts/new_chat").isEmpty())
        assertTrue(TaskBrowserController.extractCookieOrigins("https://arena.ai/?mode=direct").isEmpty())

        val thirdPartyOrigins = TaskBrowserController.extractCookieOrigins("https://sub.school.mos.ru/diary")
        assertTrue(thirdPartyOrigins.contains("https://sub.school.mos.ru/"))
    }
}
