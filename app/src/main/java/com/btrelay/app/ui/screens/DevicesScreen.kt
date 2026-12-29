package com.btrelay.app.ui.screens

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.btrelay.app.model.BtDeviceInfo
import com.btrelay.app.model.BtProfileBadge
import com.btrelay.app.model.ChannelRole
import com.btrelay.app.model.RelayUiState
import com.btrelay.app.model.WifiReceiverClient
import com.btrelay.app.ui.components.SectionHeader
import com.btrelay.app.ui.components.StatusPill
import com.btrelay.app.ui.theme.AccentAmber
import com.btrelay.app.ui.theme.AccentCyan
import com.btrelay.app.ui.theme.AccentGreen
import com.btrelay.app.ui.theme.AccentRed
import com.btrelay.app.ui.theme.BorderSubtle
import com.btrelay.app.ui.theme.SurfaceDark
import com.btrelay.app.ui.theme.SurfaceElevated
import com.btrelay.app.ui.theme.TextMuted
import com.btrelay.app.ui.theme.TextPrimary

@Composable
fun DevicesScreen(
    state: RelayUiState,
    onStartScan: () -> Unit,
    onStopScan: () -> Unit,
    onRefresh: () -> Unit,
    onMakeDiscoverable: () -> Unit,
    onConnectBt: (String) -> Unit,
    onConnectBtSink: (String) -> Unit,
    onOpenBtSettings: () -> Unit,
    onOpenAudioSharing: () -> Unit,
    onOpenDualAudio: () -> Unit,
    onToggleClientMute: (String, Boolean) -> Unit,
    onSetClientChannel: (String, ChannelRole?) -> Unit,
    onKickClient: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item { Spacer(modifier = Modifier.height(4.dp)) }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = if (state.isScanningBt) onStopScan else onStartScan,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (state.isScanningBt) AccentAmber else AccentCyan
                    )
                ) {
                    if (state.isScanningBt) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Rounded.Bluetooth, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (state.isScanningBt) "Stop Scan" else "Scan Devices", fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = onRefresh,
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Refresh", modifier = Modifier.size(18.dp))
                }
            }
        }

        item {
            Button(
                onClick = onMakeDiscoverable,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (state.isBtDiscoverable) AccentGreen.copy(alpha = 0.2f) else SurfaceElevated,
                    contentColor = if (state.isBtDiscoverable) AccentGreen else AccentCyan
                )
            ) {
                Icon(Icons.Rounded.Tv, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (state.isBtDiscoverable) "Visible to TV (Discoverable)" else "Make Phone Visible to TV (5 min)",
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onOpenAudioSharing,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Auracast / Share", maxLines = 1)
                }
                OutlinedButton(
                    onClick = if (state.capabilities.canOpenDualAudioSettings) onOpenDualAudio else onOpenBtSettings,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        if (state.capabilities.canOpenDualAudioSettings) "Dual Audio" else "BT Settings",
                        maxLines = 1
                    )
                }
            }
        }

        // Wi-Fi Receiver clients section
        item {
            SectionHeader(
                title = "Connected Wi-Fi Receivers (${state.wifiClients.size})",
                subtitle = "Any extra phone running BtRelay Receiver tab joins automatically over Wi-Fi"
            )
        }
        if (state.wifiClients.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                    border = BorderStroke(1.dp, BorderSubtle)
                ) {
                    Text(
                        text = "No companion receiver phones joined yet. Open BtRelay on another phone → Receiver tab → tap Connect.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        } else {
            items(state.wifiClients, key = { "wifi_${it.id}" }) { client ->
                WifiClientCard(
                    client = client,
                    onToggleMute = { onToggleClientMute(client.id, !client.muted) },
                    onSetChannel = { role -> onSetClientChannel(client.id, role) },
                    onKick = { onKickClient(client.id) }
                )
            }
        }

        // Bluetooth devices section
        item {
            SectionHeader(
                title = "Bluetooth Devices (${state.btDevices.size})",
                subtitle = "Tap Connect for audio output; tap Sink on a TV when A2DP Sink is enabled on root/custom ROM"
            )
        }
        if (state.btDevices.isEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                    border = BorderStroke(1.dp, BorderSubtle)
                ) {
                    Text(
                        text = "No paired or discovered Bluetooth devices yet. Grant Bluetooth permissions and tap Scan.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        } else {
            items(state.btDevices, key = { "bt_${it.address}" }) { device ->
                BtDeviceCard(
                    device = device,
                    sinkAvailable = state.capabilities.a2dpSinkProxyBound,
                    onConnect = { onConnectBt(device.address) },
                    onConnectSink = { onConnectBtSink(device.address) }
                )
            }
        }

        item { Spacer(modifier = Modifier.height(16.dp)) }
    }
}

