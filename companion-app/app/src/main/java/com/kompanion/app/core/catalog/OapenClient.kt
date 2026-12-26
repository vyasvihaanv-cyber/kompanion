package com.kompanion.app.core.catalog

import com.kompanion.app.core.model.BookSearchResult
import com.kompanion.app.core.model.BookSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Searches the OAPEN Library (peer-reviewed open-access academic books).
 *
 * The queued book ID is the lowercase UUID of the book's ORIGINAL file
 * (bitstream), so the Kindle can download it directly from
 * https://library.oapen.org/rest/bitstreams/<uuid>/retrieve without any
 * extra metadata lookups. EPUB is preferred over PDF when both exist.
 */
class OapenClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun search(query: String): List<BookSearchResult> = withContext(Dispatchers.IO) {
        val effective = query.trim().ifEmpty { "open access" }
        val url = "https://library.oapen.org/rest/search".toHttpUrl().newBuilder()
            .addQueryParameter("query", effective)
            .addQueryParameter("expand", "metadata,bitstreams")
            .addQueryParameter("limit", "30")
            .build()

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Kompanion-Android/1.3")
            .header("Accept", "application/json")
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (resp.code == 403) {
                throw IOException("OAPEN refused access from this network (HTTP 403)")
            }
            if (!resp.isSuccessful) {
                throw IOException("OAPEN search returned HTTP ${resp.code}")
            }
            parseSearchResponse(resp.body?.string().orEmpty(), json)
        }
    }

    companion object {
        private val UUID_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        private const val BASE = "https://library.oapen.org/rest/bitstreams/"

        private fun JsonElement?.str(key: String): String? =
            (this as? JsonObject)?.get(key)?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }

        private fun metadataValues(item: JsonObject, key: String): List<String> =
            (item["metadata"] as? JsonArray).orEmpty().mapNotNull { m ->
                if (m.str("key") == key) m.str("value")?.trim()?.takeIf { it.isNotEmpty() } else null
            }

        fun parseSearchResponse(
            rawJson: String,
            json: Json = Json { ignoreUnknownKeys = true },
        ): List<BookSearchResult> {
            val root = json.parseToJsonElement(rawJson)
            val items: List<JsonElement> = when (root) {
                is JsonArray -> root
                is JsonObject -> (root["items"] as? JsonArray) ?: (root["results"] as? JsonArray) ?: emptyList()
                else -> emptyList()
            }
            val seen = mutableSetOf<String>()

            return items.mapNotNull { elem ->
                val item = elem as? JsonObject ?: return@mapNotNull null
                val bitstreams = (item["bitstreams"] as? JsonArray).orEmpty()

                var epubId: String? = null
                var pdfId: String? = null
                var thumbId: String? = null
                for (bs in bitstreams) {
                    val uuid = bs.str("uuid")?.lowercase() ?: continue
                    if (!UUID_RE.matches(uuid)) continue
                    val bundle = bs.str("bundleName")?.uppercase()
                    val mime = bs.str("mimeType")?.lowercase().orEmpty()
                    val name = bs.str("name")?.lowercase().orEmpty()
                    when {
                        bundle == "THUMBNAIL" && thumbId == null -> thumbId = uuid
                        bundle != null && bundle != "ORIGINAL" -> Unit
                        epubId == null && (mime == "application/epub+zip" || name.endsWith(".epub")) -> epubId = uuid
                        pdfId == null && (mime == "application/pdf" || name.endsWith(".pdf")) -> pdfId = uuid
                    }
                }

                val (bookId, format) = when {
                    epubId != null -> epubId to "epub"
                    pdfId != null -> pdfId to "pdf"
                    else -> return@mapNotNull null
                }
                if (!seen.add(bookId)) return@mapNotNull null

                val title = metadataValues(item, "dc.title").firstOrNull()
                    ?: item.str("name")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                val authors = metadataValues(item, "dc.contributor.author").ifEmpty {
                    metadataValues(item, "dc.contributor.editor")
                }
                val summary = metadataValues(item, "dc.description.abstract").firstOrNull()?.take(400)

                BookSearchResult(
                    source = BookSource.OAPEN,
                    bookId = bookId,
                    title = title,
                    author = authors.take(3).joinToString(", "),
                    summary = summary,
                    coverUrl = thumbId?.let { "$BASE$it/retrieve" },
                    availableFormats = listOf(format),
                )
            }
        }
    }
}
