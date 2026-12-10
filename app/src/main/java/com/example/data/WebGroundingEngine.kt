package com.example.data

import com.example.model.GroundingSource
import com.example.ui.webview.TaskNetworkRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.Locale

data class SearchHit(
    val title: String,
    val url: String,
    val snippet: String = ""
)

data class FetchedWebPage(
    val url: String,
    val title: String,
    val text: String
)

data class WebGroundingResult(
    val queries: List<String> = emptyList(),
    val sources: List<GroundingSource> = emptyList(),
    val promptContextBlock: String = ""
) {
    val hasGrounding: Boolean
        get() = promptContextBlock.isNotBlank() && sources.isNotEmpty()
}

object WebGroundingEngine {

    private const val MAX_DIRECT_URLS = 3
    private const val MAX_SEARCH_PAGES = 3
    private const val MAX_HTML_BYTES = 524_288
    private const val MAX_PAGE_TEXT_CHARS = 3_800
    private const val MAX_TOTAL_CONTEXT_CHARS = 11_500
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val urlRegex = Regex("""https?://[^\s<>"'\)\]]+""", RegexOption.IGNORE_CASE)

    fun extractUrls(text: String): List<String> {
        return urlRegex.findAll(text)
            .map { match ->
                match.value.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '>', '"', '\'')
            }
            .filter { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            .distinct()
            .take(MAX_DIRECT_URLS)
            .toList()
    }

