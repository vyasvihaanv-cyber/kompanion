package com.kompanion.app

import com.kompanion.app.core.catalog.OapenClient
import com.kompanion.app.core.catalog.WikisourceClient
import com.kompanion.app.core.model.BookSource
import com.kompanion.app.core.update.UpdateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NewSourcesAndUpdaterTest {
    @Test
    fun parsesWikisourceSearchAndSkipsSubpages() {
        val sample = """
            {"batchcomplete":"","query":{"search":[
              {"ns":0,"title":"Pride and Prejudice (1817)","snippet":"<span class=\"searchmatch\">Pride</span> and &quot;Prejudice&quot;"},
              {"ns":0,"title":"Pride and Prejudice (1817)/Chapter 5","snippet":"x"},
              {"ns":0,"title":"Bad|Title","snippet":"x"},
              {"ns":0,"title":"Pride and Prejudice (1817)","snippet":"dup"}
            ]}}
        """.trimIndent()
        val results = WikisourceClient.parseSearchResponse(sample, "en")
        assertEquals(1, results.size)
        val r = results[0]
        assertEquals(BookSource.WIKISOURCE, r.source)
        assertEquals("en:Pride_and_Prejudice_(1817)", r.bookId)
        assertEquals("Pride and Prejudice (1817)", r.title)
        assertEquals("Pride and \"Prejudice\"", r.summary)
        assertEquals(listOf("epub"), r.availableFormats)
    }

    @Test
    fun wikisourceLanguagePrefixIsOptional() {
        assertEquals("en" to "Moby Dick", WikisourceClient.splitLanguage("Moby Dick"))
        assertEquals("fr" to "Les Misérables", WikisourceClient.splitLanguage("fr: Les Misérables"))
        assertEquals("en" to "Dune: Messiah", WikisourceClient.splitLanguage("Dune: Messiah"))
    }

    @Test
    fun parsesOapenItemsPreferringEpubAndUsingBitstreamUuid() {
        val sample = """
            [
              {"uuid":"11111111-1111-1111-1111-111111111111","name":"Fallback Name",
               "metadata":[
                 {"key":"dc.title","value":"Open Science"},
                 {"key":"dc.contributor.author","value":"Doe, Jane"},
                 {"key":"dc.contributor.author","value":"Roe, Rick"},
                 {"key":"dc.description.abstract","value":"About open science."}
               ],
               "bitstreams":[
                 {"uuid":"AAAAAAAA-0000-0000-0000-000000000001","name":"book.pdf","bundleName":"ORIGINAL","mimeType":"application/pdf"},
                 {"uuid":"aaaaaaaa-0000-0000-0000-000000000002","name":"book.epub","bundleName":"ORIGINAL","mimeType":"application/epub+zip"},
                 {"uuid":"aaaaaaaa-0000-0000-0000-000000000003","name":"book.pdf.jpg","bundleName":"THUMBNAIL","mimeType":"image/jpeg"},
                 {"uuid":"aaaaaaaa-0000-0000-0000-000000000004","name":"license.txt","bundleName":"LICENSE","mimeType":"text/plain"}
               ]},
              {"uuid":"22222222-2222-2222-2222-222222222222","name":"PDF Only",
               "metadata":[],
               "bitstreams":[
                 {"uuid":"bbbbbbbb-0000-0000-0000-000000000001","name":"x.pdf","bundleName":"ORIGINAL","mimeType":"application/pdf"}
               ]},
              {"uuid":"33333333-3333-3333-3333-333333333333","name":"No files","metadata":[],"bitstreams":[]}
            ]
        """.trimIndent()
        val results = OapenClient.parseSearchResponse(sample)
        assertEquals(2, results.size)
        val first = results[0]
        assertEquals(BookSource.OAPEN, first.source)
        assertEquals("aaaaaaaa-0000-0000-0000-000000000002", first.bookId)
        assertEquals("Open Science", first.title)
        assertEquals("Doe, Jane, Roe, Rick", first.author)
        assertEquals(listOf("epub"), first.availableFormats)
        assertEquals(
            "https://library.oapen.org/rest/bitstreams/aaaaaaaa-0000-0000-0000-000000000003/retrieve",
            first.coverUrl,
        )
        val second = results[1]
        assertEquals("bbbbbbbb-0000-0000-0000-000000000001", second.bookId)
        assertEquals("PDF Only", second.title)
        assertEquals(listOf("pdf"), second.availableFormats)
    }

    @Test
    fun comparesVersionsSemantically() {
        assertTrue(UpdateManager.isNewer("1.3.0", "1.2.1"))
        assertTrue(UpdateManager.isNewer("v1.10.0", "1.9.9"))
        assertFalse(UpdateManager.isNewer("1.2.1", "1.2.1"))
        assertFalse(UpdateManager.isNewer("1.2.0", "1.2.1"))
        assertFalse(UpdateManager.isNewer("garbage", "1.0.0"))
    }

    @Test
    fun parsesGithubReleaseAndPinsApkToRepoDownloads() {
        val sample = """
            {"tag_name":"v1.3.0","draft":false,"prerelease":false,"body":"Notes here",
             "assets":[
               {"name":"kompanion.koplugin.zip","size":10,"digest":"sha256:00",
                "browser_download_url":"https://github.com/vyasvihaanv-cyber/kompanion/releases/download/v1.3.0/kompanion.koplugin.zip"},
               {"name":"kompanion-v1.3.0.apk","size":1500000,
                "digest":"sha256:ABCDEF0123456789abcdef0123456789abcdef0123456789abcdef0123456789",
                "browser_download_url":"https://github.com/vyasvihaanv-cyber/kompanion/releases/download/v1.3.0/kompanion-v1.3.0.apk"}
             ]}
        """.trimIndent()
        val rel = UpdateManager.parseRelease(sample)!!
        assertEquals("1.3.0", rel.version)
        assertEquals("kompanion-v1.3.0.apk", rel.apkName)
        assertEquals(1500000L, rel.sizeBytes)
        assertEquals("abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789", rel.sha256)
        assertEquals("Notes here", rel.notes)

        val foreign = sample.replace(
            "https://github.com/vyasvihaanv-cyber/kompanion/releases/download/v1.3.0/kompanion-v1.3.0.apk",
            "https://evil.example/kompanion.apk",
        )
        assertNull(UpdateManager.parseRelease(foreign))
        assertNull(UpdateManager.parseRelease(sample.replace("\"prerelease\":false", "\"prerelease\":true")))
    }
}
