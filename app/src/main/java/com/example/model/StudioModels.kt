package com.example.model

enum class StudioTab {
    STUDIO,
    SECTIONS,
    PROMPTS,
    TOOLS
}

enum class StudioWorkspaceMode(val id: String, val label: String) {
    GEMINI_APP("gemini_app", "Gemini"),
    WEB_STUDIO("web_studio", "AI Studio"),
    ARENA_WEB("arena_web", "Arena AI");

    val isWebWorkspace: Boolean
        get() = this != GEMINI_APP

    companion object {
        fun fromId(id: String?): StudioWorkspaceMode =
            entries.firstOrNull { it.id == id } ?: GEMINI_APP
    }
}

enum class AppThemeMode(val id: String) {
    SYSTEM("system"),
    DARK("dark"),
    LIGHT("light");

    companion object {
        fun fromId(id: String?): AppThemeMode =
            entries.firstOrNull { it.id == id } ?: SYSTEM
    }
}

enum class SectionKind {
    NEW_CHAT,
    LIBRARY,
    BUILD_APPS,
    LIVE,
    API_KEYS,
    USAGE,
    DOCS,
    ARENA_WEB
}

enum class ChatRole {
    USER,
    MODEL
}

enum class ThinkingLevel(
    val apiValue: String,
    val label: String,
    val shortLabel: String,
    val subtitle: String
) {
    LOW("LOW", "Low", "Low", "Быстрый ответ с минимумом рассуждений"),
    MEDIUM("MEDIUM", "Medium", "Med", "Баланс скорости и глубины анализа"),
    HIGH("HIGH", "High", "High", "Глубокое рассуждение (по умолчанию)"),
    XHIGH("XHIGH", "XHigh", "XHigh", "Максимальная глубина Gemini 4 для сложнейших задач");

    companion object {
        fun fromApiValue(value: String?): ThinkingLevel =
            entries.firstOrNull { it.apiValue.equals(value, ignoreCase = true) } ?: HIGH
    }
}

enum class VideoProcessingMode(
    val id: String,
    val apiMediaProcessing: String,
    val label: String,
    val shortLabel: String,
    val description: String
) {
    NORMAL(
        id = "normal",
        apiMediaProcessing = "STATIC",
        label = "Обычное (1 FPS)",
        shortLabel = "1 FPS",
        description = "Стандартный статичный разбор видео с фиксированной частотой кадров (экономит токены)"
    ),
    AGENTIC(
        id = "agentic",
        apiMediaProcessing = "AGENTIC",
        label = "Agentic Video",
        shortLabel = "Agentic",
        description = "Адаптивное агентное зрение как в AI Studio: модель сама выбирает ключевые фрагменты и кадры"
    );

    companion object {
        fun fromId(id: String?): VideoProcessingMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: NORMAL
    }
}

data class GeminiModelOption(
    val id: String,
    val label: String,
    val badge: String,
    val description: String,
    val isLive: Boolean = false,
    val supportsXHighThinking: Boolean = false
)

enum class AttachmentUploadStatus {
    PREPARING,
    UPLOADING,
    READY,
    ERROR
}

data class ChatAttachment(
    val fileName: String,
    val mimeType: String,
    val base64Data: String = "",
    val isImage: Boolean = false,
    val isVideo: Boolean = false,
    val isAudio: Boolean = false,
    val localPath: String? = null,
    val sizeBytes: Long = 0L,
    val id: String = java.util.UUID.randomUUID().toString(),
    val uploadStatus: AttachmentUploadStatus = AttachmentUploadStatus.READY,
    val uploadError: String? = null
) {
    val isVisualMedia: Boolean
        get() = isImage || isVideo
}

data class ChatAttachmentMeta(
    val fileName: String,
    val mimeType: String,
    val localPath: String? = null,
    val isImage: Boolean = false,
    val isVideo: Boolean = false,
    val isAudio: Boolean = false
)

data class GroundingSource(
    val title: String,
    val url: String,
    val isUrlContext: Boolean = false
)

