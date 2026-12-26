package com.kompanion.app.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class BookSource(val wireValue: String, val label: String, val searchable: Boolean = true) {
    GUTENBERG("gutenberg", "Gutenberg"),
    STANDARD_EBOOKS("standard_ebooks", "Standard Ebooks"),
    INTERNET_ARCHIVE("internet_archive", "Open Library"),
    WIKISOURCE("wikisource", "Wikisource"),
    OAPEN("oapen", "OAPEN"),
    OPDS("opds", "OPDS"),
    // Pasted/shared direct download link; the Kindle detects the real file type.
    URL("url", "Direct link", searchable = false);

    companion object {
        fun fromWire(value: String): BookSource =
            entries.firstOrNull { it.wireValue == value } ?: GUTENBERG
    }
}

data class BookSearchResult(
    val source: BookSource,
    val bookId: String,
    val title: String,
    val author: String,
    val summary: String? = null,
    val coverUrl: String? = null,
    val availableFormats: List<String> = listOf("epub"),
    val catalogId: String? = null,
    val acquisitionPath: String? = null,
)

@Serializable
data class QueueItem(
    @SerialName("queue_id") val queueId: String,
    @SerialName("device_id") val deviceId: String = "default",
    val source: String,
    @SerialName("book_id") val bookId: String,
    val title: String,
    val author: String = "",
    val format: String = "epub",
    @SerialName("cover_url") val coverUrl: String? = null,
    @SerialName("catalog_id") val catalogId: String? = null,
    @SerialName("acquisition_path") val acquisitionPath: String? = null,
    val status: String = "pending",
    @SerialName("saved_path") val savedPath: String? = null,
    @SerialName("error_message") val errorMessage: String? = null,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
)

@Serializable
data class EnqueueRequest(
    @SerialName("device_id") val deviceId: String,
    val source: String,
    @SerialName("book_id") val bookId: String,
    val title: String,
    val author: String,
    val format: String,
    @SerialName("cover_url") val coverUrl: String? = null,
    @SerialName("catalog_id") val catalogId: String? = null,
    @SerialName("acquisition_path") val acquisitionPath: String? = null,
)

@Serializable
data class QueueResponse(
    val items: List<QueueItem> = emptyList(),
)

@Serializable
data class ItemResponse(
    val item: QueueItem,
    val deduplicated: Boolean = false,
)

@Serializable
data class DeleteCountResponse(
    @SerialName("deleted_count") val deletedCount: Int = 0,
)

@Serializable
data class HealthResponse(
    val ok: Boolean = false,
    val service: String = "",
    val version: String = "",
)

@Serializable
data class OpdsCatalogConfig(
    val id: String,
    val name: String,
    @SerialName("base_url") val baseUrl: String,
    @SerialName("search_url") val searchUrl: String? = null,
    val username: String? = null,
    val password: String? = null,
)

@Serializable
data class CatalogsResponse(
    val catalogs: List<OpdsCatalogConfig> = emptyList(),
)

const val DEFAULT_RELAY_URL = "https://kompanion-relay-aqc3hxahnq-as.a.run.app"

data class RelayConfig(
    val relayUrl: String = DEFAULT_RELAY_URL,
    val apiToken: String = "",
    val deviceId: String = "default",
)

@Serializable
data class PairCodeRequest(
    @SerialName("device_id") val deviceId: String = "default",
)

@Serializable
data class PairCodeResponse(
    val code: String,
    @SerialName("device_id") val deviceId: String = "default",
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("expires_at") val expiresAt: String = "",
    @SerialName("ttl_seconds") val ttlSeconds: Int = 600,
)

@Serializable
data class PairClaimRequest(
    val code: String,
    @SerialName("device_label") val deviceLabel: String = "android",
)

@Serializable
data class PairClaimResponse(
    @SerialName("sync_key") val syncKey: String,
    @SerialName("device_id") val deviceId: String = "default",
    @SerialName("created_at") val createdAt: String = "",
)
