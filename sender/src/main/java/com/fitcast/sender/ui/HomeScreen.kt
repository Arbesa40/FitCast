@file:OptIn(ExperimentalMaterial3Api::class)

package com.fitcast.sender.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.fitcast.protocol.Pairing
import com.fitcast.protocol.Protocol
import com.fitcast.sender.R
import com.fitcast.sender.net.ReceiverDiscovery
import com.fitcast.sender.net.ReceiverEndpoint
import com.fitcast.sender.net.parseManualAddress
import com.fitcast.sender.session.Phase
import com.fitcast.sender.session.SessionRepository
import com.fitcast.sender.session.SessionState
import com.fitcast.sender.video.CropMode

// Callbacks from the home screen into the activity (which owns permissions and consent)
class HomeActions(
    val onConnect: (ReceiverEndpoint, String) -> Unit,
    val onStop: () -> Unit,
    val onRefit: () -> Unit,
    val onRefresh: () -> Unit,
    val onOpen: (AppScreen) -> Unit,
    val isTrusted: (ReceiverEndpoint) -> Boolean,
    val lastManualAddress: () -> String,
    val saveManualAddress: (String) -> Unit,
)

@Composable
fun HomeScreen(discovery: ReceiverDiscovery, actions: HomeActions) {
    val state by SessionRepository.state.collectAsState()
    val receivers by discovery.receivers.collectAsState()

    var pairingFor by remember { mutableStateOf<ReceiverEndpoint?>(null) }
    var showManual by remember { mutableStateOf(false) }

    // The session asks for a code when the TV refused our token or the code was wrong.
    LaunchedEffect(state.pairingNeededFor) {
        state.pairingNeededFor?.let {
            pairingFor = it
            SessionRepository.update { s -> s.copy(pairingNeededFor = null) }
        }
    }

    val connect: (ReceiverEndpoint) -> Unit = { ep ->
        if (actions.isTrusted(ep)) {
            actions.onConnect(ep, "")
        } else {
            pairingFor = ep
        }
    }

    Scaffold(
        topBar = { BrandTopBar(onSettings = { actions.onOpen(AppScreen.SETTINGS) }) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            state.message?.let { msg ->
                item { MessageBanner(msg) { SessionRepository.update { it.copy(message = null) } } }
            }
            if (state.isActive) {
                item { CastingCard(state, actions) }
            } else {
                item { Hero() }
            }
            item {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SectionTitle("TVs nearby", Modifier.weight(1f))
                    TextButton(onClick = actions.onRefresh) { Text("Refresh") }
                }
            }
            if (receivers.isEmpty()) {
                item { SearchingCard() }
            } else {
                items(receivers) { ep ->
                    TvRow(ep, enabled = !state.isActive, onClick = { connect(ep) })
                }
            }
            item {
                TextButton(onClick = { showManual = true }, enabled = !state.isActive) {
                    Text("Enter the TV's address instead")
                }
            }
        }
    }

    pairingFor?.let { ep ->
        PairingDialog(
            endpoint = ep,
            onDismiss = { pairingFor = null },
            onSubmit = { code ->
                pairingFor = null
                actions.onConnect(ep, code)
            },
        )
    }
    if (showManual) {
        ManualAddressDialog(
            initial = actions.lastManualAddress(),
            onDismiss = { showManual = false },
            onSubmit = { ep, text ->
                showManual = false
                actions.saveManualAddress(text)
                connect(ep)
            },
        )
    }
}

@Composable
private fun Hero() {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp)) {
        Text(
            "Cast your screen to your TV",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "Open fitcast on your TV, then choose it below. Videos are fitted to fill the TV.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MessageBanner(message: String, onDismiss: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(message, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = onDismiss) { Text("OK") }
        }
    }
}

@Composable
private fun CastingCard(state: SessionState, actions: HomeActions) {
    val s = state.stats
    val (label, live) = when (state.phase) {
        Phase.STARTING -> "Connecting to" to false
        Phase.STREAMING -> "Casting to" to true
        Phase.RECONNECTING -> "Reconnecting to" to false
        Phase.RECORDING -> "Recording" to true
        Phase.STOPPING -> "Stopping" to false
        Phase.IDLE -> "" to false
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        shape = MaterialTheme.shapes.large,
    ) {
        Column(Modifier.fillMaxWidth().padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(10.dp).clip(CircleShape).background(
                        if (live) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )
                Spacer(Modifier.width(8.dp))
                Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(4.dp))
            Text(state.targetName, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            if (state.phase == Phase.STREAMING && s.encodeSize.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                val quality = s.encodeSize.substringAfter('x').substringBefore('@') + "p"
                val sound = if (s.audioActive) "Sound on TV" else "No sound"
                Text(
                    "$quality · ${s.fps} fps · $sound",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            state.notice?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = actions.onStop,
                    enabled = state.phase != Phase.STOPPING,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                ) { Text("Stop casting") }
                if (s.cropMode == CropMode.AUTO && state.phase == Phase.STREAMING) {
                    OutlinedButton(onClick = actions.onRefit) { Text("Refit video") }
                }
            }
        }
    }
}

@Composable
private fun TvRow(ep: ReceiverEndpoint, enabled: Boolean, onClick: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.ic_tv), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(ep.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                val note = if (ep.protocolVersion != Protocol.VERSION) "Update fitcast on this TV" else "Ready to cast"
                Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Button(onClick = onClick, enabled = enabled) { Text("Cast") }
        }
    }
}

@Composable
private fun SearchingCard() {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
            Spacer(Modifier.height(12.dp))
            Text("Looking for TVs…", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                "Make sure fitcast is open on your TV and both are on the same Wi-Fi.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun PairingDialog(endpoint: ReceiverEndpoint, onDismiss: () -> Unit, onSubmit: (String) -> Unit) {
    var code by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Connect to ${endpoint.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Enter the ${Protocol.PAIRING_CODE_LENGTH}-digit code shown on your TV. You only need to do this once.")
                OutlinedTextField(
                    value = code,
                    onValueChange = { v -> code = v.filter { it.isDigit() }.take(Protocol.PAIRING_CODE_LENGTH) },
                    label = { Text("Code") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSubmit(code) }, enabled = Pairing.isWellFormedCode(code)) { Text("Connect") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ManualAddressDialog(initial: String, onDismiss: () -> Unit, onSubmit: (ReceiverEndpoint, String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val parsed = parseManualAddress(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Enter TV address") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Type the address shown on the TV screen, for example 192.168.1.20")
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.trim() },
                    label = { Text("TV address") },
                    singleLine = true,
                    isError = text.isNotEmpty() && parsed == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
            }
        },
        confirmButton = {
            Button(onClick = { parsed?.let { onSubmit(it, text) } }, enabled = parsed != null) { Text("Connect") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