data class ChatMessage(
    val id: String,
    val role: ChatRole,
    val text: String,
    val thinkingText: String = "",
    val timestampMillis: Long = System.currentTimeMillis(),
    val attachmentName: String? = null,
    val attachments: List<ChatAttachmentMeta> = emptyList(),
    val groundingSources: List<GroundingSource> = emptyList(),
    val searchQueries: List<String> = emptyList(),
    val isStreaming: Boolean = false,
    val isError: Boolean = false,
    val isBuildMode: Boolean = false
)

data class ChatSession(
    val id: String,
    val title: String,
    val modelId: String = StudioCatalog.geminiModels.first().id,
    val isBuildMode: Boolean = false,
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val messages: List<ChatMessage> = emptyList(),
    val sourceUrl: String? = null
)

data class GeminiStarterPrompt(
    val id: String,
    val title: String,
    val subtitle: String,
    val prompt: String,
    val isBuild: Boolean = false
)

data class StudioSection(
    val id: String,
    val title: String,
    val subtitle: String,
    val url: String,
    val badge: String,
    val kind: SectionKind
)

data class PromptTemplate(
    val id: String,
    val title: String,
    val category: String,
    val description: String,
    val content: String
)

data class PromptWrapper(
    val id: String,
    val label: String,
    val prefix: String,
    val suffix: String
)

data class VisitedPage(
    val url: String,
    val title: String,
    val timestampMillis: Long
)

data class SlideThemePreset(
    val id: String,
    val label: String,
    val bgHex: String,
    val textHex: String,
    val accentHex: String
)

object StudioCatalog {
    const val BASE_URL = "https://aistudio.google.com/"
    const val API_KEY_URL = "https://aistudio.google.com/apikey"
    const val BUILD_APPS_URL = "https://aistudio.google.com/apps"
    const val ARENA_URL = "https://arena.ai/"
    const val MAX_MEDIA_ATTACHMENTS = 10

    val geminiModels: List<GeminiModelOption> = listOf(
        GeminiModelOption(
            id = "gemini-4-hydrogen",
            label = "4 Hydrogen",
            badge = "Free · Gemini 4",
            description = "Быстрая модель Gemini 4 для кода, чата и Build — доступна на бесплатном уровне",
            supportsXHighThinking = true
        ),
        GeminiModelOption(
            id = "gemini-3.8-live-extended-thinking",
            label = "3.8 Live Thinking",
            badge = "Live · Extended",
            description = "Live API (WebSocket) с фоновым глубоким мышлением, озвучкой и текстом",
            isLive = true,
            supportsXHighThinking = false
        ),
        GeminiModelOption(
            id = "gemini-3.8-flash",
            label = "3.8 Flash",
            badge = "3.8 · Быстрая",
            description = "Высокоэффективная мультимодальная модель Gemini 3.8 с мышлением",
            supportsXHighThinking = false
        ),
        GeminiModelOption(
            id = "gemini-4-neon",
            label = "4 Neon",
            badge = "Paid · Frontier",
            description = "Мощная модель Gemini 4 для сложной инженерии (требует платный тариф)",
            supportsXHighThinking = true
        ),
        GeminiModelOption(
            id = "gemini-4-carbon",
            label = "4 Carbon",
            badge = "Paid · Flagship",
            description = "Флагман Gemini 4 для глубочайшего анализа и архитектуры (платный тариф)",
            supportsXHighThinking = true
        )
    )

    fun modelById(id: String?): GeminiModelOption =
        geminiModels.firstOrNull { it.id == id } ?: geminiModels.first()

    val DEFAULT_STRUCTURED_SCHEMA_JSON: String = """
        {
          "type": "OBJECT",
          "properties": {
            "summary": { "type": "STRING" },
            "points": { "type": "ARRAY", "items": { "type": "STRING" } },
            "confidence": { "type": "STRING", "enum": ["low", "medium", "high"] }
          },
          "required": ["summary", "points"]
        }
    """.trimIndent()

