package com.fitcast.sender.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PowerManager
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fitcast.sender.compat.Diagnostics
import com.fitcast.sender.compat.OemHelp
import com.fitcast.sender.settings.SenderSettings
import com.fitcast.sender.util.FcLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// What was detected on this phone, plus "Copy diagnostics" (for support / bug reports)
@Composable
fun DiagnosticsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var text by remember { mutableStateOf("Checking this phone…") }
    var refresh by remember { mutableIntStateOf(0) }
    val prefs by SenderSettings.flow.collectAsState()

    LaunchedEffect(refresh) {
        // MediaCodecList queries can take a moment on some phones: keep them off the main thread.
        text = withContext(Dispatchers.Default) { Diagnostics.build(context) }
    }

    Scaffold(topBar = { BackTopBar("Diagnostics", onBack) }, containerColor = MaterialTheme.colorScheme.background) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = {
                    copyToClipboard(context, text)
                    Toast.makeText(context, "Diagnostics copied", Toast.LENGTH_SHORT).show()
                }) { Text("Copy diagnostics") }
                OutlinedButton(onClick = { refresh++ }) { Text("Refresh") }
            }
            SettingsGroup {
                SwitchRow("Detailed logging", "Only turn on when asked to (uses battery)", prefs.verboseLogging) { on ->
                    SenderSettings.update { it.copy(verboseLogging = on) }
                    FcLog.verboseFrames = on
                }
            }
            Card(
                Modifier.fillMaxWidth().weight(1f),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
                SelectionContainer {
                    Text(
                        text,
                        modifier = Modifier.padding(14.dp).verticalScroll(rememberScrollState()),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                    )
                }
            }
        }
    }
}

// Explains battery restrictions and shows manufacturer-specific steps (dontkillmyapp.com)
@Composable
fun KeepRunningScreen(onBack: () -> Unit, onRequestBatteryExemption: () -> Unit, onOpenUrl: (String) -> Unit) {
    val context = LocalContext.current
    val help = remember { OemHelp.forThisDevice() }
    var exempt by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    LaunchedEffect(Unit) { exempt = isIgnoringBatteryOptimizations(context) }

    Scaffold(topBar = { BackTopBar("Keep fitcast running", onBack) }, containerColor = MaterialTheme.colorScheme.background) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Some phones close apps in the background to save battery, which stops casting after a few minutes. " +
                    "These two steps prevent that.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SectionTitle("Step 1")
            SettingsGroup {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Allow fitcast to run in the background", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (exempt) "Done. fitcast is allowed." else "Your phone will ask you to confirm.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!exempt) {
                        Button(onClick = {
                            onRequestBatteryExemption()
                            exempt = isIgnoringBatteryOptimizations(context)
                        }) { Text("Allow") }
                    }
                }
            }
            SectionTitle("Step 2 · ${help.vendorName}")
            SettingsGroup {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    help.steps.forEach { step -> Text("•  $step") }
                    TextButton(onClick = { onOpenUrl(help.url) }) { Text("More help for your phone") }
                }
            }
        }
    }
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

private fun copyToClipboard(context: Context, text: String) {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("fitcast diagnostics", text))
}
