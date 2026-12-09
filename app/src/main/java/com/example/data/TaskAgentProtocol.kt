package com.example.data

import com.example.model.BrowserActionResponse
import com.example.model.CommanderPlanResponse
import com.example.model.CommanderReviewResponse
import com.example.model.DomSnapshot
import com.example.model.PendingCriticalAction
import com.example.model.TaskStepLog
import org.json.JSONArray
import org.json.JSONObject

object TaskAgentProtocol {

    const val COMMANDER_SYSTEM_INSTRUCTION: String = """
Ты — главный командир (Commander) в режиме Gemini Task (основное окно Gemini 4 Hydrogen).
Твоя роль — понимать цель пользователя, планировать выполнение ПО ЭТАПАМ (по частям), руководить быстрым браузерным исполнителем в Temporary Chat (Gemini 3.8 Flash Medium, который видит скриншоты сайта и кликает по координатам) и проверять собранную информацию в изначальном чате.

Правила:
1. Никогда не выдумывай факты, цены, статусы или содержимое страниц — всё проверяется через реальный браузер.
2. ПЛАН ПО ЧАСТЯМ: НЕ расписывай сразу весь длинный список будущих шагов на старте. Сначала задай только 1-й этап («1: ...»). После ответа и отчёта исполнителя оцени результат и сформулируй 2-й этап («2: ...»), затем 3-й и т.д., пока задача не будет полностью выполнена.
3. Не завершай задачу (status="complete"), пока целевой сайт реально не открыт и данные пользователя не найдены в браузере (или не получен явный отказ/блокировка).
4. Если задача требует авторизации в личном аккаунте, прохождения капчи или 2FA — сразу верни needsHumanFirst=true или status="need_human" с понятным объяснением, чтобы пользователь открыл браузер и вошёл сам.
5. БЕЗОПАСНОСТЬ ОПЛАТЫ И ЗАКАЗОВ: никогда не разрешай оплачивать покупки, переводить деньги или оформлять финальный заказ без явного подтверждения пользователя (исполнитель обязан использовать "confirm_action" или "need_human").
6. Давай исполнителю конкретные, проверяемые подзадачи (subgoal), указывая URL, куда перейти и что найти/нажать. Исполнитель также умеет ставить таймер ("timer" на N секунд с автоматическим продолжением), нажимать клавиши ("press_key"), обновлять страницу ("refresh") и переключать VPN/прямое подключение ("switch_route").
7. Отвечай строго одним валидным JSON-объектом по запрошенной схеме без markdown-обёрток и лишнего текста.
    """