    val TASK_ACTION_SCHEMA_JSON: String = """
        {
          "type": "OBJECT",
          "properties": {
            "thought": { "type": "STRING" },
            "action": { "type": "STRING", "enum": ["click", "type", "scroll", "navigate", "back", "wait", "need_human", "done"] },
            "x": { "type": "INTEGER" },
            "y": { "type": "INTEGER" },
            "text": { "type": "STRING" },
            "submit": { "type": "BOOLEAN" },
            "result": { "type": "STRING" }
          },
          "required": ["thought", "action"]
        }
    """.trimIndent()

    val starterPrompts: List<GeminiStarterPrompt> = listOf(
        GeminiStarterPrompt(
            id = "starter_plan",
            title = "Разобрать задачу по шагам",
            subtitle = "Структурированный план, риски и решение",
            prompt = "Разбери задачу по шагам, предложи оптимальную архитектуру и отметь потенциальные подводные камни для мобильного офлайн-первого приложения."
        ),
        GeminiStarterPrompt(
            id = "starter_code",
            title = "Написать и выполнить код",
            subtitle = "Python-вычисления и разбор алгоритма",
            prompt = "Выполни Python-код, чтобы рассчитать сложные проценты по месяцам за 5 лет при ставке 14% годовых и ежемесячном пополнении 10 000 ₽, и покажи таблицу по годам."
        ),
        GeminiStarterPrompt(
            id = "starter_slides",
            title = "Презентация (.PPTX)",
            subtitle = "Готовые слайды с экспортом в файл",
            prompt = "Сделай презентацию на 6 слайдов на тему: «Будущее мобильного ИИ» в формате [[SLIDES_START]]...[[SLIDES_END]] с фото из Википедии."
        ),
        GeminiStarterPrompt(
            id = "starter_search",
            title = "Найти актуальные факты",
            subtitle = "Поиск в Google + разбор ссылок",
            prompt = "Найди актуальные новости и факты из Google Search по теме: ключевые релизы Android 16 и Jetpack Compose за последний год. Приведи ссылки на источники."
        )
    )

    val aiStudioSections: List<StudioSection> = listOf(
        StudioSection(
            id = "new_chat",
            title = "Чат",
            subtitle = "Веб-чат Google AI Studio Playground (обычный режим)",
            url = "https://aistudio.google.com/prompts/new_chat",
            badge = "Chat",
            kind = SectionKind.NEW_CHAT
        ),
        StudioSection(
            id = "apikey",
            title = "Получить Gemini API-ключ",
            subtitle = "Создать бесплатный Gemini API key в Google AI Studio",
            url = API_KEY_URL,
            badge = "Keys",
            kind = SectionKind.API_KEYS
        ),
        StudioSection(
            id = "apps",
            title = "Build / Приложения (Web)",
            subtitle = "Веб-конструктор AI Studio Build для создания приложений в браузере",
            url = BUILD_APPS_URL,
            badge = "Build",
            kind = SectionKind.BUILD_APPS
        ),
        StudioSection(
            id = "library",
            title = "Моя библиотека",
            subtitle = "Сохранённые промпты, наборы данных и история экспериментов",
            url = "https://aistudio.google.com/library",
            badge = "Saved",
            kind = SectionKind.LIBRARY
        ),
        StudioSection(
            id = "live",
            title = "Stream / Live",
            subtitle = "Голосовое и мультимодальное взаимодействие в реальном времени",
            url = "https://aistudio.google.com/live",
            badge = "Audio",
            kind = SectionKind.LIVE
        ),
        StudioSection(
            id = "usage",
            title = "Лимиты и биллинг",
            subtitle = "Статистика запросов, токенов и уровни доступа API",
            url = "https://aistudio.google.com/usage",
            badge = "Usage",
            kind = SectionKind.USAGE
        ),
        StudioSection(
            id = "docs",
            title = "Документация API",
            subtitle = "Справочник по моделям Gemini, SDK и структурированному выводу",
            url = "https://ai.google.dev/gemini-api/docs",
            badge = "Docs",
            kind = SectionKind.DOCS
        )
    )

    val sections: List<StudioSection> = aiStudioSections

    fun sectionById(id: String?): StudioSection =
        sections.firstOrNull { it.id == id }
            ?: StudioSection(
                id = "new_chat",
                title = "AI Studio",
                subtitle = "Рабочая область Google AI Studio",
                url = "https://aistudio.google.com/prompts/new_chat",
                badge = "Web",
                kind = SectionKind.NEW_CHAT
            )

