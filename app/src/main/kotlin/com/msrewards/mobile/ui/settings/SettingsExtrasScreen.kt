package com.msrewards.mobile.ui.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.msrewards.mobile.data.network.WebhookNotifier
import com.msrewards.mobile.worker.RewardsRunManager
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsExtrasScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by RewardsRunManager.uiState.collectAsState()
    val wh = state.webhooks

    var discordEnabled by remember(wh.discordEnabled) { mutableStateOf(wh.discordEnabled) }
    var discordUrl by remember(wh.discordUrl) { mutableStateOf(wh.discordUrl) }
    var telegramEnabled by remember(wh.telegramEnabled) { mutableStateOf(wh.telegramEnabled) }
    var telegramToken by remember(wh.telegramBotToken) { mutableStateOf(wh.telegramBotToken) }
    var telegramChatId by remember(wh.telegramChatId) { mutableStateOf(wh.telegramChatId) }
    var ntfyEnabled by remember(wh.ntfyEnabled) { mutableStateOf(wh.ntfyEnabled) }
    var ntfyUrl by remember(wh.ntfyUrl) { mutableStateOf(wh.ntfyUrl) }
    var ntfyTopic by remember(wh.ntfyTopic) { mutableStateOf(wh.ntfyTopic) }
    var ntfyToken by remember(wh.ntfyToken) { mutableStateOf(wh.ntfyToken) }

    var passphrase by remember { mutableStateOf("") }
    var testingWebhook by remember { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val encrypted = RewardsRunManager.exportBackup(passphrase)
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(encrypted.toByteArray(Charsets.UTF_8))
            } ?: error("Cannot write file")
            Toast.makeText(context, "Encrypted backup exported", Toast.LENGTH_SHORT).show()
        }.onFailure { err ->
            Toast.makeText(context, err.message ?: "Export failed", Toast.LENGTH_LONG).show()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val content = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.readText()
                ?: error("Cannot read file")
            RewardsRunManager.importBackup(context, content, passphrase)
            Toast.makeText(context, "Backup restored!", Toast.LENGTH_SHORT).show()
        }.onFailure { err ->
            Toast.makeText(context, err.message ?: "Invalid passphrase or backup", Toast.LENGTH_LONG).show()
        }
    }

    fun currentWebhookConfig() = wh.copy(
        discordEnabled = discordEnabled,
        discordUrl = discordUrl,
        telegramEnabled = telegramEnabled,
        telegramBotToken = telegramToken,
        telegramChatId = telegramChatId,
        ntfyEnabled = ntfyEnabled,
        ntfyUrl = ntfyUrl,
        ntfyTopic = ntfyTopic,
        ntfyToken = ntfyToken
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Webhooks & Backup") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Webhooks Card
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.NotificationsActive, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Remote Alerts (Webhooks)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Discord Webhook", fontWeight = FontWeight.SemiBold)
                        Switch(checked = discordEnabled, onCheckedChange = { discordEnabled = it })
                    }
                    if (discordEnabled) {
                        OutlinedTextField(
                            value = discordUrl,
                            onValueChange = { discordUrl = it },
                            label = { Text("Discord Webhook URL") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Telegram Bot", fontWeight = FontWeight.SemiBold)
                        Switch(checked = telegramEnabled, onCheckedChange = { telegramEnabled = it })
                    }
                    if (telegramEnabled) {
                        OutlinedTextField(
                            value = telegramToken,
                            onValueChange = { telegramToken = it },
                            label = { Text("Bot Token") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = telegramChatId,
                            onValueChange = { telegramChatId = it },
                            label = { Text("Chat ID") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("ntfy Push", fontWeight = FontWeight.SemiBold)
                        Switch(checked = ntfyEnabled, onCheckedChange = { ntfyEnabled = it })
                    }
                    if (ntfyEnabled) {
                        OutlinedTextField(
                            value = ntfyUrl,
                            onValueChange = { ntfyUrl = it },
                            label = { Text("ntfy Server URL") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = ntfyTopic,
                            onValueChange = { ntfyTopic = it },
                            label = { Text("Topic") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = ntfyToken,
                            onValueChange = { ntfyToken = it },
                            label = { Text("Access Token (optional)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val updated = currentWebhookConfig()
                                RewardsRunManager.updateWebhooks(context) { updated }
                                Toast.makeText(context, "Webhooks saved", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Save")
                        }
                        OutlinedButton(
                            enabled = !testingWebhook,
                            onClick = {
                                val updated = currentWebhookConfig()
                                RewardsRunManager.updateWebhooks(context) { updated }
                                testingWebhook = true
                                scope.launch {
                                    val errs = WebhookNotifier().notify(
                                        updated,
                                        "Test Alert",
                                        "Microsoft Rewards TBK webhooks are working!"
                                    )
                                    testingWebhook = false
                                    val msg = if (errs.isEmpty()) "Test notification sent!" else errs.joinToString(", ")
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (testingWebhook) "Sending..." else "Test")
                        }
                    }
                }
            }

            // Encrypted Backup / Restore Card
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Encrypted Vault Backup", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "Export or restore all accounts, cookies, proxies, schedules, and history encrypted with AES-256-GCM.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = { passphrase = it },
                        label = { Text("Backup Passphrase (min 4 chars)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = passphrase.length >= 4,
                            onClick = { exportLauncher.launch("ms-rewards-vault.tbkbackup") },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Upload, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Export")
                        }
                        OutlinedButton(
                            enabled = passphrase.length >= 4,
                            onClick = { importLauncher.launch(arrayOf("*/*")) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Restore")
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