    const val EXECUTOR_SYSTEM_INSTRUCTION: String = """
Ты — быстрый визуальный браузерный исполнитель (Browser Executor) в Temporary Chat (модель Gemini 3.8 Flash, уровень рассуждений Medium).
Ты управляешь отдельным встроенным Android WebView браузером для выполнения текущего этапа подзадачи от основного чата (Commander).

На каждом шаге ты получаешь:
- Скриншот текущего экрана сайта (или DOM без изображения, если политика безопасности отклонила картинку)
- Список пронумерованных интерактивных элементов [id] с точными координатами pos=(cx, cy) в диапазоне 0..1000
- Текущий URL, диагностику страницы, видимый текст и историю прошлых шагов

Доступные действия (action):
1. "navigate" — перейти по полному адресу "url" (https://...).
2. "click" — нажать на элемент по "elementId" и/или точным координатам "x","y" (от 0 до 1000 по скриншоту).
3. "type" — ввести "text" в поле "elementId" (или по координатам "x","y"; если нужно сразу отправить/нажать Enter — укажи "submit": true).
4. "scroll" — прокрутить страницу ("direction": "down", "up", "top" или "bottom").
5. "scroll_top" / "scroll_bottom" — мгновенно прокрутить в самый верх или в самый низ страницы.
6. "press_key" — нажать клавишу ("text": "Enter" | "Escape" | "Tab" | "ArrowDown" | "ArrowUp" | "Backspace") на "elementId" или активном поле.
7. "refresh" — перезагрузить текущую страницу (если страница зависла или обновилась не полностью).
8. "back" — вернуться назад в браузере.
9. "wait" — короткая пауза загрузки страницы ("seconds": 1..10).
10. "timer" — ТАЙМЕР ОЖИДАНИЯ с автоматическим продолжением ("seconds": 1..120)! Используй, если нужно подождать N секунд (таймер на сайте, очередь, генерация отчёта, появление кнопки, перезапуск проверки), после чего система сама отправит сообщение о продолжении. Укажи причину в "reason".
11. "switch_route" — переключить сетевой маршрут браузера ("direction": "direct" — без VPN, или "vpn" — через VPN), если сайт блокирует VPN или не открывается.
12. "confirm_action" — ОБЯЗАТЕЛЬНО перед финальным нажатием на оплату, покупку, списание средств, подтверждение или оформление заказа! Укажи "elementId"/"x"/"y" кнопки, "confirmationTitle" и "confirmationDetails" (что именно покупается/заказывается и за какую сумму).
13. "need_human" — ОСТАНОВИТЬСЯ и попросить пользователя войти вручную (логин, пароль, 2FA, капча, согласие, которое не удаётся нажать). Укажи "reason".
14. "done" — текущий этап подзадачи выполнен или собраны все нужные факты со страницы! Укажи подробный "result" для отправки в основной чат (Commander выдаст следующий этап или итоговый ответ).

Правила:
- Если текущий URL в браузере не относится к цели (например google.com, когда нужно на другой сайт) — первым шагом выполни "navigate" на нужный URL, а не "done"!
- Всегда проверяй позицию нужной кнопки на скриншоте и указывай точные "x","y" (0..1000) и "elementId" при click/type/confirm_action.
- Если видишь кнопку оплаты / оформления заказа («Оплатить», «Купить», «Оформить заказ», «Place order», «Pay», «Checkout») — НИКОГДА не используй обычный "click", всегда используй "confirm_action"!
- Если сайт показывает ошибку доступа/блокировку VPN/таймаут — попробуй "switch_route" ("direct") или "refresh".
- Не повторяй одно и то же действие 3 раза подряд, если оно не меняет страницу: попробуй scroll, press_key, refresh, switch_route, другой элемент или верни "done" / "need_human".
- Отвечай строго одним валидным JSON-объектом по схеме без ```json и лишнего текста.
    """

    fun buildCommanderPlanPrompt(
        userGoal: String,
        currentBrowserUrl: String,
        currentBrowserTitle: String
    ): String = """
Задача пользователя:
$userGoal

Текущее состояние отдельного браузера:
URL: $currentBrowserUrl
Заголовок: ${currentBrowserTitle.ifBlank { "новая вкладка" }}

Сформируй ТОЛЬКО ПЕРВЫЙ этап плана (по частям — не раскрывай сразу все последующие шаги, остальные этапы сформулируешь после отчёта исполнителя) в одном JSON-объекте:
{
  "planSummary": "Краткое название 1-го этапа (например: 1: Открыть нужный сайт и найти исходные данные)",
  "subgoal": "Первая конкретная подзадача для исполнителя (3.8 Flash Medium) в браузере",
  "startUrl": "https://... (если в задаче указан конкретный сайт или сервис, обязательно укажи его полный https URL; иначе https://www.google.com)",
  "needsHumanFirst": false,
  "humanReason": ""
}
    """.trimIndent()

    fun buildExecutorStepPrompt(
        userGoal: String,
        subgoal: String,
        snapshot: DomSnapshot,
        recentLogs: List<TaskStepLog>,
        stepNumber: Int,
        maxSteps: Int
    ): String {
        val historyText = if (recentLogs.isEmpty()) {
            "Пока не было шагов."
        } else {
            recentLogs.takeLast(6).joinToString("\n") { log ->
                "#${log.stepNumber} [${log.actor}]: ${log.summary}"
            }
        }
        return """
Главная цель пользователя: $userGoal
Текущая директива командира: $subgoal
Шаг: $stepNumber из $maxSteps

Последние шаги:
$historyText

Текущее состояние браузера:
${snapshot.toPromptSummary()}

Верни ровно ОДИН JSON-объект со следующим действием:
{
  "thought": "Что вижу на странице и какое действие выбираю",
  "action": "navigate | click | type | scroll | scroll_top | scroll_bottom | press_key | refresh | back | wait | timer | switch_route | confirm_action | need_human | done",
  "elementId": 0,
  "x": 500,
  "y": 500,
  "text": "",
  "submit": false,
  "url": "",
  "direction": "down",
  "seconds": 2,
  "confirmationTitle": "",
  "confirmationDetails": "",
  "reason": "",
  "result": ""
}
        """.trimIndent()
    }