    val wrappers: List<PromptWrapper> = listOf(
        PromptWrapper("context", "<context>", "<context>\n", "\n</context>"),
        PromptWrapper("task", "<task>", "<task>\n", "\n</task>"),
        PromptWrapper("constraints", "<constraints>", "<constraints>\n", "\n</constraints>"),
        PromptWrapper("code", "```code```", "```\n", "\n```"),
        PromptWrapper("json", "JSON схема", "Верни ответ строго в формате JSON без markdown-обёрток:\n{\n  \n}", "")
    )

    const val buildModeSystemInstruction: String = """
Режим BUILD активен. Когда пользователь просит создать приложение, сайт, игру, калькулятор, дашборд или интерфейс:
1. Создай полностью рабочее, автономное, адаптивное под мобильный экран одностраничное веб-приложение в ОДНОМ блоке ```html ... ```.
2. Включи весь HTML, современный CSS (адаптивный дизайн, плавные переходы, dark-friendly палитра) и чистый JavaScript внутрь этого файла без внешних сборок (при необходимости используй встроенный SVG и Canvas).
3. Кратко опиши, что умеет приложение, и вставь готовый блок ```html ... ``` — пользователь сможет сразу запустить его в интерактивном превью.
    """

    val agentModulesSystemInstruction: String = """
Когда пользователь просит презентацию, таблицу, документ, расписание, план задач, карту мыслей или карточки/квиз, выводи структурированный JSON строго внутри соответствующих тегов-маркеров (без лишних комментариев внутри JSON):

1. Презентация (.pptx, при желании можно указать "image_query" на английском для реального фото из Википедии):
[[SLIDES_START]]
{"title":"Название","theme":{"bg":"#0F172A","text":"#F8FAFC","accent":"#38BDF8"},"slides":[{"layout":"cover","title":"Заголовок","subtitle":"Подзаголовок","image_query":"Colosseum Rome"},{"layout":"content","title":"Слайд 2","bullets":["Пункт 1","Пункт 2"],"image_query":"Solar panels desert","notes":"Заметка спикера"}]}
[[SLIDES_END]]

2. Таблица Excel (.xlsx / .csv):
[[EXCEL_START]]
{"title":"Название таблицы","sheets":[{"name":"Лист 1","columns":["Столбец 1","Столбец 2"],"rows":[["Текст",100],["Итого","=SUM(B2:B2)"]]}]}
[[EXCEL_END]]

3. Документ Word (.docx):
[[WORD_START]]
{"title":"Заголовок документа","subtitle":"Подзаголовок","sections":[{"heading":"Раздел 1","level":1,"paragraphs":["Текст абзаца"],"bullets":["Пункт списка"],"callout":"Важное примечание","table":{"headers":["Поле","Значение"],"rows":[["A","1"]]}}]}
[[WORD_END]]

4. Календарь событий (.ics):
[[CALENDAR_START]]
{"title":"План событий","events":[{"title":"Встреча","start":"2026-12-05T10:00","end":"2026-12-05T11:00","location":"Онлайн","description":"Описание"}]}
[[CALENDAR_END]]

5. Чек-лист / задачи (.md):
[[TASKS_START]]
{"title":"План задач","items":[{"text":"Сделать шаг 1","done":false,"category":"Работа","priority":"Высокий"}]}
[[TASKS_END]]

6. Карта мыслей (.svg):
[[MINDMAP_START]]
{"title":"Карта темы","root":"Центральная тема","branches":[{"title":"Ветка 1","children":["Подтема А","Подтема Б"]}]}
[[MINDMAP_END]]

7. Карточки или квиз:
[[CARDS_START]]
{"title":"Повторение","cards":[{"front":"Термин","back":"Определение"},{"question":"Вопрос теста?","options":["Вариант А","Вариант Б"],"answer":0,"explanation":"Почему верно"}]}
[[CARDS_END]]
    """.trimIndent()

