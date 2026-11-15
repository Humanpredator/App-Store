@file:OptIn(ExperimentalMaterial3Api::class)

package dev.appstore.client.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.appstore.client.UiState

/** Full-screen "Help & support": how to install, update and use apps, troubleshooting, and this device. */
@Composable
fun HelpScreen(state: UiState, onClearCache: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Help & support") },
                    navigationIcon = {
                        IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                    },
                )
            },
        ) { padding ->
            Column(
                Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp).padding(bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                HelpCard(Icons.Default.CheckCircle, "Install an app", listOf(
                    "Tap Install on the app, or open it and tap Install.",
                    "The first time, Android asks to allow App Store to install apps. Turn on \"Allow from this source\" and come back.",
                    "Google Play Protect may ask to scan an app it hasn't seen before. Choose Scan app, or More details → Install without scanning.",
                    "If the app needs support apps (shown as \"Needs …\"), App Store installs those first.",
                )) {
                    OutlinedButton(onClick = {
                        context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
                    }) { Text("Open install permission") }
                }
                HelpCard(Icons.Default.Refresh, "Update apps", listOf(
                    "Apps with a newer version show Update. Update all at the top updates every one.",
                    "Don't want a version? Tap Skip under Update. It stops counting as an update; the next new version shows again.",
                    "Changed your mind: open the app and tap Update anyway or Don't skip.",
                    "Pull down on the list to check the store now. It also checks when you come back after 30 minutes.",
                ))
                HelpCard(Icons.Default.List, "Variants (e.g. Clone / Unclone)", listOf(
                    "Some apps come in several variants. They show as one card with the main app and \"N variants\".",
                    "Open the app and pick a variant under Choose a variant. The buttons below act on that variant.",
                    "Each variant installs and updates on its own, so a clone can sit next to the original.",
                ))
                HelpCard(Icons.Default.Search, "Find apps", listOf(
                    "Search by app name or package name.",
                    "Status: All, Updates, Installed or Support apps. Tag: only apps with that tag.",
                    "Apps that can't run on this phone are hidden. Show at the bottom lists them with the reason.",
                ))
                HelpCard(Icons.Default.Info, "App details", listOf(
                    "Tap an app to see its versions, what's new, required apps, and its Support section with notes and links.",
                    "Open starts an installed app; Uninstall removes it.",
                ))
                HelpCard(Icons.Default.Warning, "Troubleshooting", listOf(
                    "\"Conflicts with the installed app\": the installed copy is signed with a different key. Uninstall it, then install from the store.",
                    "\"Needs Android …\" or \"Not built for this CPU\": that app has no version for this phone.",
                    "\"Cloudflare Access refused the app\": the store's access token changed. Install the latest App Store from your admin.",
                    "Downloads stuck or low on space: menu → Clear downloads & cache.",
                )) {
                    OutlinedButton(onClick = onClearCache) { Text("Clear downloads & cache") }
                }
                DeviceCard(state)
            }
        }
    }
}

@Composable
private fun HelpCard(icon: ImageVector, title: String, steps: List<String>, actions: (@Composable () -> Unit)? = null) {
    Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(36.dp)) {
                    Icon(icon, null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.padding(8.dp))
                }
                Spacer(Modifier.width(12.dp))
                Text(title, style = MaterialTheme.typography.titleMedium)
            }
            Spacer(Modifier.height(10.dp))
            steps.forEachIndexed { i, step ->
                Row(Modifier.padding(vertical = 4.dp)) {
                    Text("${i + 1}.", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary, modifier = Modifier.width(22.dp))
                    Text(step, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (actions != null) {
                Spacer(Modifier.height(10.dp))
                actions()
            }
        }
    }
}

@Composable
private fun DeviceCard(state: UiState) {
    val d = state.device ?: return
    Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(16.dp).fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Settings, null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                Spacer(Modifier.width(12.dp))
                Text("This device", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
            }
            Spacer(Modifier.height(8.dp))
            val rows = listOf(
                "Name" to (state.deviceName ?: "Not named yet (your admin can name it)"),
                "Model" to "${d.manufacturer} ${d.model}",
                "Android" to "API ${d.sdk}",
                "CPU" to d.abis.joinToString(),
                "Device id" to d.id.take(8),
            )
            rows.forEach { (k, v) ->
                Row(Modifier.padding(vertical = 3.dp)) {
                    Text(k, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.width(96.dp))
                    Text(v, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }
            Spacer(Modifier.height(6.dp))
            Text("Your admin uses this to choose which apps this phone sees.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

