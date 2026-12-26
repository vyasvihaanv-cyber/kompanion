package com.kompanion.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.kompanion.app.core.model.BookSearchResult
import com.kompanion.app.core.model.BookSource
import com.kompanion.app.core.model.OpdsCatalogConfig
import com.kompanion.app.ui.KompanionUiState

@Composable
fun BrowseScreen(
    state: KompanionUiState,
    onSelectSource: (BookSource) -> Unit,
    onSelectCatalog: (String) -> Unit,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
    onQueueBook: (BookSearchResult, String) -> Unit,
    onQuickAdd: (BookSource, String, String, String, String, String?, String?) -> Unit,
    isQueued: (BookSource, String) -> Boolean,
    onOpenLink: () -> Unit = {},
) {
    var showQuickAdd by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
    ) {
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Kompanion",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "Phone queues IDs · Kindle downloads books",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = onOpenLink,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text("Link")
                }
                OutlinedButton(
                    onClick = { showQuickAdd = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Add ID")
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BookSource.entries.filter { it.searchable }.forEach { source ->
                FilterChip(
                    selected = state.selectedSource == source,
                    onClick = { onSelectSource(source) },
                    label = { Text(source.label) },
                )
            }
        }

        if (state.selectedSource == BookSource.OPDS && state.catalogs.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                state.catalogs.forEach { cat ->
                    FilterChip(
                        selected = state.selectedCatalogId == cat.id,
                        onClick = { onSelectCatalog(cat.id) },
                        label = { Text(cat.name) },
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedTextField(
            value = state.searchQuery,
            onValueChange = onQueryChange,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = {
                Text(
                    if (state.selectedSource == BookSource.WIKISOURCE) {
                        "Search Wikisource (prefix fr: / de: for other languages)"
                    } else {
                        "Search title, author, or leave blank to browse"
                    },
                )
            },
            trailingIcon = {
                IconButton(onClick = onSearch) {
                    Icon(Icons.Default.Search, contentDescription = "Search")
                }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearch() }),
            shape = RoundedCornerShape(12.dp),
        )

        Spacer(modifier = Modifier.height(10.dp))

        when {
            state.isSearching -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            state.searchError != null -> {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Text(
                        text = state.searchError,
                        modifier = Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            state.searchResults.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "No matching books found.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    items(
                        items = state.searchResults,
                        key = { "${it.source.wireValue}:${it.catalogId.orEmpty()}:${it.bookId}" },
                    ) { book ->
                        BookResultCard(
                            book = book,
                            alreadyQueued = isQueued(book.source, book.bookId),
                            onQueue = { fmt -> onQueueBook(book, fmt) },
                        )
                    }
                }
            }
        }
    }

    if (showQuickAdd) {
        QuickAddBookDialog(
            initialSource = state.selectedSource,
            catalogs = state.catalogs,
            onDismiss = { showQuickAdd = false },
            onSubmit = { src, id, title, author, fmt, catId, acqPath ->
                showQuickAdd = false
                onQuickAdd(src, id, title, author, fmt, catId, acqPath)
            },
        )
    }
}

@Composable
private fun BookResultCard(
    book: BookSearchResult,
    alreadyQueued: Boolean,
    onQueue: (String) -> Unit,
) {
    var selectedFormat by remember(book.bookId, book.source) {
        mutableStateOf(book.availableFormats.firstOrNull() ?: "epub")
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Box(
                modifier = Modifier
                    .width(64.dp)
                    .height(92.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(28.dp),
                )
                if (!book.coverUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = book.coverUrl,
                        contentDescription = book.title,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = book.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (book.author.isNotBlank()) {
                    Text(
                        text = book.author,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Text(
                        text = "ID: ${book.bookId}",
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        book.availableFormats.forEach { fmt ->
                            FilterChip(
                                selected = selectedFormat == fmt,
                                onClick = { selectedFormat = fmt },
                                label = { Text(fmt.uppercase(), style = MaterialTheme.typography.labelSmall) },
                                modifier = Modifier.height(30.dp),
                            )
                        }
                    }
                    if (alreadyQueued) {
                        OutlinedButton(onClick = { onQueue(selectedFormat) }, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                            Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Queued")
                        }
                    } else {
                        Button(onClick = { onQueue(selectedFormat) }, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                            Text("Queue ID")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickAddBookDialog(
    initialSource: BookSource,
    catalogs: List<OpdsCatalogConfig>,
    onDismiss: () -> Unit,
    onSubmit: (BookSource, String, String, String, String, String?, String?) -> Unit,
) {
    var source by remember { mutableStateOf(initialSource) }
    var bookId by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var author by remember { mutableStateOf("") }
    var format by remember { mutableStateOf("epub") }
    var catalogId by remember { mutableStateOf(catalogs.firstOrNull()?.id.orEmpty()) }
    var acqPath by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Queue Book by ID") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BookSource.entries.filter { it.searchable }.forEach { s ->
                        FilterChip(
                            selected = source == s,
                            onClick = { source = s },
                            label = { Text(s.label) },
                        )
                    }
                }
                OutlinedTextField(
                    value = bookId,
                    onValueChange = { bookId = it },
                    label = { Text("Book ID") },
                    placeholder = {
                        Text(
                            when (source) {
                                BookSource.GUTENBERG -> "e.g. 1342"
                                BookSource.STANDARD_EBOOKS -> "e.g. jane-austen/pride-and-prejudice"
                                BookSource.INTERNET_ARCHIVE -> "e.g. mobydickorwhale01melv"
                                BookSource.WIKISOURCE -> "e.g. en:Pride_and_Prejudice_(1817)"
                                BookSource.OAPEN -> "OAPEN file (bitstream) UUID"
                                BookSource.OPDS -> "OPDS entry <id>"
                                BookSource.URL -> "https://example.org/book.epub"
                            }
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = author,
                    onValueChange = { author = it },
                    label = { Text("Author (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (source == BookSource.OPDS) {
                    OutlinedTextField(
                        value = catalogId,
                        onValueChange = { catalogId = it },
                        label = { Text("OPDS Catalog ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = acqPath,
                        onValueChange = { acqPath = it },
                        label = { Text("Acquisition path (optional)") },
                        placeholder = { Text("/get/epub/42") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("epub", "pdf").forEach { fmt ->
                        FilterChip(
                            selected = format == fmt,
                            onClick = { format = fmt },
                            label = { Text(fmt.uppercase()) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = bookId.isNotBlank(),
                onClick = {
                    onSubmit(source, bookId, title, author, format, catalogId.ifBlank { null }, acqPath.ifBlank { null })
                },
            ) {
                Text("Queue ID")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
