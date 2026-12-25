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

class GutenbergClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun search(query: String): List<BookSearchResult> = withContext(Dispatchers.IO) {
        val urlBuilder = "https://gutendex.com/books".toHttpUrl().newBuilder()
        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) {
            urlBuilder.addQueryParameter("search", trimmed)
        }
        val req = Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", "BookDrop-Android/1.0")
            .header("Accept", "application/json")
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Gutendex returned HTTP ${resp.code}")
            }
            val body = resp.body?.string().orEmpty()
            parseGutendexResponse(body, json)
        }
    }

    companion object {
        fun parseGutendexResponse(
            rawJson: String,
            json: Json = Json { ignoreUnknownKeys = true },
        ): List<BookSearchResult> {
            val root = json.parseToJsonElement(rawJson).jsonObject
            val results = root["results"]?.jsonArray ?: JsonArray(emptyList())
            return results.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val id = obj["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (title.isEmpty()) return@mapNotNull null

                val authors = obj["authors"]?.jsonArray
                    ?.mapNotNull { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull }
                    ?.joinToString(", ") { formatAuthorName(it) }
                    .orEmpty()

                val formats = obj["formats"]?.jsonObject
                val coverUrl = formats?.get("image/jpeg")?.jsonPrimitive?.contentOrNull
                val available = buildList {
                    if (formats?.keys?.any { it.contains("epub") } == true || formats == null) {
                        add("epub")
                    }
                    if (formats?.keys?.any { it.contains("pdf") } == true) {
                        add("pdf")
                    }
                }.ifEmpty { listOf("epub") }

                BookSearchResult(
                    source = BookSource.GUTENBERG,
                    bookId = id.toString(),
                    title = title,
                    author = authors,
                    coverUrl = coverUrl,
                    availableFormats = available,
                )
            }
        }

        private fun formatAuthorName(raw: String): String {
            val trimmed = raw.trim()
            val comma = trimmed.indexOf(',')
            return if (comma > 0 && comma < trimmed.length - 1) {
                "${trimmed.substring(comma + 1).trim()} ${trimmed.substring(0, comma).trim()}"
            } else {
                trimmed
            }
        }
    }
}
