package com.kompanion.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.kompanion.app.core.catalog.LinkInspector
import com.kompanion.app.ui.KompanionUiState
import java.util.Locale

/** Paste (or receive via Share) a direct EPUB/PDF link and send it to the Kindle. */
@Composable
fun LinkDialog(
    state: KompanionUiState,
    onUrlChange: (String) -> Unit,
    onTitleChange: (String) -> Unit,
    onAuthorChange: (String) -> Unit,
    onSend: () -> Unit,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val validUrl = LinkInspector.normalizeUrl(state.linkUrl) != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Send a download link") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Paste a direct link to an EPUB or PDF file. Only the link is queued: " +
                        "your Kindle downloads the book itself.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = state.linkUrl,
                    onValueChange = onUrlChange,
                    label = { Text("Download link") },
                    placeholder = { Text("https://example.org/book.epub") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = {
                    clipboard.getText()?.text?.let { pasted ->
                        onUrlChange(LinkInspector.normalizeUrl(pasted) ?: pasted.trim())
                    }
                }) { Text("Paste from clipboard") }

                LinkStatus(state)

                OutlinedTextField(
                    value = state.linkTitle,
                    onValueChange = onTitleChange,
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = state.linkAuthor,
                    onValueChange = onAuthorChange,
                    label = { Text("Author (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Works with public direct file links. Pages that need a login or a " +
                        "\"verify you are human\" check can't be downloaded.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onSend, enabled = validUrl) { Text("Send to Kindle") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun LinkStatus(state: KompanionUiState) {
    val info = state.linkInfo
    when {
        state.isInspectingLink -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Text("Checking link...", style = MaterialTheme.typography.bodySmall)
        }
        state.linkError != null -> Text(
            state.linkError,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
        info != null && info.looksLikeWebPage -> Text(
            "This link opens a web page, not a book file. Open it in your browser, then copy the " +
                "link of the actual download button.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
        info != null -> {
            val parts = buildList {
                add(info.format?.uppercase(Locale.ROOT) ?: "Unknown type (the Kindle will detect it)")
                info.sizeBytes?.let { add(formatSize(it)) }
                info.fileName?.let { add(it) }
            }
            Text(
                parts.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "${bytes / 1024} KB"
    else -> "$bytes B"
}