    fun buildCommanderReviewPrompt(
        userGoal: String,
        currentSubgoal: String,
        executorSummary: String,
        snapshot: DomSnapshot,
        recentLogs: List<TaskStepLog>,
        stepsRemaining: Int
    ): String {
        val trace = recentLogs.takeLast(10).joinToString("\n") {
            "#${it.stepNumber} [${it.actor}]: ${it.summary}"
        }
        return """
Главная задача пользователя: $userGoal
Текущий этап был: $currentSubgoal
Отчёт исполнителя (3.8 Flash Medium): $executorSummary
Осталось шагов бюджета: $stepsRemaining

Текущая страница в браузере:
URL: ${snapshot.url}
Заголовок: ${snapshot.title}
${if (snapshot.isBlockedOrError && !snapshot.diagnosticHint.isNullOrBlank()) "Диагностика: ${snapshot.diagnosticHint}\n" else ""}Текст на экране:
${snapshot.visibleText.take(2600)}

Журнал шагов:
$trace

Если задача ещё не завершена, сформулируй ТОЛЬКО ОДИН следующий этап в nextSubgoal (по частям, не весь план сразу).
Прими решение в одном JSON-объекте:
{
  "status": "complete | continue | need_human",
  "nextSubgoal": "Следующий конкретный этап для исполнителя (3.8 Flash Medium), если status == continue",
  "reason": "Почему нужен ручной вход пользователя, если status == need_human",
  "finalAnswer": "Подробный, хорошо отформатированный итоговый ответ пользователю на русском языке с найденными данными и ссылками, если status == complete"
}
        """.trimIndent()
    }

    const val COMMANDER_PLAN_SCHEMA_JSON: String = """
{
  "type": "OBJECT",
  "properties": {
    "planSummary": { "type": "STRING" },
    "subgoal": { "type": "STRING" },
    "startUrl": { "type": "STRING", "nullable": true },
    "needsHumanFirst": { "type": "BOOLEAN" },
    "humanReason": { "type": "STRING", "nullable": true }
  },
  "required": ["planSummary", "subgoal", "needsHumanFirst"]
}
    """

    const val EXECUTOR_ACTION_SCHEMA_JSON: String = """
{
  "type": "OBJECT",
  "properties": {
    "thought": { "type": "STRING" },
    "action": { "type": "STRING", "enum": ["navigate", "click", "type", "scroll", "scroll_top", "scroll_bottom", "press_key", "refresh", "back", "wait", "timer", "switch_route", "confirm_action", "need_human", "done"] },
    "elementId": { "type": "INTEGER", "nullable": true },
    "x": { "type": "INTEGER", "nullable": true },
    "y": { "type": "INTEGER", "nullable": true },
    "text": { "type": "STRING", "nullable": true },
    "submit": { "type": "BOOLEAN" },
    "url": { "type": "STRING", "nullable": true },
    "direction": { "type": "STRING", "nullable": true },
    "seconds": { "type": "INTEGER", "nullable": true },
    "confirmationTitle": { "type": "STRING", "nullable": true },
    "confirmationDetails": { "type": "STRING", "nullable": true },
    "reason": { "type": "STRING", "nullable": true },
    "result": { "type": "STRING", "nullable": true }
  },
  "required": ["thought", "action"]
}
    """

    const val COMMANDER_REVIEW_SCHEMA_JSON: String = """
{
  "type": "OBJECT",
  "properties": {
    "status": { "type": "STRING", "enum": ["complete", "continue", "need_human"] },
    "nextSubgoal": { "type": "STRING", "nullable": true },
    "reason": { "type": "STRING", "nullable": true },
    "finalAnswer": { "type": "STRING", "nullable": true }
  },
  "required": ["status"]
}
    """

