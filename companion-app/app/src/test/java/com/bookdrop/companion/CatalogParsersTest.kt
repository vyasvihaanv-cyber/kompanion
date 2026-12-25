package com.bookdrop.companion

import com.bookdrop.companion.core.catalog.GutenbergClient
import com.bookdrop.companion.core.catalog.InternetArchiveClient
import com.bookdrop.companion.core.catalog.OpdsClient
import com.bookdrop.companion.core.catalog.StandardEbooksClient
import com.bookdrop.companion.core.model.BookSource
import com.bookdrop.companion.core.model.OpdsCatalogConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogParsersTest {
    @Test
    fun parsesGutendexJsonAndFormatsAuthors() {
        val sample = """
            {
              "results": [
                {
                  "id": 1342,
                  "title": "Pride and Prejudice",
                  "authors": [{ "name": "Austen, Jane" }],
                  "formats": {
                    "application/epub+zip": "https://www.gutenberg.org/ebooks/1342.epub3.images",
                    "image/jpeg": "https://www.gutenberg.org/cache/epub/1342/pg1342.cover.medium.jpg"
                  }
                }
              ]
            }
        """.trimIndent()

        val items = GutenbergClient.parseGutendexResponse(sample)
        assertEquals(1, items.size)
        assertEquals(BookSource.GUTENBERG, items[0].source)
        assertEquals("1342", items[0].bookId)
        assertEquals("Pride and Prejudice", items[0].title)
        assertEquals("Jane Austen", items[0].author)
        assertTrue(items[0].availableFormats.contains("epub"))
    }

    @Test
    fun parsesStandardEbooksOpdsAndExtractsCanonicalSlug() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <id>https://standardebooks.org/ebooks/jane-austen/pride-and-prejudice</id>
                <title>Pride and Prejudice</title>
                <author><name>Jane Austen</name></author>
                <summary>A classic novel.</summary>
                <link rel="http://opds-spec.org/image/thumbnail" href="/ebooks/jane-austen/pride-and-prejudice/downloads/cover-thumbnail.jpg" />
                <link rel="http://opds-spec.org/acquisition/open-access" type="application/epub+zip" href="/ebooks/jane-austen/pride-and-prejudice/downloads/jane-austen_pride-and-prejudice.epub" />
              </entry>
            </feed>
        """.trimIndent()

        val items = StandardEbooksClient.parseStandardEbooksOpds(xml)
        assertEquals(1, items.size)
        assertEquals(BookSource.STANDARD_EBOOKS, items[0].source)
        assertEquals("jane-austen/pride-and-prejudice", items[0].bookId)
        assertEquals("Jane Austen", items[0].author)
        assertEquals(
            "https://standardebooks.org/ebooks/jane-austen/pride-and-prejudice/downloads/cover-thumbnail.jpg",
            items[0].coverUrl,
        )
    }

    @Test
    fun filtersOpenLibraryStrictlyToPublicEbookAccess() {
        val sample = """
            {
              "docs": [
                {
                  "title": "Public Moby-Dick",
                  "author_name": ["Herman Melville"],
                  "ebook_access": "public",
                  "ia": ["mobydickorwhale01melv"],
                  "cover_i": 12345
                },
                {
                  "title": "Borrowable Only Book",
                  "author_name": ["Some Author"],
                  "ebook_access": "borrowable",
                  "ia": ["borrowable_book_1"]
                },
                {
                  "title": "Print Disabled Book",
                  "author_name": ["Other Author"],
                  "ebook_access": "printdisabled",
                  "ia": ["disabled_book_1"]
                }
              ]
            }
        """.trimIndent()

        val items = InternetArchiveClient.parseOpenLibraryResponse(sample)
        assertEquals(1, items.size)
        assertEquals("mobydickorwhale01melv", items[0].bookId)
        assertEquals("https://covers.openlibrary.org/b/id/12345-M.jpg", items[0].coverUrl)
    }

    @Test
    fun parsesGenericOpdsAndNormalizesSameOriginPaths() {
        val catalog = OpdsCatalogConfig(
            id = "home-calibre",
            name = "Home Calibre",
            baseUrl = "http://192.168.1.50:8080/opds",
        )
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <id>urn:uuid:book-42</id>
                <title>Self-Hosted Notes</title>
                <author><name>Owner</name></author>
                <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="http://192.168.1.50:8080/get/epub/42/Calibre" />
                <link rel="http://opds-spec.org/acquisition" type="application/pdf" href="/get/pdf/42/Calibre" />
              </entry>
              <entry>
                <id>urn:uuid:nav-only</id>
                <title>All Authors</title>
                <link rel="subsection" type="application/atom+xml" href="/opds/authors" />
              </entry>
            </feed>
        """.trimIndent()

        val items = OpdsClient.parseOpdsFeed(xml, catalog)
        assertEquals(1, items.size)
        assertEquals("urn:uuid:book-42", items[0].bookId)
        assertEquals("home-calibre", items[0].catalogId)
        assertEquals("/get/epub/42/Calibre", items[0].acquisitionPath)
        assertEquals(listOf("epub", "pdf"), items[0].availableFormats)

        assertNull(OpdsClient.normalizeRelativePath(catalog.baseUrl, "https://evil.example.org/steal.epub"))
        assertNull(OpdsClient.normalizeRelativePath(catalog.baseUrl, "/get/../../etc/passwd"))
    }
}
