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
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.GraphicEq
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
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.btrelay.app.model.ChannelRole
import com.btrelay.app.model.InputSource
import com.btrelay.app.model.LatencyPreset
import com.btrelay.app.model.RelayMode
import com.btrelay.app.model.RelayUiState
import com.btrelay.app.model.StreamQuality
import com.btrelay.app.model.SurroundMode
import com.btrelay.app.ui.components.SectionHeader
import com.btrelay.app.ui.components.SignalPipelineCard
import com.btrelay.app.ui.components.StatusPill
import com.btrelay.app.ui.components.StereoLevelMeter
import com.btrelay.app.ui.components.SurroundLevelMeter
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
fun RelayScreen(
    state: RelayUiState,
    onSelectInput: (InputSource) -> Unit,
    onSelectLatency: (LatencyPreset) -> Unit,
    onSelectStreamQuality: (StreamQuality) -> Unit,
    onSelectSurroundMode: (SurroundMode) -> Unit,
    onSelectHostLocalChannel: (ChannelRole) -> Unit,
    onSelectAudioInput: (Int) -> Unit,
    onUdpPortChange: (String) -> Unit,
    onToggleLocalOutput: (Boolean) -> Unit,
    onToggleWifiBroadcast: (Boolean) -> Unit,
    onToggleMulticast: (Boolean) -> Unit,
    onProjectorPauseToggle: (Boolean) -> Unit,
    onProjectorMuteToggle: (Boolean) -> Unit,
    onGainChange: (Float) -> Unit,
    onToggleMute: () -> Unit,
    onStartRelay: () -> Unit,
    onStopAll: () -> Unit,
    onOpenAudioSharing: () -> Unit,
    onMakeDiscoverable: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isRelaying = state.mode == RelayMode.HOST_RELAYING
    val localBtConnected = if (state.localOutputEnabled) state.btDevices.count { it.isConnected } else 0
    val wifiActive = if (state.wifiBroadcastEnabled) state.wifiClients.count { !it.muted } else 0
    val totalOutputs = localBtConnected + wifiActive

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        SignalPipelineCard(
            inputLabel = state.selectedInput.shortLabel,
            isActive = isRelaying,
            connectedOutputsCount = totalOutputs,
            statusText = state.stats.statusMessage
        )

        state.projectorStatus?.let { proj ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                border = BorderStroke(1.dp, AccentGreen.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Projector Connected (${proj.address})",
                            style = MaterialTheme.typography.titleSmall,
                            color = TextPrimary,
                            fontWeight = FontWeight.Bold
                        )
                        StatusPill(
                            label = if (proj.paused) "Speaker" else "Streaming",
                            color = if (proj.paused) AccentAmber else AccentGreen
                        )
                    }
                    Text(
                        text = "${proj.modeLabel} • ${proj.sampleRate / 1000} kHz • ${proj.kbps} kbps • ${proj.packetsOut} tx",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { onProjectorPauseToggle(!proj.paused) },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (proj.paused) AccentCyan else SurfaceElevated,
                                contentColor = if (proj.paused) SurfaceDark else AccentAmber
                            )
                        ) {
                            Text(if (proj.paused) "Stream to Host" else "Use Projector Speaker", maxLines = 1)
                        }
                        Button(
                            onClick = { onProjectorMuteToggle(!proj.muted) },
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (proj.muted) AccentRed else SurfaceElevated,
                                contentColor = if (proj.muted) TextPrimary else AccentCyan
                            )
                        ) {
                            Text(if (proj.muted) "Unmute" else "Mute", maxLines = 1)
                        }
                    }
                }
            }
        }

        // Primary Start / Stop CTA + Live VU Meter
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = SurfaceDark),
            border = BorderStroke(1.dp, BorderSubtle)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.GraphicEq, contentDescription = null, tint = AccentCyan, modifier = Modifier.size(18.dp))
                        Text("Live Audio Monitor", style = MaterialTheme.typography.titleSmall, color = TextPrimary, fontWeight = FontWeight.SemiBold)
                    }
                    Text(
                        text = if (state.stats.packetsOut > 0L) {
                            "${state.stats.bitrateKbps} kbps • ${state.stats.packetsOut} tx"
                        } else if (state.stats.packetsIn > 0L) {
                            "${state.stats.bitrateKbps} kbps • ${state.stats.packetsIn} rx"
                        } else {
                            "${state.stats.bitrateKbps} kbps • 0 rx"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = TextMuted
                    )
                }

                StereoLevelMeter(
                    left = state.stats.leftLevel,
                    right = state.stats.rightLevel,
                    isMuted = state.isMuted
                )

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IconButton(onClick = onToggleMute) {
                        Icon(
                            imageVector = if (state.isMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                            contentDescription = "Mute",
                            tint = if (state.isMuted) AccentRed else TextPrimary
                        )
                    }
                    Slider(
                        value = state.gainPercent,
                        onValueChange = onGainChange,
                        valueRange = 0f..2f,
                        modifier = Modifier.weight(1f),
                        colors = SliderDefaults.colors(
                            thumbColor = AccentCyan,
                            activeTrackColor = AccentCyan,
                            inactiveTrackColor = SurfaceElevated
                        )
                    )
                    Text(
                        text = "${(state.gainPercent * 100).toInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = TextPrimary,
                        modifier = Modifier.width(44.dp)
                    )
                }

                Button(
                    onClick = if (isRelaying) { { onStopAll() } } else onStartRelay,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isRelaying) AccentRed else AccentCyan
                    )
                ) {
                    Icon(
                        imageVector = if (isRelaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (isRelaying) "Stop Audio Relay" else "Start Relaying Audio",
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // Input source selector
        SectionHeader(
            title = "1. TV / Audio Input Source",
            subtitle = state.selectedInput.description
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            InputSource.entries.forEach { src ->
                FilterChip(
                    selected = state.selectedInput == src,
                    onClick = { onSelectInput(src) },
                    label = { Text(src.shortLabel, fontWeight = FontWeight.Medium) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = AccentCyan.copy(alpha = 0.2f),
                        selectedLabelColor = AccentCyan
                    )
                )
            }
        }

        when (state.selectedInput) {
            InputSource.WIFI_UDP -> {
                var portText by remember(state.udpInputPort) { mutableStateOf(state.udpInputPort.toString()) }
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                    border = BorderStroke(1.dp, BorderSubtle)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Host IP: ${state.capabilities.localIpAddress}  •  UDP Port: ${state.udpInputPort}",
                            style = MaterialTheme.typography.bodySmall,
                            color = AccentCyan,
                            fontWeight = FontWeight.SemiBold
                        )
                        OutlinedTextField(
                            value = portText,
                            onValueChange = {
                                portText = it.filter(Char::isDigit).take(5)
                                onUdpPortChange(portText)
                            },
                            label = { Text("UDP Input Port") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = "Accepts raw 48 kHz 16-bit stereo PCM or BTR1 packets. Copy the TV/PC sender command from the System tab.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMuted
                        )
                    }
                }
            }

            InputSource.USB_OR_MIC -> {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                    border = BorderStroke(1.dp, BorderSubtle)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Select Capture Device", style = MaterialTheme.typography.labelLarge, color = TextPrimary)
                        if (state.availableAudioInputs.isEmpty()) {
                            Text("No audio input devices found yet.", color = TextMuted, style = MaterialTheme.typography.bodySmall)
                        } else {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                state.availableAudioInputs.forEach { dev ->
                                    FilterChip(
                                        selected = state.selectedAudioInputId == dev.id,
                                        onClick = { onSelectAudioInput(dev.id) },
                                        label = { Text("${dev.name} (${dev.typeLabel})") }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            InputSource.PHONE_AUDIO -> {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                    border = BorderStroke(1.dp, AccentCyan.copy(alpha = 0.45f))
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Share This Phone's Audio (No TV Needed)",
                            style = MaterialTheme.typography.labelLarge,
                            color = AccentCyan,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Captures playing media, browser, VLC, and game audio directly from this phone and relays it to all connected Wi-Fi receivers. " +
                                "Local BtRelay playback is bypassed automatically so your phone's paired Bluetooth headset does not double-play. " +
                                "Note: DRM-protected apps (e.g., Netflix) may output silence per Android policy.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMuted
                        )
                    }
                }
            }

            InputSource.BT_A2DP_SINK -> {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                    border = BorderStroke(1.dp, AccentAmber.copy(alpha = 0.5f))
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = if (state.capabilities.a2dpSinkProxyBound) "A2DP Sink Profile Active" else "A2DP Sink Disabled on Current ROM",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (state.capabilities.a2dpSinkProxyBound) AccentCyan else AccentAmber,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "a2dp.sink = ${state.capabilities.a2dpSinkProp} • class_of_device = ${state.capabilities.classOfDeviceProp}. " +
                                "Tap 'Make Visible to TV' below before pairing on your TV/projector. " +
                                "To show as Headphones (not a car/phone), enable A2DP Sink + Headphones CoD (36,4,24) in System tab, reboot, then forget & re-pair.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMuted
                        )
                        Button(
                            onClick = onMakeDiscoverable,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SurfaceElevated,
                                contentColor = AccentCyan
                            )
                        ) {
                            Icon(Icons.Rounded.Bluetooth, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (state.isBtDiscoverable) "Visible to TV (Discoverable)" else "Make Visible to TV (5 min)")
                        }
                    }
                }
            }

            InputSource.TEST_TONE -> Unit
        }

        // Surround splitter (5.1 / 7.1)
        SectionHeader(
            title = "2. Surround Splitter (5.1 / 7.1)",
            subtitle = state.surroundMode.description
        )
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = SurfaceDark),
            border = BorderStroke(
                1.dp,
                if (state.surroundMode != SurroundMode.STEREO) AccentGreen.copy(alpha = 0.45f) else BorderSubtle
            )
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Channel Split Mode",
                        style = MaterialTheme.typography.labelLarge,
                        color = TextPrimary,
                        fontWeight = FontWeight.SemiBold
                    )
                    StatusPill(
                        label = state.surroundMode.shortLabel,
                        color = if (state.surroundMode != SurroundMode.STEREO) AccentGreen else TextMuted
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SurroundMode.entries.forEach { mode ->
                        FilterChip(
                            selected = state.surroundMode == mode,
                            onClick = { onSelectSurroundMode(mode) },
                            label = { Text(mode.label, fontWeight = FontWeight.Medium) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = AccentGreen.copy(alpha = 0.2f),
                                selectedLabelColor = AccentGreen
                            )
                        )
                    }
                }
                if (state.surroundMode != SurroundMode.STEREO) {
                    SurroundLevelMeter(
                        levels = if (isRelaying) state.stats.surroundLevels else emptyList(),
                        mode = state.surroundMode,
                        isMuted = state.isMuted
                    )
                    Text(
                        text = if (state.surroundMode == SurroundMode.SUBWOOFER_ONLY) {
                            "Subwoofer Only active: Host and all receivers play pure 120 Hz low-pass bass (LFE) with soft-limiter protection."
                        } else {
                            "Projector sends full stereo over Wi-Fi; this Host splits it into virtual ${state.surroundMode.shortLabel}. " +
                                "Each receiver (and this Host below) picks its own speaker channel."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted
                    )
                }
            }
        }

        // Output routing switches
        SectionHeader(
            title = "3. Output Routing (Multi-Device)",
            subtitle = "Stream simultaneously to local Bluetooth & unlimited Wi-Fi companion phones"
        )
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = SurfaceDark),
            border = BorderStroke(1.dp, BorderSubtle)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ToggleRow(
                    icon = Icons.Rounded.Bluetooth,
                    title = "Local Bluetooth Output (Host as Receiver)",
                    subtitle = "Plays chosen channel to this Host's speaker or paired Bluetooth headset",
                    checked = state.localOutputEnabled,
                    onCheckedChange = onToggleLocalOutput
                )
                if (state.localOutputEnabled) {
                    val hostRoles = ChannelRole.availableFor(state.surroundMode)
                    val resolvedHostRole = state.hostLocalChannel.resolveFor(state.surroundMode)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Host Plays: ${resolvedHostRole.label}",
                                style = MaterialTheme.typography.labelMedium,
                                color = AccentCyan,
                                fontWeight = FontWeight.SemiBold
                            )
                            StatusPill(label = resolvedHostRole.shortLabel, color = AccentCyan)
                        }
                        if (hostRoles.size > 1) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                hostRoles.forEach { role ->
                                    FilterChip(
                                        selected = state.hostLocalChannel == role,
                                        onClick = { onSelectHostLocalChannel(role) },
                                        label = { Text(role.shortLabel) },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = AccentCyan.copy(alpha = 0.2f),
                                            selectedLabelColor = AccentCyan
                                        )
                                    )
                                }
                            }
                        } else if (state.surroundMode == SurroundMode.STEREO) {
                            Text(
                                text = "Switch Surround Splitter to 2.1, 5.1, 7.1, or Subwoofer Only to pick a specific channel for this Host.",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextMuted
                            )
                        }
                        if (state.selectedInput == InputSource.PHONE_AUDIO) {
                            Text(
                                text = "Note: Local output is bypassed in Phone Audio capture mode to avoid double-playing your headset.",
                                style = MaterialTheme.typography.bodySmall,
                                color = AccentAmber
                            )
                        }
                    }
                }
                ToggleRow(
                    icon = Icons.Rounded.Wifi,
                    title = "Wi-Fi Multi-Receiver Broadcast",
                    subtitle = "Broadcasts to ${state.wifiClients.size} connected BtRelay receiver phone(s)",
                    checked = state.wifiBroadcastEnabled,
                    onCheckedChange = onToggleWifiBroadcast
                )
                if (state.wifiBroadcastEnabled) {
                    ToggleRow(
                        icon = Icons.Rounded.GraphicEq,
                        title = "LAN Multicast (239.255.42.99:5005)",
                        subtitle = "Off by default (Unicast is faster & more stable on Wi-Fi/hotspots). Enable only for 5+ receivers.",
                        checked = state.multicastEnabled,
                        onCheckedChange = onToggleMulticast
                    )
                }
                Button(
                    onClick = onOpenAudioSharing,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SurfaceElevated,
                        contentColor = AccentCyan
                    )
                ) {
                    Icon(Icons.Rounded.Bluetooth, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Open Auracast / Audio Sharing Settings")
                }
            }
        }

        // Stream bitrate / quality preset (fixes clipping on older devices / hotspots)
        SectionHeader(
            title = "Stream Bitrate / Quality",
            subtitle = "Lower bitrate stops audio clipping & dropouts on older phones or hotspots (mono roles auto-halve bitrate)"
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StreamQuality.entries.forEach { quality ->
                FilterChip(
                    selected = state.streamQuality == quality,
                    onClick = { onSelectStreamQuality(quality) },
                    label = { Text(quality.label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = AccentGreen.copy(alpha = 0.2f),
                        selectedLabelColor = AccentGreen
                    )
                )
            }
        }

        // Latency preset
        SectionHeader(title = "Buffer Latency")
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LatencyPreset.entries.forEach { preset ->
                FilterChip(
                    selected = state.latencyPreset == preset,
                    onClick = { onSelectLatency(preset) },
                    label = { Text(preset.label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = AccentCyan.copy(alpha = 0.2f),
                        selectedLabelColor = AccentCyan
                    )
                )
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
    }
}

@Composable
private fun ToggleRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(icon, contentDescription = null, tint = if (checked) AccentCyan else TextMuted, modifier = Modifier.size(20.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = TextPrimary, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = TextMuted)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
