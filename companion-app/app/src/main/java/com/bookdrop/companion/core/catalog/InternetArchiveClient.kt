package com.bookdrop.companion.core.catalog

import com.bookdrop.companion.core.model.BookSearchResult
import com.bookdrop.companion.core.model.BookSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

class InternetArchiveClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun search(query: String): List<BookSearchResult> = withContext(Dispatchers.IO) {
        val effectiveQuery = query.trim().ifEmpty { "classic literature" }
        val url = "https://openlibrary.org/search.json".toHttpUrl().newBuilder()
            .addQueryParameter("q", effectiveQuery)
            .addQueryParameter("has_fulltext", "true")
            .addQueryParameter("fields", "key,title,author_name,ia,ebook_access,cover_i")
            .addQueryParameter("limit", "30")
            .build()

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "BookDrop-Android/1.0")
            .header("Accept", "application/json")
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Open Library search returned HTTP ${resp.code}")
            }
            val body = resp.body?.string().orEmpty()
            parseOpenLibraryResponse(body, json)
        }
    }

    companion object {
        private val VALID_IA_ID = Regex("^[A-Za-z0-9._-]+$")

        fun parseOpenLibraryResponse(
            rawJson: String,
            json: Json = Json { ignoreUnknownKeys = true },
        ): List<BookSearchResult> {
            val root = json.parseToJsonElement(rawJson).jsonObject
            val docs = root["docs"]?.jsonArray ?: JsonArray(emptyList())
            val seenIds = mutableSetOf<String>()

            return docs.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null

                // Strictly include only publicly readable / public-domain items
                val access = obj["ebook_access"]?.jsonPrimitive?.contentOrNull?.lowercase()
                if (access != "public") return@mapNotNull null

                val iaId = obj["ia"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                    ?.firstOrNull { it.isNotEmpty() && VALID_IA_ID.matches(it) && !it.contains("..") }
                    ?: return@mapNotNull null

                if (!seenIds.add(iaId)) return@mapNotNull null

                val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (title.isEmpty()) return@mapNotNull null

                val author = obj["author_name"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                    ?.take(3)
                    ?.joinToString(", ")
                    .orEmpty()

                val coverId = obj["cover_i"]?.jsonPrimitive?.intOrNull
                val coverUrl = coverId?.let { "https://covers.openlibrary.org/b/id/$it-M.jpg" }

                BookSearchResult(
                    source = BookSource.INTERNET_ARCHIVE,
                    bookId = iaId,
                    title = title,
                    author = author,
                    coverUrl = coverUrl,
                    availableFormats = listOf("epub", "pdf"),
                )
            }
        }
    }
}
