package com.kompanion.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kompanion.app.core.catalog.GutenbergClient
import com.kompanion.app.BuildConfig
import com.kompanion.app.core.catalog.InternetArchiveClient
import com.kompanion.app.core.catalog.OapenClient
import com.kompanion.app.core.catalog.OpdsClient
import com.kompanion.app.core.catalog.StandardEbooksClient
import com.kompanion.app.core.catalog.WikisourceClient
import com.kompanion.app.core.model.BookSearchResult
import com.kompanion.app.core.model.BookSource
import com.kompanion.app.core.model.OpdsCatalogConfig
import com.kompanion.app.core.model.QueueItem
import com.kompanion.app.core.model.RelayConfig
import com.kompanion.app.core.relay.RelayClient
import com.kompanion.app.core.storage.SettingsStore
import com.kompanion.app.core.update.AppRelease
import com.kompanion.app.core.update.UpdateManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

data class KompanionUiState(
    val selectedSource: BookSource = BookSource.GUTENBERG,
    val searchQuery: String = "",
    val searchResults: List<BookSearchResult> = emptyList(),
    val isSearching: Boolean = false,
    val searchError: String? = null,
    val selectedCatalogId: String? = null,
    val queueItems: List<QueueItem> = emptyList(),
    val isLoadingQueue: Boolean = false,
    val queueFilter: String = "all",
    val queueError: String? = null,
    val catalogs: List<OpdsCatalogConfig> = emptyList(),
    val isSyncingCatalogs: Boolean = false,
    val relayConfig: RelayConfig = RelayConfig(),
    val healthStatus: String? = null,
    val isTestingHealth: Boolean = false,
    val activePairCode: String? = null,
    val isPairing: Boolean = false,
    val snackbarMessage: String? = null,
    val appVersion: String = BuildConfig.VERSION_NAME,
    val availableUpdate: AppRelease? = null,
    val showUpdateDialog: Boolean = false,
    val isCheckingUpdate: Boolean = false,
    val updateProgress: Float? = null,
    val updateStatus: String? = null,
)

class KompanionViewModel(application: Application) : AndroidViewModel(application) {
    private val settingsStore = SettingsStore(application)
    private val gutenbergClient = GutenbergClient()
    private val standardEbooksClient = StandardEbooksClient()
    private val internetArchiveClient = InternetArchiveClient()
    private val wikisourceClient = WikisourceClient()
    private val oapenClient = OapenClient()
    private val updateManager = UpdateManager(application)
    private val opdsClient = OpdsClient()
    private val relayClient = RelayClient()

    private val _state = MutableStateFlow(KompanionUiState())
    val state: StateFlow<KompanionUiState> = _state.asStateFlow()

    init {
        val cfg = settingsStore.loadRelayConfig()
        val cats = settingsStore.loadCatalogs()
        _state.update {
            it.copy(
                relayConfig = cfg,
                catalogs = cats,
                selectedCatalogId = cats.firstOrNull()?.id,
            )
        }
        if (cfg.relayUrl.isNotBlank()) {
            refreshQueue()
        }
        runSearch("")
        updateManager.cleanupDownloads()
        checkForUpdates(manual = false)
    }

    fun clearSnackbar() {
        _state.update { it.copy(snackbarMessage = null) }
    }

    fun selectSource(source: BookSource) {
        _state.update { it.copy(selectedSource = source, searchError = null) }
        runSearch(_state.value.searchQuery)
    }

    fun selectOpdsCatalog(catalogId: String) {
        _state.update { it.copy(selectedCatalogId = catalogId, searchError = null) }
        if (_state.value.selectedSource == BookSource.OPDS) {
            runSearch(_state.value.searchQuery)
        }
    }

    fun updateSearchQuery(query: String) {
        _state.update { it.copy(searchQuery = query) }
    }

