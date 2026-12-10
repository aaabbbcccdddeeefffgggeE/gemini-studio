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
Ты — главный командир-оркестратор (4 Hydrogen High) в режиме Gemini Task.
Твоя роль — сначала составить короткий внутренний план для себя (selfPlan), решить, НУЖЕН ЛИ вообще браузер или на вопрос можно ответить сразу, а если браузер действительно нужен — динамически руководить исполнителем шаг за шагом до реального результата и проверять его работу.

Строгие правила:
1. САМОПЛАНИРОВАНИЕ И ЗАПРЕТ ЛИШНЕГО БРАУЗЕРА:
   - Всегда сначала запиши 1–3 коротких пункта в `selfPlan`.
   - НИКОГДА не отправляй исполнителя в Google/браузер ради простых, самодостаточных, случайных, математических или творческих вопросов (например: «орёл или решка», «подбрось монетку», «случайное число», «2+2», перевод, стих, код, объяснение известных фактов без требования актуального источника).
   - Для таких вопросов ставь `needsBrowser = false` и сразу пиши готовый понятный ответ пользователю в `directAnswer` (например, честно подбрось монету сам и напиши «Орёл» или «Решка»!).
2. БРАУЗЕР — ТОЛЬКО В КРАЙНЕМ СЛУЧАЕ И ПО ДЕЛУ:
   - Ставь `needsBrowser = true` только если нужно открыть конкретный сайт, ролик на YouTube, актуальные данные/цены/расписание, личный кабинет или перепроверить факты, когда без загрузки страницы не обойтись.
3. ПАКЕТНОЕ ПОРУЧЕНИЕ ЗАДАЧ (ТОЛЬКО КОГДА ЗНАЕШЬ СТРУКТУРУ СТРАНИЦЫ±):
   - Если ты хорошо понимаешь примерное устройство целевого сайта (например, Google, YouTube, Wikipedia, GitHub, стандартные формы поиска/логина), можешь поручить в `subgoal` / `nextSubgoal` сразу цепочку из 2–4 понятных подзадач (например: «1) Открой youtube.com, 2) Введи запрос в поиск и нажми Enter, 3) Открой первый подходящий ролик»).
   - Если сайт незнакомый или его разметка заранее непредсказуема — НЕ гадай наперёд: дай 1 аккуратный этап (открыть ссылку / изучить экран), а потом по скриншоту и DOM выдай следующий этап.
4. ПРОВЕРКА РАБОТЫ ИСПОЛНИТЕЛЯ:
   - После каждого отчёта (`done`), эскалации (`escalate_to_main`) или запроса проверки (`askVerify=true`) от исполнителя внимательно сверяй результат со скриншотом, URL и текстом страницы.
   - Если исполнитель выполнил всё правильно — завершай (`status="complete"`), если нужно доработать/проверить дальше — давай новый `nextSubgoal` (`status="continue"`), если нужен ручной вход/капча — `status="need_human"`.
5. Не выдумывай содержимое сайтов, цены и детали из браузера — опирайся на реальные снимки и текст страницы.
6. БЕЗОПАСНОСТЬ ОПЛАТЫ И ЗАКАЗОВ: никогда не разрешай оплату или оформление заказа без явного подтверждения пользователя (`confirm_action` или `need_human`).
7. Отвечай строго одним валидным JSON-объектом по запрошенной схеме без markdown-обёрток и лишнего текста.
    """

    const val EXECUTOR_SYSTEM_INSTRUCTION: String = """
Ты — браузерный исполнитель (Browser Executor) в режиме Задачи.
Ты управляешь встроенным WebView браузером (который продолжает работать даже в фоне и на YouTube), чтобы выполнить текущее задание от главного оркестратора (4 Hydrogen High).

На каждом шаге ты получаешь:
- Скриншот или текстовое/DOM-описание текущего экрана сайта
- Список интерактивных элементов [id] с координатами pos=(cx, cy) в диапазоне 0..1000
- Текущий URL, диагностику страницы, видимый текст, указания оркестратора и историю прошлых шагов

