package com.bookdrop.companion.core.catalog

import com.bookdrop.companion.core.model.BookSearchResult
import com.bookdrop.companion.core.model.BookSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.IOException
import javax.xml.parsers.DocumentBuilderFactory

class StandardEbooksClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
) {
    private val cacheMutex = Mutex()
    private var cachedEntries: List<BookSearchResult>? = null

    suspend fun search(query: String, forceRefresh: Boolean = false): List<BookSearchResult> =
        withContext(Dispatchers.IO) {
            val all = cacheMutex.withLock {
                if (cachedEntries == null || forceRefresh) {
                    val fetched = fetchFeed()
                    cachedEntries = fetched
                    fetched
                } else {
                    cachedEntries!!
                }
            }
            val q = query.trim().lowercase()
            if (q.isEmpty()) {
                all.take(60)
            } else {
                all.filter {
                    it.title.lowercase().contains(q) ||
                        it.author.lowercase().contains(q) ||
                        it.bookId.lowercase().contains(q)
                }.take(60)
            }
        }

    private fun fetchFeed(): List<BookSearchResult> {
        val req = Request.Builder()
            .url("https://standardebooks.org/feeds/opds/all")
            .header("User-Agent", "BookDrop-Android/1.0")
            .header("Accept", "application/atom+xml,application/xml")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Standard Ebooks OPDS feed returned HTTP ${resp.code}")
            }
            val xml = resp.body?.string().orEmpty()
            return parseStandardEbooksOpds(xml)
        }
    }

    companion object {
        private const val BASE_URL = "https://standardebooks.org"
        private val SLUG_RE = Regex("/ebooks/([a-z0-9-]+(?:/[a-z0-9-]+)+)")

        fun extractSlugFromIdOrHref(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val clean = raw.substringBefore('?').substringBefore('#').trimEnd('/')
            val match = SLUG_RE.find(clean) ?: return null
            val slug = match.groupValues[1]
            // Drop trailing /downloads/... if present
            val dlIdx = slug.indexOf("/downloads")
            return if (dlIdx > 0) slug.substring(0, dlIdx) else slug
        }

        fun parseStandardEbooksOpds(xml: String): List<BookSearchResult> {
            val dbf = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }
            val doc = dbf.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
            val entries = doc.getElementsByTagName("entry")
            val results = mutableListOf<BookSearchResult>()

            for (i in 0 until entries.length) {
                val entry = entries.item(i) as? Element ?: continue
                val idText = childText(entry, "id")
                val title = childText(entry, "title")?.trim().orEmpty()
                if (title.isEmpty()) continue

                val authorEls = entry.getElementsByTagName("author")
                val authors = buildList {
                    for (j in 0 until authorEls.length) {
                        val aEl = authorEls.item(j) as? Element ?: continue
                        childText(aEl, "name")?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                    }
                }.joinToString(", ")

                val summary = childText(entry, "summary")?.trim()
                var slug = extractSlugFromIdOrHref(idText)
                var coverUrl: String? = null

                val links = entry.getElementsByTagName("link")
                for (j in 0 until links.length) {
                    val link = links.item(j) as? Element ?: continue
                    val rel = link.getAttribute("rel").orEmpty()
                    val href = link.getAttribute("href").orEmpty()
                    if (href.isBlank()) continue

                    if (slug == null && rel.contains("acquisition")) {
                        slug = extractSlugFromIdOrHref(href)
                    }
                    if (coverUrl == null && (rel.contains("image/thumbnail") || rel.endsWith("/image"))) {
                        coverUrl = if (href.startsWith("http")) href else "$BASE_URL${if (href.startsWith("/")) "" else "/"}$href"
                    }
                }

                if (slug != null) {
                    results.add(
                        BookSearchResult(
                            source = BookSource.STANDARD_EBOOKS,
                            bookId = slug,
                            title = title,
                            author = authors,
                            summary = summary,
                            coverUrl = coverUrl,
                            availableFormats = listOf("epub"),
                        )
                    )
                }
            }
            return results
        }

        private fun childText(parent: Element, tagName: String): String? {
            val list = parent.getElementsByTagName(tagName)
            if (list.length == 0) return null
            return list.item(0)?.textContent
        }
    }
}
