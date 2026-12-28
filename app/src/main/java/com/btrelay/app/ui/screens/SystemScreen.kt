package com.btrelay.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.btrelay.app.model.RelayUiState
import com.btrelay.app.system.RootShell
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

private data class PendingRootAction(val title: String, val command: String)

@Composable
fun SystemScreen(
    state: RelayUiState,
    onRefreshCaps: () -> Unit,
    onRunRootCommand: (String, String) -> Unit,
    onCopiedNotice: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val caps = state.capabilities
    val clipboard = LocalClipboardManager.current
    var pendingAction by remember { mutableStateOf<PendingRootAction?>(null) }

    val ffmpegCmd = "ffmpeg -f dshow -i audio=\"Stereo Mix\" -ar 48000 -ac 2 -f s16le udp://${caps.localIpAddress.takeIf { it.contains(".") } ?: "<PHONE_IP>"}:${state.udpInputPort}"
    val pySenderCmd = "python tools/tv_sender.py --host ${caps.localIpAddress.takeIf { it.contains(".") } ?: "<PHONE_IP>"} --port ${state.udpInputPort}"

    pendingAction?.let { action ->
        AlertDialog(
            onDismissRequest = { pendingAction = null },
            title = { Text("Run Root Command?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(action.title, color = TextPrimary)
                    Text(
                        text = action.command,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = AccentAmber
                    )
                    Text(
                        text = "Toggle Bluetooth OFF/ON after changing profile properties. Some stock ROMs reset non-persistent properties on reboot.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onRunRootCommand(action.command, action.title)
                        pendingAction = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AccentAmber)
                ) {
                    Text("Run as Root")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingAction = null }) { Text("Cancel") }
            }
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            SectionHeader(title = "Device Capabilities", subtitle = "${caps.deviceModel} • API ${caps.apiLevel}")
            IconButton(onClick = onRefreshCaps) {
                Icon(Icons.Rounded.Refresh, contentDescription = "Refresh", tint = AccentCyan)
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = SurfaceDark),
            border = BorderStroke(1.dp, BorderSubtle)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CapRow("Local Wi-Fi IP", caps.localIpAddress, caps.localIpAddress.contains("."))
                CapRow("Root Access (su)", if (caps.hasRoot) "Available" else "Not detected", caps.hasRoot)
                CapRow("BLUETOOTH_PRIVILEGED", if (caps.hasBtPrivileged) "Granted (priv-app)" else "Standard app", caps.hasBtPrivileged)
                CapRow("LE Audio Unicast", if (caps.isLeAudioSupported) "Supported" else "No", caps.isLeAudioSupported)
                CapRow("Auracast Broadcast Source", if (caps.isLeBroadcastSourceSupported) "Supported" else "No", caps.isLeBroadcastSourceSupported)
                CapRow("Auracast Assistant", if (caps.isLeBroadcastAssistSupported) "Supported" else "No", caps.isLeBroadcastAssistSupported)
                CapRow("Audio Sharing Settings", if (caps.canOpenAudioSharingSettings) "Present" else "Not found", caps.canOpenAudioSharingSettings)
                CapRow("Samsung Dual Audio", if (caps.canOpenDualAudioSettings) "Present" else "Not found", caps.canOpenDualAudioSettings)
                CapRow("A2DP Sink Proxy", if (caps.a2dpSinkProxyBound) "Bound" else "Unavailable", caps.a2dpSinkProxyBound)
                if (caps.localBtName.isNotBlank()) {
                    CapRow("BT Device Name", caps.localBtName, true)
                }
                CapRow("BT Visibility", caps.btScanModeLabel, caps.isBtDiscoverable)
                CapRow("prop: a2dp.sink", caps.a2dpSinkProp, caps.a2dpSinkProp == "true")
                CapRow("prop: class_of_device", caps.classOfDeviceProp, caps.classOfDeviceProp != "unset" && caps.classOfDeviceProp != "unknown")
                CapRow("prop: bap.broadcast.source", caps.bapBroadcastSourceProp, caps.bapBroadcastSourceProp == "true")
            }
        }

        // Root / Custom ROM tools
        SectionHeader(
            title = "Root / Custom ROM Bluetooth Tools",
            subtitle = "Toggle AOSP Bluetooth profile properties (requires root)"
        )
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = SurfaceDark),
            border = BorderStroke(1.dp, AccentAmber.copy(alpha = 0.35f))
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.Security, contentDescription = null, tint = AccentAmber, modifier = Modifier.size(18.dp))
                    Text(
                        text = if (caps.hasRoot) "Root detected — run only if you understand your ROM's BT stack." else "No root detected — copy commands for ADB/Magisk/custom ROM.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted
                    )
                }

                Button(
                    onClick = {
                        pendingAction = PendingRootAction(
                            title = "TV Sink Mode (AOSP/non-Oplus ROMs only — crashes Oplus/OnePlus libbluetooth_jni.so)",
                            command = RootShell.buildEnableTvSinkOnlyCommand()
                        )
                    },
                    enabled = caps.hasRoot && !state.isBusyRootCommand,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = SurfaceElevated, contentColor = AccentCyan)
                ) {
                    Text("TV Sink Mode (Receive BT from TV)")
                }

                Button(
                    onClick = {
                        pendingAction = PendingRootAction(
                            title = "Restore Normal Phone Mode (fixes BT headphone video freeze)",
                            command = RootShell.buildRestoreNormalBtModeCommand()
                        )
                    },
                    enabled = caps.hasRoot && !state.isBusyRootCommand,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = SurfaceElevated, contentColor = AccentGreen)
                ) {
                    Text("Normal Phone Mode (Restore Stock BT)")
                }

                OutlinedButton(
                    onClick = {
                        pendingAction = PendingRootAction(
                            title = "Dual Sink + Source (experimental — may freeze videos on Qualcomm A2DP offload)",
                            command = RootShell.buildEnableA2dpSinkCommand()
                        )
                    },
                    enabled = caps.hasRoot && !state.isBusyRootCommand,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("Dual Mode: Sink + Source (Experimental)")
                }

                Button(
                    onClick = {
                        pendingAction = PendingRootAction(
                            title = "Enable LE Audio / Auracast Broadcast",
                            command = RootShell.buildEnableAuracastCommand()
                        )
                    },
                    enabled = caps.hasRoot && !state.isBusyRootCommand,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = SurfaceElevated, contentColor = AccentCyan)
                ) {
                    Text("Enable Auracast Broadcast Props (Root)")
                }

                OutlinedButton(
                    onClick = {
                        if (caps.hasRoot) {
                            onRunRootCommand(RootShell.buildDumpBluetoothPropsCommand(), "Inspect BT props")
                        } else {
                            clipboard.setText(AnnotatedString("adb shell \"${RootShell.buildDumpBluetoothPropsCommand()}\""))
                            onCopiedNotice("Copied ADB command to inspect Bluetooth properties.")
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    if (state.isBusyRootCommand) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(8.dp))
                    } else {
                        Icon(Icons.Rounded.Terminal, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text(if (caps.hasRoot) "Dump Bluetooth Profile Props" else "Copy ADB Inspect Command")
                }

                state.lastRootOutput?.let { out ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(SurfaceElevated)
                            .padding(10.dp)
                    ) {
                        Text(
                            text = out,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = TextPrimary
                        )
                    }
                }
            }
        }

        // TV / PC Wi-Fi sender helper commands
        SectionHeader(
            title = "TV / PC Wi-Fi Audio Sender",
            subtitle = "Stream system audio from a TV box, PC, or Linux host to this phone"
        )
        CommandCopyCard(
            title = "FFmpeg Raw PCM Stream (Windows/Linux/TV Box)",
            command = ffmpegCmd,
            onCopy = {
                clipboard.setText(AnnotatedString(ffmpegCmd))
                onCopiedNotice("Copied ffmpeg command.")
            }
        )
        CommandCopyCard(
            title = "Included Python Helper (tools/tv_sender.py)",
            command = pySenderCmd,
            onCopy = {
                clipboard.setText(AnnotatedString(pySenderCmd))
                onCopiedNotice("Copied Python sender command.")
            }
        )

        Spacer(modifier = Modifier.height(12.dp))
    }
}

@Composable
private fun CapRow(label: String, value: String, positive: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = TextMuted)
        StatusPill(label = value, color = if (positive) AccentGreen else AccentRed.copy(alpha = 0.85f))
    }
}

@Composable
private fun CommandCopyCard(title: String, command: String, onCopy: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        border = BorderStroke(1.dp, BorderSubtle)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(title, style = MaterialTheme.typography.labelMedium, color = TextPrimary, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                IconButton(onClick = onCopy) {
                    Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy", tint = AccentCyan, modifier = Modifier.size(18.dp))
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(SurfaceElevated)
                    .padding(10.dp)
            ) {
                Text(command, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = AccentCyan)
            }
        }
    }
}