    val templates: List<PromptTemplate> = listOf(
        PromptTemplate(
            id = "mod_build_webapp",
            title = "Build: интерактивное мини-приложение",
            category = "Build",
            description = "Создаёт готовый HTML/CSS/JS прототип, который можно сразу запустить в превью",
            content = """
Создай современное интерактивное одностраничное веб-приложение (HTML + CSS + JS в одном файле ```html ... ```) на тему: «УКАЖИТЕ ИДЕЮ».
Требования:
- Отличная мобильная адаптивность и стильный современный UI
- Полная интерактивность без серверной части (сохранение состояния в localStorage)
- Без заглушек — всё должно сразу работать
            """.trimIndent()
        ),
        PromptTemplate(
            id = "mod_all_system",
            title = "Все AI-модули (PPTX, XLSX, DOCX…)",
            category = "Модули",
            description = "Системная инструкция: учит модель выводить слайды, Excel, Word, календарь, задачи, карты и квизы",
            content = agentModulesSystemInstruction
        ),
        PromptTemplate(
            id = "mod_slides",
            title = "Создать презентацию (.PPTX)",
            category = "Презентация",
            description = "Откроет интерактивный просмотрщик слайдов с фото из Википедии и экспортом в .pptx",
            content = """
Сделай презентацию на тему: «УКАЖИТЕ ТЕМУ» (6–8 слайдов). Для ключевых слайдов добавляй поле "image_query" (короткий запрос на английском для подгрузки реального фото из Википедии).
Выведи результат строго в формате:
[[SLIDES_START]]
{"title":"Название презентации","theme":{"bg":"#0F172A","text":"#F8FAFC","accent":"#38BDF8"},"slides":[{"layout":"cover","title":"Титульный слайд","subtitle":"Подзаголовок","image_query":"Topic cover photo"},{"layout":"content","title":"Ключевая идея","bullets":["Факт 1","Факт 2","Факт 3"],"image_query":"Relevant subject","notes":"Комментарий спикера"}]}
[[SLIDES_END]]
            """.trimIndent()
        ),
        PromptTemplate(
            id = "mod_excel",
            title = "Создать таблицу Excel (.XLSX)",
            category = "Excel",
            description = "Откроет таблицу с фильтром и экспортом в .xlsx с формулами и .csv",
            content = """
Составь таблицу с расчётами и формулами для задачи: «УКАЖИТЕ ТЕМУ».
Выведи результат строго в формате:
[[EXCEL_START]]
{"title":"Название таблицы","sheets":[{"name":"Данные","columns":["Наименование","Кол-во","Цена","Сумма"],"rows":[["Позиция 1",2,1500,"=B2*C2"],["Итого","","","=SUM(D2:D2)"]]}]}
[[EXCEL_END]]
            """.trimIndent()
        ),
        PromptTemplate(
            id = "mod_word",
            title = "Создать документ Word (.DOCX)",
            category = "Word",
            description = "Откроет читалку отчёта и сохранит готовый документ .docx с таблицами и врезками",
            content = """
Напиши структурированный отчёт / документ на тему: «УКАЖИТЕ ТЕМУ».
Выведи результат строго в формате:
[[WORD_START]]
{"title":"Заголовок отчёта","subtitle":"Краткое описание","sections":[{"heading":"1. Основные выводы","level":1,"paragraphs":["Абзац текста..."],"bullets":["Тезис 1","Тезис 2"],"callout":"Ключевой вывод"}]}
[[WORD_END]]
            """.trimIndent()
        ),
        PromptTemplate(
            id = "mod_calendar",
            title = "Создать расписание (.ICS)",
            category = "Календарь",
            description = "Сформирует карточки событий и файл .ics для добавления в Календарь",
            content = """
Составь расписание / график для: «УКАЖИТЕ ТЕМУ» с датами в формате YYYY-MM-DDTHH:MM.
Выведи результат строго в формате:
[[CALENDAR_START]]
{"title":"Расписание","events":[{"title":"Событие 1","start":"2026-12-05T10:00","end":"2026-12-05T11:30","location":"Где проходит","description":"Детали"}]}
[[CALENDAR_END]]
            """.trimIndent()
        ),
        PromptTemplate(
            id = "mod_tasks",
            title = "Чек-лист / План действий",
            category = "Задачи",
            description = "Интерактивный список с галочками, прогрессом и экспортом в Markdown",
            content = """
Составь пошаговый чек-лист для задачи: «УКАЖИТЕ ТЕМУ».
Выведи результат строго в формате:
[[TASKS_START]]
{"title":"План выполнения","items":[{"text":"Первый шаг","done":false,"category":"Старт","priority":"Высокий"}]}
[[TASKS_END]]
            """.trimIndent()
        ),
        PromptTemplate(
            id = "mod_mindmap",
            title = "Интеллект-карта (.SVG)",
            category = "Схема",
            description = "Нарисует векторную карту мыслей и сохранит её как .svg",
            content = """
Построй иерархическую карту мыслей (mindmap) по теме: «УКАЖИТЕ ТЕМУ».
Выведи результат строго в формате:
[[MINDMAP_START]]
{"title":"Карта темы","root":"Главная тема","branches":[{"title":"Раздел 1","children":["Пункт 1.1","Пункт 1.2"]},{"title":"Раздел 2","children":["Пункт 2.1","Пункт 2.2"]}]}
[[MINDMAP_END]]
            """.trimIndent()
        ),
        PromptTemplate(
            id = "mod_cards",
            title = "Флеш-карточки / Квиз",
            category = "Обучение",
            description = "Интерактивный тренажёр с переворотом карточек и проверкой ответов",
            content = """
Создай набор учебных карточек и тестовых вопросов по теме: «УКАЖИТЕ ТЕМУ».
Выведи результат строго в формате:
[[CARDS_START]]
{"title":"Тренажёр по теме","cards":[{"front":"Термин или вопрос","back":"Развёрнутый ответ"},{"question":"Тестовый вопрос?","options":["Вариант 1","Вариант 2","Вариант 3"],"answer":0,"explanation":"Пояснение"}]}
[[CARDS_END]]
            """.trimIndent()
        ),
        PromptTemplate(
            id = "code_review",
            title = "Глубокий код-ревью",
            category = "Разработка",
            description = "Поиск багов, утечек памяти и узких мест с конкретными патчами",
            content = """
<role>Ты опытный Senior-инженер.</role>
<task>Проанализируй приведённый код и найди:
1. Логические ошибки и граничные случаи
2. Проблемы производительности и безопасности
3. Конкретные улучшения читаемости</task>
<format>Для каждого замечания укажи: [Критичность] — суть проблемы — исправленный фрагмент кода.</format>
<code_input>
ВСТАВЬТЕ КОД СЮДА
</code_input>
            """.trimIndent()
        ),
        PromptTemplate(
            id = "architecture_plan",
            title = "План архитектуры",
            category = "Проектирование",
            description = "Структурированный разбор новой фичи до написания кода",
            content = """
<task>Спроектируй техническую архитектуру для следующей задачи:</task>
<goal>ОПИШИТЕ ИДЕЮ</goal>
<requirements>
- Предложи структуру модулей и потоков данных
- Укажи ключевые риски и компромиссы
- Дай пошаговый план реализации (MVP -> Full)
</requirements>
            """.trimIndent()
        ),
        PromptTemplate(
            id = "system_instruction",
            title = "Системная инструкция",
            category = "Настройка модели",
            description = "Чёткий каркас System Instruction для стабильного поведения модели",
            content = """
Ты точный технический ассистент.
Правила работы:
- Отвечай кратко, по делу, на русском языке.
- Если входных данных недостаточно — сначала задай до 3 уточняющих вопросов.
- Не выдумывай несуществующие API, методы или факты; прямо отмечай неуверенность.
- Примеры кода приводи полностью рабочими, без заглушек `// ...`.
            """.trimIndent()
        ),
        PromptTemplate(
            id = "translate_tech",
            title = "Точный технический перевод",
            category = "Текст",
            description = "Перевод документации и UI-строк без потери смысла",
            content = """
Переведи текст ниже на естественный русский язык, сохраняя:
- Исходное форматирование Markdown и блоки кода
- Устоявшиеся технические термины (где уместно, оставляй оригинал в скобках)
- Лаконичный тон без канцеляризмов

Текст:
ВСТАВЬТЕ ТЕКСТ
            """.trimIndent()
        ),
        PromptTemplate(
            id = "summarize",
            title = "Выжимка и тезисы",
            category = "Аналитика",
            description = "Превращает длинную статью, лог или переписку в чёткое резюме",
            content = """
Сделай структурированное резюме материала ниже:
1. Главная мысль (1–2 предложения)
2. Ключевые факты и цифры (маркированный список)
3. Открытые вопросы или действия, которые нужно предпринять

Материал:
ВСТАВЬТЕ МАТЕРИАЛ
            """.trimIndent()
        )
    )