    fun isTrivialDirectQuery(prompt: String): Boolean {
        val trimmed = prompt.trim()
        if (trimmed.isBlank()) return true
        if (trimmed == "Проанализируй вложения.") return true
        if (extractUrls(trimmed).isNotEmpty()) return false

        val normalized = trimmed
            .lowercase(Locale.ROOT)
            .replace('ё', 'е')
            .replace(Regex("""[?!.,:;«»"'()]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (normalized.isEmpty()) return true

        val greetingOnly = normalized in setOf(
            "привет", "здравствуй", "здравствуйте", "связь", "тест", "да", "нет",
            "hi", "hello", "hey", "ok", "ок", "понял", "спасибо", "thanks", "thank you"
        )
        if (greetingOnly) return true

        val trivialRandomOrGame = listOf(
            "орел или решка", "решка или орел", "подбрось монет", "брось монет", "кинь монет",
            "flip a coin", "toss a coin", "heads or tails", "coin flip",
            "случайное число", "рандомное число", "random number",
            "кинь кубик", "брось кубик", "подбрось кубик", "roll a dice", "roll dice",
            "камень ножницы бумага", "rock paper scissors", "да или нет", "yes or no"
        )
        if (trivialRandomOrGame.any { normalized.contains(it) }) return true

        // Simple math expression like "2+2" or "125 * 4 ="
        if (trimmed.length <= 48 &&
            Regex("""^[\d\s+\-*/().=^%?,]+$""").matches(trimmed) &&
            trimmed.any { it.isDigit() }
        ) {
            return true
        }

        val currentNewsOrLookup = listOf(
            "найди", "поищи", "загугли", "инфу", "информац", "обновлен", "новости",
            "сейчас", "сегодня", "вчера", "2025", "2026", "курс ", "погода", "цена",
            "сколько стоит", "когда выш", "актуальн", "changelog", "wiki", "вики",
            "youtube", "ютуб", "видео", "сайт", "search", "google", "latest", "current"
        )
        if (currentNewsOrLookup.any { normalized.contains(it) }) return false

        return normalized.startsWith("напиши стих") ||
            normalized.startsWith("сочини ") ||
            normalized.startsWith("переведи") ||
            normalized.startsWith("translate ")
    }

    fun shouldRunWebSearch(prompt: String, hasExplicitUrls: Boolean = false): Boolean {
        val trimmed = prompt.trim()
        if (trimmed.isBlank()) return false
        if (trimmed == "Проанализируй вложения.") return false
        if (!hasExplicitUrls && isTrivialDirectQuery(trimmed)) return false
        if (hasExplicitUrls && trimmed.length < 180) {
            val withoutUrls = urlRegex.replace(trimmed, "").trim()
            if (withoutUrls.length < 18) return false
        }

        val lower = trimmed.lowercase(Locale.ROOT)
        if (isTrivialDirectQuery(trimmed)) return false

        val explicitSearchKeywords = listOf(
            "найди", "поищи", "загугли", "инфу", "информац", "обновлен", "механик",
            "новости", "сейчас", "сегодня", "вчера", "2025", "2026", "курс ",
            "погода", "цена", "сколько стоит", "когда выш", "кто такой", "что такое",
            "последн", "актуальн", "версия", "changelog", "wiki", "вики",
            "search", "google", "latest", "current", "news", "price", "update", "how to"
        )
        if (explicitSearchKeywords.any { lower.contains(it) }) return true
        if (trimmed.contains("?")) return true
        // Longer natural-language knowledge requests benefit from grounding
        return trimmed.length >= 24 && !lower.startsWith("напиши стих") && !lower.startsWith("переведи")
    }

    fun cleanSearchQuery(prompt: String): String {
        val withoutUrls = urlRegex.replace(prompt, " ").trim()
        val stripped = withoutUrls
            .replace(Regex("""^(найди(\s+всю)?\s+инф(у|ормацию)\s+(о|про)|поищи\s+(в\s+гугле\s+)?|загугли\s+|расскажи(\s+подробно)?\s+(о|про)\s+)\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        val candidate = if (stripped.length >= 4) stripped else withoutUrls.ifBlank { prompt.trim() }
        return candidate.take(140)
    }

    suspend fun gatherGrounding(
        prompt: String,
        enableSearch: Boolean,
        enableUrlContext: Boolean,
        forceSearch: Boolean = false
    ): WebGroundingResult = withContext(Dispatchers.IO) {
        if (!enableSearch && !enableUrlContext) return@withContext WebGroundingResult()

        val directUrls = if (enableUrlContext) extractUrls(prompt) else emptyList()
        val runSearch = enableSearch && (forceSearch || shouldRunWebSearch(prompt, hasExplicitUrls = directUrls.isNotEmpty()))
        val searchQuery = if (runSearch) cleanSearchQuery(prompt) else ""

        val directPagesDeferred = async {
            if (directUrls.isEmpty()) emptyList()
            else coroutineScope {
                directUrls.map { url -> async { fetchUrlPage(url) } }.awaitAll().filterNotNull()
            }
        }

        val searchResultDeferred = async {
            if (searchQuery.isBlank()) emptyList()
            else searchAndFetchPages(searchQuery)
        }

        val directPages = directPagesDeferred.await()
        val searchPagesAndHits = searchResultDeferred.await()

        val sources = mutableListOf<GroundingSource>()
        val seenUrls = linkedSetOf<String>()
        val sb = StringBuilder()
        sb.append("[WEB_GROUNDING_CONTEXT]\n")
        sb.append("Актуальные данные, загруженные напрямую из сети для ответа на запрос пользователя (опирайся на эти факты и ссылайся на источники):\n")
        if (searchQuery.isNotBlank()) {
            sb.append("Поисковый запрос: ").append(searchQuery).append("\n")
        }

        var indexCounter = 1
        fun appendPageBlock(title: String, url: String, content: String, isUrlCtx: Boolean) {
            if (url.isBlank() || !seenUrls.add(url)) return
            if (sb.length >= MAX_TOTAL_CONTEXT_CHARS) return
            val safeTitle = title.ifBlank { url }
            sources += GroundingSource(title = safeTitle, url = url, isUrlContext = isUrlCtx)
            sb.append("\n[").append(indexCounter++).append("] ").append(safeTitle)
                .append(" — ").append(url).append("\n")
            val trimmedContent = content.trim()
            if (trimmedContent.isNotBlank()) {
                val allowed = (MAX_TOTAL_CONTEXT_CHARS - sb.length).coerceAtLeast(0).coerceAtMost(MAX_PAGE_TEXT_CHARS)
                if (allowed > 120) {
                    sb.append(trimmedContent.take(allowed)).append("\n")
                }
            }
        }

        directPages.forEach { page ->
            appendPageBlock(page.title, page.url, page.text, isUrlCtx = true)
        }
        searchPagesAndHits.forEach { (hit, page) ->
            val title = page?.title?.takeIf { it.isNotBlank() } ?: hit.title
            val content = buildString {
                if (hit.snippet.isNotBlank()) {
                    append(hit.snippet).append("\n")
                }
                if (page != null && page.text.isNotBlank()) {
                    append(page.text)
                }
            }
            appendPageBlock(title, hit.url, content, isUrlCtx = false)
        }
        sb.append("[/WEB_GROUNDING_CONTEXT]")

        if (sources.isEmpty()) {
            WebGroundingResult()
        } else {
            WebGroundingResult(
                queries = if (searchQuery.isNotBlank()) listOf(searchQuery) else emptyList(),
                sources = sources,
                promptContextBlock = sb.toString()
            )
        }
    }

    private suspend fun searchAndFetchPages(query: String): List<Pair<SearchHit, FetchedWebPage?>> =
        coroutineScope {
            val hits = mutableListOf<SearchHit>()
            val encoded = URLEncoder.encode(query, "UTF-8")

            // 1. DuckDuckGo HTML (clean static search results)
            val ddgHtml = downloadText("https://html.duckduckgo.com/html/?q=$encoded")
            if (!ddgHtml.isNullOrBlank()) {
                hits += parseDuckDuckGoResults(ddgHtml)
            }

            // 2. Fallback to Bing / Wikipedia if DuckDuckGo returned nothing
            if (hits.isEmpty()) {
                val bingHtml = downloadText("https://www.bing.com/search?q=$encoded")
                if (!bingHtml.isNullOrBlank()) {
                    hits += parseBingResults(bingHtml)
                }
            }
            if (hits.isEmpty()) {
                hits += queryWikipediaHits(query)
            }

            val topHits = hits
                .filter { it.url.startsWith("http://") || it.url.startsWith("https://") }
                .distinctBy { it.url }
                .take(MAX_SEARCH_PAGES)

            topHits.map { hit ->
                async {
                    val fetched = fetchUrlPage(hit.url)
                    hit to fetched
                }
            }.awaitAll()
        }

    fun fetchUrlPage(url: String): FetchedWebPage? {
        val rawHtml = downloadText(url) ?: return null
        val parsed = extractReadablePage(rawHtml, url)
        return parsed.takeIf { it.text.isNotBlank() }
    }

    internal fun parseDuckDuckGoResults(html: String): List<SearchHit> {
        val hits = mutableListOf<SearchHit>()
        val anchorRegex = Regex(
            """<a[^>]*class="[^"]*result__a[^"]*"[^>]*href="([^"]+)"[^>]*>(.*?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val snippetRegex = Regex(
            """<a[^>]*class="[^"]*result__snippet[^"]*"[^>]*>(.*?)</a>|<div[^>]*class="[^"]*result__snippet[^"]*"[^>]*>(.*?)</div>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )

        val anchors = anchorRegex.findAll(html).toList()
        val snippets = snippetRegex.findAll(html).map { m ->
            stripHtmlToPlain(m.groupValues.drop(1).firstOrNull { it.isNotBlank() }.orEmpty())
        }.toList()

        anchors.forEachIndexed { idx, match ->
            val rawHref = decodeHtmlEntities(match.groupValues[1])
            val resolvedUrl = unwrapDuckDuckGoHref(rawHref)
            val title = stripHtmlToPlain(match.groupValues[2])
            if (resolvedUrl.startsWith("http", ignoreCase = true) &&
                !resolvedUrl.contains("duckduckgo.com/y.js", ignoreCase = true) &&
                title.isNotBlank()
            ) {
                hits += SearchHit(
                    title = title,
                    url = resolvedUrl,
                    snippet = snippets.getOrNull(idx).orEmpty()
                )
            }
        }
        return hits
    }

    internal fun parseBingResults(html: String): List<SearchHit> {
        val hits = mutableListOf<SearchHit>()
        val itemRegex = Regex(
            """<li[^>]*class="[^"]*b_algo[^"]*"[^>]*>(.*?)</li>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val linkRegex = Regex(
            """<h2[^>]*>\s*<a[^>]*href="([^"]+)"[^>]*>(.*?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val descRegex = Regex(
            """<p[^>]*>(.*?)</p>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )

        for (itemMatch in itemRegex.findAll(html)) {
            val block = itemMatch.groupValues[1]
            val linkMatch = linkRegex.find(block) ?: continue
            val url = decodeHtmlEntities(linkMatch.groupValues[1])
            val title = stripHtmlToPlain(linkMatch.groupValues[2])
            val snippet = descRegex.find(block)?.let { stripHtmlToPlain(it.groupValues[1]) }.orEmpty()
            if (url.startsWith("http", ignoreCase = true) && title.isNotBlank()) {
                hits += SearchHit(title = title, url = url, snippet = snippet)
            }
        }
        return hits
    }

    private fun queryWikipediaHits(query: String): List<SearchHit> {
        val hits = mutableListOf<SearchHit>()
        val encoded = URLEncoder.encode(query, "UTF-8")
        val hasCyrillic = query.any { it in '\u0400'..'\u04FF' }
        val lang = if (hasCyrillic) "ru" else "en"
        val raw = downloadText("https://$lang.wikipedia.org/w/api.php?action=opensearch&search=$encoded&limit=3&format=json")
            ?: return emptyList()
        runCatching {
            val root = JSONArray(raw)
            val titles = root.optJSONArray(1) ?: return@runCatching
            val descs = root.optJSONArray(2)
            val urls = root.optJSONArray(3) ?: return@runCatching
            for (i in 0 until minOf(titles.length(), urls.length())) {
                val t = titles.optString(i).trim()
                val u = urls.optString(i).trim()
                val d = descs?.optString(i)?.trim().orEmpty()
                if (t.isNotBlank() && u.startsWith("http")) {
                    hits += SearchHit(title = t, url = u, snippet = d)
                }
            }
        }
        return hits
    }

    internal fun unwrapDuckDuckGoHref(href: String): String {
        val normalized = when {
            href.startsWith("//") -> "https:$href"
            href.startsWith("/") -> "https://duckduckgo.com$href"
            else -> href
        }
        val uddgMarker = "uddg="
        val idx = normalized.indexOf(uddgMarker)
        if (idx == -1) return normalized
        val encoded = normalized.substring(idx + uddgMarker.length).substringBefore("&")
        return runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(normalized)
    }

    internal fun extractReadablePage(rawHtml: String, url: String): FetchedWebPage {
        val titleMatch = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(rawHtml)
        val title = titleMatch?.let { stripHtmlToPlain(it.groupValues[1]) }.orEmpty().ifBlank { url }

        val cleaned = rawHtml
            .replace(Regex("""<script\b[^>]*>.*?</script>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
            .replace(Regex("""<style\b[^>]*>.*?</style>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
            .replace(Regex("""<noscript\b[^>]*>.*?</noscript>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
            .replace(Regex("""<svg\b[^>]*>.*?</svg>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
            .replace(Regex("""<nav\b[^>]*>.*?</nav>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
            .replace(Regex("""<footer\b[^>]*>.*?</footer>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
            .replace(Regex("""</?(p|div|li|br|h[1-6]|tr|section|article)\b[^>]*>""", RegexOption.IGNORE_CASE), "\n")

        val plain = stripHtmlToPlain(cleaned)
            .replace(Regex("""[ \t]{2,}"""), " ")
            .replace(Regex(""" *\n *"""), "\n")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
            .take(MAX_PAGE_TEXT_CHARS)

        return FetchedWebPage(url = url, title = title, text = plain)
    }

    private fun stripHtmlToPlain(fragment: String): String {
        val withoutTags = fragment.replace(Regex("""<[^>]+>"""), " ")
        return decodeHtmlEntities(withoutTags)
            .replace(Regex("""[ \t\r]+"""), " ")
            .trim()
    }

    private fun decodeHtmlEntities(input: String): String {
        return input
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace(Regex("""&#(\d+);""")) { m ->
                val code = m.groupValues[1].toIntOrNull()
                if (code != null && code in 32..0xFFFF) code.toChar().toString() else " "
            }
    }

    private fun downloadText(urlString: String): String? {
        val preferDirectFirst = urlString.contains(".ru/", ignoreCase = true) ||
            urlString.endsWith(".ru", ignoreCase = true)
        return downloadWithRouting(urlString, preferVpn = !preferDirectFirst)
            ?: downloadWithRouting(urlString, preferVpn = preferDirectFirst)
    }

    private fun downloadWithRouting(urlString: String, preferVpn: Boolean): String? {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(urlString)
            connection = if (preferVpn) {
                TaskNetworkRouter.openConnectionPreferringVpn(url)
            } else {
                TaskNetworkRouter.openConnectionDirect(url)
            }.apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 7_500
                readTimeout = 9_500
                setRequestProperty("User-Agent", BROWSER_UA)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/json,text/plain;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7")
            }

            val code = connection.responseCode
            if (code !in 200..299) return null

            val contentType = connection.contentType.orEmpty().lowercase(Locale.ROOT)
            if (contentType.isNotBlank() &&
                !contentType.contains("text") &&
                !contentType.contains("html") &&
                !contentType.contains("json") &&
                !contentType.contains("xml")
            ) {
                return null
            }

            val charsetName = Regex("""charset=([^\s;]+)""", RegexOption.IGNORE_CASE)
                .find(contentType)?.groupValues?.getOrNull(1)?.trim('"', '\'')
            val charset = runCatching {
                if (charsetName != null) Charset.forName(charsetName) else Charsets.UTF_8
            }.getOrDefault(Charsets.UTF_8)

            readCappedBytes(connection.inputStream, MAX_HTML_BYTES).toString(charset)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun readCappedBytes(stream: InputStream, maxBytes: Int): ByteArray {
        val buffer = ByteArray(8192)
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        stream.use { input ->
            while (total < maxBytes) {
                val read = input.read(buffer, 0, minOf(buffer.size, maxBytes - total))
                if (read <= 0) break
                out.write(buffer, 0, read)
                total += read
            }
        }
        return out.toByteArray()
    }
}
