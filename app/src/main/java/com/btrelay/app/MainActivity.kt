package com.btrelay.app

import android.Manifest
import android.content.Context
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.btrelay.app.model.RelayMode
import com.btrelay.app.ui.components.StatusPill
import com.btrelay.app.ui.screens.DevicesScreen
import com.btrelay.app.ui.screens.ReceiverScreen
import com.btrelay.app.ui.screens.RelayScreen
import com.btrelay.app.ui.screens.SystemScreen
import com.btrelay.app.ui.theme.AccentCyan
import com.btrelay.app.ui.theme.AccentGreen
import com.btrelay.app.ui.theme.BgDark
import com.btrelay.app.ui.theme.BtRelayTheme
import com.btrelay.app.ui.theme.SurfaceDark
import com.btrelay.app.ui.theme.TextMuted
import com.btrelay.app.ui.theme.TextPrimary

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val controller = (application as BtRelayApp).controller

        setContent {
            BtRelayTheme {
                BtRelayRoot(controller = controller)
            }
        }
    }
}

private data class NavTab(val label: String, val icon: ImageVector)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BtRelayRoot(controller: RelayController) {
    val state by controller.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }

    val projectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        controller.onMediaProjectionPermissionResult(result.resultCode, result.data)
    }

    LaunchedEffect(controller) {
        controller.projectionRequests.collect {
            val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            if (mpm != null) {
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
            } else {
                controller.onMediaProjectionPermissionResult(0, null)
            }
        }
    }

    val requiredPermissions = remember {
        buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
    }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        controller.onPermissionsUpdated()
    }

    LaunchedEffect(Unit) {
        permLauncher.launch(requiredPermissions)
    }

    LaunchedEffect(state.lastError) {
        state.lastError?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            controller.clearError()
        }
    }

    LaunchedEffect(state.infoBanner) {
        state.infoBanner?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            controller.clearInfo()
        }
    }

    val tabs = remember {
        listOf(
            NavTab("Relay", Icons.Rounded.GraphicEq),
            NavTab("Devices", Icons.Rounded.Bluetooth),
            NavTab("Receiver", Icons.Rounded.Headphones),
            NavTab("System", Icons.Rounded.Settings)
        )
    }

    Scaffold(
        containerColor = BgDark,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = BgDark,
                    titleContentColor = TextPrimary
                ),
                title = {
                    Text(text = "BtRelay", fontWeight = FontWeight.Bold)
                },
                actions = {
                    Box(modifier = Modifier.padding(end = 12.dp)) {
                        StatusPill(
                            label = when (state.mode) {
                                RelayMode.HOST_RELAYING -> "HOST LIVE"
                                RelayMode.RECEIVER_LISTENING -> "RX LIVE"
                                RelayMode.IDLE -> "IDLE"
                            },
                            color = when (state.mode) {
                                RelayMode.HOST_RELAYING -> AccentCyan
                                RelayMode.RECEIVER_LISTENING -> AccentGreen
                                RelayMode.IDLE -> TextMuted
                            }
                        )
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar(containerColor = SurfaceDark) {
                tabs.forEachIndexed { index, tab ->
                    NavigationBarItem(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = AccentCyan,
                            selectedTextColor = AccentCyan,
                            unselectedIconColor = TextMuted,
                            unselectedTextColor = TextMuted,
                            indicatorColor = AccentCyan.copy(alpha = 0.14f)
                        )
                    )
                }
            }
        }
    ) { innerPadding ->
        val contentModifier = Modifier.padding(innerPadding)
        when (selectedTab) {
            0 -> RelayScreen(
                state = state,
                onSelectInput = controller::selectInput,
                onSelectLatency = controller::selectLatency,
                onSelectStreamQuality = controller::selectStreamQuality,
                onSelectSurroundMode = controller::selectSurroundMode,
                onSelectHostLocalChannel = controller::selectHostLocalChannel,
                onSelectAudioInput = controller::selectAudioInputDevice,
                onUdpPortChange = controller::setUdpInputPort,
                onToggleLocalOutput = controller::setLocalOutputEnabled,
                onToggleWifiBroadcast = controller::setWifiBroadcastEnabled,
                onToggleMulticast = controller::setMulticastEnabled,
                onProjectorPauseToggle = controller::setProjectorPaused,
                onProjectorMuteToggle = controller::setProjectorMuted,
                onGainChange = controller::setGain,
                onToggleMute = controller::toggleMute,
                onStartRelay = controller::startHostRelay,
                onStopAll = { controller.stopAll() },
                onOpenAudioSharing = controller::openAudioSharingSettings,
                onMakeDiscoverable = { controller.makeBtDiscoverable() },
                modifier = contentModifier
            )
            1 -> DevicesScreen(
                state = state,
                onStartScan = controller::startBtScan,
                onStopScan = controller::stopBtScan,
                onRefresh = controller::refreshBtDevices,
                onMakeDiscoverable = { controller.makeBtDiscoverable() },
                onConnectBt = controller::connectBtDevice,
                onConnectBtSink = controller::connectBtA2dpSink,
                onOpenBtSettings = controller::openBluetoothSettings,
                onOpenAudioSharing = controller::openAudioSharingSettings,
                onOpenDualAudio = controller::openDualAudioSettings,
                onToggleClientMute = controller::setClientMuted,
                onSetClientChannel = controller::setClientChannelOverride,
                onKickClient = controller::kickClient,
                modifier = contentModifier
            )
            2 -> ReceiverScreen(
                state = state,
                onTargetIpChange = controller::updateReceiverTargetIp,
                onSelectChannelRole = controller::selectReceiverChannelRole,
                onConnectHost = controller::connectAsReceiver,
                onConnectManual = { controller.connectAsReceiver(state.receiverTargetIp) },
                onDisconnect = { controller.stopAll() },
                modifier = contentModifier
            )
            3 -> SystemScreen(
                state = state,
                onRefreshCaps = controller::refreshCapabilities,
                onRunRootCommand = controller::runRootCommand,
                onCopiedNotice = controller::showInfo,
                modifier = contentModifier
            )
        }
    }
}