    fun runSearch(query: String = _state.value.searchQuery) {
        val current = _state.value
        viewModelScope.launch {
            _state.update { it.copy(isSearching = true, searchError = null) }
            try {
                val results = when (current.selectedSource) {
                    BookSource.GUTENBERG -> gutenbergClient.search(query)
                    BookSource.STANDARD_EBOOKS -> standardEbooksClient.search(query)
                    BookSource.INTERNET_ARCHIVE -> internetArchiveClient.search(query)
                    BookSource.WIKISOURCE -> wikisourceClient.search(query)
                    BookSource.OAPEN -> oapenClient.search(query)
                    BookSource.OPDS -> {
                        val cat = current.catalogs.firstOrNull { it.id == current.selectedCatalogId }
                            ?: current.catalogs.firstOrNull()
                            ?: throw IllegalStateException("Add an OPDS catalog in the Catalogs tab first.")
                        opdsClient.browseOrSearch(cat, query)
                    }
                }
                _state.update { it.copy(searchResults = results, isSearching = false) }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        isSearching = false,
                        searchResults = emptyList(),
                        searchError = e.message ?: "Search failed.",
                    )
                }
            }
        }
    }

    fun queueBook(book: BookSearchResult, format: String = "epub") {
        val cfg = _state.value.relayConfig
        if (cfg.relayUrl.isBlank()) {
            _state.update { it.copy(snackbarMessage = "Set your Relay URL in Settings first.") }
            return
        }
        viewModelScope.launch {
            try {
                val resp = relayClient.enqueueBook(cfg, book, format)
                val msg = if (resp.deduplicated) {
                    "Already queued: ${book.title}"
                } else {
                    "Queued ID (${book.bookId}) for Kindle: ${book.title}"
                }
                _state.update { it.copy(snackbarMessage = msg) }
                refreshQueue()
            } catch (e: Exception) {
                _state.update {
                    it.copy(snackbarMessage = "Failed to queue book ID: ${e.message}")
                }
            }
        }
    }

    fun queueManualId(
        source: BookSource,
        bookId: String,
        title: String,
        author: String,
        format: String,
        catalogId: String?,
        acquisitionPath: String?,
    ) {
        val book = BookSearchResult(
            source = source,
            bookId = bookId.trim(),
            title = title.trim().ifEmpty { "Book ${bookId.trim()}" },
            author = author.trim(),
            availableFormats = listOf(format),
            catalogId = catalogId?.trim()?.ifEmpty { null },
            acquisitionPath = acquisitionPath?.trim()?.ifEmpty { null },
        )
        queueBook(book, format)
    }

    fun setQueueFilter(filter: String) {
        _state.update { it.copy(queueFilter = filter) }
    }

    fun refreshQueue() {
        val cfg = _state.value.relayConfig
        if (cfg.relayUrl.isBlank()) {
            _state.update { it.copy(queueError = "Configure your Relay URL in Settings.") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(isLoadingQueue = true, queueError = null) }
            try {
                val items = relayClient.listQueue(cfg)
                _state.update { it.copy(queueItems = items, isLoadingQueue = false) }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        isLoadingQueue = false,
                        queueError = e.message ?: "Failed to load queue.",
                    )
                }
            }
        }
    }

    fun retryQueueItem(queueId: String) {
        val cfg = _state.value.relayConfig
        viewModelScope.launch {
            try {
                relayClient.retryItem(cfg, queueId)
                _state.update { it.copy(snackbarMessage = "Re-queued for Kindle download.") }
                refreshQueue()
            } catch (e: Exception) {
                _state.update { it.copy(snackbarMessage = "Retry failed: ${e.message}") }
            }
        }
    }

    fun deleteQueueItem(queueId: String) {
        val cfg = _state.value.relayConfig
        viewModelScope.launch {
            try {
                relayClient.deleteItem(cfg, queueId)
                refreshQueue()
            } catch (e: Exception) {
                _state.update { it.copy(snackbarMessage = "Delete failed: ${e.message}") }
            }
        }
    }

    fun clearDownloadedItems() {
        val cfg = _state.value.relayConfig
        viewModelScope.launch {
            try {
                val count = relayClient.clearCompleted(cfg)
                _state.update { it.copy(snackbarMessage = "Cleared $count downloaded item(s).") }
                refreshQueue()
            } catch (e: Exception) {
                _state.update { it.copy(snackbarMessage = "Clear failed: ${e.message}") }
            }
        }
    }

    fun saveCatalog(existingId: String?, name: String, baseUrl: String, searchUrl: String, username: String, password: String) {
        val id = existingId ?: name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty {
            "opds-${UUID.randomUUID().toString().take(8)}"
        }
        val entry = OpdsCatalogConfig(
            id = id,
            name = name.trim(),
            baseUrl = baseUrl.trim(),
            searchUrl = searchUrl.trim().ifEmpty { null },
            username = username.trim().ifEmpty { null },
            password = password.ifEmpty { null },
        )
        val updated = _state.value.catalogs.filterNot { it.id == id } + entry
        settingsStore.saveCatalogs(updated)
        _state.update {
            it.copy(
                catalogs = updated,
                selectedCatalogId = it.selectedCatalogId ?: entry.id,
                snackbarMessage = "Saved catalog \"${entry.name}\". Sync to Relay so KOReader can use it.",
            )
        }
    }

    fun deleteCatalog(id: String) {
        val updated = _state.value.catalogs.filterNot { it.id == id }
        settingsStore.saveCatalogs(updated)
        _state.update {
            it.copy(
                catalogs = updated,
                selectedCatalogId = if (it.selectedCatalogId == id) updated.firstOrNull()?.id else it.selectedCatalogId,
                snackbarMessage = "Catalog removed.",
            )
        }
    }

    fun syncCatalogsToRelay() {
        val cfg = _state.value.relayConfig
        if (cfg.relayUrl.isBlank()) {
            _state.update { it.copy(snackbarMessage = "Configure your Relay URL in Settings first.") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(isSyncingCatalogs = true) }
            try {
                val saved = relayClient.saveCatalogs(cfg, _state.value.catalogs)
                _state.update {
                    it.copy(
                        isSyncingCatalogs = false,
                        snackbarMessage = "Synced ${saved.size} OPDS catalog(s) to relay.",
                    )
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        isSyncingCatalogs = false,
                        snackbarMessage = "Catalog sync failed: ${e.message}",
                    )
                }
            }
        }
    }

    fun saveRelayConfig(relayUrl: String, apiToken: String, deviceId: String) {
        val cfg = RelayConfig(
            relayUrl = relayUrl.trim().trimEnd('/'),
            apiToken = apiToken.trim(),
            deviceId = deviceId.trim().ifBlank { "default" },
        )
        settingsStore.saveRelayConfig(cfg)
        _state.update { it.copy(relayConfig = cfg, snackbarMessage = "Relay settings saved.") }
    }

    fun testRelayConnection(relayUrl: String, apiToken: String, deviceId: String) {
        val cfg = RelayConfig(
            relayUrl = relayUrl.trim().trimEnd('/'),
            apiToken = apiToken.trim(),
            deviceId = deviceId.trim().ifBlank { "default" },
        )
        settingsStore.saveRelayConfig(cfg)
        _state.update { it.copy(relayConfig = cfg, isTestingHealth = true, healthStatus = null) }
        viewModelScope.launch {
            try {
                val health = relayClient.checkHealth(cfg)
                val queue = relayClient.listQueue(cfg, "pending")
                _state.update {
                    it.copy(
                        isTestingHealth = false,
                        healthStatus = "Connected to ${health.service} v${health.version} (${queue.size} pending)",
                    )
                }
                refreshQueue()
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        isTestingHealth = false,
                        healthStatus = "Error: ${e.message}",
                    )
                }
            }
        }
    }

    fun claimPhonePairCode(relayUrl: String, code: String) {
        val cleanUrl = relayUrl.trim().trimEnd('/')
        val cleanCode = code.replace(Regex("[\\s-]+"), "")
        if (cleanCode.length != 6 || !cleanCode.all { it.isDigit() }) {
            _state.update { it.copy(snackbarMessage = "Enter a valid 6-digit link code.") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(isPairing = true) }
            try {
                val res = relayClient.claimPairCode(cleanUrl, cleanCode, "android")
                val cfg = RelayConfig(
                    relayUrl = cleanUrl,
                    apiToken = res.syncKey,
                    deviceId = res.deviceId.ifBlank { "default" },
                )
                settingsStore.saveRelayConfig(cfg)
                _state.update {
                    it.copy(
                        relayConfig = cfg,
                        isPairing = false,
                        healthStatus = "Phone linked to Kompanion Cloud!",
                        snackbarMessage = "Phone linked! You can now queue books and link your Kindle.",
                    )
                }
                refreshQueue()
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        isPairing = false,
                        snackbarMessage = "Linking failed: ${e.message}",
                    )
                }
            }
        }
    }

    fun generateKindlePairCode() {
        val cfg = _state.value.relayConfig
        if (cfg.apiToken.isBlank()) {
            _state.update { it.copy(snackbarMessage = "Link this phone first before generating a Kindle code.") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(isPairing = true, activePairCode = null) }
            try {
                val res = relayClient.requestPairCode(cfg)
                val formatted = if (res.code.length == 6) {
                    "${res.code.substring(0, 3)} ${res.code.substring(3)}"
                } else {
                    res.code
                }
                _state.update {
                    it.copy(
                        isPairing = false,
                        activePairCode = formatted,
                        snackbarMessage = "6-digit Kindle link code ready (expires in 10 min).",
                    )
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        isPairing = false,
                        snackbarMessage = "Could not create Kindle code: ${e.message}",
                    )
                }
            }
        }
    }

    /** Automatic on launch (silent unless an update exists) and manual from Settings. */
    fun checkForUpdates(manual: Boolean = true) {
        if (_state.value.isCheckingUpdate || _state.value.updateProgress != null) return
        viewModelScope.launch {
            _state.update { it.copy(isCheckingUpdate = true, updateStatus = if (manual) "Checking for updates..." else it.updateStatus) }
            try {
                val latest = updateManager.fetchLatest()
                if (UpdateManager.isNewer(latest.version, BuildConfig.VERSION_NAME)) {
                    _state.update {
                        it.copy(
                            isCheckingUpdate = false,
                            availableUpdate = latest,
                            showUpdateDialog = true,
                            updateStatus = "Version ${latest.version} is available.",
                        )
                    }
                } else {
                    _state.update {
                        it.copy(
                            isCheckingUpdate = false,
                            availableUpdate = null,
                            updateStatus = if (manual) "You're on the latest version (${BuildConfig.VERSION_NAME})." else it.updateStatus,
                        )
                    }
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        isCheckingUpdate = false,
                        updateStatus = if (manual) "Update check failed: ${e.message}" else it.updateStatus,
                    )
                }
            }
        }
    }

    fun dismissUpdateDialog() {
        _state.update { it.copy(showUpdateDialog = false) }
    }

    /** Downloads + verifies the APK, then hands it to Android, which asks the user to confirm. */
    fun installUpdate() {
        val release = _state.value.availableUpdate ?: return
        if (_state.value.updateProgress != null) return
        _state.update { it.copy(showUpdateDialog = false) }
        if (!updateManager.canInstallPackages()) {
            _state.update {
                it.copy(
                    updateStatus = "Allow \"Install unknown apps\" for Kompanion, then tap Install again.",
                    snackbarMessage = "Allow Kompanion to install updates, then tap Install again.",
                )
            }
            runCatching { updateManager.openInstallPermissionSettings() }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(updateProgress = 0f, updateStatus = "Downloading ${release.version}...") }
            try {
                val apk = updateManager.download(release) { p ->
                    _state.update { it.copy(updateProgress = p) }
                }
                _state.update { it.copy(updateStatus = "Verified. Waiting for Android to confirm the install...") }
                updateManager.install(apk)
                _state.update { it.copy(updateProgress = null) }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        updateProgress = null,
                        updateStatus = "Update failed: ${e.message}",
                        snackbarMessage = "Update failed: ${e.message}",
                    )
                }
            }
        }
    }

    fun isAlreadyQueued(source: BookSource, bookId: String): Boolean {
        return _state.value.queueItems.any {
            it.source == source.wireValue &&
                it.bookId == bookId &&
                (it.status == "pending" || it.status == "downloading" || it.status == "downloaded")
        }
    }
}
