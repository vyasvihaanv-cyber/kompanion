package com.kompanion.app.core.storage

import android.content.Context
import com.kompanion.app.core.model.DEFAULT_RELAY_URL
import com.kompanion.app.core.model.OpdsCatalogConfig
import com.kompanion.app.core.model.RelayConfig
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("kompanion_prefs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun loadRelayConfig(): RelayConfig {
        return RelayConfig(
            relayUrl = prefs.getString("relay_url", null)?.ifBlank { DEFAULT_RELAY_URL } ?: DEFAULT_RELAY_URL,
            apiToken = prefs.getString("api_token", "") ?: "",
            deviceId = prefs.getString("device_id", "default")?.ifBlank { "default" } ?: "default",
        )
    }

    fun saveRelayConfig(config: RelayConfig) {
        prefs.edit()
            .putString("relay_url", config.relayUrl.trim())
            .putString("api_token", config.apiToken.trim())
            .putString("device_id", config.deviceId.trim().ifBlank { "default" })
            .apply()
    }

    fun loadCatalogs(): List<OpdsCatalogConfig> {
        val raw = prefs.getString("opds_catalogs", null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<OpdsCatalogConfig>>(raw) }
            .getOrDefault(emptyList())
    }

    fun saveCatalogs(catalogs: List<OpdsCatalogConfig>) {
        prefs.edit()
            .putString("opds_catalogs", json.encodeToString(catalogs))
            .apply()
    }
}
