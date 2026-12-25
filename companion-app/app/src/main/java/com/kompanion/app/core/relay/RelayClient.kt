package com.kompanion.app.core.relay

import com.kompanion.app.core.model.BookSearchResult
import com.kompanion.app.core.model.CatalogsResponse
import com.kompanion.app.core.model.DeleteCountResponse
import com.kompanion.app.core.model.EnqueueRequest
import com.kompanion.app.core.model.HealthResponse
import com.kompanion.app.core.model.ItemResponse
import com.kompanion.app.core.model.OpdsCatalogConfig
import com.kompanion.app.core.model.PairClaimRequest
import com.kompanion.app.core.model.PairClaimResponse
import com.kompanion.app.core.model.PairCodeRequest
import com.kompanion.app.core.model.PairCodeResponse
import com.kompanion.app.core.model.QueueItem
import com.kompanion.app.core.model.QueueResponse
import com.kompanion.app.core.model.RelayConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

class RelayClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun baseUrl(config: RelayConfig): String {
        val clean = config.relayUrl.trim().trimEnd('/')
        if (clean.isEmpty()) {
            throw IOException("Relay URL is not configured.")
        }
        return clean
    }

    private fun authBuilder(url: String, config: RelayConfig): Request.Builder {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "Kompanion-Android/1.0")
        if (config.apiToken.isNotBlank()) {
            builder.header("Authorization", "Bearer ${config.apiToken.trim()}")
        }
        return builder
    }

    private fun executeChecked(request: Request): String {
        httpClient.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Relay HTTP ${resp.code}: $body")
            }
            return body
        }
    }

    suspend fun checkHealth(config: RelayConfig): HealthResponse = withContext(Dispatchers.IO) {
        val url = "${baseUrl(config)}/health"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .build()
        val body = executeChecked(req)
        json.decodeFromString<HealthResponse>(body)
    }

    suspend fun listQueue(config: RelayConfig, status: String? = null): List<QueueItem> =
        withContext(Dispatchers.IO) {
            val urlBuilder = "${baseUrl(config)}/api/v1/queue".toHttpUrl().newBuilder()
                .addQueryParameter("device_id", config.deviceId.trim().ifEmpty { "default" })
            if (!status.isNullOrBlank()) {
                urlBuilder.addQueryParameter("status", status)
            }
            val body = executeChecked(authBuilder(urlBuilder.build().toString(), config).get().build())
            json.decodeFromString<QueueResponse>(body).items
        }

    suspend fun enqueueBook(
        config: RelayConfig,
        book: BookSearchResult,
        format: String = "epub",
    ): ItemResponse = withContext(Dispatchers.IO) {
        val payload = EnqueueRequest(
            deviceId = config.deviceId.trim().ifEmpty { "default" },
            source = book.source.wireValue,
            bookId = book.bookId,
            title = book.title,
            author = book.author,
            format = format,
            coverUrl = book.coverUrl,
            catalogId = book.catalogId,
            acquisitionPath = book.acquisitionPath,
        )
        val reqBody = json.encodeToString(payload).toRequestBody(jsonMediaType)
        val req = authBuilder("${baseUrl(config)}/api/v1/queue", config).post(reqBody).build()
        val body = executeChecked(req)
        json.decodeFromString<ItemResponse>(body)
    }

    suspend fun retryItem(config: RelayConfig, queueId: String): QueueItem =
        withContext(Dispatchers.IO) {
            val reqBody = """{"status":"pending"}""".toRequestBody(jsonMediaType)
            val req = authBuilder("${baseUrl(config)}/api/v1/queue/$queueId", config)
                .patch(reqBody)
                .build()
            val body = executeChecked(req)
            json.decodeFromString<ItemResponse>(body).item
        }

    suspend fun deleteItem(config: RelayConfig, queueId: String): Unit =
        withContext(Dispatchers.IO) {
            val req = authBuilder("${baseUrl(config)}/api/v1/queue/$queueId", config)
                .delete()
                .build()
            executeChecked(req)
        }

    suspend fun clearCompleted(config: RelayConfig): Int = withContext(Dispatchers.IO) {
        val url = "${baseUrl(config)}/api/v1/queue".toHttpUrl().newBuilder()
            .addQueryParameter("device_id", config.deviceId.trim().ifEmpty { "default" })
            .addQueryParameter("status", "downloaded")
            .build()
        val body = executeChecked(authBuilder(url.toString(), config).delete().build())
        json.decodeFromString<DeleteCountResponse>(body).deletedCount
    }

    suspend fun listCatalogs(config: RelayConfig): List<OpdsCatalogConfig> =
        withContext(Dispatchers.IO) {
            val url = "${baseUrl(config)}/api/v1/catalogs".toHttpUrl().newBuilder()
                .addQueryParameter("device_id", config.deviceId.trim().ifEmpty { "default" })
                .build()
            val body = executeChecked(authBuilder(url.toString(), config).get().build())
            json.decodeFromString<CatalogsResponse>(body).catalogs
        }

    suspend fun saveCatalogs(
        config: RelayConfig,
        catalogs: List<OpdsCatalogConfig>,
    ): List<OpdsCatalogConfig> = withContext(Dispatchers.IO) {
        val url = "${baseUrl(config)}/api/v1/catalogs".toHttpUrl().newBuilder()
            .addQueryParameter("device_id", config.deviceId.trim().ifEmpty { "default" })
            .build()
        val payload = json.encodeToString(CatalogsResponse(catalogs))
        val req = authBuilder(url.toString(), config)
            .put(payload.toRequestBody(jsonMediaType))
            .build()
        val body = executeChecked(req)
        json.decodeFromString<CatalogsResponse>(body).catalogs
    }

    suspend fun requestPairCode(config: RelayConfig): PairCodeResponse =
        withContext(Dispatchers.IO) {
            val payload = json.encodeToString(
                PairCodeRequest(deviceId = config.deviceId.trim().ifEmpty { "default" }),
            )
            val req = authBuilder("${baseUrl(config)}/api/v1/pair/code", config)
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            val body = executeChecked(req)
            json.decodeFromString<PairCodeResponse>(body)
        }

    suspend fun claimPairCode(
        relayUrl: String,
        code: String,
        deviceLabel: String = "android",
    ): PairClaimResponse = withContext(Dispatchers.IO) {
        val cleanUrl = relayUrl.trim().trimEnd('/')
        if (cleanUrl.isEmpty()) {
            throw IOException("Relay URL is not configured.")
        }
        val cleanCode = code.replace(Regex("[\\s-]+"), "")
        val payload = json.encodeToString(PairClaimRequest(code = cleanCode, deviceLabel = deviceLabel))
        val req = Request.Builder()
            .url("$cleanUrl/api/v1/pair/claim")
            .header("Accept", "application/json")
            .header("User-Agent", "Kompanion-Android/1.2")
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        val body = executeChecked(req)
        json.decodeFromString<PairClaimResponse>(body)
    }
}
