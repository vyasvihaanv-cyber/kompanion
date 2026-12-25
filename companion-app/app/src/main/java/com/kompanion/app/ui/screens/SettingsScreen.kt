package com.kompanion.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.kompanion.app.core.model.DEFAULT_RELAY_URL
import com.kompanion.app.ui.KompanionUiState

@Composable
fun SettingsScreen(
    state: KompanionUiState,
    onSave: (String, String, String) -> Unit,
    onTestConnection: (String, String, String) -> Unit,
) {
    var relayUrl by remember(state.relayConfig.relayUrl) {
        mutableStateOf(state.relayConfig.relayUrl.ifBlank { DEFAULT_RELAY_URL })
    }
    var apiToken by remember(state.relayConfig.apiToken) { mutableStateOf(state.relayConfig.apiToken) }
    var deviceId by remember(state.relayConfig.deviceId) { mutableStateOf(state.relayConfig.deviceId) }
    val clipboard = LocalClipboardManager.current
    val uriHandler = LocalUriHandler.current

    val effectiveUrl = relayUrl.trim().trimEnd('/').ifBlank { DEFAULT_RELAY_URL }

    val luaSnippet = """
        -- /mnt/us/koreader/settings/kompanion.lua
        return {
            ["relay_url"] = "$effectiveUrl",
            ["api_token"] = "${apiToken.trim()}",
            ["device_id"] = "${deviceId.trim().ifBlank { "default" }}",
            ["download_dir"] = "/mnt/us/documents/Kompanion",
            ["auto_sync_wifi"] = true,
        }
    """.trimIndent()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Cloud Sync Settings",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "Pre-connected to Kompanion Cloud—no self-hosting required. Sign in with Google to get your private Sync Key, then paste it here and on your Kindle.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Button(
            onClick = { uriHandler.openUri(effectiveUrl) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Sign in with Google & Get Sync Key")
        }

        OutlinedTextField(
            value = apiToken,
            onValueChange = { apiToken = it },
            label = { Text("Sync Key (from Kompanion Web)") },
            placeholder = { Text("kmp_...") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = relayUrl,
            onValueChange = { relayUrl = it },
            label = { Text("Relay Server URL (pre-filled)") },
            placeholder = { Text(DEFAULT_RELAY_URL) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = deviceId,
            onValueChange = { deviceId = it },
            label = { Text("Device ID") },
            placeholder = { Text("default") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = { onSave(effectiveUrl, apiToken, deviceId) },
                modifier = Modifier.weight(1f),
            ) {
                Text("Save")
            }
            OutlinedButton(
                onClick = { onTestConnection(effectiveUrl, apiToken, deviceId) },
                enabled = !state.isTestingHealth,
                modifier = Modifier.weight(1f),
            ) {
                if (state.isTestingHealth) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Text("Test Connection")
            }
        }

        if (!state.healthStatus.isNullOrBlank()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (state.healthStatus.startsWith("Connected")) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.error.copy(alpha = 0.14f)
                    },
                ),
            ) {
                Text(
                    text = state.healthStatus,
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.healthStatus.startsWith("Connected")) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(
                    text = "KOReader Plugin Config (kompanion.lua)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = luaSnippet,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { clipboard.setText(AnnotatedString(luaSnippet)) },
                ) {
                    Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Copy Snippet")
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}
