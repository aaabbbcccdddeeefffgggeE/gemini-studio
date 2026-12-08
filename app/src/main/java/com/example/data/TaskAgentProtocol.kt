package com.example.data

import com.example.model.BrowserActionResponse
import com.example.model.CommanderPlanResponse
import com.example.model.CommanderReviewResponse
import com.example.model.DomSnapshot
import com.example.model.TaskStepLog
import org.json.JSONArray
import org.json.JSONObject

object TaskAgentProtocol {

    const val COMMANDER_SYSTEM_INSTRUCTION: String = """
Ты — главный командир (Commander) в режиме Gemini Task (модель Gemini 4 Hydrogen, уровень рассуждений High).
Твоя роль — понимать цель пользователя, составлять чёткую стратегию, руководить исполнителем в Temporary Chat (Gemini 4 Hydrogen Low, который видит скриншоты сайта и кликает по координатам) и проверять собранную информацию в изначальном чате.

Правила:
1. Никогда не выдумывай факты, цены, статусы или содержимое страниц — всё проверяется через реальный браузер.
2. Если задача требует авторизации в личном аккаунте, прохождения капчи, 2FA или ручного принятия сложных условий/оплаты — не пытайся подделывать вход: сразу верни needsHumanFirst=true или status="need_human" с понятным объяснением, чтобы пользователь открыл браузер и вошёл сам.
3. Давай исполнителю конкретные, проверяемые подзадачи (subgoal), указывая куда перейти и что найти/нажать.
4. Отвечай строго валидным JSON по запрошенной схеме без лишнего текста.
    """

