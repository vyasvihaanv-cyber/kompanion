package com.kompanion.app.core.catalog

import com.kompanion.app.core.model.BookSearchResult
import com.kompanion.app.core.model.BookSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Searches Wikisource (public-domain texts transcribed by volunteers).
 *
 * Book IDs are "<lang>:<Page_title>", e.g. "en:Pride_and_Prejudice_(1817)".
 * The Kindle plugin downloads an EPUB via Wikimedia's official WSExport tool.
 * Prefix a query with a language code ("fr: Les Misérables") to search
 * another language edition; English is the default.
 */
class WikisourceClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun search(query: String): List<BookSearchResult> = withContext(Dispatchers.IO) {
        val (lang, terms) = splitLanguage(query)
        val effective = terms.ifEmpty { "novel" }
        val url = HttpUrl.Builder()
            .scheme("https")
            .host("$lang.wikisource.org")
            .addPathSegments("w/api.php")
            .addQueryParameter("action", "query")
            .addQueryParameter("list", "search")
            .addQueryParameter("srsearch", effective)
            .addQueryParameter("srnamespace", "0")
            .addQueryParameter("srlimit", "50")
            .addQueryParameter("srprop", "snippet")
            .addQueryParameter("format", "json")
            .build()

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Kompanion-Android/1.4 (https://github.com/vyasvihaanv-cyber/kompanion)")
            .header("Accept", "application/json")
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Wikisource search returned HTTP ${resp.code}")
            }
            parseSearchResponse(resp.body?.string().orEmpty(), lang, json)
        }
    }

    companion object {
        private val LANG_PREFIX = Regex("^([a-z]{2,3}(?:-[a-z]{2,8})?)\\s*:\\s*(.*)$")
        private val VALID_ID = Regex("^[a-z][a-z-]{1,11}:[^\\s#<>\\[\\]{}|]+$")
        private val TAGS = Regex("<[^>]+>")

        fun splitLanguage(query: String): Pair<String, String> {
            val trimmed = query.trim()
            val match = LANG_PREFIX.find(trimmed)
            return if (match != null) {
                match.groupValues[1] to match.groupValues[2].trim()
            } else {
                "en" to trimmed
            }
        }

        fun toBookId(lang: String, title: String): String =
            "$lang:" + title.trim().replace(' ', '_')

        fun parseSearchResponse(
            rawJson: String,
            lang: String = "en",
            json: Json = Json { ignoreUnknownKeys = true },
        ): List<BookSearchResult> {
            val root = json.parseToJsonElement(rawJson).jsonObject
            val hits = root["query"]?.jsonObject?.get("search")?.jsonArray ?: return emptyList()
            val seen = mutableSetOf<String>()
            return hits.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                // Skip chapter/volume subpages; WSExport bundles them into the parent work.
                if (title.isEmpty() || title.contains('/')) return@mapNotNull null
                val bookId = toBookId(lang, title)
                if (!VALID_ID.matches(bookId) || bookId.contains("..") || !seen.add(bookId)) {
                    return@mapNotNull null
                }
                val snippet = obj["snippet"]?.jsonPrimitive?.contentOrNull
                    ?.replace(TAGS, "")
                    ?.replace("&quot;", "\"")
                    ?.replace("&amp;", "&")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                BookSearchResult(
                    source = BookSource.WIKISOURCE,
                    bookId = bookId,
                    title = title,
                    author = "",
                    summary = snippet,
                    availableFormats = listOf("epub"),
                )
            }.take(30)
        }
    }
}