    val slideThemePresets: List<SlideThemePreset> = listOf(
        SlideThemePreset("night_cyan", "Тёмный Tech", "#0F172A", "#F8FAFC", "#38BDF8"),
        SlideThemePreset("emerald", "Изумруд", "#064E3B", "#ECFDF5", "#34D399"),
        SlideThemePreset("graphite", "Графит", "#18181B", "#FAFAFA", "#A78BFA"),
        SlideThemePreset("light", "Светлый", "#F8FAFC", "#0F172A", "#2563EB"),
        SlideThemePreset("terracotta", "Тёплый", "#1C1917", "#FAF5F0", "#F97316")
    )

    val slideTonePresets: List<String> = listOf(
        "Учебная",
        "Бизнес / питч",
        "Техническая",
        "Краткие тезисы"
    )

    val slideCountOptions: List<Int> = listOf(5, 7, 10, 12)

    fun buildPresentationPrompt(
        topic: String,
        slideCount: Int,
        theme: SlideThemePreset,
        tone: String,
        includeWikiPhotos: Boolean,
        includeTwoColumns: Boolean,
        includeSpeakerNotes: Boolean
    ): String {
        val cleanTopic = topic.trim().ifBlank { "УКАЖИТЕ ТЕМУ" }
        val rules = buildList {
            add("- Подача: $tone, 3–5 ёмких тезисов на слайд без воды.")
            if (includeWikiPhotos) {
                add("- Для ключевых слайдов добавляй \"image_query\" — короткий запрос на английском (2–4 слова, например \"Colosseum Rome\") для реального фото из Википедии.")
            }
            if (includeTwoColumns) {
                add("- Для сравнений или плюсов/минусов используй \"layout\":\"two_col\" с массивами \"left\" и \"right\".")
            }
            if (includeSpeakerNotes) {
                add("- На каждый слайд добавь поле \"notes\" с коротким текстом для выступления спикера.")
            }
        }.joinToString("\n")

        val coverPhoto = if (includeWikiPhotos) ""","image_query":"Topic cover photo"""" else ""
        val contentPhoto = if (includeWikiPhotos) ""","image_query":"Subject photo"""" else ""
        val notesField = if (includeSpeakerNotes) ""","notes":"Комментарий спикера"""" else ""
        val twoColExample = if (includeTwoColumns) {
            """,{"layout":"two_col","title":"Сравнение","left":["Плюс А","Факт А"],"right":["Плюс Б","Факт Б"]$notesField}"""
        } else ""

        return """
Создай презентацию на тему: «$cleanTopic» ровно на $slideCount слайдов.
Требования:
$rules

Выведи результат строго в одном JSON-блоке между маркерами [[SLIDES_START]] и [[SLIDES_END]] без лишнего текста внутри:
[[SLIDES_START]]
{"title":"$cleanTopic","theme":{"bg":"${theme.bgHex}","text":"${theme.textHex}","accent":"${theme.accentHex}"},"slides":[{"layout":"cover","title":"$cleanTopic","subtitle":"Ключевой обзор"$coverPhoto$notesField},{"layout":"content","title":"Раздел 1","bullets":["Тезис 1","Тезис 2","Тезис 3"]$contentPhoto$notesField}$twoColExample]}
[[SLIDES_END]]
        """.trimIndent()
    }
}
