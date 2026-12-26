package com.kompanion.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.TextButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.activity.viewModels
import com.kompanion.app.ui.KompanionViewModel
import com.kompanion.app.ui.screens.BrowseScreen
import com.kompanion.app.ui.screens.CatalogsScreen
import com.kompanion.app.ui.screens.LinkDialog
import com.kompanion.app.ui.screens.QueueScreen
import com.kompanion.app.ui.screens.SettingsScreen
import com.kompanion.app.ui.theme.KompanionTheme

private data class NavTab(val label: String, val icon: ImageVector)

class MainActivity : ComponentActivity() {
    private val viewModel: KompanionViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handleShareIntent(intent)
        setContent {
            KompanionTheme {
                KompanionApp(viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    /** "Share" → Kompanion from a browser or any app that shares a link as text. */
    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND || intent.type?.startsWith("text/") != true) return
        viewModel.onSharedText(
            intent.getStringExtra(Intent.EXTRA_TEXT),
            intent.getStringExtra(Intent.EXTRA_SUBJECT),
        )
    }
}

@Composable
private fun KompanionApp(vm: KompanionViewModel) {
    val state by vm.state.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }
    val snackbarHostState = remember { SnackbarHostState() }

    val tabs = remember {
        listOf(
            NavTab("Browse", Icons.Default.Search),
            NavTab("Queue", Icons.AutoMirrored.Filled.List),
            NavTab("Catalogs", Icons.Default.Menu),
            NavTab("Settings", Icons.Default.Settings),
        )
    }

    LaunchedEffect(state.snackbarMessage) {
        val msg = state.snackbarMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            vm.clearSnackbar()
        }
    }

    val pendingUpdate = state.availableUpdate
    if (state.showUpdateDialog && pendingUpdate != null) {
        AlertDialog(
            onDismissRequest = vm::dismissUpdateDialog,
            title = { Text("Update available") },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text("Kompanion ${pendingUpdate.version} is available (you have ${state.appVersion}).")
                    if (pendingUpdate.notes.isNotBlank()) {
                        Text("\n" + pendingUpdate.notes)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = vm::installUpdate) { Text("Install") }
            },
            dismissButton = {
                TextButton(onClick = vm::dismissUpdateDialog) { Text("Later") }
            },
        )
    }

    if (state.showLinkDialog) {
        LinkDialog(
            state = state,
            onUrlChange = vm::updateLinkUrl,
            onTitleChange = vm::updateLinkTitle,
            onAuthorChange = vm::updateLinkAuthor,
            onSend = vm::queueLink,
            onDismiss = vm::dismissLinkDialog,
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar {
                tabs.forEachIndexed { idx, tab ->
                    NavigationBarItem(
                        selected = selectedTab == idx,
                        onClick = {
                            selectedTab = idx
                            if (idx == 1) vm.refreshQueue()
                        },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
    ) { innerPadding ->
        Box(modifier = Modifier.padding(innerPadding)) {
            when (selectedTab) {
                0 -> BrowseScreen(
                    state = state,
                    onSelectSource = vm::selectSource,
                    onSelectCatalog = vm::selectOpdsCatalog,
                    onQueryChange = vm::updateSearchQuery,
                    onSearch = { vm.runSearch() },
                    onQueueBook = vm::queueBook,
                    onQuickAdd = vm::queueManualId,
                    isQueued = vm::isAlreadyQueued,
                    onOpenLink = { vm.openLinkDialog() },
                )
                1 -> QueueScreen(
                    state = state,
                    onFilterChange = vm::setQueueFilter,
                    onRefresh = vm::refreshQueue,
                    onClearDownloaded = vm::clearDownloadedItems,
                    onRetry = vm::retryQueueItem,
                    onDelete = vm::deleteQueueItem,
                )
                2 -> CatalogsScreen(
                    state = state,
                    onSaveCatalog = vm::saveCatalog,
                    onDeleteCatalog = vm::deleteCatalog,
                    onSyncToRelay = vm::syncCatalogsToRelay,
                )
                3 -> SettingsScreen(
                    state = state,
                    onSave = vm::saveRelayConfig,
                    onTestConnection = vm::testRelayConnection,
                    onClaimPairCode = vm::claimPhonePairCode,
                    onGenerateKindleCode = vm::generateKindlePairCode,
                    onCheckForUpdates = { vm.checkForUpdates(manual = true) },
                    onInstallUpdate = vm::installUpdate,
                )
            }
        }
    }
}
