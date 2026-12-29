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

enum class SurroundMode(
    val code: String,
    val label: String,
    val shortLabel: String,
    val description: String
) {
    STEREO(
        code = "2.0",
        label = "Stereo (2.0)",
        shortLabel = "2.0",
        description = "No surround splitting. Every device receives full stereo unless switched to 2.1, 5.1, 7.1, or Sub."
    ),
    SURROUND_2_1(
        code = "2.1",
        label = "Stereo + Sub (2.1)",
        shortLabel = "2.1",
        description = "Splits audio into Front Left (FL), Front Right (FR), and 120 Hz Subwoofer (LFE)."
    ),
    SURROUND_5_1(
        code = "5.1",
        label = "Virtual 5.1",
        shortLabel = "5.1",
        description = "Host splits full stereo into FL, FR, Center (dialogue), LFE (bass), SL, and SR."
    ),
    SURROUND_7_1(
        code = "7.1",
        label = "Virtual 7.1",
        shortLabel = "7.1",
        description = "Host splits full stereo into FL, FR, Center, LFE (bass), SL, SR, RL, and RR."
    ),
    SUBWOOFER_ONLY(
        code = "SUB",
        label = "Subwoofer Only",
        shortLabel = "Sub",
        description = "Pure 120 Hz low-pass bass-only mode — turns every device into a wireless subwoofer."
    );

    companion object {
        fun fromCode(code: String?): SurroundMode {
            val normalized = code?.trim()
            return entries.firstOrNull { it.code.equals(normalized, ignoreCase = true) } ?: STEREO
        }
    }
}

enum class StreamQuality(
    val label: String,
    val shortLabel: String,
    val targetSampleRate: Int,
    val stereoKbps: Int
) {
    HIGH("High • 1536 kbps (48 kHz)", "1536k", 48_000, 1536),
    BALANCED("Balanced • 1024 kbps (32 kHz)", "1024k", 32_000, 1024),
    LOW("Low • 768 kbps (24 kHz)", "768k", 24_000, 768),
    ULTRA_LOW("Ultra Low • 512 kbps (16 kHz)", "512k", 16_000, 512)
}