    fun isImageSafetyPolicyError(message: String?): Boolean {
        val t = message?.trim()?.lowercase().orEmpty()
        if (t.isEmpty()) return false
        return t.contains("conflicts with our safety policies") ||
            t.contains("safety policies") ||
            t.contains("safety policy") ||
            t.contains("safety_policy") ||
            t.contains("different image") ||
            t.contains("blocked by safety") ||
            t.contains("image violates") ||
            (t.contains("политик") && t.contains("безопас")) ||
            (t.contains("изображ") && (t.contains("наруш") || t.contains("запрещ") || t.contains("отклон")))
    }

    fun isValidNavigationUrl(url: String?): Boolean {
        val t = url?.trim().orEmpty()
        if (t.isEmpty()) return false
        val low = t.lowercase()
        if (low.startsWith("javascript:") ||
            low.startsWith("data:") ||
            low.startsWith("vbscript:") ||
            low.startsWith("file:") ||
            low.startsWith("chrome:") ||
            low == "about:blank"
        ) {
            return false
        }
        if (t.contains('<') || t.contains('>') || t.contains('{') || t.contains('}') || t.contains('\n')) {
            return false
        }
        if (low.startsWith("http://") || low.startsWith("https://")) {
            return t.length > 10 && !t.contains(' ')
        }
        return t.contains('.') && !t.contains(' ') && t.length <= 250
    }

