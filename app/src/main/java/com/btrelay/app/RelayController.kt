package com.btrelay.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import com.btrelay.app.audio.AudioProtocol
import com.btrelay.app.audio.AudioRelayEngine
import com.btrelay.app.audio.NetworkUtils
import com.btrelay.app.audio.WifiAudioReceiver
import com.btrelay.app.bt.BluetoothHub
import com.btrelay.app.model.ChannelRole
import com.btrelay.app.model.InputSource
import com.btrelay.app.model.LatencyPreset
import com.btrelay.app.model.RelayMode
import com.btrelay.app.model.RelayUiState
import com.btrelay.app.model.StreamQuality
import com.btrelay.app.model.SurroundMode
import com.btrelay.app.service.RelayForegroundService
import com.btrelay.app.system.RootShell
import com.btrelay.app.system.SystemCapabilityInspector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class RelayController(private val app: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inspector = SystemCapabilityInspector(app)

    private val _state = MutableStateFlow(RelayUiState())
    val state: StateFlow<RelayUiState> = _state.asStateFlow()

    private val _projectionRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val projectionRequests: SharedFlow<Unit> = _projectionRequests.asSharedFlow()

    @Volatile private var pendingProjectionResult: Pair<Int, Intent>? = null
    @Volatile private var waitingForProjectionFgs: Boolean = false

    private val bluetoothHub = BluetoothHub(
        context = app,
        onDevicesUpdated = { devices ->
            _state.update { it.copy(btDevices = devices) }
        },
        onScanningChanged = { scanning ->
            _state.update { it.copy(isScanningBt = scanning) }
        },
        onSinkProxyChanged = { bound ->
            _state.update { it.copy(capabilities = it.capabilities.copy(a2dpSinkProxyBound = bound)) }
        },
        onDiscoverableChanged = { discoverable ->
            _state.update {
                it.copy(
                    isBtDiscoverable = discoverable,
                    capabilities = it.capabilities.copy(
                        isBtDiscoverable = discoverable,
                        btScanModeLabel = if (discoverable) "Discoverable" else if (it.capabilities.isBluetoothEnabled) "Hidden (Connectable)" else "BT Off"
                    )
                )
            }
        },
        onMessage = { msg ->
            _state.update { it.copy(infoBanner = msg) }
        }
    )

    private val relayEngine = AudioRelayEngine(
        context = app,
        onStats = { stats ->
            _state.update { current ->
                if (current.mode == RelayMode.HOST_RELAYING) current.copy(stats = stats) else current
            }
        },
        onClientsChanged = { clients ->
            _state.update { it.copy(wifiClients = clients) }
        },
        onError = { err ->
            _state.update { it.copy(lastError = err) }
        },
        onProjectionStopped = {
            stopAll()
        },
        onProjectorStatus = { status ->
            _state.update { it.copy(projectorStatus = status) }
        }
    )

    private val wifiReceiver = WifiAudioReceiver(
        context = app,
        onHostsChanged = { hosts ->
            _state.update { current ->
                val connectedMode = current.receiverConnectedHost?.let { ip ->
                    hosts.firstOrNull { it.address == ip }?.surroundMode
                }
                current.copy(
                    discoveredHosts = hosts,
                    receiverHostSurroundMode = connectedMode ?: current.receiverHostSurroundMode
                )
            }
        },
        onStats = { stats ->
            _state.update { current ->
                if (current.mode == RelayMode.RECEIVER_LISTENING) current.copy(stats = stats) else current
            }
        },
        onError = { err ->
            _state.update { it.copy(lastError = err) }
        }
    )

    fun initialize() {
        bluetoothHub.start()
        refreshAudioInputs()
        refreshCapabilities()
        wifiReceiver.startHostDiscovery()
    }

    fun shutdown() {
        stopAll()
        wifiReceiver.stopHostDiscovery()
        bluetoothHub.stop()
    }

    fun refreshCapabilities() {
        scope.launch {
            val caps = inspector.inspect(
                adapter = bluetoothHub.adapter,
                a2dpSinkProxyBound = bluetoothHub.isSinkProxyBound(),
                checkRoot = true
            )
            _state.update { it.copy(capabilities = caps) }
        }
    }

    fun refreshAudioInputs() {
        val inputs = relayEngine.getAvailableInputDevices()
        _state.update { current ->
            val selected = current.selectedAudioInputId
                ?.takeIf { id -> inputs.any { it.id == id } }
                ?: inputs.firstOrNull { it.isExternal }?.id
                ?: inputs.firstOrNull()?.id
            current.copy(availableAudioInputs = inputs, selectedAudioInputId = selected)
        }
    }

    fun onPermissionsUpdated() {
        bluetoothHub.bindProfiles()
        bluetoothHub.refreshDevices()
        refreshAudioInputs()
        refreshCapabilities()
    }

    fun selectInput(source: InputSource) {
        _state.update { it.copy(selectedInput = source, lastError = null) }
        if (source == InputSource.USB_OR_MIC) {
            refreshAudioInputs()
        }
        if (_state.value.mode == RelayMode.HOST_RELAYING) {
            startHostRelay()
        }
    }

    fun selectLatency(preset: LatencyPreset) {
        _state.update { it.copy(latencyPreset = preset) }
        if (_state.value.mode == RelayMode.HOST_RELAYING) {
            startHostRelay()
        }
    }

    fun selectAudioInputDevice(id: Int) {
        _state.update { it.copy(selectedAudioInputId = id) }
        if (_state.value.mode == RelayMode.HOST_RELAYING && _state.value.selectedInput == InputSource.USB_OR_MIC) {
            startHostRelay()
        }
    }

    fun setUdpInputPort(portText: String) {
        val port = portText.toIntOrNull()?.takeIf { it in 1024..65535 } ?: return
        val changed = _state.value.udpInputPort != port
        _state.update { it.copy(udpInputPort = port) }
        if (changed && _state.value.mode == RelayMode.HOST_RELAYING && _state.value.selectedInput == InputSource.WIFI_UDP) {
            startHostRelay()
        }
    }

    fun setLocalOutputEnabled(enabled: Boolean) {
        relayEngine.localOutputEnabled = enabled
        _state.update { it.copy(localOutputEnabled = enabled) }
    }

    fun setWifiBroadcastEnabled(enabled: Boolean) {
        relayEngine.wifiBroadcastEnabled = enabled
        _state.update { it.copy(wifiBroadcastEnabled = enabled) }
    }

    fun setMulticastEnabled(enabled: Boolean) {
        relayEngine.updateMulticastEnabled(enabled)
        _state.update { it.copy(multicastEnabled = enabled) }
    }

    fun selectSurroundMode(mode: SurroundMode) {
        relayEngine.updateSurroundMode(mode)
        _state.update { current ->
            val resolvedLocal = current.hostLocalChannel.resolveFor(mode)
            relayEngine.updateLocalChannelRole(resolvedLocal)
            current.copy(surroundMode = mode, hostLocalChannel = resolvedLocal)
        }
    }

    fun selectStreamQuality(quality: StreamQuality) {
        relayEngine.updateStreamQuality(quality)
        _state.update { it.copy(streamQuality = quality) }
    }

    fun selectHostLocalChannel(role: ChannelRole) {
        relayEngine.updateLocalChannelRole(role)
        _state.update { it.copy(hostLocalChannel = role) }
    }

    fun selectReceiverChannelRole(role: ChannelRole) {
        wifiReceiver.updateRequestedChannel(role)
        _state.update { it.copy(receiverChannelRole = role) }
    }

    fun setClientChannelOverride(clientId: String, role: ChannelRole?) {
        relayEngine.setClientChannelOverride(clientId, role)
    }

    fun setProjectorPaused(paused: Boolean) {
        relayEngine.sendProjectorCommand(if (paused) "BTPC|PAUSE" else "BTPC|RESUME")
    }

    fun setProjectorMuted(muted: Boolean) {
        relayEngine.sendProjectorCommand(if (muted) "BTPC|MUTE|1" else "BTPC|MUTE|0")
    }

    fun setGain(gain: Float) {
        val clamped = gain.coerceIn(0f, 2.0f)
        relayEngine.gain = clamped
        wifiReceiver.gain = clamped
        _state.update { it.copy(gainPercent = clamped) }
    }

    fun toggleMute() {
        val next = !_state.value.isMuted
        relayEngine.isMuted = next
        wifiReceiver.isMuted = next
        _state.update { it.copy(isMuted = next) }
    }

    fun startHostRelay() {
        val current = _state.value
        if (current.selectedInput == InputSource.PHONE_AUDIO) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                _state.update { it.copy(lastError = "Sharing phone audio requires Android 10 or newer.") }
                return
            }
            // Stop any previous relay before prompting for a fresh single-use MediaProjection token.
            relayEngine.stop()
            wifiReceiver.disconnect()
            _state.update { it.copy(mode = RelayMode.IDLE, receiverConnectedHost = null, lastError = null) }
            _projectionRequests.tryEmit(Unit)
            return
        }

        wifiReceiver.disconnect()
        relayEngine.localOutputEnabled = current.localOutputEnabled
        relayEngine.wifiBroadcastEnabled = current.wifiBroadcastEnabled
        relayEngine.multicastEnabled = current.multicastEnabled
        relayEngine.updateStreamQuality(current.streamQuality)
        relayEngine.updateSurroundMode(current.surroundMode)
        relayEngine.updateLocalChannelRole(current.hostLocalChannel)
        relayEngine.gain = current.gainPercent
        relayEngine.isMuted = current.isMuted

        relayEngine.start(
            inputSource = current.selectedInput,
            udpInputPort = current.udpInputPort,
            latencyPreset = current.latencyPreset,
            selectedAudioInputId = current.selectedAudioInputId,
            a2dpSinkBound = bluetoothHub.isSinkProxyBound()
        )
        _state.update {
            it.copy(
                mode = RelayMode.HOST_RELAYING,
                receiverConnectedHost = null,
                lastError = null
            )
        }
        RelayForegroundService.start(
            context = app,
            title = "BtRelay Host Active",
            text = "Relaying ${current.selectedInput.shortLabel} to local BT & Wi-Fi receivers",
            needsMic = current.selectedInput.requiresMicPermission,
            needsMediaProjection = false
        )
    }

    fun onMediaProjectionPermissionResult(resultCode: Int, data: Intent?) {
        if (resultCode != Activity.RESULT_OK || data == null) {
            pendingProjectionResult = null
            waitingForProjectionFgs = false
            _state.update { it.copy(mode = RelayMode.IDLE, infoBanner = "Phone audio sharing cancelled.") }
            return
        }
        pendingProjectionResult = resultCode to data
        waitingForProjectionFgs = true
        _state.update {
            it.copy(
                mode = RelayMode.HOST_RELAYING,
                receiverConnectedHost = null,
                lastError = null
            )
        }
        // Android 14+ requires starting the FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION service
        // BEFORE calling MediaProjectionManager.getMediaProjection().
        RelayForegroundService.start(
            context = app,
            title = "BtRelay Sharing Phone Audio",
            text = "Relaying this phone's audio to Wi-Fi receivers",
            needsMic = true,
            needsMediaProjection = true
        )
    }

    fun onForegroundServiceReady(hasMediaProjection: Boolean) {
        if (!waitingForProjectionFgs) return
        waitingForProjectionFgs = false
        val token = pendingProjectionResult
        pendingProjectionResult = null

        if (!hasMediaProjection || token == null) {
            _state.update { it.copy(lastError = "Unable to start MediaProjection foreground service.") }
            stopAll()
            return
        }

        val mpm = app.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        val projection = runCatching { mpm?.getMediaProjection(token.first, token.second) }.getOrNull()
        if (projection == null) {
            _state.update { it.copy(lastError = "Failed to obtain MediaProjection for phone audio capture.") }
            stopAll()
            return
        }

        val current = _state.value
        relayEngine.localOutputEnabled = current.localOutputEnabled
        relayEngine.wifiBroadcastEnabled = current.wifiBroadcastEnabled
        relayEngine.multicastEnabled = current.multicastEnabled
        relayEngine.updateStreamQuality(current.streamQuality)
        relayEngine.updateSurroundMode(current.surroundMode)
        relayEngine.updateLocalChannelRole(current.hostLocalChannel)
        relayEngine.gain = current.gainPercent
        relayEngine.isMuted = current.isMuted

        relayEngine.start(
            inputSource = InputSource.PHONE_AUDIO,
            udpInputPort = current.udpInputPort,
            latencyPreset = current.latencyPreset,
            selectedAudioInputId = current.selectedAudioInputId,
            a2dpSinkBound = bluetoothHub.isSinkProxyBound(),
            mediaProjection = projection
        )
    }

    fun connectAsReceiver(hostIp: String, streamPort: Int = AudioProtocol.DEFAULT_STREAM_OUT_PORT, controlPort: Int = AudioProtocol.DEFAULT_CONTROL_PORT) {
        val parsed = NetworkUtils.parseHostAndPort(hostIp, streamPort)
        val trimmed = parsed.host
        val targetPort = parsed.port
        if (trimmed.isEmpty()) {
            _state.update { it.copy(lastError = "Enter or tap a discovered Host IP first.") }
            return
        }
        relayEngine.stop()
        wifiReceiver.requestedChannel = _state.value.receiverChannelRole
        wifiReceiver.gain = _state.value.gainPercent
        wifiReceiver.isMuted = _state.value.isMuted
        val discoveredMode = _state.value.discoveredHosts.firstOrNull { it.address == trimmed }?.surroundMode
        wifiReceiver.connect(trimmed, targetPort, controlPort, _state.value.latencyPreset)
        _state.update {
            it.copy(
                mode = RelayMode.RECEIVER_LISTENING,
                receiverTargetIp = trimmed,
                receiverTargetPort = targetPort,
                receiverConnectedHost = trimmed,
                receiverHostSurroundMode = discoveredMode,
                lastError = null
            )
        }
        RelayForegroundService.start(
            context = app,
            title = "BtRelay Receiver Active",
            text = "Playing audio from $trimmed to local Bluetooth",
            needsMic = false
        )
    }

    fun updateReceiverTargetIp(ip: String) {
        _state.update { it.copy(receiverTargetIp = ip) }
    }

    fun stopAll(fromService: Boolean = false) {
        pendingProjectionResult = null
        waitingForProjectionFgs = false
        relayEngine.stop()
        wifiReceiver.disconnect()
        _state.update {
            it.copy(
                mode = RelayMode.IDLE,
                receiverConnectedHost = null,
                receiverHostSurroundMode = null
            )
        }
        if (!fromService) {
            RelayForegroundService.stop(app)
        }
    }

    fun setClientMuted(clientId: String, muted: Boolean) = relayEngine.setClientMuted(clientId, muted)
    fun kickClient(clientId: String) = relayEngine.removeClient(clientId)

    fun startBtScan() = bluetoothHub.startScan()
    fun stopBtScan() = bluetoothHub.stopScan()
    fun refreshBtDevices() = bluetoothHub.refreshDevices()
    fun makeBtDiscoverable(durationSeconds: Int = 300) = bluetoothHub.requestDiscoverable(durationSeconds)
    fun connectBtDevice(address: String) = bluetoothHub.tryConnectAudioDevice(address)
    fun connectBtA2dpSink(address: String) = bluetoothHub.tryConnectA2dpSink(address)
    fun openBluetoothSettings() = bluetoothHub.openBluetoothSettings()
    fun openAudioSharingSettings() = bluetoothHub.openAudioSharingSettings()
    fun openDualAudioSettings() = bluetoothHub.openDualAudioSettings()

    fun runRootCommand(command: String, description: String) {
        _state.update { it.copy(isBusyRootCommand = true, lastRootOutput = "Running: $description...") }
        scope.launch {
            val res = RootShell.execRoot(command)
            val output = if (res.isSuccess) {
                res.output.ifBlank { "$description completed (exit 0)." }
            } else {
                "Failed (exit ${res.exitCode}): ${res.output}"
            }
            val caps = inspector.inspect(
                adapter = bluetoothHub.adapter,
                a2dpSinkProxyBound = bluetoothHub.isSinkProxyBound(),
                checkRoot = true
            )
            _state.update {
                it.copy(
                    isBusyRootCommand = false,
                    lastRootOutput = output,
                    capabilities = caps
                )
            }
        }
    }

    fun showInfo(message: String) = _state.update { it.copy(infoBanner = message) }
    fun clearError() = _state.update { it.copy(lastError = null) }
    fun clearInfo() = _state.update { it.copy(infoBanner = null) }
}