enum class ChannelRole(
    val code: String,
    val wireId: Int,
    val label: String,
    val shortLabel: String,
    val isPair: Boolean = false,
    val requires7_1: Boolean = false
) {
    FULL_STEREO("ALL", 0, "Full Stereo (All)", "All", isPair = true),
    FRONT_LEFT("FL", 1, "Front Left", "FL"),
    FRONT_RIGHT("FR", 2, "Front Right", "FR"),
    CENTER("C", 3, "Center (Dialogue)", "C"),
    LFE("LFE", 4, "Subwoofer (LFE)", "LFE"),
    SURROUND_LEFT("SL", 5, "Surround Left", "SL"),
    SURROUND_RIGHT("SR", 6, "Surround Right", "SR"),
    REAR_LEFT("RL", 7, "Rear Left (7.1)", "RL", requires7_1 = true),
    REAR_RIGHT("RR", 8, "Rear Right (7.1)", "RR", requires7_1 = true),
    FRONT_PAIR("FLR", 9, "Front Pair (FL+FR)", "FL+FR", isPair = true),
    SURROUND_PAIR("SLR", 10, "Surround Pair (SL+SR)", "SL+SR", isPair = true),
    REAR_PAIR("RLR", 11, "Rear Pair (RL+RR)", "RL+RR", isPair = true, requires7_1 = true);

    /**
     * Resolves this role against the host's active [SurroundMode] so receivers never get silent
     * output when a host is in Stereo (2.0) or when a 7.1 role is picked on a 5.1 host.
     */
    fun resolveFor(mode: SurroundMode): ChannelRole = when (mode) {
        SurroundMode.STEREO -> FULL_STEREO
        SurroundMode.SUBWOOFER_ONLY -> LFE
        SurroundMode.SURROUND_2_1 -> when (this) {
            SURROUND_LEFT, REAR_LEFT -> FRONT_LEFT
            SURROUND_RIGHT, REAR_RIGHT -> FRONT_RIGHT
            SURROUND_PAIR, REAR_PAIR -> FRONT_PAIR
            CENTER -> FULL_STEREO
            else -> this
        }
        SurroundMode.SURROUND_5_1 -> when (this) {
            REAR_LEFT -> SURROUND_LEFT
            REAR_RIGHT -> SURROUND_RIGHT
            REAR_PAIR -> SURROUND_PAIR
            else -> this
        }
        SurroundMode.SURROUND_7_1 -> this
    }

    companion object {
        fun fromCode(code: String?): ChannelRole {
            val normalized = code?.trim()
            return entries.firstOrNull { it.code.equals(normalized, ignoreCase = true) } ?: FULL_STEREO
        }

        fun fromWireId(id: Int): ChannelRole {
            return entries.firstOrNull { it.wireId == id } ?: FULL_STEREO
        }

        fun availableFor(mode: SurroundMode): List<ChannelRole> = when (mode) {
            SurroundMode.STEREO -> listOf(FULL_STEREO)
            SurroundMode.SUBWOOFER_ONLY -> listOf(LFE)
            SurroundMode.SURROUND_2_1 -> listOf(FULL_STEREO, FRONT_LEFT, FRONT_RIGHT, LFE, FRONT_PAIR)
            SurroundMode.SURROUND_5_1 -> entries.filter { !it.requires7_1 }
            SurroundMode.SURROUND_7_1 -> entries.toList()
        }
    }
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
    val viaMulticast: Boolean = false,
    val requestedChannel: ChannelRole = ChannelRole.FULL_STEREO,
    val assignedChannel: ChannelRole = ChannelRole.FULL_STEREO,
    val hostOverridden: Boolean = false
)

data class DiscoveredHost(
    val hostName: String,
    val address: String,
    val streamPort: Int,
    val controlPort: Int,
    val inputSource: String,
    val lastSeenMs: Long,
    val surroundMode: SurroundMode = SurroundMode.STEREO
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

data class ProjectorStatus(
    val address: String,
    val paused: Boolean = false,
    val muted: Boolean = false,
    val sampleRate: Int = 48_000,
    val kbps: Int = 0,
    val rms: Float = 0f,
    val packetsOut: Long = 0L,
    val modeLabel: String = "REMOTE_SUBMIX",
    val lastSeenMs: Long = 0L
)

data class AudioStats(
    val leftLevel: Float = 0f,
    val rightLevel: Float = 0f,
    val packetsIn: Long = 0L,
    val packetsOut: Long = 0L,
    val bitrateKbps: Int = 0,
    val activeInputLabel: String = "Idle",
    val statusMessage: String = "Ready",
    val surroundLevels: List<Float> = emptyList(),
    val activeChannelRole: ChannelRole = ChannelRole.FULL_STEREO
)

data class RelayUiState(
    val mode: RelayMode = RelayMode.IDLE,
    val selectedInput: InputSource = InputSource.WIFI_UDP,
    val latencyPreset: LatencyPreset = LatencyPreset.BALANCED,
    val streamQuality: StreamQuality = StreamQuality.HIGH,
    val surroundMode: SurroundMode = SurroundMode.STEREO,
    val hostLocalChannel: ChannelRole = ChannelRole.FULL_STEREO,
    val receiverChannelRole: ChannelRole = ChannelRole.FULL_STEREO,
    val receiverHostSurroundMode: SurroundMode? = null,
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
    val projectorStatus: ProjectorStatus? = null,
    val stats: AudioStats = AudioStats(),
    val lastError: String? = null,
    val infoBanner: String? = null,
    val isBusyRootCommand: Boolean = false,
    val lastRootOutput: String? = null
)
