package com.bookdrop.companion.core.catalog

import com.bookdrop.companion.core.model.BookSearchResult
import com.bookdrop.companion.core.model.BookSource
import com.bookdrop.companion.core.model.OpdsCatalogConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import javax.xml.parsers.DocumentBuilderFactory

class OpdsClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
) {
    suspend fun browseOrSearch(
        catalog: OpdsCatalogConfig,
        query: String,
    ): List<BookSearchResult> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        val targetUrl = if (trimmed.isNotEmpty() && !catalog.searchUrl.isNullOrBlank()) {
            val encoded = URLEncoder.encode(trimmed, Charsets.UTF_8.name())
            catalog.searchUrl.replace("{searchTerms}", encoded)
        } else {
            catalog.baseUrl
        }

        val reqBuilder = Request.Builder()
            .url(targetUrl)
            .header("User-Agent", "BookDrop-Android/1.0")
            .header("Accept", "application/atom+xml,application/xml;q=0.9,*/*;q=0.8")

        if (!catalog.username.isNullOrBlank()) {
            reqBuilder.header("Authorization", Credentials.basic(catalog.username, catalog.password.orEmpty()))
        }

        val items = httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("OPDS catalog \"${catalog.name}\" returned HTTP ${resp.code}")
            }
            val xml = resp.body?.string().orEmpty()
            parseOpdsFeed(xml, catalog)
        }

        if (trimmed.isNotEmpty() && catalog.searchUrl.isNullOrBlank()) {
            val q = trimmed.lowercase()
            items.filter {
                it.title.lowercase().contains(q) || it.author.lowercase().contains(q)
            }
        } else {
            items
        }
    }

    companion object {
        fun normalizeRelativePath(baseUrl: String, href: String): String? {
            return try {
                val trimmed = href.trim()
                val decoded = java.net.URLDecoder.decode(trimmed, Charsets.UTF_8.name())
                if (decoded.split('/', '\\').any { it == ".." }) {
                    return null
                }
                val baseUri = URI(baseUrl)
                val resolved = baseUri.resolve(trimmed)
                if (!resolved.scheme.equals(baseUri.scheme, ignoreCase = true) ||
                    !resolved.host.equals(baseUri.host, ignoreCase = true) ||
                    effectivePort(resolved) != effectivePort(baseUri)
                ) {
                    return null
                }
                val path = resolved.rawPath.orEmpty().ifEmpty { "/" }
                val query = resolved.rawQuery?.let { "?$it" }.orEmpty()
                "$path$query"
            } catch (_: Exception) {
                null
            }
        }

        private fun effectivePort(uri: URI): Int {
            if (uri.port != -1) return uri.port
            return when (uri.scheme?.lowercase()) {
                "https" -> 443
                "http" -> 80
                else -> -1
            }
        }

        fun parseOpdsFeed(xml: String, catalog: OpdsCatalogConfig): List<BookSearchResult> {
            val dbf = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }
            val doc = dbf.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
            val entries = doc.getElementsByTagName("entry")
            val results = mutableListOf<BookSearchResult>()
            val baseUri = runCatching { URI(catalog.baseUrl) }.getOrNull()

            for (i in 0 until entries.length) {
                val entry = entries.item(i) as? Element ?: continue
                val id = childText(entry, "id")?.trim().orEmpty()
                val title = childText(entry, "title")?.trim().orEmpty()
                if (id.isEmpty() || title.isEmpty()) continue

                val authorEls = entry.getElementsByTagName("author")
                val authors = buildList {
                    for (j in 0 until authorEls.length) {
                        val aEl = authorEls.item(j) as? Element ?: continue
                        childText(aEl, "name")?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                    }
                }.joinToString(", ")

                val summary = childText(entry, "summary")?.trim()
                    ?: childText(entry, "content")?.trim()

                var epubPath: String? = null
                var pdfPath: String? = null
                var coverUrl: String? = null

                val links = entry.getElementsByTagName("link")
                for (j in 0 until links.length) {
                    val link = links.item(j) as? Element ?: continue
                    val rel = link.getAttribute("rel").orEmpty().lowercase()
                    val mime = link.getAttribute("type").orEmpty().lowercase()
                    val href = link.getAttribute("href").orEmpty().trim()
                    if (href.isEmpty()) continue

                    if (rel.contains("http://opds-spec.org/acquisition")) {
                        val relPath = normalizeRelativePath(catalog.baseUrl, href) ?: continue
                        if (mime.contains("application/epub+zip") && epubPath == null) {
                            epubPath = relPath
                        } else if (mime.contains("application/pdf") && pdfPath == null) {
                            pdfPath = relPath
                        }
                    } else if (coverUrl == null && (rel.contains("image/thumbnail") || rel.endsWith("/image"))) {
                        coverUrl = runCatching { baseUri?.resolve(href)?.toString() }.getOrNull()
                    }
                }

                // Skip pure navigation entries with no acquisition links
                if (epubPath == null && pdfPath == null) continue

                val formats = buildList {
                    if (epubPath != null) add("epub")
                    if (pdfPath != null) add("pdf")
                }

                results.add(
                    BookSearchResult(
                        source = BookSource.OPDS,
                        bookId = id,
                        title = title,
                        author = authors,
                        summary = summary,
                        coverUrl = coverUrl,
                        availableFormats = formats,
                        catalogId = catalog.id,
                        acquisitionPath = epubPath ?: pdfPath,
                    )
                )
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
