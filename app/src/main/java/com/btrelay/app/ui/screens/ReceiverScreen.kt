package com.btrelay.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.btrelay.app.model.ChannelRole
import com.btrelay.app.model.DiscoveredHost
import com.btrelay.app.model.RelayMode
import com.btrelay.app.model.RelayUiState
import com.btrelay.app.model.SurroundMode
import com.btrelay.app.ui.components.SectionHeader
import com.btrelay.app.ui.components.StatusPill
import com.btrelay.app.ui.components.StereoLevelMeter
import com.btrelay.app.ui.theme.AccentCyan
import com.btrelay.app.ui.theme.AccentGreen
import com.btrelay.app.ui.theme.AccentRed
import com.btrelay.app.ui.theme.BorderSubtle
import com.btrelay.app.ui.theme.SurfaceDark
import com.btrelay.app.ui.theme.SurfaceElevated
import com.btrelay.app.ui.theme.TextMuted
import com.btrelay.app.ui.theme.TextPrimary

@Composable
fun ReceiverScreen(
    state: RelayUiState,
    onTargetIpChange: (String) -> Unit,
    onSelectChannelRole: (ChannelRole) -> Unit,
    onConnectHost: (String, Int, Int) -> Unit,
    onConnectManual: () -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isReceiving = state.mode == RelayMode.RECEIVER_LISTENING

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = SurfaceDark),
            border = BorderStroke(1.dp, if (isReceiving) AccentGreen.copy(alpha = 0.55f) else BorderSubtle)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Headphones, contentDescription = null, tint = if (isReceiving) AccentGreen else AccentCyan)
                        Text("Companion Receiver Mode", style = MaterialTheme.typography.titleSmall, color = TextPrimary, fontWeight = FontWeight.Bold)
                    }
                    StatusPill(
                        label = if (isReceiving) "Live" else "Idle",
                        color = if (isReceiving) AccentGreen else TextMuted
                    )
                }
                Text(
                    text = "Use a second phone/tablet as a wireless Bluetooth receiver. " +
                        "Audio from the Host phone plays directly to this phone's paired Bluetooth headphones or speaker.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted
                )

                StereoLevelMeter(
                    left = if (isReceiving) state.stats.leftLevel else 0f,
                    right = if (isReceiving) state.stats.rightLevel else 0f,
                    isMuted = state.isMuted
                )

                if (isReceiving) {
                    Text(
                        text = "${state.stats.statusMessage}  •  ${state.stats.bitrateKbps} kbps",
                        style = MaterialTheme.typography.labelSmall,
                        color = AccentGreen
                    )
                    Button(
                        onClick = onDisconnect,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AccentRed)
                    ) {
                        Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Disconnect Receiver", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        SectionHeader(
            title = "Speaker Channel Role",
            subtitle = "Pick which 5.1 / 7.1 channel this device should play"
        )
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = SurfaceDark),
            border = BorderStroke(
                1.dp,
                if (state.receiverChannelRole != ChannelRole.FULL_STEREO) AccentCyan.copy(alpha = 0.45f) else BorderSubtle
            )
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val hostMode = state.receiverHostSurroundMode
                val activeRole = if (isReceiving) state.stats.activeChannelRole else state.receiverChannelRole
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isReceiving) "Playing: ${activeRole.label}" else "Selected: ${state.receiverChannelRole.label}",
                        style = MaterialTheme.typography.labelLarge,
                        color = TextPrimary,
                        fontWeight = FontWeight.SemiBold
                    )
                    StatusPill(
                        label = hostMode?.shortLabel?.let { "Host $it" } ?: activeRole.shortLabel,
                        color = if (hostMode != null && hostMode != SurroundMode.STEREO) AccentGreen else AccentCyan
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ChannelRole.entries.forEach { role ->
                        FilterChip(
                            selected = state.receiverChannelRole == role,
                            onClick = { onSelectChannelRole(role) },
                            label = { Text(role.shortLabel, fontWeight = FontWeight.Medium) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = AccentCyan.copy(alpha = 0.22f),
                                selectedLabelColor = AccentCyan
                            )
                        )
                    }
                }
                val note = when {
                    isReceiving && hostMode == SurroundMode.SUBWOOFER_ONLY ->
                        "Host is in Subwoofer Only mode — playing pure 120 Hz bass (LFE)."
                    isReceiving && hostMode == SurroundMode.STEREO && state.receiverChannelRole != ChannelRole.FULL_STEREO ->
                        "Host is currently in Stereo (2.0). Switch the Host to 2.1, 5.1, 7.1, or Subwoofer Only to split channels."
                    isReceiving && hostMode == SurroundMode.SURROUND_2_1 && state.receiverChannelRole !in ChannelRole.availableFor(SurroundMode.SURROUND_2_1) ->
                        "Host is in 2.1 mode — playing ${activeRole.label}. Switch Host to 5.1 or 7.1 for surround/center channels."
                    isReceiving && hostMode == SurroundMode.SURROUND_5_1 && state.receiverChannelRole.requires7_1 ->
                        "Host is in 5.1 mode — playing ${activeRole.label}. Switch Host to 7.1 for discrete rear channels."
                    isReceiving && state.stats.activeChannelRole != state.receiverChannelRole && hostMode != SurroundMode.STEREO ->
                        "Host assigned ${state.stats.activeChannelRole.label} to this device."
                    else ->
                        "Mono roles (FL, FR, C, LFE, SL, SR, RL, RR) play on both left/right speakers so any phone or Bluetooth speaker works as a surround node."
                }
                Text(text = note, style = MaterialTheme.typography.bodySmall, color = TextMuted)
            }
        }

        SectionHeader(
            title = "Discovered Hosts on Wi-Fi (${state.discoveredHosts.size})",
            subtitle = "Start Host Relay on the main phone to see it appear here automatically"
        )

        if (state.discoveredHosts.isEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                Text(
                    text = "Listening for BtRelay host beacons on UDP port 5007...\nMake sure both phones are on the same Wi-Fi network.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                    modifier = Modifier.padding(14.dp)
                )
            }
        } else {
            state.discoveredHosts.forEach { host ->
                HostCard(
                    host = host,
                    isConnected = isReceiving && state.receiverConnectedHost == host.address,
                    onConnect = { onConnectHost(host.address, host.streamPort, host.controlPort) }
                )
            }
        }

        SectionHeader(title = "Manual Host Connection")
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = SurfaceDark),
            border = BorderStroke(1.dp, BorderSubtle)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = state.receiverTargetIp,
                    onValueChange = onTargetIpChange,
                    label = { Text("Host Phone IP (e.g. 192.168.1.42)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = onConnectManual,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentCyan)
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Connect to Host", fontWeight = FontWeight.Bold)
                }
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
    }
}

@Composable
private fun HostCard(
    host: DiscoveredHost,
    isConnected: Boolean,
    onConnect: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        border = BorderStroke(1.dp, if (isConnected) AccentGreen.copy(alpha = 0.55f) else AccentCyan.copy(alpha = 0.3f))
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(Icons.Rounded.Wifi, contentDescription = null, tint = if (isConnected) AccentGreen else AccentCyan)
            Column(modifier = Modifier.weight(1f)) {
                Text(host.hostName, color = TextPrimary, fontWeight = FontWeight.SemiBold)
                Text("${host.address}:${host.streamPort} • ${host.inputSource} • ${host.surroundMode.shortLabel}", style = MaterialTheme.typography.bodySmall, color = TextMuted)
            }
            Button(
                onClick = onConnect,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isConnected) SurfaceElevated else AccentCyan,
                    contentColor = if (isConnected) AccentGreen else SurfaceDark
                )
            ) {
                Text(if (isConnected) "Active" else "Join")
            }
        }
    }
}
