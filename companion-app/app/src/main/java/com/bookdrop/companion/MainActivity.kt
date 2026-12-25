package com.bookdrop.companion

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.viewmodel.compose.viewModel
import com.bookdrop.companion.ui.BookDropViewModel
import com.bookdrop.companion.ui.screens.BrowseScreen
import com.bookdrop.companion.ui.screens.CatalogsScreen
import com.bookdrop.companion.ui.screens.QueueScreen
import com.bookdrop.companion.ui.screens.SettingsScreen
import com.bookdrop.companion.ui.theme.BookDropTheme

private data class NavTab(val label: String, val icon: ImageVector)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            BookDropTheme {
                BookDropApp()
            }
        }
    }
}

@Composable
private fun BookDropApp(vm: BookDropViewModel = viewModel()) {
    val state by vm.state.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }
    val snackbarHostState = remember { SnackbarHostState() }

    val tabs = remember {
        listOf(
            NavTab("Browse", Icons.Default.Explore),
            NavTab("Queue", Icons.Default.CloudQueue),
            NavTab("Catalogs", Icons.AutoMirrored.Filled.LibraryBooks),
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
                )
            }
        }
    }
}