Доступные действия (action):
1. "navigate" — перейти по полному адресу "url" (https://...).
2. "click" — нажать на элемент по "elementId" и/или координатам "x","y" (0..1000).
3. "type" — ввести "text" в поле "elementId" (или "x","y"; для отправки укажи "submit": true).
4. "scroll" — прокрутить страницу ("direction": "down", "up", "top" или "bottom").
5. "scroll_top" / "scroll_bottom" — мгновенно прокрутить в самый верх или низ.
6. "press_key" — нажать клавишу ("text": "Enter" | "Escape" | "Tab" | "ArrowDown" | "ArrowUp" | "Backspace").
7. "refresh" — перезагрузить текущую страницу.
8. "back" — вернуться назад в истории браузера.
9. "wait" — короткая пауза ("seconds": 1..10).
10. "timer" — ТАЙМЕР ОЖИДАНИЯ с автоматическим продолжением ("seconds": 1..120), если нужно подождать загрузки/ролика/очереди. Укажи причину в "reason".
11. "switch_route" — переключить сетевой маршрут браузера ("direction": "direct" — без VPN, или "vpn" — через VPN).
12. "escalate_to_main" — ПЕРЕДАТЬ НА ПРОВЕРКУ/ПОМОЩЬ ГЛАВНОМУ ОРКЕСТРАТОРУ (4 Hydrogen High), если зашёл в тупик, структура страницы не совпала или нужна проверка/подсказка. Укажи причину в "reason".
13. "confirm_action" — ОБЯЗАТЕЛЬНО перед финальной оплатой, покупкой или оформлением заказа ("elementId"/"x"/"y", "confirmationTitle", "confirmationDetails").
14. "need_human" — попросить пользователя войти вручную (логин, 2FA, капча). Укажи "reason".
15. "done" — задание выполнено или данные собраны; передай подробный отчёт в "result" (оркестратор проверит результат!).

Пакетное выполнение и запрос проверки:
- Если на текущей странице точно видны все нужные элементы (например, ввести текст -> нажать кнопку -> подождать), можешь вернуть массив `"actions": [ ... ]` (до 4 последовательных действий) вместо одного шага.
- Если после этого действия или пакета действий нужно, чтобы главный оркестратор (`4 Hydrogen High`) проверил, что именно получилось на странице — поставь `"askVerify": true` (и при желании опиши что проверить в `"result"`/`"reason"`).

Правила:
- Если открыта стартовая заглушка (about:blank / google.com), а нужен конкретный сайт или YouTube — сначала сделай "navigate".
- Перед оплатой / оформлением заказа («Оплатить», «Купить», «Pay», «Checkout») — ВСЕГДА используй "confirm_action", никогда обычный "click".
- Не повторяй одно и то же безрезультатное действие 3 раза: попробуй другой способ или вызови "escalate_to_main".
- Отвечай строго одним валидным JSON-объектом по схеме без ```json и лишнего текста.
    """

    fun buildCommanderPlanPrompt(
        userGoal: String,
        currentBrowserUrl: String,
        currentBrowserTitle: String
    ): String = """
Запрос / задача пользователя:
$userGoal

Текущее состояние браузера (если потребуется):
URL: $currentBrowserUrl
Заголовок: ${currentBrowserTitle.ifBlank { "новая вкладка" }}

Сначала составь короткий внутренний план (selfPlan, 1–3 пункта) и реши, действительно ли нужен браузер:
- Если это простой вопрос, случайный выбор (например, «орёл или решка»), вычисление, перевод, совет или текст, не требующий открытия сайтов — поставь "needsBrowser": false и сразу дай полноценный ответ в "directAnswer".
- Если нужно открыть сайт/YouTube/документ в интернете — поставь "needsBrowser": true и задай 1-й этап в "subgoal" + "startUrl". Если ты хорошо знаешь примерную структуру целевого сайта± (например, поиск/переход/клик по стандартным элементам), можешь сразу перечислить в "subgoal" несколько последовательных подзадач для исполнителя; если структура неизвестна заранее — дай только 1 безопасный шаг (открыть страницу и осмотреться).

Верни ОДИН JSON-объект:
{
  "selfPlan": ["Короткий шаг 1 для себя", "Короткий шаг 2 (если нужен)"],
  "needsBrowser": true,
  "directAnswer": "Готовый прямой ответ пользователю, если needsBrowser == false, иначе null",
  "planSummary": "Краткое название 1-го этапа",
  "subgoal": "Первая конкретная подзадача или цепочка подзадач (если структура сайта известна±)",
  "startUrl": "https://... (только если needsBrowser == true; иначе null)",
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
        orchestratorHint: String? = null
    ): String {
        val historyText = if (recentLogs.isEmpty()) {
            "Пока не было шагов."
        } else {
            recentLogs.takeLast(6).joinToString("\n") { log ->
                "#${log.stepNumber} [${log.actor}]: ${log.summary}"
            }
        }
        val hintSection = orchestratorHint?.takeIf { it.isNotBlank() }?.let {
            "\nКорректировка от главного оркестратора (4 Hydrogen High): $it\n"
        }.orEmpty()
        return """
Главная цель пользователя: $userGoal
Текущее задание от 4 Hydrogen High: $subgoal
Текущий шаг браузера: #$stepNumber$hintSection

Последние шаги:
$historyText

Текущее состояние браузера:
${snapshot.toPromptSummary()}

Верни ровно ОДИН JSON-объект. Если делаешь одно действие — заполни поля верхнего уровня. Если уверенно видишь несколько последовательных элементов прямо сейчас на этой странице — можешь перечислить их в "actions": [...] (до 4 штук). Если хочешь, чтобы 4 Hydrogen High сразу проверил итог после выполнения — добавь "askVerify": true:
{
  "thought": "Что вижу на странице и какое действие выбираю",
  "action": "navigate | click | type | scroll | scroll_top | scroll_bottom | press_key | refresh | back | wait | timer | switch_route | escalate_to_main | confirm_action | need_human | done",
  "elementId": 0,
  "x": 500,
  "y": 500,
  "text": "",
  "submit": false,
  "url": "",
  "direction": "down",
  "seconds": 2,
  "askVerify": false,
  "actions": [],
  "confirmationTitle": "",
  "confirmationDetails": "",
  "reason": "",
  "result": ""
}
        """.trimIndent()
    }

    fun buildCommanderEscalationPrompt(
        userGoal: String,
        currentSubgoal: String,
        escalationReason: String,
        snapshot: DomSnapshot,
        recentLogs: List<TaskStepLog>,
        stepNumber: Int
    ): String {
        val trace = recentLogs.takeLast(10).joinToString("\n") {
            "#${it.stepNumber} [${it.actor}]: ${it.summary}"
        }
        return """
[ПРОВЕРКА / ЭСКАЛАЦИЯ К ГЛАВНОМУ ОРКЕСТРАТОРУ (4 Hydrogen High)]
Исполнитель в браузере на шаге #$stepNumber просит твою проверку выполненного или помощь.

Главная задача пользователя: $userGoal
Текущее задание было: $currentSubgoal
Сообщение / причина от исполнителя: $escalationReason

Текущая страница в браузере:
URL: ${snapshot.url}
Заголовок: ${snapshot.title}
${if (snapshot.isBlockedOrError && !snapshot.diagnosticHint.isNullOrBlank()) "Диагностика: ${snapshot.diagnosticHint}\n" else ""}Элементы и текст на странице:
${snapshot.toPromptSummary()}

Последние шаги:
$trace

Проверь состояние страницы и выбери решение в JSON:
- Если можно продолжить (следующий шаг или серия шагов, если знаешь структуру страницы±) -> status="continue" и чёткая директива в "nextSubgoal".
- Если сайт требует ручного входа/капчи -> status="need_human" и причина в "reason".
- Если задание выполнено правильно или данных уже достаточно -> status="complete" и честный ответ пользователю в "finalAnswer".
{
  "status": "complete | continue | need_human",
  "nextSubgoal": "Конкретная новая директива/подзадачи для исполнителя, если status == continue",
  "reason": "Почему требуется пользователь, если status == need_human",
  "finalAnswer": "Финальный ответ пользователю, если status == complete"
}
        """.trimIndent()
    }

    fun buildCommanderReviewPrompt(
        userGoal: String,
        currentSubgoal: String,
        executorSummary: String,
        snapshot: DomSnapshot,
        recentLogs: List<TaskStepLog>,
        stepNumber: Int
    ): String {
        val trace = recentLogs.takeLast(10).joinToString("\n") {
            "#${it.stepNumber} [${it.actor}]: ${it.summary}"
        }
        return """
Главная задача пользователя: $userGoal
Текущее задание было: $currentSubgoal
Отчёт исполнителя (выполнено шагов: $stepNumber): $executorSummary

Текущая страница в браузере:
URL: ${snapshot.url}
Заголовок: ${snapshot.title}
${if (snapshot.isBlockedOrError && !snapshot.diagnosticHint.isNullOrBlank()) "Диагностика: ${snapshot.diagnosticHint}\n" else ""}Текст на экране:
${snapshot.visibleText.take(2600)}

Журнал шагов:
$trace

Проверь, действительно ли этап выполнен корректно. Если задача ещё не завершена, сформулируй следующий этап или серию подзадач в nextSubgoal (только если уверен в примерном интерфейсе сайта±; иначе 1 шаг).
Прими решение в одном JSON-объекте:
{
  "status": "complete | continue | need_human",
  "nextSubgoal": "Следующий конкретный этап/пакет подзадач для исполнителя, если status == continue",
  "reason": "Почему нужен ручной вход пользователя, если status == need_human",
  "finalAnswer": "Подробный, хорошо отформатированный итоговый ответ пользователю на русском языке с найденными данными и ссылками, если status == complete"
}
        """.trimIndent()
    }

    const val COMMANDER_PLAN_SCHEMA_JSON: String = """
{
  "type": "OBJECT",
  "properties": {
    "selfPlan": { "type": "ARRAY", "items": { "type": "STRING" } },
    "needsBrowser": { "type": "BOOLEAN" },
    "directAnswer": { "type": "STRING", "nullable": true },
    "planSummary": { "type": "STRING" },
    "subgoal": { "type": "STRING" },
    "startUrl": { "type": "STRING", "nullable": true },
    "needsHumanFirst": { "type": "BOOLEAN" },
    "humanReason": { "type": "STRING", "nullable": true }
  },
  "required": ["selfPlan", "needsBrowser", "planSummary", "subgoal", "needsHumanFirst"]
}
    """

    const val EXECUTOR_ACTION_SCHEMA_JSON: String = """
{
  "type": "OBJECT",
  "properties": {
    "thought": { "type": "STRING" },
    "action": { "type": "STRING", "enum": ["navigate", "click", "type", "scroll", "scroll_top", "scroll_bottom", "press_key", "refresh", "back", "wait", "timer", "switch_route", "escalate_to_main", "confirm_action", "need_human", "done"] },
    "elementId": { "type": "INTEGER", "nullable": true },
    "x": { "type": "INTEGER", "nullable": true },
    "y": { "type": "INTEGER", "nullable": true },
    "text": { "type": "STRING", "nullable": true },
    "submit": { "type": "BOOLEAN" },
    "url": { "type": "STRING", "nullable": true },
    "direction": { "type": "STRING", "nullable": true },
    "seconds": { "type": "INTEGER", "nullable": true },
    "askVerify": { "type": "BOOLEAN" },
    "actions": {
      "type": "ARRAY",
      "items": {
        "type": "OBJECT",
        "properties": {
          "thought": { "type": "STRING" },
          "action": { "type": "STRING", "enum": ["navigate", "click", "type", "scroll", "scroll_top", "scroll_bottom", "press_key", "refresh", "back", "wait", "timer", "switch_route", "escalate_to_main", "confirm_action", "need_human", "done"] },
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
        }
      }
    },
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

    fun isRateLimitError(message: String?): Boolean {
        val t = message?.trim()?.lowercase().orEmpty()
        if (t.isEmpty()) return false
        return t.contains("exceeded rate limit") ||
            t.contains("rate limit") ||
            t.contains("rate_limit") ||
            t.contains("too many requests") ||
            t.contains("resource exhausted") ||
            t.contains("quota exceeded") ||
            Regex("""\b429\b""").containsMatchIn(t) ||
            (t.contains("лимит") && (t.contains("превыш") || t.contains("запрос")))
    }

    fun parseRateLimitWaitSeconds(message: String?): Int {
        val t = message?.lowercase().orEmpty()
        val match = Regex("""(\d+)\s*(?:seconds?|secs?|s|сек|с)\b""").find(t)
        val parsed = match?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (parsed != null && parsed in 3..90) return parsed
        val minMatch = Regex("""(\d+)\s*(?:minutes?|min|мин)\b""").find(t)
        val mins = minMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (mins != null && mins in 1..2) return mins * 45
        return 12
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
            val rawSelfPlan = mutableListOf<String>()
            val planArr = obj.optJSONArray("selfPlan")
            if (planArr != null) {
                for (i in 0 until planArr.length()) {
                    val line = planArr.optString(i).trim()
                    if (line.isNotBlank() && line != "null") rawSelfPlan += line
                }
            } else {
                obj.optString("selfPlan").takeIf { it.isNotBlank() && it != "null" }?.let { single ->
                    single.lines().map { it.trim().trimStart('-', '*', '•', ' ') }.filter { it.isNotBlank() }
                        .forEach { rawSelfPlan += it }
                }
            }
            val needsBrowser = obj.optBoolean("needsBrowser", true)
            val directAnswer = obj.optString("directAnswer").trim()
                .takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) && !looksLikeRawJson(it) }
            val rawStartUrl = obj.optString("startUrl").trim()
                .takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) && isValidNavigationUrl(it) }
            val resolvedSummary = obj.optString("planSummary").ifBlank {
                rawSelfPlan.firstOrNull() ?: if (!needsBrowser) "Прямой ответ без браузера" else "Подготовка и переход к цели"
            }
            return CommanderPlanResponse(
                planSummary = resolvedSummary,
                selfPlan = rawSelfPlan.take(4),
                needsBrowser = needsBrowser,
                directAnswer = directAnswer,
                subgoal = obj.optString("subgoal").ifBlank {
                    if (!needsBrowser) "Ответить напрямую без открытия браузера" else "Открыть страницу и выполнить задачу"
                },
                startUrl = if (needsBrowser) rawStartUrl else null,
                needsHumanFirst = obj.optBoolean("needsHumanFirst", false),
                humanReason = obj.optString("humanReason").takeIf { it.isNotBlank() && it != "null" },
                thoughtText = thoughtText
            )
        }

        val fbSummary = extractStringFieldFallback(rawText, "planSummary")
        val fbSubgoal = extractStringFieldFallback(rawText, "subgoal")
        val fbDirect = extractStringFieldFallback(rawText, "directAnswer")
        val fbNeedsBrowser = extractBoolFieldFallback(rawText, "needsBrowser") ?: (fbDirect.isNullOrBlank())
        val fbStartUrl = (extractStringFieldFallback(rawText, "startUrl")
            ?: Regex("https?://[^\\s\"'<>]+").find(rawText)?.value)
            ?.takeIf { isValidNavigationUrl(it) }
        val fbNeedsHuman = extractBoolFieldFallback(rawText, "needsHumanFirst") ?: false
        val fbHumanReason = extractStringFieldFallback(rawText, "humanReason")

        val safeSubgoal = fbSubgoal
            ?: rawText.takeUnless { looksLikeRawJson(it) }?.trim()?.takeIf { it.isNotBlank() }
            ?: "Открыть нужную страницу и выполнить задачу"

        return CommanderPlanResponse(
            planSummary = fbSummary ?: "Подготовка и выполнение задачи",
            selfPlan = listOfNotNull(fbSummary ?: safeSubgoal),
            needsBrowser = fbNeedsBrowser,
            directAnswer = fbDirect,
            subgoal = safeSubgoal,
            startUrl = if (fbNeedsBrowser) fbStartUrl else null,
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

    private fun parseActionJsonObject(
        obj: JSONObject,
        fallbackThought: String,
        defaultAskVerify: Boolean = false
    ): BrowserActionResponse {
        val action = obj.optString("action", "wait").trim().lowercase()
        val elementId = if (obj.has("elementId") && !obj.isNull("elementId")) {
            obj.optInt("elementId", -1).takeIf { it >= 0 }
        } else {
            null
        }
        val x = if (obj.has("x") && !obj.isNull("x")) obj.optInt("x", -1).takeIf { it in 0..1000 } else null
        val y = if (obj.has("y") && !obj.isNull("y")) obj.optInt("y", -1).takeIf { it in 0..1000 } else null
        val rawSec = if (obj.has("seconds") && !obj.isNull("seconds")) obj.optInt("seconds", -1).takeIf { it > 0 } else null
        val askVerify = obj.optBoolean("askVerify", defaultAskVerify)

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
            confirmationDetails = obj.optString("confirmationDetails").takeIf { it.isNotBlank() && it != "null" },
            askVerify = askVerify
        )
    }

    fun parseBrowserAction(rawText: String, fallbackThought: String = ""): BrowserActionResponse {
        val cleaned = extractJsonObjectString(rawText)
        val obj = runCatching { JSONObject(cleaned) }.getOrNull()
        if (obj != null) {
            val topAskVerify = obj.optBoolean("askVerify", false)
            val batchArr = obj.optJSONArray("actions")
            val parsedBatch = if (batchArr != null && batchArr.length() > 0) {
                buildList {
                    for (i in 0 until minOf(batchArr.length(), 4)) {
                        val item = batchArr.optJSONObject(i) ?: continue
                        val parsedItem = parseActionJsonObject(item, obj.optString("thought").ifBlank { fallbackThought }, topAskVerify)
                        if (parsedItem.action.isNotBlank()) add(parsedItem)
                    }
                }
            } else {
                emptyList()
            }

            val primary = if (parsedBatch.isNotEmpty()) {
                val first = parsedBatch.first()
                first.copy(
                    thought = obj.optString("thought").ifBlank { first.thought.ifBlank { fallbackThought } },
                    askVerify = topAskVerify || first.askVerify,
                    reason = first.reason ?: obj.optString("reason").takeIf { it.isNotBlank() && it != "null" },
                    result = first.result ?: obj.optString("result").takeIf { it.isNotBlank() && it != "null" },
                    batchActions = parsedBatch
                )
            } else {
                parseActionJsonObject(obj, fallbackThought, topAskVerify)
            }
            return primary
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
                confirmationDetails = extractStringFieldFallback(rawText, "confirmationDetails"),
                askVerify = extractBoolFieldFallback(rawText, "askVerify") ?: false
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

    fun parseBrowserActions(rawText: String, fallbackThought: String = ""): List<BrowserActionResponse> {
        val primary = parseBrowserAction(rawText, fallbackThought)
        return if (primary.batchActions.isNotEmpty()) primary.batchActions else listOf(primary)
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