@Composable
private fun WifiClientCard(
    client: WifiReceiverClient,
    onToggleMute: () -> Unit,
    onSetChannel: (ChannelRole?) -> Unit,
    onKick: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        border = BorderStroke(1.dp, if (client.muted) BorderSubtle else AccentGreen.copy(alpha = 0.4f))
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(Icons.Rounded.Smartphone, contentDescription = null, tint = if (client.muted) TextMuted else AccentGreen)
                Column(modifier = Modifier.weight(1f)) {
                    Text(client.name, color = TextPrimary, fontWeight = FontWeight.SemiBold)
                    val transport = if (client.viaMulticast) "multicast" else "unicast"
                    val roleTag = if (client.hostOverridden) "${client.assignedChannel.shortLabel} (host)" else client.assignedChannel.shortLabel
                    Text(
                        "${client.address}:${client.port} • $transport • $roleTag • ${client.packetsSent} pkts",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted
                    )
                }
                IconButton(onClick = onToggleMute) {
                    Icon(
                        imageVector = if (client.muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                        contentDescription = "Mute client",
                        tint = if (client.muted) AccentAmber else AccentCyan
                    )
                }
                IconButton(onClick = onKick) {
                    Icon(Icons.Rounded.Close, contentDescription = "Remove", tint = AccentRed)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (client.hostOverridden) {
                        "Override active (receiver asked: ${client.requestedChannel.shortLabel})"
                    } else {
                        "Speaker Role (requested: ${client.requestedChannel.shortLabel})"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted
                )
                androidx.compose.foundation.layout.Box {
                    TextButton(onClick = { menuExpanded = true }) {
                        Text("Role: ${client.assignedChannel.shortLabel} ▾", color = AccentCyan, fontWeight = FontWeight.SemiBold)
                    }
                    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                        DropdownMenuItem(
                            text = { Text("Auto (Receiver's Choice: ${client.requestedChannel.shortLabel})") },
                            onClick = {
                                menuExpanded = false
                                onSetChannel(null)
                            }
                        )
                        ChannelRole.entries.forEach { role ->
                            DropdownMenuItem(
                                text = { Text("${role.shortLabel} — ${role.label}") },
                                onClick = {
                                    menuExpanded = false
                                    onSetChannel(role)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BtDeviceCard(
    device: BtDeviceInfo,
    sinkAvailable: Boolean,
    onConnect: () -> Unit,
    onConnectSink: () -> Unit
) {
    val icon = when (device.badge) {
        BtProfileBadge.TV_OR_VIDEO -> Icons.Rounded.Tv
        BtProfileBadge.HEADSET, BtProfileBadge.LE_AUDIO -> Icons.Rounded.Headphones
        BtProfileBadge.CLASSIC_AUDIO -> Icons.Rounded.Speaker
        BtProfileBadge.OTHER -> Icons.Rounded.Bluetooth
    }
    val badgeText = when (device.badge) {
        BtProfileBadge.LE_AUDIO -> "LE Audio"
        BtProfileBadge.TV_OR_VIDEO -> "TV/Display"
        BtProfileBadge.HEADSET -> "Headset"
        BtProfileBadge.CLASSIC_AUDIO -> "A2DP"
        BtProfileBadge.OTHER -> "BT"
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        border = BorderStroke(
            1.dp,
            when {
                device.isActiveA2dp -> AccentCyan.copy(alpha = 0.65f)
                device.isConnected -> AccentGreen.copy(alpha = 0.45f)
                else -> BorderSubtle
            }
        )
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = when {
                        device.isActiveA2dp -> AccentCyan
                        device.isConnected -> AccentGreen
                        else -> TextMuted
                    }
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(device.name, color = TextPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Text(
                        text = buildString {
                            append(device.address)
                            if (device.rssi != null) append(" • ${device.rssi} dBm")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted
                    )
                }
                StatusPill(
                    label = when {
                        device.isActiveA2dp -> "Active"
                        device.isConnected -> "Connected"
                        device.isBonded -> badgeText
                        else -> "New"
                    },
                    color = when {
                        device.isActiveA2dp -> AccentCyan
                        device.isConnected -> AccentGreen
                        device.badge == BtProfileBadge.LE_AUDIO -> AccentCyan
                        else -> TextMuted
                    }
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onConnect,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SurfaceElevated,
                        contentColor = AccentCyan
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (device.isBonded) "Connect Audio" else "Pair", maxLines = 1)
                }
                if (device.badge == BtProfileBadge.TV_OR_VIDEO || sinkAvailable) {
                    OutlinedButton(
                        onClick = onConnectSink,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("As TV Sink", maxLines = 1)
                    }
                }
            }
        }
    }
}
