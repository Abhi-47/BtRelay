package com.btrelay.app.model

enum class InputSource(
    val label: String,
    val shortLabel: String,
    val description: String,
    val requiresMicPermission: Boolean = false,
    val requiresMediaProjection: Boolean = false
) {
    WIFI_UDP(
        label = "TV over Wi-Fi (UDP)",
        shortLabel = "Wi-Fi",
        description = "Receive 48 kHz stereo PCM from TV, PC, or sender script on UDP port 5004"
    ),
    PHONE_AUDIO(
        label = "Phone Audio (Internal)",
        shortLabel = "Phone",
        description = "Share this phone's playing audio (YouTube, music, games) to Wi-Fi receivers without a TV",
        requiresMicPermission = true,
        requiresMediaProjection = true
    ),
    USB_OR_MIC(
        label = "USB Audio / Line-In / Mic",
        shortLabel = "USB/Mic",
        description = "Capture from USB-C audio interface, optical-to-USB adapter, or mic",
        requiresMicPermission = true
    ),
    BT_A2DP_SINK(
        label = "Bluetooth A2DP Sink",
        shortLabel = "BT Sink",
        description = "Receive TV Bluetooth directly (requires rooted/custom ROM with A2DP Sink enabled)"
    ),
    TEST_TONE(
        label = "Test Tone (440 Hz)",
        shortLabel = "Test",
        description = "Built-in stereo chime to test Bluetooth and Wi-Fi multi-receiver streaming"
    )
}

enum class LatencyPreset(
    val label: String,
    val frameMs: Int,
    val bufferMultiplier: Int,
    val targetBufferMs: Int = 64
) {
    ULTRA_LOW("Ultra Low (~30 ms)", 10, 2, 32),
    BALANCED("Balanced (~60 ms)", 20, 3, 64),
    STABLE("Stable (~120 ms)", 20, 6, 120)
}

enum class RelayMode {
    IDLE,
    HOST_RELAYING,
    RECEIVER_LISTENING
}

enum class BtProfileBadge {
    CLASSIC_AUDIO,
    LE_AUDIO,
    HEADSET,
    TV_OR_VIDEO,
    OTHER
}

data class BtDeviceInfo(
    val name: String,
    val address: String,
    val isBonded: Boolean,
    val isConnected: Boolean,
    val isActiveA2dp: Boolean,
    val badge: BtProfileBadge,
    val rssi: Int? = null
)

data class WifiReceiverClient(
    val id: String,
    val name: String,
    val address: String,
    val port: Int,
    val lastSeenMs: Long,
    val packetsSent: Long = 0L,
    val muted: Boolean = false,
    val viaMulticast: Boolean = false
)

data class DiscoveredHost(
    val hostName: String,
    val address: String,
    val streamPort: Int,
    val controlPort: Int,
    val inputSource: String,
    val lastSeenMs: Long
)

data class AudioInputDeviceInfo(
    val id: Int,
    val name: String,
    val typeLabel: String,
    val isExternal: Boolean
)

data class SystemCapabilities(
    val apiLevel: Int = 0,
    val deviceModel: String = "",
    val hasRoot: Boolean = false,
    val hasBtPrivileged: Boolean = false,
    val isBluetoothEnabled: Boolean = false,
    val isLeAudioSupported: Boolean = false,
    val isLeBroadcastSourceSupported: Boolean = false,
    val isLeBroadcastAssistSupported: Boolean = false,
    val a2dpSinkProp: String = "unknown",
    val avrcpControllerProp: String = "unknown",
    val avrcpTargetProp: String = "unknown",
    val classOfDeviceProp: String = "unknown",
    val bapBroadcastSourceProp: String = "unknown",
    val bapBroadcastAssistProp: String = "unknown",
    val localBtName: String = "",
    val btScanModeLabel: String = "Unknown",
    val isBtDiscoverable: Boolean = false,
    val canOpenAudioSharingSettings: Boolean = false,
    val canOpenDualAudioSettings: Boolean = false,
    val a2dpSinkProxyBound: Boolean = false,
    val localIpAddress: String = "Unavailable"
)

data class AudioStats(
    val leftLevel: Float = 0f,
    val rightLevel: Float = 0f,
    val packetsIn: Long = 0L,
    val packetsOut: Long = 0L,
    val bitrateKbps: Int = 0,
    val activeInputLabel: String = "Idle",
    val statusMessage: String = "Ready"
)

data class RelayUiState(
    val mode: RelayMode = RelayMode.IDLE,
    val selectedInput: InputSource = InputSource.WIFI_UDP,
    val latencyPreset: LatencyPreset = LatencyPreset.BALANCED,
    val udpInputPort: Int = 5004,
    val localOutputEnabled: Boolean = true,
    val wifiBroadcastEnabled: Boolean = true,
    val multicastEnabled: Boolean = false,
    val gainPercent: Float = 1.0f,
    val isMuted: Boolean = false,
    val selectedAudioInputId: Int? = null,
    val availableAudioInputs: List<AudioInputDeviceInfo> = emptyList(),
    val btDevices: List<BtDeviceInfo> = emptyList(),
    val isScanningBt: Boolean = false,
    val isBtDiscoverable: Boolean = false,
    val wifiClients: List<WifiReceiverClient> = emptyList(),
    val discoveredHosts: List<DiscoveredHost> = emptyList(),
    val receiverTargetIp: String = "",
    val receiverTargetPort: Int = 5005,
    val receiverConnectedHost: String? = null,
    val capabilities: SystemCapabilities = SystemCapabilities(),
    val stats: AudioStats = AudioStats(),
    val lastError: String? = null,
    val infoBanner: String? = null,
    val isBusyRootCommand: Boolean = false,
    val lastRootOutput: String? = null
)
