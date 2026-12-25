package com.kompanion.app

import com.kompanion.app.core.model.BookSearchResult
import com.kompanion.app.core.model.BookSource
import com.kompanion.app.core.model.OpdsCatalogConfig
import com.kompanion.app.core.model.RelayConfig
import com.kompanion.app.core.relay.RelayClient
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayClientTest {
    private val token = "test-relay-token"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    @Test
    fun healthQueueCatalogLifecycleAndIdOnlyPayload() = runTest {
        val seenRequests = mutableListOf<String>()
        var lastPostBody = ""
        var lastAuthHeader: String? = null

        val fakeInterceptor = Interceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            seenRequests.add("${req.method} $path?${req.url.encodedQuery.orEmpty()}")

            val (code, body) = when {
                path == "/health" -> {
                    200 to """{"ok":true,"service":"kompanion-relay","version":"1.0.0"}"""
                }
                path == "/api/v1/queue" && req.method == "POST" -> {
                    lastAuthHeader = req.header("Authorization")
                    val buf = Buffer()
                    req.body?.writeTo(buf)
                    lastPostBody = buf.readUtf8()
                    201 to """{"deduplicated":false,"item":{"queue_id":"q-1","device_id":"kindle-1","source":"gutenberg","book_id":"1342","title":"Pride and Prejudice","author":"Jane Austen","format":"epub","status":"pending"}}"""
                }
                path == "/api/v1/queue" && req.method == "GET" -> {
                    lastAuthHeader = req.header("Authorization")
                    200 to """{"items":[{"queue_id":"q-1","device_id":"kindle-1","source":"gutenberg","book_id":"1342","title":"Pride and Prejudice","author":"Jane Austen","format":"epub","status":"pending"}]}"""
                }
                path == "/api/v1/queue/q-1" && req.method == "PATCH" -> {
                    lastAuthHeader = req.header("Authorization")
                    200 to """{"item":{"queue_id":"q-1","device_id":"kindle-1","source":"gutenberg","book_id":"1342","title":"Pride and Prejudice","author":"Jane Austen","format":"epub","status":"pending"}}"""
                }
                path == "/api/v1/queue" && req.method == "DELETE" -> {
                    lastAuthHeader = req.header("Authorization")
                    200 to """{"deleted_count":1}"""
                }
                path == "/api/v1/queue/q-1" && req.method == "DELETE" -> {
                    lastAuthHeader = req.header("Authorization")
                    200 to """{"deleted":true,"queue_id":"q-1"}"""
                }
                path == "/api/v1/pair/code" && req.method == "POST" -> {
                    lastAuthHeader = req.header("Authorization")
                    201 to """{"code":"482917","device_id":"kindle-1","created_at":"2026-12-25T00:00:00Z","expires_at":"2026-12-25T00:10:00Z","ttl_seconds":600}"""
                }
                path == "/api/v1/pair/claim" && req.method == "POST" -> {
                    val buf = Buffer()
                    req.body?.writeTo(buf)
                    val claimBody = buf.readUtf8()
                    assertTrue(claimBody.contains("\"code\":\"482917\""))
                    200 to """{"sync_key":"kmp_newdevice1234","device_id":"kindle-1","created_at":"2026-12-25T00:00:00Z"}"""
                }
                path == "/api/v1/catalogs" && (req.method == "PUT" || req.method == "GET") -> {
                    lastAuthHeader = req.header("Authorization")
                    200 to """{"catalogs":[{"id":"calibre","name":"Calibre","base_url":"http://192.168.1.5:8080/opds"}]}"""
                }
                else -> 404 to """{"error":"unexpected ${req.method} $path"}"""
            }

            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code in 200..299) "OK" else "Error")
                .body(body.toResponseBody(jsonMedia))
                .build()
        }

        val client = RelayClient(OkHttpClient.Builder().addInterceptor(fakeInterceptor).build())
        val config = RelayConfig(
            relayUrl = "http://relay.local:8787",
            apiToken = token,
            deviceId = "kindle-1",
        )

        val health = client.checkHealth(config)
        assertTrue(health.ok)
        assertEquals("kompanion-relay", health.service)

        val enqueued = client.enqueueBook(
            config,
            BookSearchResult(
                source = BookSource.GUTENBERG,
                bookId = "1342",
                title = "Pride and Prejudice",
                author = "Jane Austen",
            ),
            format = "epub",
        )
        assertFalse(enqueued.deduplicated)
        assertEquals("Bearer $token", lastAuthHeader)
        assertTrue(lastPostBody.contains("\"book_id\":\"1342\""))
        assertTrue(lastPostBody.contains("\"source\":\"gutenberg\""))
        assertFalse(lastPostBody.contains("base64"))
        assertFalse(lastPostBody.contains("\"file\""))

        val items = client.listQueue(config)
        assertEquals(1, items.size)
        assertEquals("q-1", items[0].queueId)

        val retried = client.retryItem(config, "q-1")
        assertEquals("pending", retried.status)

        val deletedCount = client.clearCompleted(config)
        assertEquals(1, deletedCount)

        client.deleteItem(config, "q-1")

        val savedCats = client.saveCatalogs(
            config,
            listOf(OpdsCatalogConfig(id = "calibre", name = "Calibre", baseUrl = "http://192.168.1.5:8080/opds")),
        )
        assertEquals(1, savedCats.size)

        val loadedCats = client.listCatalogs(config)
        assertEquals("calibre", loadedCats[0].id)

        val pairCode = client.requestPairCode(config)
        assertEquals("482917", pairCode.code)

        val claimed = client.claimPairCode(config.relayUrl, "482 917", "android")
        assertEquals("kmp_newdevice1234", claimed.syncKey)
        assertEquals(10, seenRequests.size)
    }
}
