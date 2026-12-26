package com.kompanion.app

import com.kompanion.app.core.catalog.LinkInfo
import com.kompanion.app.core.catalog.LinkInspector
import com.kompanion.app.core.model.BookSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class LinkInspectorTest {
    @Test
    fun normalizeUrlExtractsAndValidatesLinks() {
        assertEquals("https://x.org/a.epub", LinkInspector.normalizeUrl("Check this https://x.org/a.epub!"))
        assertEquals("https://Example.org/Book.PDF?sig=AbC", LinkInspector.normalizeUrl("HTTPS://Example.org/Book.PDF?sig=AbC"))
        assertEquals("http://10.0.0.5:8080/b.pdf", LinkInspector.normalizeUrl("  http://10.0.0.5:8080/b.pdf  "))
        assertEquals("https://x.org/a.epub", LinkInspector.normalizeUrl("(see https://x.org/a.epub)"))
        assertNull(LinkInspector.normalizeUrl("ftp://x.org/a.epub"))
        assertNull(LinkInspector.normalizeUrl("https://user:pw@x.org/a.epub"))
        assertNull(LinkInspector.normalizeUrl("https://user@x.org/a.epub"))
        assertNull(LinkInspector.normalizeUrl("no link here"))
        assertNull(LinkInspector.normalizeUrl(""))
        assertNull(LinkInspector.normalizeUrl(null))
        assertNull(LinkInspector.normalizeUrl("https://x.org/" + "a".repeat(2100)))
    }

    @Test
    fun parsesContentDispositionVariants() {
        assertEquals("My Book.epub", LinkInspector.parseContentDisposition("attachment; filename*=UTF-8''My%20Book.epub"))
        assertEquals("a.pdf", LinkInspector.parseContentDisposition("attachment; filename=\"a.pdf\""))
        assertEquals("b.mobi", LinkInspector.parseContentDisposition("attachment; filename=b.mobi; size=3"))
        assertEquals("c.epub", LinkInspector.parseContentDisposition("attachment; filename=\"../../c.epub\""))
        assertNull(LinkInspector.parseContentDisposition("inline"))
        assertNull(LinkInspector.parseContentDisposition(null))
    }

    @Test
    fun guessesFormatAndTitle() {
        assertEquals("pdf", LinkInspector.guessFormat("x.PDF", null, null))
        assertEquals("epub", LinkInspector.guessFormat(null, "application/epub+zip; charset=binary", null))
        assertEquals("pdf", LinkInspector.guessFormat("download", "application/octet-stream", "https://x.org/files/y.pdf?t=1"))
        assertNull(LinkInspector.guessFormat("index.html", "text/html", "https://x.org/"))
        assertEquals("Moby Dick-or the Whale", LinkInspector.titleFromFileName("Moby_Dick-or the Whale.epub"))
        assertEquals("Book One", LinkInspector.fileNameFromUrl("https://x.org/dl/Book%20One.pdf?sig=1")?.let(LinkInspector::titleFromFileName))
        assertNull(LinkInspector.fileNameFromUrl("https://x.org"))
        assertNull(LinkInspector.titleFromFileName(""))
    }

    @Test
    fun relayHintIsPdfOnlyForPdfLinks() {
        assertEquals("pdf", LinkInspector.relayFormatHint("https://x.org/a.pdf", null))
        assertEquals("epub", LinkInspector.relayFormatHint("https://x.org/get?id=1", null))
        val mobi = LinkInfo("a.mobi", "application/x-mobipocket-ebook", 10, "mobi", false)
        assertEquals("epub", LinkInspector.relayFormatHint("https://x.org/get?id=1", mobi))
        val pdf = LinkInfo("a.pdf", "application/pdf", 10, "pdf", false)
        assertEquals("pdf", LinkInspector.relayFormatHint("https://x.org/get?id=1", pdf))
    }

    @Test
    fun directLinkSourceIsNotSearchable() {
        assertEquals(BookSource.URL, BookSource.fromWire("url"))
        assertFalse(BookSource.URL.searchable)
    }
}