    const val EXECUTOR_SYSTEM_INSTRUCTION: String = """
Ты — быстрый визуальный браузерный исполнитель (Browser Executor) в Temporary Chat (модель Gemini 4 Hydrogen, уровень рассуждений Low).
Ты управляешь отдельным встроенным Android WebView браузером для выполнения подзадачи от командира (Hydrogen High).

На каждом шаге ты получаешь:
- Скриншот текущего экрана сайта
- Список пронумерованных интерактивных элементов [id] с точными координатами pos=(cx, cy) в диапазоне 0..1000
- Текущий URL, видимый текст страницы и историю прошлых шагов

Доступные действия (action):
1. "navigate" — перейти по адресу "url".
2. "click" — нажать на элемент по "elementId" и/или точным координатам "x","y" (от 0 до 1000 по скриншоту).
3. "type" — ввести "text" в поле "elementId" (или по координатам "x","y"; если нужно сразу отправить/нажать Enter — укажи "submit": true).
4. "scroll" — прокрутить страницу ("direction": "down" или "up").
5. "back" — вернуться назад в браузере.
6. "wait" — подождать загрузки ("seconds": 1..5).
7. "need_human" — ОСТАНОВИТЬСЯ и попросить пользователя войти вручную (логин, пароль, 2FA, капча, подтверждение куки/согласия, которые не получается нажать). Укажи "reason".
8. "done" — подзадача выполнена или собраны все нужные факты со страницы! Укажи подробный "result" с найденными фактами, цифрами и ссылками для отправки в основной чат Hydrogen (High).

Правила:
- Всегда проверяй позицию нужной кнопки на скриншоте и указывай точные "x","y" (0..1000) и "elementId" при click/type.
- Если на экране баннер cookies — нажми кнопку принятия ("Accept all" / "Принять") через click, или если он мешает, запроси need_human.
- Не повторяй одно и то же действие 3 раза подряд, если оно не меняет страницу: попробуй scroll, back, другой элемент или верни "done" / "need_human".
- Отвечай строго одним JSON-объектом по схеме без лишнего текста.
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

Сформируй начальный план в JSON:
{
  "planSummary": "Краткий понятный план для пользователя (1-2 предложения)",
  "subgoal": "Первая конкретная подзадача для исполнителя 3.8 Flash в браузере",
  "startUrl": "https://... (или null, если лучше начать с https://www.google.com или остаться на текущем URL)",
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
Текущая директива командира (Hydrogen): $subgoal
Шаг: $stepNumber из $maxSteps

Последние шаги:
$historyText

Текущее состояние браузера:
${snapshot.toPromptSummary()}

Верни ровно ОДИН JSON-объект со следующим действием:
{
  "thought": "Что вижу на скриншоте и какое действие выбираю",
  "action": "navigate | click | type | scroll | back | wait | need_human | done",
  "elementId": 0,
  "x": 500,
  "y": 500,
  "text": "",
  "submit": false,
  "url": "",
  "direction": "down",
  "seconds": 2,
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
Текущая подзадача была: $currentSubgoal
Отчёт исполнителя (3.8 Flash): $executorSummary
Осталось шагов бюджета: $stepsRemaining

Текущая страница в браузере:
URL: ${snapshot.url}
Заголовок: ${snapshot.title}
Текст на экране:
${snapshot.visibleText.take(2600)}

Журнал шагов:
$trace

Прими решение в JSON:
{
  "status": "complete | continue | need_human",
  "nextSubgoal": "Новая подзадача для 3.8 Flash, если status == continue",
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
    "action": { "type": "STRING", "enum": ["navigate", "click", "type", "scroll", "back", "wait", "need_human", "done"] },
    "elementId": { "type": "INTEGER", "nullable": true },
    "x": { "type": "INTEGER", "nullable": true },
    "y": { "type": "INTEGER", "nullable": true },
    "text": { "type": "STRING", "nullable": true },
    "submit": { "type": "BOOLEAN" },
    "url": { "type": "STRING", "nullable": true },
    "direction": { "type": "STRING", "nullable": true },
    "seconds": { "type": "INTEGER", "nullable": true },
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

    fun extractJsonObjectString(raw: String): String {
        val trimmed = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        return if (start >= 0 && end > start) {
            trimmed.substring(start, end + 1)
        } else {
            trimmed
        }
    }

    fun parseCommanderPlan(rawText: String, thoughtText: String = ""): CommanderPlanResponse {
        val cleaned = extractJsonObjectString(rawText)
        val obj = runCatching { JSONObject(cleaned) }.getOrNull()
        if (obj == null) {
            return CommanderPlanResponse(
                planSummary = "Поиск и выполнение задачи в браузере",
                subgoal = rawText.trim().ifBlank { "Выполнить запрос пользователя в браузере" },
                startUrl = "https://www.google.com",
                thoughtText = thoughtText
            )
        }
        val rawStartUrl = obj.optString("startUrl").trim()
            .takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
        return CommanderPlanResponse(
            planSummary = obj.optString("planSummary").ifBlank { "План выполнения задачи подготовлен" },
            subgoal = obj.optString("subgoal").ifBlank { "Открыть страницу и выполнить задачу" },
            startUrl = rawStartUrl,
            needsHumanFirst = obj.optBoolean("needsHumanFirst", false),
            humanReason = obj.optString("humanReason").takeIf { it.isNotBlank() && it != "null" },
            thoughtText = thoughtText
        )
    }

    fun parseBrowserAction(rawText: String, fallbackThought: String = ""): BrowserActionResponse {
        val cleaned = extractJsonObjectString(rawText)
        val obj = runCatching { JSONObject(cleaned) }.getOrNull()
        if (obj == null) {
            return BrowserActionResponse(
                thought = fallbackThought.ifBlank { "Не удалось разобрать шаг" },
                action = "done",
                result = rawText.trim()
            )
        }
        val action = obj.optString("action", "wait").trim().lowercase()
        val elementId = if (obj.has("elementId") && !obj.isNull("elementId")) {
            obj.optInt("elementId", -1).takeIf { it >= 0 }
        } else {
            null
        }
        val x = if (obj.has("x") && !obj.isNull("x")) obj.optInt("x", -1).takeIf { it in 0..1000 } else null
        val y = if (obj.has("y") && !obj.isNull("y")) obj.optInt("y", -1).takeIf { it in 0..1000 } else null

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
            seconds = obj.optInt("seconds", 2).coerceIn(1, 6),
            reason = obj.optString("reason").takeIf { it.isNotBlank() && it != "null" },
            result = obj.optString("result").takeIf { it.isNotBlank() && it != "null" }
        )
    }

    fun parseCommanderReview(rawText: String, thoughtText: String = ""): CommanderReviewResponse {
        val cleaned = extractJsonObjectString(rawText)
        val obj = runCatching { JSONObject(cleaned) }.getOrNull()
        if (obj == null) {
            return CommanderReviewResponse(
                status = "complete",
                finalAnswer = rawText.trim(),
                thoughtText = thoughtText
            )
        }
        return CommanderReviewResponse(
            status = obj.optString("status", "complete").trim().lowercase(),
            nextSubgoal = obj.optString("nextSubgoal").takeIf { it.isNotBlank() && it != "null" },
            reason = obj.optString("reason").takeIf { it.isNotBlank() && it != "null" },
            finalAnswer = obj.optString("finalAnswer").takeIf { it.isNotBlank() && it != "null" },
            thoughtText = thoughtText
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