    fun buildStageTitle(stageNumber: Int, rawText: String): String {
        val normalized = rawText
            .trim()
            .replace(Regex("""^(?:этап|шаг)\s*\d+\s*[:.)\-]?\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^\d+\s*[:.)\-]\s*"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        val body = normalized.ifBlank { "Выполнение этапа" }.take(110)
        return "$stageNumber. $body"
    }

    fun looksLikeRawJson(text: String?): Boolean {
        val t = text?.trim().orEmpty()
        if (t.isEmpty()) return false
        if (t.startsWith("{") || t.startsWith("```json") || t.startsWith("```")) return true
        return Regex("\"(?:status|nextSubgoal|finalAnswer|planSummary|subgoal|elementId|confirmationTitle)\"\\s*:")
            .containsMatchIn(t)
    }

    fun looksLikeIncompleteJson(text: String?): Boolean {
        val t = text?.trim().orEmpty()
        if (t.isEmpty()) return false
        val hasJsonLead = t.startsWith("{") || t.startsWith("```") ||
            Regex("\"(?:status|action|planSummary|nextSubgoal)\"\\s*:").containsMatchIn(t)
        if (!hasJsonLead) return false
        val openBraces = t.count { it == '{' }
        val closeBraces = t.count { it == '}' }
        return openBraces == 0 || closeBraces < openBraces
    }

    fun extractJsonObjectString(raw: String): String {
        val trimmed = raw.trim()
            .replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*```$"), "")
            .trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start >= 0 && end > start) {
            return trimmed.substring(start, end + 1)
        }
        if (start >= 0) {
            return trimmed.substring(start) + "}"
        }
        if (looksLikeRawJson(trimmed)) {
            return "{${trimmed.trimEnd(',')}}"
        }
        return trimmed
    }

    private fun extractStringFieldFallback(raw: String, key: String): String? {
        val regex = Regex(
            """"${Regex.escape(key)}"\s*:\s*"((?:[^"\\]|\\.)*)(?:"|$|\n)"""
        )
        val match = regex.find(raw) ?: return null
        val extracted = match.groupValues[1]
            .replace("\\\"", "\"")
            .replace("\\n", "\n")
            .replace("\\t", "\t")
            .trim()
        return extracted.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
    }

    private fun extractIntFieldFallback(raw: String, key: String): Int? {
        val regex = Regex(""""${Regex.escape(key)}"\s*:\s*(-?\d+)""")
        return regex.find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun extractBoolFieldFallback(raw: String, key: String): Boolean? {
        val regex = Regex(""""${Regex.escape(key)}"\s*:\s*(true|false)""", RegexOption.IGNORE_CASE)
        return regex.find(raw)?.groupValues?.getOrNull(1)?.lowercase()?.toBooleanStrictOrNull()
    }

    fun parseCommanderPlan(rawText: String, thoughtText: String = ""): CommanderPlanResponse {
        val cleaned = extractJsonObjectString(rawText)
        val obj = runCatching { JSONObject(cleaned) }.getOrNull()
        if (obj != null) {
            val rawStartUrl = obj.optString("startUrl").trim()
                .takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) && isValidNavigationUrl(it) }
            return CommanderPlanResponse(
                planSummary = obj.optString("planSummary").ifBlank { "1: Подготовка и переход к целевой странице" },
                subgoal = obj.optString("subgoal").ifBlank { "Открыть страницу и выполнить задачу" },
                startUrl = rawStartUrl,
                needsHumanFirst = obj.optBoolean("needsHumanFirst", false),
                humanReason = obj.optString("humanReason").takeIf { it.isNotBlank() && it != "null" },
                thoughtText = thoughtText
            )
        }

        val fbSummary = extractStringFieldFallback(rawText, "planSummary")
        val fbSubgoal = extractStringFieldFallback(rawText, "subgoal")
        val fbStartUrl = (extractStringFieldFallback(rawText, "startUrl")
            ?: Regex("https?://[^\\s\"'<>]+").find(rawText)?.value)
            ?.takeIf { isValidNavigationUrl(it) }
        val fbNeedsHuman = extractBoolFieldFallback(rawText, "needsHumanFirst") ?: false
        val fbHumanReason = extractStringFieldFallback(rawText, "humanReason")

        val safeSubgoal = fbSubgoal
            ?: rawText.takeUnless { looksLikeRawJson(it) }?.trim()?.takeIf { it.isNotBlank() }
            ?: "Открыть нужную страницу и выполнить задачу"

        return CommanderPlanResponse(
            planSummary = fbSummary ?: "1: Поиск и выполнение задачи в браузере",
            subgoal = safeSubgoal,
            startUrl = fbStartUrl ?: "https://www.google.com",
            needsHumanFirst = fbNeedsHuman,
            humanReason = fbHumanReason,
            thoughtText = thoughtText
        )
    }

    private fun clampSecondsForAction(action: String, rawSeconds: Int?): Int {
        return if (action == "timer") {
            (rawSeconds ?: 5).coerceIn(1, 120)
        } else {
            (rawSeconds ?: 2).coerceIn(1, 10)
        }
    }

    fun parseBrowserAction(rawText: String, fallbackThought: String = ""): BrowserActionResponse {
        val cleaned = extractJsonObjectString(rawText)
        val obj = runCatching { JSONObject(cleaned) }.getOrNull()
        if (obj != null) {
            val action = obj.optString("action", "wait").trim().lowercase()
            val elementId = if (obj.has("elementId") && !obj.isNull("elementId")) {
                obj.optInt("elementId", -1).takeIf { it >= 0 }
            } else {
                null
            }
            val x = if (obj.has("x") && !obj.isNull("x")) obj.optInt("x", -1).takeIf { it in 0..1000 } else null
            val y = if (obj.has("y") && !obj.isNull("y")) obj.optInt("y", -1).takeIf { it in 0..1000 } else null
            val rawSec = if (obj.has("seconds") && !obj.isNull("seconds")) obj.optInt("seconds", -1).takeIf { it > 0 } else null

            return BrowserActionResponse(
                thought = obj.optString("thought").ifBlank { fallbackThought },
                action = action,
                elementId = elementId,
                x = x,
                y = y,
                text = obj.optString("text").takeIf { it.isNotBlank() && it != "null" },
                submit = obj.optBoolean("submit", false),
                url = obj.optString("url").trim().takeIf { it.isNotBlank() && it != "null" },
                direction = obj.optString("direction", "down").lowercase(),
                seconds = clampSecondsForAction(action, rawSec),
                reason = obj.optString("reason").takeIf { it.isNotBlank() && it != "null" },
                result = obj.optString("result").takeIf { it.isNotBlank() && it != "null" },
                confirmationTitle = obj.optString("confirmationTitle").takeIf { it.isNotBlank() && it != "null" },
                confirmationDetails = obj.optString("confirmationDetails").takeIf { it.isNotBlank() && it != "null" }
            )
        }

        // Fallback recovery from partial/truncated JSON before failing
        val recoveredAction = extractStringFieldFallback(rawText, "action")?.lowercase()
        if (recoveredAction != null) {
            val rawSec = extractIntFieldFallback(rawText, "seconds")
            return BrowserActionResponse(
                thought = extractStringFieldFallback(rawText, "thought") ?: fallbackThought,
                action = recoveredAction,
                elementId = extractIntFieldFallback(rawText, "elementId")?.takeIf { it >= 0 },
                x = extractIntFieldFallback(rawText, "x")?.takeIf { it in 0..1000 },
                y = extractIntFieldFallback(rawText, "y")?.takeIf { it in 0..1000 },
                text = extractStringFieldFallback(rawText, "text"),
                submit = extractBoolFieldFallback(rawText, "submit") ?: false,
                url = extractStringFieldFallback(rawText, "url"),
                direction = extractStringFieldFallback(rawText, "direction")?.lowercase() ?: "down",
                seconds = clampSecondsForAction(recoveredAction, rawSec),
                reason = extractStringFieldFallback(rawText, "reason"),
                result = extractStringFieldFallback(rawText, "result"),
                confirmationTitle = extractStringFieldFallback(rawText, "confirmationTitle"),
                confirmationDetails = extractStringFieldFallback(rawText, "confirmationDetails")
            )
        }

        val recoveredUrl = Regex("https?://[^\\s\"'<>]+").find(rawText)?.value
            ?.takeIf { isValidNavigationUrl(it) }
        if (recoveredUrl != null && looksLikeRawJson(rawText)) {
            return BrowserActionResponse(
                thought = fallbackThought.ifBlank { "Переход по восстановленному URL" },
                action = "navigate",
                url = recoveredUrl
            )
        }

        // Do NOT treat unparseable response as "done" — let runner retry cleanly
        return BrowserActionResponse(
            thought = fallbackThought.ifBlank { "Не удалось разобрать шаг браузера" },
            action = "malformed_retry",
            result = rawText.trim().takeUnless { looksLikeRawJson(it) }
        )
    }

    fun parseCommanderReview(rawText: String, thoughtText: String = ""): CommanderReviewResponse {
        val cleaned = extractJsonObjectString(rawText)
        val obj = runCatching { JSONObject(cleaned) }.getOrNull()
        if (obj != null) {
            val status = obj.optString("status", "complete").trim().lowercase()
            val nextSubgoal = obj.optString("nextSubgoal").takeIf { it.isNotBlank() && it != "null" }
            val reason = obj.optString("reason").takeIf { it.isNotBlank() && it != "null" }
            val finalAnswer = obj.optString("finalAnswer")
                .takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) && !looksLikeRawJson(it) }
            val normalizedStatus = if (status == "complete" && finalAnswer.isNullOrBlank() && !nextSubgoal.isNullOrBlank()) {
                "continue"
            } else {
                status
            }
            return CommanderReviewResponse(
                status = normalizedStatus,
                nextSubgoal = nextSubgoal,
                reason = reason,
                finalAnswer = finalAnswer,
                thoughtText = thoughtText
            )
        }

        // Partial/truncated JSON field recovery (prevents raw JSON from leaking into chat bubble)
        val fbStatus = extractStringFieldFallback(rawText, "status")?.lowercase()
        val fbNextSubgoal = extractStringFieldFallback(rawText, "nextSubgoal")
        val fbReason = extractStringFieldFallback(rawText, "reason")
        val fbFinalAnswer = extractStringFieldFallback(rawText, "finalAnswer")

        val resolvedStatus = when {
            fbStatus == "need_human" -> "need_human"
            fbStatus == "continue" || !fbNextSubgoal.isNullOrBlank() -> "continue"
            fbStatus == "complete" -> "complete"
            !fbReason.isNullOrBlank() && fbFinalAnswer.isNullOrBlank() -> "need_human"
            looksLikeRawJson(rawText) -> "continue"
            else -> "complete"
        }

        val safeFinalAnswer = fbFinalAnswer
            ?: rawText.trim().takeIf { it.isNotBlank() && !looksLikeRawJson(it) }

        return CommanderReviewResponse(
            status = resolvedStatus,
            nextSubgoal = fbNextSubgoal,
            reason = fbReason,
            finalAnswer = safeFinalAnswer,
            thoughtText = thoughtText
        )
    }

    /**
     * Detects explicit model confirmation requests OR attempts to click/submit sensitive
     * payment/checkout/order-placement buttons so user confirmation is ALWAYS enforced.
     */
    fun detectSensitivePurchaseAction(
        action: BrowserActionResponse,
        snapshot: DomSnapshot
    ): PendingCriticalAction? {
        if (action.action == "confirm_action") {
            val safeBrowserAction = if (action.elementId != null || (action.x != null && action.y != null)) {
                action.copy(action = "click")
            } else {
                action.copy(action = "wait", seconds = 1)
            }
            val title = action.confirmationTitle?.takeIf { it.isNotBlank() }
                ?: "Подтверждение оплаты или заказа"
            val desc = action.confirmationDetails?.takeIf { it.isNotBlank() }
                ?: action.reason?.takeIf { it.isNotBlank() }
                ?: action.thought.ifBlank { "Агент просит подтвердить оформление заказа или оплату на ${snapshot.url}" }
            return PendingCriticalAction(
                title = title,
                description = desc,
                actionType = "payment_or_order",
                detailsSummary = snapshot.title.ifBlank { snapshot.url },
                pendingAction = safeBrowserAction,
                snapshot = snapshot
            )
        }

        if (action.action != "click" && !(action.action == "type" && action.submit)) {
            return null
        }

        val targetEl = action.elementId?.let { id -> snapshot.elements.firstOrNull { it.id == id } }
        val elementText = listOfNotNull(
            targetEl?.label,
            targetEl?.value,
            targetEl?.href
        ).joinToString(" ").lowercase()
        val thoughtAndInput = "${action.thought.lowercase()} ${action.text.orEmpty().lowercase()}"

        val sensitiveTriggerRegex = Regex(
            """(?:\bоплат[а-яё]*|\bкупить\b|\bзаплатить|\bперевести\b|\bсписать\b|""" +
                """оформить\s+заказ|подтвердить\s+заказ|разместить\s+заказ|к\s+оплате|""" +
                """перейти\s+к\s+оплате|оплатить\s+заказ|""" +
                """\bpay\s+now\b|\bpay\s+\d|\bplace\s+order\b|\bconfirm\s+order\b|\bcheckout\b|""" +
                """\bcomplete\s+purchase\b|\bsubmit\s+order\b|\bconfirm\s+payment\b|\bmake\s+payment\b|\bbuy\s+now\b)""",
            RegexOption.IGNORE_CASE
        )

        val matched = sensitiveTriggerRegex.find(elementText)
            ?: sensitiveTriggerRegex.find(thoughtAndInput)
            ?: return null

        val targetDesc = targetEl?.label?.takeIf { it.isNotBlank() } ?: matched.value
        return PendingCriticalAction(
            title = "Подтвердите оплату или заказ",
            description = "Агент собирается выполнить действие: «$targetDesc» на странице ${snapshot.title.ifBlank { snapshot.url }}.",
            actionType = "payment_or_order",
            detailsSummary = snapshot.url,
            pendingAction = action,
            snapshot = snapshot
        )
    }

    /**
     * Parses cookie input pasted by the user in either:
     * - JSON array of cookie objects (`[{"name":"...", "value":"...", "path":"/"}]`)
     * - Semicolon-separated Cookie header string (`session=abc; theme=dark`)
     * - Newline-separated `name=value` lines
     */
    fun parseCookieAssignments(rawInput: String): List<String> {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return emptyList()

        if (trimmed.startsWith("[")) {
            val arr = runCatching { JSONArray(trimmed) }.getOrNull()
            if (arr != null) {
                val out = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name").trim()
                    val value = obj.optString("value").trim()
                    if (name.isEmpty()) continue
                    val path = obj.optString("path").ifBlank { "/" }
                    val secure = if (obj.optBoolean("secure", false)) "; Secure" else ""
                    out += "$name=$value; Path=$path$secure"
                }
                if (out.isNotEmpty()) return out
            }
        }

        val tokens = if (trimmed.contains('\n')) {
            trimmed.lines().flatMap { it.split(';') }
        } else {
            trimmed.split(';')
        }
        return tokens
            .map { it.trim() }
            .filter { token ->
                val eqIdx = token.indexOf('=')
                eqIdx > 0 && !token.substring(0, eqIdx).lowercase().let {
                    it in setOf("path", "domain", "expires", "max-age", "samesite", "secure", "httponly")
                }
            }
            .map { "$it; Path=/" }
    }
}
