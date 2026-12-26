package com.kompanion.app.core.catalog

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

/** What a quick HEAD/range probe learned about a pasted download link. */
data class LinkInfo(
    val fileName: String?,
    val contentType: String?,
    val sizeBytes: Long?,
    /** epub, pdf, mobi, azw3, fb2, djvu, cbz, or null when unknown. */
    val format: String?,
    /** True when the link answers with an HTML page instead of a file. */
    val looksLikeWebPage: Boolean,
)

/**
 * Validates pasted/shared direct download links and peeks at them (headers only,
 * never the file body) so the app can show the file name, type and size.
 *
 * The phone never downloads or forwards the book: only the link is queued, and
 * the Kindle downloads it and detects the real format itself. Works for public
 * direct links only; there is no cookie, login or site-specific handling.
 */
class LinkInspector(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build(),
) {
    suspend fun inspect(url: String): LinkInfo = withContext(Dispatchers.IO) {
        val head = Request.Builder().url(url).head()
            .header("User-Agent", USER_AGENT)
            .build()
        try {
            httpClient.newCall(head).execute().use { resp ->
                toInfo(resp, url)?.let { return@withContext it }
            }
        } catch (_: IOException) {
            // Some servers mishandle HEAD; fall through to a 1-byte GET.
        }

        val ranged = Request.Builder().url(url).get()
            .header("User-Agent", USER_AGENT)
            .header("Range", "bytes=0-0")
            .build()
        try {
            httpClient.newCall(ranged).execute().use { resp ->
                toInfo(resp, url) ?: throw HttpStatusException(resp.code)
            }
        } catch (e: HttpStatusException) {
            throw IOException("Link returned HTTP ${e.code}")
        }
    }

    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    /** Returns null for statuses worth retrying with GET; throws for hard failures. */
    private fun toInfo(resp: Response, originalUrl: String): LinkInfo? {
        if (resp.code == 403 || resp.code == 405 || resp.code == 501) return null
        if (!resp.isSuccessful) throw HttpStatusException(resp.code)
        val contentType = resp.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
        val fileName = parseContentDisposition(resp.header("Content-Disposition"))
            ?: fileNameFromUrl(resp.request.url.toString())
            ?: fileNameFromUrl(originalUrl)
        val size = if (resp.code == 206) {
            resp.header("Content-Range")?.substringAfter('/', "")?.toLongOrNull()
        } else {
            resp.header("Content-Length")?.toLongOrNull()
        }
        val format = guessFormat(fileName, contentType, originalUrl)
        return LinkInfo(
            fileName = fileName,
            contentType = contentType,
            sizeBytes = size?.takeIf { it >= 0 },
            format = format,
            looksLikeWebPage = format == null && (contentType == "text/html" || contentType == "application/xhtml+xml"),
        )
    }

    companion object {
        const val MAX_URL_LENGTH = 2048
        private const val USER_AGENT = "Kompanion-Android/1.4"
        private val BOOK_EXTENSIONS = setOf("epub", "pdf", "mobi", "azw3", "fb2", "djvu", "cbz")
        private val URL_IN_TEXT = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)
        private const val TRAILING_PUNCTUATION = ".,;:!?)]}>'\""

        /** Finds the first http(s) link in [raw] (e.g. shared text) and validates it. */
        fun normalizeUrl(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val match = URL_IN_TEXT.find(raw) ?: return null
            var candidate = match.value.trimEnd { it in TRAILING_PUNCTUATION }
            // Lowercase the scheme only; keep the rest (signed links are case-sensitive).
            val schemeEnd = candidate.indexOf("://")
            candidate = candidate.substring(0, schemeEnd).lowercase() + candidate.substring(schemeEnd)
            if (candidate.length > MAX_URL_LENGTH) return null
            val parsed = candidate.toHttpUrlOrNull() ?: return null
            if (parsed.scheme != "http" && parsed.scheme != "https") return null
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
            if (parsed.host.isBlank()) return null
            val authority = candidate.substring(schemeEnd + 3).substringBefore('/').substringBefore('?').substringBefore('#')
            if ('@' in authority) return null
            return candidate
        }

        /** File name from a Content-Disposition header (RFC 6266 filename* first). */
        fun parseContentDisposition(header: String?): String? {
            if (header.isNullOrBlank()) return null
            Regex("""filename\*\s*=\s*[^']*'[^']*'([^;]+)""", RegexOption.IGNORE_CASE).find(header)?.let { m ->
                return runCatching { URLDecoder.decode(m.groupValues[1].trim().replace("+", "%2B"), "UTF-8") }
                    .getOrNull()?.let(::cleanFileName)
            }
            Regex("""filename\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE).find(header)?.let { m ->
                return cleanFileName(m.groupValues[1])
            }
            Regex("""filename\s*=\s*([^;\s]+)""", RegexOption.IGNORE_CASE).find(header)?.let { m ->
                return cleanFileName(m.groupValues[1])
            }
            return null
        }

        fun fileNameFromUrl(url: String): String? {
            val path = url.substringBefore('#').substringBefore('?')
            val afterScheme = path.substringAfter("://", "")
            if (!afterScheme.contains('/')) return null
            val last = path.substringAfterLast('/')
            if (last.isBlank()) return null
            val decoded = runCatching { URLDecoder.decode(last.replace("+", "%2B"), "UTF-8") }.getOrDefault(last)
            return cleanFileName(decoded)
        }

        private fun cleanFileName(name: String): String? =
            name.substringAfterLast('/').substringAfterLast('\\').trim().takeIf { it.isNotEmpty() }?.take(255)

        /** Best guess of the book format from file name, MIME type, then URL. */
        fun guessFormat(fileName: String?, contentType: String?, url: String?): String? {
            extensionOf(fileName)?.let { if (it in BOOK_EXTENSIONS) return it }
            when (contentType?.substringBefore(';')?.trim()?.lowercase()) {
                "application/pdf" -> return "pdf"
                "application/epub+zip" -> return "epub"
                "application/x-mobipocket-ebook" -> return "mobi"
                "application/vnd.amazon.ebook", "application/x-mobi8-ebook" -> return "azw3"
                "application/x-fictionbook+xml" -> return "fb2"
                "image/vnd.djvu", "image/x-djvu" -> return "djvu"
                "application/vnd.comicbook+zip", "application/x-cbz" -> return "cbz"
            }
            extensionOf(url?.let(::fileNameFromUrl))?.let { if (it in BOOK_EXTENSIONS) return it }
            return null
        }

        private fun extensionOf(name: String?): String? =
            name?.substringAfterLast('.', "")?.lowercase()?.takeIf { it.isNotEmpty() && it.length <= 5 }

        /** "Moby_Dick-or the Whale.epub" -> "Moby Dick-or the Whale". */
        fun titleFromFileName(fileName: String?): String? {
            if (fileName.isNullOrBlank()) return null
            val base = if (extensionOf(fileName) in BOOK_EXTENSIONS) fileName.substringBeforeLast('.') else fileName
            val title = base.replace('_', ' ').replace('+', ' ').replace(Regex("\\s+"), " ").trim()
            return title.takeIf { it.isNotEmpty() }?.take(300)
        }

        /** epub/pdf hint for the relay; the Kindle sniffs the real type anyway. */
        fun relayFormatHint(url: String, info: LinkInfo?): String {
            val f = info?.format ?: guessFormat(null, null, url)
            return if (f == "pdf") "pdf" else "epub"
        }
    }
}
