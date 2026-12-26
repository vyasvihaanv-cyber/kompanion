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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kompanion.app.core.model.DEFAULT_RELAY_URL
import com.kompanion.app.ui.KompanionUiState

@Composable
fun SettingsScreen(
    state: KompanionUiState,
    onSave: (String, String, String) -> Unit,
    onTestConnection: (String, String, String) -> Unit,
    onClaimPairCode: (String, String) -> Unit,
    onGenerateKindleCode: () -> Unit,
    onCheckForUpdates: () -> Unit = {},
    onInstallUpdate: () -> Unit = {},
) {
    var relayUrl by remember(state.relayConfig.relayUrl) {
        mutableStateOf(state.relayConfig.relayUrl.ifBlank { DEFAULT_RELAY_URL })
    }
    var apiToken by remember(state.relayConfig.apiToken) { mutableStateOf(state.relayConfig.apiToken) }
    var deviceId by remember(state.relayConfig.deviceId) { mutableStateOf(state.relayConfig.deviceId) }
    var pairCodeInput by remember { mutableStateOf("") }
    val clipboard = LocalClipboardManager.current
    val uriHandler = LocalUriHandler.current

    val effectiveUrl = relayUrl.trim().trimEnd('/').ifBlank { DEFAULT_RELAY_URL }
    val isLinked = state.relayConfig.apiToken.isNotBlank()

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
            text = "Device Linking",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "Link your phone and Kindle using simple one-time 6-digit codes—no self-hosting and no copy-pasting long tokens.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Card 1: Link This Phone via 6-digit code
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (isLinked) {
                    MaterialTheme.colorScheme.surfaceVariant
                } else {
                    MaterialTheme.colorScheme.primaryContainer
                },
            ),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = if (isLinked) "Re-link This Phone (6-Digit Code)" else "Link This Phone (6-Digit Code)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                Button(
                    onClick = { uriHandler.openUri(effectiveUrl) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("1. Sign in with Google on Kompanion")
                }
                OutlinedTextField(
                    value = pairCodeInput,
                    onValueChange = { pairCodeInput = it.filter { ch -> ch.isDigit() || ch == ' ' }.take(7) },
                    label = { Text("Enter 6-digit link code") },
                    placeholder = { Text("482 917") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = {
                        onClaimPairCode(effectiveUrl, pairCodeInput)
                        pairCodeInput = ""
                    },
                    enabled = !state.isPairing && pairCodeInput.count { it.isDigit() } == 6,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (state.isPairing) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text("2. Link Phone")
                }
            }
        }

        // Card 2: Link Your Kindle via 6-digit code (shown prominently when linked)
        if (isLinked) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Link Your Kindle (6-Digit Code)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Text(
                        text = "On Kindle KOReader: Tools → Kompanion → Link Kindle (6-digit code).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Button(
                        onClick = onGenerateKindleCode,
                        enabled = !state.isPairing,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Generate 6-Digit Code for Kindle")
                    }
                    if (!state.activePairCode.isNullOrBlank()) {
                        Text(
                            text = state.activePairCode,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 32.sp,
                            letterSpacing = 4.sp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "Single-use · expires in 10 minutes",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
            }
        }

        if (!state.healthStatus.isNullOrBlank()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (state.healthStatus.startsWith("Connected") || state.healthStatus.startsWith("Phone linked")) {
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
                    color = if (state.healthStatus.startsWith("Connected") || state.healthStatus.startsWith("Phone linked")) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
            }
        }

        Text(
            text = "Advanced / Manual Config",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )

        OutlinedTextField(
            value = apiToken,
            onValueChange = { apiToken = it },
            label = { Text("Sync Key (optional manual entry)") },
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

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(
                    text = "KOReader Manual Config (kompanion.lua)",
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

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(
                    text = "App updates",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Installed version: ${state.appVersion}. Kompanion checks GitHub for updates each time it opens and always asks before installing.",
                    style = MaterialTheme.typography.bodySmall,
                )
                state.updateStatus?.let {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(text = it, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                }
                state.updateProgress?.let { p ->
                    Spacer(modifier = Modifier.height(8.dp))
                    LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                }
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onCheckForUpdates,
                        enabled = !state.isCheckingUpdate && state.updateProgress == null,
                    ) {
                        if (state.isCheckingUpdate) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(modifier = Modifier.width(6.dp))
                        }
                        Text("Check for updates")
                    }
                    state.availableUpdate?.let { rel ->
                        Button(
                            onClick = onInstallUpdate,
                            enabled = state.updateProgress == null,
                        ) {
                            Text("Install ${rel.version}")
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}
